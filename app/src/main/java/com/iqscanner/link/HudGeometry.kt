package com.iqscanner.link

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The HUD's maths, free of Android (checked on a computer): world directions to
 * screen points for the scanner's pose, the room grid (the PC's look: a box around
 * the scanner, lines coloured by distance) and the scanned areas it is shown in.
 *
 * The live view fills its area (16:9, cropped, never bars): frame pixels map to the
 * screen by one scale and offset.  Camera coordinates: x right, y down, z forward.
 */
class HudCamera {
    var fw = 1920
        private set
    var fh = 1080
        private set
    var f = 1.0
        private set
    var scale = 1.0
        private set
    var ox = 0.0
        private set
    var oy = 0.0
        private set
    private var rx = 1.0
    private var ry = 0.0
    private var rz = 0.0
    private var dx = 0.0
    private var dy = -1.0
    private var dz = 0.0
    private var zx = 0.0
    private var zy = 0.0
    private var zz = -1.0

    fun setup(p: ScanPose, hfovDeg: Double, frameW: Int, frameH: Int, viewW: Int, viewH: Int) {
        fw = max(1, frameW)
        fh = max(1, frameH)
        f = (fw / 2.0) / tan(Math.toRadians(hfovDeg / 2.0))
        scale = max(viewW / fw.toDouble(), viewH / fh.toDouble())
        ox = (viewW - fw * scale) / 2.0
        oy = (viewH - fh * scale) / 2.0
        rx = p.right.x; ry = p.right.y; rz = p.right.z
        dx = -p.up.x; dy = -p.up.y; dz = -p.up.z
        zx = p.fwd.x; zy = p.fwd.y; zz = p.fwd.z
    }

    /** Screen pixels per radian near the centre. */
    val pxPerRad: Double get() = f * scale

    fun camX(x: Double, y: Double, z: Double) = x * rx + y * ry + z * rz
    fun camY(x: Double, y: Double, z: Double) = x * dx + y * dy + z * dz
    fun camZ(x: Double, y: Double, z: Double) = x * zx + y * zy + z * zz

    fun sx(cx: Double, cz: Double) = ox + (fw / 2.0 + f * cx / cz) * scale
    fun sy(cy: Double, cz: Double) = oy + (fh / 2.0 + f * cy / cz) * scale

    /** A world direction (or point, the scanner at the origin) on the screen; false when behind. */
    fun project(x: Double, y: Double, z: Double, out: FloatArray, at: Int, near: Double = 0.2): Boolean {
        val cz = camZ(x, y, z)
        if (cz < near) return false
        out[at] = sx(camX(x, y, z), cz).toFloat()
        out[at + 1] = sy(camY(x, y, z), cz).toFloat()
        return true
    }
}

/**
 * The room the grid lies on: three axes in the world (e1 and e3 along the walls, up)
 * and how far the floor, the ceiling and the four walls are from the scanner (in
 * scanner heights above the floor, like the PC).  From the PC, which finds them in
 * the views (the true vertical even when the scan started tilted, the walls'
 * directions and distances: scanner/phone_room.py); until then the PC's default box
 * (the scan's start taken as level).
 */
class RoomShape(
    @JvmField val e1: V3, @JvmField val up: V3, @JvmField val e3: V3,
    @JvmField val xPos: Double, @JvmField val xNeg: Double,      // the walls across e1, ahead and behind
    @JvmField val zPos: Double, @JvmField val zNeg: Double,      // the walls across e3
    @JvmField val floor: Double, @JvmField val ceil: Double,     // below and above the scanner
    @JvmField val id: Int = 0, @JvmField val version: Int = 0, @JvmField val fromPc: Boolean = false,
) {
    /** How far the room's surface is from the scanner along the unit direction (dx, dy, dz). */
    fun depth(dx: Double, dy: Double, dz: Double): Double {
        var t = MAX_DEPTH
        val a = dx * e1.x + dy * e1.y + dz * e1.z
        if (a > 1e-6) t = min(t, xPos / a) else if (a < -1e-6) t = min(t, xNeg / -a)
        val b = dx * up.x + dy * up.y + dz * up.z
        if (b > 1e-6) t = min(t, ceil / b) else if (b < -1e-6) t = min(t, floor / -b)
        val c = dx * e3.x + dy * e3.y + dz * e3.z
        if (c > 1e-6) t = min(t, zPos / c) else if (c < -1e-6) t = min(t, zNeg / -c)
        return t
    }

    companion object {
        const val MAX_DEPTH = 12.0

        /** The PC's default box: level, lined up with the scan's first view (roomFwd: level, unit). */
        fun default(roomFwd: V3): RoomShape {
            val right = V3(-roomFwd.z, 0.0, roomFwd.x)
            return RoomShape(right, V3.UP, roomFwd, RoomGrid.WALL, RoomGrid.WALL, RoomGrid.WALL, RoomGrid.WALL,
                RoomGrid.CAM_H, RoomGrid.CEIL_H)
        }

        /**
         * The PC's room (ROOM message): axes = e1, up, e3 (x y z each, the phone's world),
         * walls = +e1, -e1, +e3, -e3.  Null when it does not make a room.
         */
        fun fromPc(axes: DoubleArray, walls: DoubleArray, camH: Double, ceilH: Double, id: Int,
                   version: Int): RoomShape? {
            if (axes.size != 9 || walls.size != 4 || (axes + walls).any { it.isNaN() || it.isInfinite() }) return null
            val e1 = V3(axes[0], axes[1], axes[2])
            val up = V3(axes[3], axes[4], axes[5])
            val e3 = V3(axes[6], axes[7], axes[8])
            for (v in listOf(e1, up, e3)) if (abs(v.length() - 1.0) > 0.02) return null
            if (abs(e1.dot(up)) > 0.02 || abs(e1.dot(e3)) > 0.02 || abs(up.dot(e3)) > 0.02) return null
            fun d(v: Double) = v.coerceIn(0.3, 8.0)
            return RoomShape(e1.unit(), up.unit(), e3.unit(), d(walls[0]), d(walls[1]), d(walls[2]), d(walls[3]),
                d(camH), d(ceilH), id, version, true)
        }
    }
}

