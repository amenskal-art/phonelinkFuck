package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The scanner's own motion from its frames: a synthetic room (a textured sphere) seen
 * by a 64-degree scanner, turned along known paths. The tracker must follow the
 * scanner's turning (this replaced the phone's motion tracking, which followed the
 * phone instead of the scanner).
 */
class VisualTrackerTest {

    /** A room all around: blobs and boxes on a sphere, equirectangular. */
    class Room(seed: Long = 3, blobs: Int = 2600, grain: Double = 3.0, val pw: Int = 2048, val ph: Int = 1024) {
        val img = FloatArray(pw * ph)

        init {
            val rng = Random(seed)
            for (i in img.indices) img[i] = 110f
            repeat(blobs) {
                val cx = rng.nextInt(pw)
                val cy = 40 + rng.nextInt(ph - 80)
                val r = 4 + rng.nextInt(30)
                val v = 30f + rng.nextInt(200)
                val disc = rng.nextBoolean()
                for (y in cy - r..cy + r) for (x in cx - r..cx + (if (disc) r else (r * 1.6).toInt())) {
                    if (y < 0 || y >= ph) continue
                    if (disc && (x - cx) * (x - cx) + (y - cy) * (y - cy) > r * r) continue
                    img[y * pw + Math.floorMod(x, pw)] = v
                }
            }
            for (i in img.indices) img[i] += (rng.nextGaussian() * grain).toFloat()
        }

        fun look(x: Double, y: Double, z: Double): Float {
            val n = sqrt(x * x + y * y + z * z)
            val lon = atan2(x, -z)
            val lat = asin((y / n).coerceIn(-1.0, 1.0))
            val u = (lon / (2 * PI) + 0.5) * pw - 0.5
            val v = ((0.5 - lat / PI) * ph - 0.5).coerceIn(0.0, ph - 1.001)
            val u0 = floor(u).toInt()
            val v0 = v.toInt()
            val fu = (u - u0).toFloat()
            val fv = (v - v0).toFloat()
            val a = img[v0 * pw + Math.floorMod(u0, pw)]
            val b = img[v0 * pw + Math.floorMod(u0 + 1, pw)]
            val c = img[(v0 + 1).coerceAtMost(ph - 1) * pw + Math.floorMod(u0, pw)]
            val d = img[(v0 + 1).coerceAtMost(ph - 1) * pw + Math.floorMod(u0 + 1, pw)]
            return a + (b - a) * fu + (c - a) * fv + (a - b - c + d) * fu * fv
        }
    }

    companion object {
        const val W = 320
        const val H = 180
        const val HFOV = 64.0

        /** Camera-to-world rotation: turned `yaw` right, `pitch` up, `roll` about the view. */
        fun pose(yaw: Double, pitch: Double = 0.0, roll: Double = 0.0): DoubleArray {
            val y = Math.toRadians(-yaw)
            val p = Math.toRadians(pitch)
            val r = Math.toRadians(roll)
            val ry = doubleArrayOf(cos(y), 0.0, sin(y), 0.0, 1.0, 0.0, -sin(y), 0.0, cos(y))
            val rx = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(p), -sin(p), 0.0, sin(p), cos(p))
            val rz = doubleArrayOf(cos(r), -sin(r), 0.0, sin(r), cos(r), 0.0, 0.0, 0.0, 1.0)
            return Rot.mul(Rot.mul(Rot.mul(ry, rx), rz), Rot.START)
        }

