package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.tan

/**
 * Where each view lies in the live picture while the scanner MOVES (1.1.4 followed only
 * its turning, so the grid slid along with the scanner whenever it moved): a textured
 * wall 1.6 m ahead, the scanner sliding along it and closer.  Each view's place must
 * stay on the wall (the PC's per-view tracking), be found again after the picture was
 * lost, and the oldest view is drawn on top.
 */
class ViewTracksTest {

    /** A wall of blobs: x across, y up (metres), 8 x 5 m around the start. */
    class Wall(seed: Long = 11, private val tw: Int = 2400, private val th: Int = 1500, blobs: Int = 2600,
               base: Float = 115f) {
        private val img = FloatArray(tw * th)

        init {
            val rng = Random(seed)
            for (i in img.indices) img[i] = base
            repeat(blobs) {
                val cx = rng.nextInt(tw)
                val cy = rng.nextInt(th)
                val r = 8 + rng.nextInt(40)
                val v = 25f + rng.nextInt(210)
                val disc = rng.nextBoolean()
                for (y in cy - r..cy + r) for (x in cx - r..cx + (if (disc) r else (r * 1.5).toInt())) {
                    if (y < 0 || y >= th || x < 0 || x >= tw) continue
                    if (disc && (x - cx) * (x - cx) + (y - cy) * (y - cy) > r * r) continue
                    img[y * tw + x] = v
                }
            }
            for (i in img.indices) img[i] += (rng.nextGaussian() * 2.0).toFloat()
        }

        fun look(x: Double, y: Double): Float {
            val u = ((x + 4.0) / 8.0 * tw - 0.5).coerceIn(0.0, tw - 1.001)
            val v = ((2.5 - y) / 5.0 * th - 0.5).coerceIn(0.0, th - 1.001)
            val u0 = u.toInt()
            val v0 = v.toInt()
            val fu = (u - u0).toFloat()
            val fv = (v - v0).toFloat()
            val i = v0 * tw + u0
            val a = img[i]
            val b = img[i + 1]
            val c = img[i + tw]
            val d = img[i + tw + 1]
            return a + (b - a) * fu + (c - a) * fv + (a - b - c + d) * fu * fv
        }
    }

    companion object {
        const val W = 320
        const val H = 180
        const val HFOV = 64.0
        const val D = 1.6                                         // the wall, ahead of the start
        val F = (W / 2.0) / tan(Math.toRadians(HFOV / 2))

        /** The scanner at c (metres), turned r (camera-to-world), looking at the wall (2 x 2 samples a
         *  pixel), with sensor noise of `noise` grey levels when asked. */
        fun render(wall: Wall, r: DoubleArray, c: DoubleArray, noise: Double = 0.0, rng: Random? = null): ByteArray {
            val out = ByteArray(W * H)
            for (v in 0 until H) for (u in 0 until W) {
                var s = 0f
                for (sy in 0..1) for (sx in 0..1) {
                    val x = (u + 0.25 + 0.5 * sx - W / 2.0) / F
                    val y = (v + 0.25 + 0.5 * sy - H / 2.0) / F
                    val dx = r[0] * x + r[1] * y + r[2]
                    val dy = r[3] * x + r[4] * y + r[5]
                    val dz = r[6] * x + r[7] * y + r[8]
                    s += if (dz < -1e-6) {
                        val k = (-D - c[2]) / dz
                        wall.look(c[0] + k * dx, c[1] + k * dy)
                    } else 115f
                }
                val nz = if (rng != null && noise > 0) rng.nextGaussian() * noise else 0.0
                out[v * W + u] = (s / 4 + nz).toInt().coerceIn(0, 255).toByte()
            }
            return out
        }

        /** Where the wall point at pixel (x, y) of a view taken from (rk, ck) is seen from (r, c); null: not ahead. */
        fun truth(x: Double, y: Double, rk: DoubleArray, ck: DoubleArray, r: DoubleArray, c: DoubleArray): DoubleArray? {
            val bx = (x + 0.5 - W / 2.0) / F
            val by = (y + 0.5 - H / 2.0) / F
            val dx = rk[0] * bx + rk[1] * by + rk[2]
            val dy = rk[3] * bx + rk[4] * by + rk[5]
            val dz = rk[6] * bx + rk[7] * by + rk[8]
            val k = (-D - ck[2]) / dz
            val px = ck[0] + k * dx - c[0]
            val py = ck[1] + k * dy - c[1]
            val pz = -D - c[2]
            val qx = r[0] * px + r[3] * py + r[6] * pz           // r^T (P - c)
            val qy = r[1] * px + r[4] * py + r[7] * pz
            val qz = r[2] * px + r[5] * py + r[8] * pz
            if (qz < 0.05) return null
            return doubleArrayOf(F * qx / qz + W / 2.0 - 0.5, F * qy / qz + H / 2.0 - 0.5)
        }
    }

