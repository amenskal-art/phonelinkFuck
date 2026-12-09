package com.iqscanner.link

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * The scanner's frames made small, for the live stream to the PC and for the
 * tracking: read straight from the scanner's RGBX frames (R, G, B, X bytes a pixel).
 * Only the views the PC builds from are kept at full size.
 */
object Pixels {
    /** The live stream is at most this wide (1280 x 720 from a 4K scanner). */
    const val LIVE_MAX_W = 1280
    /** The tracking works on frames about this wide. */
    const val TRACK_W = 320

    private val LINEAR = DoubleArray(256) { Math.pow(it / 255.0, 2.2) }

    /**
     * The mean light of the middle of an ARGB picture (its middle 70 %, linear 0..1, every
     * 4th pixel): what 'Lock now' keeps the same (the PC's picture_stats "bright").
     */
    fun centerLight(argb: IntArray, w: Int, h: Int): Double {
        var sum = 0.0
        var n = 0
        val x0 = (w * 0.15).toInt()
        val x1 = (w * 0.85).toInt()
        val y0 = (h * 0.15).toInt()
        val y1 = (h * 0.85).toInt()
        var y = y0
        while (y < y1) {
            var x = x0
            val row = y * w
            while (x < x1) {
                val c = argb[row + x]
                val g = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                sum += LINEAR[g]
                n++
                x += 4
            }
            y += 4
        }
        return if (n > 0) sum / n else 0.0
    }

    /** The whole-number factor bringing width `w` to at most `maxW`. */
    fun factor(w: Int, maxW: Int) = max(1, (w + maxW - 1) / maxW)

    /**
     * 1.1.9.4: the reduction the USB library's JPEG decoder makes the live picture with (1, 2, 4
     * or 8: the ones it does in the decoding itself) for a frame `w` wide: at most LIVE_MAX_W
     * (UVCPreview.cpp live_denom).  A full-size frame is made small by the same, so the live
     * picture keeps its size between the two.
     */
    fun liveDenom(w: Int): Int {
        var d = 1
        while (d < 8 && w / d > LIVE_MAX_W) d *= 2
        return d
    }

    /** The whole-number factor bringing width `w` closest to `want`. */
    fun nearFactor(w: Int, want: Int) = max(1, (w + want / 2) / want)

    /**
     * RGBX w x h -> ARGB (w/f) x (h/f): each pixel the mean of the 2 x 2 pixels in the
     * middle of its f x f block (smooth, and a quarter of the reads of a full average).
     * rowA and rowB are scratch rows of at least w ints.
     */
    fun shrinkRgbx(src: ByteBuffer, w: Int, h: Int, f: Int, dst: IntArray, rowA: IntArray, rowB: IntArray) {
        val ib = src.duplicate().also { it.clear() }.order(ByteOrder.BIG_ENDIAN).asIntBuffer()
        val dw = w / f
        val dh = h / f
        val o0 = if (f >= 2) (f - 2) / 2 else 0
        for (y in 0 until dh) {
            ib.position((y * f + o0) * w)
            ib.get(rowA, 0, w)
            var o = y * dw
            if (f == 1) {
                for (x in 0 until dw) dst[o++] = argb(rowA[x])
                continue
            }
            ib.position((y * f + o0 + 1) * w)
            ib.get(rowB, 0, w)
            var sx = o0
            for (x in 0 until dw) {
                val p = rowA[sx]
                val q = rowA[sx + 1]
                val r = rowB[sx]
                val s = rowB[sx + 1]
                val red = ((p ushr 24) + (q ushr 24) + (r ushr 24) + (s ushr 24) + 2) shr 2
                val green = (((p ushr 16) and 0xFF) + ((q ushr 16) and 0xFF) + ((r ushr 16) and 0xFF) +
                    ((s ushr 16) and 0xFF) + 2) shr 2
                val blue = (((p ushr 8) and 0xFF) + ((q ushr 8) and 0xFF) + ((r ushr 8) and 0xFF) +
                    ((s ushr 8) and 0xFF) + 2) shr 2
                dst[o++] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                sx += f
            }
        }
    }

    /** One RGBX pixel (as a big-endian int) as opaque ARGB. */
    fun argb(rgbx: Int) = (0xFF shl 24) or (rgbx ushr 8)

    /** ARGB w x h -> gray (w/g) x (h/g): the mean brightness of each g x g block. */
    fun grayOf(argb: IntArray, w: Int, h: Int, g: Int, out: ByteArray) {
        val gw = w / g
        val gh = h / g
        val n = g * g
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                var s = 0
                for (yy in 0 until g) {
                    var i = (y * g + yy) * w + x * g
                    for (xx in 0 until g) {
                        val c = argb[i++]
                        s += 77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)
                    }
                }
                out[y * gw + x] = ((s / n) shr 8).toByte()
            }
        }
    }

    /** ARGB w x h -> (w/2) x (h/2), each pixel the mean of 2 x 2 (a slower link gets half the size). */
    fun halve(src: IntArray, w: Int, h: Int, dst: IntArray) {
        val dw = w / 2
        val dh = h / 2
        for (y in 0 until dh) {
            var i = 2 * y * w
            var o = y * dw
            for (x in 0 until dw) {
                val p = src[i]
                val q = src[i + 1]
                val r = src[i + w]
                val s = src[i + w + 1]
                val red = (((p shr 16) and 0xFF) + ((q shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((s shr 16) and 0xFF) + 2) shr 2
                val green = (((p shr 8) and 0xFF) + ((q shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((s shr 8) and 0xFF) + 2) shr 2
                val blue = ((p and 0xFF) + (q and 0xFF) + (r and 0xFF) + (s and 0xFF) + 2) shr 2
                dst[o++] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                i += 2
            }
        }
    }

    /** Make every X byte of an RGBX frame 0xFF (opaque), when the scanner left it otherwise. */
    fun opaque(rgbx: ByteArray, n: Int) {
        if (n >= 4 && rgbx[3] == 0xFF.toByte() && rgbx[n - 1] == 0xFF.toByte()) return
        var i = 3
        while (i < n) {
            rgbx[i] = 0xFF.toByte()
            i += 4
        }
    }
}
