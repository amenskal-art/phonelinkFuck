package com.iqscanner.link

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * The aim-assist layer over the scanner's live view: the same as the PC's live view.
 * The room grid inside the scanned areas (colour by distance), pins on the views
 * taken, the pink target with its brackets and chevrons, the centre scope with the
 * overlap gauge, the status pill, the scan chip and the telemetry bar.
 *
 * The picture is drawn here too: each frame the tracking followed, with the grid found
 * for that very frame (the PC's way: the grid is drawn on the frame it was measured
 * on).  The library's own preview went straight to the screen, tens of milliseconds
 * ahead of the tracking, so a grid drawn over it trailed the picture and was pushed
 * after it by guessing the turn: it swam and shook whenever the scanner moved.
 *
 * The grid of each view lies where the tracker finds that view in the frame
 * (VisualTracker.tracks): it stays on the room's surfaces whether the scanner turned or
 * moved.  The oldest view's grid is on top, newer ones fill what it leaves and blend
 * in over a soft border.  Targets and the guidance follow the scanner's turning.  The
 * geometry is in HudGeometry (checked on a computer).
 *
 * The grid is drawn the PC's way (1.1.7): each view's grid is painted once, as a
 * picture, on a thread of its own (GridPainter: the PC's look, lines on the floor and
 * walls, fainter on the furniture), and each frame only draws those pictures through
 * where the views lie now: one bitmap a view however big the grid grows.  Up to 1.1.6
 * every line of every view was drawn again on each frame, twice and clipped by path
 * operations, all on the screen's thread: the phone slowed down and dropped frames (the
 * grid looked shaky) as the scan grew.  The picture itself is filled on the tracking
 * thread too, so this thread only draws.
 */