    private val wall = Wall()
    private var t = 0L

    private fun feed(tr: VisualTracker, r: DoubleArray, c: DoubleArray) {
        t += 33_333_333L
        tr.process(render(wall, r, c), t)
    }

    /** (median, worst) px between where the track puts the view's points and where they truly are. */
    private fun errors(h: DoubleArray, rk: DoubleArray, ck: DoubleArray, r: DoubleArray, c: DoubleArray): Pair<Double, Double> {
        val e = ArrayList<Double>()
        val p = DoubleArray(2)
        for (y in 20..160 step 20) for (x in 20..300 step 20) {
            val q = truth(x.toDouble(), y.toDouble(), rk, ck, r, c) ?: continue
            if (q[0] < 0 || q[1] < 0 || q[0] > W - 1 || q[1] > H - 1) continue       // in sight only
            assertTrue(Homog.map(h, x.toDouble(), y.toDouble(), p))
            e.add(hypot(p[0] - q[0], p[1] - q[1]))
        }
        e.sort()
        return e[e.size / 2] to e.last()
    }

    private fun track(tr: VisualTracker, id: Int): VisualTracker.Track? = tr.tracks?.items?.firstOrNull { it.id == id }

    @Test
    fun a_view_stays_on_the_wall_while_the_scanner_moves_along_it() {
        val tr = VisualTracker(W, H)
        val r = Rot.START
        var c = doubleArrayOf(0.0, 0.0, 0.0)
        repeat(5) { feed(tr, r, c) }
        tr.addKeyframe(1)
        val ck = c.copyOf()
        // 40 cm to the right, a little up and 16 cm closer: the wall shifts ~64 px and grows 11 %
        for (i in 1..40) {
            c = doubleArrayOf(0.01 * i, 0.002 * i, -0.004 * i)
            feed(tr, r, c)
        }
        val tk = track(tr, 1)
        assertNotNull("the view is not followed", tk)
        val (med, worst) = errors(tk!!.h, r, ck, r, c)
        println("moving along a wall: the view is off by %.2f px (worst %.2f)".format(med, worst))
        assertTrue("off by $med px (worst $worst)", med < 0.6 && worst < 1.6)
        assertTrue(tk.drawn)
        // the turn alone (what 1.1.4 drew) puts the same points far from where they are
        val turn = Homog.ofRotation(Rot.mul(Rot.t(tr.rotation()), Rot.START), F, W, H)!!
        val (_, turnWorst) = errors(turn, r, ck, r, c)
        assertTrue("the turn alone is off by $turnWorst px only", turnWorst > 6.0)
        assertEquals(VisualTracker.State.TRACKING, tr.state)
    }

