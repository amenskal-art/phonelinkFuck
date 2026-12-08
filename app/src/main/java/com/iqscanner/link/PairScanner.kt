package com.iqscanner.link

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.AttributeSet
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.EnumMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the PC's pairing code with this phone's own (back) camera, inside the app's
 * screen.  Nothing else opens: the app is never stopped while pairing, so the USB
 * scanner and the link keep running, and Android has no second screen to close.
 *
 * Camera2 with two outputs: the preview on a TextureView, and the brightness of the
 * newest frame (the Y plane of YUV_420_888) for ZXing's QR reader on its own thread.
 * Frames that arrive while one is being read are dropped (no queue, no delay).
 * The USB scanner is not a Camera2 device to this app (it is read over USB directly),
 * and an external camera is never chosen, so the two never compete.
 */
class PairScanner(
    private val ctx: Context,
    private val view: TextureView,
    /** The screen's rotation now (Surface.ROTATION_*). */
    private val displayRotation: () -> Int,
    private val listener: Listener,
) {
    interface Listener {
        /** A QR code was read (on the main thread). */
        fun onPairCode(text: String)

        /** The camera could not be used (on the main thread), in the user's words. */
        fun onPairProblem(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    // one camera thread and one decoder thread for the scanner's life: a late camera
    // callback always finds its thread (and closes what is no longer wanted)
    private val camThread = HandlerThread("iqs-pair-camera").also { it.start() }
    private val cam = Handler(camThread.looper)
    private val decodeThread = HandlerThread("iqs-pair-decode").also { it.start() }
    private val decoder = Handler(decodeThread.looper)
    private val lock = Any()                   // the camera objects and gen, across the threads
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    @Volatile private var previewSize: Size? = null
    @Volatile private var sensorDeg = 90
    @Volatile private var gen = 0
    @Volatile private var busy = false
    private var luma = ByteArray(0)        // filled on the camera thread while not busy, read on the decoder's
    private var frames = 0
    private val qr = QRCodeReader()
    private val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
        put(DecodeHintType.TRY_HARDER, true)
    }

    /** Reading is wanted (between start and stop), even while the preview's surface is away. */
    var wanted = false
        private set
    private var opened = false                 // the camera was asked to open for this run (main thread)

    init {
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (wanted && !opened) open()
                updateTransform()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = updateTransform()

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                close()                        // opened again when the surface comes back
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** Opens the camera and starts reading (main thread). */
    fun start() {
        wanted = true
        if (!opened && view.isAvailable) open()       // else: when the preview's surface is ready
    }

    /** Closes the camera (main thread); nothing more is reported after this. */
    fun stop() {
        wanted = false
        close()
    }

    /** The scanner is not used again (the screen is going away). */
    fun release() {
        stop()
        camThread.quitSafely()
        decodeThread.quitSafely()
    }

    private fun close() {
        opened = false
        synchronized(lock) {
            gen++
            try { session?.close() } catch (_: Exception) { }
            session = null
            try { device?.close() } catch (_: Exception) { }
            device = null
            try { reader?.close() } catch (_: Exception) { }
            reader = null
            try { previewSurface?.release() } catch (_: Exception) { }
            previewSurface = null
        }
    }

    private fun problem(g: Int, text: String) {
        main.post {
            if (g != gen) return@post
            stop()
            listener.onPairProblem(text)
        }
    }

    // ------------------------------------------------------------ opening
    private fun open() {
        opened = true
        busy = false
        val g = synchronized(lock) { ++gen }
        val m = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (m == null) {
            problem(g, "This phone can't read the pairing code by itself.")
            return
        }
        try {
            val id = pickCamera(m)
            if (id == null) {
                problem(g, "This phone can't read the pairing code by itself.")
                return
            }
            val c = m.getCameraCharacteristics(id)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuv = chooseSize(map?.getOutputSizes(ImageFormat.YUV_420_888), WANT_W, WANT_H)
            val pv = yuv?.let { chooseSize(map?.getOutputSizes(SurfaceTexture::class.java), it.width, it.height) }
            if (yuv == null || pv == null) {
                problem(g, "This phone's code reader can't be used here.")
                return
            }
            sensorDeg = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            previewSize = pv
            val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val af = when {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else -> null
            }
            updateTransform()
            m.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    synchronized(lock) {
                        if (g != gen) {
                            d.close()                      // closed or reopened meanwhile
                            return
                        }
                        device = d
                    }
                    startSession(g, d, yuv, pv, af)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    problem(g, "Another app took the code reader. Close it and try again.")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    problem(g, if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE)
                        "The code reader is busy in another app. Close it and try again."
                    else "The code reader could not start. Try again.")
                }
            }, cam)
        } catch (e: SecurityException) {
            problem(g, "Allow IQScanner Link's access when Android asks, to read the code.")
        } catch (e: CameraAccessException) {
            problem(g, "The code reader could not start. Try again.")
        } catch (e: RuntimeException) {
            problem(g, "The code reader could not start. Try again.")
        }
    }

    /** Camera thread: the preview and the reader as the camera's two outputs. */
    @Suppress("DEPRECATION")     // the session API of Android 8 (still supported)
    private fun startSession(g: Int, d: CameraDevice, yuv: Size, pv: Size, af: Int?) {
        try {
            val ps: Surface
            val r: ImageReader
            synchronized(lock) {
                if (g != gen) return
                val st = view.surfaceTexture
                if (st == null) {
                    problem(g, "The code reader could not start. Try again.")
                    return
                }
                st.setDefaultBufferSize(pv.width, pv.height)
                ps = Surface(st)
                previewSurface = ps
                r = ImageReader.newInstance(yuv.width, yuv.height, ImageFormat.YUV_420_888, 3)
                reader = r
            }
            r.setOnImageAvailableListener({ rd -> onImage(g, rd) }, cam)
            d.createCaptureSession(listOf(ps, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    synchronized(lock) {
                        if (g != gen) {
                            s.close()
                            return
                        }
                        session = s
                    }
                    try {
                        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        b.addTarget(ps)
                        b.addTarget(r.surface)
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (af != null) b.set(CaptureRequest.CONTROL_AF_MODE, af)
                        s.setRepeatingRequest(b.build(), null, cam)
                    } catch (e: Exception) {
                        problem(g, "The code reader could not start. Try again.")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    problem(g, "The code reader could not start. Try again.")
                }
            }, cam)
        } catch (e: Exception) {
            problem(g, "The code reader could not start. Try again.")
        }
    }

    // ------------------------------------------------------------ reading
    /** Camera thread: the newest frame's brightness to the decoder, unless it is busy. */
    private fun onImage(g: Int, rd: ImageReader) {
        val img = try { rd.acquireLatestImage() } catch (_: RuntimeException) { null } ?: return
        try {
            if (busy || g != gen) return
            val w = img.width
            val h = img.height
            val plane = img.planes[0]                       // Y: one byte a pixel, rows padded
            val buf = plane.buffer
            val rs = plane.rowStride
            if (luma.size != w * h) luma = ByteArray(w * h)
            if (rs == w && buf.remaining() >= w * h) {
                buf.get(luma, 0, w * h)
            } else {
                for (y in 0 until h) {
                    buf.position(y * rs)
                    buf.get(luma, y * w, w)
                }
            }
            busy = true
            if (!decoder.post { decode(g, w, h) }) busy = false
        } catch (_: RuntimeException) {
            busy = false
        } finally {
            img.close()
        }
    }

    /** Decoder thread. */
    private fun decode(g: Int, w: Int, h: Int) {
        try {
            if (g != gen) return
            frames++
            var src: LuminanceSource = PlanarYUVLuminanceSource(luma, w, h, 0, 0, w, h, false)
            if (frames % 4 == 0) src = src.invert()          // a light code on a dark screen
            val text = try {
                qr.decode(BinaryBitmap(HybridBinarizer(src)), hints).text
            } catch (_: ReaderException) {
                null
            } finally {
                qr.reset()
            }
            if (!text.isNullOrEmpty()) main.post { if (g == gen) listener.onPairCode(text) }
        } catch (_: RuntimeException) {
        } finally {
            busy = false
        }
    }

    // ------------------------------------------------------------ the preview's place on screen
    /**
     * Fills the view with the preview (centre-cropped, never stretched), upright for
     * the screen's rotation.  The camera turns the frames for the sensor's mounting
     * already; the screen's rotation is up to the app (main thread).
     */
    fun updateTransform() {
        val ps = previewSize ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        view.setTransform(previewTransform(vw, vh, ps.width, ps.height, sensorDeg, displayRotation() * 90))
    }

    private fun pickCamera(m: CameraManager): String? {
        var front: String? = null
        for (id in m.cameraIdList) {
            val c = try { m.getCameraCharacteristics(id) } catch (_: Exception) { continue }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (caps != null && CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in caps) continue
            when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> return id
                CameraCharacteristics.LENS_FACING_FRONT -> if (front == null) front = id
            }
        }
        return front                                        // (an external camera is never used)
    }

    companion object {
        const val WANT_W = 1280
        const val WANT_H = 720

        /** The size nearest to want (shape first, then area), at most 1920 x 1080. */
        fun chooseSize(sizes: Array<Size>?, wantW: Int, wantH: Int): Size? {
            if (sizes.isNullOrEmpty()) return null
            val pool = sizes.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { sizes.toList() }
            val ar = wantW.toDouble() / wantH
            val area = wantW.toDouble() * wantH
            return pool.minByOrNull { s ->
                abs(s.width.toDouble() / s.height - ar) * 4.0 + abs(s.width.toDouble() * s.height - area) / area
            }
        }

        /**
         * The TextureView transform: its content is the camera frame turned upright for
         * the phone's natural orientation (by the sensor's mounting, `sensorDeg`) and
         * stretched over the view.  Undo the stretch, turn by the screen's rotation, and
         * scale to fill (centre crop).
         */
        fun previewTransform(vw: Float, vh: Float, bufW: Int, bufH: Int, sensorDeg: Int, screenDeg: Int): Matrix {
            val swap = (sensorDeg / 90) % 2 == 1
            val cw = (if (swap) bufH else bufW).toFloat()        // the content in natural orientation
            val ch = (if (swap) bufW else bufH).toFloat()
            val cx = vw / 2f
            val cy = vh / 2f
            val m = Matrix()
            m.setRectToRect(RectF(0f, 0f, vw, vh), RectF(cx - cw / 2f, cy - ch / 2f, cx + cw / 2f, cy + ch / 2f),
                Matrix.ScaleToFit.FILL)
            val turn = ((screenDeg % 360) + 360) % 360
            if (turn != 0) m.postRotate(-turn.toFloat(), cx, cy)
            val rw = if (turn % 180 == 90) ch else cw            // on screen after turning
            val rh = if (turn % 180 == 90) cw else ch
            val s = max(vw / rw, vh / rh)
            m.postScale(s, s, cx, cy)
            return m
        }
    }
}

