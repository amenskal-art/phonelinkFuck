package com.iqscanner.link

import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Where a view's picture lies in the live picture: a homography (3 x 3, row-major,
 * normalised to [8] = 1).  It follows whatever the scanner did since the view, turning
 * or moving, as long as what the view shows is roughly flat (a wall, the floor, a
 * table top) or far away: the PC's way of keeping each view's grid on what it shows
 * (scanner/pose_assist.py), here for the phone.  Plain Kotlin, checked on a computer.
 */
object Homog {
    fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val r = DoubleArray(9)
        for (i in 0..2) {
            val a0 = a[i * 3]
            val a1 = a[i * 3 + 1]
            val a2 = a[i * 3 + 2]
            r[i * 3] = a0 * b[0] + a1 * b[3] + a2 * b[6]
            r[i * 3 + 1] = a0 * b[1] + a1 * b[4] + a2 * b[7]
            r[i * 3 + 2] = a0 * b[2] + a1 * b[5] + a2 * b[8]
        }
        return r
    }

    /** `h` scaled to [8] = 1; null when that is not possible or a number is not finite. */
    fun norm(h: DoubleArray): DoubleArray? {
        val s = h[8]
        if (!(abs(s) > 1e-12) || h.any { it.isNaN() || it.isInfinite() }) return null
        return DoubleArray(9) { h[it] / s }
    }

    /** a * b, normalised (null when it degenerates). */
    fun mulN(a: DoubleArray, b: DoubleArray): DoubleArray? = norm(mul(a, b))

    fun inv(h: DoubleArray): DoubleArray? {
        val a = h[4] * h[8] - h[5] * h[7]
        val b = h[5] * h[6] - h[3] * h[8]
        val c = h[3] * h[7] - h[4] * h[6]
        val det = h[0] * a + h[1] * b + h[2] * c
        if (!(abs(det) > 1e-18)) return null
        return norm(doubleArrayOf(
            a / det, (h[2] * h[7] - h[1] * h[8]) / det, (h[1] * h[5] - h[2] * h[4]) / det,
            b / det, (h[0] * h[8] - h[2] * h[6]) / det, (h[2] * h[3] - h[0] * h[5]) / det,
            c / det, (h[1] * h[6] - h[0] * h[7]) / det, (h[0] * h[4] - h[1] * h[3]) / det))
    }

    /** (x, y) through h into out[at], out[at + 1]; false when it lands behind (w <= 0). */
    fun map(h: DoubleArray, x: Double, y: Double, out: DoubleArray, at: Int = 0): Boolean {
        val w = h[6] * x + h[7] * y + h[8]
        if (!(w > 1e-9)) return false
        out[at] = (h[0] * x + h[1] * y + h[2]) / w
        out[at + 1] = (h[3] * x + h[4] * y + h[5]) / w
        return true
    }

    /** The pairs (x, y) of src[0 until 2n] through h into dst (points behind become NaN). */
    fun mapAll(h: DoubleArray, src: FloatArray, n: Int, dst: FloatArray) {
        var i = 0
        while (i < n) {
            val x = src[i]
            val y = src[i + 1]
            val w = h[6] * x + h[7] * y + h[8]
            if (w > 1e-9) {
                dst[i] = ((h[0] * x + h[1] * y + h[2]) / w).toFloat()
                dst[i + 1] = ((h[3] * x + h[4] * y + h[5]) / w).toFloat()
            } else {
                dst[i] = Float.NaN
                dst[i + 1] = Float.NaN
            }
            i += 2
        }
    }

    // ------------------------------------------------------------ fitting
    /** The homography taking the four points (sx, sy) exactly to (dx, dy); null when three lie on a line. */
    fun fromQuad(sx: DoubleArray, sy: DoubleArray, dx: DoubleArray, dy: DoubleArray): DoubleArray? {
        val a = DoubleArray(64)
        val b = DoubleArray(8)
        for (i in 0..3) {
            row(a, b, 2 * i, sx[i], sy[i], dx[i], dy[i])
        }
        val h = solve8(a, b) ?: return null
        return norm(doubleArrayOf(h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7], 1.0))
    }

    private fun row(a: DoubleArray, b: DoubleArray, r: Int, x: Double, y: Double, u: Double, v: Double) {
        var o = r * 8
        a[o] = x; a[o + 1] = y; a[o + 2] = 1.0; a[o + 3] = 0.0; a[o + 4] = 0.0; a[o + 5] = 0.0
        a[o + 6] = -x * u; a[o + 7] = -y * u
        b[r] = u
        o += 8
        a[o] = 0.0; a[o + 1] = 0.0; a[o + 2] = 0.0; a[o + 3] = x; a[o + 4] = y; a[o + 5] = 1.0
        a[o + 6] = -x * v; a[o + 7] = -y * v
        b[r + 1] = v
    }

    /** a (8 x 8) h = b by elimination with partial pivoting; null when (nearly) singular. */
    private fun solve8(a: DoubleArray, b: DoubleArray): DoubleArray? {
        var scale = 0.0
        for (v in a) scale = max(scale, abs(v))
        if (!(scale > 0.0)) return null
        val tiny = scale * 1e-10
        for (c in 0 until 8) {
            var p = c
            var best = abs(a[c * 8 + c])
            for (r in c + 1 until 8) {
                val v = abs(a[r * 8 + c])
                if (v > best) {
                    best = v
                    p = r
                }
            }
            if (!(best > tiny)) return null
            if (p != c) {
                for (k in 0 until 8) {
                    val t = a[c * 8 + k]; a[c * 8 + k] = a[p * 8 + k]; a[p * 8 + k] = t
                }
                val t = b[c]; b[c] = b[p]; b[p] = t
            }
            val d = a[c * 8 + c]
            for (r in c + 1 until 8) {
                val f = a[r * 8 + c] / d
                if (f == 0.0) continue
                for (k in c until 8) a[r * 8 + k] -= f * a[c * 8 + k]
                b[r] -= f * b[c]
            }
        }
        val h = DoubleArray(8)
        for (r in 7 downTo 0) {
            var s = b[r]
            for (k in r + 1 until 8) s -= a[r * 8 + k] * h[k]
            h[r] = s / a[r * 8 + r]
        }
        return if (h.any { it.isNaN() || it.isInfinite() }) null else h
    }

    /** Moves points to their centre and scales them to a mean distance of sqrt(2) (Hartley): t = (k, cx, cy). */
    private fun normaliser(xs: FloatArray, ys: FloatArray, idx: IntArray, n: Int, t: DoubleArray) {
        var cx = 0.0
        var cy = 0.0
        for (j in 0 until n) {
            cx += xs[idx[j]]
            cy += ys[idx[j]]
        }
        cx /= n
        cy /= n
        var d = 0.0
        for (j in 0 until n) {
            val dx = xs[idx[j]] - cx
            val dy = ys[idx[j]] - cy
            d += sqrt(dx * dx + dy * dy)
        }
        d /= n
        t[0] = if (d > 1e-9) sqrt(2.0) / d else 1.0
        t[1] = cx
        t[2] = cy
    }

    /** Undo the two normalisers around hn (normalised source -> normalised target). */
    private fun denormalise(hn: DoubleArray, ta: DoubleArray, tb: DoubleArray): DoubleArray? {
        val a = doubleArrayOf(ta[0], 0.0, -ta[0] * ta[1], 0.0, ta[0], -ta[0] * ta[2], 0.0, 0.0, 1.0)
        val bi = doubleArrayOf(1.0 / tb[0], 0.0, tb[1], 0.0, 1.0 / tb[0], tb[2], 0.0, 0.0, 1.0)
        return norm(mul(bi, mul(hn, a)))
    }

    /** Least squares over the pairs idx[0 until n] (a -> b), on normalised points; null when degenerate. */
    fun fit(ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, idx: IntArray, n: Int): DoubleArray? {
        if (n < 4) return null
        val ta = DoubleArray(3)
        val tb = DoubleArray(3)
        normaliser(ax, ay, idx, n, ta)
        normaliser(bx, by, idx, n, tb)
        if (n == 4) {
            val sx = DoubleArray(4) { (ax[idx[it]] - ta[1]) * ta[0] }
            val sy = DoubleArray(4) { (ay[idx[it]] - ta[2]) * ta[0] }
            val dx = DoubleArray(4) { (bx[idx[it]] - tb[1]) * tb[0] }
            val dy = DoubleArray(4) { (by[idx[it]] - tb[2]) * tb[0] }
            return denormalise(fromQuad(sx, sy, dx, dy) ?: return null, ta, tb)
        }
        // normal equations of the 2n x 8 system
        val m = DoubleArray(64)
        val v = DoubleArray(8)
        val r = DoubleArray(8)
        for (j in 0 until n) {
            val q = idx[j]
            val x = (ax[q] - ta[1]) * ta[0]
            val y = (ay[q] - ta[2]) * ta[0]
            val u = (bx[q] - tb[1]) * tb[0]
            val w = (by[q] - tb[2]) * tb[0]
            for (pass in 0..1) {
                if (pass == 0) {
                    r[0] = x; r[1] = y; r[2] = 1.0; r[3] = 0.0; r[4] = 0.0; r[5] = 0.0; r[6] = -x * u; r[7] = -y * u
                } else {
                    r[0] = 0.0; r[1] = 0.0; r[2] = 0.0; r[3] = x; r[4] = y; r[5] = 1.0; r[6] = -x * w; r[7] = -y * w
                }
                val t = if (pass == 0) u else w
                for (i in 0 until 8) {
                    val ri = r[i]
                    if (ri == 0.0) continue
                    v[i] += ri * t
                    for (k in 0 until 8) m[i * 8 + k] += ri * r[k]
                }
            }
        }
        val h = solve8(m, v) ?: return null
        return denormalise(doubleArrayOf(h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7], 1.0), ta, tb)
    }

    class Fit(val h: DoubleArray, val inliers: Int)

    /**
     * The homography most pairs (a_i -> b_i, i < n) agree with to within thr pixels (RANSAC on
     * four pairs at a time, then least squares on the pairs that agree); null when none.
     * `idx` is scratch of at least n.
     */
    fun ransac(ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, n: Int, thr: Double, iters: Int,
               rng: Random, idx: IntArray): Fit? {
        if (n < 6) return null
        val thr2 = thr * thr
        val pick = IntArray(4)
        var best: DoubleArray? = null
        var bestN = 0
        for (it in 0 until iters) {
            pick[0] = rng.nextInt(n)
            do pick[1] = rng.nextInt(n) while (pick[1] == pick[0])
            do pick[2] = rng.nextInt(n) while (pick[2] == pick[0] || pick[2] == pick[1])
            do pick[3] = rng.nextInt(n) while (pick[3] == pick[0] || pick[3] == pick[1] || pick[3] == pick[2])
            if (!sameTurns(ax, ay, bx, by, pick)) continue        // a twisted sample: no real view does that
            val h = fit(ax, ay, bx, by, pick, 4) ?: continue
            val c = count(h, ax, ay, bx, by, n, thr2, null)
            if (c > bestN) {
                bestN = c
                best = h
                if (c >= n * 0.92) break
            }
        }
        var h = best ?: return null
        if (bestN < 4) return null
        for (round in 0 until 2) {
            val c = count(h, ax, ay, bx, by, n, thr2, idx)
            if (c < 4) return null
            h = fit(ax, ay, bx, by, idx, c) ?: return null
        }
        return Fit(h, count(h, ax, ay, bx, by, n, thr2, null))
    }

    /** How many pairs h takes to within thr px (their indices into idx, when given). */
    fun inliers(h: DoubleArray, ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, n: Int,
                thr: Double, idx: IntArray?): Int = count(h, ax, ay, bx, by, n, thr * thr, idx)

    private fun count(h: DoubleArray, ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, n: Int,
                      thr2: Double, idx: IntArray?): Int {
        var c = 0
        for (q in 0 until n) {
            val x = ax[q].toDouble()
            val y = ay[q].toDouble()
            val w = h[6] * x + h[7] * y + h[8]
            if (!(w > 1e-9)) continue
            val dx = (h[0] * x + h[1] * y + h[2]) / w - bx[q]
            val dy = (h[3] * x + h[4] * y + h[5]) / w - by[q]
            if (dx * dx + dy * dy < thr2) {
                if (idx != null) idx[c] = q
                c++
            }
        }
        return c
    }

    /** The four picked points turn the same way in both pictures (each triangle of them). */
    private fun sameTurns(ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray, p: IntArray): Boolean {
        for (k in 0..3) {
            val i = p[k]
            val j = p[(k + 1) % 4]
            val l = p[(k + 2) % 4]
            val a = (ax[j] - ax[i]) * (ay[l] - ay[i]) - (ay[j] - ay[i]) * (ax[l] - ax[i])
            val b = (bx[j] - bx[i]) * (by[l] - by[i]) - (by[j] - by[i]) * (bx[l] - bx[i])
            if (abs(a) < 1.0 || abs(b) < 1.0 || (a > 0) != (b > 0)) return false     // also: no three on a line
        }
        return true
    }

    // ------------------------------------------------------------ a view in the live picture
    /** The corners of a w x h picture through h (x, y each), or null when one lands behind. */
    fun quad(h: DoubleArray, w: Int, hh: Int): DoubleArray? {
        val out = DoubleArray(8)
        val xs = doubleArrayOf(-0.5, w - 0.5, w - 0.5, -0.5)
        val ys = doubleArrayOf(-0.5, -0.5, hh - 0.5, hh - 0.5)
        for (k in 0..3) if (!map(h, xs[k], ys[k], out, 2 * k)) return null
        return out
    }

    /**
     * The PC's checks that h can be where a view lies (scanner/pose_assist.py _valid_H):
     * all of it in front, not folded over (convex) nor mirrored, not tiny or huge, not far away.
     */
    fun valid(h: DoubleArray?, w: Int, hh: Int): Boolean {
        if (h == null || h.any { it.isNaN() || it.isInfinite() }) return false
        val q = quad(h, w, hh) ?: return false
        var sign = 0
        for (k in 0..3) {
            val x0 = q[2 * k]
            val y0 = q[2 * k + 1]
            val x1 = q[(2 * k + 2) % 8]
            val y1 = q[(2 * k + 3) % 8]
            val x2 = q[(2 * k + 4) % 8]
            val y2 = q[(2 * k + 5) % 8]
            val cr = (x1 - x0) * (y2 - y1) - (y1 - y0) * (x2 - x1)
            val s = if (cr > 0) 1 else if (cr < 0) -1 else 0
            if (s == 0 || (sign != 0 && s != sign)) return false
            sign = s
        }
        var area = 0.0
        for (k in 0..3) {
            val j = (k + 1) % 4
            area += q[2 * k] * q[2 * j + 1] - q[2 * j] * q[2 * k + 1]
        }
        area /= 2                                   // > 0: turning the picture's way (not a mirror image)
        val a = w.toDouble() * hh
        if (area < 0.02 * a || area > 30.0 * a) return false
        val cx = (q[0] + q[2] + q[4] + q[6]) / 4
        val cy = (q[1] + q[3] + q[5] + q[7]) / 4
        return abs(cx - w / 2.0) < 2.5 * w && abs(cy - hh / 2.0) < 2.5 * hh
    }

    private fun probes(w: Int, hh: Int): Pair<DoubleArray, DoubleArray> = Pair(
        doubleArrayOf(0.15 * w, 0.85 * w, 0.85 * w, 0.15 * w), doubleArrayOf(0.15 * hh, 0.15 * hh, 0.85 * hh, 0.85 * hh))

    /** How far apart two placements of a view are: the median distance of four points inside it (px). */
    fun dist(a: DoubleArray, b: DoubleArray, w: Int, hh: Int): Double {
        val (px, py) = probes(w, hh)
        val pa = DoubleArray(2)
        val pb = DoubleArray(2)
        val d = DoubleArray(4)
        for (k in 0..3) {
            if (!map(a, px[k], py[k], pa) || !map(b, px[k], py[k], pb)) return Double.MAX_VALUE
            d[k] = sqrt((pa[0] - pb[0]) * (pa[0] - pb[0]) + (pa[1] - pb[1]) * (pa[1] - pb[1]))
        }
        d.sort()
        return 0.5 * (d[1] + d[2])
    }

    /** The placement the share g of the way from a to b (moving four points inside the view). */
    fun blend(a: DoubleArray, b: DoubleArray, g: Double, w: Int, hh: Int): DoubleArray? {
        val (px, py) = probes(w, hh)
        val pa = DoubleArray(2)
        val pb = DoubleArray(2)
        val tx = DoubleArray(4)
        val ty = DoubleArray(4)
        for (k in 0..3) {
            if (!map(a, px[k], py[k], pa) || !map(b, px[k], py[k], pb)) return null
            tx[k] = pa[0] + g * (pb[0] - pa[0])
            ty[k] = pa[1] + g * (pb[1] - pa[1])
        }
        return fromQuad(px, py, tx, ty)
    }

    /** The picture's own turning as a homography: K m K^-1 (m takes bearings of the old picture to the new). */
    fun ofRotation(m: DoubleArray, f: Double, w: Int, hh: Int): DoubleArray? {
        val cx = w / 2.0 - 0.5
        val cy = hh / 2.0 - 0.5
        val k = doubleArrayOf(f, 0.0, cx, 0.0, f, cy, 0.0, 0.0, 1.0)
        val ki = doubleArrayOf(1.0 / f, 0.0, -cx / f, 0.0, 1.0 / f, -cy / f, 0.0, 0.0, 1.0)
        return norm(mul(k, mul(m, ki)))
    }
}
