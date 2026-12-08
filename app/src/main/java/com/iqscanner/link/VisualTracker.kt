package com.iqscanner.link

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * One frame at four sizes, evened out for brightness (an exposure change must not
 * look like motion), with its gradients: what the optical flow works on.
 */
class Pyramid(w0: Int, h0: Int) {
    val w = IntArray(LEVELS)
    val h = IntArray(LEVELS)
    val img: Array<FloatArray>
    val gx: Array<FloatArray>
    val gy: Array<FloatArray>
    /** Mean gradient energy at full size: how much fine detail the frame shows (sharpness). */
    var energy = 0.0
        private set
    /** The spread of the brightness before evening it out (a plain wall has almost none). */
    var spread = 0.0
        private set

    init {
        var ww = w0
        var hh = h0
        for (l in 0 until LEVELS) {
            w[l] = max(2, ww)
            h[l] = max(2, hh)
            ww /= 2
            hh /= 2
        }
        img = Array(LEVELS) { FloatArray(w[it] * h[it]) }
        gx = Array(LEVELS) { FloatArray(w[it] * h[it]) }
        gy = Array(LEVELS) { FloatArray(w[it] * h[it]) }
    }

    fun build(gray: ByteArray) {
        val a = img[0]
        val n = w[0] * h[0]
        var s = 0L
        var s2 = 0L
        for (i in 0 until n) {
            val v = gray[i].toInt() and 0xFF
            s += v
            s2 += (v * v).toLong()
        }
        val mean = s.toDouble() / n
        val sd = sqrt(max(0.0, s2.toDouble() / n - mean * mean))
        spread = sd
        val gain = (48.0 / max(12.0, sd)).toFloat()
        val off = (128.0 - mean * gain).toFloat()
        for (i in 0 until n) a[i] = (gray[i].toInt() and 0xFF) * gain + off
        for (l in 1 until LEVELS) half(img[l - 1], w[l - 1], img[l], w[l], h[l])
        for (l in 0 until LEVELS) gradients(img[l], w[l], h[l], gx[l], gy[l])
        var e = 0.0
        val x0 = gx[0]
        val y0 = gy[0]
        for (i in 0 until n) e += x0[i] * x0[i] + y0[i] * y0[i]
        energy = e / n
    }

    fun copyFrom(o: Pyramid) {
        for (l in 0 until LEVELS) {
            o.img[l].copyInto(img[l])
            o.gx[l].copyInto(gx[l])
            o.gy[l].copyInto(gy[l])
        }
        energy = o.energy
    }

    companion object {
        const val LEVELS = 4

        private fun half(src: FloatArray, sw: Int, dst: FloatArray, dw: Int, dh: Int) {
            for (y in 0 until dh) {
                var i = 2 * y * sw
                var o = y * dw
                for (x in 0 until dw) {
                    dst[o++] = 0.25f * (src[i] + src[i + 1] + src[i + sw] + src[i + sw + 1])
                    i += 2
                }
            }
        }

        private fun gradients(a: FloatArray, w: Int, h: Int, gx: FloatArray, gy: FloatArray) {
            for (y in 0 until h) {
                val r = y * w
                gx[r] = a[r + 1] - a[r]
                for (x in 1 until w - 1) gx[r + x] = 0.5f * (a[r + x + 1] - a[r + x - 1])
                gx[r + w - 1] = a[r + w - 1] - a[r + w - 2]
            }
            for (x in 0 until w) {
                gy[x] = a[w + x] - a[x]
                gy[(h - 1) * w + x] = a[(h - 1) * w + x] - a[(h - 2) * w + x]
            }
            for (y in 1 until h - 1) {
                val r = y * w
                for (x in 0 until w) gy[r + x] = 0.5f * (a[r + w + x] - a[r - w + x])
            }
        }
    }
}

/**
 * Follows the 3-D scanner's own turning from its live frames, so the aim assist and
 * the grid follow the scanner wherever it points, whatever the phone does.
 *
 * Frame to frame: a global shift search (fast turns), then corners followed with
 * pyramidal Lucas-Kanade optical flow, then the rotation that moves them (RANSAC on
 * two-point rotations, refined with Horn's closed form).  Against the views already
 * taken (keyframes), the same, starting from where each view should be: slow drift is
 * pulled back whenever a scanned area is in sight, and after losing track the most
 * similar view finds the pose again.
 *
 * Where each view's picture lies in the live picture (`tracks`, the PC's way): a
 * homography per view, moved on with the picture's own motion every frame and pulled
 * back onto what the view shows by measuring it against the view again (a few views a
 * frame).  A turn alone cannot say where things are once the scanner moves (walking
 * along a wall, closer to a table): the grid drawn through these stays on the room's
 * surfaces however the scanner went, as on the PC.
 *
 * World: Y up; the start of a scan faces -Z, level.  Scanner: x right, y down, z forward.
 * All methods are called from one tracking thread (the getters from anywhere).
 */
class VisualTracker(val w: Int, val h: Int) {

    enum class State { STARTING, TRACKING, LOST }

    @Volatile var hfovDeg = 64.0
    @Volatile var state = State.STARTING
        private set
    /** Why the tracking is lost, in the user's words. */
    @Volatile var reason = ""
        private set
    @Volatile var speedDegS = 0.0
        private set
    /** This frame's fine detail against the recent best (1 = as sharp as it gets). */
    @Volatile var sharp = 0.0
        private set
    @Volatile var points = 0
        private set
    @Volatile var inliers = 0
        private set
    @Volatile var ms = 0.0
        private set
    @Volatile var keyframeCount = 0
        private set
    /**
     * 1.1.9.3: how much of the newest view still looks the same from here, 0..1 (1: all of
     * it; NaN: not known now), and which view that is.  The pose follows turns only, so
     * walking along a scene or around an object kept the view "in sight" at the same angle
     * and no new segment came.  What the walk changes is the view's corners themselves:
     * at other depths they no longer move together (parallax), and sides turn away.  So:
     * the share of the view's corners in sight still found where one plane's motion puts
     * them, against that share just after the view was taken (flow noise, blur and plain
     * walls count the same both times).  A turn alone keeps it at 1; so does moving along
     * a flat wall (one plane moves together).
     */
    @Volatile var sameness = Double.NaN
        private set
    @Volatile var samenessId = 0
        private set

    private var rot = Rot.START                 // camera-to-world now
    @Volatile private var shownRot: DoubleArray? = null
    private val smoother = RotSmoother()
    // the steadied pose with its frame's time and the turning speed then (world, rad/s),
    // published together for drawing (shownPoseAt)
    private class Shown(val rot: DoubleArray, val tNs: Long, val omega: DoubleArray)
    @Volatile private var shown: Shown? = null
    private val omega = DoubleArray(3)          // the turning speed from frame-to-frame motion
    /** When (System.nanoTime) a frame's motion was last measured (frame to frame, or against a view). */
    @Volatile var knownNs = 0L
        private set

    /** One view in the live picture: h takes the view's tracker pixels to the live picture's. */
    class Track(@JvmField val id: Int, @JvmField val h: DoubleArray, @JvmField val drawn: Boolean)

    /**
     * The views in the live picture after the frame of `tNs` (System.nanoTime): `items`
     * all views in sight, `drawn` on the ones whose grid is shown (oldest on top, the PC's
     * rule).  With the pose then (`rot`, camera-to-world) and the turning speed
     * (`omega`, world, rad/s) to move the picture on to the moment of drawing.
     */
    class Tracks(@JvmField val tNs: Long, @JvmField val w: Int, @JvmField val h: Int, @JvmField val items: List<Track>,
                 @JvmField val rot: DoubleArray, @JvmField val omega: DoubleArray)

    @Volatile var tracks: Tracks? = null
        private set

    private var cur = Pyramid(w, h)
    private var ref = Pyramid(w, h)
    private var refValid = false
    private var refT = 0L
    private var refRot = Rot.START
    private val refX = FloatArray(MAX_PTS)
    private val refY = FloatArray(MAX_PTS)
    private var refN = 0
    private val lastGray = ByteArray(w * h)