        fun render(room: Room, r: DoubleArray, gain: Float = 1f, noise: Random? = null): ByteArray {
            val f = (W / 2.0) / tan(Math.toRadians(HFOV / 2))
            val out = ByteArray(W * H)
            for (v in 0 until H) for (u in 0 until W) {
                val x = (u + 0.5 - W / 2.0) / f
                val y = (v + 0.5 - H / 2.0) / f
                val wx = r[0] * x + r[1] * y + r[2]
                val wy = r[3] * x + r[4] * y + r[5]
                val wz = r[6] * x + r[7] * y + r[8]
                var g = room.look(wx, wy, wz) * gain
                if (noise != null) g += (noise.nextGaussian() * 2).toFloat()
                out[v * W + u] = g.toInt().coerceIn(0, 255).toByte()
            }
            return out
        }
    }

    private val room = Room()
    private var t = 0L

    private fun feed(tr: VisualTracker, r: DoubleArray, gain: Float = 1f) {
        t += 33_333_333L
        tr.process(render(room, r, gain), t)
    }

    private fun err(tr: VisualTracker, truth: DoubleArray) = Rot.diffDeg(tr.rotation(), truth)

    /** The error of the turning since the first frame (the tracker starts level whatever the truth):
     *  it composes the scanner's own turns, est = START * truth0^T * truth. */
    private fun relErr(tr: VisualTracker, truth: DoubleArray, truth0: DoubleArray) =
        Rot.diffDeg(tr.rotation(), Rot.mul(Rot.mul(Rot.START, Rot.t(truth0)), truth))

    @Test
    fun horn_finds_a_known_rotation() {
        val truth = Rot.exp(doubleArrayOf(0.3, -0.5, 0.2))
        val rng = Random(1)
        val n = 40
        val ax = DoubleArray(n)
        val ay = DoubleArray(n)
        val az = DoubleArray(n)
        val bx = DoubleArray(n)
        val by = DoubleArray(n)
        val bz = DoubleArray(n)
        for (i in 0 until n) {
            val x = rng.nextGaussian()
            val y = rng.nextGaussian()
            val z = rng.nextGaussian()
            val l = sqrt(x * x + y * y + z * z)
            ax[i] = x / l; ay[i] = y / l; az[i] = z / l
            bx[i] = truth[0] * ax[i] + truth[1] * ay[i] + truth[2] * az[i]
            by[i] = truth[3] * ax[i] + truth[4] * ay[i] + truth[5] * az[i]
            bz[i] = truth[6] * ax[i] + truth[7] * ay[i] + truth[8] * az[i]
        }
        val m = Rot.horn(ax, ay, az, bx, by, bz, IntArray(n) { it }, n)!!
        assertTrue("horn off by ${Rot.diffDeg(m, truth)}", Rot.diffDeg(m, truth) < 1e-6)
        val half = Rot.toward(Rot.identity(), truth, 0.5)
        assertEquals(Rot.angleDeg(truth) / 2, Rot.angleDeg(half), 1e-6)
    }

    @Test
    fun follows_a_turn_to_the_right() {
        val tr = VisualTracker(W, H)
        feed(tr, pose(0.0))
        assertEquals(VisualTracker.State.TRACKING, tr.state)
        var worst = 0.0
        for (k in 1..30) {
            feed(tr, pose(3.0 * k))
            worst = maxOf(worst, err(tr, pose(3.0 * k)))
        }
        val p = tr.pose()!!
        assertTrue("turned right: forward $p.fwd.x", p.fwd.x > 0.95)    // 90 degrees right of -Z = +X
        assertTrue("off by $worst degrees over a 90 degree turn", worst < 1.5)
        assertEquals(VisualTracker.State.TRACKING, tr.state)
    }

    @Test
    fun the_drawn_pose_keeps_up_with_a_turn() {
        // turning right at 90 degrees a second: the pose for drawing, moved on to the
        // moment the picture is on the screen, is where the scanner is then
        val tr = VisualTracker(W, H)
        for (k in 0..24) feed(tr, pose(3.0 * k))
        val now = t + 50_000_000L                                   // drawn 50 ms after the last frame
        val ahead = (0.05 + VisualTracker.LEAD_S) * 90.0           // degrees the scanner has turned on
        val truthThen = pose(3.0 * 24 + ahead)
        val moved = tr.shownPoseAt(now)!!
        val asIs = tr.shownPose()!!
        val errMoved = Math.toDegrees(kotlin.math.acos(moved.fwd.dot(Rot.pose(truthThen).fwd).coerceIn(-1.0, 1.0)))
        val errAsIs = Math.toDegrees(kotlin.math.acos(asIs.fwd.dot(Rot.pose(truthThen).fwd).coerceIn(-1.0, 1.0)))
        assertTrue("moved on: off by $errMoved degrees (as is: $errAsIs)", errMoved < 1.5 && errAsIs > ahead - 1.5)
        // long without known motion: no moving on
        val stale = tr.shownPoseAt(t + 400_000_000L)!!
        assertEquals(0.0, Math.toDegrees(kotlin.math.acos(stale.fwd.dot(asIs.fwd).coerceIn(-1.0, 1.0))), 0.01)
        // held still: nothing to move on
        val still = VisualTracker(W, H)
        for (k in 0..20) feed(still, pose(10.0))
        val a = still.shownPose()!!
        val b = still.shownPoseAt(t + 60_000_000L)!!
        assertTrue(Math.toDegrees(kotlin.math.acos(a.fwd.dot(b.fwd).coerceIn(-1.0, 1.0))) < 0.05)
    }

    @Test
    fun follows_tilts_and_rolls() {
        val tr = VisualTracker(W, H)
        var worst = 0.0
        for (k in 0..60) {
            val s = k / 60.0
            val r = pose(50 * sin(s * 2 * PI), 28 * sin(s * 3 * PI), 10 * sin(s * 5 * PI))
            feed(tr, r)
            worst = maxOf(worst, err(tr, r))
        }
        assertTrue("off by $worst degrees", worst < 2.0)
        val up = tr.pose()!!
        assertTrue(abs(up.up.y) > 0.5)
    }

    @Test
    fun fast_turns_are_followed() {
        val tr = VisualTracker(W, H)
        var worst = 0.0
        for (k in 0..14) {
            feed(tr, pose(8.0 * k, 4.0))                       // 240 degrees a second
            worst = maxOf(worst, relErr(tr, pose(8.0 * k, 4.0), pose(0.0, 4.0)))
        }
        assertTrue("off by $worst degrees", worst < 3.0)
    }

    @Test
    fun views_in_sight_remove_the_drift() {
        val tr = VisualTracker(W, H)
        feed(tr, pose(0.0))
        tr.addKeyframe(1)
        var a = 0.0
        while (a < 46.0) {
            a += 2.0
            feed(tr, pose(a, 6.0))
        }
        while (a > 0.0) {
            a -= 2.0
            feed(tr, pose(a, 0.0))
        }
        for (k in 0..10) feed(tr, pose(0.0))
        val e = err(tr, pose(0.0))
        assertTrue("off by $e degrees back at the first view", e < 0.4)
        assertTrue(tr.keyframeCount == 1)
    }

    @Test
    fun lost_then_found_again_at_a_view() {
        val tr = VisualTracker(W, H)
        for (k in 0..10) feed(tr, pose(2.0 * k))               // 0 .. 20
        tr.addKeyframe(1)
        for (k in 11..20) feed(tr, pose(2.0 * k))              // .. 40
        tr.addKeyframe(2)
        // covered / swung away: a flat grey picture for a second
        val blank = ByteArray(W * H) { 90 }
        for (k in 0 until 30) {
            t += 33_333_333L
            tr.process(blank, t)
        }
        assertEquals(VisualTracker.State.LOST, tr.state)
        assertTrue(tr.reason.isNotEmpty())
        // back somewhere near the first view, 9 degrees off and tilted
        var found = -1
        for (k in 0 until 30) {
            feed(tr, pose(11.0, 3.0))
            if (tr.state == VisualTracker.State.TRACKING) {
                found = k
                break
            }
        }
        assertTrue("never found again", found >= 0)
        for (k in 0..4) feed(tr, pose(11.0, 3.0))
        val e = err(tr, pose(11.0, 3.0))
        assertTrue("found $e degrees off", e < 1.0)
    }

    @Test
    fun a_change_of_exposure_is_not_motion() {
        val tr = VisualTracker(W, H)
        for (k in 0..10) feed(tr, pose(1.5 * k), if (k < 5) 1f else 0.62f)
        val e = err(tr, pose(15.0))
        assertTrue("off by $e degrees", e < 1.0)
        assertTrue(tr.speedDegS < 120.0)
    }

    @Test
    fun a_new_scan_starts_level_facing_ahead() {
        val tr = VisualTracker(W, H)
        for (k in 0..5) feed(tr, pose(4.0 * k, 3.0 * k))
        tr.reanchor()
        val p = tr.pose()!!
        assertTrue(abs(p.fwd.z + 1.0) < 1e-9 && abs(p.up.y - 1.0) < 1e-9)
        feed(tr, pose(20.0, 15.0))
        val q = tr.pose()!!
        assertTrue(abs(q.fwd.z + 1.0) < 0.01)                   // the same direction: no turn
    }

    @Test
    fun a_plain_wall_reports_lost_instead_of_guessing() {
        val plain = Room(seed = 9, blobs = 0, grain = 0.0)
        val tr = VisualTracker(W, H)
        for (k in 0..3) feed(tr, pose(2.0 * k))
        for (k in 0 until 20) {
            t += 33_333_333L
            tr.process(render(plain, pose(10.0 + k), noise = Random(k.toLong())), t)
        }
        assertEquals(VisualTracker.State.LOST, tr.state)
        assertEquals("Point the scanner at a place with more detail", tr.reason)
    }

    @Test
    fun it_keeps_up_with_the_frame_rate() {
        val tr = VisualTracker(W, H)
        val frames = (0..40).map { render(room, pose(1.5 * it, 2.0)) }
        var tt = 0L
        for (f in frames.take(10)) tr.process(f, 33_333_333L * ++tt)     // warm up
        val t0 = System.nanoTime()
        for (f in frames.drop(10)) tr.process(f, 33_333_333L * ++tt)
        val ms = (System.nanoTime() - t0) / 1e6 / 31
        println("tracking: %.1f ms a frame on this computer, %d corners, %d inliers".format(ms, tr.points, tr.inliers))
        assertTrue("$ms ms a frame", ms < 25.0)
    }
}