/** The code reader's frame: the picture dimmed around a square where the code goes. */
class PairFrameView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 10, 14, 22) }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(0x5A, 0xA2, 0xFF)
    }
    private val path = Path()
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = min(w, h) * 0.62f
        box.set((w - side) / 2f, (h - side) / 2f, (w + side) / 2f, (h + side) / 2f)
        val r = 18f * dp
        path.rewind()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, w, h, Path.Direction.CW)
        path.addRoundRect(box, r, r, Path.Direction.CW)
        canvas.drawPath(path, scrim)
        corner.strokeWidth = 4f * dp
        val l = side * 0.16f
        val x0 = box.left
        val y0 = box.top
        val x1 = box.right
        val y1 = box.bottom
        canvas.drawLine(x0, y0 + r, x0, y0 + l, corner); canvas.drawLine(x0 + r, y0, x0 + l, y0, corner)
        canvas.drawLine(x1, y0 + r, x1, y0 + l, corner); canvas.drawLine(x1 - r, y0, x1 - l, y0, corner)
        canvas.drawLine(x0, y1 - r, x0, y1 - l, corner); canvas.drawLine(x0 + r, y1, x0 + l, y1, corner)
        canvas.drawLine(x1, y1 - r, x1, y1 - l, corner); canvas.drawLine(x1 - r, y1, x1 - l, y1, corner)
        canvas.drawArc(RectF(x0, y0, x0 + 2 * r, y0 + 2 * r), 180f, 90f, false, corner)
        canvas.drawArc(RectF(x1 - 2 * r, y0, x1, y0 + 2 * r), 270f, 90f, false, corner)
        canvas.drawArc(RectF(x0, y1 - 2 * r, x0 + 2 * r, y1), 90f, 90f, false, corner)
        canvas.drawArc(RectF(x1 - 2 * r, y1 - 2 * r, x1, y1), 0f, 90f, false, corner)
    }
}
