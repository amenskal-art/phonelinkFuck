package com.iqscanner.link

import android.hardware.usb.UsbDevice
import android.os.Build
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCControl
import com.serenegiant.usb.UVCParam
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * The scanner's frames for the rest of the app: a small copy of every frame (the live
 * stream and the tracking) and, on request, the next frame at full size (a view).
 * Made on the scanner's own thread: the phone's live picture never waits for it.
 *
 * 1.1.9.4: `fresh` is the share of the picture's rows (from the top) that came with this
 * frame; the rest are the frames before's, where this frame lost data on its way over USB
 * (FrameInfo).  The tracking follows only pictures that are nearly all fresh.
 */
class FrameHub {
    class Small(val argb: IntArray, val w: Int, val h: Int, val seq: Long, val tNs: Long, val fresh: Float = 1f)
    class Gray(val data: ByteArray, val w: Int, val h: Int, val seq: Long, val tNs: Long)
    class Full(val rgbx: ByteArray, val w: Int, val h: Int)

    private val lock = ReentrantLock()
    private val fresh = lock.newCondition()
    private val fullReady = lock.newCondition()
    private var small = IntArray(0)
    private var sw = 0
    private var sh = 0
    private var gray = ByteArray(0)
    private var gw = 0
    private var gh = 0
    private var tNs = 0L
    private var freshShare = 1f
    @Volatile var seq = 0L
        private set
    @Volatile var fullWanted = false
        private set
    private var full: ByteArray? = null
    private var fullW = 0
    private var fullH = 0
    private var fullSeq = 0L

    /** From the scanner's thread: the newest small frame. Its arrays are swapped in; the
     *  previous ones come back to be filled next time (nothing is copied). */
    fun publish(argb: IntArray, w: Int, h: Int, g: ByteArray, gWidth: Int, gHeight: Int, t: Long,
                share: Float = 1f): Pair<IntArray, ByteArray> =
        lock.withLock {
            val back = small to gray
            small = argb
            sw = w
            sh = h
            gray = g
            gw = gWidth
            gh = gHeight
            tNs = t
            freshShare = share
            seq++
            fresh.signalAll()
            back
        }

    /** A copy of the newest small frame newer than `after` (waits up to timeoutMs), into `reuse` if it fits. */
    fun newerSmall(after: Long, reuse: IntArray?, timeoutMs: Long): Small? = lock.withLock {
        if (seq <= after) fresh.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (seq <= after || sw == 0) return@withLock null
        val n = sw * sh
        val out = if (reuse != null && reuse.size == n) reuse else IntArray(n)
        System.arraycopy(small, 0, out, 0, n)
        Small(out, sw, sh, seq, tNs, freshShare)
    }

    /** One frame twice: the picture (small, to show) and its tracking copy, of the very same frame. */
    class Both(val argb: IntArray, val w: Int, val h: Int, val gray: ByteArray, val gw: Int, val gh: Int,
               val seq: Long, val tNs: Long, val fresh: Float = 1f)

    /**
     * Copies of the newest frame newer than `after`, both from the same frame: the
     * tracking follows it and the screen shows it with the grid found for it (no other
     * frame shown under that grid).  The arrays are reused when they fit.
     */
    fun newerBoth(after: Long, reuseArgb: IntArray?, reuseGray: ByteArray?, timeoutMs: Long): Both? = lock.withLock {
        if (seq <= after) fresh.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (seq <= after || sw == 0 || gw == 0) return@withLock null
        val n = sw * sh
        val a = if (reuseArgb != null && reuseArgb.size == n) reuseArgb else IntArray(n)
        System.arraycopy(small, 0, a, 0, n)
        val m = gw * gh
        val g = if (reuseGray != null && reuseGray.size == m) reuseGray else ByteArray(m)
        System.arraycopy(gray, 0, g, 0, m)
        Both(a, sw, sh, g, gw, gh, seq, tNs, freshShare)
    }

    /** A copy of the newest tracking frame newer than `after`. */
    fun newerGray(after: Long, reuse: ByteArray?, timeoutMs: Long): Gray? = lock.withLock {
        if (seq <= after) fresh.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (seq <= after || gw == 0) return@withLock null
        val n = gw * gh
        val out = if (reuse != null && reuse.size == n) reuse else ByteArray(n)
        System.arraycopy(gray, 0, out, 0, n)
        Gray(out, gw, gh, seq, tNs)
    }

    /**
     * 1.1.9.4: asks the scanner's thread for a full-size frame (the USB library makes the live
     * picture small itself and gives the full size only when asked, from a frame that came
     * whole).  Set by ScannerSource.
     */
    @Volatile var askFull: (() -> Unit)? = null

    /** The next frame at full size (for a view), waiting up to timeoutMs. The array is reused
     *  by the next call: use it before asking again (views are made one after another). */
    fun takeFull(timeoutMs: Long): Full? = lock.withLock {
        val start = fullSeq
        fullWanted = true
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (fullSeq == start) {
            // (asked again now and then: a stream started again forgets the question)
            try { askFull?.invoke() } catch (_: Throwable) { }
            val left = end - System.nanoTime()
            if (left <= 0) break
            fullReady.awaitNanos(minOf(left, ASK_AGAIN_NS))
        }
        fullWanted = false
        val f = full
        if (fullSeq == start || f == null) null else Full(f, fullW, fullH)
    }