    // work
    private val outX = FloatArray(MAX_PTS)
    private val outY = FloatArray(MAX_PTS)
    private val ok = BooleanArray(MAX_PTS)
    private val gdx = FloatArray(MAX_PTS)
    private val gdy = FloatArray(MAX_PTS)
    private val inX = FloatArray(MAX_PTS)
    private val inY = FloatArray(MAX_PTS)
    private val ax = DoubleArray(MAX_PTS)
    private val ay = DoubleArray(MAX_PTS)
    private val az = DoubleArray(MAX_PTS)
    private val bx = DoubleArray(MAX_PTS)
    private val by = DoubleArray(MAX_PTS)
    private val bz = DoubleArray(MAX_PTS)
    private val idx = IntArray(MAX_PTS)
    private val tT = FloatArray(WIN_N)
    private val tX = FloatArray(WIN_N)
    private val tY = FloatArray(WIN_N)
    private val sxx = FloatArray(w * h)
    private val syy = FloatArray(w * h)
    private val sxy = FloatArray(w * h)
    private val tmp = FloatArray(w * h)
    private val shift = IntArray(2)
    private val rng = Random(7)
    // pairs for the homographies (old picture -> new), and their scratch
    private val pax = FloatArray(MAX_PTS)
    private val pay = FloatArray(MAX_PTS)
    private val pbx = FloatArray(MAX_PTS)
    private val pby = FloatArray(MAX_PTS)
    private val hIdx = IntArray(MAX_PTS)
    // the zoom (walking closer or back): distance ratios of random pairs, and their own dice
    private val ratios = DoubleArray(ZOOM_PAIRS)
    private val zrng = Random(11)
    private val zq = DoubleArray(2)
    private val zpx = FloatArray(MAX_PTS)
    private val zpy = FloatArray(MAX_PTS)
    private val cover = BooleanArray(COVER_W * COVER_H)
    private val coverNew = BooleanArray(COVER_W * COVER_H)

    // the picture's motion from the reference to this frame (null: unknown), and when it was last known
    private var f2f: DoubleArray? = null
    private var flowNs = 0L
    private var lastIsRef = false
    // the homography of the last measurement against a view (keyframe -> this frame), or null
    private var measH: DoubleArray? = null
    private var drawnIds = IntArray(0)
    private var refineTurn = 0

    /** A view: its picture, pose and corners; `h` where it lies in the reference picture now
     *  (null: not known), `tent` a new placement waiting for a second frame to agree. */
    private class Keyframe(val id: Int, val gray: ByteArray, val rot: DoubleArray, val xs: FloatArray,
                           val ys: FloatArray, val n: Int, val thumb: FloatArray) {
        var h: DoubleArray? = null
        var tent: DoubleArray? = null
        // sameness: the share found just after it was taken (the best of the first few), and now
        var base = 0.0
        var baseN = 0
        var sameEma = Double.NaN
    }

    private val keyframes = ArrayList<Keyframe>()
    private val kfCache = LinkedHashMap<Int, Pyramid>()

    private var lastT = 0L
    private var failSince = 0L
    private var sharpPeak = 0.0
    private var frameNo = 0L
    private var movedSince = 0
    private var disagree: DoubleArray? = null
    private var disagreeN = 0
    private var relocCursor = 0

    // ================================================================ public
    /** The scanner's pose now (for the aim assist's decisions), or null before the first frame. */
    fun pose(): ScanPose? = if (state == State.STARTING) null else Rot.pose(rotation())

    /** The steadied pose for drawing (no shimmer while holding still). */
    fun shownPose(): ScanPose? {
        val r = shownRot ?: return null
        return if (state == State.STARTING) null else Rot.pose(r)
    }

    /**
     * The steadied pose moved on to `nowNs` (System.nanoTime) at the scanner's turning
     * speed.  The live picture reaches the screen straight from the scanner, while the
     * pose of a frame is known only after it went through here: drawn as it is, the
     * grid would trail the picture by that much whenever the scanner turns.  Moved on
     * by the time since the frame plus the picture's own way to the screen (LEAD_S), at
     * most MAX_LEAD_S, and only while the motion is known (else as it is).  (The screen
     * no longer needs it from 1.1.6: it shows the frame the pose was found for.)
     */
    fun shownPoseAt(nowNs: Long): ScanPose? {
        val s = shown ?: return null
        if (state == State.STARTING) return null
        val lead = ((nowNs - s.tNs) / 1e9 + LEAD_S).coerceIn(0.0, MAX_LEAD_S)
        if (nowNs - knownNs > KNOWN_FOR_NS || lead <= 0.0) return Rot.pose(s.rot)
        val w = s.omega
        return Rot.pose(Rot.mul(Rot.exp(doubleArrayOf(w[0] * lead, w[1] * lead, w[2] * lead)), s.rot))
    }

    @Synchronized
    fun rotation(): DoubleArray = rot.copyOf()

    /** One frame (gray, w x h) taken at `tNs` nanoseconds. */
    @Synchronized
    fun process(gray: ByteArray, tNs: Long) {
        val t0 = System.nanoTime()
        frameNo++
        val dt = if (lastT == 0L) 1.0 / 30 else ((tNs - lastT) / 1e9).coerceIn(1e-3, 0.5)
        lastT = tNs
        gray.copyInto(lastGray, 0, 0, w * h)
        cur.build(gray)
        sharpPeak = max(cur.energy, sharpPeak * 0.5.pow(dt / 2.0))
        sharp = if (sharpPeak > 1e-9) cur.energy / sharpPeak else 0.0
        val f = focal()
        val before = rot
        var moved = false
        f2f = null
        if (refValid) {
            // (with too few corners, as on a plain wall, the picture's global shift still tells
            // the motion: 1.1.6 skipped the frame then and lost track on white walls)
            val m = frameToFrame(f)
            if (m != null) {
                rot = Rot.clean(Rot.mul(refRot, Rot.t(m)))
                moved = true
                // the turning speed, from this measured motion only (a correction against a
                // view is a jump, not a speed); restarted after a while without motion
                val span = (tNs - refT) / 1e9
                if (tNs - knownNs > KNOWN_FOR_NS) omega.fill(0.0)
                if (span in 1e-3..REF_KEEP_S + 0.1) {
                    val turn = Rot.log(Rot.mul(rot, Rot.t(refRot)))
                    for (i in 0..2) omega[i] += OMEGA_GAIN * ((turn[i] / span).coerceIn(-MAX_OMEGA, MAX_OMEGA) - omega[i])
                }
            }
        }
        if (moved) {
            failSince = 0L
            if (state == State.STARTING) state = State.TRACKING
            // lost for a moment (a plain wall, a blur) and followed again since: go on from
            // here, like the PC (1.1.6 waited until a view already taken came back in sight,
            // so no view could be taken anywhere new).  The views put it right when seen.
            if (state == State.LOST) {
                if (++movedSince >= RESUME_FRAMES) {
                    state = State.TRACKING
                    reason = ""
                    movedSince = 0
                }
            } else movedSince = 0
        } else if (refValid) {
            movedSince = 0
            if (failSince == 0L) failSince = tNs
            if ((tNs - failSince) / 1e9 > LOST_AFTER_S && state == State.TRACKING) {
                state = State.LOST
                reason = if (cur.spread < 8.0 || refN < 2 * MIN_PAIRS) "Point the scanner at a place with more detail"
                else if (keyframes.isEmpty()) "Move the scanner more slowly"
                else "Turn back toward the scanned area"
            }
        }
        // every view moves on with the picture (or, its motion unknown for long, is let go)
        val fm = if (moved) f2f else null
        if (fm != null) {
            moveTracks(fm)
            flowNs = tNs
        } else if (tNs - flowNs > TRACK_LOST_NS) {
            dropTracks()
        }
        // against the views already taken: no drift, and found again after losing track
        var fixed = false
        if (keyframes.isNotEmpty()) {
            fixed = correctWithKeyframes(f, moved)
            if (!fixed && state == State.LOST && frameNo % 3 == 0L) relocalize(f)
            if (fm != null) {
                refineOneView(f)
                publishTracks(tNs)
                if (state == State.TRACKING) measureSameness(f)
            }
        } else if (state == State.LOST && moved) {
            state = State.TRACKING             // nothing to find again before the first view
        }
        if (moved || fixed) knownNs = tNs
        if (state == State.TRACKING) reason = ""
        val ang = Rot.diffDeg(rot, before)
        speedDegS = 0.6 * speedDegS + 0.4 * (ang / dt)
        // the reference for the next frame: this one, unless its motion is unknown (a
        // blurred frame): then the last good one stays, for a moment
        lastIsRef = false
        if (moved || !refValid || (tNs - refT) / 1e9 > REF_KEEP_S || state != State.TRACKING) {
            if (fm == null) dropTracks()       // they lie in the old reference, not in this one
            val p = ref
            ref = cur
            cur = p
            refRot = rot
            refT = tNs
            refN = detect(ref, refX, refY, MAX_PTS)
            refValid = true
            lastIsRef = true
            if (state == State.STARTING && refN >= MIN_PAIRS) state = State.TRACKING
        }
        points = refN
        val sr = smoother.apply(rot, tNs / 1e9)
        shownRot = sr
        shown = Shown(sr, tNs, omega.copyOf())
        ms = (System.nanoTime() - t0) / 1e6
    }

