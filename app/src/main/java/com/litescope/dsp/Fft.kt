package com.litescope.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * In-place iterative radix-2 complex FFT with precomputed twiddles and a bit-reversal table.
 *
 * The transform used throughout LiteScope is the forward DFT
 * `X[k] = sum_n x[n] * exp(-j*2*pi*k*n/N)` on real input (imaginary part zeroed by the caller).
 */
class Fft(val size: Int) {

    init {
        require(size >= 2 && (size and (size - 1)) == 0) { "FFT size must be a power of two, got $size" }
    }

    private val cosTable = FloatArray(size / 2)
    private val sinTable = FloatArray(size / 2)
    private val bitReverse = IntArray(size)

    init {
        for (i in 0 until size / 2) {
            val angle = 2.0 * PI * i / size
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
        var j = 0
        for (i in 0 until size) {
            bitReverse[i] = j
            var m = size shr 1
            while (m != 0 && (j and m) != 0) {
                j = j xor m
                m = m shr 1
            }
            j = j or m
        }
    }

    /** Result bin count for real input (`size / 2`, covering DC..Nyquist at `size/2 + 1` points). */
    val bins: Int get() = size / 2

    /** Runs the transform in place. `re` and `im` must be at least [size] long. */
    fun transform(re: FloatArray, im: FloatArray) {
        val n = size
        val bitRev = bitReverse
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }

        // Stage 1 (len = 2): twiddle is always (1, 0).
        var i = 0
        while (i < n) {
            val r0 = re[i]; val i0 = im[i]
            val r1 = re[i + 1]; val i1 = im[i + 1]
            re[i] = r0 + r1; im[i] = i0 + i1
            re[i + 1] = r0 - r1; im[i + 1] = i0 - i1
            i += 2
        }

        // Stage 2 (len = 4): twiddles are (1, 0) and (0, 1).
        if (n >= 4) {
            i = 0
            while (i < n) {
                val r0 = re[i]; val i0 = im[i]
                val r2 = re[i + 2]; val i2 = im[i + 2]
                re[i] = r0 + r2; im[i] = i0 + i2
                re[i + 2] = r0 - r2; im[i + 2] = i0 - i2

                val r1 = re[i + 1]; val i1 = im[i + 1]
                val r3 = re[i + 3]; val i3 = im[i + 3]
                re[i + 1] = r1 + i3; im[i + 1] = i1 - r3
                re[i + 3] = r1 - i3; im[i + 3] = i1 + r3
                i += 4
            }
        }

        val cosT = cosTable
        val sinT = sinTable
        var len = 8
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            i = 0
            while (i < n) {
                var k = 0
                var j = i
                val end = i + half
                while (j < end) {
                    val c = cosT[k]
                    val s = sinT[k]
                    val l = j + half
                    val rl = re[l]
                    val il = im[l]
                    val tre = rl * c + il * s
                    val tim = il * c - rl * s
                    val rj = re[j]
                    val ij = im[j]
                    re[l] = rj - tre
                    im[l] = ij - tim
                    re[j] = rj + tre
                    im[j] = ij + tim
                    k += step
                    j++
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Writes `sqrt(re^2 + im^2)` for bins `0 until bins` into [out]. */
    fun magnitudes(re: FloatArray, im: FloatArray, out: FloatArray) {
        for (k in 0 until bins) {
            val r = re[k]
            val i = im[k]
            out[k] = sqrt(r * r + i * i)
        }
    }
}
