package com.litescope.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thread-safe ring buffer holding the most recent seconds of captured playback audio as
 * interleaved stereo floats.
 *
 * The capture thread is the only writer; the analysis thread and every scope view read from it.
 * Readers address data by *absolute frame index* (frames written since the last [configure]),
 * which lets each consumer keep its own cursor and consume at its own pace.
 */
class AudioBus {

    private val lock = ReentrantLock()
    private val cond = lock.newCondition()

    private var ring = FloatArray(0)
    private var capacityFrames = 0
    private var writePos = 0
    private var framesWritten = 0L

    @Volatile
    var sampleRate: Int = 48000
        private set

    /** Distinguishes capture restarts even when the sample rate is unchanged. */
    @Volatile var captureGeneration: Long = 0L
        private set

    /** Always 2: mono captures are duplicated into both channels. */
    @Volatile
    var channelCount: Int = 2
        private set

    @Volatile
    var stopped: Boolean = false
        private set

    /** (Re)allocates the ring for [sampleRate] and [historySeconds] of stereo audio. */
    fun configure(sampleRate: Int, historySeconds: Float) {
        lock.withLock {
            this.sampleRate = sampleRate
            this.channelCount = 2
            capacityFrames = (sampleRate * historySeconds).toInt().coerceAtLeast(sampleRate)
            ring = FloatArray(capacityFrames * 2)
            writePos = 0
            framesWritten = 0L
            captureGeneration++
            stopped = false
            cond.signalAll()
        }
    }

    val capacity: Int get() = lock.withLock { capacityFrames }

    val totalFrames: Long get() = lock.withLock { framesWritten }

    /** Oldest frame index still present in the ring. */
    val oldestFrame: Long get() = lock.withLock { (framesWritten - capacityFrames).coerceAtLeast(0L) }

    fun stop() {
        lock.withLock {
            stopped = true
            cond.signalAll()
        }
    }

    /**
     * Appends [frames] frames of [src]. [srcChannels] may be 1 (mono, duplicated) or 2.
     * Extra frames beyond the ring capacity are dropped from the front, as expected for a
     * rolling history.
     */
    fun write(src: FloatArray, frames: Int, srcChannels: Int = 2) {
        if (frames <= 0) return
        lock.withLock {
            val cap = capacityFrames
            if (cap == 0) return
            val dst = ring
            var wp = writePos
            // If a single write exceeds the ring capacity, skip the frames that would be overwritten.
            var srcFrame = if (frames > cap) frames - cap else 0
            var remaining = frames - srcFrame
            if (srcChannels == 2) {
                if (frames > cap) wp = (wp + (frames - cap)) % cap
                while (remaining > 0) {
                    val chunk = minOf(remaining, cap - wp)
                    System.arraycopy(src, srcFrame * 2, dst, wp * 2, chunk * 2)
                    srcFrame += chunk
                    wp += chunk
                    if (wp >= cap) wp = 0
                    remaining -= chunk
                }
            } else if (srcChannels > 2) {
                if (frames > cap) wp = (wp + (frames - cap)) % cap
                var i = srcFrame * srcChannels
                var r = remaining
                while (r > 0) {
                    dst[wp * 2] = src[i]
                    dst[wp * 2 + 1] = src[i + 1]
                    i += srcChannels
                    wp++
                    if (wp >= cap) wp = 0
                    r--
                }
            } else {
                if (frames > cap) wp = (wp + (frames - cap)) % cap
                var i = srcFrame
                var r = remaining
                while (r > 0) {
                    val v = src[i++]
                    dst[wp * 2] = v
                    dst[wp * 2 + 1] = v
                    wp++
                    if (wp >= cap) wp = 0
                    r--
                }
            }
            writePos = wp
            framesWritten += frames
            cond.signalAll()
        }
    }

    /**
     * Copies stereo frames `[startFrame, startFrame + frames)` into [dest] (interleaved).
     * Returns the number of frames actually available and copied.
     */
    fun copyStereo(dest: FloatArray, startFrame: Long, frames: Int): Int {
        if (frames <= 0) return 0
        lock.withLock {
            if (capacityFrames == 0) return 0
            val oldest = (framesWritten - capacityFrames).coerceAtLeast(0L)
            var start = startFrame
            var count = frames
            if (start < oldest) {
                count -= (oldest - start).toInt()
                start = oldest
            }
            if (start + count > framesWritten) count = (framesWritten - start).toInt()
            if (count <= 0) return 0
            var srcFrame = (start % capacityFrames).toInt()
            var dst = 0
            var remaining = count
            while (remaining > 0) {
                val chunk = minOf(remaining, capacityFrames - srcFrame)
                System.arraycopy(ring, srcFrame * 2, dest, dst * 2, chunk * 2)
                dst += chunk
                remaining -= chunk
                srcFrame = 0
            }
            return count
        }
    }

