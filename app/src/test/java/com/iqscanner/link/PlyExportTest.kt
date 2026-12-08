package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlyExportTest {
    /** An IQPC copy as cloud/phone_api.py pack_cloud makes it. */
    private fun iqpc(xyz: List<FloatArray>, rgb: List<IntArray>): ByteArray {
        val n = xyz.size
        val b = ByteBuffer.allocate(28 + n * 15).order(ByteOrder.LITTLE_ENDIAN)
        b.put("IQPC".toByteArray())
        b.putInt(1).putInt(n).putFloat(0f).putFloat(0f).putFloat(0f).putFloat(1f)
        for (p in xyz) { b.putFloat(p[0]); b.putFloat(p[1]); b.putFloat(p[2]) }
        for (c in rgb) { b.put(c[0].toByte()); b.put(c[1].toByte()); b.put(c[2].toByte()) }
        return b.array()
    }

    @Test
    fun binaryPlyWithTheSamePoints() {
        val n = 70_000                                   // more than one chunk
        val xyz = List(n) { floatArrayOf(it * 0.001f, -it * 0.002f, 1f + it * 1e-4f) }
        val rgb = List(n) { intArrayOf(it % 256, 255 - it % 256, 7) }
        val out = ByteArrayOutputStream()
        assertEquals(n, PlyExport.write(iqpc(xyz, rgb), out, "IQScanner Link\nScan 8 Dec"))
        val bytes = out.toByteArray()
        val text = String(bytes, Charsets.US_ASCII)
        val end = text.indexOf("end_header\n") + "end_header\n".length
        val head = text.substring(0, end)
        assertTrue(head.startsWith("ply\nformat binary_little_endian 1.0\n"))
        assertTrue(head.contains("comment Scan 8 Dec\n"))
        assertTrue(head.contains("element vertex $n\n"))
        assertEquals(end + n * 15, bytes.size)
        val b = ByteBuffer.wrap(bytes, end, n * 15).order(ByteOrder.LITTLE_ENDIAN)
        for (i in listOf(0, 1, 65535, 65536, n - 1)) {
            b.position(end + i * 15)
            assertEquals(xyz[i][0], b.float, 0f)
            assertEquals(xyz[i][1], b.float, 0f)
            assertEquals(xyz[i][2], b.float, 0f)
            assertEquals(rgb[i][0], b.get().toInt() and 255)
            assertEquals(rgb[i][1], b.get().toInt() and 255)
            assertEquals(rgb[i][2], b.get().toInt() and 255)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun aCutShortCopyIsRefused() {
        val ok = iqpc(List(10) { floatArrayOf(0f, 0f, 0f) }, List(10) { intArrayOf(1, 2, 3) })
        PlyExport.write(ok.copyOf(ok.size - 5), ByteArrayOutputStream())
    }

    @Test
    fun fileNames() {
        assertEquals("Scan 8 Dec 14-05.ply", PlyExport.fileName("Scan 8 Dec 14:05"))
        assertEquals("IQScanner scan.ply", PlyExport.fileName("::"))
        assertEquals("Living room.ply", PlyExport.fileName("Living room"))
    }
}
