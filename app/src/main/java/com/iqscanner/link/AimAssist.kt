package com.iqscanner.link

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A 3-D vector (world: Y up, gravity aligned, as motion tracking gives it). */
class V3(@JvmField val x: Double, @JvmField val y: Double, @JvmField val z: Double) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = V3(x * k, y * k, z * k)
    fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(x * x + y * y + z * z)
    fun unit(): V3 {
        val l = length()
        return if (l < 1e-12) V3(0.0, 0.0, -1.0) else V3(x / l, y / l, z / l)
    }

    companion object {
        val UP = V3(0.0, 1.0, 0.0)
    }
}

/** The angle between two directions, in degrees (allocation-free: it runs many times a frame). */
fun angleDeg(a: V3, b: V3): Double {
    val la = sqrt(a.x * a.x + a.y * a.y + a.z * a.z)
    val lb = sqrt(b.x * b.x + b.y * b.y + b.z * b.z)
    if (la < 1e-12 || lb < 1e-12) return 180.0
    return Math.toDegrees(acos(((a.x * b.x + a.y * b.y + a.z * b.z) / (la * lb)).coerceIn(-1.0, 1.0)))
}

/**
 * How much closer (or farther) the scanner is now than when it scanned what lies in the
 * middle of the live picture: of the scanned parts in sight (VisualTracker.Tracks, each
 * one's place in the live picture), the one scanned from the most similar distance.
 * `lnScale` > 0: closer (its detail shows bigger now), < 0: farther; NaN when nothing
 * scanned covers the middle of the picture.  `ids`: all the scanned parts in sight.
 *
 * The motion tracking follows turns only (the scanner's position stays put), so walking
 * up to a wall looked like standing still: nothing new was scanned however close one went.
 * The live picture against each part's own picture tells it: a homography's local scale.
 */
class Closeness(@JvmField val lnScale: Double, @JvmField val id: Int, @JvmField val ids: IntArray) {
    companion object {
        /** From the frame's tracks (null: none this frame, nothing is known); hfovDeg: the scanner's. */
        fun of(t: VisualTracker.Tracks?, hfovDeg: Double): Closeness? {
            if (t == null) return null
            val w = t.w.toDouble()
            val h = t.h.toDouble()
            val cx = (w - 1.0) / 2.0
            val cy = (h - 1.0) / 2.0
            val f = (w / 2.0) / kotlin.math.tan(Math.toRadians(hfovDeg.coerceIn(20.0, 150.0) / 2.0))
            val q = DoubleArray(2)
            var best = Double.NaN
            var bestId = -1
            val ids = IntArray(t.items.size)
            for ((n, it) in t.items.withIndex()) {
                ids[n] = it.id
                val hm = it.h
                var ln = Double.NaN
                // closer: the middle of the live picture lies well inside the part's picture
                val inv = Homog.inv(hm)
                if (inv != null && Homog.map(inv, cx, cy, q) && inBox(q, w, h)) {
                    ln = lnScaleAt(hm, q[0], q[1]) + turnScale(q[0] - cx, q[1] - cy, f)
                }
                // farther: the middle of the part's picture lies well inside the live picture
                if (ln.isNaN() && Homog.map(hm, cx, cy, q) && inBox(q, w, h)) {
                    ln = lnScaleAt(hm, cx, cy) - turnScale(q[0] - cx, q[1] - cy, f)
                }
                if (ln.isNaN()) continue
                if (best.isNaN() || abs(ln) < abs(best)) {
                    best = ln
                    bestId = it.id
                }
            }
            return Closeness(best, bestId, ids)
        }

        /**
         * ln of how much bigger a turn alone shows things at (dx, dy) from the middle than in the
         * middle (a turn keeps how big things look as angles; on the flat picture they stretch
         * toward the sides: 1 / cos^3 of the angle off the middle, in area).  Taken out, a turn
         * toward the side of a part scanned is not taken for stepping back.
         */
        fun turnScale(dx: Double, dy: Double, f: Double): Double =
            0.75 * kotlin.math.ln(1.0 + (dx * dx + dy * dy) / (f * f))

        private fun inBox(q: DoubleArray, w: Double, h: Double) =
            q[0] >= MARGIN * w && q[0] <= (1.0 - MARGIN) * w && q[1] >= MARGIN * h && q[1] <= (1.0 - MARGIN) * h

        /**
         * ln of how much bigger hm (a part's picture -> the live picture) shows things around
         * the part's point (x, y): half the ln of its Jacobian's determinant.  NaN when it
         * flips or degenerates there.
         */
        fun lnScaleAt(hm: DoubleArray, x: Double, y: Double): Double {
            val s = hm[6] * x + hm[7] * y + hm[8]
            if (!(s > 1e-9)) return Double.NaN
            val u = (hm[0] * x + hm[1] * y + hm[2]) / s
            val v = (hm[3] * x + hm[4] * y + hm[5]) / s
            val a = (hm[0] - hm[6] * u) / s
            val b = (hm[1] - hm[7] * u) / s
            val c = (hm[3] - hm[6] * v) / s
            val d = (hm[4] - hm[7] * v) / s
            val det = a * d - b * c
            if (!(det > 1e-9) || det.isInfinite()) return Double.NaN
            return 0.5 * kotlin.math.ln(det)
        }

        const val MARGIN = 0.1
    }
}