    /** Copies the most recent [frames] stereo frames into [dest]. */
    fun copyLatestStereo(dest: FloatArray, frames: Int): Int {
        if (frames <= 0) return 0
        lock.withLock {
            if (capacityFrames == 0) return 0
            val available = minOf(frames.toLong(), framesWritten, capacityFrames.toLong()).toInt()
            if (available <= 0) return 0
            val start = framesWritten - available
            var srcFrame = (start % capacityFrames).toInt()
            var dst = 0
            var remaining = available
            while (remaining > 0) {
                val chunk = minOf(remaining, capacityFrames - srcFrame)
                System.arraycopy(ring, srcFrame * 2, dest, dst * 2, chunk * 2)
                dst += chunk
                remaining -= chunk
                srcFrame = 0
            }
            return available
        }
    }

    /**
     * Computes a min/max envelope for the wave and vector scopes in a single pass over the ring,
     * so a 30 fps redraw never copies more than it draws.
     *
     * Writes [COLUMNS_STRIDE] floats per column starting at [outOffset]:
     * `minL, maxL, minR, maxR, minSum, maxSum, minDiff, maxDiff` where
     * `sum = L + R` and `diff = L - R` (literal addition/subtraction, as used by the wave scope's
     * sum view).
     *
     * @return the number of columns with real data (rest are filled by repeating the neighbour)
     */
    fun stereoEnvelope(
        out: FloatArray,
        startFrame: Long,
        frames: Int,
        columns: Int,
        outOffset: Int = 0
    ): Int {
        if (columns <= 0 || frames <= 0) return 0
        lock.withLock {
            if (capacityFrames == 0) return 0
            val oldest = (framesWritten - capacityFrames).coerceAtLeast(0L)
            var start = startFrame
            var count = frames
            if (start < oldest) {
                count -= (oldest - start).toInt()
                start = oldest
            }
            if (start + count > framesWritten) count = (framesWritten - start).toInt()
            if (count <= 0) return 0

            val cap = capacityFrames
            val buf = ring
            val startIdx = (start % cap).toInt()
            var written = -1
            val countLong = count.toLong()
            val colsLong = columns.toLong()

            for (c in 0 until columns) {
                val fStart = ((c.toLong() * countLong + colsLong - 1L) / colsLong).toInt()
                val fEnd = (((c + 1L) * countLong + colsLong - 1L) / colsLong).toInt()
                val base = outOffset + c * COLUMNS_STRIDE
                if (fEnd <= fStart) {
                    if (written >= 0) {
                        System.arraycopy(out, outOffset + written * COLUMNS_STRIDE, out, base, COLUMNS_STRIDE)
                        written = c
                    }
                    continue
                }
                var idx = startIdx + fStart
                if (idx >= cap) idx -= cap
                var pos = idx * 2
                val l0 = buf[pos]
                val r0 = buf[pos + 1]
                var minL = l0; var maxL = l0
                var minR = r0; var maxR = r0
                val s0 = l0 + r0
                val d0 = l0 - r0
                var minS = s0; var maxS = s0
                var minD = d0; var maxD = d0
                var rem = fEnd - fStart - 1
                idx++
                if (idx >= cap) idx = 0
                while (rem > 0) {
                    val run = minOf(rem, cap - idx)
                    pos = idx * 2
                    val endPos = pos + run * 2
                    while (pos < endPos) {
                        val l = buf[pos]
                        val r = buf[pos + 1]
                        pos += 2
                        val s = l + r
                        val d = l - r
                        if (l < minL) minL = l else if (l > maxL) maxL = l
                        if (r < minR) minR = r else if (r > maxR) maxR = r
                        if (s < minS) minS = s else if (s > maxS) maxS = s
                        if (d < minD) minD = d else if (d > maxD) maxD = d
                    }
                    rem -= run
                    idx += run
                    if (idx >= cap) idx = 0
                }
                out[base] = minL; out[base + 1] = maxL
                out[base + 2] = minR; out[base + 3] = maxR
                out[base + 4] = minS; out[base + 5] = maxS
                out[base + 6] = minD; out[base + 7] = maxD
                written = c
            }
            return columns
        }
    }

    /** Blocks until `framesWritten - cursor >= needed`, or the timeout elapses. */    fun awaitFrames(cursor: Long, needed: Int, timeoutMs: Long): Boolean {
        lock.withLock {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!stopped && framesWritten - cursor < needed) {
                if (framesWritten - cursor >= needed) break
                val remain = deadline - System.nanoTime()
                if (remain <= 0) return false
                try {
                    cond.await(remain, TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !stopped && framesWritten - cursor >= needed
        }
    }

    companion object {
        /** Floats written per column by [stereoEnvelope]. */
        const val COLUMNS_STRIDE = 8
    }
}