    /** The newest frame becomes a keyframe (a view was taken there). */
    @Synchronized
    fun addKeyframe(id: Int) {
        if (lastT == 0L) return
        val p = Pyramid(w, h)
        p.build(lastGray)
        val xs = FloatArray(KF_PTS)
        val ys = FloatArray(KF_PTS)
        val n = detect(p, xs, ys, KF_PTS)
        val thumb = p.img[Pyramid.LEVELS - 1].copyOf()
        val k = Keyframe(id, lastGray.copyOf(), rot.copyOf(), xs, ys, n, thumb)
        // the view is this very picture (when it is the reference: else found again shortly)
        if (lastIsRef) k.h = Homog.identity()
        keyframes.add(k)
        while (keyframes.size > MAX_KEYFRAMES) keyframes.removeAt(0)
        keyframeCount = keyframes.size
        kfCache[id] = p
        trimCache()
    }

    /** The start of a scan: the scanner's direction now is level and faces -Z. */
    @Synchronized
    fun reanchor() {
        rot = Rot.START
        refRot = Rot.START
        smoother.reset()
        shownRot = rot
        omega.fill(0.0)
        shown = Shown(rot, lastT, DoubleArray(3))
        keyframes.clear()
        kfCache.clear()
        keyframeCount = 0
        sameness = Double.NaN
        tracks = null
        drawnIds = IntArray(0)
        disagree = null
        if (state == State.LOST) state = State.TRACKING
    }

    /** A new scan: the views of the last one are no help any more. */
    @Synchronized
    fun forgetViews() {
        keyframes.clear()
        kfCache.clear()
        keyframeCount = 0
        sameness = Double.NaN
        tracks = null
        drawnIds = IntArray(0)
        if (state == State.LOST) state = State.TRACKING
    }

    /** "New spot": go on from here, whatever was lost. */
    @Synchronized
    fun goOn() {
        if (state == State.LOST) state = State.TRACKING
        failSince = 0L
    }

    // ================================================================ frame to frame
    private fun focal() = (w / 2.0) / tan(Math.toRadians(hfovDeg / 2.0))

    private fun frameToFrame(f: Double): DoubleArray? {
        // 1) global shift (coarse, at 1/8 then 1/4 size): the starting point for the flow
        val l3 = Pyramid.LEVELS - 1
        val score3 = coarseShift(ref.img[l3], cur.img[l3], ref.w[l3], ref.h[l3], 0, 0, SHIFT_R, shift)
        val s3x = shift[0]
        val s3y = shift[1]
        coarseShift(ref.img[2], cur.img[2], ref.w[2], ref.h[2], 2 * s3x, 2 * s3y, 2, shift)
        val gx0 = shift[0] * 4f
        val gy0 = shift[1] * 4f
        // 2) corners followed with optical flow (when there are enough to follow)
        val nc = if (refN >= MIN_PAIRS) refN else 0
        for (i in 0 until nc) {
            gdx[i] = gx0
            gdy[i] = gy0
        }
        if (nc > 0) flow(ref, cur, nc, refX, refY, gdx, gdy, outX, outY, ok, 2)
        var n = 0
        for (i in 0 until nc) if (ok[i]) {
            bearing(refX[i], refY[i], f, ax, ay, az, n)
            bearing(outX[i], outY[i], f, bx, by, bz, n)
            pax[n] = refX[i]
            pay[n] = refY[i]
            pbx[n] = outX[i]
            pby[n] = outY[i]
            n++
        }
        // how the whole picture moved (turning or moving, the room's surfaces stay on it)
        val thrH = THR_H_PX * w / 320.0
        val hf = Homog.ransac(pax, pay, pbx, pby, n, thrH, H_ITERS, rng, hIdx)
        // (eight numbers need many corners: from a handful, as on a plain wall, the homography's
        // perspective part is a guess that bends every view's grid a little more each frame)
        val hOk = hf != null && hf.inliers >= max(FULL_MIN, (0.3 * n).roundToInt()) && Homog.valid(hf.h, w, h) &&
            spread(hf.h, n, thrH)
        // walking closer or back makes everything bigger or smaller (a turn never does): the zoom
        // goes on top of the turn's homography.  Only a clear walk is taken out before the turn
        // is found (taking out a hand's wobble moved the turn found a little, frame after frame).
        val s0 = zoomGuess(n, null, F2F_ZOOM)
        if (abs(kotlin.math.ln(s0)) >= F2F_UNZOOM) liveBearings(n, s0, f)
        val m = solve(n, THR_PX / f)
        if (m != null && inliers >= max(MIN_PAIRS, (0.35 * n).roundToInt())) {
            f2f = pick(zoomed(Homog.ofRotation(m, f, w, h), n, s0, thrH, F2F_ZOOM), if (hOk) hf else null, n, thrH)
            return m
        }
        if (hOk) {
            // no turn explains it (the scanner moved, things near): the picture's motion does;
            // the turn closest to it keeps the aim assist going (the PC does the same)
            val c = Homog.inliers(hf!!.h, pax, pay, pbx, pby, n, THR_H_PX * w / 320.0, idx)
            val r = if (c >= MIN_PAIRS) Rot.horn(ax, ay, az, bx, by, bz, idx, c) else null
            if (r != null && Rot.angleDeg(r) < 20.0) {
                inliers = c
                f2f = hf.h
                return r
            }
        }
        // 3) the global shift alone (a blurred frame, a plain wall: corners can't be followed)
        val gs = globalShift(s3x, s3y, score3)
        if (gs != null) {
            inliers = 0
            val sx = gs[0]
            val sy = gs[1]
            f2f = doubleArrayOf(1.0, 0.0, sx, 0.0, 1.0, sy, 0.0, 0.0, 1.0)
            val bx0 = sx / f
            val by0 = sy / f
            val n0 = sqrt(bx0 * bx0 + by0 * by0 + 1.0)
            // the rotation taking the view's centre (0, 0, 1) to where it went
            val axis = doubleArrayOf(-by0 / n0, bx0 / n0, 0.0)
            val s = sqrt(axis[0] * axis[0] + axis[1] * axis[1])
            if (s < 1e-12) return Rot.identity()
            val ang = kotlin.math.asin(s.coerceAtMost(1.0))
            return Rot.exp(doubleArrayOf(axis[0] / s * ang, axis[1] / s * ang, 0.0))
        }
        return null
    }

    /**
     * The picture's shift from the reference to this frame (tracker pixels, to a fraction of
     * one) when the corners can't tell it, or null when it is not clear.  Found coarse, kept
     * at standing still unless clearly better (on a blank wall the noise of a crop elsewhere
     * can win by a hair), followed down to full size and fitted between pixels (a slow turn
     * along a white wall moves less than a coarse pixel a frame: rounded, it was lost).
     */
    private fun globalShift(s3x: Int, s3y: Int, score3: Pair<Float, Float>): DoubleArray? {
        if (!(score3.first < 0.55f * score3.second && cur.energy > 6.0)) return null
        val l3 = Pyramid.LEVELS - 1
        var sx = s3x
        var sy = s3y
        if (sx != 0 || sy != 0) {
            // on the same pixels (a shift's overlap is a crop: on a blank wall a crop without the
            // few marks matches better by itself, whatever the motion)
            val ww = ref.w[l3]
            val hh = ref.h[l3]
            val rx0 = max(0, -sx)
            val rx1 = min(ww, ww - sx)
            val ry0 = max(0, -sy)
            val ry1 = min(hh, hh - sy)
            val moved = sad(ref.img[l3], cur.img[l3], ww, hh, sx, sy, rx0, rx1, ry0, ry1)
            val still = sad(ref.img[l3], cur.img[l3], ww, hh, 0, 0, rx0, rx1, ry0, ry1)
            if (moved > ZERO_PREF * still) {
                sx = 0
                sy = 0
            }
        }
        for (l in l3 - 1 downTo 0) {
            coarseShift(ref.img[l], cur.img[l], ref.w[l], ref.h[l], 2 * sx, 2 * sy, 2, shift)
            sx = shift[0]
            sy = shift[1]
        }
        val a = ref.img[0]
        val b = cur.img[0]
        val c = sad(a, b, w, h, sx, sy)
        val fx = parabola(sad(a, b, w, h, sx - 1, sy), c, sad(a, b, w, h, sx + 1, sy))
        val fy = parabola(sad(a, b, w, h, sx, sy - 1), c, sad(a, b, w, h, sx, sy + 1))
        return doubleArrayOf(sx + fx, sy + fy)
    }

    /** The mean absolute difference of b shifted by (dx, dy) against a (over their overlap, or over
     *  a's pixels rx0..rx1 x ry0..ry1 when given: they must lie in b too). */
    private fun sad(a: FloatArray, b: FloatArray, ww: Int, hh: Int, dx: Int, dy: Int, rx0: Int = -1, rx1: Int = -1,
                    ry0: Int = -1, ry1: Int = -1): Float {
        val x0 = if (rx0 >= 0) rx0 else max(0, -dx)
        val x1 = if (rx0 >= 0) rx1 else min(ww, ww - dx)
        val y0 = if (rx0 >= 0) ry0 else max(0, -dy)
        val y1 = if (rx0 >= 0) ry1 else min(hh, hh - dy)
        if (x1 <= x0 || y1 <= y0) return Float.MAX_VALUE
        var s = 0f
        for (y in y0 until y1) {
            var ia = y * ww + x0
            var ib = (y + dy) * ww + x0 + dx
            for (x in x0 until x1) {
                s += abs(a[ia] - b[ib])
                ia++
                ib++
            }
        }
        return s / ((x1 - x0) * (y1 - y0))
    }