/** Where the scanner points and how it is turned (from its own frames: VisualTracker). */
class ScanPose(@JvmField val fwd: V3, @JvmField val up: V3, @JvmField val right: V3, @JvmField val pos: V3) {
    /** A world direction in the scanner's frame: x right, y up, z forward. */
    fun toLocal(d: V3) = V3(d.dot(right), d.dot(up), d.dot(fwd))
}

/**
 * The phone's aim assist, the same as the PC's: rings of targets around the scanner
 * position (aim assist on), or a new view whenever the overlap with the views already
 * taken drops to the PC's threshold (free).  The words are the PC's.  The PC is the
 * master of the settings and of the scan (start, pause, re-scan); this class only
 * decides *when* to take a view.
 */
class AimAssist {
    // ---- settings (from the PC, read-only on the phone)
    @Volatile var guided = true
    @Volatile var overlapTrigger = 0.65
    @Volatile var hfovDeg = 64.0
    @Volatile var aspect = 16.0 / 9.0
    /** A new view when moving closer to (or back from) what is scanned (1.1.9; the user can turn it off). */
    @Volatile var distanceOn = true
    /** A new view when walking along a scene or around an object (1.1.9.3; the user can turn it off). */
    @Volatile var movingOn = true

    val vfovDeg: Double
        get() = Math.toDegrees(2.0 * kotlin.math.atan(kotlin.math.tan(Math.toRadians(hfovDeg / 2.0)) / aspect))

    class ViewRec(val pose: ScanPose, val tMs: Long, val number: Int)
    class Target(val dir: V3, val ring: Int, val yawDeg: Double, val pitchDeg: Double) {
        @Volatile var done = false
    }

    class Guide {
        var title = "READY TO SCAN"
        var sub = ""
        var tone = "info"                 // good | warn | bad | cover | aim | info
        var status = "idle"              // idle | start | aim | lock | steady | complete | covered | fast | capture | lost
        var lockProgress = 0.0           // 0..1 while holding on a target
        var overlap = -1.0               // overlap with the views so far (-1: none yet)
        var hint: String? = null         // TURN LEFT 41° ...
        var hintDx = 0.0                 // direction of the hint arrow (scanner frame)
        var hintDy = 0.0
    }