    /** From the scanner's thread while a full frame is wanted. */
    fun putFull(src: ByteBuffer, w: Int, h: Int) {
        val n = w * h * 4
        var b = full
        if (b == null || b.size != n) {
            b = ByteArray(n)
            full = b
        }
        val d = src.duplicate()
        d.clear()
        d.get(b, 0, n)
        lock.withLock {
            fullW = w
            fullH = h
            fullSeq++
            fullWanted = false
            fullReady.signalAll()
        }
    }

    fun clear() = lock.withLock {
        sw = 0
        gw = 0
        seq = 0L
    }

    companion object {
        private val ASK_AGAIN_NS = TimeUnit.MILLISECONDS.toNanos(300)
    }
}

/**
 * 1.1.9.4: the scanner's stream over the last second: the frames that came over USB a second,
 * the shares of them that lost data on their way (USB packets lost, the camera's error flag),
 * that could be shown only in part (the rows before the loss) or not at all, and that the
 * decoder never got to (a newer one was waiting); USB packets lost a second; the decoding time.
 */
class StreamHealth(@JvmField val framesPerS: Float, @JvmField val damaged: Float, @JvmField val partial: Float,
                   @JvmField val failed: Float, @JvmField val skipped: Float, @JvmField val packetsLostPerS: Float,
                   @JvmField val decodeMs: Float) {
    /** Frames not shown whole: in part, or not at all. */
    val notWhole: Float get() = (partial + failed).coerceAtMost(1f)

    /** For the developer menu. */
    fun text(): String {
        fun pc(v: Float) = "${(v * 100).roundToInt()}%"
        return "Over USB: ${framesPerS.roundToInt()} frames a second · ${pc(damaged)} lost data on the way " +
            "(${"%.1f".format(Locale.ROOT, packetsLostPerS)} packets a second) · ${pc(partial)} shown in part · " +
            "${pc(failed)} not at all · ${pc(skipped)} skipped · decoding ${"%.1f".format(Locale.ROOT, decodeMs)} ms"
    }
}

/**
 * 1.1.9.4: what the USB library says about a frame (after its pixels: UVCPreview.h): its size,
 * whether it is the scanner's full frame or the live picture, how many rows from the top came
 * with it, and the stream's counts since it started.  null: a frame without it (uncompressed
 * modes: the scanner's full frame, whole).
 */
class FrameInfo(@JvmField val width: Int, @JvmField val height: Int, @JvmField val flags: Int,
                @JvmField val freshRows: Int, @JvmField val decodeUs: Int,
                @JvmField val framesIn: Int, @JvmField val damaged: Int, @JvmField val packetsLost: Int,
                @JvmField val partial: Int, @JvmField val failed: Int, @JvmField val skipped: Int,
                @JvmField val decoderTid: Int) {
    val full: Boolean get() = flags and FULL != 0
    val whole: Boolean get() = flags and WHOLE != 0
    /** The share of the rows that came with this frame. */
    val fresh: Float get() = if (height > 0) (freshRows.toFloat() / height).coerceIn(0f, 1f) else 1f

    companion object {
        const val BYTES = 64                     // UVCCamera.FRAME_INFO_BYTES
        const val MAGIC = 0x4C535149             // "IQSL"
        const val FULL = 1
        const val PARTIAL = 2
        const val WHOLE = 4

        fun read(b: ByteBuffer): FrameInfo? {
            val cap = b.capacity()
            if (cap < BYTES) return null
            val o = cap - BYTES
            val d = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            if (d.getInt(o) != MAGIC) return null
            val w = d.getInt(o + 8)
            val h = d.getInt(o + 12)
            if (w <= 0 || h <= 0 || w.toLong() * h * 4 + BYTES > cap) return null
            return FrameInfo(w, h, d.getInt(o + 16), d.getInt(o + 20), d.getInt(o + 24), d.getInt(o + 28),
                d.getInt(o + 32), d.getInt(o + 36), d.getInt(o + 40), d.getInt(o + 44), d.getInt(o + 48),
                d.getInt(o + 52))
        }
    }
}

/** One mode of the scanner (a UVCAndroid Size, kept in `size`), plain for the tests. */
class Mode(@JvmField val type: Int, @JvmField val width: Int, @JvmField val height: Int, @JvmField val fps: Int,
           @JvmField val rates: List<Int>, @JvmField val size: Any? = null) {
    fun at(f: Int) = Mode(type, width, height, f, rates, size)
}

/**
 * The mode to open from the scanner's list: the largest 16:9 mode up to `cap` lines,
 * MJPEG first (it is what reaches full resolution on USB 2), at its highest rate; above
 * the cap only when the scanner has nothing at or under it (then its smallest).
 * Uncompressed modes only at a rate USB 2 can carry (a 4K one "at 30" cannot: it sends
 * nothing).  `lines`: the 16:9 heights offered from 720 up (the settings' choice);
 * `pool`: the modes it picks from.
 */