/**
 * The room grid: floor, ceiling and four walls around the scanner (RoomShape), lines
 * where a room coordinate is a whole number of cells (6 % of the scanner's height,
 * the PC's), coloured by distance like a depth scanner (yellow near, blue far).
 * Built as line segments per colour.
 */
class RoomGrid {
    val segs = Array(BUCKETS) { FloatArray(1024) }
    val counts = IntArray(BUCKETS)
    private val a = DoubleArray(3)
    private val b = DoubleArray(3)

    fun build(cam: HudCamera, room: RoomShape, viewW: Int, viewH: Int) {
        counts.fill(0)
        val e1 = room.e1
        val up = room.up
        val e3 = room.e3
        val x0 = -room.xNeg
        val x1 = room.xPos
        val y0 = -room.floor
        val y1 = room.ceil
        val z0 = -room.zNeg
        val z1 = room.zPos
        val margin = 40.0
        // a point of the room in (e1, up, e3) room coordinates -> world
        fun line(ax: Double, ay: Double, az: Double, bx: Double, by: Double, bz: Double) {
            addLine(cam, ax * e1.x + ay * up.x + az * e3.x, ax * e1.y + ay * up.y + az * e3.y,
                ax * e1.z + ay * up.z + az * e3.z, bx * e1.x + by * up.x + bz * e3.x,
                bx * e1.y + by * up.y + bz * e3.y, bx * e1.z + by * up.z + bz * e3.z, viewW, viewH, margin)
        }
        for (i in ceil(x0 / SPACING).toInt()..floor(x1 / SPACING).toInt()) {
            val t = i * SPACING
            line(t, y0, z0, t, y0, z1)         // floor, along e3
            line(t, y1, z0, t, y1, z1)         // ceiling
            line(t, y0, z1, t, y1, z1)         // the walls across e3: uprights
            line(t, y0, z0, t, y1, z0)
        }
        for (k in ceil(z0 / SPACING).toInt()..floor(z1 / SPACING).toInt()) {
            val t = k * SPACING
            line(x0, y0, t, x1, y0, t)         // floor, along e1
            line(x0, y1, t, x1, y1, t)         // ceiling
            line(x1, y0, t, x1, y1, t)         // the walls across e1: uprights
            line(x0, y0, t, x0, y1, t)
        }
        for (j in ceil(y0 / SPACING).toInt()..floor(y1 / SPACING).toInt()) {
            val y = j * SPACING                // all four walls: level lines
            line(x0, y, z1, x1, y, z1)
            line(x0, y, z0, x1, y, z0)
            line(x1, y, z0, x1, y, z1)
            line(x0, y, z0, x0, y, z1)
        }
    }

    private fun addLine(cam: HudCamera, x0: Double, y0: Double, z0: Double, x1: Double, y1: Double, z1: Double,
                        vw: Int, vh: Int, margin: Double) {
        a[0] = cam.camX(x0, y0, z0); a[1] = cam.camY(x0, y0, z0); a[2] = cam.camZ(x0, y0, z0)
        b[0] = cam.camX(x1, y1, z1); b[1] = cam.camY(x1, y1, z1); b[2] = cam.camZ(x1, y1, z1)
        if (a[2] < NEAR && b[2] < NEAR) return
        if (a[2] < NEAR) clipTo(a, b)
        else if (b[2] < NEAR) clipTo(b, a)
        val sx0 = cam.sx(a[0], a[2])
        val sy0 = cam.sy(a[1], a[2])
        val sx1 = cam.sx(b[0], b[2])
        val sy1 = cam.sy(b[1], b[2])
        if (max(sx0, sx1) < -margin || min(sx0, sx1) > vw + margin) return
        if (max(sy0, sy1) < -margin || min(sy0, sy1) > vh + margin) return
        val len = sqrt((sx1 - sx0) * (sx1 - sx0) + (sy1 - sy0) * (sy1 - sy0))
        val n = ceil(len / SEG_PX).toInt().coerceIn(1, 48)
        var px = sx0
        var py = sy0
        for (s in 1..n) {
            val t = s.toDouble() / n
            val cx = a[0] + (b[0] - a[0]) * t
            val cy = a[1] + (b[1] - a[1]) * t
            val cz = a[2] + (b[2] - a[2]) * t
            val qx = cam.sx(cx, cz)
            val qy = cam.sy(cy, cz)
            // colour of the piece: distance of its middle from the scanner
            val tm = (s - 0.5) / n
            val mx = a[0] + (b[0] - a[0]) * tm
            val my = a[1] + (b[1] - a[1]) * tm
            val mz = a[2] + (b[2] - a[2]) * tm
            val bucket = bucketOf(sqrt(mx * mx + my * my + mz * mz))
            if (!(max(px, qx) < -margin || min(px, qx) > vw + margin || max(py, qy) < -margin || min(py, qy) > vh + margin)) {
                put(bucket, px.toFloat(), py.toFloat(), qx.toFloat(), qy.toFloat())
            }
            px = qx
            py = qy
        }
    }

    private fun clipTo(p: DoubleArray, q: DoubleArray) {
        val t = (NEAR - p[2]) / (q[2] - p[2])
        p[0] += (q[0] - p[0]) * t
        p[1] += (q[1] - p[1]) * t
        p[2] = NEAR
    }

    private fun put(bucket: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        var arr = segs[bucket]
        val n = counts[bucket]
        if (n + 4 > arr.size) {
            arr = arr.copyOf(arr.size * 2)
            segs[bucket] = arr
        }
        arr[n] = x0
        arr[n + 1] = y0
        arr[n + 2] = x1
        arr[n + 3] = y1
        counts[bucket] = n + 4
    }

    fun segmentCount(): Int = counts.sum() / 4