    val views = ArrayList<ViewRec>()
    /** x, y, z of each view's direction, for drawing (a new array on every change). */
    @Volatile var viewDirs = DoubleArray(0)
        private set
    @Volatile var targets: List<Target> = emptyList()
        private set
    @Volatile var next: Target? = null
        private set
    val guide = Guide()
    /** Changes whenever a view is added or the scan restarts. */
    @Volatile var version = 0
        private set
    /** Changes when the scan restarts (its views are other views, numbered from 1 again). */
    @Volatile var scan = 0
        private set

    private var lastFwd: V3? = null
    private var lastT = 0L
    @Volatile var speedDegS = 0.0
        private set
    private var steadyMs = 0L
    private var lockMs = 0L
    private var lastViewMs = -100000L
    private var spotStart = 0
    // a view decided here and not taken yet: the screen's thread takes it a moment later, and
    // until then no other view is decided (1.1.6 decided one on every frame meanwhile, and a
    // busy screen took ten views for one: the count went up by ten)
    private var pendingMs = 0L
    // ---- moving closer or stepping back (the same angle, another distance)
    private var zoomRun = 0                  // updates in a row at another distance
    private var zoomHoldId = 0               // a new view: no distance decision until it is found in the picture
    private var zoomHoldMs = 0L
    /** Views decided for another distance (closer or farther), this scan. */
    @Volatile var distanceViews = 0
        private set
    // ---- walking along or around (the same angle, another place)
    private var moveRun = 0                  // updates in a row looking different from the newest view
    /** Views decided for another place (walking along, or around an object), this scan. */
    @Volatile var movedViews = 0
        private set

    @Synchronized
    fun reset() {
        pendingMs = 0L
        zoomRun = 0
        zoomHoldId = 0
        distanceViews = 0
        moveRun = 0
        movedViews = 0
        views.clear()
        viewDirs = DoubleArray(0)
        targets = emptyList()
        next = null
        version++
        scan++
        steadyMs = 0
        lockMs = 0
        spotStart = 0
        lastViewMs = -100000L
    }

    /** "New spot": a fresh ring of targets around where the scanner points now (views kept). */
    @Synchronized
    fun newSpot(p: ScanPose?) {
        if (p == null) return
        spotStart = views.size
        targets = makeTargets(p.fwd)
        markTargetsNear(p.fwd)
        next = pickNext(p.fwd)
    }

    /**
     * One tracking update.  Returns the reason to take a view now ("anchor", "aim",
     * "auto", "closer", "wider", "moved") or null.  `tracking` false: no views (the pose
     * is unreliable); `sharp` false: the frame is blurred, the view waits for a sharp one;
     * `near`: the distance against the parts already scanned (this frame's, or null);
     * `same`: how much of view `sameId` still looks the same (VisualTracker.sameness).
     */
    @Synchronized
    fun update(p: ScanPose?, tMs: Long, scanning: Boolean, tracking: Boolean, sharp: Boolean = true,
               lostText: String = "", near: Closeness? = null, same: Double = Double.NaN, sameId: Int = 0): String? {
        val waiting = pendingMs != 0L && tMs - pendingMs in 0 until PENDING_MS
        if (!waiting) pendingMs = 0L
        val why = decide(p, tMs, scanning, tracking, sharp, lostText, waiting, near, same, sameId)
        if (why != null) {
            pendingMs = tMs                    // one view at a time: the next only once it is taken
            lastViewMs = tMs
            if (why == "closer" || why == "wider") distanceViews++
            if (why == "moved") movedViews++
        }
        return why
    }

    /** A view decided by update() was not taken after all (no scanner or no link): decide again. */
    @Synchronized
    fun viewSkipped() {
        pendingMs = 0L
    }