    @Test
    fun a_view_does_not_drift_while_the_scanner_moves_and_turns_back_and_forth() {
        val tr = VisualTracker(W, H)
        val rk = Rot.START
        var c = doubleArrayOf(0.0, 0.0, 0.0)
        repeat(5) { feed(tr, rk, c) }
        tr.addKeyframe(1)
        val ck = c.copyOf()
        var r = rk
        var worstMed = 0.0
        for (i in 0..150) {
            val s = i / 150.0
            // sideways and back twice, closer and back, turning a little left and right meanwhile
            c = doubleArrayOf(0.3 * kotlin.math.sin(s * 4 * Math.PI), 0.05 * kotlin.math.sin(s * 2 * Math.PI),
                -0.15 * kotlin.math.sin(s * Math.PI))
            r = Rot.mul(Rot.exp(doubleArrayOf(0.0, Math.toRadians(4.0) * kotlin.math.sin(s * 6 * Math.PI), 0.0)), rk)
            feed(tr, r, c)
            if (i % 25 == 0 && i > 0) {
                val tk = track(tr, 1)
                assertNotNull("lost at frame $i", tk)
                worstMed = maxOf(worstMed, errors(tk!!.h, rk, ck, r, c).first)
            }
        }
        val (med, worst) = errors(track(tr, 1)!!.h, rk, ck, r, c)
        println("after 5 s of moving and turning: off by %.2f px (worst %.2f; worst on the way %.2f)".format(med, worst, worstMed))
        assertTrue("off by $med px (worst $worst, on the way $worstMed)", med < 0.6 && worst < 1.6 && worstMed < 1.0)
    }

    @Test
    fun a_view_is_found_again_after_the_picture_was_lost() {
        val tr = VisualTracker(W, H)
        val r = Rot.START
        var c = doubleArrayOf(0.0, 0.0, 0.0)
        repeat(5) { feed(tr, r, c) }
        tr.addKeyframe(1)
        val ck = c.copyOf()
        for (i in 1..15) {
            c = doubleArrayOf(0.01 * i, 0.0, 0.0)
            feed(tr, r, c)
        }
        assertNotNull(track(tr, 1))
        // the scanner covered for a second, and moved meanwhile
        val blank = ByteArray(W * H) { 100 }
        for (k in 0 until 30) {
            t += 33_333_333L
            tr.process(blank, t)
        }
        val stale = tr.tracks!!.tNs
        assertTrue(t - stale > 500_000_000L)                       // nothing new while it saw nothing
        c = doubleArrayOf(0.22, 0.04, -0.12)
        var back = -1
        for (k in 0 until 30) {
            feed(tr, r, c)
            if (tr.tracks!!.tNs == t && track(tr, 1) != null) {
                back = k
                break
            }
        }
        assertTrue("never found again", back >= 0)
        for (k in 0..5) feed(tr, r, c)
        val (med, worst) = errors(track(tr, 1)!!.h, r, ck, r, c)
        println("found again after %d frames: off by %.2f px (worst %.2f)".format(back + 1, med, worst))
        assertTrue("off by $med px (worst $worst)", med < 0.8 && worst < 2.0)
    }

    @Test
    fun the_oldest_view_is_drawn_on_top_and_a_view_adding_nothing_is_not() {
        val tr = VisualTracker(W, H)
        val r = Rot.START
        var x = 0.0
        fun slideTo(to: Double) {
            while (x < to - 1e-9) {
                x = minOf(to, x + 0.01)
                feed(tr, r, doubleArrayOf(x, 0.0, 0.0))
            }
        }
        repeat(5) { feed(tr, r, doubleArrayOf(0.0, 0.0, 0.0)) }
        tr.addKeyframe(1)
        slideTo(0.02)
        tr.addKeyframe(2)                                          // almost the same picture
        slideTo(0.30)
        tr.addKeyframe(3)
        slideTo(0.45)
        val items = tr.tracks!!.items
        assertEquals(listOf(1, 2, 3), items.map { it.id })          // all in sight, oldest first
        assertEquals(listOf(1, 3), items.filter { it.drawn }.map { it.id })
        assertFalse(items.first { it.id == 2 }.drawn)               // covered by view 1: nothing to add
    }

