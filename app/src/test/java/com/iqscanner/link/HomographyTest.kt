package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.tan

/** Homographies: exact from four points, robust from many with wrong ones among them, and the PC's checks. */
class HomographyTest {
    private val truth = doubleArrayOf(1.04, 0.03, 12.0, -0.02, 0.98, -7.5, 1.2e-4, -0.8e-4, 1.0)

    private fun near(a: DoubleArray, b: DoubleArray, w: Int = 320, h: Int = 180): Double {
        var worst = 0.0
        val p = DoubleArray(2)
        val q = DoubleArray(2)
        for (y in 0..4) for (x in 0..4) {
            assertTrue(Homog.map(a, x * w / 4.0, y * h / 4.0, p))
            assertTrue(Homog.map(b, x * w / 4.0, y * h / 4.0, q))
            worst = maxOf(worst, hypot(p[0] - q[0], p[1] - q[1]))
        }
        return worst
    }

    @Test
    fun four_points_give_the_homography_exactly() {
        val sx = doubleArrayOf(10.0, 300.0, 290.0, 20.0)
        val sy = doubleArrayOf(15.0, 5.0, 170.0, 160.0)
        val p = DoubleArray(2)
        val dx = DoubleArray(4)
        val dy = DoubleArray(4)
        for (k in 0..3) {
            Homog.map(truth, sx[k], sy[k], p)
            dx[k] = p[0]
            dy[k] = p[1]
        }
        val h = Homog.fromQuad(sx, sy, dx, dy)!!
        assertTrue(near(h, truth) < 1e-6)
        // three on a line: no homography
        assertNull(Homog.fromQuad(doubleArrayOf(0.0, 1.0, 2.0, 0.0), doubleArrayOf(0.0, 1.0, 2.0, 5.0), dx, dy))
        // inverse and product
        val hi = Homog.inv(truth)!!
        assertTrue(near(Homog.mulN(hi, truth)!!, Homog.identity()) < 1e-6)
    }

    @Test
    fun many_pairs_with_wrong_ones_among_them() {
        val rng = Random(5)
        val n = 160
        val ax = FloatArray(n)
        val ay = FloatArray(n)
        val bx = FloatArray(n)
        val by = FloatArray(n)
        val p = DoubleArray(2)
        for (i in 0 until n) {
            ax[i] = (rng.nextDouble() * 320).toFloat()
            ay[i] = (rng.nextDouble() * 180).toFloat()
            Homog.map(truth, ax[i].toDouble(), ay[i].toDouble(), p)
            if (i % 5 < 2) {                       // 40 % wrong (a repeated pattern, a moving hand)
                bx[i] = (rng.nextDouble() * 320).toFloat()
                by[i] = (rng.nextDouble() * 180).toFloat()
            } else {
                bx[i] = (p[0] + rng.nextGaussian() * 0.2).toFloat()
                by[i] = (p[1] + rng.nextGaussian() * 0.2).toFloat()
            }
        }
        val fit = Homog.ransac(ax, ay, bx, by, n, 1.3, 80, Random(1), IntArray(n))!!
        assertTrue("inliers ${fit.inliers}", fit.inliers in 90..100)
        assertTrue("off by ${near(fit.h, truth)} px", near(fit.h, truth) < 0.3)
    }

    @Test
    fun the_pcs_checks_of_where_a_view_can_be() {
        assertTrue(Homog.valid(Homog.identity(), 320, 180))
        assertTrue(Homog.valid(truth, 320, 180))
        // folded over (a mirror image), far away, tiny, behind
        assertFalse(Homog.valid(doubleArrayOf(-1.0, 0.0, 320.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), 320, 180))
        assertFalse(Homog.valid(doubleArrayOf(1.0, 0.0, 2000.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), 320, 180))
        assertFalse(Homog.valid(doubleArrayOf(0.05, 0.0, 100.0, 0.0, 0.05, 50.0, 0.0, 0.0, 1.0), 320, 180))
        assertFalse(Homog.valid(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, -0.01, 0.0, 1.0), 320, 180))
        assertFalse(Homog.valid(null, 320, 180))
    }

    @Test
    fun blending_moves_part_of_the_way() {
        val a = Homog.identity()
        val b = doubleArrayOf(1.0, 0.0, 10.0, 0.0, 1.0, -4.0, 0.0, 0.0, 1.0)
        assertEquals(hypot(10.0, 4.0), Homog.dist(a, b, 320, 180), 1e-9)
        val half = Homog.blend(a, b, 0.25, 320, 180)!!
        assertEquals(0.25 * hypot(10.0, 4.0), Homog.dist(a, half, 320, 180), 1e-6)
        assertEquals(0.75 * hypot(10.0, 4.0), Homog.dist(half, b, 320, 180), 1e-6)
    }

    @Test
    fun a_turn_as_a_homography() {
        val f = 160.0 / tan(Math.toRadians(32.0))
        val m = Rot.exp(doubleArrayOf(0.02, -0.05, 0.01))
        val h = Homog.ofRotation(m, f, 320, 180)!!
        // a corner's bearing turned by m lands where h puts its pixel
        val x = 40.0
        val y = 150.0
        val b = doubleArrayOf((x + 0.5 - 160) / f, (y + 0.5 - 90) / f, 1.0)
        val c = doubleArrayOf(m[0] * b[0] + m[1] * b[1] + m[2], m[3] * b[0] + m[4] * b[1] + m[5], m[6] * b[0] + m[7] * b[1] + m[8])
        val p = DoubleArray(2)
        Homog.map(h, x, y, p)
        assertEquals(f * c[0] / c[2] + 160 - 0.5, p[0], 1e-9)
        assertEquals(f * c[1] / c[2] + 90 - 0.5, p[1], 1e-9)
        assertNotNull(Homog.inv(h))
        assertTrue(abs(h[8] - 1.0) < 1e-12)
    }
}