class Pick(@JvmField val best: Mode?, @JvmField val lines: List<Int>, @JvmField val pool: List<Mode>) {
    companion object {
        const val MJPEG = 0x07                  // UVCCamera.UVC_VS_FRAME_MJPEG
        const val UNCOMPRESSED = 0x05           // UVCCamera.UVC_VS_FRAME_UNCOMPRESSED
        /** USB 2's isochronous ceiling (3 x 1024 bytes every 125 us), with a margin. */
        const val USB2_BYTES_S = 22_000_000L

        fun of(list: List<Mode>, cap: Int): Pick {
            val modes = list.mapNotNull { fit(it) }.ifEmpty { list }
            fun wide(s: Mode) = kotlin.math.abs(s.width.toDouble() / s.height - 16.0 / 9.0) < 0.02
            val pool = modes.filter { wide(it) && it.fps >= 15 }.ifEmpty { modes.filter { wide(it) } }.ifEmpty { modes }
            val lines = pool.map { it.height }.filter { it >= 720 }.distinct().sorted()
            val mj = { s: Mode -> if (s.type == MJPEG) 1 else 0 }
            val under = pool.filter { it.height <= cap }
            val best = if (under.isNotEmpty()) {
                under.sortedWith(compareByDescending<Mode> { it.width.toLong() * it.height }
                    .thenByDescending(mj).thenByDescending { it.fps }).first()
            } else {
                pool.sortedWith(compareBy<Mode> { it.width.toLong() * it.height }
                    .thenByDescending(mj).thenByDescending { it.fps }).firstOrNull()
            }
            return Pick(best, lines, pool)
        }

        /** The mode at the highest rate this app can take (uncompressed: what fits USB 2), or null. */
        fun fit(s: Mode): Mode? = when (s.type) {
            MJPEG -> s
            UNCOMPRESSED -> {
                val f = (s.rates + s.fps).filter { it > 0 }.distinct().sortedDescending()
                    .firstOrNull { s.width.toLong() * s.height * 2L * it <= USB2_BYTES_S }
                when (f) {
                    null -> null
                    s.fps -> s
                    else -> s.at(f)
                }
            }
            else -> null
        }

        /** The next 16:9 height below `from` this scanner offers, or null. */
        fun lower(list: List<Mode>, from: Int): Int? = of(list, Int.MAX_VALUE).pool.map { it.height }
            .filter { it < from }.maxOrNull()

        fun same(a: Mode, w: Int, h: Int, type: Int) = a.width == w && a.height == h && a.type == type

        /** "4K", "1440p", "1080p", ... */
        fun label(lines: Int) = if (lines >= 2160) "4K" else "${lines}p"
    }
}

/**
 * The 3D scanner on the phone's USB-C port (USB video class), through UVCAndroid.
 * Opens it at its largest 16:9 mode (its native resolution).  Every frame arrives as
 * RGBX on the scanner's own thread and is made small there (1280 x 720 for the live
 * stream and the screen, about 320 x 180 for the tracking); the full frame is copied
 * only for a view.  The screen shows the frames the tracking followed, each with the
 * grid found for it (HudView): the library's own preview went straight to the screen,
 * ahead of the tracking, and the grid could not stay on it.
 *
 * 1.1.9.2: the library (UVCAndroid 1.0.13, built in the project: uvccamera/README.md) only
 * hands the frames over (UVC_QUIRK_FRAMES_ONLY).  Up to 1.1.9 its own preview ran into a
 * hidden 2 x 2 px SurfaceView: every frame was copied whole into a surface nobody saw,
 * and that view made the whole window translucent, with a tiny layer the display had to
 * shrink 30-fold.  The library needs no surface to deliver the frames.  And the USB video
 * transfers are 32 packets each again (64 ms of video on its way; 1.0.13 had cut them to
 * 8 ms for every phone to fix MediaTek hosts): a short wait of the USB thread no longer
 * loses frames.  MediaTek phones keep the small transfers they need.
 */
class ScannerSource(private val prefs: PhonePrefs, private val cb: Callback) {

    interface Callback {
        fun onScannerState(state: State, text: String)
        fun onScannerLive(id: ScannerId, w: Int, h: Int)
        fun onScannerControlsReady()
        /** A resolution did not work on this phone and a smaller one is used (ScannerSource.note). */
        fun onScannerNote(text: String)
    }

    enum class State { NONE, ASKING, OPENING, LIVE, REFUSED, ERROR }

    companion object {
        const val STALL_MS = 4000L          // no frame this long while plugged in: start it again
        const val SLOW_MS = 8000L           // above 1080 lines: this long under SLOW_SHARE of its rate steps down
        const val SLOW_SHARE = 0.5f
        const val DAMAGED_MS = 10000L       // 1080 lines or more: this long with DAMAGED_SHARE of the frames not whole steps down
        const val DAMAGED_SHARE = 0.5f

        /**
         * A MediaTek phone: its USB host refuses big isochronous transfers (a black picture:
         * UVCAndroid 1.0.13 cut them to 4 packets for every phone because of it).  As the
         * library's own check, and the chip maker where Android names it (12+).
         */
        fun isMediaTek(): Boolean {
            val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
            val hw = Build.HARDWARE.orEmpty().lowercase(Locale.ROOT)
            val board = Build.BOARD.orEmpty().lowercase(Locale.ROOT)
            return soc.lowercase(Locale.ROOT).contains("mediatek") || hw.startsWith("mt") || hw.contains("mediatek") ||
                board.startsWith("mt6") || board.startsWith("mt8")
        }
    }

