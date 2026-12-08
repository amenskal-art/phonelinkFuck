package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class AimAssistTest {
    /** The scanner turned `yaw` degrees to the right of -Z and `pitch` up, standing at the origin. */
    private fun pose(yaw: Double, pitch: Double = 0.0, x: Double = 0.0): ScanPose {
        val y = Math.toRadians(yaw)
        val p = Math.toRadians(pitch)
        val fwd = V3(sin(y) * cos(p), sin(p), -cos(y) * cos(p)).unit()
        val right = fwd.cross(V3.UP).unit()
        val up = right.cross(fwd).unit()
        return ScanPose(fwd, up, right, V3(x, 0.0, 0.0))
    }

    private fun run(a: AimAssist, p: ScanPose, from: Long, ms: Long, scanning: Boolean = true): Pair<String?, Long> {
        var t = from
        while (t < from + ms) {
            t += 33
            val r = a.update(p, t, scanning, true)
            if (r != null) return r to t
        }
        return null to t
    }

    @Test
    fun the_first_view_waits_for_a_steady_hand() {
        val a = AimAssist()
        assertNull(a.update(pose(0.0), 1000, false, true))         // not scanning: never
        val (r, t) = run(a, pose(0.0), 1000, 2000)
        assertEquals("anchor", r)
        assertTrue(t - 1000 >= AimAssist.ANCHOR_MS)
    }

    @Test
    fun one_view_is_decided_until_it_is_taken_even_when_the_screen_is_slow() {
        // the tracking decides every frame; the screen's thread records the view later (a busy
        // phone: a third of a second).  1.1.6 decided a view on each of those frames and sent
        // ten views for one: the PC's count jumped by ten.
        val a = AimAssist()
        a.guided = false
        var t = 1000L
        var decided = 0
        var firstAt = -1L
        while (t < 1000L + 1500) {                                // steady: the anchor, decided once
            t += 33
            if (a.update(pose(0.0), t, true, true) != null) {
                decided++
                if (firstAt < 0) firstAt = t
            }
            if (firstAt > 0 && t - firstAt >= 330 && a.views.isEmpty()) a.recordView(pose(0.0), t, 1)
        }
        assertEquals(1, decided)
        assertEquals(1, a.views.size)
        // free scanning: turning to a new angle, the screen as slow
        decided = 0
        var taken = 1
        var due = -1L
        for (k in 0 until 90) {
            t += 33
            val p = pose(-k * 0.6)                                // 18 degrees a second to the left
            if (a.update(p, t, true, true) != null) {
                decided++
                due = t + 330
            }
            if (due in 1..t) {
                a.recordView(p, t, ++taken)
                due = -1L
            }
        }
        if (due > 0) a.recordView(pose(-90 * 0.6), due, ++taken)      // the last one, still on its way
        assertTrue("views decided: $decided", decided in 1..3)
        assertEquals(decided + 1, a.views.size)
        // a decided view the phone could not take (no link): decided again, not lost
        val b = AimAssist()
        var r: String? = null
        var tt = 0L
        while (r == null) {
            tt += 33
            r = b.update(pose(0.0), tt, true, true)
        }
        assertNull(b.update(pose(0.0), tt + 33, true, true))      // waiting for it to be taken
        b.viewSkipped()
        assertEquals("anchor", b.update(pose(0.0), tt + 400, true, true))
    }

    @Test
    fun aim_assist_takes_a_view_on_each_target() {
        val a = AimAssist()
        a.guided = true
        a.recordView(pose(0.0), 1000, 1)
        assertTrue(a.targets.size in 30..50)
        val first = a.targets.filter { it.done }
        assertTrue(first.isNotEmpty())
        var (r, t) = run(a, pose(0.0), 2000, 1000)
        assertNull(r)                                             // nothing new here
        assertTrue(a.guide.title.startsWith("TURN"))
        val target = a.next!!
        val (r2, t2) = run(a, pose(target.yawDeg, target.pitchDeg), t, 2000)
        assertEquals("aim", r2)
        a.recordView(pose(target.yawDeg, target.pitchDeg), t2, 2)
        assertTrue(target.done)
        assertTrue(a.targetsDone() > first.size)
        t = t2
    }

    @Test
    fun turn_hints_point_the_right_way() {
        val a = AimAssist()
        a.recordView(pose(0.0), 1000, 1)
        val target = a.next!!
        run(a, pose(target.yawDeg - 40.0, target.pitchDeg), 2000, 300)
        assertTrue(a.guide.hint!!.startsWith("TURN RIGHT"))
        run(a, pose(target.yawDeg + 40.0, target.pitchDeg), 3000, 300)
        assertTrue(a.guide.hint!!.startsWith("TURN LEFT"))
    }

    @Test
    fun free_mode_takes_a_view_when_the_overlap_drops() {
        val a = AimAssist()
        a.guided = false
        a.overlapTrigger = 0.65
        a.hfovDeg = 64.0
        a.recordView(pose(0.0), 1000, 1)
        val (r1, t1) = run(a, pose(10.0), 2000, 600)
        assertNull(r1)                                            // 84 % overlap: already scanned
        assertEquals("ALREADY SCANNED", a.guide.title)
        val (r2, _) = run(a, pose(25.0), t1, 600)
        assertEquals("auto", r2)                                  // 61 % <= 65 %
    }

    @Test
    fun the_view_marks_are_ready_for_drawing() {
        val a = AimAssist()
        val v0 = a.version
        a.recordView(pose(0.0), 1000, 1)
        a.recordView(pose(30.0), 2000, 2)
        assertEquals(6, a.viewDirs.size)
        assertTrue(kotlin.math.abs(a.viewDirs[3] - sin(Math.toRadians(30.0))) < 1e-9)
        assertTrue(a.version > v0 && a.viewList().size == 2)
        val room = a.roomFwd()!!
        assertTrue(kotlin.math.abs(room.z + 1.0) < 1e-9)            // the first view's heading
    }

    @Test
    fun on_target_a_blurred_frame_waits() {
        val a = AimAssist()
        a.recordView(pose(0.0), 1000, 1)
        val target = a.next!!
        var t = 2000L
        var r: String? = null
        repeat(30) {
            t += 33
            r = r ?: a.update(pose(target.yawDeg, target.pitchDeg), t, true, true, sharp = false)
        }
        assertNull(r)
        assertEquals("HOLD STILL", a.guide.title)
        assertEquals("steady", a.guide.status)
        repeat(30) {
            t += 33
            r = r ?: a.update(pose(target.yawDeg, target.pitchDeg), t, true, true, sharp = true)
        }
        assertEquals("aim", r)
    }

    @Test
    fun the_words_are_the_pcs() {
        val a = AimAssist()
        a.update(pose(0.0), 1000, false, true)
        assertEquals("READY TO SCAN", a.guide.title)
        a.update(pose(0.0), 1033, true, true)
        assertEquals("POINT AT YOUR SUBJECT", a.guide.title)
        a.update(null, 1066, true, false, lostText = "Point the scanner at a place with more detail")
        assertEquals("TRACKING LOST", a.guide.title)
        assertEquals("Point the scanner at a place with more detail", a.guide.sub)
        a.recordView(pose(0.0), 1100, 1)
        a.update(pose(0.0), 1133, false, true)
        assertEquals("SCAN PAUSED", a.guide.title)
        a.update(pose(-30.0, 20.0), 1166, true, true)
        assertTrue(a.guide.title.contains("  ·  ") || a.guide.title.startsWith("TURN") || a.guide.title.startsWith("TILT"))
        assertTrue(a.guide.sub.startsWith("Put the crosshair on the pink target"))
    }

    @Test
    fun rescan_forgets_everything() {
        val a = AimAssist()
        a.recordView(pose(0.0), 1000, 1)
        a.recordView(pose(30.0), 2000, 2)
        val v = a.version
        a.reset()
        assertTrue(a.views.isEmpty() && a.targets.isEmpty() && a.viewDirs.isEmpty() && a.version > v)
        assertNull(a.roomFwd())
    }

    // ------------------------------------------------------------ closer / farther (1.1.9)
    private val tw = 320
    private val th = 180

    private fun zoom(s: Double): DoubleArray {
        val cx = (tw - 1) / 2.0
        val cy = (th - 1) / 2.0
        return doubleArrayOf(s, 0.0, cx * (1 - s), 0.0, s, cy * (1 - s), 0.0, 0.0, 1.0)
    }

    private fun turn(yawDeg: Double, pitchDeg: Double = 0.0): DoubleArray {
        val f = (tw / 2.0) / kotlin.math.tan(Math.toRadians(32.0))
        val m = Rot.exp(doubleArrayOf(Math.toRadians(pitchDeg), Math.toRadians(yawDeg), 0.0))
        return Homog.ofRotation(m, f, tw, th)!!
    }

    private fun tracks(vararg items: Pair<Int, DoubleArray>) = VisualTracker.Tracks(1L, tw, th,
        items.map { VisualTracker.Track(it.first, it.second, true) }, Rot.identity(), DoubleArray(3))

    @Test
    fun closeness_reads_walking_closer_and_back_but_not_turning() {
        assertEquals(kotlin.math.ln(1.5), Closeness.of(tracks(1 to zoom(1.5)), 64.0)!!.lnScale, 1e-6)
        assertEquals(kotlin.math.ln(0.6), Closeness.of(tracks(1 to zoom(0.6)), 64.0)!!.lnScale, 1e-6)
        // a turn alone stretches the picture toward its sides: not taken for a step
        for (yaw in listOf(-22.0, -10.0, 10.0, 22.0)) {
            val c = Closeness.of(tracks(1 to turn(yaw, 6.0)), 64.0)!!
            assertEquals("turned $yaw", 0.0, c.lnScale, 0.01)
        }
        // turned and walked closer
        assertEquals(kotlin.math.ln(1.5), Closeness.of(tracks(1 to Homog.mul(zoom(1.5), turn(15.0))), 64.0)!!.lnScale, 0.01)
        // of several parts, the one scanned from the most similar distance
        val c = Closeness.of(tracks(1 to zoom(2.0), 2 to zoom(1.2), 3 to zoom(0.5)), 64.0)!!
        assertEquals(2, c.id)
        assertEquals(kotlin.math.ln(1.2), c.lnScale, 1e-6)
        assertTrue(c.ids.contentEquals(intArrayOf(1, 2, 3)))
        // a part off to the side covers nothing in the middle: nothing known
        assertTrue(Closeness.of(tracks(1 to turn(45.0)), 64.0)!!.lnScale.isNaN())
        assertNull(Closeness.of(null, 64.0))
    }

    @Test
    fun walking_closer_to_what_was_scanned_adds_a_view_in_both_modes() {
        for (guided in listOf(false, true)) {
            val a = AimAssist()
            a.guided = guided
            a.recordView(pose(0.0), 1000, 1)
            var t = 1500L
            // a little closer: nothing yet
            repeat(20) {
                t += 33
                assertNull(a.update(pose(0.0), t, true, true, near = Closeness(kotlin.math.ln(1.25), 1, intArrayOf(1))))
            }
            // clearly closer: after a few steady frames, a view
            var got: String? = null
            var n = 0
            while (got == null && n < 20) {
                t += 33
                n++
                got = a.update(pose(0.0), t, true, true, near = Closeness(kotlin.math.ln(1.5), 1, intArrayOf(1)))
            }
            assertEquals("closer", got)
            assertEquals(AimAssist.ZOOM_FRAMES, n)
            assertTrue(a.guide.title.startsWith("CLOSER"))
            a.recordView(pose(0.0), t, 2)
            // the new view is not found in the picture yet: no second one for the same step
            repeat(10) {
                t += 33
                assertNull(a.update(pose(0.0), t, true, true, near = Closeness(kotlin.math.ln(1.5), 1, intArrayOf(1))))
            }
            // found (at its own distance): nothing more to add here
            repeat(10) {
                t += 33
                assertNull(a.update(pose(0.0), t, true, true, near = Closeness(0.01, 2, intArrayOf(1, 2))))
            }
            // stepped back past the first one: the wider shape
            got = null
            n = 0
            while (got == null && n < 20) {
                t += 33
                n++
                got = a.update(pose(0.0), t, true, true, near = Closeness(kotlin.math.ln(0.65), 1, intArrayOf(1, 2)))
            }
            assertEquals("wider", got)
            assertEquals(2, a.distanceViews)
        }
    }

    @Test
    fun no_distance_view_while_turning_fast_or_blurred() {
        val a = AimAssist()
        a.guided = false
        a.recordView(pose(0.0), 1000, 1)
        var t = 1500L
        var yaw = 0.0
        repeat(30) {
            t += 33
            yaw += 2.5                                           // 75 degrees a second
            assertNull(a.update(pose(yaw), t, true, true, near = Closeness(kotlin.math.ln(1.6), 1, intArrayOf(1))))
        }
        val b = AimAssist()
        b.recordView(pose(0.0), 1000, 1)
        t = 1500L
        repeat(30) {
            t += 33
            assertNull(b.update(pose(0.0), t, true, true, sharp = false, near = Closeness(kotlin.math.ln(1.6), 1, intArrayOf(1))))
        }
        assertEquals("TOO BLURRY", b.guide.title)
    }
}
