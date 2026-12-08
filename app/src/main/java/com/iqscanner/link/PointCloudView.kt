package com.iqscanner.link

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The 3D viewer: a scan's point cloud, to look at (no tools).  One finger turns it
 * around, two fingers pinch to zoom and move it; a double tap shows it whole again.
 */
@SuppressLint("ViewConstructor")
class PointCloudView(ctx: Context) : GLSurfaceView(ctx) {

    private val renderer = Renderer()
    @Volatile private var yaw = 0.6f
    @Volatile private var pitch = 0.35f
    @Volatile private var dist = 3f
    @Volatile private var panX = 0f
    @Volatile private var panY = 0f
    private var radius = 1f

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun show(pc: PointCloud) {
        radius = pc.radius
        reset()
        queueEvent { renderer.upload(pc) }
        requestRender()
    }

    private fun reset() {
        yaw = 0.6f
        pitch = 0.35f
        dist = radius * 2.6f
        panX = 0f
        panY = 0f
        requestRender()
    }

    // ------------------------------------------------------------ touch
    private var lastX = 0f
    private var lastY = 0f
    private var lastMidX = 0f
    private var lastMidY = 0f
    private var twoFingers = false

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            dist = (dist / d.scaleFactor).coerceIn(radius * 0.05f, radius * 20f)
            requestRender()
            return true
        }
    })

    private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            reset()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        taps.onTouchEvent(e)
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                lastY = e.y
                twoFingers = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                twoFingers = true
                lastMidX = (e.getX(0) + e.getX(1)) / 2f
                lastMidY = (e.getY(0) + e.getY(1)) / 2f
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // the finger that stays goes on turning, without a jump
                val keep = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(keep)
                lastY = e.getY(keep)
                if (e.pointerCount <= 2) twoFingers = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    val mx = (e.getX(0) + e.getX(1)) / 2f
                    val my = (e.getY(0) + e.getY(1)) / 2f
                    val k = dist / max(1f, height.toFloat()) * 1.2f
                    panX -= (mx - lastMidX) * k
                    panY += (my - lastMidY) * k
                    lastMidX = mx
                    lastMidY = my
                } else if (!twoFingers) {
                    val s = 3.2f / max(1f, min(width, height).toFloat())
                    yaw -= (e.x - lastX) * s
                    pitch = (pitch + (e.y - lastY) * s).coerceIn(-1.5f, 1.5f)
                    lastX = e.x
                    lastY = e.y
                }
                requestRender()
            }
        }
        return true
    }

    // ------------------------------------------------------------ drawing
    private inner class Renderer : GLSurfaceView.Renderer {
        private var prog = 0
        private var aPos = 0
        private var aCol = 0
        private var uMvp = 0
        private var uSize = 0
        private val bufs = IntArray(2)
        private var count = 0
        private var pending: PointCloud? = null
        private val proj = FloatArray(16)
        private val view = FloatArray(16)
        private val mvp = FloatArray(16)
        private var w = 1
        private var h = 1

        fun upload(pc: PointCloud) {
            pending = pc
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0.043f, 0.051f, 0.063f, 1f)
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
            prog = program(VS, FS)
            aPos = GLES20.glGetAttribLocation(prog, "aPos")
            aCol = GLES20.glGetAttribLocation(prog, "aCol")
            uMvp = GLES20.glGetUniformLocation(prog, "uMvp")
            uSize = GLES20.glGetUniformLocation(prog, "uSize")
            GLES20.glGenBuffers(2, bufs, 0)
            count = 0
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            w = max(1, width)
            h = max(1, height)
            GLES20.glViewport(0, 0, w, h)
        }

        override fun onDrawFrame(gl: GL10?) {
            pending?.let { pc ->
                pending = null
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[0])
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, pc.count * 12, pc.positions, GLES20.GL_STATIC_DRAW)
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[1])
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, pc.count * 3, pc.colors, GLES20.GL_STATIC_DRAW)
                count = pc.count
            }
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            if (count == 0) return
            val r = radius
            Matrix.perspectiveM(proj, 0, 55f, w.toFloat() / h, max(r * 0.005f, dist * 0.02f), dist + r * 8f)
            val cy = cos(pitch)
            val ex = dist * cy * sin(yaw)
            val ey = dist * sin(pitch)
            val ez = dist * cy * cos(yaw)
            // the target moves with the pan, in the view's own right / up directions
            val rx = cos(yaw)
            val rz = -sin(yaw)
            val ux = -sin(pitch) * sin(yaw)
            val uy = cy
            val uz = -sin(pitch) * cos(yaw)
            val tx = panX * rx + panY * ux
            val ty = panY * uy
            val tz = panX * rz + panY * uz
            Matrix.setLookAtM(view, 0, tx + ex, ty + ey, tz + ez, tx, ty, tz, 0f, 1f, 0f)
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
            GLES20.glUseProgram(prog)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            GLES20.glUniform1f(uSize, h * r * 0.0035f)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[0])
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 12, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[1])
            GLES20.glEnableVertexAttribArray(aCol)
            GLES20.glVertexAttribPointer(aCol, 3, GLES20.GL_UNSIGNED_BYTE, true, 3, 0)
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, count)
            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aCol)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        }

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }

        private fun program(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }
    }

    companion object {
        private const val VS = """
            uniform mat4 uMvp;
            uniform float uSize;
            attribute vec3 aPos;
            attribute vec3 aCol;
            varying vec3 vCol;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                gl_PointSize = clamp(uSize / max(gl_Position.w, 0.0001), 1.0, 7.0);
                vCol = aCol;
            }
        """
        private const val FS = """
            precision mediump float;
            varying vec3 vCol;
            void main() {
                gl_FragColor = vec4(vCol, 1.0);
            }
        """
    }
}