    /**
     * Small USB video transfers (4 packets: what MediaTek hosts take) instead of 32: on a
     * MediaTek phone, or once a scanner opened with big ones sent no picture at all (until
     * the app closes).  A host that refuses the first big transfer gets small ones anyway
     * (the library tries again by itself).
     */
    @Volatile var smallTransfers = isMediaTek()
        private set
    /** Why the transfers are small, for the developer menu ("" while they are big). */
    @Volatile private var smallWhy = if (smallTransfers) "MediaTek" else ""

    /** The USB video transfers in use, for the developer menu. */
    val transfersText: String
        get() = if (smallTransfers) "small USB transfers ($smallWhy)" else "48 USB transfers of 32 packets"

    /**
     * 1.1.9.3: the mode is picked from the scanner's own list while the library opens it.
     * Up to 1.1.9.2 the app asked for the list before opening — the library has it only
     * once the scanner is open, so the answer was empty — and the library then opened
     * the scanner at its largest mode (4K or more), whatever the Resolution setting said:
     * four times the work every frame (the live view lagged and froze on a fast phone),
     * and with no list the settings showed no Resolution choice at all.
     */
    private val chooser = UVCParam.SizeChooser { list -> pickSize(list).also { bestSize = it } }

    private fun modeOf(s: Size) = Mode(s.type, s.width, s.height, s.fps, s.fpsList?.toList() ?: emptyList(), s)

    /** The library's Size for a mode (at the mode's rate: an uncompressed one may run slower than its top). */
    private fun sizeOf(m: Mode?): Size? {
        val s = m?.size as? Size ?: return null
        return if (s.fps == m.fps) s else s.clone().also { it.fps = m.fps }
    }

    /** The library hands the frames over only (no preview surface), with this phone's transfers. */
    private fun param(size: Size?) = UVCParam(size, UVCCamera.UVC_QUIRK_FRAMES_ONLY or
        (if (smallTransfers) UVCCamera.UVC_QUIRK_SMALL_ISO_TRANSFERS else 0), chooser)

    private fun open(h: ICameraHelper, size: Size?) = h.openCamera(param(size))

    val frames = FrameHub()
    @Volatile var state = State.NONE
        private set
    @Volatile var id: ScannerId? = null
        private set
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set
    @Volatile var fps = 0f
        private set
    /** The mode it runs in, for the developer menu ("1920×1080 MJPEG · 30 fps"). */
    @Volatile var mode = ""
        private set

    private var helper: ICameraHelper? = null
    private var fpsN = 0
    private var fpsT = 0L
    // the scanner thread's own work arrays
    private var work = IntArray(0)
    private var grayWork = ByteArray(0)
    private var rowA = IntArray(0)
    private var rowB = IntArray(0)
    @Volatile var badFrames = 0
        private set
    /** Times the picture stopped and was started again (developer menu). */
    @Volatile var restarts = 0
        private set
    @Volatile private var lastFrameMs = 0L
    @Volatile private var liveSinceMs = 0L
    @Volatile private var bestSize: Size? = null
    /** The longest wait between two frames since the last look (a stutter shows here first). */
    @Volatile private var worstGapMs = 0L
    /** The 16:9 heights this scanner offers at a smooth frame rate (the settings screen's choice). */
    @Volatile var lines: List<Int> = emptyList()
        private set
    /** The scanner's whole list as last read (stepping down picks from it again). */
    @Volatile private var allSizes: List<Mode> = emptyList()
    /** This opening's mode was checked against the list once (no loop of reopenings). */
    @Volatile private var corrected = false
    /** Why the scanner runs below the chosen resolution ("" when it does not), for the settings. */
    @Volatile var note = ""
        private set

    /** 1.1.9.4: what the USB library said with the last frame (its counts since the stream started). */
    @Volatile private var lastInfo: FrameInfo? = null
    private var healthFrom: FrameInfo? = null
    private var healthFromMs = 0L
    /** 1.1.9.4: how the frames came over USB in the last second or so (null: no figures yet). */
    @Volatile var health: StreamHealth? = null
        private set
    /** 1.1.9.4: the resolution was stepped down once for damaged frames since plugging in. */
    private var damageStepped = false
    private var damageSinceMs = 0L
    /** The share of frames not whole, steadied over a few seconds (scenes change). */
    private var damageEma = 0f

    fun takeWorstGap(): Long {
        val g = worstGapMs
        worstGapMs = 0L
        return g
    }

    /** Opened again at the resolution now chosen (prefs.maxLines). */
    fun reopen() {
        val h = helper ?: return
        if (state != State.LIVE) return
        try {
            val list = h.getSupportedSizeList()
            val best = if (list.isNullOrEmpty()) pickMode(allSizes) else pickSize(list)
            note = ""
            if (best != null && best.width == width && best.height == height && best.type == type) return
            bestSize = best
            corrected = true
            liveSinceMs = nowMs()
            setState(State.OPENING, "Changing the resolution…")
            h.closeCamera()
            open(h, best)
        } catch (_: Exception) {
        }
    }

    /** The type of the mode running now (MJPEG or uncompressed). */
    @Volatile private var type = 0