class HudView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    // ---- state (set from the activity)
    @Volatile var aim: AimAssist? = null
    @Volatile var pose: ScanPose? = null
    /** The tracker (the frames it followed come with what it found: showFrame). */
    @Volatile var tracker: VisualTracker? = null
    /** The room from the PC (its true floor and walls); null: the default box. */
    @Volatile var room: RoomShape? = null
    /** The PC finds the room: the grid waits a moment for it after a scan's first view. */
    @Volatile var roomWanted = false
    /** The views' dots from the PC (the edges of things in them). */
    @Volatile var dots: List<ViewDots> = emptyList()
    /** The views' poses as the PC straightened them with their own lines (their grids stand straight). */
    @Volatile var levelled: Map<Int, ScanPose> = emptyMap()
    /** How bright each view's grid is across it, from the PC (fainter on the furniture). */
    @Volatile var gains: Map<Int, GainMap> = emptyMap()
    @Volatile var tracking = false
    @Volatile var frameW = 1920
    @Volatile var frameH = 1080
    @Volatile var gridOn = true
    @Volatile var scanning = false
    @Volatile var live = false               // the scanner streams (else nothing to aim with)
    @Volatile var canStart = false           // linked to the PC: the centre button starts
    @Volatile var views = 0
    /** Not linked to the PC: what to do (shown in the status pill), else empty. */
    @Volatile var linkHint = ""
    @Volatile var sharp = 1.0                // this frame's detail against the recent best
    @Volatile var speedDegS = -1.0
    var onStart: (() -> Unit)? = null

    /** A frame the tracking followed (its picture, filled on the tracking thread) with what was
     *  found for it: the views' places (null when its motion was unknown) and the steadied pose. */
    class Shown(val bmp: Bitmap, val w: Int, val h: Int, val tNs: Long, val tracks: VisualTracker.Tracks?,
                val pose: ScanPose?)

    // ---- the picture: frames from the tracking thread, drawn with their own grid
    private val incoming = AtomicReference<Shown?>(null)
    private val pool = ArrayList<Bitmap>()
    private var shownFrame: Shown? = null
    private var lastTracks: VisualTracker.Tracks? = null
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val picRect = RectF()
    /** The scanner's pictures that reached this screen, a second (the developer menu). */
    @Volatile var shownFps = 0f
        private set
    private var shownN = 0
    private var shownT = 0L

    /**
     * The animations between the scanner's frames (1.1.9.2).  Each new frame redraws the
     * view (showFrame); the pulsing, turning and sweeping parts only need a calm rate of
     * their own when no frame comes.  Up to 1.1.9 the view asked to be drawn again at every
     * refresh of the screen while scanning: 120 times a second on a 120 Hz phone (the
     * camera picture, the grid layer of every segment in sight and the whole HUD), twice
     * the work of a 60 Hz phone for nothing the camera's 30 frames a second could show.
     */
    private val animTick = Runnable { postInvalidateOnAnimation() }

    /** From the tracking thread: show this frame (with its grid) at the next drawing. */
    fun showFrame(s: Shown) {
        incoming.getAndSet(s)?.let { giveBack(it.bmp) }       // one not drawn in time: skipped
        postInvalidateOnAnimation()
    }

    /**
     * From the tracking thread: a picture to fill with the next frame (one the screen is done
     * with: its pixels went to the screen when the frame after it was drawn), or a new one.
     */
    fun spareBitmap(w: Int, h: Int): Bitmap {
        synchronized(pool) {
            while (pool.isNotEmpty()) {
                val b = pool.removeAt(pool.size - 1)
                if (b.width == w && b.height == h) return b
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun giveBack(b: Bitmap) {
        synchronized(pool) { if (pool.size < 2) pool.add(b) }
    }

    // ---- what happened
    private var flashT = -10.0
    private var burstT = -10.0
    private var toastKind = ""
    private var toastTitle = ""
    private var toastSub = ""
    private var toastT = -10.0
    private var scanMs = 0L
    private var scanFrom = 0L
    private var meshAlpha = 0f
    private var meshT = 0.0
    private var lastViews = 0
    private var firstViewAt = -10.0
    private var lastScan = -1

    // ---- drawing
    private val dp = resources.displayMetrics.density
    private var su = dp * 0.85f
    private val cam = HudCamera()
    private val pt = FloatArray(8)
    private val rect = RectF()
    private val path = Path()
    // where each view in sight lies on the screen now (its frame pixels -> screen), this frame
    private val warps = HashMap<Int, DoubleArray>()
    private val steady = Steady(0.0)
    private val qd = DoubleArray(8)
    // each view's grid as a picture (painted on its own thread), and what it was painted for
    private class TexKey(val room: RoomShape, val pose: ScanPose, val dots: ViewDots?, val gain: GainMap?,
                         val hfov: Double, val w: Int, val h: Int) {
        fun same(o: TexKey?) = o != null && o.room === room && o.pose === pose && o.dots === dots &&
            o.gain === gain && o.hfov == hfov && o.w == w && o.h == h
    }
    private class Tex(val key: TexKey, val bmp: Bitmap, val scan: Int)
    private val textures = ConcurrentHashMap<Int, Tex>()
    private val painting = ConcurrentHashMap<Int, TexKey>()
    private val readyAt = HashMap<Int, Double>()           // when a view's grid first showed (it sweeps in)
    private val usedAt = HashMap<Int, Double>()
    private var painterThread: java.util.concurrent.ExecutorService? = null
    private var painter: GridPainter? = null                // only on painterThread
    @Volatile private var scanGen = 0
    private var defaultRoom: RoomShape? = null
    private var footBmp: Bitmap? = null
    private val texMatrix = Matrix()
    private val footMatrix = Matrix()
    private val mv = FloatArray(9)
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val gridPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val footPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val layerPaint = Paint()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val semibold = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private var glowShaders: Array<Shader>? = null
    private var glowSize = 0f

    private fun S(v: Float) = v * su
    private fun S(v: Int) = v * su
    private fun now() = SystemClock.uptimeMillis() / 1000.0

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        // the PC's sizes are for a 720-line picture; here they follow the screen's density,
        // and shrink on a short screen so everything fits
        su = min(dp * 0.85f, h / 470f).coerceAtLeast(dp * 0.6f)
        glowShaders = null
    }

    /** A view was scanned: flash, burst and the toast. */
    fun viewTaken(number: Int, sub: String) {
        val t = now()
        flashT = t
        burstT = t
        toastKind = "ok"
        toastTitle = "Segment $number scanned"
        toastSub = sub
        toastT = t
        postInvalidateOnAnimation()
    }

    /** A calm note in the middle (a setting changed, ...): blue, no warning sign. */
    fun info(title: String, sub: String = "") {
        toastKind = "info"
        toastTitle = title
        toastSub = sub
        toastT = now()
        postInvalidateOnAnimation()
    }

    /** A short warning in the middle (skipped segment, ...). */
    fun notice(title: String) {
        toastKind = "warn"
        toastTitle = title
        toastSub = ""
        toastT = now()
        postInvalidateOnAnimation()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!scanning && live && canStart && e.actionMasked == MotionEvent.ACTION_UP) {
            val r = S(46) + S(20)
            if (hypot(e.x - width / 2f, e.y - height / 2f) <= r) {
                onStart?.invoke()
                return true
            }
        }
        return e.actionMasked == MotionEvent.ACTION_DOWN && !scanning && live && canStart &&
            hypot(e.x - width / 2f, e.y - height / 2f) <= S(66)
    }

    // ================================================================ frame
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val a = aim
        // the newest frame the tracking followed: the picture, and everything on it found for it
        incoming.getAndSet(null)?.let { f ->
            shownFrame?.let { giveBack(it.bmp) }     // (its pixels reached the screen with the last frame)
            shownFrame = f
            if (f.tracks != null) lastTracks = f.tracks
            countShown()
        }
        val sf = shownFrame
        val bmp = sf?.bmp
        if (live && sf != null && bmp != null) {
            // filling the area (16:9, cropped at the top and bottom), as the views' places assume
            val k = max(width / sf.w.toFloat(), height / sf.h.toFloat())
            val dw = sf.w * k
            val dh = sf.h * k
            picRect.set((width - dw) / 2f, (height - dh) / 2f, (width + dw) / 2f, (height + dh) / 2f)
            canvas.drawBitmap(bmp, null, picRect, bmpPaint)
        } else if (live) {
            canvas.drawColor(Color.BLACK)
        }
        val p = sf?.pose ?: pose
        // the views' places in this very frame; a frame whose motion was unknown (a blur) keeps
        // the last ones while the grid fades out quickly (it can't follow what it can't see), like the PC
        val trk = sf?.tracks ?: lastTracks
        val known = sf?.tracks != null
        val t = now()
        val dt = (t - meshT).coerceIn(0.0, 0.2)
        meshT = t
        // scan clock (time spent scanning)
        val ms = SystemClock.uptimeMillis()
        if (scanning) {
            if (scanFrom == 0L) scanFrom = ms
        } else if (scanFrom != 0L) {
            scanMs += ms - scanFrom
            scanFrom = 0L
        }
        if (views == 0 && !scanning) scanMs = 0L
        val vs = a?.views?.size ?: 0
        val scanNo = a?.scan ?: 0
        if (scanNo != lastScan) {                  // a new scan: its views are other views
            lastScan = scanNo
            scanGen++
            textures.clear()
            painting.clear()
            readyAt.clear()
            usedAt.clear()
            steady.clear()
            lastViews = 0
        }
        if (vs > lastViews && lastViews == 0) firstViewAt = t
        lastViews = vs
        val g = a?.guide
        val status = g?.status ?: "idle"
        val color = tone(g?.tone ?: "info")

        if (!scanning) {                       // dimmed while paused, like the PC
            fill.color = argb(if (vs > 0) 97 else 128, INK)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        }
        val ready = a != null && p != null && live
        if (ready) cam.setup(p!!, a!!.hfovDeg, frameW, frameH, width, height)
        placeViews(trk, t)
        val list = if (ready) a!!.viewList() else emptyList()
        meshAlpha = if (ready && known) min(1f, meshAlpha + (dt / 0.25).toFloat())
        else max(0f, meshAlpha - (dt / 0.2).toFloat())
        if (ready && trk != null && gridOn && meshAlpha > 0.02f) drawGrid(canvas, a!!, t, list, trk)
        flash(canvas, t)
        if (status == "lost") edgeGlow(canvas, BAD, t)
        if (ready) landmarks(canvas, a!!, list)
        if (scanning && live) {
            if (ready) guidance(canvas, a!!, status, t)
            scope(canvas, a, status, color, t)
        } else if (live && canStart) idle(canvas, vs > 0, a?.guided != false, t)
        viewfinder(canvas, color)
        val hint = linkHint
        // no PC: nothing wrong (the phone scans on its own), so no warning colours
        if (hint.isNotEmpty() && !scanning) statusPill(canvas, INFO, g?.title ?: "READY TO SCAN", hint)
        else statusPill(canvas, color, g?.title ?: "READY TO SCAN", g?.sub ?: "")
        val chipY = recChip(canvas, a, t)
        if (!gridOn) chip(canvas, "Grid hidden  ·  turn it on in IQScanner on the PC", chipY + S(8))
        toast(canvas, t)
        telemetry(canvas, a)
        val animating = scanning || (t - flashT) < 0.35 || (t - toastT) < 2.7 || (live && canStart) ||
            status == "lost" || meshAlpha in 0.02f..0.98f || sweeping
        // the next frame of the scanner draws again (about every 33 ms); the tick only when
        // none comes in time (one waiting at most: each drawing moves it on)
        removeCallbacks(animTick)
        if (animating) postDelayed(animTick, ANIM_MS)
    }

    /** One more of the scanner's pictures on the screen (on the screen's thread). */
    private fun countShown() {
        val now = SystemClock.uptimeMillis()
        if (shownT == 0L) shownT = now
        shownN++
        if (now - shownT >= 1000L) {
            shownFps = shownN * 1000f / (now - shownT)
            shownN = 0
            shownT = now
        }
    }

    // ================================================================ room grid
    /**
     * Where each view in sight lies on the screen: its place in the frame shown (the
     * tracker's, for that very frame: nothing guessed ahead), through the picture's
     * scale on the screen; held still while the scanner is (no shimmer).
     */
    private fun placeViews(trk: VisualTracker.Tracks?, t: Double) {
        warps.clear()
        if (trk == null || width <= 0 || frameW <= 0 || frameH <= 0) return
        val scale = max(width / frameW.toDouble(), height / frameH.toDouble())     // as the picture is drawn
        val ox = (width - frameW * scale) / 2.0
        val oy = (height - frameH * scale) / 2.0
        steady.deadPx = DEAD_TRACKER_PX * frameW / trk.w * scale
        for (tk in trk.items) {
            var m = ViewWarp.screen(tk.h, null, frameW, frameH, trk.w, trk.h, scale, ox, oy) ?: continue
            if (tk.drawn) m = steady.apply(tk.id, m, frameW, frameH, t)
            warps[tk.id] = m
        }
        steady.trim(t)
    }

    /** A new view's grid is still sweeping in (keep drawing). */
    private var sweeping = false

    /**
     * Each view's grid where that view lies now, the PC's way: the oldest on top, a newer
     * one only where the older ones leave room, all with the soft border (fainter near the
     * edge of a view: neighbouring views blend there), the dots on the things in them.
     * The room is the PC's (found in the views) once it is there; before that the default
     * box.
     *
     * Each grid is a picture painted once (GridPainter, on its own thread); here it is only
     * drawn through where its view lies, into one layer, newest first: each older view
     * first clears its own soft footprint there (DST_OUT), so it ends up on top and the
     * newer ones show only where it leaves room (the PC: newer x (1 - older footprints)).
     */
    private fun drawGrid(c: Canvas, a: AimAssist, t: Double, list: List<AimAssist.ViewRec>,
                         trk: VisualTracker.Tracks) {
        sweeping = false
        val roomFwd = a.roomFwd() ?: return
        if (list.isEmpty()) return
        val pcRoom = room
        if (pcRoom == null && roomWanted && t - firstViewAt < ROOM_WAIT_S) return     // on its way from the PC
        val shape = pcRoom ?: defaultRoomFor(roomFwd)
        val fw = frameW
        val fh = frameH
        val (tw, th) = GridPainter.sizeFor(fw, fh)
        val newest = list.last().number
        // where the drawn views lie, for the layer's bounds (only that much is drawn off-screen)
        var bx0 = Float.MAX_VALUE
        var by0 = Float.MAX_VALUE
        var bx1 = -Float.MAX_VALUE
        var by1 = -Float.MAX_VALUE
        for (tk in trk.items) {
            if (!tk.drawn) continue
            val m = warps[tk.id] ?: continue
            for ((x, y) in CORNERS) {
                if (!Homog.map(m, x * fw, y * fh, qd)) continue
                bx0 = min(bx0, qd[0].toFloat()); bx1 = max(bx1, qd[0].toFloat())
                by0 = min(by0, qd[1].toFloat()); by1 = max(by1, qd[1].toFloat())
            }
        }
        bx0 = max(0f, bx0); by0 = max(0f, by0)
        bx1 = min(width.toFloat(), bx1); by1 = min(height.toFloat(), by1)
        if (bx1 - bx0 < 2f || by1 - by0 < 2f) return
        layerPaint.alpha = (255 * meshAlpha).roundToInt().coerceIn(0, 255)
        val save = c.saveLayer(bx0, by0, bx1, by1, layerPaint)
        var drawn = 0
        for (i in trk.items.indices.reversed()) {                // newest first
            val tk = trk.items[i]
            if (!tk.drawn) continue
            val m = warps[tk.id] ?: continue
            val rec = list.firstOrNull { it.number == tk.id } ?: continue
            val key = TexKey(shape, levelled[tk.id] ?: rec.pose, dots.lastOrNull { it.number == tk.id }, gains[tk.id],
                a.hfovDeg, tw, th)
            val tex = texture(tk.id, key) ?: continue
            usedAt[tk.id] = t
            setMatrix(texMatrix, GridPainter.screenMatrix(m, fw, fh, tex.bmp.width, tex.bmp.height))
            if (drawn > 0) {
                // this (older) view covers the newer ones under its own footprint
                val fb = footprint()
                footMatrix.set(texMatrix)
                footMatrix.preScale(tex.bmp.width / fb.width.toFloat(), tex.bmp.height / fb.height.toFloat())
                c.drawBitmap(fb, footMatrix, footPaint)
            }
            val age = t - (readyAt[tk.id] ?: t)
            if (tk.id == newest && age < SWEEP_S) {
                // a new view's grid scans in from the top, behind a bright line
                sweeping = true
                val rows = (tex.bmp.height * (age / SWEEP_S)).toFloat().coerceAtLeast(1f)
                c.save()
                c.concat(texMatrix)
                srcRect.set(0, 0, tex.bmp.width, rows.roundToInt().coerceIn(1, tex.bmp.height))
                dstRect.set(0f, 0f, tex.bmp.width.toFloat(), srcRect.bottom.toFloat())
                c.drawBitmap(tex.bmp, srcRect, dstRect, gridPaint)
                fill.color = argb(200, SWEEP)
                c.drawRect(0f, max(0f, rows - max(2f, tex.bmp.height / 120f)), tex.bmp.width.toFloat(), rows, fill)
                c.restore()
            } else {
                c.drawBitmap(tex.bmp, texMatrix, gridPaint)
            }
            drawn++
        }
        c.restoreToCount(save)
        trimTextures(t)
    }

    /** The default box (until the PC's room comes), the same object while the heading stays (its pictures stay). */
    private fun defaultRoomFor(fwd: V3): RoomShape {
        val d = defaultRoom
        if (d != null && abs(d.e3.x - fwd.x) < 1e-9 && abs(d.e3.y - fwd.y) < 1e-9 && abs(d.e3.z - fwd.z) < 1e-9) return d
        return RoomShape.default(fwd).also { defaultRoom = it }
    }

    /**
     * The picture of a view's grid for `key`: painted on the grid thread when it is missing or
     * out of date (the room, its pose, dots or brightness changed); meanwhile the last one.
     */
    private fun texture(id: Int, key: TexKey): Tex? {
        val have = textures[id]
        if (have != null && have.key.same(key)) return have
        if (!key.same(painting[id])) {
            painting[id] = key
            val gen = scanGen
            gridThread().execute {
                if (gen != scanGen || !key.same(painting[id])) return@execute      // a newer request (or scan)
                val p = painter?.takeIf { it.w == key.w && it.h == key.h } ?: GridPainter(key.w, key.h).also { painter = it }
                val px = IntArray(key.w * key.h)
                try {
                    p.paint(key.pose, key.room, key.hfov, key.dots, key.gain, px)
                } catch (_: RuntimeException) {
                    painting.remove(id, key)
                    return@execute
                }
                val bmp = Bitmap.createBitmap(px, key.w, key.h, Bitmap.Config.ARGB_8888)      // (immutable)
                if (gen == scanGen) {
                    textures[id] = Tex(key, bmp, gen)
                    painting.remove(id, key)
                    postInvalidateOnAnimation()
                }
            }
        }
        if (have == null) return null
        return have
    }

    /** The thread that paints the views' grids (made again when the view comes back on screen). */
    private fun gridThread(): java.util.concurrent.ExecutorService =
        painterThread?.takeIf { !it.isShutdown } ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "iqs-grid").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }.also { painterThread = it }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(animTick)
        painterThread?.shutdownNow()
        painterThread = null
        painter = null
        scanGen++                                  // (a picture still being painted is dropped)
        textures.clear()
        painting.clear()
        readyAt.clear()
    }

    /** The first time a view's grid shows, it sweeps in; pictures of views long out of sight are let go. */
    private fun trimTextures(t: Double) {
        for (id in textures.keys) if (id !in readyAt) readyAt[id] = t
        if (textures.size <= MAX_TEX) return
        val old = textures.keys.sortedBy { usedAt[it] ?: 0.0 }
        for (id in old.take(textures.size - MAX_TEX)) {
            textures.remove(id)
            usedAt.remove(id)
        }
    }

    /** A view's soft footprint (the same border as its grid), small: stretched over the view. */
    private fun footprint(): Bitmap = footBmp ?: Bitmap.createBitmap(GridPainter.footprint(FOOT_W, FOOT_H), FOOT_W,
        FOOT_H, Bitmap.Config.ARGB_8888).also { footBmp = it }

    /** A 3 x 3 homography (row-major) as an android Matrix (perspective included). */
    private fun setMatrix(out: Matrix, h: DoubleArray) {
        val k = if (abs(h[8]) > 1e-12) 1.0 / h[8] else 1.0
        for (i in 0..8) mv[i] = (h[i] * k).toFloat()
        out.setValues(mv)
    }

    private fun flash(c: Canvas, t: Double) {
        val age = t - flashT
        if (age < 0.3) {
            val a = 0.5 * (1.0 - age / 0.3) * (1.0 - age / 0.3)
            fill.color = argb((255 * a).roundToInt(), Color.WHITE)
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        }
    }

    private fun edgeGlow(c: Canvas, color: Int, t: Double) {
        val g = S(46)
        if (glowShaders == null || glowSize != g) {
            glowSize = g
            val c0 = argb(153, color)
            val c1 = argb(0, color)
            glowShaders = arrayOf(
                LinearGradient(0f, 0f, 0f, g, c0, c1, Shader.TileMode.CLAMP),
                LinearGradient(0f, height.toFloat(), 0f, height - g, c0, c1, Shader.TileMode.CLAMP),
                LinearGradient(0f, 0f, g, 0f, c0, c1, Shader.TileMode.CLAMP),
                LinearGradient(width.toFloat(), 0f, width - g, 0f, c0, c1, Shader.TileMode.CLAMP))
        }
        val sh = glowShaders!!
        fill.alpha = 255
        fill.color = Color.WHITE
        val op = (0.7 + 0.3 * sin(t * 5.0)).toFloat()
        fill.alpha = (255 * op).roundToInt()
        fill.shader = sh[0]; c.drawRect(0f, 0f, width.toFloat(), g, fill)
        fill.shader = sh[1]; c.drawRect(0f, height - g, width.toFloat(), height.toFloat(), fill)
        fill.shader = sh[2]; c.drawRect(0f, 0f, g, height.toFloat(), fill)
        fill.shader = sh[3]; c.drawRect(width - g, 0f, width.toFloat(), height.toFloat(), fill)
        fill.shader = null
        fill.alpha = 255
    }

    // ================================================================ room-pinned markers
    private fun landmarks(c: Canvas, a: AimAssist, list: List<AimAssist.ViewRec>) {
        val r = S(6)
        if (a.guided && scanning) {
            val nx = a.next
            for (tg in a.targets) {
                if (tg.done || tg === nx) continue
                val d = tg.dir
                if (!cam.project(d.x, d.y, d.z, pt, 0)) continue
                if (pt[0] < -r || pt[0] > width + r || pt[1] < -r || pt[1] > height + r) continue
                stroke.color = INK
                stroke.strokeWidth = max(3f, S(3))
                c.drawCircle(pt[0], pt[1], r, stroke)
                stroke.color = mix(TEXT, INK, 0.2f)
                stroke.strokeWidth = max(1f, S(1.3f))
                c.drawCircle(pt[0], pt[1], r, stroke)
            }
        }
        // a pin on the middle of each view: where the view lies in the picture when it is
        // followed there (like its grid), else where it was aimed
        val d = S(16)
        for (rec in list) {
            val m = warps[rec.number]
            val x: Float
            val y: Float
            if (m != null) {
                if (!Homog.map(m, frameW / 2.0, frameH / 2.0, qd)) continue
                x = qd[0].toFloat()
                y = qd[1].toFloat()
            } else {
                val f = rec.pose.fwd
                if (!cam.project(f.x, f.y, f.z, pt, 0)) continue
                x = pt[0]
                y = pt[1]
            }
            if (x < -d || x > width + d || y < -d || y > height + d) continue
            fill.color = INK
            c.drawCircle(x, y, d / 2 + max(2f, S(2)), fill)
            fill.color = COVER
            c.drawCircle(x, y, d / 2, fill)
            tick(c, x - d / 2, y - d / 2, d, INK)
            label(c, "#${rec.number}", x + d / 2 + S(4), y, S(10), TEXT, semibold, 'l', 0f, shadow = true)
        }
    }

    private fun tick(c: Canvas, x: Float, y: Float, d: Float, color: Int) {
        path.rewind()
        path.moveTo(x + 0.28f * d, y + 0.52f * d)
        path.lineTo(x + 0.44f * d, y + 0.67f * d)
        path.lineTo(x + 0.72f * d, y + 0.36f * d)
        stroke.color = color
        stroke.strokeWidth = max(1f, 0.11f * d)
        c.drawPath(path, stroke)
    }

    // ================================================================ guidance
    private fun guidance(c: Canvas, a: AimAssist, status: String, t: Double) {
        if (status == "lost") {
            val last = a.viewList().lastOrNull() ?: return
            pointTo(c, last.pose.fwd, BAD, "BACK TO SCAN", t, false, a, 0.0)
        } else if (a.guided && status in AIM_STATES) {
            val n = a.next ?: return
            pointTo(c, n.dir, AIM, a.guide.hint ?: "AIM AT TARGET", t, true, a, a.guide.lockProgress)
        }
    }

    private fun pointTo(c: Canvas, d: V3, color: Int, label: String, t: Double, dock: Boolean, a: AimAssist,
                        settle: Double) {
        val cx = width / 2f
        val cy = height / 2f
        val m = S(40)
        val inFront = cam.project(d.x, d.y, d.z, pt, 0)
        val u = pt[0]
        val v = pt[1]
        val on = inFront && u >= m && u <= width - m && v >= m && v <= height - m
        if (dock) targetFrame(c, d, color, a)
        if (on) {
            chevrons(c, cx, cy, u, v, color, t, S(40))
            if (dock) dockTarget(c, u, v, settle, a.guide.status == "steady", t)
            else {
                val r = S(26) + S(3) * sin(t * 5.0).toFloat()
                stroke.color = INK; stroke.strokeWidth = max(4f, S(4)); c.drawCircle(u, v, r, stroke)
                stroke.color = color; stroke.strokeWidth = max(2f, S(2)); c.drawCircle(u, v, r, stroke)
            }
            return
        }
        var dx: Float
        var dy: Float
        if (inFront) {
            dx = u - cx
            dy = v - cy
        } else {
            dx = cam.camX(d.x, d.y, d.z).toFloat()
            dy = cam.camY(d.x, d.y, d.z).toFloat()
        }
        var n = hypot(dx, dy)
        if (n < 1e-6f) {
            dx = 1f; dy = 0f; n = 1f
        }
        val ux = dx / n
        val uy = dy / n
        val mm = S(66)
        val tx = if (abs(ux) > 1e-6f) (cx - mm) / abs(ux) else 1e9f
        val ty = if (abs(uy) > 1e-6f) (cy - mm) / abs(uy) else 1e9f
        val k = min(tx, ty)
        val ax = cx + ux * k
        val ay = cy + uy * k
        chevrons(c, cx, cy, ax, ay, color, t, S(30))
        val bob = S(5) * sin(t * 6.0).toFloat()
        arrow(c, ax + ux * bob, ay + uy * bob, ux, uy, color)
        val fs = S(13)
        setText(fs, bold, S(0.8f))
        val tw = text.measureText(label)
        val pw = tw + S(24)
        val ph = S(30)
        val lx = (ax - ux * (pw / 2 + S(34))).coerceIn(pw / 2 + S(8), max(pw / 2 + S(8), width - pw / 2 - S(8)))
        val ly = (ay - uy * (ph / 2 + S(34))).coerceIn(ph / 2 + S(8), max(ph / 2 + S(8), height - ph / 2 - S(8)))
        roundRect(c, lx - pw / 2, ly - ph / 2, pw, ph, ph / 2, INK, 0.85f)
        label(c, label, lx, ly, fs, color, bold, 'm', S(0.8f))
    }

    /** Corner brackets of the frame the target will take: they slide onto the screen's corners as you line up. */
    private fun targetFrame(c: Canvas, d: V3, color: Int, a: AimAssist) {
        val f = d.unit()
        var x = f.cross(V3.UP)
        if (x.length() < 1e-6) return
        x = x.unit()
        val y = f.cross(x)                        // down in the target's frame
        val hw = tan(Math.toRadians(a.hfovDeg / 2.0))
        val hh = hw * frameH / frameW
        val sx = doubleArrayOf(-1.0, 1.0, 1.0, -1.0)
        val sy = doubleArrayOf(-1.0, -1.0, 1.0, 1.0)
        val q = FloatArray(8)
        for (i in 0..3) {
            val rx = f.x + sx[i] * hw * x.x + sy[i] * hh * y.x
            val ry = f.y + sx[i] * hw * x.y + sy[i] * hh * y.y
            val rz = f.z + sx[i] * hw * x.z + sy[i] * hh * y.z
            if (!cam.project(rx, ry, rz, q, i * 2)) return
        }
        val minX = min(min(q[0], q[2]), min(q[4], q[6]))
        val maxX = max(max(q[0], q[2]), max(q[4], q[6]))
        val minY = min(min(q[1], q[3]), min(q[5], q[7]))
        val maxY = max(max(q[1], q[3]), max(q[5], q[7]))
        if (maxX < 0 || minX > width || maxY < 0 || minY > height) return
        val th = max(2f, S(2))
        for (i in 0..3) {
            val px = q[i * 2]
            val py = q[i * 2 + 1]
            for (e in intArrayOf((i + 1) % 4, (i + 3) % 4)) {
                val vx = q[e * 2] - px
                val vy = q[e * 2 + 1] - py
                val nn = hypot(vx, vy)
                if (nn < 1f) continue
                val l = min(S(34), 0.18f * nn)
                val ex = px + vx / nn * l
                val ey = py + vy / nn * l
                stroke.color = INK; stroke.strokeWidth = th + 2; c.drawLine(px, py, ex, ey, stroke)
                stroke.color = color; stroke.strokeWidth = th; c.drawLine(px, py, ex, ey, stroke)
            }
        }
    }

    private fun chevrons(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, t: Double, endGap: Float) {
        val dx = x1 - x0
        val dy = y1 - y0
        val dist = hypot(dx, dy)
        val start = S(84)
        val end = dist - endGap
        if (dist < 1e-6f || end - start < S(24)) return
        val ux = dx / dist
        val uy = dy / dist
        val px = -uy
        val py = ux
        val spacing = S(30)
        val size = S(7)
        val th = max(2f, S(2.2f))
        var s = start + ((t * S(70)) % spacing).toFloat()
        while (s < end) {
            val fade = min(1f, min((s - start) / spacing, (end - s) / spacing)).coerceAtLeast(0f)
            if (fade > 0.05f) {
                val k = size * (0.55f + 0.45f * fade)
                val xx = x0 + ux * s
                val yy = y0 + uy * s
                path.rewind()
                path.moveTo(xx - ux * k + px * k, yy - uy * k + py * k)
                path.lineTo(xx, yy)
                path.lineTo(xx - ux * k - px * k, yy - uy * k - py * k)
                stroke.color = INK; stroke.strokeWidth = th + 2; c.drawPath(path, stroke)
                stroke.color = mix(INK, color, 0.35f + 0.65f * fade); stroke.strokeWidth = th; c.drawPath(path, stroke)
            }
            s += spacing
        }
    }

    private fun arrow(c: Canvas, x: Float, y: Float, ux: Float, uy: Float, color: Int) {
        val sz = S(20)
        val px = -uy
        val py = ux
        path.rewind()
        path.moveTo(x + ux * sz, y + uy * sz)
        path.lineTo(x - ux * sz * 0.5f + px * sz * 0.85f, y - uy * sz * 0.5f + py * sz * 0.85f)
        path.lineTo(x - ux * sz * 0.1f, y - uy * sz * 0.1f)
        path.lineTo(x - ux * sz * 0.5f - px * sz * 0.85f, y - uy * sz * 0.5f - py * sz * 0.85f)
        path.close()
        stroke.color = INK; stroke.strokeWidth = max(3f, S(4)); c.drawPath(path, stroke)
        fill.color = color; c.drawPath(path, fill)
    }

    /** The pink docking target: rotating brackets that close in as you lock on. */
    private fun dockTarget(c: Canvas, x: Float, y: Float, settle: Double, steady: Boolean, t: Double) {
        val prog = settle.toFloat()
        val r = S(30) - prog * S(9) + S(2.5f) * sin(t * 5.0).toFloat()
        val rot = ((t * (90.0 + 260.0 * prog)) % 360.0).toFloat()
        val th = max(2f, S(2.6f))
        val col = if (steady) WARN else AIM
        stroke.color = INK; stroke.strokeWidth = max(3f, S(3)); c.drawCircle(x, y, r + S(10), stroke)
        stroke.color = mix(col, INK, 0.45f); stroke.strokeWidth = max(1f, S(1.2f)); c.drawCircle(x, y, r + S(10), stroke)
        rect.set(x - r, y - r, x + r, y + r)
        for (k in 0..3) {
            val a0 = rot + k * 90f + 14f
            stroke.color = INK; stroke.strokeWidth = th + 3; c.drawArc(rect, a0, 62f, false, stroke)
            stroke.color = col; stroke.strokeWidth = th; c.drawArc(rect, a0, 62f, false, stroke)
        }
        for (k in 0..3) {
            val an = k * Math.PI / 2.0
            val ca = cos(an).toFloat()
            val sa = sin(an).toFloat()
            val x1 = x + ca * r * 0.42f
            val y1 = y + sa * r * 0.42f
            val x2 = x + ca * r * 0.7f
            val y2 = y + sa * r * 0.7f
            stroke.color = INK; stroke.strokeWidth = max(3f, S(3)); c.drawLine(x1, y1, x2, y2, stroke)
            stroke.color = col; stroke.strokeWidth = max(1f, S(1.4f)); c.drawLine(x1, y1, x2, y2, stroke)
        }
        fill.color = col
        c.drawCircle(x, y, max(2f, S(3)), fill)
    }

    // ================================================================ centre scope
    private fun scope(c: Canvas, a: AimAssist?, status: String, color: Int, t: Double) {
        val cx = width / 2f
        val cy = height / 2f
        val g = S(7)
        val l = S(13)
        for ((dx, dy) in DIRS) {
            stroke.color = INK; stroke.strokeWidth = max(3f, S(3.4f))
            c.drawLine(cx + dx * g, cy + dy * g, cx + dx * (g + l), cy + dy * (g + l), stroke)
            stroke.color = TEXT; stroke.strokeWidth = max(1f, S(1.5f))
            c.drawLine(cx + dx * g, cy + dy * g, cx + dx * (g + l), cy + dy * (g + l), stroke)
        }
        fill.color = INK; c.drawCircle(cx, cy, max(2f, S(2)), fill)
        fill.color = TEXT; c.drawCircle(cx, cy, max(1f, S(1.2f)), fill)
        // tick ring + rotating arc
        val r1 = S(46)
        val dim = mix(TEXT, INK, 0.45f)
        stroke.strokeWidth = max(1f, dp * 0.6f)
        for (k in 0 until 36) {
            val an = Math.toRadians(k * 10.0)
            val len = if (k % 9 == 0) S(7) else S(3)
            stroke.color = if (k % 9 == 0) TEXT else dim
            val ca = cos(an).toFloat()
            val sa = sin(an).toFloat()
            c.drawLine(cx + ca * (r1 - len), cy + sa * (r1 - len), cx + ca * r1, cy + sa * r1, stroke)
        }
        val a0 = ((t * 140.0) % 360.0).toFloat()
        val th = max(2f, S(2))
        rect.set(cx - r1, cy - r1, cx + r1, cy + r1)
        stroke.color = INK; stroke.strokeWidth = th + 2; c.drawArc(rect, a0, 46f, false, stroke)
        stroke.color = color; stroke.strokeWidth = th; c.drawArc(rect, a0, 46f, false, stroke)
        // overlap gauge: 240 degrees open at the bottom (red | green window | cyan)
        val r2 = S(60)
        val gt = max(3f, S(4))
        val lo = CONNECT_MIN
        val hi = (a?.overlapTrigger ?: 0.65).toFloat()
        rect.set(cx - r2, cy - r2, cx + r2, cy + r2)
        stroke.strokeCap = Paint.Cap.BUTT
        val zs = floatArrayOf(0f, lo, lo, hi, hi, 1f)
        val zc = intArrayOf(BAD, GOOD, COVER)
        for (z in 0..2) {
            val s0 = 150f + 240f * zs[z * 2] + 1.5f
            val s1 = 150f + 240f * zs[z * 2 + 1] - 1.5f
            stroke.color = INK; stroke.strokeWidth = gt + 2; c.drawArc(rect, s0, s1 - s0, false, stroke)
            stroke.color = mix(zc[z], INK, 0.62f); stroke.strokeWidth = gt; c.drawArc(rect, s0, s1 - s0, false, stroke)
        }
        val ov = (a?.guide?.overlap ?: -1.0).toFloat()
        if (ov >= 0f && (a?.views?.size ?: 0) > 0) {
            val o = ov.coerceIn(0f, 1f)
            val col = if (o < lo) BAD else if (o <= hi) GOOD else COVER
            for (z in 0..2) {
                val z0 = zs[z * 2]
                val e = min(o, zs[z * 2 + 1])
                if (e > z0) {
                    val s0 = 150f + 240f * z0 + 1.5f
                    val s1 = max(s0, 150f + 240f * e - 0.5f)
                    stroke.color = zc[z]; stroke.strokeWidth = gt; c.drawArc(rect, s0, s1 - s0, false, stroke)
                }
            }
            val an = Math.toRadians(150.0 + 240.0 * o)
            val ca = cos(an).toFloat()
            val sa = sin(an).toFloat()
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.color = INK; stroke.strokeWidth = max(4f, S(5))
            c.drawLine(cx + ca * (r2 - S(9)), cy + sa * (r2 - S(9)), cx + ca * (r2 + S(8)), cy + sa * (r2 + S(8)), stroke)
            stroke.color = TEXT; stroke.strokeWidth = max(2f, S(2))
            c.drawLine(cx + ca * (r2 - S(9)), cy + sa * (r2 - S(9)), cx + ca * (r2 + S(8)), cy + sa * (r2 + S(8)), stroke)
            label(c, "${(o * 100).roundToInt()}%", cx, cy + r2 - S(4), S(13), col, bold, 'm', 0f, shadow = true)
            label(c, "OVERLAP", cx, cy + r2 + S(11), S(8), DIM, bold, 'm', S(1.4f), shadow = true)
        }
        stroke.strokeCap = Paint.Cap.ROUND
        // lock-on progress
        val settle = (a?.guide?.lockProgress ?: 0.0).toFloat()
        if (settle > 0f && status in SETTLE_STATES) {
            val r0 = S(30)
            val pc = if (status == "aim" || status == "lock") AIM else if (status == "steady") WARN else color
            stroke.color = mix(TRACK, INK, 0.3f); stroke.strokeWidth = max(2f, S(3)); c.drawCircle(cx, cy, r0, stroke)
            rect.set(cx - r0, cy - r0, cx + r0, cy + r0)
            stroke.color = pc; c.drawArc(rect, -90f, 360f * settle, false, stroke)
            if (status == "lock" || status == "steady") {
                label(c, if (status == "lock") "LOCK" else "HOLD", cx, cy - r2 - S(16), S(10), pc, bold, 'm', S(2f),
                    shadow = true)
            }
        }
        // the burst after a view
        val age = t - burstT
        for (delay in doubleArrayOf(0.0, 0.09)) {
            val p = ((age - delay) / 0.5).toFloat()
            if (p in 0f..0.999f) {
                stroke.color = mix(GOOD, INK, 0.75f * p)
                stroke.strokeWidth = max(1f, S(5) * (1f - p))
                c.drawCircle(cx, cy, S(30) + p * S(170), stroke)
            }
        }
    }

    private fun viewfinder(c: Canvas, color: Int) {
        val m = S(14)
        val l = S(30)
        stroke.color = color
        stroke.strokeWidth = max(2f, S(2))
        val w = width - 1f
        val h = height - 1f
        for ((x, y, dx, dy) in listOf(floatArrayOf(m, m, 1f, 1f), floatArrayOf(w - m, m, -1f, 1f),
            floatArrayOf(m, h - m, 1f, -1f), floatArrayOf(w - m, h - m, -1f, -1f))) {
            c.drawLine(x, y, x + dx * l, y, stroke)
            c.drawLine(x, y, x, y + dy * l, stroke)
        }
    }

    /** The big start button in the middle while not scanning. */
    private fun idle(c: Canvas, resume: Boolean, guided: Boolean, t: Double) {
        val cx = width / 2f
        val cy = height / 2f
        val r = S(46)
        for (k in 0..1) {
            val p = ((t * 0.7 + k * 0.5) % 1.0).toFloat()
            stroke.color = mix(GOOD, INK, 0.35f + 0.65f * p)
            stroke.strokeWidth = max(1f, S(2))
            c.drawCircle(cx, cy, r + S(8) + p * S(34), stroke)
        }
        fill.color = INK; c.drawCircle(cx, cy, r + S(7), fill)
        fill.color = GOOD; c.drawCircle(cx, cy, r, fill)
        val k = S(16)
        path.rewind()
        path.moveTo(cx - k * 0.55f, cy - k)
        path.lineTo(cx - k * 0.55f, cy + k)
        path.lineTo(cx + k * 1.05f, cy)
        path.close()
        fill.color = INK
        c.drawPath(path, fill)
        label(c, if (resume) "RESUME SCAN" else "START SCAN", cx, cy + r + S(34), S(18), TEXT, bold, 'm', S(1.8f),
            shadow = true)
        label(c, "tap to start  ·  " + if (guided) "Aim assist" else "Free scanning", cx, cy + r + S(58), S(12), DIM,
            regular, 'm', 0f, shadow = true)
    }

    // ================================================================ chips and pills
    private fun statusPill(c: Canvas, color: Int, title: String, sub0: String) {
        val x = S(30)
        val y = S(30)
        val ts = S(15)
        val ss = S(13)
        val maxW = width * 0.56f
        setText(ts, bold, S(0.8f))
        val tw = text.measureText(title)
        setText(ss, regular, 0f)
        val sub = fit(sub0, maxW - S(56))
        val sw = text.measureText(sub)
        val pw = min(max(tw, sw) + S(56), max(maxW, tw + S(56)))
        val ph = S(60)
        roundRect(c, x, y, pw, ph, S(14), INK, 0.82f)
        roundRect(c, x + S(7), y + S(12), max(3f, S(4)), ph - S(24), S(2), color, 1f)
        label(c, title, x + S(24), y + S(21), ts, color, bold, 'l', S(0.8f))
        label(c, sub, x + S(24), y + S(42), ss, DIM, regular, 'l', 0f)
    }

    private fun recChip(c: Canvas, a: AimAssist?, t: Double): Float {
        val ms = scanMs + if (scanFrom != 0L) SystemClock.uptimeMillis() - scanFrom else 0L
        val secs = (ms / 1000).toInt()
        val clock = "%02d:%02d".format(secs / 60, secs % 60)
        val txt: String
        val dot: Int
        val lit: Boolean
        if (scanning) {
            txt = "SCANNING  $clock"; dot = REC; lit = (t % 1.0) < 0.6
        } else if (views > 0) {
            txt = "PAUSED  $clock"; dot = WARN; lit = true
        } else {
            txt = "STANDBY"; dot = FAINT; lit = true
        }
        val guided = a?.guided != false
        val mode = if (guided) "AIM ASSIST" else "FREE"
        val fs = S(12)
        val msz = S(11)
        setText(fs, semibold, S(1f))
        val w1 = text.measureText(txt)
        setText(msz, bold, S(1.4f))
        val w2 = text.measureText(mode)
        val ph = S(32)
        val pw = S(14) + S(10) + S(10) + w1 + S(24) + w2 + S(14)
        val x = width - pw - S(30)
        val y = S(30)
        roundRect(c, x, y, pw, ph, ph / 2, INK, 0.82f)
        val dx = x + S(14) + S(5)
        val my = y + ph / 2
        if (lit && scanning) {
            fill.color = mix(dot, INK, 0.6f)
            c.drawCircle(dx, my, S(8), fill)
        }
        fill.color = if (lit) dot else mix(dot, INK, 0.65f)
        c.drawCircle(dx, my, S(5), fill)
        val tx = dx + S(5) + S(10)
        label(c, txt, tx, my, fs, TEXT, semibold, 'l', S(1f))
        val sx = tx + w1 + S(12)
        fill.color = TRACK
        c.drawRect(sx, y + S(8), sx + max(1f, dp * 0.6f), y + ph - S(8), fill)
        label(c, mode, sx + S(12), my, msz, if (guided) AIM else COVER, bold, 'l', S(1.4f))
        return y + ph
    }

    private fun chip(c: Canvas, s: String, y: Float) {
        val fs = S(12)
        setText(fs, regular, 0f)
        val tw = text.measureText(s)
        val pw = tw + S(24)
        val ph = S(28)
        val x = width - pw - S(30)
        roundRect(c, x, y, pw, ph, ph / 2, INK, 0.8f)
        label(c, s, x + pw / 2, y + ph / 2, fs, DIM, regular, 'm', 0f)
    }

    private fun toast(c: Canvas, t: Double) {
        if (toastTitle.isEmpty()) return
        val life = if (toastKind == "ok") 1.8 else 2.6
        val age = t - toastT
        if (age > life || age < 0) return
        val op = (min(1.0, age / 0.12) * min(1.0, (life - age) / 0.35)).toFloat()
        val ts = S(15)
        val ss = S(12)
        setText(ts, semibold, 0f)
        val tw = text.measureText(toastTitle)
        setText(ss, regular, 0f)
        val sw = if (toastSub.isNotEmpty()) text.measureText(toastSub) else 0f
        val d = S(26)
        val ph = if (toastSub.isNotEmpty()) S(52) else S(44)
        val pw = S(14) + d + S(12) + max(tw, sw) + S(22)
        val x = (width - pw) / 2
        val y = S(104)
        roundRect(c, x, y, pw, ph, ph / 2, INK, 0.86f * op)
        val ix = x + S(14)
        val iy = y + (ph - d) / 2
        val accent = when (toastKind) {
            "ok" -> GOOD
            "info" -> INFO
            else -> WARN
        }
        fill.color = argb((255 * op).roundToInt(), accent)
        c.drawCircle(ix + d / 2, iy + d / 2, d / 2, fill)
        when (toastKind) {
            "ok" -> tick(c, ix, iy, d, argb((255 * op).roundToInt(), INK))
            "info" -> label(c, "i", ix + d / 2, iy + d / 2, S(15), argb((255 * op).roundToInt(), INK), bold, 'm', 0f)
            else -> label(c, "!", ix + d / 2, iy + d / 2, S(15), argb((255 * op).roundToInt(), INK), bold, 'm', 0f)
        }
        val tx = ix + d + S(12)
        val tcol = argb((255 * op).roundToInt(), TEXT)
        if (toastSub.isNotEmpty()) {
            label(c, toastTitle, tx, y + S(19), ts, tcol, semibold, 'l', 0f)
            label(c, toastSub, tx, y + S(36), ss, argb((255 * op).roundToInt(), DIM), regular, 'l', 0f)
        } else label(c, toastTitle, tx, y + ph / 2, ts, tcol, semibold, 'l', 0f)
    }

    // ================================================================ telemetry
    private fun leds(c: Canvas, x: Float, y: Float, w: Float, h: Float, n: Int, level: Float, colors: (Float) -> Int) {
        val gap = max(1f, S(2))
        val sw = (w - gap * (n - 1)) / n
        for (i in 0 until n) {
            val v = (i + 0.5f) / n
            val col = colors(v)
            fill.color = if (v <= level) col else mix(col, INK, 0.78f)
            val x0 = x + i * (sw + gap)
            c.drawRect(x0, y, x0 + sw, y + h, fill)
        }
    }

    private fun telemetry(c: Canvas, a: AimAssist?) {
        val bw = min(S(720), width - S(60))
        val bh = S(64)
        val x = (width - bw) / 2
        val y = height - bh - S(22)
        roundRect(c, x, y, bw, bh, S(14), INK, 0.82f)
        val pad = S(16)
        val xs = floatArrayOf(x, x + bw * 0.40f, x + bw * 0.59f, x + bw * 0.78f, x + bw)
        fill.color = LINE
        for (k in 1..3) c.drawRect(xs[k], y + S(12), xs[k] + max(1f, dp * 0.6f), y + bh - S(12), fill)
        val lab = S(10)
        val value = S(14)
        val row = y + S(22)
        val barY = y + S(38)
        val barH = max(5f, S(10))
        val tr = S(1.4f)
        val hasViews = (a?.views?.size ?: 0) > 0
        // 1) overlap with the views so far (the green window = where a new view is taken)
        var x0 = xs[0] + pad
        var x1 = xs[1] - pad
        val lo = CONNECT_MIN
        val hi = (a?.overlapTrigger ?: 0.65).toFloat()
        val ov = if (hasViews) (a?.guide?.overlap ?: 0.0).toFloat().coerceIn(0f, 1f) else 0f
        val zone = { v: Float -> if (v < lo) BAD else if (v <= hi) GOOD else COVER }
        val lw = label(c, "OVERLAP", x0, row, lab, DIM, bold, 'l', tr)
        label(c, if (hasViews) "${(ov * 100).roundToInt()}%" else "–", x0 + lw + S(10), row, value,
            if (hasViews) zone(ov) else TEXT, bold, 'l', 0f)
        label(c, "${(lo * 100).roundToInt()}–${(hi * 100).roundToInt()}%", x1, row, S(11), GOOD, semibold, 'r', 0f)
        leds(c, x0, barY, x1 - x0, barH, 26, ov, zone)
        // 2) sharpness
        x0 = xs[1] + pad
        x1 = xs[2] - pad
        val sh = sharp.toFloat()
        val (sw, sc) = if (!live) "–" to DIM else if (sh >= 0.85f) "CRISP" to GOOD else if (sh >= 0.55f) "OK" to GOOD
        else "BLURRY" to WARN
        pair(c, "SHARP", sw, x0, x1, row, lab, S(11), sc, tr)
        leds(c, x0, barY, x1 - x0, barH, 10, if (live) sh else 0f) { v -> if (v < 1 / 3f) WARN else GOOD }
        // 3) motion
        x0 = xs[2] + pad
        x1 = xs[3] - pad
        val hfov = a?.hfovDeg ?: 64.0
        val sp = if (speedDegS >= 0 && live) (speedDegS / hfov).toFloat() else -1f
        val (mw, mc) = if (sp < 0) "–" to DIM else if (sp < 0.05f) "STILL" to GOOD else if (sp < 0.45f) "SMOOTH" to GOOD
        else "FAST" to BAD
        pair(c, "MOTION", mw, x0, x1, row, lab, S(11), mc, tr)
        leds(c, x0, barY, x1 - x0, barH, 10, if (sp < 0) 0f else min(1f, sp / 0.9f)) { v ->
            if (v < 0.5f) GOOD else if (v < 0.75f) WARN else BAD
        }
        // 4) targets (aim assist) / views (free)
        x0 = xs[3] + pad
        x1 = xs[4] - pad
        val total = a?.targets?.size ?: 0
        val done = a?.targetsDone() ?: 0
        if (a?.guided != false) {
            pair(c, "TARGETS", if (total > 0) "$done/$total" else "–", x0, x1, row, lab, S(12), AIM, tr)
            leds(c, x0, barY, x1 - x0, barH, 12, if (total > 0) done / total.toFloat() else 0f) { AIM }
        } else {
            pair(c, "SEGMENTS", "$views", x0, x1, row, lab, S(12), COVER, tr)
            leds(c, x0, barY, x1 - x0, barH, 12, min(1f, views / 12f)) { COVER }
        }
    }

    // ================================================================ helpers
    private fun setText(size: Float, face: Typeface, tracking: Float) {
        text.textSize = size
        text.typeface = face
        text.letterSpacing = if (size > 0) tracking / size else 0f
    }

    /** Text anchored left ('l'), centre ('m') or right ('r') of x, centred on y; its width. */
    private fun label(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, face: Typeface, anchor: Char,
                      tracking: Float, shadow: Boolean = false): Float {
        setText(size, face, tracking)
        val w = text.measureText(s)
        val fm = text.fontMetrics
        val base = y - (fm.ascent + fm.descent) / 2f
        val sx = when (anchor) {
            'm' -> x - w / 2
            'r' -> x - w
            else -> x
        }
        if (shadow) {
            text.color = argb((Color.alpha(color) * 0.9f).roundToInt(), INK)
            c.drawText(s, sx + max(1f, dp * 0.7f), base + max(1f, dp * 0.7f), text)
        }
        text.color = color
        c.drawText(s, sx, base, text)
        return w
    }

    /**
     * A telemetry name (left, dim) and its value (right) in the room between x0 and x1:
     * both made smaller when they would run into each other (on a narrow screen "MOTION"
     * and "SMOOTH" overlapped).
     */
    private fun pair(c: Canvas, name: String, value: String, x0: Float, x1: Float, y: Float, nameSize: Float,
                     valueSize: Float, valueColor: Int, tracking: Float) {
        setText(nameSize, bold, tracking)
        val nw = text.measureText(name)
        setText(valueSize, bold, 0f)
        val vw = text.measureText(value)
        val room = x1 - x0 - S(6)
        val k = if (nw + vw > room && nw + vw > 0) max(0.62f, room / (nw + vw)) else 1f
        label(c, name, x0, y, nameSize * k, DIM, bold, 'l', tracking * k)
        label(c, value, x1, y, valueSize * k, valueColor, bold, 'r', 0f)
    }

    /** `s` cut with an ellipsis to fit `maxW` at the current text settings. */
    private fun fit(s: String, maxW: Float): String {
        if (text.measureText(s) <= maxW) return s
        val n = text.breakText(s, true, maxW - text.measureText("…"), null)
        return s.substring(0, max(0, n)).trimEnd() + "…"
    }

    private fun roundRect(c: Canvas, x: Float, y: Float, w: Float, h: Float, r: Float, color: Int, op: Float) {
        fill.color = argb((Color.alpha(color) * op).roundToInt(), color)
        rect.set(x, y, x + w, y + h)
        c.drawRoundRect(rect, r, r, fill)
    }

    private fun tone(t: String): Int = when (t) {
        "good" -> GOOD
        "warn" -> WARN
        "bad" -> BAD
        "cover" -> COVER
        "aim" -> AIM
        else -> INFO
    }

    companion object {
        // the PC's live-view palette
        val TEXT = Color.rgb(0xF3, 0xF4, 0xF6)
        val DIM = Color.rgb(0xA1, 0xA8, 0xB3)
        val FAINT = Color.rgb(0x6B, 0x72, 0x80)
        val INK = Color.rgb(0x0C, 0x0E, 0x12)
        val LINE = Color.rgb(0x27, 0x2B, 0x33)
        val TRACK = Color.rgb(0x3A, 0x3F, 0x48)
        val COVER = Color.rgb(0x22, 0xD3, 0xEE)
        val GOOD = Color.rgb(0x4A, 0xDE, 0x80)
        val WARN = Color.rgb(0xFB, 0xBF, 0x24)
        val BAD = Color.rgb(0xF8, 0x71, 0x71)
        val INFO = Color.rgb(0x60, 0xA5, 0xFA)
        val AIM = Color.rgb(0xFF, 0x4F, 0xD8)
        val REC = Color.rgb(0xEF, 0x44, 0x44)
        const val CONNECT_MIN = 0.20f
        /** The animations' own pace when no frame of the scanner comes (ms: about 22 a second).
         *  Longer than a frame of the scanner (33 ms at 30 fps): while frames come, they draw. */
        const val ANIM_MS = 45L
        const val SWEEP_S = 0.7
        const val ROOM_WAIT_S = 1.5          // the grid waits this long for the PC's room after a scan's first view
        const val DEAD_TRACKER_PX = 0.2      // a drawn view ignores moves smaller than this (tracker pixels)
        const val MAX_TEX = 12               // views' grid pictures kept painted
        const val FOOT_W = 160               // a view's footprint picture (soft border), stretched over the view
        const val FOOT_H = 90
        val SWEEP = Color.rgb(0xAA, 0xF5, 0xFF)
        private val CORNERS = listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0)
        private val DIRS = listOf(1f to 0f, -1f to 0f, 0f to 1f, 0f to -1f)
        private val AIM_STATES = setOf("aim", "lock", "steady")
        private val SETTLE_STATES = setOf("start", "capture", "aim", "lock", "steady")

        fun argb(a: Int, rgb: Int) = (a.coerceIn(0, 255) shl 24) or (rgb and 0xFFFFFF)

        /** The colour between a (t = 0) and b (t = 1). */
        fun mix(a: Int, b: Int, t: Float): Int {
            val r = Color.red(a) + (Color.red(b) - Color.red(a)) * t
            val g = Color.green(a) + (Color.green(b) - Color.green(a)) * t
            val bl = Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t
            return Color.rgb(r.roundToInt(), g.roundToInt(), bl.roundToInt())
        }

    }
}
