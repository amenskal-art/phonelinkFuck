package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The mode the scanner opens at, from its own list (1.1.9.3: the list is there at the first opening). */
class PickTest {
    private fun mj(w: Int, h: Int, vararg fps: Int) = Mode(Pick.MJPEG, w, h, fps.max(), fps.toList())
    private fun yuv(w: Int, h: Int, vararg fps: Int) = Mode(Pick.UNCOMPRESSED, w, h, fps.max(), fps.toList())

    /** A scanner like the one in the field: 4K, 1440p, 1080p and 720p in MJPEG, and YUYV modes too. */
    private val scanner = listOf(
        mj(3840, 2160, 30, 15), mj(2560, 1440, 30), mj(1920, 1080, 30, 15), mj(1280, 720, 30), mj(640, 480, 30),
        yuv(3840, 2160, 30, 5), yuv(1920, 1080, 30, 5), yuv(1280, 720, 10), yuv(640, 480, 30),
        mj(4000, 3000, 15))

    @Test
    fun theChosenHeightNotTheLargestMode() {
        val p = Pick.of(scanner, 1080)
        assertEquals(1920, p.best!!.width)
        assertEquals(1080, p.best!!.height)
        assertEquals(Pick.MJPEG, p.best!!.type)
        assertEquals(30, p.best!!.fps)
        assertEquals(listOf(720, 1080, 1440, 2160), p.lines)
    }

    @Test
    fun fourKWhenChosen() {
        val p = Pick.of(scanner, 2160)
        assertEquals(3840, p.best!!.width)
        assertEquals(Pick.MJPEG, p.best!!.type)
    }

    @Test
    fun uncompressedOnlyAtARateUsb2Carries() {
        // 4K YUYV at 30 (or even 5) is far beyond USB 2: never picked; 1080p YUYV only at 5
        assertNull(Pick.fit(yuv(3840, 2160, 30, 5)))
        assertEquals(5, Pick.fit(yuv(1920, 1080, 30, 5))!!.fps)
        // a scanner with uncompressed modes only: the largest that fits, at its rate
        val p = Pick.of(listOf(yuv(3840, 2160, 30, 5), yuv(1920, 1080, 30, 5), yuv(1280, 720, 10)), 2160)
        assertEquals(1080, p.best!!.height)
        assertEquals(5, p.best!!.fps)
    }

    @Test
    fun nothingUnderTheCapTakesTheSmallestNotTheLargest() {
        val p = Pick.of(listOf(mj(3840, 2160, 30), mj(1920, 1080, 30)), 720)
        assertEquals(1080, p.best!!.height)
    }

    @Test
    fun stepsDownOneAtATime() {
        assertEquals(1440, Pick.lower(scanner, 2160))
        assertEquals(1080, Pick.lower(scanner, 1440))
        assertEquals(720, Pick.lower(scanner, 1080))
        assertNull(Pick.lower(listOf(mj(1280, 720, 30)), 720))
        assertEquals("4K", Pick.label(2160))
        assertEquals("1080p", Pick.label(1080))
    }

    @Test
    fun slowModesOnlyWhenNothingFaster() {
        // 1440p at 5 only, 1080p at 30: 1440p is not offered as smooth, 1080p is picked
        val p = Pick.of(listOf(mj(2560, 1440, 5), mj(1920, 1080, 30)), 2160)
        assertEquals(1080, p.best!!.height)
        assertEquals(listOf(1080), p.lines)
    }
}