    /**
     * The mode running now gave nothing (or kept stopping, or could not start): the next
     * smaller resolution instead, kept as this phone's choice (the settings show it) and
     * said in a note.  `from`: the height that failed.  False when there is none smaller.
     */
    private fun stepDown(h: ICameraHelper, from: Int, why: String): Boolean {
        val lower = Pick.lower(allSizes, from) ?: return false
        prefs.maxLines = lower
        val best = pickMode(allSizes) ?: return false
        if (best.height >= from) return false
        note = "${Pick.label(from)} $why on this phone, so it runs at ${Pick.label(best.height)}."
        cb.onScannerNote(note)
        bestSize = best
        corrected = true
        stallStage = 0
        liveSinceMs = nowMs()
        lastFrameMs = 0L
        setState(State.OPENING, "Trying ${Pick.label(best.height)}…")
        try {
            h.closeCamera()
            open(h, best)
        } catch (_: Exception) {
        }
        return true
    }
    private var stallStage = 0
    private var stallActionMs = 0L

    fun start() {
        if (helper != null) return
        // 1.1.9.4: a full-size frame for a segment is asked of the USB library, which makes
        // the live picture small itself and gives the full size only on request
        frames.askFull = { UVCCamera.requestFullFrame() }
        helper = CameraHelper().also { it.setStateCallback(stateCallback) }
    }

    fun stop() {
        val h = helper
        helper = null
        try { h?.release() } catch (_: Exception) { }
        frames.clear()
        setState(State.NONE, "")
    }

    fun control(): UVCControl? = try { helper?.getUVCControl() } catch (_: Exception) { null }

    @Volatile private var bridgeFor: UVCControl? = null
    @Volatile private var bridge: ControlBridge? = null

    /** The settings of the scanner opened now (one bridge per opening: it remembers what it read). */
    fun settings(): ControlBridge? {
        val c = control() ?: return null
        if (bridgeFor !== c) {
            bridgeFor = c
            bridge = ControlBridge(c)
        }
        return bridge
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L

    /**
     * Once a second (from the activity): a scanner whose stream stopped while it is still
     * plugged in is started again by itself — first its stream, then a full reopening;
     * only then is the user asked to plug it in again.  (A scanner flooded with settings
     * requests, or a USB hiccup, could leave the live view frozen on the phone and the PC
     * until it was unplugged.)  1.1.9.3: a resolution above 1080 lines that sends nothing
     * or keeps stopping goes one step down first (4K was more than some phones or their
     * USB could carry: 1.1.9.2 kept trying it, then gave up with an error), and a scanner
     * that sends nothing even at 1080 tries the next one down before giving up.
     */
    fun checkStall() {
        if (state != State.LIVE) {
            stallStage = 0
            return
        }
        val h = helper ?: return
        val now = nowMs()
        updateHealth(now)
        val last = maxOf(lastFrameMs, liveSinceMs)
        if (last == 0L || now - last < STALL_MS) {
            if (stallStage != 0 && now - lastFrameMs < STALL_MS) stallStage = 0       // flowing again
            checkSlow(h, now)
            checkDamaged(h, now)
            return
        }
        if (stallStage > 0 && now - stallActionMs < STALL_MS * stallStage) return  // the last try needs its time
        restarts++
        stallActionMs = now
        val nothing = lastFrameMs == 0L          // not one frame since this opening
        val why = if (nothing) "sent nothing" else "kept stopping"
        if (height > 1080 && stepDown(h, height, why)) return
        when (stallStage) {
            0 -> {
                stallStage = 1
                try {
                    h.stopPreview()
                    h.startPreview()
                    h.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_RGBX)
                } catch (_: Exception) {
                }
            }
            1 -> {
                stallStage = 2
                liveSinceMs = now
                if (nothing && !smallTransfers) {
                    // not one frame since it opened, with big USB transfers: a host that
                    // takes them but sends nothing (as MediaTek ones that refuse them): small ones
                    smallTransfers = true
                    smallWhy = "nothing with big ones"
                }
                try {
                    h.closeCamera()
                    open(h, bestSize)
                } catch (_: Exception) {
                }
            }
            else -> {
                if (stepDown(h, height, why)) return
                stallStage = 0
                setState(State.ERROR, "The scanner stopped streaming. Unplug it and plug it in again.")
            }
        }
    }

    private var slowSinceMs = 0L

    /**
     * Above 1080 lines, a stream far slower than its mode (under half its rate for
     * SLOW_MS: the phone can't keep up with the bigger frames, or its USB can't carry
     * them) steps down too: the smooth live view comes first.
     */
    private fun checkSlow(h: ICameraHelper, now: Long) {
        val rate = bestSize?.fps ?: 0
        val slow = height > 1080 && rate > 0 && lastFrameMs != 0L && now - liveSinceMs > SLOW_MS &&
            fps < SLOW_SHARE * rate
        if (!slow) {
            slowSinceMs = 0L
            return
        }
        if (slowSinceMs == 0L) slowSinceMs = now
        if (now - slowSinceMs < SLOW_MS) return
        slowSinceMs = 0L
        stepDown(h, height, "ran at only ${fps.roundToInt()} fps")
    }

    /**
     * 1.1.9.4: the frames of the last second from the USB library's counts (FrameInfo): how
     * many came, how many lost data on their way, how many could be shown only in part or not
     * at all.  For the developer menu and the PC's log; and checkDamaged.
     */
    private fun updateHealth(now: Long) {
        val i = lastInfo ?: run {
            health = null
            return
        }
        val from = healthFrom
        if (from == null || i.framesIn < from.framesIn) {        // (a stream started again: counts from 0)
            healthFrom = i
            healthFromMs = now
            return
        }
        val ms = now - healthFromMs
        if (ms < 900L) return
        val n = i.framesIn - from.framesIn
        val s = ms / 1000f
        health = StreamHealth(n / s, share(i.damaged - from.damaged, n), share(i.partial - from.partial, n),
            share(i.failed - from.failed, n), share(i.skipped - from.skipped, n + i.skipped - from.skipped),
            (i.packetsLost - from.packetsLost) / s, i.decodeUs / 1000f)
        healthFrom = i
        healthFromMs = now
    }