    companion object {
        const val CAM_H = 1.0
        const val CEIL_H = 1.3
        const val WALL = 2.6
        const val SPACING = 0.06
        const val NEAR = 0.05
        const val NEAR_DIST = 0.7
        const val FAR_DIST = 4.2
        const val SEG_PX = 40.0
        const val BUCKETS = 12

        /** The colour bucket of a distance from the scanner (yellow near ... blue far). */
        fun bucketOf(dist: Double): Int =
            (((dist - NEAR_DIST) / (FAR_DIST - NEAR_DIST)).coerceIn(0.0, 1.0) * (BUCKETS - 1)).roundToInt()

        /** The PC's depth colours (yellow, lime, green, cyan, blue) as ARGB, near to far. */
        private val STOPS = arrayOf(intArrayOf(255, 215, 0), intArrayOf(181, 242, 61), intArrayOf(46, 224, 138),
            intArrayOf(34, 211, 238), intArrayOf(70, 150, 255))

        fun color(bucket: Int, alpha: Int): Int = colorAt(bucket.toDouble() / (BUCKETS - 1), alpha)

        /** The colour at t (0 near ... 1 far) between the stops, with `alpha`. */
        fun colorAt(t0: Double, alpha: Int): Int {
            val t = t0.coerceIn(0.0, 1.0) * (STOPS.size - 1)
            val i = min(t.toInt(), STOPS.size - 2)
            val f = t - i
            val c = IntArray(3) { (STOPS[i][it] * (1 - f) + STOPS[i + 1][it] * f).roundToInt() }
            return (alpha shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
        }
    }
}

/**
 * Where the views already taken are on the screen: each view's frame outline, seen
 * from the scanner's pose now (cut at the screen's plane when it reaches behind).
 * The grid is drawn inside these outlines only, like the PC.
 */
class Coverage {
    val polys = ArrayList<FloatArray>()
    private val cache = HashMap<Long, DoubleArray>()
    private val inX = DoubleArray(64)
    private val inY = DoubleArray(64)
    private val inZ = DoubleArray(64)
    private val outX = DoubleArray(80)
    private val outY = DoubleArray(80)
    private val outZ = DoubleArray(80)

    fun clear() {
        polys.clear()
        cache.clear()
    }

    /**
     * Outlines of `views` for the pose in `cam`. `partial`: the newest view is still
     * sweeping in (0..1).  `inset`: each view's frame made smaller by this share of its
     * size on every side (the inner edge of the soft border).
     */
    fun build(cam: HudCamera, views: List<AimAssist.ViewRec>, hfovDeg: Double, aspect: Double, partial: Double = 1.0,
              inset: Double = 0.0) {
        polys.clear()
        for ((i, v) in views.withIndex()) {
            val upto = if (i == views.size - 1) partial else 1.0
            if (upto <= 0.01) continue
            val key = v.number.toLong() * 1000L + (inset * 1000.0).roundToInt()
            val dirs = if (upto >= 1.0) cache.getOrPut(key) { outline(v.pose, hfovDeg, aspect, 1.0, inset) }
            else outline(v.pose, hfovDeg, aspect, upto, inset)
            if (dirs.isEmpty()) continue
            val n = dirs.size / 3
            for (k in 0 until n) {
                val x = dirs[k * 3]
                val y = dirs[k * 3 + 1]
                val z = dirs[k * 3 + 2]
                inX[k] = cam.camX(x, y, z)
                inY[k] = cam.camY(x, y, z)
                inZ[k] = cam.camZ(x, y, z)
            }
            // keep the part in front of the scanner
            var m = 0
            for (k in 0 until n) {
                val j = (k + 1) % n
                val ink = inZ[k] >= NEAR
                val inj = inZ[j] >= NEAR
                if (ink) {
                    outX[m] = inX[k]; outY[m] = inY[k]; outZ[m] = inZ[k]; m++
                }
                if (ink != inj) {
                    val t = (NEAR - inZ[k]) / (inZ[j] - inZ[k])
                    outX[m] = inX[k] + (inX[j] - inX[k]) * t
                    outY[m] = inY[k] + (inY[j] - inY[k]) * t
                    outZ[m] = NEAR
                    m++
                }
            }
            if (m < 3) continue
            val poly = FloatArray(m * 2)
            for (k in 0 until m) {
                poly[k * 2] = cam.sx(outX[k], outZ[k]).toFloat()
                poly[k * 2 + 1] = cam.sy(outY[k], outZ[k]).toFloat()
            }
            polys.add(poly)
        }
    }

