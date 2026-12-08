package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The grid's geometry: the room from the PC (its true vertical, walls and floor), the
 * lines drawn on it, the views' dots and the soft border of the scanned areas.
 */
class HudGeometryTest {
    private fun pose(r: DoubleArray) = Rot.pose(r)

    /** The PC's room for a scan whose first view looked `deg` down (taken as level by the phone):
     *  in the phone's world the true up tips back, away from that view's forward (-Z). */
    private fun tipped(deg: Double): RoomShape {
        val a = Math.toRadians(deg)
        val up = V3(0.0, cos(a), sin(a))
        val e1 = V3(1.0, 0.0, 0.0)
        val e3 = e1.cross(up)
        return RoomShape.fromPc(doubleArrayOf(e1.x, e1.y, e1.z, up.x, up.y, up.z, e3.x, e3.y, e3.z),
            doubleArrayOf(2.61, 2.61, 3.21, 2.61), 0.99, 1.29, 1, 1)!!
    }

    @Test
    fun the_pcs_room_is_checked_before_it_is_used() {
        val ok = tipped(20.0)
        assertTrue(ok.fromPc)
        assertEquals(3.21, ok.zPos, 1e-9)
        // not a set of axes / wrong sizes / not numbers: no room (the default box stays)
        assertNull(RoomShape.fromPc(DoubleArray(9) { 0.5 }, doubleArrayOf(2.0, 2.0, 2.0, 2.0), 1.0, 1.3, 1, 1))
        assertNull(RoomShape.fromPc(DoubleArray(8), doubleArrayOf(2.0, 2.0, 2.0, 2.0), 1.0, 1.3, 1, 1))
        val ax = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        assertNull(RoomShape.fromPc(ax, doubleArrayOf(2.0, Double.NaN, 2.0, 2.0), 1.0, 1.3, 1, 1))
        // distances are kept sensible
        val far = RoomShape.fromPc(ax, doubleArrayOf(99.0, 0.01, 2.0, 2.0), 1.0, 1.3, 1, 1)!!
        assertEquals(8.0, far.xPos, 1e-9)
        assertEquals(0.3, far.xNeg, 1e-9)
        // depth: straight down is the floor, straight ahead the wall
        val box = RoomShape.default(V3(0.0, 0.0, -1.0))
        assertEquals(RoomGrid.CAM_H, box.depth(0.0, -1.0, 0.0), 1e-9)
        assertEquals(RoomGrid.WALL, box.depth(0.0, 0.0, -1.0), 1e-9)
        assertEquals(RoomGrid.CEIL_H, box.depth(0.0, 1.0, 0.0), 1e-9)
    }

    @Test
    fun a_scan_started_looking_down_shows_the_floor_low_on_the_screen() {
        // the scanner looked 25 degrees down at the first view; the phone took it as level.
        // With the PC's room the floor is below the middle of the screen, ahead the wall.
        val cam = HudCamera()
        cam.setup(pose(Rot.START), 64.0, 1920, 1080, 1600, 900)
        val grid = RoomGrid()
        grid.build(cam, tipped(25.0), 1600, 900)
        var nearLow = 0
        var nearHigh = 0
        for (b in 0 until RoomGrid.BUCKETS) {
            val segs = grid.segs[b]
            for (i in 0 until grid.counts[b] / 4) {
                val y = (segs[i * 4 + 1] + segs[i * 4 + 3]) / 2f
                if (b <= 3) { if (y > 450f) nearLow++ else nearHigh++ }      // near: yellow-ish
            }
        }
        assertTrue("the near floor is in the lower half ($nearLow low, $nearHigh high)", nearLow > 50 && nearLow > 4 * nearHigh)
        // with the default box (level) the same view sees the wall only: nothing near
        val level = RoomGrid()
        level.build(cam, RoomShape.default(V3(0.0, 0.0, -1.0)), 1600, 900)
        var levelNear = 0
        for (b in 0..3) levelNear += level.counts[b]
        assertEquals(0, levelNear)
    }

