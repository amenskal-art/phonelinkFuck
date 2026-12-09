package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 1.1.9.4: what the USB library hands over with each frame (UVCPreview.h: the info after the
 * pixels), the live picture's size the library makes, and the share of fresh rows on its way
 * through FrameHub to the tracking.
 */
class FrameInfoTest {

    /** A frame as the library hands it over: w x h RGBX, then 16 little-endian ints. */
    private fun frame(w: Int, h: Int, flags: Int, fresh: Int, counts: IntArray = IntArray(6), magic: Int = FrameInfo.MAGIC): ByteBuffer {
        val b = ByteBuffer.allocateDirect(w * h * 4 + FrameInfo.BYTES)
        val info = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        info.position(w * h * 4)
        info.putInt(magic).putInt(1).putInt(w).putInt(h).putInt(flags).putInt(fresh).putInt(4321)
        for (c in counts) info.putInt(c)
        info.putInt(777)                                    // the decoder's thread
        return b
    }

    @Test
    fun readsTheLivePicturesInfo() {
        val i = FrameInfo.read(frame(960, 540, FrameInfo.PARTIAL, 270, intArrayOf(100, 40, 55, 38, 2, 1)))
        assertNotNull(i)
        i!!
        assertEquals(960, i.width)
        assertEquals(540, i.height)
        assertFalse(i.full)
        assertFalse(i.whole)
        assertEquals(0.5f, i.fresh, 1e-6f)
        assertEquals(4321, i.decodeUs)
        assertEquals(100, i.framesIn)
        assertEquals(40, i.damaged)
        assertEquals(55, i.packetsLost)
        assertEquals(38, i.partial)
        assertEquals(2, i.failed)
        assertEquals(1, i.skipped)
        assertEquals(777, i.decoderTid)
    }

    @Test
    fun readsAFullFrame() {
        val i = FrameInfo.read(frame(1920, 1080, FrameInfo.FULL or FrameInfo.WHOLE, 1080))!!
        assertTrue(i.full)
        assertTrue(i.whole)
        assertEquals(1f, i.fresh, 0f)
    }

    @Test
    fun noInfoNoGuess() {
        // an uncompressed frame: pixels to the end (no magic)
        assertNull(FrameInfo.read(ByteBuffer.allocateDirect(640 * 480 * 4)))
        assertNull(FrameInfo.read(frame(640, 480, FrameInfo.WHOLE, 480, magic = 0x12345678)))
        assertNull(FrameInfo.read(ByteBuffer.allocateDirect(10)))
        // a size the buffer can't hold
        val b = frame(64, 32, FrameInfo.WHOLE, 32)
        b.duplicate().order(ByteOrder.LITTLE_ENDIAN).putInt(64 * 32 * 4 + 8, 5000)
        assertNull(FrameInfo.read(b))
    }

    @Test
    fun liveSizeAsTheLibraryMakesIt() {
        // UVCPreview.cpp live_denom: the JPEG decoder's own 1/2, 1/4, 1/8 to at most 1280 wide
        assertEquals(1, Pixels.liveDenom(640))
        assertEquals(1, Pixels.liveDenom(1280))
        assertEquals(2, Pixels.liveDenom(1920))
        assertEquals(2, Pixels.liveDenom(2560))
        assertEquals(4, Pixels.liveDenom(3840))
        assertEquals(4, Pixels.liveDenom(4096))
        assertEquals(8, Pixels.liveDenom(7680))
        // a full frame made small the same way keeps the live picture's size
        for (w in listOf(1280, 1920, 2560, 3840)) assertTrue(w / Pixels.liveDenom(w) <= Pixels.LIVE_MAX_W)
    }

    @Test
    fun freshShareReachesTheTracking() {
        val hub = FrameHub()
        val argb = IntArray(8 * 4)
        val gray = ByteArray(2 * 1)
        hub.publish(argb, 8, 4, gray, 2, 1, 123L, 0.25f)
        val both = hub.newerBoth(0L, null, null, 10)!!
        assertEquals(0.25f, both.fresh, 0f)
        val small = hub.newerSmall(0L, null, 10)!!
        assertEquals(0.25f, small.fresh, 0f)
        hub.publish(IntArray(8 * 4), 8, 4, ByteArray(2), 2, 1, 124L)
        assertEquals(1f, hub.newerBoth(both.seq, null, null, 10)!!.fresh, 0f)
    }

    @Test
    fun aFullFrameIsAskedForUntilItComes() {
        val hub = FrameHub()
        var asked = 0
        hub.askFull = { asked++ }
        val t = Thread {
            Thread.sleep(700)
            val src = ByteBuffer.allocateDirect(4 * 2 * 4)
            hub.putFull(src, 4, 2)
        }
        t.start()
        val f = hub.takeFull(2000)
        t.join()
        assertNotNull(f)
        assertEquals(4, f!!.w)
        assertTrue("asked again while waiting ($asked)", asked >= 2)
        assertFalse(hub.fullWanted)
    }

    @Test
    fun healthText() {
        val h = StreamHealth(29.6f, 0.41f, 0.38f, 0.03f, 0f, 3.15f, 6.2f)
        assertEquals(0.41f, h.notWhole, 1e-6f)
        val t = h.text()
        assertTrue(t, t.contains("30 frames a second") && t.contains("41% lost data") &&
            (t.contains("3.1 packets") || t.contains("3.2 packets")) && t.contains("38% shown in part"))
    }
}