    companion object {
        const val NEAR = 0.05
        const val PER_EDGE = 8

        /** World directions along a view's frame outline (the top `upto` share of it, `inset` in
         *  from every side), x y z each; empty when nothing of it is left. */
        fun outline(p: ScanPose, hfovDeg: Double, aspect: Double, upto: Double, inset: Double = 0.0): DoubleArray {
            val k = 1.0 - 2.0 * inset.coerceIn(0.0, 0.45)
            val tx = tan(Math.toRadians(hfovDeg / 2.0)) * k
            val ty = tan(Math.toRadians(hfovDeg / 2.0)) / aspect * k
            val pts = ArrayList<DoubleArray>()
            val yb = min(1.0, (-1.0 + 2.0 * upto) / k)  // image y from -1 (top) to yb (in the inset frame)
            if (yb <= -1.0 + 1e-6) return DoubleArray(0)
            for (i in 0 until PER_EDGE) pts.add(doubleArrayOf(-1.0 + 2.0 * i / PER_EDGE, -1.0))          // top
            for (i in 0 until PER_EDGE) pts.add(doubleArrayOf(1.0, -1.0 + (yb + 1.0) * i / PER_EDGE))      // right
            for (i in 0 until PER_EDGE) pts.add(doubleArrayOf(1.0 - 2.0 * i / PER_EDGE, yb))              // bottom
            for (i in 0 until PER_EDGE) pts.add(doubleArrayOf(-1.0, yb - (yb + 1.0) * i / PER_EDGE))      // left
            val out = DoubleArray(pts.size * 3)
            for ((k, q) in pts.withIndex()) {
                // camera ray (x right, y down, z forward) -> world
                val cx = q[0] * tx
                val cy = q[1] * ty
                val wx = cx * p.right.x - cy * p.up.x + p.fwd.x
                val wy = cx * p.right.y - cy * p.up.y + p.fwd.y
                val wz = cx * p.right.z - cy * p.up.z + p.fwd.z
                val n = sqrt(wx * wx + wy * wy + wz * wz)
                out[k * 3] = wx / n
                out[k * 3 + 1] = wy / n
                out[k * 3 + 2] = wz / n
            }
            return out
        }
    }
}

/**
 * One view's grid as it lies in that view's own picture (frame pixels: 0..fw across,
 * 0..fh down), for one room: built once per view and room, then drawn through where
 * the view lies in the live picture now (ViewWarp), so it stays on what the view
 * shows however the scanner turned or moved since (the PC draws each view's mesh so).
 */
class ViewMesh(@JvmField val number: Int, @JvmField val room: RoomShape, @JvmField val fw: Int, @JvmField val fh: Int,
               @JvmField val segs: Array<FloatArray>, @JvmField val counts: IntArray) {

    fun segmentCount(): Int = counts.sum() / 4

    companion object {
        /** The room's grid seen from the view's pose, cut to the view's picture. */
        fun build(number: Int, pose: ScanPose, room: RoomShape, hfovDeg: Double, fw: Int, fh: Int): ViewMesh {
            val cam = HudCamera()
            cam.setup(pose, hfovDeg, fw, fh, fw, fh)          // screen = the view's own frame pixels
            val g = RoomGrid()
            g.build(cam, room, fw, fh)
            val c = FloatArray(4)
            val segs = Array(RoomGrid.BUCKETS) { b ->
                val src = g.segs[b]
                val out = FloatArray(g.counts[b])
                var n = 0
                var i = 0
                while (i < g.counts[b]) {
                    c[0] = src[i]; c[1] = src[i + 1]; c[2] = src[i + 2]; c[3] = src[i + 3]
                    if (clip(c, fw.toFloat(), fh.toFloat())) {
                        out[n] = c[0]; out[n + 1] = c[1]; out[n + 2] = c[2]; out[n + 3] = c[3]
                        n += 4
                    }
                    i += 4
                }
                out.copyOf(n)
            }
            return ViewMesh(number, room, fw, fh, segs, IntArray(RoomGrid.BUCKETS) { segs[it].size })
        }

        /** The segment s (x0 y0 x1 y1) cut to 0..w x 0..h (Liang-Barsky); false when nothing is left. */
        fun clip(s: FloatArray, w: Float, h: Float): Boolean {
            val x0 = s[0]
            val y0 = s[1]
            val dx = s[2] - x0
            val dy = s[3] - y0
            var t0 = 0f
            var t1 = 1f
            val p = floatArrayOf(-dx, dx, -dy, dy)
            val q = floatArrayOf(x0, w - x0, y0, h - y0)
            for (k in 0..3) {
                if (p[k] == 0f) {
                    if (q[k] < 0f) return false
                } else {
                    val r = q[k] / p[k]
                    if (p[k] < 0f) {
                        if (r > t1) return false
                        if (r > t0) t0 = r
                    } else {
                        if (r < t0) return false
                        if (r < t1) t1 = r
                    }
                }
            }
            s[0] = x0 + t0 * dx
            s[1] = y0 + t0 * dy
            s[2] = x0 + t1 * dx
            s[3] = y0 + t1 * dy
            return t1 - t0 > 1e-6f
        }
    }
}

/**
 * A view's frame pixels -> the screen: where the tracker says the view lies in the live
 * picture (its homography, in the tracker's small pixels), the picture's turn since that
 * frame was measured (to the moment of drawing, so the grid keeps up with the picture),
 * then the live view's scale and offset (HudCamera).
 */
object ViewWarp {
    /** Frame pixels (fw x fh, continuous) -> tracker pixels (w x h, pixel centres on whole numbers). */
    fun toTracker(fw: Int, fh: Int, w: Int, h: Int) =
        doubleArrayOf(w / fw.toDouble(), 0.0, -0.5, 0.0, h / fh.toDouble(), -0.5, 0.0, 0.0, 1.0)

    fun fromTracker(fw: Int, fh: Int, w: Int, h: Int): DoubleArray {
        val sx = fw / w.toDouble()
        val sy = fh / h.toDouble()
        return doubleArrayOf(sx, 0.0, 0.5 * sx, 0.0, sy, 0.5 * sy, 0.0, 0.0, 1.0)
    }

    /**
     * The picture's turn over `leadS` seconds at the turning speed omega (world, rad/s) of a
     * scanner at rot (camera-to-world), as a homography of the tracker's picture; null: none.
     */
    fun ahead(rot: DoubleArray, omega: DoubleArray, leadS: Double, hfovDeg: Double, w: Int, h: Int): DoubleArray? {
        if (leadS <= 0.0) return null
        // the turning speed in the scanner's own axes: R^T omega
        val cx = rot[0] * omega[0] + rot[3] * omega[1] + rot[6] * omega[2]
        val cy = rot[1] * omega[0] + rot[4] * omega[1] + rot[7] * omega[2]
        val cz = rot[2] * omega[0] + rot[5] * omega[1] + rot[8] * omega[2]
        if (cx * cx + cy * cy + cz * cz < 1e-10) return null
        val m = Rot.exp(doubleArrayOf(-cx * leadS, -cy * leadS, -cz * leadS))   // what was ahead turns back
        val f = (w / 2.0) / tan(Math.toRadians(hfovDeg / 2.0))
        return Homog.ofRotation(m, f, w, h)
    }