    private fun share(a: Int, n: Int) = if (n > 0) (a.toFloat() / n).coerceIn(0f, 1f) else 0f

    /**
     * 1.1.9.4: at 1080 lines or more, a stream where most frames lose data on their way over
     * this phone's USB (shown only in part, or not at all) for DAMAGED_MS steps down once: a
     * smaller frame needs fewer USB packets, so far fewer frames lose one (the picture and
     * the tracking get whole frames again).  Once per plugging in: a resolution picked again
     * in the settings is kept.
     */
    private fun checkDamaged(h: ICameraHelper, now: Long) {
        val hl = health
        if (hl == null || now - liveSinceMs < 3000L) {
            damageEma = 0f
            damageSinceMs = 0L
            return
        }
        damageEma += 0.25f * (hl.notWhole - damageEma)
        val bad = !damageStepped && height >= 1080 && hl.framesPerS >= 5f && damageEma >= DAMAGED_SHARE
        if (!bad) {
            damageSinceMs = 0L
            return
        }
        if (damageSinceMs == 0L) damageSinceMs = now
        if (now - damageSinceMs < DAMAGED_MS) return
        damageSinceMs = 0L
        damageStepped = true
        stepDown(h, height, "lost data on this phone's USB in ${(damageEma * 100).roundToInt()}% of its frames")
    }

    private fun setState(s: State, text: String) {
        state = s
        cb.onScannerState(s, text)
    }

    /**
     * The mode to open from the scanner's list (Pick.of), and the settings' choice of
     * resolutions with it.  null: no list.
     */
    private fun pickSize(list: List<Size>?): Size? {
        if (list.isNullOrEmpty()) return null
        return pickMode(list.map { modeOf(it) })
    }

    private fun pickMode(modes: List<Mode>): Size? {
        if (modes.isEmpty()) return null
        allSizes = modes
        val p = Pick.of(modes, prefs.maxLines)
        lines = p.lines
        return sizeOf(p.best)
    }

    private fun allowed(sid: ScannerId, withSerial: Boolean): Boolean {
        val locked = prefs.lockedScanner ?: return true
        return if (withSerial) locked.matches(sid) else (locked.vid == sid.vid && locked.pid == sid.pid)
    }

    private val frameCallback = IFrameCallback { frame: ByteBuffer -> onFrame(frame) }

    /**
     * On the scanner's thread: a view's full frame when one is wanted, then the small copies.
     * 1.1.9.4: from MJPEG the USB library hands over the live picture, already small (made so
     * by the JPEG decoder itself), and the scanner's full frame only when asked (FrameInfo
     * says which); uncompressed modes still give the full frame every time.
     */
    private fun onFrame(frame: ByteBuffer) {
        val info = FrameInfo.read(frame)
        if (info != null) lastInfo = info
        val full = info == null || info.full
        val w = info?.width ?: width
        val h = info?.height ?: height
        if (w <= 0 || h <= 0 || frame.capacity() < w * h * 4) {
            badFrames++
            return
        }
        try {
            // a segment only from a frame that came whole
            if (full && frames.fullWanted && (info == null || info.whole)) frames.putFull(frame, w, h)
            // the live picture: the full frame made small as the library makes it (1/2, 1/4, 1/8),
            // or the library's own live picture as it is
            val f = when {
                info == null -> Pixels.factor(w, Pixels.LIVE_MAX_W)
                full -> Pixels.liveDenom(w)
                else -> 1
            }
            val sw = w / f
            val sh = h / f
            if (work.size != sw * sh) work = IntArray(sw * sh)
            if (rowA.size < w) {
                rowA = IntArray(w)
                rowB = IntArray(w)
            }
            Pixels.shrinkRgbx(frame, w, h, f, work, rowA, rowB)
            val g = Pixels.nearFactor(sw, Pixels.TRACK_W)
            val gw = sw / g
            val gh = sh / g
            if (grayWork.size != gw * gh) grayWork = ByteArray(gw * gh)
            Pixels.grayOf(work, sw, sh, g, grayWork)
            val back = frames.publish(work, sw, sh, grayWork, gw, gh, System.nanoTime(), info?.fresh ?: 1f)
            work = back.first
            grayWork = back.second
        } catch (_: RuntimeException) {
            badFrames++
            return
        }
        val t = nowMs()
        if (lastFrameMs != 0L && t - lastFrameMs > worstGapMs) worstGapMs = t - lastFrameMs
        lastFrameMs = t
        fpsN++
        val now = System.currentTimeMillis()
        if (fpsT == 0L) fpsT = now
        if (now - fpsT >= 1000) {
            fps = fpsN * 1000f / (now - fpsT)
            fpsN = 0
            fpsT = now
        }
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            val sid = ScannerId.of(device)
            if (!allowed(sid, withSerial = false)) {
                setState(State.REFUSED, "This scanner is not the one registered to this phone.")
                return
            }
            setState(State.ASKING, "Allow IQScanner Link to use the scanner")
            helper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            val sid = ScannerId.of(device)            // the serial number is readable now
            if (!allowed(sid, withSerial = true)) {
                setState(State.REFUSED, "This scanner is not the one registered to this phone.")
                return
            }
            id = sid
            setState(State.OPENING, "Opening ${sid.name}…")
            val h = helper ?: return
            // the mode is picked by the chooser as the library opens it (only then does it have
            // the scanner's list); a list known already (still open from before) picks it now
            val list = try { h.getSupportedSizeList() } catch (_: Exception) { null }
            val best = pickSize(list)
            bestSize = best
            corrected = false
            open(h, best)
        }