    @Test
    fun tracking_with_views_keeps_up_with_the_frame_rate() {
        val tr = VisualTracker(W, H)
        val r = Rot.START
        val frames = (0..60).map { render(wall, r, doubleArrayOf(0.004 * it, 0.0, -0.002 * it)) }
        var tt = 0L
        for ((i, f) in frames.withIndex()) {
            if (i == 2 || i == 12 || i == 22) tr.addKeyframe(i)
            if (i == 30) break
            tr.process(f, 33_333_333L * ++tt)
        }
        val t0 = System.nanoTime()
        for (f in frames.drop(30)) tr.process(f, 33_333_333L * ++tt)
        val ms = (System.nanoTime() - t0) / 1e6 / 31
        println("tracking with 3 views: %.1f ms a frame on this computer".format(ms))
        assertTrue("$ms ms a frame", ms < 30.0)
        assertEquals(3, tr.tracks!!.items.size)
    }

    @Test
    fun on_a_plain_wall_with_few_marks_the_grid_holds_still_and_follows_a_move() {
        // like a white room: a few dark things on a bright wall, and the sensor's noise
        val sparse = Wall(seed = 5, blobs = 260, base = 205f)
        val rng = Random(9)
        val tr = VisualTracker(W, H)
        val r = Rot.START
        var c = doubleArrayOf(0.0, 0.0, 0.0)
        var tt = 0L
        fun feed() {
            tt += 33_333_333L
            tr.process(render(sparse, r, c, 3.0, rng), tt)
        }
        repeat(5) { feed() }
        tr.addKeyframe(1)
        val ck = c.copyOf()
        // held still for two seconds: the view's place must not wander (no shaking)
        val corner = DoubleArray(2)
        var x0 = Double.MAX_VALUE
        var x1 = -Double.MAX_VALUE
        repeat(60) {
            feed()
            val tk = track(tr, 1)
            assertNotNull(tk)
            Homog.map(tk!!.h, 20.0, 20.0, corner)                 // a corner: where wobbles show most
            x0 = minOf(x0, corner[0]); x1 = maxOf(x1, corner[0])
        }
        println("plain wall, held still: the view's corner moved %.2f px at most".format(x1 - x0))
        assertTrue("wandered ${x1 - x0} px", x1 - x0 < 0.3)
        // then 25 cm to the right and 10 cm closer
        for (i in 1..30) {
            c = doubleArrayOf(0.25 * i / 30, 0.0, -0.10 * i / 30)
            feed()
        }
        val (med, worst) = errors(track(tr, 1)!!.h, r, ck, r, c)
        println("plain wall, moved: off by %.2f px (worst %.2f)".format(med, worst))
        assertTrue("off by $med px (worst $worst)", med < 0.8 && worst < 2.0)
    }

    @Test
    fun a_nearly_blank_wall_keeps_the_tracking_going() {
        // a white wall with a handful of faint marks: fewer corners than a homography needs.
        // The picture's global shift still tells the motion (1.1.6 stopped following there and
        // stayed lost until a view already taken came back in sight: no view could be taken).
        val blank = Wall(seed = 3, blobs = 14, base = 200f)
        val rng = Random(4)
        val tr = VisualTracker(W, H)
        var tt = 0L
        var lost = 0
        for (i in 0 until 90) {
            tt += 33_333_333L
            val r = Rot.mul(Rot.exp(doubleArrayOf(0.0, Math.toRadians(-0.25 * i), 0.0)), Rot.START)   // turning slowly
            tr.process(render(blank, r, doubleArrayOf(0.0, 0.0, 0.0), 2.0, rng), tt)
            if (tr.state == VisualTracker.State.LOST) lost++
            if (i == 4) tr.addKeyframe(1)
        }
        println("nearly blank wall: %d corners, lost in %d of 90 frames, turned %.1f deg (truly 22.25)".format(
            tr.points, lost, Rot.diffDeg(tr.rotation(), Rot.START)))
        assertEquals(0, lost)
        assertEquals(22.25, Rot.diffDeg(tr.rotation(), Rot.START), 3.0)
    }
}