    /** A view's frame pixels -> screen pixels (null when it degenerates). */
    fun screen(track: DoubleArray, ahead: DoubleArray?, fw: Int, fh: Int, w: Int, h: Int,
               scale: Double, ox: Double, oy: Double): DoubleArray? {
        var m = Homog.mul(track, toTracker(fw, fh, w, h))
        if (ahead != null) m = Homog.mul(ahead, m)
        m = Homog.mul(fromTracker(fw, fh, w, h), m)
        m = Homog.mul(doubleArrayOf(scale, 0.0, ox, 0.0, scale, oy, 0.0, 0.0, 1.0), m)
        return Homog.norm(m)
    }
}

/**
 * Keeps a drawn view still while the scanner is held still: moves of its corners smaller
 * than `deadPx` are ignored, larger ones followed at once less that much (the PC's
 * MESH_DEADBAND: no shimmer from the tracker's last fraction of a pixel, no lag).
 */
class Steady(var deadPx: Double) {
    private class State(val q: DoubleArray, var t: Double)
    private val states = HashMap<Int, State>()
    private val q = DoubleArray(8)

    fun apply(id: Int, m: DoubleArray, fw: Int, fh: Int, tS: Double): DoubleArray {
        val xs = doubleArrayOf(0.0, fw.toDouble(), fw.toDouble(), 0.0)
        val ys = doubleArrayOf(0.0, 0.0, fh.toDouble(), fh.toDouble())
        for (k in 0..3) if (!Homog.map(m, xs[k], ys[k], q, 2 * k)) return m
        val st = states[id]
        if (st == null || tS - st.t > 0.3 || tS < st.t) {
            states[id] = State(q.copyOf(), tS)
            return m
        }
        var big = 0.0
        for (k in 0..7) big = max(big, abs(q[k] - st.q[k]))
        val g = if (big > 1e-9) max(0.0, 1.0 - deadPx / big) else 0.0
        for (k in 0..7) st.q[k] += g * (q[k] - st.q[k])
        st.t = tS
        val dx = DoubleArray(4) { st.q[2 * it] }
        val dy = DoubleArray(4) { st.q[2 * it + 1] }
        return Homog.fromQuad(xs, ys, dx, dy) ?: m
    }

    /** Forget views not drawn for a while. */
    fun trim(tS: Double) {
        states.entries.removeAll { tS - it.value.t > 2.0 }
    }

    fun clear() = states.clear()
}

/**
 * One view's dots: the edges of the things in it (furniture, objects; the PC finds
 * them, scanner/phone_room.py), as world directions from that view's pose, and where
 * they are in the view's own picture (u, v: 0..1 across and down).  Coloured by the
 * room's depth along them, like the grid behind; fainter toward the view's border (the
 * PC's soft edges).
 */
class ViewDots(@JvmField val number: Int, @JvmField val fwd: V3, @JvmField val dirs: DoubleArray,
               @JvmField val level: ByteArray, @JvmField val vy: FloatArray,
               @JvmField val u: FloatArray = FloatArray(level.size), @JvmField val v: FloatArray = FloatArray(level.size)) {
    val count: Int get() = level.size
    @JvmField val bucket = ByteArray(level.size)
    private var colouredFor: RoomShape? = null

    /** The colours for this room (again only when the room changed). */
    fun colour(room: RoomShape) {
        if (colouredFor === room) return
        colouredFor = room
        for (i in 0 until count) {
            bucket[i] = RoomGrid.bucketOf(room.depth(dirs[i * 3], dirs[i * 3 + 1], dirs[i * 3 + 2])).toByte()
        }
    }

    companion object {
        const val EDGE = 0.06             // the PC's soft border (share of the view's size)
        const val LEVELS = 3

        /** From the PC's dot positions (u, v in turn, 0..10000 across and down the view). */
        fun of(number: Int, p: ScanPose, uv: IntArray, hfovDeg: Double, aspect: Double): ViewDots {
            val n = uv.size / 2
            val tx = tan(Math.toRadians(hfovDeg / 2.0))
            val ty = tx / aspect
            val dirs = DoubleArray(n * 3)
            val level = ByteArray(n)
            val vy = FloatArray(n)                              // down the view, -1 (top) .. 1
            val us = FloatArray(n)
            val vs = FloatArray(n)
            for (i in 0 until n) {
                val u = (uv[i * 2] / 10000.0).coerceIn(0.0, 1.0)
                val v = (uv[i * 2 + 1] / 10000.0).coerceIn(0.0, 1.0)
                us[i] = u.toFloat()
                vs[i] = v.toFloat()
                val cx = (2.0 * u - 1.0) * tx                   // camera ray: x right, y down, z forward
                val cy = (2.0 * v - 1.0) * ty
                vy[i] = (2.0 * v - 1.0).toFloat()
                val wx = cx * p.right.x - cy * p.up.x + p.fwd.x
                val wy = cx * p.right.y - cy * p.up.y + p.fwd.y
                val wz = cx * p.right.z - cy * p.up.z + p.fwd.z
                val l = sqrt(wx * wx + wy * wy + wz * wz)
                dirs[i * 3] = wx / l
                dirs[i * 3 + 1] = wy / l
                dirs[i * 3 + 2] = wz / l
                val e = (min(min(u, 1.0 - u), min(v, 1.0 - v)) / EDGE).coerceIn(0.0, 1.0)
                val sm = e * e * (3.0 - 2.0 * e)
                level[i] = (if (sm < 0.34) 0 else if (sm < 0.67) 1 else 2).toByte()
            }
            return ViewDots(number, p.fwd, dirs, level, vy, us, vs)
        }
    }
}

/**
 * How bright the grid is across a view (the PC's furniture mask, scanner/pose_assist.py:
 * 0.95 on the floor and walls, fainter on the things standing in the room, so the grid
 * lies on the room instead of over the furniture): a coarse grid of values 0..1 over
 * the view's picture, sampled smoothly.  From the PC with the room (ROOM "gain").
 */
class GainMap(@JvmField val w: Int, @JvmField val h: Int, @JvmField val v: FloatArray) {
    /** The gain at (u, v), 0..1 across and down the view. */
    fun at(u: Double, vv: Double): Float {
        val x = (u * w - 0.5).coerceIn(0.0, w - 1.0)
        val y = (vv * h - 0.5).coerceIn(0.0, h - 1.0)
        val x0 = min(x.toInt(), w - 1)
        val y0 = min(y.toInt(), h - 1)
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val fx = (x - x0).toFloat()
        val fy = (y - y0).toFloat()
        val a = v[y0 * w + x0]
        val b = v[y0 * w + x1]
        val c = v[y1 * w + x0]
        val d = v[y1 * w + x1]
        return a + (b - a) * fx + (c - a) * fy + (a - b - c + d) * fx * fy
    }

