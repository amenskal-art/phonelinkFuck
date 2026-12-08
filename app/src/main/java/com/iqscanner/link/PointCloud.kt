package com.iqscanner.link

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * A 3D scan's point cloud for the phone's viewer, read from IQPC (made on the PC or in
 * the cloud: cloud/phone_api.py pack_cloud):
 *
 *     "IQPC", u32 version, u32 n, f32 centre x y z, f32 radius, n x f32 x y z, n x u8 r g b
 *
 * (little-endian; x right, y down, z ahead of the scan's first view).  Here: centred,
 * y up and z towards the viewer, ready for OpenGL.
 */
class PointCloud(val count: Int, val positions: FloatBuffer, val colors: ByteBuffer, val radius: Float) {

    companion object {
        private const val HEAD = 28

        fun parse(data: ByteArray): PointCloud {
            if (data.size < HEAD || data[0] != 'I'.code.toByte() || data[1] != 'Q'.code.toByte() ||
                data[2] != 'P'.code.toByte() || data[3] != 'C'.code.toByte()) {
                throw IllegalArgumentException("not a 3D scan of IQScanner")
            }
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            b.position(4)
            b.int                                       // version
            val n = b.int
            val cx = b.float
            val cy = b.float
            val cz = b.float
            val r = b.float
            if (n < 0 || HEAD.toLong() + n.toLong() * 15L > data.size) throw IllegalArgumentException("the 3D scan is cut short")
            val pos = ByteBuffer.allocateDirect(n * 12).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until n) {
                val x = b.float
                val y = b.float
                val z = b.float
                pos.put(x - cx)
                pos.put(-(y - cy))                     // y down -> up
                pos.put(-(z - cz))                     // ahead -> into the screen
            }
            pos.flip()
            val col = ByteBuffer.allocateDirect(n * 3).order(ByteOrder.nativeOrder())
            col.put(data, HEAD + n * 12, n * 3)
            col.flip()
            return PointCloud(n, pos, col, if (r > 1e-6f && r.isFinite()) r else 1f)
        }
    }
}