    private fun decide(p: ScanPose?, tMs: Long, scanning: Boolean, tracking: Boolean, sharp: Boolean,
                       lostText: String, waiting: Boolean, near: Closeness?, same: Double, sameId: Int): String? {
        val g = guide
        g.hint = null
        g.lockProgress = 0.0
        g.overlap = if (p != null && views.isNotEmpty()) overlap(p) else -1.0
        if (p == null || !tracking) {
            lastFwd = null
            steadyMs = 0
            lockMs = 0
            if (scanning) {
                g.status = "lost"
                g.title = "TRACKING LOST"
                g.sub = lostText.ifEmpty { "Turn back toward the scanned area" }
                g.tone = "bad"
            } else idle(g)
            return null
        }
        val dt = if (lastT == 0L) 0L else (tMs - lastT).coerceIn(0L, 200L)
        lastFwd?.let { if (dt > 0) speedDegS = 0.7 * speedDegS + 0.3 * angleDeg(it, p.fwd) * 1000.0 / dt }
        lastFwd = p.fwd
        lastT = tMs
        steadyMs = if (speedDegS < STEADY_DEG_S) steadyMs + dt else 0L
        if (!scanning) {
            idle(g)
            return null
        }
        val cooled = tMs - lastViewMs >= COOLDOWN_MS && !waiting
        // ---- the first view: hold still a moment
        if (views.isEmpty()) {
            g.status = "start"
            if (!sharp) {
                g.title = "TOO BLURRY"
                g.sub = "Hold the scanner steadier, or check the working distance"
                g.tone = "warn"
                return null
            }
            g.title = "POINT AT YOUR SUBJECT"
            g.sub = "Hold the scanner level  ·  the first steady moment anchors the scan"
            g.tone = "info"
            g.lockProgress = min(1.0, steadyMs / ANCHOR_MS.toDouble())
            return if (steadyMs >= ANCHOR_MS && cooled) "anchor" else null
        }
        // closer to (or farther from) what is already scanned: the same angle, new detail
        val z = distance(near, tMs, sharp, cooled)
        if (z != null) return z.ifEmpty { null }
        // walked along the scene or around the object: the same angle, another place
        val sf = sameFactor(p, same, sameId)
        val m = moved(sf, sharp, cooled)
        if (m != null) return m.ifEmpty { null }
        return if (guided) updateGuided(p, dt, cooled, sharp) else updateFree(cooled, sharp, sf)
    }

    /**
     * How much of the newest view still looks the same from here (VisualTracker.sameness),
     * when it is this update's measure of the newest view, pointing within MOVE_MAX_ANGLE
     * of it, turning slowly; else 1 (nothing known: the angle alone counts, as before).
     */
    private fun sameFactor(p: ScanPose, same: Double, sameId: Int): Double {
        val last = views.lastOrNull() ?: return 1.0
        if (!movingOn || same.isNaN() || last.number != sameId || speedDegS > MOVE_MAX_SPEED) return 1.0
        if (angleDeg(p.fwd, last.pose.fwd) > hfovDeg * MOVE_MAX_ANGLE) return 1.0
        return same.coerceIn(0.0, 1.0)
    }

    /**
     * 1.1.9.3: walked along the scene or around the object since the newest view, while
     * pointing the same way (its pin stays in sight: the pose follows turns only, and
     * no new segment came).  What the newest view shows no longer moves as one piece
     * from here (`sf`, sameFactor); once that alone is down to the overlap setting for
     * MOVE_FRAMES updates in a row, a view is taken here, in both modes (free: also
     * when turning and walking add up, updateFree).  null: nothing to do here; "": shown
     * on the guide; else the reason ("moved").
     */
    private fun moved(sf: Double, sharp: Boolean, cooled: Boolean): String? {
        if (sf > overlapTrigger) {
            moveRun = 0
            return null
        }
        moveRun++
        val g = guide
        g.overlap = sf
        if (!sharp) {
            g.status = "fast"
            g.title = "TOO BLURRY"
            g.sub = "Hold the scanner steadier, or check the working distance"
            g.tone = "warn"
            return ""
        }
        g.status = "capture"
        g.tone = "good"
        g.title = "NEW VIEWPOINT  ·  SCANNING"
        g.sub = "It looks different from here  ·  ${(sf * 100).roundToInt()}% like the last segment"
        g.lockProgress = min(1.0, moveRun / MOVE_FRAMES.toDouble())
        if (moveRun < MOVE_FRAMES || !cooled) return ""
        moveRun = 0
        return "moved"
    }