    @Test
    fun lines_lie_on_whole_cells_of_the_room() {
        val cam = HudCamera()
        cam.setup(pose(Rot.START), 64.0, 1920, 1080, 1600, 900)
        val grid = RoomGrid()
        grid.build(cam, RoomShape.default(V3(0.0, 0.0, -1.0)), 1600, 900)
        var n = 0
        for (b in 0 until RoomGrid.BUCKETS) n += grid.counts[b] / 4
        assertTrue("lines drawn: $n", n > 200)
    }

    @Test
    fun dots_point_where_they_are_in_their_view() {
        val p = pose(Rot.START)
        val uv = intArrayOf(5000, 5000, 0, 0, 10000, 5000, 9000, 9000)
        val d = ViewDots.of(7, p, uv, 64.0, 16.0 / 9.0)
        assertEquals(4, d.count)
        // the middle is the view's forward (-Z at the start)
        assertEquals(0.0, d.dirs[0], 1e-9)
        assertEquals(0.0, d.dirs[1], 1e-9)
        assertEquals(-1.0, d.dirs[2], 1e-9)
        // the top-left corner: left (-x), up (+y)
        assertTrue(d.dirs[3] < 0 && d.dirs[4] > 0)
        // the right edge, level: 32 degrees right of forward
        val ang = Math.toDegrees(kotlin.math.atan2(d.dirs[6], -d.dirs[8]))
        assertEquals(32.0, ang, 0.01)
        for (i in 0 until d.count) {
            val l = sqrt(d.dirs[i * 3] * d.dirs[i * 3] + d.dirs[i * 3 + 1] * d.dirs[i * 3 + 1] + d.dirs[i * 3 + 2] * d.dirs[i * 3 + 2])
            assertEquals(1.0, l, 1e-9)
        }
        // soft border: faint on the edge, full inside
        assertEquals(2, d.level[0].toInt())
        assertEquals(0, d.level[1].toInt())
        assertEquals(0, d.level[2].toInt())
        assertEquals(2, d.level[3].toInt())
        // coloured by the room behind: the middle is the wall 2.6 away (far end of the colours)
        d.colour(RoomShape.default(V3(0.0, 0.0, -1.0)))
        assertEquals(RoomGrid.bucketOf(RoomGrid.WALL), d.bucket[0].toInt())
    }

    @Test
    fun the_soft_border_lies_inside_the_view() {
        val p = pose(Rot.START)
        val full = Coverage.outline(p, 64.0, 16.0 / 9.0, 1.0)
        val inner = Coverage.outline(p, 64.0, 16.0 / 9.0, 1.0, ViewDots.EDGE)
        assertEquals(full.size, inner.size)
        // the top-left corner moves in (toward the middle) by the border's share
        val fx = full[0] / -full[2]
        val ix = inner[0] / -inner[2]
        assertEquals(fx * (1 - 2 * ViewDots.EDGE), ix, 1e-9)
        // a view still sweeping in: nothing of the inner outline before the sweep reaches it
        assertEquals(0, Coverage.outline(p, 64.0, 16.0 / 9.0, 0.03, ViewDots.EDGE).size)
        assertNotNull(Coverage.outline(p, 64.0, 16.0 / 9.0, 0.5, ViewDots.EDGE))
        assertTrue(abs(full[1]) > 0)
    }

