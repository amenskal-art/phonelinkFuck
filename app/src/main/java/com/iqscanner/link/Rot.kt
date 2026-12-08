package com.iqscanner.link

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3-D rotations as row-major 3x3 DoubleArrays.
 *
 * A scanner pose is its camera-to-world rotation: the columns are the scanner's axes
 * (x right, y down, z forward: the image's own axes) in the world (Y up).
 */
object Rot {
    /** The start of a scan: level, facing -Z. */
    val START: DoubleArray get() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0)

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

    fun t(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

    /** How far a rotation turns, in degrees. */
    fun angleDeg(a: DoubleArray) = Math.toDegrees(acos(((a[0] + a[4] + a[8] - 1.0) / 2.0).coerceIn(-1.0, 1.0)))

    /** The angle between two rotations, in degrees. */
    fun diffDeg(a: DoubleArray, b: DoubleArray) = angleDeg(mul(a, t(b)))

    /** Axis times angle (radians); zero for no turn (or a half turn, never needed here). */
    fun log(a: DoubleArray): DoubleArray {
        val c = ((a[0] + a[4] + a[8] - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        val th = acos(c)
        if (th < 1e-12 || th > PI - 1e-6) return doubleArrayOf(0.0, 0.0, 0.0)
        val k = th / (2.0 * sin(th))
        return doubleArrayOf((a[7] - a[5]) * k, (a[2] - a[6]) * k, (a[3] - a[1]) * k)
    }

    /** The rotation of axis-angle v (Rodrigues). */
    fun exp(v: DoubleArray): DoubleArray {
        val th = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (th < 1e-15) return identity()
        val kx = v[0] / th
        val ky = v[1] / th
        val kz = v[2] / th
        val c = cos(th)
        val s = sin(th)
        val q = 1.0 - c
        return doubleArrayOf(
            c + kx * kx * q, kx * ky * q - kz * s, kx * kz * q + ky * s,
            ky * kx * q + kz * s, c + ky * ky * q, ky * kz * q - kx * s,
            kz * kx * q - ky * s, kz * ky * q + kx * s, c + kz * kz * q)
    }

    /** `a` turned toward `b` by the share `t` of the rotation between them. */
    fun toward(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
        val d = log(mul(b, t(a)))
        return mul(exp(doubleArrayOf(d[0] * t, d[1] * t, d[2] * t)), a)
    }

    fun fromQuat(w0: Double, x0: Double, y0: Double, z0: Double): DoubleArray {
        val n = sqrt(w0 * w0 + x0 * x0 + y0 * y0 + z0 * z0)
        val w = w0 / n
        val x = x0 / n
        val y = y0 / n
        val z = z0 / n
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
            2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
            2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y))
    }

    /** The nearest true rotation (small numeric errors build up over thousands of frames). */
    fun clean(a: DoubleArray): DoubleArray {
        // quaternion from the matrix (Shepperd), then back
        val tr = a[0] + a[4] + a[8]
        return if (tr > 0) {
            val s = sqrt(tr + 1.0) * 2
            fromQuat(0.25 * s, (a[7] - a[5]) / s, (a[2] - a[6]) / s, (a[3] - a[1]) / s)
        } else if (a[0] > a[4] && a[0] > a[8]) {
            val s = sqrt(1.0 + a[0] - a[4] - a[8]) * 2
            fromQuat((a[7] - a[5]) / s, 0.25 * s, (a[1] + a[3]) / s, (a[2] + a[6]) / s)
        } else if (a[4] > a[8]) {
            val s = sqrt(1.0 + a[4] - a[0] - a[8]) * 2
            fromQuat((a[2] - a[6]) / s, (a[1] + a[3]) / s, 0.25 * s, (a[5] + a[7]) / s)
        } else {
            val s = sqrt(1.0 + a[8] - a[0] - a[4]) * 2
            fromQuat((a[3] - a[1]) / s, (a[2] + a[6]) / s, (a[5] + a[7]) / s, 0.25 * s)
        }
    }

    /** A pose for the aim assist from a camera-to-world rotation. */
    fun pose(r: DoubleArray): ScanPose {
        val right = V3(r[0], r[3], r[6])
        val down = V3(r[1], r[4], r[7])
        val fwd = V3(r[2], r[5], r[8])
        return ScanPose(fwd, down * -1.0, right, V3(0.0, 0.0, 0.0))
    }

    /** The rotation that best turns the unit vectors a_i into b_i, for i in idx[0 until n]
     *  (Horn's closed form: the main eigenvector of a 4x4 matrix is its quaternion). */
    fun horn(ax: DoubleArray, ay: DoubleArray, az: DoubleArray, bx: DoubleArray, by: DoubleArray,
             bz: DoubleArray, idx: IntArray, n: Int): DoubleArray? {
        if (n < 2) return null
        var sxx = 0.0
        var sxy = 0.0
        var sxz = 0.0
        var syx = 0.0
        var syy = 0.0
        var syz = 0.0
        var szx = 0.0
        var szy = 0.0
        var szz = 0.0
        for (k in 0 until n) {
            val i = idx[k]
            sxx += ax[i] * bx[i]; sxy += ax[i] * by[i]; sxz += ax[i] * bz[i]
            syx += ay[i] * bx[i]; syy += ay[i] * by[i]; syz += ay[i] * bz[i]
            szx += az[i] * bx[i]; szy += az[i] * by[i]; szz += az[i] * bz[i]
        }
        val m = doubleArrayOf(
            sxx + syy + szz, syz - szy, szx - sxz, sxy - syx,
            syz - szy, sxx - syy - szz, sxy + syx, szx + sxz,
            szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy,
            sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz)
        val q = mainEigenvector4(m) ?: return null
        return fromQuat(q[0], q[1], q[2], q[3])
    }

    /** The eigenvector of the largest eigenvalue of a symmetric 4x4 matrix (Jacobi). */
    fun mainEigenvector4(m: DoubleArray): DoubleArray? {
        val a = m.copyOf()
        val v = DoubleArray(16).also { for (i in 0..3) it[i * 4 + i] = 1.0 }
        var scale = 0.0
        for (x in a) scale += x * x
        if (scale == 0.0 || scale.isNaN()) return null
        for (sweep in 0 until 60) {
            var off = 0.0
            for (p in 0..2) for (q in p + 1..3) off += a[p * 4 + q] * a[p * 4 + q]
            if (off <= 1e-26 * scale) break
            for (p in 0..2) for (q in p + 1..3) {
                val apq = a[p * 4 + q]
                if (abs(apq) < 1e-300) continue
                val theta = (a[q * 4 + q] - a[p * 4 + p]) / (2.0 * apq)
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1.0))
                val c = 1.0 / sqrt(t * t + 1.0)
                val s = t * c
                for (k in 0..3) {
                    val akp = a[k * 4 + p]
                    val akq = a[k * 4 + q]
                    a[k * 4 + p] = c * akp - s * akq
                    a[k * 4 + q] = s * akp + c * akq
                }
                for (k in 0..3) {
                    val apk = a[p * 4 + k]
                    val aqk = a[q * 4 + k]
                    a[p * 4 + k] = c * apk - s * aqk
                    a[q * 4 + k] = s * apk + c * aqk
                }
                for (k in 0..3) {
                    val vkp = v[k * 4 + p]
                    val vkq = v[k * 4 + q]
                    v[k * 4 + p] = c * vkp - s * vkq
                    v[k * 4 + q] = s * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (i in 1..3) if (a[i * 4 + i] > a[best * 4 + best]) best = i
        return doubleArrayOf(v[best], v[4 + best], v[8 + best], v[12 + best])
    }
}