        override fun onCameraOpen(device: UsbDevice) {
            val h = helper ?: return
            val sz = h.getPreviewSize()
            // the mode against the scanner's list, now that the library has it: the settings'
            // resolutions, and (once per plugging in) the chosen mode if another one opened
            val list = try { h.getSupportedSizeList() } catch (_: Exception) { null }
            val best = pickSize(list)
            if (best != null && sz != null && !corrected && !Pick.same(modeOf(best), sz.width, sz.height, sz.type)) {
                corrected = true
                bestSize = best
                try {
                    h.closeCamera()
                    open(h, best)
                } catch (_: Exception) {
                }
                return
            }
            corrected = true
            h.startPreview()
            width = sz?.width ?: 1280
            height = sz?.height ?: 720
            type = sz?.type ?: 0
            mode = "${width}×$height " + (if (sz?.type == UVCCamera.UVC_VS_FRAME_MJPEG) "compressed" else "uncompressed") +
                (if ((sz?.fps ?: 0) > 0) " · ${sz?.fps} fps" else "")
            // (no surface: the library hands the frames over only, UVC_QUIRK_FRAMES_ONLY)
            // every frame, as RGBX: no conversion on the scanner's thread before ours
            try { h.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_RGBX) } catch (_: Exception) { }
            val sid = id ?: ScannerId.of(device)
            liveSinceMs = nowMs()
            lastFrameMs = 0L
            setState(State.LIVE, "${sid.name} · ${width}×$height")
            cb.onScannerLive(sid, width, height)
            cb.onScannerControlsReady()
        }

        override fun onCameraClose(device: UsbDevice) {}

        override fun onDeviceClose(device: UsbDevice) {}

        override fun onDetach(device: UsbDevice) {
            id = null
            stallStage = 0
            corrected = false
            damageStepped = false
            lastInfo = null
            healthFrom = null
            health = null
            bridgeFor = null
            bridge = null
            fps = 0f
            frames.clear()
            setState(State.NONE, "Plug your 3D scanner into this phone (USB-C)")
        }

        override fun onCancel(device: UsbDevice) {
            setState(State.ERROR, "Access to the scanner was not allowed. Unplug it and plug it in again to retry.")
        }

        override fun onError(device: UsbDevice, e: CameraException) {
            // a resolution above 1080 lines that would not start: the next one down
            val h = helper
            val tried = bestSize?.height ?: 0
            if (h != null && tried > 1080 && stepDown(h, tried, "would not start")) return
            // (the library's own message would name the device type; IQScanner words instead)
            setState(State.ERROR, "The scanner could not start. Unplug it and plug it in again.")
        }
    }
}

/**
 * The scanner's settings over USB (exposure, white balance, focus, …): the PC edits
 * them, the phone applies them and keeps them locked (ControlKeeper).
 *
 * Automatic exposure is a mode of the scanner (UVC: 1 manual, 2 auto, 4 shutter
 * priority, 8 aperture priority), and scanners support different ones: switching it
 * back on tries the scanner's own default, then aperture priority, then auto, and
 * checks that it took (the library's own switch picked one mode only, which a scanner
 * without it ignored: automatic exposure never came back on).
 */
class ControlBridge(private val c: UVCControl) : SettingsDevice {

    private class Spec(val enabled: () -> Boolean, val limit: () -> IntArray?, val get: () -> Int,
                       val set: (Int) -> Unit, val autoEnabled: (() -> Boolean)? = null,
                       val getAuto: (() -> Boolean)? = null, val setAuto: ((Boolean) -> Unit)? = null,
                       val fmt: String = "", val options: List<Pair<Int, String>>? = null)

    private var aeDefault = -1                  // the scanner's default exposure mode (read once)

    private fun aeAuto(mode: Int) = mode == AE_AUTO || mode == AE_APERTURE

    private fun setAe(on: Boolean) {
        val now = c.getAutoExposureMode()
        if (on) {
            if (aeAuto(now)) return
            if (aeDefault < 0) aeDefault = try { c.updateAutoExposureModeLimit()?.getOrNull(2) ?: 0 } catch (_: Exception) { 0 }
            val tries = LinkedHashSet<Int>()
            if (aeAuto(aeDefault)) tries.add(aeDefault)
            tries.add(AE_APERTURE)
            tries.add(AE_AUTO)
            for (m in tries) {
                c.setAutoExposureMode(m)
                if (aeAuto(c.getAutoExposureMode())) return
            }
        } else {
            if (now == AE_MANUAL || now == AE_SHUTTER) return
            for (m in listOf(AE_MANUAL, AE_SHUTTER)) {
                c.setAutoExposureMode(m)
                val got = c.getAutoExposureMode()
                if (got == AE_MANUAL || got == AE_SHUTTER) return
            }
        }
    }