    /** Where between -1 and 1 the minimum of a parabola through (-1, m), (0, c), (1, p) lies. */
    private fun parabola(m: Float, c: Float, p: Float): Double {
        val d = m - 2 * c + p
        if (!(d > 1e-6f) || m == Float.MAX_VALUE || p == Float.MAX_VALUE) return 0.0
        return (0.5 * (m - p) / d).coerceIn(-0.5, 0.5)
    }

    // ================================================================ the views in the live picture
    /**
     * The full homography when it is well supported (enough pairs, spread over the
     * picture: it follows a turn and a move alike, without bias); else the turn's
     * homography `hr`, which three numbers fix even from a few corners bunched together
     * (from those, the homography's perspective part would be a guess out at the edges).
     * (Taking the turn whenever it explains nearly as much was tried: a sideways move is
     * nearly a turn, and its small error each frame added up to pixels.)
     */
    @Suppress("UNUSED_PARAMETER")
    private fun pick(hr: DoubleArray?, full: Homog.Fit?, n: Int, thr: Double): DoubleArray? = full?.h ?: hr

    /**
     * The pairs h takes well are spread over the picture (a third of it each way): from a
     * cluster of corners, the homography's perspective part is a guess out at the edges.
     */
    private fun spread(hm: DoubleArray, n: Int, thr: Double): Boolean {
        var x0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE
        var y0 = Float.MAX_VALUE
        var y1 = -Float.MAX_VALUE
        val c = Homog.inliers(hm, pax, pay, pbx, pby, n, thr, hIdx)
        for (j in 0 until c) {
            val q = hIdx[j]
            x0 = min(x0, pbx[q]); x1 = max(x1, pbx[q])
            y0 = min(y0, pby[q]); y1 = max(y1, pby[q])
        }
        return c > 0 && x1 - x0 >= SPREAD * w && y1 - y0 >= SPREAD * h
    }

    // ================================================================ zoom
    /**
     * How much bigger the pairs' pictures got (pa_i -> pb_i, i < n): the median of how much
     * the distance between two of them grew, over random couples far enough apart (a turn
     * keeps distances, a few wrong pairs don't move a median).  `pre` first takes pa where a
     * turn alone would put it (against a view: its sides stretch as one turns away from it).
     * 1.0 when unclear, beyond `maxZoom` either way, or too small to matter.
     */
    private fun zoomGuess(n: Int, pre: DoubleArray?, maxZoom: Double): Double {
        if (n < MIN_PAIRS) return 1.0
        val xs: FloatArray
        val ys: FloatArray
        if (pre != null) {
            for (i in 0 until n) {
                if (Homog.map(pre, pax[i].toDouble(), pay[i].toDouble(), zq)) {
                    zpx[i] = zq[0].toFloat()
                    zpy[i] = zq[1].toFloat()
                } else {
                    zpx[i] = Float.NaN
                    zpy[i] = Float.NaN
                }
            }
            xs = zpx
            ys = zpy
        } else {
            xs = pax
            ys = pay
        }
        val minD = ZOOM_MIN_D * w
        val minD2 = minD * minD
        var c = 0
        var tries = 0
        while (c < ZOOM_PAIRS && tries < 3 * ZOOM_PAIRS) {
            tries++
            val i = zrng.nextInt(n)
            var j = zrng.nextInt(n - 1)
            if (j >= i) j++
            val dxa = (xs[i] - xs[j]).toDouble()
            val dya = (ys[i] - ys[j]).toDouble()
            val da2 = dxa * dxa + dya * dya
            if (!(da2 >= minD2)) continue                      // (NaN: behind the turn's picture)
            val dxb = (pbx[i] - pbx[j]).toDouble()
            val dyb = (pby[i] - pby[j]).toDouble()
            ratios[c++] = sqrt((dxb * dxb + dyb * dyb) / da2)
        }
        if (c < ZOOM_PAIRS / 4) return 1.0
        java.util.Arrays.sort(ratios, 0, c)
        val s = if (c % 2 == 1) ratios[c / 2] else 0.5 * (ratios[c / 2 - 1] + ratios[c / 2])
        if (!(s >= 1.0 / maxZoom && s <= maxZoom)) return 1.0
        return if (abs(kotlin.math.ln(s)) < ZOOM_SNAP) 1.0 else s
    }

    /** The live end of each pair, the zoom s taken out (about the picture's middle), as a bearing. */
    private fun liveBearings(n: Int, s: Double, f: Double) {
        val cx = w / 2.0 - 0.5
        val cy = h / 2.0 - 0.5
        for (i in 0 until n) {
            bearing((cx + (pbx[i] - cx) / s).toFloat(), (cy + (pby[i] - cy) / s).toFloat(), f, bx, by, bz, i)
        }
    }

    /**
     * hr (a turn's homography) with the zoom about the picture's middle on top that takes the
     * pairs best to where they were found, from s0: least squares on the pairs it takes within
     * thr, with a free shift (a turn found a hair off shifts the picture; on corners all to one
     * side that read as a zoom and shook the grids), and only as much of it as the pairs show
     * clearly (ZOOM_SIG standard errors are taken off).  hr itself when no zoom can be told.
     */
    private fun zoomed(hr: DoubleArray?, n: Int, s0: Double, thr: Double, maxZoom: Double): DoubleArray? {
        if (hr == null) return null
        val cx = w / 2.0 - 0.5
        val cy = h / 2.0 - 0.5
        val thr2 = thr * thr
        val minR = ZOOM_MIN_R * w
        var s = s0
        var tx = 0.0
        var ty = 0.0
        var sig = Double.NaN
        for (round in 0 until 2) {
            // the pairs the zoom and shift so far take within thr
            var c = 0
            var mrx = 0.0
            var mry = 0.0
            var mox = 0.0
            var moy = 0.0
            for (i in 0 until n) {
                if (!Homog.map(hr, pax[i].toDouble(), pay[i].toDouble(), zq)) continue
                val rx = zq[0] - cx
                val ry = zq[1] - cy
                val ox = pbx[i] - cx
                val oy = pby[i] - cy
                val ex = ox - s * rx - tx
                val ey = oy - s * ry - ty
                if (ex * ex + ey * ey > thr2) continue
                hIdx[c++] = i
                mrx += rx; mry += ry; mox += ox; moy += oy
            }
            if (c < MIN_PAIRS) break
            mrx /= c; mry /= c; mox /= c; moy /= c
            var num = 0.0
            var den = 0.0
            for (j in 0 until c) {
                val i = hIdx[j]
                Homog.map(hr, pax[i].toDouble(), pay[i].toDouble(), zq)
                val rx = zq[0] - cx - mrx
                val ry = zq[1] - cy - mry
                num += rx * (pbx[i] - cx - mox) + ry * (pby[i] - cy - moy)
                den += rx * rx + ry * ry
            }
            if (den < c * minR * minR) break                // all bunched up: no zoom can be told
            val sn = num / den
            val txn = mox - sn * mrx
            val tyn = moy - sn * mry
            var e2 = 0.0
            for (j in 0 until c) {
                val i = hIdx[j]
                Homog.map(hr, pax[i].toDouble(), pay[i].toDouble(), zq)
                val ex = pbx[i] - cx - sn * (zq[0] - cx) - txn
                val ey = pby[i] - cy - sn * (zq[1] - cy) - tyn
                e2 += ex * ex + ey * ey
            }
            s = sn
            tx = txn
            ty = tyn
            sig = sqrt(e2 / max(1, 2 * c - 3) / den)
        }
        if (sig.isNaN() || !(s >= 1.0 / maxZoom && s <= maxZoom)) return hr
        val l = kotlin.math.ln(s)
        val keep = abs(l) - ZOOM_SIG * sig
        if (keep <= 0.0) return hr
        val sz = kotlin.math.exp(if (l > 0) keep else -keep)
        val z = doubleArrayOf(sz, 0.0, cx * (1.0 - sz), 0.0, sz, cy * (1.0 - sz), 0.0, 0.0, 1.0)
        val hz = Homog.mulN(z, hr) ?: return hr
        return if (Homog.valid(hz, w, h)) hz else hr
    }

    /** Every view moves on with the picture's motion f (reference -> this frame). */
    private fun moveTracks(f: DoubleArray) {
        for (k in keyframes) {
            k.h = k.h?.let { Homog.mulN(f, it) }?.takeIf { Homog.valid(it, w, h) }
            k.tent = k.tent?.let { Homog.mulN(f, it) }?.takeIf { Homog.valid(it, w, h) }
        }
    }