    /** Turned `yaw` right and `pitch` up from the start (camera-to-world). */
    private fun turned(yaw: Double, pitch: Double): DoubleArray {
        val y = Math.toRadians(-yaw)
        val p = Math.toRadians(pitch)
        val ry = doubleArrayOf(cos(y), 0.0, sin(y), 0.0, 1.0, 0.0, -sin(y), 0.0, cos(y))
        val rx = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(p), -sin(p), 0.0, sin(p), cos(p))
        return Rot.mul(Rot.mul(ry, rx), Rot.START)
    }

    @Test
    fun a_views_place_reaches_the_screen_where_the_live_view_shows_it() {
        // a view taken 8 degrees left and 5 down of where the scanner points now: the tracker's
        // homography for that (its small pixels), through the frame and the live view's crop,
        // must put a point of the view exactly where the screen shows that direction
        val rk = turned(-8.0, -5.0)
        val rn = turned(0.0, 0.0)
        val w = 320
        val h = 180
        val fw = 1920
        val fh = 1080
        val vw = 2400
        val vh = 1080                                   // a wide phone: the picture is cropped top and bottom
        val ft = (w / 2.0) / kotlin.math.tan(Math.toRadians(32.0))
        val track = Homog.ofRotation(Rot.mul(Rot.t(rn), rk), ft, w, h)!!
        val inView = HudCamera().also { it.setup(pose(rk), 64.0, fw, fh, fw, fh) }
        val onScreen = HudCamera().also { it.setup(pose(rn), 64.0, fw, fh, vw, vh) }
        val m = ViewWarp.screen(track, null, fw, fh, w, h, onScreen.scale, onScreen.ox, onScreen.oy)!!
        val a = FloatArray(2)
        val b = FloatArray(2)
        val q = DoubleArray(2)
        for (d in listOf(V3(0.1, -0.05, -1.0), V3(-0.3, 0.1, -1.0), V3(0.05, -0.25, -1.0))) {
            assertTrue(inView.project(d.x, d.y, d.z, a, 0))
            assertTrue(onScreen.project(d.x, d.y, d.z, b, 0))
            assertTrue(Homog.map(m, a[0].toDouble(), a[1].toDouble(), q))
            assertEquals(b[0].toDouble(), q[0], 0.01)
            assertEquals(b[1].toDouble(), q[1], 0.01)
        }
    }

    @Test
    fun a_turning_scanners_picture_is_moved_on_to_the_moment_of_drawing() {
        val r = turned(20.0, 10.0)
        val omega = doubleArrayOf(0.2, 1.4, -0.1)                   // rad/s, world
        val lead = 0.05
        val r2 = Rot.mul(Rot.exp(doubleArrayOf(omega[0] * lead, omega[1] * lead, omega[2] * lead)), r)
        val ahead = ViewWarp.ahead(r, omega, lead, 64.0, 320, 180)!!
        val ft = 160.0 / kotlin.math.tan(Math.toRadians(32.0))
        fun px(rot: DoubleArray, d: V3): DoubleArray {
            val bx = rot[0] * d.x + rot[3] * d.y + rot[6] * d.z
            val by = rot[1] * d.x + rot[4] * d.y + rot[7] * d.z
            val bz = rot[2] * d.x + rot[5] * d.y + rot[8] * d.z
            return doubleArrayOf(ft * bx / bz + 159.5, ft * by / bz + 89.5)
        }
        val d = V3(r[2] + 0.05, r[5] - 0.03, r[8]).unit()             // near the middle of the picture
        val p = px(r, d)
        val p2 = px(r2, d)
        val q = DoubleArray(2)
        assertTrue(Homog.map(ahead, p[0], p[1], q))
        assertEquals(p2[0], q[0], 1e-6)
        assertEquals(p2[1], q[1], 1e-6)
        assertNull(ViewWarp.ahead(r, omega, 0.0, 64.0, 320, 180))
    }

    @Test
    fun a_views_grid_lies_inside_its_own_picture() {
        val p = pose(turned(10.0, -20.0))
        val mesh = ViewMesh.build(4, p, RoomShape.default(V3(0.0, 0.0, -1.0)), 64.0, 1920, 1080)
        assertTrue(mesh.segmentCount() > 100)
        for (b in 0 until RoomGrid.BUCKETS) {
            val s = mesh.segs[b]
            for (i in 0 until mesh.counts[b] step 2) {
                assertTrue(s[i] in -0.01f..1920.01f && s[i + 1] in -0.01f..1080.01f)
            }
        }
        // cutting: a segment across the picture is cut at its edges, one outside is dropped
        val s = floatArrayOf(-100f, 50f, 2100f, 50f)
        assertTrue(ViewMesh.clip(s, 1920f, 1080f))
        assertEquals(0f, s[0], 1e-3f)
        assertEquals(1920f, s[2], 1e-3f)
        assertTrue(!ViewMesh.clip(floatArrayOf(-50f, -10f, -5f, -60f), 1920f, 1080f))
    }

    @Test
    fun a_drawn_view_holds_still_and_follows_real_moves() {
        val st = Steady(1.0)
        val m0 = doubleArrayOf(1.2, 0.0, 30.0, 0.0, 1.2, 10.0, 0.0, 0.0, 1.0)
        fun shifted(dx: Double) = doubleArrayOf(1.2, 0.0, 30.0 + dx, 0.0, 1.2, 10.0, 0.0, 0.0, 1.0)
        val q = DoubleArray(2)
        st.apply(1, m0, 1920, 1080, 0.0)
        Homog.map(st.apply(1, shifted(0.4), 1920, 1080, 0.03), 100.0, 100.0, q)
        assertEquals(150.0, q[0], 1e-6)                             // a wobble: held still
        Homog.map(st.apply(1, shifted(10.0), 1920, 1080, 0.06), 100.0, 100.0, q)
        assertEquals(159.0, q[0], 1e-6)                             // a move: followed (less the dead band)
        Homog.map(st.apply(1, shifted(40.0), 1920, 1080, 1.0), 100.0, 100.0, q)
        assertEquals(190.0, q[0], 1e-6)                             // seen again later: where it is now
    }

    // ------------------------------------------------------------ the grid as a picture (1.1.7)
    private fun alphaAt(px: IntArray, w: Int, x: Int, y: Int) = (px[y * w + x] ushr 24) and 0xFF

    @Test
    fun a_views_grid_picture_has_lines_on_whole_cells_and_a_soft_border() {
        val w = 960
        val h = 540
        val px = IntArray(w * h)
        val room = RoomShape.default(V3(0.0, 0.0, -1.0))
        GridPainter(w, h).paint(pose(Rot.START), room, 64.0, null, null, px)
        // looking level at the wall 2.6 away: along the middle row, bright lines with darker gaps
        // between them, at about one cell (6 % of the scanner's height) apart
        val f = (w / 2.0) / kotlin.math.tan(Math.toRadians(32.0))
        val cellPx = GridPainter.SPACING / RoomGrid.WALL * f           // a cell on the wall, in pixels
        val row = IntArray(w) { alphaAt(px, w, it, h / 2 + 7) }
        var peaks = 0
        for (x in w / 4 until 3 * w / 4) if (row[x] > 100 && row[x] >= row[x - 1] && row[x] > row[x + 1]) peaks++
        val expect = (w / 2) / cellPx
        assertTrue("$peaks lines across half the picture (about $expect expected)", abs(peaks - expect) <= 3)
        assertTrue("gaps between the lines", row.slice(w / 4 until 3 * w / 4).count { it < 90 } > w / 8)
        // the soft border: nothing on the picture's edge
        for (y in 0 until h) assertEquals(0, alphaAt(px, w, 0, y))
        for (x in 0 until w) assertEquals(0, alphaAt(px, w, x, h - 1))
    }

    @Test
    fun the_floor_meets_the_wall_where_the_room_says() {
        // looking 25 degrees down at the default box: the floor meets the far wall where the ray to the
        // foot of the wall is (scanner height 1 above the floor, wall 2.6 ahead): atan(1 / 2.6) down
        val w = 640
        val h = 360
        val px = IntArray(w * h)
        val r = Rot.mul(Rot.exp(doubleArrayOf(Math.toRadians(-25.0), 0.0, 0.0)), Rot.START)
        GridPainter(w, h).paint(Rot.pose(r), RoomShape.default(V3(0.0, 0.0, -1.0)), 64.0, null, null, px)
        val f = (w / 2.0) / kotlin.math.tan(Math.toRadians(32.0))
        val below = Math.toDegrees(kotlin.math.atan(1.0 / RoomGrid.WALL))
        val yJ = h / 2.0 + f * kotlin.math.tan(Math.toRadians(below - 25.0))
        // the colour changes with distance: the wall is all one distance along a level row, the
        // floor gets nearer toward the bottom; the junction is where the tone starts to change
        fun tone(y: Int): Int = px[y * w + w / 2] and 0xFFFFFF
        var lit = 0
        for (y in (yJ - 3).toInt()..(yJ + 3).toInt()) if (alphaAt(px, w, w / 2, y) > 0) lit++
        assertTrue("a line where the floor meets the wall (y ~ ${"%.1f".format(yJ)})", lit > 0)
        assertTrue("near (yellow-ish) at the bottom, far (blue-ish) at the wall",
            (tone(h - 30) shr 16) > (tone((yJ - 40).toInt()) shr 16))
    }

    @Test
    fun the_pcs_gain_dims_the_grid_and_its_dots_show() {
        val w = 320
        val h = 180
        val room = RoomShape.default(V3(0.0, 0.0, -1.0))
        val plain = IntArray(w * h)
        GridPainter(w, h).paint(pose(Rot.START), room, 64.0, null, null, plain)
        val dim = IntArray(w * h)
        val gain = GainMap.of(intArrayOf(2, 1, 95, 35))!!                // the right half: furniture
        GridPainter(w, h).paint(pose(Rot.START), room, 64.0, null, gain, dim)
        fun sum(a: IntArray, x0: Int, x1: Int): Long {
            var t = 0L
            for (y in 20 until h - 20) for (x in x0 until x1) t += alphaAt(a, w, x, y)
            return t
        }
        assertTrue(sum(dim, 20, 100) > 0.85 * sum(plain, 20, 100))
        assertTrue(sum(dim, 220, 300) < 0.6 * sum(plain, 220, 300))
        val dots = ViewDots.of(1, pose(Rot.START), intArrayOf(5000, 5000), 64.0, 16.0 / 9.0)
        val withDot = IntArray(w * h)
        GridPainter(w, h).paint(pose(Rot.START), room, 64.0, dots, null, withDot)
        assertEquals(255, alphaAt(withDot, w, w / 2, h / 2))
        // malformed gain lists are no gain
        assertNull(GainMap.of(intArrayOf(2, 2, 1)))
        assertNull(GainMap.of(intArrayOf(0, 5)))
    }

    @Test
    fun the_pcs_straightened_pose_is_taken_only_near_the_views_own() {
        val own = pose(turned(30.0, -10.0))
        val fixed = Rot.pose(Rot.mul(Rot.exp(doubleArrayOf(0.03, 0.0, 0.04)), turned(30.0, -10.0)))
        val v = doubleArrayOf(fixed.fwd.x, fixed.fwd.y, fixed.fwd.z, fixed.up.x, fixed.up.y, fixed.up.z)
        val got = ViewPoses.levelled(own, v)!!
        assertEquals(0.0, angleDeg(got.fwd, fixed.fwd), 1e-6)
        assertEquals(0.0, angleDeg(got.up, fixed.up), 1e-6)
        assertEquals(0.0, angleDeg(got.right, fixed.right), 1e-6)
        // far from the view's own (another scan's), or not a pose: not taken
        val far = pose(turned(80.0, 0.0))
        assertNull(ViewPoses.levelled(own, doubleArrayOf(far.fwd.x, far.fwd.y, far.fwd.z, far.up.x, far.up.y, far.up.z)))
        assertNull(ViewPoses.levelled(own, doubleArrayOf(0.0, 0.0, 0.0, 0.0, 1.0, 0.0)))
        assertNull(ViewPoses.levelled(own, DoubleArray(5)))
    }
}
