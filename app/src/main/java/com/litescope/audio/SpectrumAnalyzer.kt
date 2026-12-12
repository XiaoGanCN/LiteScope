package com.litescope.audio

import com.litescope.core.ScopeHub
import com.litescope.dsp.Fft
import com.litescope.dsp.FirDecimator
import com.litescope.dsp.SpectrumFrame
import com.litescope.dsp.WindowType
import com.litescope.dsp.Windows
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * Turns the raw capture stream into spectrum frames.
 *
 * Pipeline per block: read `hopIn` stereo frames -> measure levels -> down-mix to the selected
 * channel -> optional FIR decimation to the analysis sample rate -> overlapping windows through a
 * FIFO -> windowed FFT -> dBFS conversion with tilt and averaging -> publish.
 *
 * The frame rate is bounded twice: by the requested overlap and by [MAX_FRAMES_PER_SECOND], so a
 * small FFT cannot burn the CPU on a fast device.
 */
class SpectrumAnalyzer(private val hub: ScopeHub) : Thread("LiteScope-FFT") {

    @Volatile
    private var running = true

    private val levelMeter = LevelMeter()

    /** Only changes to the sample pipeline invalidate queued audio and FFT state. */
    private data class DspConfig(
        val captureRate: Int,
        val captureGeneration: Long,
        val divisor: Int,
        val fftSize: Int,
        val windowType: WindowType,
        val overlap: Int,
        val channel: Int
    )

    private var config: DspConfig? = null

    private fun currentConfig(): DspConfig {
        val prefs = hub.prefs
        val rate = hub.bus.sampleRate
        val requestedDivisor = prefs.analysisDivisor.coerceAtLeast(1)
        return DspConfig(
            captureRate = rate,
            captureGeneration = hub.bus.captureGeneration,
            divisor = if (rate % requestedDivisor == 0) requestedDivisor else 1,
            fftSize = prefs.fftSize,
            windowType = WindowType.fromName(prefs.windowType),
            overlap = prefs.fftOverlap,
            channel = prefs.spectrumChannel
        )
    }

    private var fftSize = 2048
    private var fft = Fft(2048)
    private var window = FloatArray(2048)
    private var invNormFactor = 1f / 1024f
    private var re = FloatArray(2048)
    private var im = FloatArray(2048)
    private var mag = FloatArray(1024)
    private var averaged = FloatArray(1024)
    private var tiltOctaves = FloatArray(1024)
    private var firstFrame = true

    private var div = 1
    private var decimator: FirDecimator? = null
    private var analysisRate = 48000
    private var hopIn = 1024
    private var hopOut = 1024

    private var block = FloatArray(4096)
    private var mono = FloatArray(4096)
    private var decimated = FloatArray(4096)
    private var fifo = FloatArray(8192)
    private var fifoLen = 0
    // Analysis samples still to skip when a hop extends beyond buffered audio.
    private var pendingSkip = 0
    // Exclusive capture-sample position represented by the first analysis sample in the FIFO.
    private var fifoFirstSampleEnd = 0L

    private var cursor = -1L
    private var seq = 0L

    fun shutdown() {
        running = false
        interrupt()
        hub.bus.stop()
    }

    override fun run() {
        while (running) {
            val bus = hub.bus
            val prefs = hub.prefs
            if (bus.capacity == 0 || bus.sampleRate <= 0) {
                sleepQuietly(50)
                continue
            }
            val nextConfig = currentConfig()
            if (nextConfig != config) reconfigure(nextConfig)
            // A ring overrun or capture restart is a discontinuity, not an adjacent FFT window.
            if (cursor < bus.oldestFrame || cursor > bus.totalFrames) {
                resetStream()
            }
            if (!bus.awaitFrames(cursor, hopIn, WAIT_MS)) {
                if (!running) break
                if (bus.stopped) sleepQuietly(80)
                continue
            }
            // Configuration can change while awaitFrames releases the bus lock. Do not interpret
            // a new capture epoch (or obsolete DSP settings) with the previous pipeline state.
            if (currentConfig() != config || cursor < bus.oldestFrame) continue
            val got = bus.copyStereo(block, cursor, hopIn)
            if (got <= 0) {
                sleepQuietly(10)
                continue
            }
            cursor += got
            hub.publishLevels(levelMeter.process(block, got, prefs.meterHoldMs))

            val monoCount = downmix(block, got, nextConfig.channel, mono)
            val decCount = if (decimator != null) {
                decimator!!.process(mono, monoCount, decimated)
            } else {
                System.arraycopy(mono, 0, decimated, 0, monoCount)
                monoCount
            }
            consumeAnalysis(decimated, decCount)
        }
    }