    private fun dropTracks() {
        for (k in keyframes) {
            k.h = null
            k.tent = null
        }
    }

    /**
     * A view measured in this frame at hm: the PC's correction (_correct_tracks).  Close
     * to where it is followed: glide there (no jumps, no drift).  Far off or not followed:
     * taken only when the next frame agrees (a repeated pattern can fool one measurement).
     */
    private fun correctTrack(k: Keyframe, hm: DoubleArray) {
        if (!Homog.valid(hm, w, h)) return
        val cur = k.h
        val d = if (cur != null) Homog.dist(cur, hm, w, h) else Double.MAX_VALUE
        if (cur != null && d <= 0.08 * w) {
            var g = if (d <= 0.02 * w) TRACK_GAIN else 0.25
            g = min(g, TRACK_STEP * w / max(d, 1e-6))
            k.h = Homog.blend(cur, hm, g, w, h)?.takeIf { Homog.valid(it, w, h) } ?: cur
            k.tent = null
        } else {
            val t = k.tent
            if (t != null && Homog.dist(t, hm, w, h) <= 0.04 * w) {
                k.h = hm
                k.tent = null
            } else {
                k.tent = hm
            }
        }
    }

    /**
     * One more view measured this frame (besides the nearest one): a view found again that
     * waits for a second look first, else the drawn views in turn, so every grid on the
     * screen stays exactly on what it shows.
     */
    private fun refineOneView(f: Double) {
        var pick: Keyframe? = null
        for (i in keyframes.indices.reversed()) {
            val k = keyframes[i]
            if (k.tent != null && k.id != measuredId) {
                pick = k
                break
            }
        }
        if (pick == null && drawnIds.isNotEmpty()) {
            for (j in drawnIds.indices) {
                val id = drawnIds[(refineTurn + j) % drawnIds.size]
                if (id == measuredId) continue
                pick = keyframes.firstOrNull { it.id == id && it.h != null }
                if (pick != null) {
                    refineTurn = (refineTurn + j + 1) % drawnIds.size
                    break
                }
            }
        }
        val k = pick ?: return
        val keep = inliers
        measure(k, rot, f, MIN_KF_INLIERS, REFINE_PTS, false)
        // where it was followed to did not work out (it drifted while little could be measured):
        // from where the turn puts it instead, then it is put right (two frames that agree)
        if (measH == null && k.h != null) measure(k, rot, f, MIN_KF_INLIERS, REFINE_PTS, false, useTrack = false)
        inliers = keep
        measH?.let { correctTrack(k, it) }
    }

    /**
     * The views to draw, the PC's way: the oldest on top, a newer one only where it adds
     * to what the older ones cover (a new view never paints over the grid already seen),
     * at most MESH_LAYERS.  Coverage on a coarse grid of the live picture.
     */
    private fun pickDrawn(): IntArray {
        cover.fill(false)
        val out = ArrayList<Int>()
        for (k in keyframes) {
            if (out.size >= MESH_LAYERS) break
            val hk = k.h ?: continue
            val q = Homog.quad(hk, w, h) ?: continue
            var x0 = Double.MAX_VALUE
            var x1 = -Double.MAX_VALUE
            var y0 = Double.MAX_VALUE
            var y1 = -Double.MAX_VALUE
            for (c in 0..3) {
                x0 = min(x0, q[2 * c]); x1 = max(x1, q[2 * c])
                y0 = min(y0, q[2 * c + 1]); y1 = max(y1, q[2 * c + 1])
            }
            val cw = w.toDouble() / COVER_W
            val ch = h.toDouble() / COVER_H
            val cx0 = max(0, ((x0 + 0.5) / cw).toInt())
            val cx1 = min(COVER_W - 1, ((x1 + 0.5) / cw).toInt())
            val cy0 = max(0, ((y0 + 0.5) / ch).toInt())
            val cy1 = min(COVER_H - 1, ((y1 + 0.5) / ch).toInt())
            if (cx0 > cx1 || cy0 > cy1) continue
            var adds = 0
            var any = false
            coverNew.fill(false)
            for (cy in cy0..cy1) for (cx in cx0..cx1) {
                if (!inside(q, (cx + 0.5) * cw - 0.5, (cy + 0.5) * ch - 0.5)) continue
                any = true
                val i = cy * COVER_W + cx
                if (!cover[i]) {
                    coverNew[i] = true
                    adds++
                }
            }
            // (a view drawn last frame stays with less: no flicker between two views' grids)
            val needs = if (k.id in drawnIds) KEEP_DRAWN else ADD_DRAWN
            if (adds >= needs * COVER_W * COVER_H || (out.isEmpty() && any)) {
                out.add(k.id)
                for (i in cover.indices) if (coverNew[i]) cover[i] = true
            }
        }
        return out.toIntArray()
    }

    /** (x, y) inside the convex quad q (either winding). */
    private fun inside(q: DoubleArray, x: Double, y: Double): Boolean {
        var pos = false
        var neg = false
        for (c in 0..3) {
            val x0 = q[2 * c]
            val y0 = q[2 * c + 1]
            val x1 = q[(2 * c + 2) % 8]
            val y1 = q[(2 * c + 3) % 8]
            val cr = (x1 - x0) * (y - y0) - (y1 - y0) * (x - x0)
            if (cr > 0) pos = true else if (cr < 0) neg = true
            if (pos && neg) return false
        }
        return true
    }

    /** The views in sight, for drawing (this frame's; the next frame replaces them). */
    private fun publishTracks(tNs: Long) {
        drawnIds = pickDrawn()
        val items = ArrayList<Track>()
        for (k in keyframes) {
            val hk = k.h ?: continue
            val q = Homog.quad(hk, w, h) ?: continue
            var x0 = Double.MAX_VALUE
            var x1 = -Double.MAX_VALUE
            var y0 = Double.MAX_VALUE
            var y1 = -Double.MAX_VALUE
            for (c in 0..3) {
                x0 = min(x0, q[2 * c]); x1 = max(x1, q[2 * c])
                y0 = min(y0, q[2 * c + 1]); y1 = max(y1, q[2 * c + 1])
            }
            if (x1 < -0.5 || y1 < -0.5 || x0 > w - 0.5 || y0 > h - 0.5) continue     // out of sight
            items.add(Track(k.id, hk.copyOf(), k.id in drawnIds))
        }
        tracks = Tracks(tNs, w, h, items, rot.copyOf(), omega.copyOf())
    }

    // ================================================================ keyframes
    private fun pyramidOf(k: Keyframe): Pyramid {
        kfCache.remove(k.id)?.let {
            kfCache[k.id] = it                  // most recently used last
            return it
        }
        val p = Pyramid(w, h)
        p.build(k.gray)
        kfCache[k.id] = p
        trimCache()
        return p
    }

    private fun trimCache() {
        while (kfCache.size > KF_CACHE) kfCache.remove(kfCache.keys.first())
    }