    companion object {
        /** From the PC's list: width, height, then w x h values 0..100 row by row; null when malformed. */
        fun of(list: IntArray): GainMap? {
            if (list.size < 2) return null
            val w = list[0]
            val h = list[1]
            if (w < 1 || h < 1 || w > 400 || h > 400 || list.size != 2 + w * h) return null
            return GainMap(w, h, FloatArray(w * h) { (list[2 + it] / 100f).coerceIn(0f, 1f) })
        }
    }
}

/**
 * One view's grid as a picture, the PC's way (scanner/pose_assist.py mesh_layers): for
 * every pixel of the view, where its ray meets the room (floor, ceiling, four walls),
 * a line wherever a room coordinate crosses a whole cell, of the same width everywhere
 * on the screen and fading out where the cells get too small (no shimmer far away),
 * coloured by distance (yellow near ... blue far); fainter on the things in the room
 * (GainMap) and toward the view's border (the soft edge where views blend), with the
 * PC's dots on the edges of things and a soft glow.
 *
 * Painted once per view and room off the screen's thread (about 10-30 ms on a phone);
 * the screen then only draws this picture through where the view lies now (one
 * bitmap a view, however big the grid has grown).  1.1.6 drew every line of every view
 * again on each frame (thousands of them, twice, clipped by path operations): the
 * phone slowed down and dropped frames as the grid grew.
 */
class GridPainter(@JvmField val w: Int, @JvmField val h: Int) {
    private val alpha = FloatArray(w * h)
    private val tmp = FloatArray(w * h)
    private val cw = w / TONE_STEP + 2
    private val ch = h / TONE_STEP + 2
    private val tone = FloatArray(cw * ch)
    private val edgeX = FloatArray(w)
    private val edgeY = FloatArray(h)

    init {
        // the soft border (smoothstep from 0 on the edge to 1 at EDGE of the size inside), per row and column
        for (x in 0 until w) edgeX[x] = smooth(min(x, w - 1 - x) / (EDGE * w))
        for (y in 0 until h) edgeY[y] = smooth(min(y, h - 1 - y) / (EDGE * h))
    }