    /**
     * Moved closer to a part already scanned (its detail now shows ZOOM_STEP times bigger
     * or more than from any distance it was scanned at) or stepped back as far: a view
     * at this distance too, in both modes, so the build gets the wide shape and the fine
     * detail.  null: nothing to do here; "": shown on the guide, nothing to take yet;
     * else the reason to take a view now.
     */
    private fun distance(c: Closeness?, tMs: Long, sharp: Boolean, cooled: Boolean): String? {
        // the newest view first has to be found in the picture (its distance is the one to beat)
        if (zoomHoldId != 0 && (c != null && zoomHoldId in c.ids || tMs - zoomHoldMs >= ZOOM_HOLD_MS)) zoomHoldId = 0
        val ln = c?.lnScale ?: Double.NaN
        if (!distanceOn || zoomHoldId != 0 || ln.isNaN() || abs(ln) < LN_ZOOM || speedDegS > ZOOM_MAX_SPEED) {
            zoomRun = 0
            return null
        }
        zoomRun++
        val g = guide
        if (!sharp) {
            g.status = "fast"
            g.title = "TOO BLURRY"
            g.sub = "Hold the scanner steadier, or check the working distance"
            g.tone = "warn"
            return ""
        }
        g.status = "capture"
        g.tone = "good"
        if (ln > 0) {
            g.title = "CLOSER  ·  ADDING DETAIL"
            g.sub = "Hold steady  ·  scanning the finer detail"
        } else {
            g.title = "STEPPED BACK  ·  ADDING THE WIDER SHAPE"
            g.sub = "Hold steady  ·  scanning the wider area"
        }
        g.lockProgress = min(1.0, zoomRun / ZOOM_FRAMES.toDouble())
        if (zoomRun < ZOOM_FRAMES || !cooled) return ""
        zoomRun = 0
        return if (ln > 0) "closer" else "wider"
    }

    private fun idle(g: Guide) {
        g.status = "idle"
        g.title = if (views.isEmpty()) "READY TO SCAN" else "SCAN PAUSED"
        g.sub = if (views.isEmpty()) "Press Start (here or on the PC) to begin" else "Press Start to continue"
        g.tone = "info"
    }

    private fun updateGuided(p: ScanPose, dt: Long, cooled: Boolean, sharp: Boolean): String? {
        val g = guide
        if (targets.isEmpty()) {
            targets = makeTargets(views[spotStart.coerceAtMost(views.size - 1)].pose.fwd)
            for (v in views) markTargetsNear(v.pose.fwd)
        }
        var n = next
        if (n == null || n.done) {
            n = pickNext(p.fwd)
            next = n
        }
        if (n == null) {
            g.status = "complete"
            g.title = "SCAN COMPLETE"
            g.sub = "All ${targets.size} targets done  ·  New spot to go on from another place, or Build 3D"
            g.tone = "good"
            return null
        }
        val a = angleDeg(p.fwd, n.dir)
        val loc = p.toLocal(n.dir)
        val h = Math.toDegrees(atan2(loc.x, loc.z))
        val v = Math.toDegrees(atan2(loc.y, sqrt(loc.x * loc.x + loc.z * loc.z)))
        val done = targets.count { it.done }
        val info = "Target ${min(done + 1, targets.size)} of ${targets.size}"
        if (a <= LOCK_DEG || (a <= 2 * LOCK_DEG && steadyMs >= 500)) {
            lockMs += dt
            g.lockProgress = min(1.0, lockMs / LOCK_MS.toDouble())
            if (!sharp || speedDegS >= LOCK_SPEED_DEG_S) {
                g.status = "steady"
                g.title = "HOLD STILL"
                g.sub = "On target  ·  hold steady to lock it in"
                g.tone = "warn"
                return null
            }
            g.status = "lock"
            g.title = "LOCKING ON"
            g.sub = "Keep the crosshair on the pink target"
            g.tone = "aim"
            if (lockMs >= LOCK_MS && cooled) {
                lockMs = 0
                return "aim"
            }
            return null
        }
        lockMs = 0
        g.status = "aim"
        g.tone = "aim"
        val parts = ArrayList<String>(2)
        if (abs(h) >= 5.0) parts.add((if (h > 0) "TURN RIGHT" else "TURN LEFT") + " ${abs(h).roundToInt()}°")
        if (abs(v) >= 5.0) parts.add((if (v > 0) "TILT UP" else "TILT DOWN") + " ${abs(v).roundToInt()}°")
        val text = if (parts.isEmpty()) "AIM AT TARGET" else parts.joinToString("  ·  ")
        g.title = text
        g.sub = "Put the crosshair on the pink target  ·  $info"
        g.hint = text
        g.hintDx = loc.x
        g.hintDy = loc.y
        return null
    }