    /**
     * The rotation measured against keyframe k, starting from where its corners should be
     * now (where the view lies in the picture when that is known, else from `guess`,
     * camera-to-world), or null.  Also where the view lies now (`measH`, or null).
     */
    private fun measure(k: Keyframe, guess: DoubleArray, f: Double, minIn: Int, maxPts: Int = KF_PTS,
                        wantRot: Boolean = true, useTrack: Boolean = true, same: Boolean = false): DoubleArray? {
        measH = null
        if (same) {
            sameN = 0
            sameOk = 0
        }
        val kp = pyramidOf(k)
        val hk = if (useTrack) k.h else null
        val mp = Rot.mul(Rot.t(guess), k.rot)          // keyframe camera -> camera now
        val step = max(1, (k.n + maxPts - 1) / maxPts)
        val q = DoubleArray(2)
        var n = 0
        var i = 0
        while (i < k.n) {
            val u: Float
            val v: Float
            if (hk != null) {
                if (!Homog.map(hk, k.xs[i].toDouble(), k.ys[i].toDouble(), q)) {
                    i += step
                    continue
                }
                u = q[0].toFloat()
                v = q[1].toFloat()
            } else {
                bearing(k.xs[i], k.ys[i], f, ax, ay, az, 0)
                val x = mp[0] * ax[0] + mp[1] * ay[0] + mp[2] * az[0]
                val y = mp[3] * ax[0] + mp[4] * ay[0] + mp[5] * az[0]
                val z = mp[6] * ax[0] + mp[7] * ay[0] + mp[8] * az[0]
                if (z < 0.3) {
                    i += step
                    continue
                }
                u = (f * x / z + w / 2.0 - 0.5).toFloat()
                v = (f * y / z + h / 2.0 - 0.5).toFloat()
            }
            if (u >= EDGE && v >= EDGE && u <= w - 1 - EDGE && v <= h - 1 - EDGE) {
                inX[n] = k.xs[i]
                inY[n] = k.ys[i]
                gdx[n] = u - k.xs[i]
                gdy[n] = v - k.ys[i]
                n++
            }
            i += step
        }
        if (same) sameN = n
        if (n < minIn) return null
        flow(kp, cur, n, inX, inY, gdx, gdy, outX, outY, ok, 2)
        var m = 0
        for (j in 0 until n) if (ok[j]) {
            bearing(inX[j], inY[j], f, ax, ay, az, m)
            bearing(outX[j], outY[j], f, bx, by, bz, m)
            pax[m] = inX[j]
            pay[m] = inY[j]
            pbx[m] = outX[j]
            pby[m] = outY[j]
            m++
        }
        // where the view lies in this picture, whatever the scanner did since it was taken:
        // the turn's placement unless the full homography explains clearly more (it moved)
        val thrK = THR_KF_H_PX * w / 320.0
        val need = max(minIn, (0.35 * m).roundToInt())
        val hf = Homog.ransac(pax, pay, pbx, pby, m, thrK, H_ITERS, rng, hIdx)
        if (same && hf != null) sameOk = Homog.inliers(hf.h, pax, pay, pbx, pby, m, SAME_PX * w / 320.0, null)
        val full = hf?.takeIf { it.inliers >= max(need, FULL_MIN_KF) && Homog.valid(it.h, w, h) && spread(it.h, m, thrK) }
        // walked closer or back since the view: the zoom (against where the turn alone puts its
        // corners, so a turn's own stretching at the sides is not taken for one) out of the turn
        val s0 = zoomGuess(m, Homog.ofRotation(mp, f, w, h), KF_ZOOM)
        if (s0 != 1.0) liveBearings(m, s0, f)
        val r = solve(m, THR_KF_PX / f)
        val rOk = r != null && inliers >= minIn
        val hr = if (rOk) zoomed(Homog.ofRotation(r!!, f, w, h), m, s0, thrK, KF_ZOOM)?.takeIf {
            Homog.valid(it, w, h) && Homog.inliers(it, pax, pay, pbx, pby, m, thrK, null) >= need
        } else null
        measH = pick(hr, full, m, thrK)
        if (!wantRot || !rOk) return null
        return Rot.mul(k.rot, Rot.t(r!!))
    }

    private var measuredId = -1
    private var sameN = 0                       // the last sameness measure: corners in sight ...
    private var sameOk = 0                      // ... and found where one plane's motion puts them

    /** The newest view's sameness (see `sameness`), every other sharp frame while it is followed. */
    private fun measureSameness(f: Double) {
        val k = keyframes.lastOrNull() ?: return
        if (k.h == null) {                              // not followed in the picture now: not known
            sameness = Double.NaN
            samenessId = k.id
            return
        }
        if (frameNo % 2L == 1L || sharp < SAME_SHARP) return        // (blur loses corners: not a new view)
        val keep = inliers
        measure(k, rot, f, MIN_KF_INLIERS, KF_PTS, wantRot = false, same = true)
        inliers = keep
        if (sameN < SAME_MIN_PTS) {                     // too little of it in sight to tell
            sameness = Double.NaN
            samenessId = k.id
            return
        }
        val s = sameOk.toDouble() / sameN
        if (k.baseN < SAME_BASE_N) {
            k.base = max(k.base, s)
            k.baseN++
        }
        k.sameEma = if (k.sameEma.isNaN()) s else k.sameEma + SAME_GAIN * (s - k.sameEma)
        sameness = if (k.baseN < SAME_BASE_N) Double.NaN else (k.sameEma / max(k.base, SAME_MIN_BASE)).coerceIn(0.0, 1.0)
        samenessId = k.id
    }

    /** Pull the pose toward the nearest view in sight. True when a view was found. */
    private fun correctWithKeyframes(f: Double, moved: Boolean): Boolean {
        measuredId = -1
        val fwd = doubleArrayOf(rot[2], rot[5], rot[8])
        var best: Keyframe? = null
        var bestCos = kotlin.math.cos(Math.toRadians(hfovDeg * 0.55))
        for (k in keyframes) {
            val c = fwd[0] * k.rot[2] + fwd[1] * k.rot[5] + fwd[2] * k.rot[8]
            if (c > bestCos) {
                bestCos = c
                best = k
            }
        }
        val k = best ?: return false
        val keep = inliers
        var meas = measure(k, rot, f, MIN_KF_INLIERS)
        // where the view was followed to did not work out (it drifted while nothing could be
        // measured): start from where the turn puts it instead
        if (measH == null && k.h != null) meas = measure(k, rot, f, MIN_KF_INLIERS, useTrack = false)
        measuredId = k.id
        if (moved) measH?.let { correctTrack(k, it) }     // (only when this frame's motion is known)
        if (meas == null) {
            inliers = keep
            return false
        }
        val err = Rot.diffDeg(meas, rot)
        if (state == State.LOST || err < 8.0) {
            rot = if (state == State.LOST || !moved) meas else Rot.toward(rot, meas, if (err < 1.0) 0.06 else 0.25)
            rot = Rot.clean(rot)
            state = State.TRACKING
            disagree = null
            inliers = keep
            return true
        }
        // far off: only when the next frames agree (a repeated pattern can fool one)
        val d = disagree
        if (d != null && Rot.diffDeg(d, meas) < 3.0) {
            if (++disagreeN >= 3) {
                rot = Rot.clean(meas)
                disagree = null
            }
        } else {
            disagree = meas
            disagreeN = 1
        }
        inliers = keep
        return false
    }

    /** Lost: compare the frame with every view at a range of shifts; the best match sets the pose. */
    private fun relocalize(f: Double) {
        val l = Pyramid.LEVELS - 1
        val tw = cur.w[l]
        val th = cur.h[l]
        val ranked = ArrayList<Pair<Float, Keyframe>>()
        val s = IntArray(2)
        // a share of the views each time (a long scan has many): all are seen within a second
        val nk = keyframes.size
        for (j in 0 until min(nk, RELOC_PER_FRAME)) {
            val k = keyframes[(relocCursor + j) % nk]
            val sc = coarseShift(k.thumb, cur.img[l], tw, th, 0, 0, RELOC_R, s)
            if (sc.first < sc.second * 0.7f) ranked.add(sc.first to k)
        }
        relocCursor = (relocCursor + RELOC_PER_FRAME) % max(1, nk)
        ranked.sortBy { it.first }
        for ((_, k) in ranked.take(3)) {
            coarseShift(k.thumb, cur.img[l], tw, th, 0, 0, RELOC_R, s)
            // the shift as a turn from the view's own pose: a starting guess for the flow
            val sx = s[0] * (1 shl l) / f
            val sy = s[1] * (1 shl l) / f
            val turn = Rot.exp(doubleArrayOf(-sy, sx, 0.0))      // small angles: y shift = tilt, x = turn
            val guess = Rot.mul(k.rot, Rot.t(turn))
            val meas = measure(k, guess, f, MIN_RELOC_INLIERS, useTrack = false) ?: continue
            rot = Rot.clean(meas)
            state = State.TRACKING
            reason = ""
            smoother.reset()
            return
        }
    }

    // ================================================================ corners
    /** The strongest corners (Shi-Tomasi), one per grid cell. */
    private fun detect(p: Pyramid, xs: FloatArray, ys: FloatArray, max: Int): Int {
        val ww = p.w[0]
        val hh = p.h[0]
        val gx = p.gx[0]
        val gy = p.gy[0]
        for (i in 0 until ww * hh) {
            sxx[i] = gx[i] * gx[i]
            syy[i] = gy[i] * gy[i]
            sxy[i] = gx[i] * gy[i]
        }
        box3(sxx, ww, hh)
        box3(syy, ww, hh)
        box3(sxy, ww, hh)
        var top = 0f
        for (i in 0 until ww * hh) {
            val a = sxx[i]
            val c = syy[i]
            val b = sxy[i]
            val e = 0.5f * (a + c) - sqrt(0.25f * (a - c) * (a - c) + b * b)
            tmp[i] = e
            if (e > top) top = e
        }
        val thr = max(MIN_CORNER, 0.02f * top)
        val cell = max(10, ww / 20)
        var n = 0
        var cy = EDGE.toInt()
        while (cy < hh - EDGE && n < max) {
            var cx = EDGE.toInt()
            while (cx < ww - EDGE && n < max) {
                var be = thr
                var bi = -1
                val y1 = min(hh - EDGE.toInt(), cy + cell)
                val x1 = min(ww - EDGE.toInt(), cx + cell)
                for (y in cy until y1) {
                    val r = y * ww
                    for (x in cx until x1) if (tmp[r + x] > be) {
                        be = tmp[r + x]
                        bi = r + x
                    }
                }
                if (bi >= 0) {
                    xs[n] = (bi % ww).toFloat()
                    ys[n] = (bi / ww).toFloat()
                    n++
                }
                cx += cell
            }
            cy += cell
        }
        return n
    }