    /**
     * The grid of a view seen from `pose` (its picture fills w x h), in `room`, as ARGB
     * (not premultiplied) into `out`.  `dots` and `gain` from the PC, when it sent them.
     */
    fun paint(pose: ScanPose, room: RoomShape, hfovDeg: Double, dots: ViewDots?, gain: GainMap?, out: IntArray) {
        val ft = (w / 2.0) / tan(Math.toRadians(hfovDeg / 2.0))       // focal length, texture pixels
        val k = REF_W.toDouble() / w                                   // texture pixel -> the PC's 1280-wide pixel
        val fr = ft * k                                                // focal length in the PC's pixels
        // the room's axes in the camera (x right, y down, z forward): rows e1, up, e3
        val ax = arrayOf(room.e1, room.up, room.e3)
        val r = DoubleArray(9)
        for (a in 0..2) {
            val e = ax[a]
            r[a * 3] = e.dot(pose.right)
            r[a * 3 + 1] = -e.dot(pose.up)
            r[a * 3 + 2] = e.dot(pose.fwd)
        }
        // the six planes (floor below, ceiling above, the four walls): inverse depth along the
        // camera's z on plane p is (axis . ray) / distance, linear in the ray (cx, cy, 1)
        val pa = intArrayOf(1, 1, 0, 0, 2, 2)
        val pd = doubleArrayOf(-room.floor, room.ceil, room.xPos, -room.xNeg, room.zPos, -room.zNeg)
        val qa = DoubleArray(6) { r[pa[it] * 3] / pd[it] }
        val qb = DoubleArray(6) { r[pa[it] * 3 + 1] / pd[it] }
        val qc = DoubleArray(6) { r[pa[it] * 3 + 2] / pd[it] }
        val s = SPACING
        val invS = 1.0 / s
        val lw = LINE_W
        val minQ = 1.0 / RoomShape.MAX_DEPTH
        val dx = 1.0 / ft
        val dens0 = 3.0
        val flat0 = s * 2e-4
        val flatK = 5e3 / s
        val g0 = GAIN
        val r0 = r[0]; val r1 = r[1]; val r2 = r[2]
        val r3 = r[3]; val r4 = r[4]; val r5 = r[5]
        val r6 = r[6]; val r7 = r[7]; val r8 = r[8]
        val qa0 = qa[0]; val qa1 = qa[1]; val qa2 = qa[2]; val qa3 = qa[3]; val qa4 = qa[4]; val qa5 = qa[5]
        val qb0 = qb[0]; val qb1 = qb[1]; val qb2 = qb[2]; val qb3 = qb[3]; val qb4 = qb[4]; val qb5 = qb[5]
        val lw2 = lw * lw
        for (y in 0 until h) {
            val cy = (y + 0.5 - h / 2.0) / ft
            val row = y * w
            var cx = (0.5 - w / 2.0) / ft
            // each plane's inverse depth and each coordinate's numerator go up linearly along the row
            var v0 = qa0 * cx + qb0 * cy + qc[0]
            var v1 = qa1 * cx + qb1 * cy + qc[1]
            var v2 = qa2 * cx + qb2 * cy + qc[2]
            var v3 = qa3 * cx + qb3 * cy + qc[3]
            var v4 = qa4 * cx + qb4 * cy + qc[4]
            var v5 = qa5 * cx + qb5 * cy + qc[5]
            var n0 = r0 * cx + r1 * cy + r2
            var n1 = r3 * cx + r4 * cy + r5
            var n2 = r6 * cx + r7 * cy + r8
            val d0 = qa0 * dx; val d1 = qa1 * dx; val d2 = qa2 * dx; val d3 = qa3 * dx; val d4 = qa4 * dx; val d5 = qa5 * dx
            val e0 = r0 * dx; val e1 = r3 * dx; val e2 = r6 * dx
            for (x in 0 until w) {
                // the nearest plane along the ray: the largest inverse depth
                var q = minQ
                var qx = 0.0
                var qy = 0.0
                if (v0 > q) { q = v0; qx = qa0; qy = qb0 }
                if (v1 > q) { q = v1; qx = qa1; qy = qb1 }
                if (v2 > q) { q = v2; qx = qa2; qy = qb2 }
                if (v3 > q) { q = v3; qx = qa3; qy = qb3 }
                if (v4 > q) { q = v4; qx = qa4; qy = qb4 }
                if (v5 > q) { q = v5; qx = qa5; qy = qb5 }
                val iq = 1.0 / q
                val iqf = iq / fr
                var l = 0.0
                // the three room coordinates (along e1, up, e3) and how fast they change per pixel
                var c = n0 * iq
                var t = c * invS
                var dc = abs(t - floor(t + 0.5)) * s                          // to the nearest line, room units
                var gx = (r0 - c * qx) * iqf                                   // d c / d(1280-wide pixel)
                var gy = (r1 - c * qy) * iqf
                var g2 = gx * gx + gy * gy
                if (dc * dc < lw2 * g2) l = line(dc, g2, s, lw, dens0, flat0, flatK, l)
                c = n1 * iq
                t = c * invS
                dc = abs(t - floor(t + 0.5)) * s
                gx = (r3 - c * qx) * iqf
                gy = (r4 - c * qy) * iqf
                g2 = gx * gx + gy * gy
                if (dc * dc < lw2 * g2) l = line(dc, g2, s, lw, dens0, flat0, flatK, l)
                c = n2 * iq
                t = c * invS
                dc = abs(t - floor(t + 0.5)) * s
                gx = (r6 - c * qx) * iqf
                gy = (r7 - c * qy) * iqf
                g2 = gx * gx + gy * gy
                if (dc * dc < lw2 * g2) l = line(dc, g2, s, lw, dens0, flat0, flatK, l)
                alpha[row + x] = if (l > 0.0) {
                    (l * (if (gain != null) gain.at((x + 0.5) / w, (y + 0.5) / h) else g0)).toFloat()
                } else 0f
                cx += dx
                v0 += d0; v1 += d1; v2 += d2; v3 += d3; v4 += d4; v5 += d5
                n0 += e0; n1 += e1; n2 += e2
            }
        }
        // the colour: how far the room is along each ray (smooth: on a coarse grid)
        for (j in 0 until ch) {
            val cy = (min(h - 1, j * TONE_STEP) + 0.5 - h / 2.0) / ft
            for (i in 0 until cw) {
                val cx = (min(w - 1, i * TONE_STEP) + 0.5 - w / 2.0) / ft
                var q = minQ
                for (p in 0..5) q = max(q, qa[p] * cx + qb[p] * cy + qc[p])
                val dist = sqrt(cx * cx + cy * cy + 1.0) / q
                tone[j * cw + i] = ((dist - NEAR) / (FAR - NEAR)).coerceIn(0.0, 1.0).toFloat()
            }
        }
        // the PC's dots: the edges of things in the view
        if (dots != null) {
            for (j in 0 until dots.count) {
                val x = min(w - 1, (dots.u[j] * w).toInt())
                val y = min(h - 1, (dots.v[j] * h).toInt())
                val i = y * w + x
                alpha[i] = 1f
                if (x + 1 < w) alpha[i + 1] = max(alpha[i + 1], 0.65f)
                if (y + 1 < h) alpha[i + w] = max(alpha[i + w], 0.65f)
            }
        }
        glow()
        // the soft border (after the glow: nothing at all on the picture's edge, no seam)
        for (y in 0 until h) {
            val ey = edgeY[y]
            val row = y * w
            for (x in 0 until w) {
                val e = min(edgeX[x], ey)
                if (e < 1f) alpha[row + x] *= e
            }
        }
        for (y in 0 until h) {
            val row = y * w
            val ty = y / TONE_STEP
            val fy = (y - ty * TONE_STEP) / TONE_STEP.toFloat()
            for (x in 0 until w) {
                val i = row + x
                val a = (alpha[i] * 255f + 0.5f).toInt()
                if (a <= 0) {
                    out[i] = 0
                    continue
                }
                val tx = x / TONE_STEP
                val fx = (x - tx * TONE_STEP) / TONE_STEP.toFloat()
                val o = ty * cw + tx
                val t0 = tone[o] + (tone[o + 1] - tone[o]) * fx
                val t1 = tone[o + cw] + (tone[o + cw + 1] - tone[o + cw]) * fx
                val tt = t0 + (t1 - t0) * fy
                out[i] = (min(255, a) shl 24) or (LUT[(tt * 255f + 0.5f).toInt().coerceIn(0, 255)] and 0xFFFFFF)
            }
        }
    }

    /** A line `dc` (room units) away where the coordinate changes sqrt(g2) a pixel: the brighter of it and `l`. */
    private fun line(dc: Double, g2: Double, s: Double, lw: Double, dens0: Double, flat0: Double, flatK: Double,
                     l: Double): Double {
        val g = sqrt(g2) + 1e-9
        var v = 1.0 - dc / (g * lw)
        v *= ((s / g - dens0) * 0.2).coerceIn(0.0, 1.0)         // too dense: fade
        v *= ((g - flat0) * flatK).coerceIn(0.0, 1.0)           // flat coordinate: none
        return if (v > l) v else l
    }