    private fun updateFree(cooled: Boolean, sharp: Boolean, sf: Double = 1.0): String? {
        val g = guide
        // (1.1.9.3: times how much of the newest view still looks the same: turning and
        // walking add up; for a turn on the spot it is 1, as before)
        val ov = g.overlap * sf
        g.overlap = ov
        val pct = (ov * 100).roundToInt()
        return when {
            ov > overlapTrigger + 0.08 -> {
                g.status = "covered"
                g.title = "ALREADY SCANNED"
                g.sub = "Matches the scan so far ($pct%)  ·  turn to a new angle, or move closer for detail"
                g.tone = "cover"
                null
            }
            speedDegS > FREE_MAX_SPEED || !sharp -> {
                g.status = "fast"
                g.title = if (speedDegS > FREE_MAX_SPEED) "TOO FAST" else "TOO BLURRY"
                g.sub = if (speedDegS > FREE_MAX_SPEED) "Slow down a little so the scan stays sharp"
                else "Hold the scanner steadier, or check the working distance"
                g.tone = "warn"
                null
            }
            else -> {
                g.status = "capture"
                g.title = "NEW ANGLE  ·  SCANNING"
                g.sub = "Links to the scan so far  ·  $pct% overlap"
                g.tone = "good"
                if (ov <= overlapTrigger && cooled) "auto" else null
            }
        }
    }

    /** How much the scanner's view now overlaps the most similar view so far (0..1). */
    fun overlap(p: ScanPose): Double {
        var best = 0.0
        for (i in views.indices) {
            val v = views[i].pose
            val ang = max(0.0, 1.0 - angleDeg(p.fwd, v.fwd) / hfovDeg)
            val dx = p.pos.x - v.pos.x
            val dy = p.pos.y - v.pos.y
            val dz = p.pos.z - v.pos.z
            best = max(best, ang * exp(-sqrt(dx * dx + dy * dy + dz * dz) / MOVE_SCALE_M))
        }
        return best
    }

    /** A view was taken (by this class's decision, a button, or the PC). */
    @Synchronized
    fun recordView(p: ScanPose?, tMs: Long, number: Int) {
        lastViewMs = tMs
        pendingMs = 0L
        zoomRun = 0
        moveRun = 0
        zoomHoldId = number
        zoomHoldMs = tMs
        if (p == null) return
        views.add(ViewRec(p, tMs, number))
        viewDirs = viewDirs.copyOf(viewDirs.size + 3).also {
            it[it.size - 3] = p.fwd.x
            it[it.size - 2] = p.fwd.y
            it[it.size - 1] = p.fwd.z
        }
        version++
        if (guided && targets.isEmpty()) targets = makeTargets(p.fwd)
        markTargetsNear(p.fwd)
        next = pickNext(p.fwd)
    }

