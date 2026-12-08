package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * 1.1.9.3: walking along a scene or around an object, still pointing the same way, gives
 * new segments.  The tracker's `sameness` (how much of the newest view still moves as
 * one piece) drops for a walk past things at several depths or an orbit around them;
 * it stays up for a turn on the spot and for a walk along a flat wall.
 */
class SamenessTest {
    companion object {
        const val W = 320
        const val H = 180
        const val HFOV = 64.0
        val F = (W / 2.0) / tan(Math.toRadians(HFOV / 2))
    }

    private val tex = ViewTracksTest.Wall(seed = 5)

    /** A flat card facing the start (z = -depth), x0..x1 and y0..y1 (y up), its own part of the texture. */
    private class Card(val depth: Double, val x0: Double, val x1: Double, val y0: Double, val y1: Double, val shift: Double)

    /** Cards in front of a wall: an object 0.85 to 1.15 m ahead, the wall at 2.2 m. */
    private val cards = listOf(
        Card(0.85, -0.25, 0.05, -0.15, 0.20, 1.7),
        Card(1.00, 0.00, 0.30, -0.25, 0.10, -1.9),
        Card(1.15, -0.35, -0.05, -0.30, -0.05, 2.6))
    private val wallDepth = 2.2

    private fun render(r: DoubleArray, c: DoubleArray, withCards: Boolean = true): ByteArray {
        val out = ByteArray(W * H)
        for (v in 0 until H) for (u in 0 until W) {
            var s = 0f
            for (sy in 0..1) for (sx in 0..1) {
                val x = (u + 0.25 + 0.5 * sx - W / 2.0) / F
                val y = (v + 0.25 + 0.5 * sy - H / 2.0) / F
                val dx = r[0] * x + r[1] * y + r[2]
                val dy = r[3] * x + r[4] * y + r[5]
                val dz = r[6] * x + r[7] * y + r[8]
                var best = Double.MAX_VALUE
                var value = 115f
                if (dz < -1e-6) {
                    val kw = (-wallDepth - c[2]) / dz
                    if (kw > 0) {
                        best = kw
                        value = tex.look(c[0] + kw * dx, c[1] + kw * dy)
                    }
                    if (withCards) for (cd in cards) {
                        val k = (-cd.depth - c[2]) / dz
                        if (k <= 0 || k >= best) continue
                        val px = c[0] + k * dx
                        val py = c[1] + k * dy
                        if (px < cd.x0 || px > cd.x1 || py < cd.y0 || py > cd.y1) continue
                        best = k
                        value = tex.look(px + cd.shift, py * 0.9 + 0.4)
                    }
                }
                s += value
            }
            out[v * W + u] = (s / 4).toInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private var t = 0L

    private fun feed(tr: VisualTracker, r: DoubleArray, c: DoubleArray, withCards: Boolean = true) {
        t += 33_333_333L
        tr.process(render(r, c, withCards), t)
    }

    /** A tracker with one view taken at the start, looking ahead from the origin. */
    private fun start(withCards: Boolean = true): VisualTracker {
        val tr = VisualTracker(W, H)
        tr.hfovDeg = HFOV
        repeat(5) { feed(tr, Rot.START, doubleArrayOf(0.0, 0.0, 0.0), withCards) }
        tr.addKeyframe(1)
        return tr
    }

    @Test
    fun a_turn_on_the_spot_still_looks_the_same() {
        val tr = start()
        var lowest = 1.0
        var known = 0
        for (i in 1..40) {
            feed(tr, VisualTrackerTest.pose(0.35 * i), doubleArrayOf(0.0, 0.0, 0.0))
            if (i > 10 && !tr.sameness.isNaN()) {
                lowest = minOf(lowest, tr.sameness)
                known++
            }
        }
        println("turning 14 deg on the spot: sameness at least %.2f (%d measures)".format(lowest, known))
        assertTrue("not measured", known >= 8)
        assertTrue("a turn looked like a walk: $lowest", lowest >= 0.85)
        assertEquals(1, tr.samenessId)
    }

    @Test
    fun walking_past_things_at_several_depths_looks_different() {
        val tr = start()
        var early = 1.0
        var at = -1
        for (i in 1..50) {
            feed(tr, Rot.START, doubleArrayOf(0.01 * i, 0.0, 0.0))
            val s = tr.sameness
            if (i in 3..6 && !s.isNaN()) early = minOf(early, s)
            if (at < 0 && !s.isNaN() && s < 0.65) at = i
        }
        println("walking sideways past an object: sameness %.2f within 6 cm, under 0.65 after %d cm".format(early, at))
        assertTrue("a few cm already looked like a new place: $early", early >= 0.85)
        assertTrue("50 cm along still looked the same", at in 12..50)
    }

    @Test
    fun walking_around_an_object_looks_different() {
        val tr = start()
        var at = -1.0
        var ang = 0.0
        for (i in 1..60) {
            ang = 0.5 * i                                    // degrees around the object, 1 m away
            val th = Math.toRadians(ang)
            val c = doubleArrayOf(sin(th), 0.0, -1.0 + cos(th))
            feed(tr, VisualTrackerTest.pose(-ang), c)          // turned to keep looking at it
            if (at < 0 && !tr.sameness.isNaN() && tr.sameness < 0.65) at = ang
        }
        println("orbiting an object: sameness under 0.65 after %.1f deg".format(at))
        assertTrue("30 deg around it still looked the same (last ${tr.sameness})", at in 3.0..30.0)
    }

    @Test
    fun walking_along_a_flat_wall_still_looks_the_same() {
        val tr = start(withCards = false)
        var lowest = 1.0
        for (i in 1..40) {
            feed(tr, Rot.START, doubleArrayOf(0.01 * i, 0.0, 0.0), withCards = false)
            if (!tr.sameness.isNaN()) lowest = minOf(lowest, tr.sameness)
        }
        println("walking along a flat wall: sameness at least %.2f".format(lowest))
        assertTrue("a flat wall looked like a new place: $lowest", lowest >= 0.8)
    }

    @Test
    fun the_aim_assist_takes_a_segment_where_it_looks_different() {
        fun pose(yaw: Double) = Rot.pose(VisualTrackerTest.pose(yaw))
        for (guided in listOf(false, true)) {
            val a = AimAssist()
            a.guided = guided
            a.overlapTrigger = 0.65
            var tt = 1000L
            assertEquals("anchor", run(a, pose(0.0), tt, 1000, Double.NaN, 0).first)
            a.recordView(pose(0.0), tt + 500, 1)
            tt += 2000
            // still much the same: nothing
            assertNull(run(a, pose(1.0), tt, 1500, 0.9, 1).first)
            // a walk: it looks different from here
            val (why, at) = run(a, pose(1.0), tt + 1600, 1500, 0.55, 1)
            assertEquals("moved", why)
            assertEquals("NEW VIEWPOINT  ·  SCANNING", a.guide.title)
            assertEquals(1, a.movedViews)
            // another view's measure, or turned off: nothing
            a.recordView(pose(1.0), at, 2)
            assertNull(run(a, pose(1.0), at + 1000, 1500, 0.5, 1).first)
            a.movingOn = false
            assertNull(run(a, pose(1.0), at + 3000, 1500, 0.5, 2).first)
        }
    }

    private fun run(a: AimAssist, p: ScanPose, from: Long, ms: Long, same: Double, sameId: Int): Pair<String?, Long> {
        var tt = from
        while (tt < from + ms) {
            tt += 33
            val r = a.update(p, tt, scanning = true, tracking = true, same = same, sameId = sameId)
            if (r != null) return r to tt
        }
        return null to tt
    }
}
