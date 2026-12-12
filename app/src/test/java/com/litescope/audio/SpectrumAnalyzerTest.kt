package com.litescope.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.litescope.core.ScopeHub
import com.litescope.dsp.SpectrumFrame
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpectrumAnalyzerTest {
    private lateinit var hub: ScopeHub
    private lateinit var analyzer: SpectrumAnalyzer

    @Before fun setup() {
        hub = ScopeHub.get(ApplicationProvider.getApplicationContext<Context>())
        hub.prefs.clearAll()
        hub.bus.configure(48000, 6f)
        analyzer = SpectrumAnalyzer(hub)
    }

    private fun invoke(name: String, vararg args: Any): Any? {
        val method = SpectrumAnalyzer::class.java.declaredMethods.single {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        return method.invoke(analyzer, *args)
    }

    private fun field(name: String): Any? = SpectrumAnalyzer::class.java.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(analyzer)
    }

    private fun configure() {
        invoke("reconfigure", invoke("currentConfig")!!)
    }

    @Test fun cosmeticAndLiveSpectrumSettingsDoNotInvalidatePipeline() {
        val original = invoke("currentConfig")
        hub.prefs.dbFloor = -120
        hub.prefs.spectrumAveraging = 0.9f
        hub.prefs.spectrumTilt = true
        assertEquals(original, invoke("currentConfig"))
        hub.prefs.spectrumChannel = 1
        assertNotEquals(original, invoke("currentConfig"))
    }

    @Test fun reconfigurationStartsAtLatestWindowAndCaptureEpochInvalidatesConfig() {
        hub.bus.write(FloatArray(48000 * 2), 48000)
        configure()
        assertEquals(48000L - 2048L, field("cursor"))
        val original = invoke("currentConfig")
        hub.bus.configure(48000, 6f)
        assertNotEquals(original, invoke("currentConfig"))
    }

    @Test fun decimationHopIsInCaptureSamplesAndTimestampIsWindowEnd() {
        hub.prefs.analysisDivisor = 3
        configure()
        val hopOut = field("hopOut") as Int
        assertEquals(hopOut * 3, field("hopIn"))
        invoke("consumeAnalysis", FloatArray(2048), 2048)
        val frame = hub.spectrum.get()!!
        assertEquals(2048.0 * 3 / 48000, frame.timeSeconds, 1e-12)
        assertEquals(hopOut.toDouble() / 16000, frame.hopSeconds, 1e-12)
    }

    @Test fun hopLargerThanFftCarriesSkipAcrossReadChunks() {
        hub.prefs.fftSize = 256
        configure()
        assertEquals(800, field("hopOut"))
        invoke("consumeAnalysis", FloatArray(256), 256)
        val first = hub.spectrum.get()!!
        invoke("consumeAnalysis", FloatArray(400), 400)
        assertSame(first, hub.spectrum.get())
        invoke("consumeAnalysis", FloatArray(400), 400)
        val second = hub.spectrum.get()!!
        assertEquals(first.seq + 1, second.seq)
        assertEquals(256.0 / 48000, first.timeSeconds, 1e-12)
        assertEquals(1056.0 / 48000, second.timeSeconds, 1e-12)
    }

    @Test fun waterfallIsRawWhileSpectrumRetainsTiltAndAveraging() {
        hub.prefs.fftSize = 1024
        hub.prefs.spectrumTilt = true
        hub.prefs.spectrumAveraging = 0.9f
        configure()
        val tone = FloatArray(1024) { (0.5 * sin(2 * PI * 64 * it / 1024)).toFloat() }
        invoke("consumeAnalysis", tone, tone.size)
        val first = hub.spectrum.get()!!
        val raw = first.waterfallDb[64]
        assertTrue(first.db[64] > raw)
        invoke("consumeAnalysis", FloatArray(800), 800)
        val next = hub.spectrum.get()!!
        assertTrue(next.waterfallDb[64] < raw)
        assertTrue(next.db[64] > next.waterfallDb[64])
    }

    @Test fun legacyFrameDefaultsRemainSourceCompatible() {
        val db = floatArrayOf(-12f)
        val frame = SpectrumFrame(db, 1, 48000, 1f, 0f, -12f, 0L)
        assertSame(db, frame.waterfallDb)
        assertTrue(frame.timeSeconds.isNaN())
        assertTrue(frame.hopSeconds.isNaN())
    }
}