    fun targetsDone() = targets.count { it.done }

    /** The views so far (a copy, for drawing). */
    @Synchronized
    fun viewList(): List<ViewRec> = ArrayList(views)

    /** The room's heading: the first view's, flattened (walls run along and across it). */
    @Synchronized
    fun roomFwd(): V3? {
        val f = views.firstOrNull()?.pose?.fwd ?: return null
        val h = V3(f.x, 0.0, f.z)
        return if (h.length() < 1e-3) V3(0.0, 0.0, -1.0) else h.unit()
    }

    // ------------------------------------------------------------ targets
    private fun makeTargets(anchorFwd: V3): List<Target> {
        var h = V3(anchorFwd.x, 0.0, anchorFwd.z)
        if (h.length() < 1e-3) h = V3(0.0, 0.0, -1.0)
        h = h.unit()
        val out = ArrayList<Target>()
        val step = hfovDeg * (1.0 - TARGET_OVERLAP)
        RINGS.forEachIndexed { ring, pitch ->
            val n = max(3, ceil(360.0 / step * cos(Math.toRadians(pitch))).toInt())
            for (i in 0 until n) {
                val yaw = i * 360.0 / n
                out.add(Target(direction(h, yaw, pitch), ring, yaw, pitch))
            }
        }
        return out
    }

    private fun markTargetsNear(fwd: V3) {
        for (t in targets) if (!t.done && angleDeg(fwd, t.dir) <= hfovDeg * DONE_FRACTION) t.done = true
    }

    private fun pickNext(fwd: V3): Target? {
        val cur = next
        return targets.filter { !it.done }.minByOrNull {
            angleDeg(fwd, it.dir) + (if (cur != null && it.ring != cur.ring) RING_CHANGE_PENALTY else 0.0)
        }
    }

    companion object {
        const val LOCK_DEG = 4.0
        const val NEAR_DEG = 12.0
        const val LOCK_MS = 180L
        const val LOCK_SPEED_DEG_S = 25.0
        const val STEADY_DEG_S = 12.0
        const val ANCHOR_MS = 400L
        const val COOLDOWN_MS = 350L
        const val PENDING_MS = 1500L              // a decided view not taken by then: decided again
        const val FREE_MAX_SPEED = 60.0
        const val MOVE_SCALE_M = 0.6
        const val TARGET_OVERLAP = 0.6
        const val DONE_FRACTION = 0.18
        const val RING_CHANGE_PENALTY = 15.0
        val RINGS = doubleArrayOf(0.0, 30.0, -30.0)
        // another distance: things this many times bigger (or smaller) than from any distance
        // already scanned, for ZOOM_FRAMES updates in a row, turning slower than ZOOM_MAX_SPEED
        const val ZOOM_STEP = 1.4
        val LN_ZOOM = kotlin.math.ln(ZOOM_STEP)
        const val ZOOM_FRAMES = 4
        const val ZOOM_MAX_SPEED = 30.0
        const val ZOOM_HOLD_MS = 2500L
        // another place at the same angle: this many updates in a row (the tracker measures
        // every other frame), turned less than MOVE_MAX_ANGLE of the view's width from the
        // newest view, turning slower than MOVE_MAX_SPEED
        const val MOVE_FRAMES = 6
        const val MOVE_MAX_ANGLE = 0.4
        const val MOVE_MAX_SPEED = 30.0

        /** A direction `yaw` degrees around the vertical from `h` (horizontal) and `pitch` up. */
        fun direction(h: V3, yawDeg: Double, pitchDeg: Double): V3 {
            val y = Math.toRadians(yawDeg)
            val p = Math.toRadians(pitchDeg)
            val rx = h.x * cos(y) - h.z * sin(y)
            val rz = h.x * sin(y) + h.z * cos(y)
            return V3(rx * cos(p), sin(p), rz * cos(p)).unit()
        }
    }
}