    private fun box3(a: FloatArray, ww: Int, hh: Int) {
        for (y in 0 until hh) {
            val r = y * ww
            tmp[r] = a[r] + a[r + 1]
            for (x in 1 until ww - 1) tmp[r + x] = a[r + x - 1] + a[r + x] + a[r + x + 1]
            tmp[r + ww - 1] = a[r + ww - 2] + a[r + ww - 1]
        }
        for (x in 0 until ww) {
            a[x] = tmp[x] + tmp[ww + x]
            a[(hh - 1) * ww + x] = tmp[(hh - 2) * ww + x] + tmp[(hh - 1) * ww + x]
        }
        for (y in 1 until hh - 1) {
            val r = y * ww
            for (x in 0 until ww) a[r + x] = tmp[r - ww + x] + tmp[r + x] + tmp[r + ww + x]
        }
    }

    // ================================================================ optical flow
    /**
     * Pyramidal Lucas-Kanade: corners (xs, ys) of `a` into `b`, each starting from its
     * guessed displacement; level `top` down to full size.  Results in (ox, oy), ok.
     */
    private fun flow(a: Pyramid, b: Pyramid, n: Int, xs: FloatArray, ys: FloatArray, gx0: FloatArray,
                     gy0: FloatArray, ox: FloatArray, oy: FloatArray, okOut: BooleanArray, top: Int) {
        for (i in 0 until n) {
            val sc = 1 shl top
            var dx = gx0[i] / sc
            var dy = gy0[i] / sc
            var good = true
            var resid = 0f
            for (l in top downTo 0) {
                val s = 1f / (1 shl l)
                val px = (xs[i] + 0.5f) * s - 0.5f
                val py = (ys[i] + 0.5f) * s - 0.5f
                val lw = a.w[l]
                val lh = a.h[l]
                val ai = a.img[l]
                val agx = a.gx[l]
                val agy = a.gy[l]
                // the template and its gradients around the corner
                var g11 = 0f
                var g12 = 0f
                var g22 = 0f
                var k = 0
                for (wy in -WIN..WIN) for (wx in -WIN..WIN) {
                    val xx = px + wx
                    val yy = py + wy
                    tT[k] = sample(ai, lw, lh, xx, yy)
                    val ix = sample(agx, lw, lh, xx, yy)
                    val iy = sample(agy, lw, lh, xx, yy)
                    tX[k] = ix
                    tY[k] = iy
                    g11 += ix * ix
                    g12 += ix * iy
                    g22 += iy * iy
                    k++
                }
                val det = g11 * g22 - g12 * g12
                val minEig = 0.5f * (g11 + g22) - sqrt(0.25f * (g11 - g22) * (g11 - g22) + g12 * g12)
                if (minEig < MIN_EIG * WIN_N || det <= 0f) {
                    if (l == 0) good = false
                    if (l > 0) {
                        dx *= 2f
                        dy *= 2f
                    }
                    continue
                }
                val bi = b.img[l]
                for (it in 0 until LK_ITERS) {
                    var ex = 0f
                    var ey = 0f
                    var ea = 0f
                    val cx = px + dx
                    val cy = py + dy
                    val fast = cx - WIN >= 0f && cy - WIN >= 0f && cx + WIN < lw - 1 && cy + WIN < lh - 1
                    if (fast) {
                        // every window sample has the same fractions: four weights for all
                        val ix0 = cx.toInt()
                        val iy0 = cy.toInt()
                        val fx = cx - ix0
                        val fy = cy - iy0
                        val w00 = (1 - fx) * (1 - fy)
                        val w10 = fx * (1 - fy)
                        val w01 = (1 - fx) * fy
                        val w11 = fx * fy
                        k = 0
                        for (wy in -WIN..WIN) {
                            var o = (iy0 + wy) * lw + ix0 - WIN
                            for (wx in -WIN..WIN) {
                                val j = w00 * bi[o] + w10 * bi[o + 1] + w01 * bi[o + lw] + w11 * bi[o + lw + 1]
                                val e = tT[k] - j
                                ex += e * tX[k]
                                ey += e * tY[k]
                                ea += abs(e)
                                k++
                                o++
                            }
                        }
                    } else {
                        k = 0
                        for (wy in -WIN..WIN) for (wx in -WIN..WIN) {
                            val e = tT[k] - sample(bi, lw, lh, cx + wx, cy + wy)
                            ex += e * tX[k]
                            ey += e * tY[k]
                            ea += abs(e)
                            k++
                        }
                    }
                    val ux = (g22 * ex - g12 * ey) / det
                    val uy = (g11 * ey - g12 * ex) / det
                    dx += ux
                    dy += uy
                    resid = ea / WIN_N
                    if (ux * ux + uy * uy < 1e-4f) break
                }
                if (l > 0) {
                    dx *= 2f
                    dy *= 2f
                }
            }
            val fx = xs[i] + dx
            val fy = ys[i] + dy
            ox[i] = fx
            oy[i] = fy
            okOut[i] = good && resid < MAX_RESIDUAL && fx >= EDGE && fy >= EDGE &&
                fx <= w - 1 - EDGE && fy <= h - 1 - EDGE && !fx.isNaN() && !fy.isNaN() &&
                similar(b.img[0], fx, fy)         // the same pattern there (noise is not)
        }
    }

    /** The template of the last flow (level 0) and the window at (x, y) of `img` look alike. */
    private fun similar(img: FloatArray, x: Float, y: Float): Boolean {
        var st = 0f
        var sj = 0f
        var stt = 0f
        var sjj = 0f
        var stj = 0f
        var k = 0
        for (wy in -WIN..WIN) for (wx in -WIN..WIN) {
            val t = tT[k++]
            val j = sample(img, w, h, x + wx, y + wy)
            st += t
            sj += j
            stt += t * t
            sjj += j * j
            stj += t * j
        }
        val n = WIN_N.toFloat()
        val ct = stt - st * st / n
        val cj = sjj - sj * sj / n
        if (ct <= 1e-3f || cj <= 1e-3f) return false
        return (stj - st * sj / n) / sqrt(ct * cj) > MIN_NCC
    }

    // ================================================================ rotation from matches
    private fun bearing(x: Float, y: Float, f: Double, ox: DoubleArray, oy: DoubleArray, oz: DoubleArray, i: Int) {
        val u = (x + 0.5 - w / 2.0) / f
        val v = (y + 0.5 - h / 2.0) / f
        val n = sqrt(u * u + v * v + 1.0)
        ox[i] = u / n
        oy[i] = v / n
        oz[i] = 1.0 / n
    }

    /** The rotation M with M a_i = b_i for most pairs (RANSAC + Horn); sets `inliers`. */
    private fun solve(n: Int, thr: Double): DoubleArray? {
        inliers = 0
        if (n < MIN_PAIRS) return null
        val thr2 = thr * thr
        var best: DoubleArray? = null
        var bestN = 0
        for (it in 0 until RANSAC_ITERS) {
            val i = rng.nextInt(n)
            var j = rng.nextInt(n - 1)
            if (j >= i) j++
            val m = triad(i, j) ?: continue
            var c = 0
            for (q in 0 until n) if (err2(m, q) < thr2) c++
            if (c > bestN) {
                bestN = c
                best = m
                if (c >= n * 0.92) break
            }
        }
        var m = best ?: return null
        for (round in 0 until 2) {
            var c = 0
            for (q in 0 until n) if (err2(m, q) < thr2) idx[c++] = q
            if (c < MIN_PAIRS) return null
            m = Rot.horn(ax, ay, az, bx, by, bz, idx, c) ?: return null
        }
        var c = 0
        for (q in 0 until n) if (err2(m, q) < thr2) c++
        inliers = c
        return if (c >= MIN_PAIRS) m else null
    }

    private fun err2(m: DoubleArray, q: Int): Double {
        val x = m[0] * ax[q] + m[1] * ay[q] + m[2] * az[q] - bx[q]
        val y = m[3] * ax[q] + m[4] * ay[q] + m[5] * az[q] - by[q]
        val z = m[6] * ax[q] + m[7] * ay[q] + m[8] * az[q] - bz[q]
        return x * x + y * y + z * z
    }