    /**
     * alpha = max(alpha, 0.8 x alpha blurred): the PC's neon glow (its blur of sigma 2 at
     * 1280 wide), here two running box blurs each way (as soft, a fraction of the work).
     */
    private fun glow() {
        val rad = max(1, (GLOW_SIGMA * w / REF_W * 1.1).roundToInt())
        boxRows(alpha, tmp, rad)
        boxRows(tmp, tmp, rad)
        boxCols(tmp, rad)
        boxCols(tmp, rad)
        for (i in 0 until w * h) {
            val b = 0.8f * tmp[i]
            if (b > alpha[i]) alpha[i] = b
        }
    }

    /** Each row of src blurred by a box of 2 rad + 1 (edges clamped) into dst (which may be src). */
    private fun boxRows(src: FloatArray, dst: FloatArray, rad: Int) {
        val n = 2 * rad + 1
        val inv = 1f / n
        val line = FloatArray(w)
        for (y in 0 until h) {
            val row = y * w
            System.arraycopy(src, row, line, 0, w)
            var acc = 0f
            for (j in -rad..rad) acc += line[j.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[row + x] = acc * inv
                acc += line[min(w - 1, x + rad + 1)] - line[max(0, x - rad)]
            }
        }
    }

    /** Each column of a blurred by a box of 2 rad + 1 (edges clamped), in place. */
    private fun boxCols(a: FloatArray, rad: Int) {
        val n = 2 * rad + 1
        val inv = 1f / n
        val col = FloatArray(h)
        for (x in 0 until w) {
            for (y in 0 until h) col[y] = a[y * w + x]
            var acc = 0f
            for (j in -rad..rad) acc += col[j.coerceIn(0, h - 1)]
            for (y in 0 until h) {
                a[y * w + x] = acc * inv
                acc += col[min(h - 1, y + rad + 1)] - col[max(0, y - rad)]
            }
        }
    }

    companion object {
        const val SPACING = RoomGrid.SPACING     // a cell: 6 % of the scanner's height (the PC's MESH_SPACING)
        const val REF_W = 1280                   // the PC's live view, the look's reference
        const val LINE_W = 1.45                  // a line's half width in the PC's pixels (its 1.45)
        const val GLOW_SIGMA = 2.0
        const val GAIN = 0.95f                   // the grid's strength without the PC's map
        const val EDGE = ViewDots.EDGE           // the soft border (share of the view's size)
        const val NEAR = RoomGrid.NEAR_DIST
        const val FAR = RoomGrid.FAR_DIST

        /** The PC's depth colours (yellow, lime, green, cyan, blue) over 256 steps, near to far. */
        val LUT = IntArray(256) { i -> RoomGrid.colorAt(i / 255.0, 255) }

        /** The texture size for a view of fw x fh: about TEX_W wide, the view's shape. */
        fun sizeFor(fw: Int, fh: Int, texW: Int = TEX_W): Pair<Int, Int> {
            val tw = min(texW, max(16, fw))
            val th = max(9, (tw.toDouble() * fh / max(1, fw)).roundToInt())
            return tw to th
        }

        const val TEX_W = 960
        const val TONE_STEP = 4                  // the colour is worked out every this many pixels

        private fun smooth(e0: Double): Float {
            val e = e0.coerceIn(0.0, 1.0)
            return (e * e * (3.0 - 2.0 * e)).toFloat()
        }

        /** A view's soft footprint (the same border as its grid), alpha only: where it covers newer views. */
        fun footprint(w: Int, h: Int): IntArray {
            val out = IntArray(w * h)
            for (y in 0 until h) {
                val fy = min(y, h - 1 - y) / (EDGE * h)
                for (x in 0 until w) {
                    val fx = min(x, w - 1 - x) / (EDGE * w)
                    val e = min(fx, fy).coerceIn(0.0, 1.0)
                    val a = (e * e * (3.0 - 2.0 * e) * 255.0).roundToInt()
                    out[y * w + x] = a shl 24
                }
            }
            return out
        }

        /**
         * Texture pixels -> screen: where the view's frame lies on the screen (`warp`: its
         * frame pixels fw x fh -> screen) after the texture's own scale (tw x th over it).
         */
        fun screenMatrix(warp: DoubleArray, fw: Int, fh: Int, tw: Int, th: Int): DoubleArray =
            Homog.mul(warp, doubleArrayOf(fw.toDouble() / tw, 0.0, 0.0, 0.0, fh.toDouble() / th, 0.0, 0.0, 0.0, 1.0))
    }
}

/** A view's pose as the PC straightened it (ROOM "view_pose"). */
object ViewPoses {
    /** The most the PC may turn a view to straighten it (its own limits are 15 and 12 degrees). */
    const val MAX_FIX_DEG = 25.0

    /**
     * The PC's straightened pose of a view taken at `own` (forward x y z, up x y z in the
     * phone's world), or null when it is not a pose or far from the view's own (another scan).
     */
    fun levelled(own: ScanPose, v: DoubleArray): ScanPose? {
        if (v.size != 6 || v.any { it.isNaN() || it.isInfinite() }) return null
        val fwd = V3(v[0], v[1], v[2])
        val up0 = V3(v[3], v[4], v[5])
        if (fwd.length() < 1e-6 || up0.length() < 1e-6) return null
        val f = fwd.unit()
        val right = f.cross(up0.unit())
        if (right.length() < 1e-3) return null
        val r = right.unit()
        val up = r.cross(f)                         // square again
        if (angleDeg(f, own.fwd) > MAX_FIX_DEG || angleDeg(up, own.up) > MAX_FIX_DEG) return null
        return ScanPose(f, up, r, own.pos)
    }
}
