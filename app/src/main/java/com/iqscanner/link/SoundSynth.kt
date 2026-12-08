package com.iqscanner.link

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The scan's sound effects, made here from sine waves (no sound files): short, clean and
 * "high-tech" — a rising sweep when a scan starts, a bright two-part chirp for every new
 * segment, a double ping for closer detail, an arpeggio when all targets are done, a soft
 * low blip when tracking is lost.  Plain Kotlin (checked on a computer); the PC's
 * scanner/sounds.py makes the same ones.
 */
object SoundSynth {
    const val RATE = 44100

    enum class Kind { START, PAUSE, SEGMENT, CLOSER, COMPLETE, WARN, CONFIRM }

    /** One sound, 16-bit mono PCM at RATE, peaking at -4 dBFS. */
    fun make(kind: Kind): ShortArray {
        val b = Buf()
        when (kind) {
            Kind.START -> {
                b.sweep(0.0, 0.42, 260.0, 1500.0, 0.55, attack = 0.03, release = 0.12)
                b.sweep(0.05, 0.42, 520.0, 3000.0, 0.16, attack = 0.05, release = 0.12)
                b.noise(0.0, 0.40, 0.10, attack = 0.15, release = 0.2, bright = 0.35)
                b.ping(0.40, 0.35, 1760.0, 0.42)
                b.ping(0.40, 0.35, 2640.0, 0.14)
            }
            Kind.PAUSE -> {
                b.sweep(0.0, 0.30, 1500.0, 380.0, 0.45, attack = 0.01, release = 0.12)
                b.sweep(0.0, 0.30, 3000.0, 760.0, 0.10, attack = 0.01, release = 0.12)
            }
            Kind.SEGMENT -> {
                // a short "scan" chirp up, then a glassy ping with a shimmer (a segment locked in)
                b.sweep(0.0, 0.07, 1100.0, 2400.0, 0.40, attack = 0.004, release = 0.03)
                b.ping(0.065, 0.26, 2350.0, 0.38, tremolo = 28.0)
                b.ping(0.065, 0.20, 3525.0, 0.12, tremolo = 28.0)
                b.ping(0.0, 0.05, 140.0, 0.30)                     // a soft low thump under it
            }
            Kind.CLOSER -> {
                b.ping(0.0, 0.14, 1568.0, 0.36)
                b.ping(0.0, 0.10, 3136.0, 0.10)
                b.ping(0.085, 0.26, 2349.0, 0.40, tremolo = 24.0)
                b.ping(0.085, 0.20, 4698.0, 0.10)
            }
            Kind.COMPLETE -> {
                val notes = doubleArrayOf(1046.5, 1318.5, 1568.0, 2093.0)
                for ((i, f) in notes.withIndex()) {
                    b.ping(i * 0.085, if (i == 3) 0.55 else 0.22, f, 0.32)
                    b.ping(i * 0.085, if (i == 3) 0.45 else 0.18, f * 2, 0.08)
                }
            }
            Kind.WARN -> {
                b.ping(0.0, 0.12, 660.0, 0.35, attack = 0.01)
                b.ping(0.14, 0.16, 494.0, 0.35, attack = 0.01)
            }
            Kind.CONFIRM -> {
                b.ping(0.0, 0.09, 1480.0, 0.30)
                b.ping(0.0, 0.07, 2960.0, 0.08)
            }
        }
        return b.pcm()
    }

    /** A mix of tones, in seconds, as floats; then 16-bit with headroom. */
    private class Buf {
        var a = FloatArray(RATE)                          // grows as sounds are added
        var len = 0
        private var seed = 12345

        private fun ensure(n: Int) {
            if (n > a.size) a = a.copyOf(max(n, a.size * 2))
            len = max(len, n)
        }

        private fun env(t: Double, dur: Double, attack: Double, release: Double): Double {
            if (t < 0 || t > dur) return 0.0
            val up = if (attack > 0) min(1.0, t / attack) else 1.0
            val down = if (release > 0) min(1.0, (dur - t) / release) else 1.0
            return up * down
        }

        /** A sine gliding from f0 to f1 (exponentially), with its envelope. */
        fun sweep(at: Double, dur: Double, f0: Double, f1: Double, amp: Double, attack: Double, release: Double) {
            val i0 = (at * RATE).toInt()
            val n = (dur * RATE).toInt()
            ensure(i0 + n)
            var ph = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / RATE
                val f = f0 * Math.pow(f1 / f0, t / dur)
                ph += 2 * PI * f / RATE
                a[i0 + i] += (amp * env(t, dur, attack, release) * sin(ph)).toFloat()
            }
        }

        /** A bell-like tone: fast attack, exponential fade, an optional shimmer. */
        fun ping(at: Double, dur: Double, f: Double, amp: Double, attack: Double = 0.003, tremolo: Double = 0.0) {
            val i0 = (at * RATE).toInt()
            val n = (dur * RATE).toInt()
            ensure(i0 + n)
            for (i in 0 until n) {
                val t = i.toDouble() / RATE
                val e = min(1.0, t / attack) * exp(-5.0 * t / dur) * min(1.0, (dur - t) / 0.01)
                val tr = if (tremolo > 0) 0.8 + 0.2 * sin(2 * PI * tremolo * t) else 1.0
                a[i0 + i] += (amp * e * tr * sin(2 * PI * f * t)).toFloat()
            }
        }

        /** A soft whoosh (noise, smoothed: `bright` 0 dull .. 1 hiss). */
        fun noise(at: Double, dur: Double, amp: Double, attack: Double, release: Double, bright: Double) {
            val i0 = (at * RATE).toInt()
            val n = (dur * RATE).toInt()
            ensure(i0 + n)
            var y = 0.0
            val k = 0.02 + 0.9 * bright
            for (i in 0 until n) {
                seed = seed * 1103515245 + 12345
                val r = ((seed ushr 8) and 0xFFFF) / 32768.0 - 1.0
                y += k * (r - y)
                val t = i.toDouble() / RATE
                a[i0 + i] += (amp * env(t, dur, attack, release) * y).toFloat()
            }
        }

        fun pcm(): ShortArray {
            var peak = 1e-6f
            for (i in 0 until len) peak = max(peak, abs(a[i]))
            val g = 0.63f / peak                           // -4 dBFS
            return ShortArray(len) { (a[it] * g * 32767f).toInt().coerceIn(-32767, 32767).toShort() }
        }
    }
}