    /** The rotation taking a_i exactly to b_i and the plane of (a_i, a_j) to that of (b_i, b_j). */
    private fun triad(i: Int, j: Int): DoubleArray? {
        // a frame from each pair
        var c1x = ay[i] * az[j] - az[i] * ay[j]
        var c1y = az[i] * ax[j] - ax[i] * az[j]
        var c1z = ax[i] * ay[j] - ay[i] * ax[j]
        var c2x = by[i] * bz[j] - bz[i] * by[j]
        var c2y = bz[i] * bx[j] - bx[i] * bz[j]
        var c2z = bx[i] * by[j] - by[i] * bx[j]
        val n1 = sqrt(c1x * c1x + c1y * c1y + c1z * c1z)
        val n2 = sqrt(c2x * c2x + c2y * c2y + c2z * c2z)
        if (n1 < 0.026 || n2 < 0.026) return null           // closer than 1.5 degrees
        c1x /= n1; c1y /= n1; c1z /= n1
        c2x /= n2; c2y /= n2; c2z /= n2
        val d1x = ay[i] * c1z - az[i] * c1y
        val d1y = az[i] * c1x - ax[i] * c1z
        val d1z = ax[i] * c1y - ay[i] * c1x
        val d2x = by[i] * c2z - bz[i] * c2y
        val d2y = bz[i] * c2x - bx[i] * c2z
        val d2z = bx[i] * c2y - by[i] * c2x
        return doubleArrayOf(
            bx[i] * ax[i] + c2x * c1x + d2x * d1x, bx[i] * ay[i] + c2x * c1y + d2x * d1y, bx[i] * az[i] + c2x * c1z + d2x * d1z,
            by[i] * ax[i] + c2y * c1x + d2y * d1x, by[i] * ay[i] + c2y * c1y + d2y * d1y, by[i] * az[i] + c2y * c1z + d2y * d1z,
            bz[i] * ax[i] + c2z * c1x + d2z * d1x, bz[i] * ay[i] + c2z * c1y + d2z * d1y, bz[i] * az[i] + c2z * c1z + d2z * d1z)
    }

    companion object {
        const val MAX_PTS = 220
        const val KF_PTS = 160
        const val WIN = 4
        const val WIN_N = (2 * WIN + 1) * (2 * WIN + 1)
        const val LK_ITERS = 10
        const val MIN_EIG = 2.0f              // per window pixel, on frames evened out to spread 48
        const val MIN_CORNER = 60f            // 3x3 structure tensor, same units
        const val MAX_RESIDUAL = 22f
        const val MIN_NCC = 0.8f
        const val EDGE = 6f
        const val MIN_PAIRS = 10
        const val MIN_KF_INLIERS = 18
        const val MIN_RELOC_INLIERS = 24
        const val RANSAC_ITERS = 64
        const val THR_PX = 2.5
        const val THR_KF_PX = 3.0
        const val SHIFT_R = 8
        const val RELOC_R = 12
        const val RELOC_PER_FRAME = 16
        const val LOST_AFTER_S = 0.35
        const val RESUME_FRAMES = 6               // frames followed in a row after a loss: tracking again
        const val ZERO_PREF = 0.8                 // a global shift beats standing still only by this much
        const val REF_KEEP_S = 0.5
        const val LEAD_S = 0.02               // the live picture's own way to the screen, past the frame's time
        const val MAX_LEAD_S = 0.1            // the drawn pose is moved on this far at most
        const val KNOWN_FOR_NS = 250_000_000L // motion unknown longer: no moving on (and the speed starts afresh)
        const val OMEGA_GAIN = 0.5            // the turning speed follows each measured frame this much
        const val MAX_OMEGA = 6.0             // rad/s (a fast whip of the hand)
        const val MAX_KEYFRAMES = 160
        const val KF_CACHE = 6
        // the views in the live picture (the PC's values, scanner/pose_assist.py)
        const val THR_H_PX = 1.3              // frame to frame (at 320 px wide)
        const val THR_KF_H_PX = 2.0           // against a view
        const val H_ITERS = 80
        const val REFINE_PTS = 90             // corners of a view measured for its place alone
        // sameness (1.1.9.3): a corner counts as the same when one plane's motion puts it within
        // SAME_PX (at 320 px wide: about 2 degrees of parallax); judged on SAME_MIN_PTS corners in
        // sight at least, against the best of its first SAME_BASE_N measures
        const val SAME_PX = 9.0
        const val SAME_MIN_PTS = 24
        const val SAME_BASE_N = 4
        const val SAME_GAIN = 0.35
        const val SAME_MIN_BASE = 0.3
        const val SAME_SHARP = 0.55
        const val TRACK_GAIN = 0.10           // how hard a measurement pulls a view's place (0..1)
        const val TRACK_STEP = 0.004          // ... moving it at most this share of the width a frame
        const val TRACK_LOST_NS = 800_000_000L // no motion known this long: the views' places are let go
        const val MESH_LAYERS = 4             // views whose grids are drawn at once
        const val ADD_DRAWN = 0.04            // a view is drawn when it adds this much of the picture ...
        const val KEEP_DRAWN = 0.015          // ... and stays drawn while it adds this much
        const val SPREAD = 0.33               // a homography from pairs spread less than this (each way) is not trusted
        const val FULL_MIN = 30               // the full homography frame to frame from this many agreeing corners
        const val FULL_MIN_KF = 30            // ... and against a view (else the turn's, three numbers)
        // the zoom: walking closer to or back from what is seen
        const val ZOOM_PAIRS = 96             // couples of pairs whose distances are compared
        const val ZOOM_MIN_D = 0.12           // ... at least this share of the width apart
        const val ZOOM_SNAP = 0.003           // ln: a smaller guess is taken for none (the turn alone is found)
        const val ZOOM_MIN_R = 0.12           // the pairs fitted spread this far (share of the width, on average)
        const val ZOOM_SIG = 3.0              // standard errors of the zoom taken off it (noise is no zoom)
        const val F2F_ZOOM = 1.15             // at most this much from one frame to the next
        const val F2F_UNZOOM = 0.012          // ln: a zoom from one frame to the next taken out before the turn
        const val KF_ZOOM = 3.0               // ... and against a view
        const val COVER_W = 32
        const val COVER_H = 18

        /** Bilinear sample, clamped to the image. */
        fun sample(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
            val xc = x.coerceIn(0f, w - 1.001f)
            val yc = y.coerceIn(0f, h - 1.001f)
            val x0 = xc.toInt()
            val y0 = yc.toInt()
            val fx = xc - x0
            val fy = yc - y0
            val i = y0 * w + x0
            val a = img[i]
            val b = img[i + 1]
            val c = img[i + w]
            val d = img[i + w + 1]
            return a + (b - a) * fx + (c - a) * fy + (a - b - c + d) * fx * fy
        }

        /**
         * The integer shift (dx, dy) laying `b` over `a` best (b(x + dx, y + dy) ~ a(x, y)),
         * searched within r of (cx, cy).  (best mean difference, mean over all shifts).
         */
        fun coarseShift(a: FloatArray, b: FloatArray, w: Int, h: Int, cx: Int, cy: Int, r: Int,
                        out: IntArray): Pair<Float, Float> {
            var best = Float.MAX_VALUE
            var sum = 0f
            var cnt = 0
            out[0] = cx
            out[1] = cy
            for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
                val x0 = max(0, -dx)
                val x1 = min(w, w - dx)
                val y0 = max(0, -dy)
                val y1 = min(h, h - dy)
                if ((x1 - x0) * 2 < w || (y1 - y0) * 2 < h) continue
                var s = 0f
                for (y in y0 until y1) {
                    var ia = y * w + x0
                    var ib = (y + dy) * w + x0 + dx
                    for (x in x0 until x1) {
                        s += abs(a[ia] - b[ib])
                        ia++
                        ib++
                    }
                }
                val sc = s / ((x1 - x0) * (y1 - y0))
                sum += sc
                cnt++
                if (sc < best) {
                    best = sc
                    out[0] = dx
                    out[1] = dy
                }
            }
            return best to (if (cnt > 0) sum / cnt else best)
        }
    }
}

/** One-Euro style steadying of the drawn pose: heavy while still (no shimmer), none while turning (no lag). */
class RotSmoother {
    private var r: DoubleArray? = null
    private var t = 0.0
    private var speed = 0.0

    fun reset() {
        r = null
        speed = 0.0
    }

    fun apply(target: DoubleArray, tS: Double): DoubleArray {
        val cur = r
        if (cur == null) {
            r = target.copyOf()
            t = tS
            return r!!
        }
        val dt = (tS - t).coerceIn(1e-3, 0.25)
        t = tS
        val d = Rot.log(Rot.mul(target, Rot.t(cur)))
        val ang = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        if (ang > Math.toRadians(25.0)) {
            r = target.copyOf()
            return r!!
        }
        speed += alpha(1.5, dt) * (ang / dt - speed)
        val a = alpha(STILL_HZ + RESPONSE * speed, dt)
        val next = Rot.mul(Rot.exp(doubleArrayOf(d[0] * a, d[1] * a, d[2] * a)), cur)
        r = next
        return next
    }

    private fun alpha(cutoff: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }

    companion object {
        const val STILL_HZ = 1.0
        const val RESPONSE = 600.0
    }
}