    private fun reconfigure(nextConfig: DspConfig) {
        val bus = hub.bus
        config = nextConfig

        fftSize = nextConfig.fftSize
        fft = Fft(fftSize)
        val windowType = nextConfig.windowType
        window = Windows.coefficients(windowType, fftSize)
        invNormFactor = 1f / ((fftSize / 2f) * Windows.coherentGain(windowType))
        val bins = fftSize / 2
        re = FloatArray(fftSize)
        im = FloatArray(fftSize)
        mag = FloatArray(bins)
        averaged = FloatArray(bins)
        firstFrame = true

        val captureRate = nextConfig.captureRate
        val d = nextConfig.divisor
        div = d
        decimator = if (d > 1) FirDecimator(d) else null
        analysisRate = captureRate / d

        val binHz = analysisRate.toFloat() / fftSize
        tiltOctaves = FloatArray(bins) { k ->
            val f = max(k * binHz, 20f)
            log2(f / 1000f)
        }

        val overlapHop = when (nextConfig.overlap) {
            0 -> fftSize
            1 -> fftSize / 2
            else -> fftSize / 4
        }.coerceAtLeast(1)
        val minHop = ((analysisRate + MAX_FRAMES_PER_SECOND - 1) / MAX_FRAMES_PER_SECOND)
            .coerceAtLeast(1)
        hopOut = max(overlapHop, minHop)

        // A hop is measured in analysis samples: each consumes d capture samples. Bound read
        // chunks independently; a small ring must not silently increase the FFT publication rate.
        val maxIn = (bus.capacity / 2).coerceAtLeast(d)
        hopIn = min(hopOut.toLong() * d, maxIn.toLong()).toInt()
        hopIn = ((hopIn / d) * d).coerceAtLeast(d)

        block = FloatArray(hopIn * 2)
        mono = FloatArray(hopIn)
        decimated = FloatArray(hopIn / div + 2)
        fifo = FloatArray(fftSize + hopIn / div + 8)
        resetStream()
    }

    private fun resetStream() {
        val bus = hub.bus
        fifoLen = 0
        pendingSkip = 0
        firstFrame = true
        decimator?.reset()
        // Start with only the newest complete window, never replay the stored ring history.
        cursor = max(bus.oldestFrame, bus.totalFrames - fftSize.toLong() * div)
        fifoFirstSampleEnd = cursor + div
    }

    private fun downmix(buf: FloatArray, frames: Int, mode: Int, out: FloatArray): Int {
        var i = 0
        when (mode) {
            1 -> for (f in 0 until frames) {
                out[f] = buf[i]
                i += 2
            }
            2 -> for (f in 0 until frames) {
                out[f] = buf[i + 1]
                i += 2
            }
            else -> for (f in 0 until frames) {
                out[f] = (buf[i] + buf[i + 1]) * 0.5f
                i += 2
            }
        }
        return frames
    }

    private fun consumeAnalysis(src: FloatArray, count: Int) {
        appendFifo(src, count)
        val prefs = hub.prefs
        while (fifoLen >= fftSize) {
            publishFrame(prefs.spectrumAveraging, prefs.spectrumTilt, prefs.tiltDbPerOctave)
            val drop = min(hopOut, fifoLen)
            System.arraycopy(fifo, drop, fifo, 0, fifoLen - drop)
            fifoLen -= drop
            fifoFirstSampleEnd += drop.toLong() * div
            pendingSkip = hopOut - drop
        }
    }

    private fun appendFifo(src: FloatArray, count: Int) {
        if (count <= 0) return
        val skip = min(pendingSkip, count)
        pendingSkip -= skip
        fifoFirstSampleEnd += skip.toLong() * div
        val n = count - skip
        if (n <= 0) return
        check(n <= fifo.size - fifoLen) { "FFT FIFO overflow" }
        System.arraycopy(src, skip, fifo, fifoLen, n)
        fifoLen += n
    }

    private fun publishFrame(averaging: Float, tilt: Boolean, tiltSlope: Float) {
        for (i in 0 until fftSize) {
            re[i] = fifo[i] * window[i]
        }
        java.util.Arrays.fill(im, 0f)
        fft.transform(re, im)
        fft.magnitudes(re, im, mag)

        val bins = fftSize / 2
        val binHz = analysisRate.toFloat() / fftSize
        val s = averaging.coerceIn(0f, 0.95f)
        val oneMinusS = 1f - s
        val invNorm = invNormFactor
        val octaves = tiltOctaves
        var peakDb = -200f
        var peakBin = 0
        val waterfallDb = FloatArray(bins)
        val isFirst = firstFrame
        for (k in 0 until bins) {
            val amp = mag[k] * invNorm
            var db = 20f * log10(if (amp > 1e-9f) amp else 1e-9f)
            waterfallDb[k] = db
            if (tilt) {
                db += tiltSlope * octaves[k]
            }
            val v = if (isFirst) db else averaged[k] * s + db * oneMinusS
            averaged[k] = v
            if (v > peakDb) {
                peakDb = v
                peakBin = k
            }
        }
        firstFrame = false

        var peakHz = peakBin * binHz
        if (peakBin in 1 until bins - 1) {
            val a = mag[peakBin - 1]
            val b = mag[peakBin]
            val c = mag[peakBin + 1]
            val denom = a - 2f * b + c
            if (denom != 0f) {
                val delta = 0.5f * (a - c) / denom
                if (delta > -1f && delta < 1f) peakHz = (peakBin + delta) * binHz
            }
        }

        hub.publishSpectrum(
            SpectrumFrame(
                db = averaged.copyOf(bins),
                bins = bins,
                sampleRate = analysisRate,
                binHz = binHz,
                peakHz = peakHz,
                peakDb = peakDb,
                seq = seq++,
                timeSeconds = (fifoFirstSampleEnd + (fftSize - 1L) * div).toDouble() /
                    config!!.captureRate,
                waterfallDb = waterfallDb,
                hopSeconds = hopOut.toDouble() / analysisRate
            )
        )
    }

    private fun sleepQuietly(ms: Long) {
        try {
            sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val WAIT_MS = 200L
        private const val MAX_FRAMES_PER_SECOND = 60
    }
}
