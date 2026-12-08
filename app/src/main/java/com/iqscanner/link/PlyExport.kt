package com.iqscanner.link

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A scan's 3D model as a PLY file (1.1.9.3: "Export PLY" in Scans and in the 3D viewer),
 * from the phone's copy of it (IQPC, PointCloud):
 *
 *     binary_little_endian 1.0, one vertex per point: float x, y, z, uchar red, green, blue
 *
 * The coordinates as IQScanner's engine gives them (the PC's own PLY files): x right,
 * y down, z ahead of the scan's first segment.  MeshLab, CloudCompare, Blender and the
 * PC's IQScanner open it.  The phone's copy holds up to 700,000 points of the model.
 */
object PlyExport {
    private const val HEAD = 28
    private const val CHUNK = 65536             // points written at a time

    /** The number of points of an IQPC copy (it throws when it is not one or is cut short). */
    fun count(iqpc: ByteArray): Int {
        if (iqpc.size < HEAD || iqpc[0] != 'I'.code.toByte() || iqpc[1] != 'Q'.code.toByte() ||
            iqpc[2] != 'P'.code.toByte() || iqpc[3] != 'C'.code.toByte()) {
            throw IllegalArgumentException("not a 3D scan of IQScanner")
        }
        val n = ByteBuffer.wrap(iqpc, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (n < 0 || HEAD.toLong() + n.toLong() * 15L > iqpc.size) throw IllegalArgumentException("the 3D scan is cut short")
        return n
    }

    fun header(n: Int, comment: String): String = buildString {
        append("ply\n")
        append("format binary_little_endian 1.0\n")
        for (line in comment.lines()) if (line.isNotBlank()) append("comment ").append(line.trim()).append('\n')
        append("element vertex ").append(n).append('\n')
        append("property float x\nproperty float y\nproperty float z\n")
        append("property uchar red\nproperty uchar green\nproperty uchar blue\n")
        append("end_header\n")
    }

    /** Writes the PLY of `iqpc` to `out` (not closed); returns the number of points. */
    fun write(iqpc: ByteArray, out: OutputStream, comment: String = "IQScanner Link"): Int {
        val n = count(iqpc)
        out.write(header(n, comment).toByteArray(Charsets.US_ASCII))
        val pos = HEAD
        val col = HEAD + n * 12
        val buf = ByteBuffer.allocate(CHUNK * 15).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < n) {
            val m = minOf(CHUNK, n - i)
            buf.clear()
            for (k in 0 until m) {
                buf.put(iqpc, pos + (i + k) * 12, 12)      // x y z: little-endian floats already
                buf.put(iqpc, col + (i + k) * 3, 3)        // r g b
            }
            out.write(buf.array(), 0, m * 15)
            i += m
        }
        out.flush()
        return n
    }

    /** A file name for the scan ("Scan 8 Dec 14-05.ply"): only letters, digits, spaces and . _ -. */
    fun fileName(scanName: String): String {
        val clean = scanName.map { c -> if (c.isLetterOrDigit() || c == ' ' || c == '.' || c == '_' || c == '-') c else '-' }
            .joinToString("").replace(Regex("-{2,}"), "-").trim(' ', '-', '.')
        return (clean.ifEmpty { "IQScanner scan" }) + ".ply"
    }
}