    private val specs: Map<String, Spec> = linkedMapOf(
        "exposure" to Spec({ c.isExposureTimeAbsoluteEnable() }, { c.updateExposureTimeAbsoluteLimit() },
            { c.getExposureTimeAbsolute() }, { c.setExposureTimeAbsolute(it) }, { c.isAutoExposureModeEnable() },
            { aeAuto(c.getAutoExposureMode()) }, { setAe(it) }, fmt = "100us"),
        "gain" to Spec({ c.isGainEnable() }, { c.updateGainLimit() }, { c.getGain() }, { c.setGain(it) }),
        "brightness" to Spec({ c.isBrightnessEnable() }, { c.updateBrightnessLimit() }, { c.getBrightness() },
            { c.setBrightness(it) }),
        "contrast" to Spec({ c.isContrastEnable() }, { c.updateContrastLimit() }, { c.getContrast() },
            { c.setContrast(it) }),
        "gamma" to Spec({ c.isGammaEnable() }, { c.updateGammaLimit() }, { c.getGamma() }, { c.setGamma(it) }),
        "backlight" to Spec({ c.isBacklightCompEnable() }, { c.updateBacklightCompLimit() }, { c.getBacklightComp() },
            { c.setBacklightComp(it) }),
        "powerline" to Spec({ c.isPowerlineFrequencyEnable() }, { c.updatePowerlineFrequencyLimit() },
            { c.getPowerlineFrequency() }, { c.setPowerlineFrequency(it) },
            options = listOf(0 to "Off", 1 to "50 Hz", 2 to "60 Hz")),
        "white_balance" to Spec({ c.isWhiteBalanceEnable() }, { c.updateWhiteBalanceLimit() },
            { c.getWhiteBalance() }, { c.setWhiteBalance(it) }, { c.isWhiteBalanceAutoEnable() },
            { c.getWhiteBalanceAuto() }, { c.setWhiteBalanceAuto(it) }),
        "saturation" to Spec({ c.isSaturationEnable() }, { c.updateSaturationLimit() }, { c.getSaturation() },
            { c.setSaturation(it) }),
        "hue" to Spec({ c.isHueEnable() }, { c.updateHueLimit() }, { c.getHue() }, { c.setHue(it) },
            { c.isHueAutoEnable() }, { c.getHueAuto() }, { c.setHueAuto(it) }),
        "sharpness" to Spec({ c.isSharpnessEnable() }, { c.updateSharpnessLimit() }, { c.getSharpness() },
            { c.setSharpness(it) }),
        "focus" to Spec({ c.isFocusAbsoluteEnable() }, { c.updateFocusAbsoluteLimit() }, { c.getFocusAbsolute() },
            { c.setFocusAbsolute(it) }, { c.isFocusAutoEnable() }, { c.getFocusAuto() }, { c.setFocusAuto(it) }),
        "zoom" to Spec({ c.isZoomAbsoluteEnable() }, { c.updateZoomAbsoluteLimit() }, { c.getZoomAbsolute() },
            { c.setZoomAbsolute(it) }),
        // 1.1.9 "Low-light boost": may the scanner slow its frame rate to expose longer in the
        // dark (with automatic exposure).  Many scanners answer only its value, not a range.
        "ae_priority" to Spec({ c.isAutoExposurePriorityEnable() },
            { (try { c.updateAutoExposurePriorityLimit() } catch (_: Exception) { null })
                ?.takeIf { it.size >= 3 && it[1] > it[0] } ?: intArrayOf(0, 1, 0) },
            { c.getAutoExposurePriority() }, { c.setAutoExposurePriority(it) },
            options = listOf(0 to "Off · steady, smooth live view", 1 to "On · brighter in dark rooms")),
    )

    /** Every setting this scanner really has (the PC hides the ones that can't change). */
    override fun list(): List<ControlItem> {
        val out = ArrayList<ControlItem>()
        for ((key, s) in specs) {
            try {
                if (!s.enabled()) continue
                val lim = s.limit() ?: continue
                if (lim.size < 3) continue
                val autoOk = s.autoEnabled?.invoke() ?: false
                val opts = s.options?.filter { it.first in lim[0]..lim[1] }
                out.add(ControlItem(key, lim[0], lim[1], lim[2], s.get(), autoOk,
                    if (autoOk) (s.getAuto?.invoke() ?: false) else false, s.fmt, opts))
            } catch (_: Exception) {
            }
        }
        return out
    }

    override fun set(key: String, value: Int?, auto: Boolean?) {
        val s = specs[key] ?: return
        if (auto == true) {
            s.setAuto?.invoke(true)
            return
        }
        if (auto == false || (value != null && s.getAuto?.invoke() == true)) s.setAuto?.invoke(false)  // a value means manual
        if (value != null) s.set(value)
    }

    /** (value, auto) now. */
    override fun read(key: String): Pair<Int, Boolean>? {
        val s = specs[key] ?: return null
        return try {
            s.get() to (s.getAuto?.invoke() ?: false)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val AE_MANUAL = 1
        const val AE_AUTO = 2
        const val AE_SHUTTER = 4
        const val AE_APERTURE = 8
    }
}
