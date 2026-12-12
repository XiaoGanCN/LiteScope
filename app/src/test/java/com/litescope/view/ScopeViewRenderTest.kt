package com.litescope.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.litescope.core.Prefs
import com.litescope.core.ScopeHub
import com.litescope.dsp.Colormaps
import com.litescope.dsp.LevelFrame
import com.litescope.dsp.SpectrumFrame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.PI
import kotlin.math.sin

/**
 * Rasterises every scope view with real Skia (Robolectric native graphics) and checks that the
 * drawing code puts ink on the canvas instead of crashing or painting nothing.
 *
 * This covers the whole view layer: grid, traces, textures, readouts and the waterfall bitmap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScopeViewRenderTest {

    private val width = 720
    private val height = 320

    private fun hub(): ScopeHub {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return ScopeHub.get(context)
    }

    /** Renders [view] into a fresh bitmap and returns it. */
    private fun render(view: View): Bitmap {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    /** Number of pixels that differ from the flat background colour. */
    private fun inkCount(bitmap: Bitmap): Int {
        var ink = 0
        val background = bitmap.getPixel(1, 1)
        for (y in 0 until bitmap.height step 3) {
            for (x in 0 until bitmap.width step 3) {
                if (bitmap.getPixel(x, y) != background) ink++
            }
        }
        return ink
    }

    /** Feeds the ring buffer with a two tone signal so the time domain views have data. */
    private fun fillBus(hub: ScopeHub) {
        hub.onCaptureFormatChanged(48000)
        val frames = 48000
        val buffer = FloatArray(frames * 2) { i ->
            val n = i / 2
            when (i % 2) {
                0 -> (0.6 * sin(2.0 * PI * 1000.0 * n / 48000.0)).toFloat()
                else -> (0.6 * sin(2.0 * PI * 1000.0 * n / 48000.0)).toFloat()
            }
        }
        hub.bus.write(buffer, frames, 2)
    }

    private fun syntheticSpectrumFrame(hub: ScopeHub): SpectrumFrame {
        val bins = 1024
        val binHz = (hub.bus.sampleRate / 2f) / bins
        val db = FloatArray(bins) { i ->
            // A peak around 1 kHz on a sloped noise floor.
            val hz = i * binHz
            val bump = Math.exp(-((hz - 1000f) * (hz - 1000f) / 200000f).toDouble())
            (-90f + 30f * bump).toFloat()
        }
        return SpectrumFrame(db, bins, hub.bus.sampleRate, binHz, 1000f, -60f, 1L)
    }

    @Test
    fun spectrumViewDrawsGridTraceAndReadout() {
        val hub = hub()
        fillBus(hub)
        hub.publishSpectrum(syntheticSpectrumFrame(hub))
        val view = SpectrumView(ApplicationProvider.getApplicationContext())
        val ink = inkCount(render(view))
        assertNull(view.lastRenderError)
        assertTrue("spectrum drew nothing", ink > 500)
    }

    @Test
    fun waterfallViewDrawsHistory() {
        val hub = hub()
        fillBus(hub)
        val frame = syntheticSpectrumFrame(hub)
        hub.publishSpectrum(frame)
        repeat(64) { hub.waterfall.push(frame.db, frame.bins, -100f, 0f) }
        val view = WaterfallView(ApplicationProvider.getApplicationContext())
        val ink = inkCount(render(view))
        assertNull(view.lastRenderError)
        assertTrue("waterfall drew nothing", ink > 500)
    }

    @Test
    fun waveformViewDrawsBothStereoLayouts() {
        val hub = hub()
        fillBus(hub)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        Prefs.get(context).waveStereoMode = 0
        val combinedView = WaveformView(context)
        val combined = inkCount(render(combinedView))
        assertNull(combinedView.lastRenderError)
        assertTrue("overlay wave drew nothing", combined > 300)

        Prefs.get(context).waveStereoMode = 1
        val splitView = WaveformView(context)
        val split = inkCount(render(splitView))
        assertNull(splitView.lastRenderError)
        assertTrue("split wave drew nothing", split > 300)

        Prefs.get(context).waveStereoMode = 2
        val sumView = WaveformView(context)
        val sum = inkCount(render(sumView))
        assertNull(sumView.lastRenderError)
        assertTrue("summed wave drew nothing", sum > 300)
    }

    @Test
    fun vectorScopeDrawsAPhosphorTrace() {
        val hub = hub()
        fillBus(hub)
        hub.publishLevels(
            LevelFrame(0.6f, 0.6f, 0.4f, 0.4f, 0.6f, 0.6f, 1f, 0.4f, 0f, 1.2f, 0.8f, 0L, 1L)
        )
        val view = VectorScopeView(ApplicationProvider.getApplicationContext())
        val ink = inkCount(render(view))
        assertNull(view.lastRenderError)
        assertTrue("vector scope drew nothing", ink > 200)
    }

    @Test
    fun meterViewDrawsBarsAndReadouts() {
        val hub = hub()
        fillBus(hub)
        hub.publishLevels(
            LevelFrame(
                peakL = 0.8f,
                peakR = 0.5f,
                rmsL = 0.4f,
                rmsR = 0.25f,
                holdL = 0.9f,
                holdR = 0.7f,
                correlation = 0.35f,
                midRms = 0.3f,
                sideRms = 0.2f,
                sumPeak = 1.4f,
                sumRms = 0.6f,
                clippedAt = SystemClock.elapsedRealtime(),
                seq = 1L
            )
        )
        val view = MeterView(ApplicationProvider.getApplicationContext())
        val ink = inkCount(render(view))
        assertNull(view.lastRenderError)
        assertTrue("meters drew nothing", ink > 200)
    }

    @Test
    fun colormapTablesAreDistinctAndMonotonicInLength() {
        val magma = Colormaps.lut(com.litescope.dsp.Colormap.MAGMA)
        val ice = Colormaps.lut(com.litescope.dsp.Colormap.ICE)
        assertTrue(magma.size == Colormaps.LEVELS)
        assertTrue(magma.first() != magma.last())
        assertTrue(ice.first() != ice.last())
        assertTrue(magma.last() != ice.last())
    }

    @Test
    fun allBackdropsAndHorizontalMeterRenderCleanly() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val hub = hub()
        val prefs = Prefs.get(context)
        fillBus(hub)
        hub.publishSpectrum(syntheticSpectrumFrame(hub))
        hub.publishLevels(
            LevelFrame(0.8f, 0.25f, 0.5f, 0.15f, 0.85f, 0.3f, 0.7f, 0.35f, 0.1f, 1.0f, 0.6f, 0L, 2L)
        )
        for (backdrop in 0..3) {
            prefs.scopeBackdrop = backdrop
            val view = SpectrumView(context)
            val ink = inkCount(render(view))
            assertNull("backdrop $backdrop failed", view.lastRenderError)
            assertTrue("backdrop $backdrop drew nothing", ink > 500)
        }
        prefs.scopeBackdrop = 0

        // Horizontal meter layout (both Under bars and On bars) + vertical + dBFS formatting.
        val meter = MeterView(context)
        org.junit.Assert.assertEquals("-6.0", meter.dbText(-6.02f))
        org.junit.Assert.assertEquals("-∞", meter.dbText(-120f))
        for (mode in intArrayOf(MeterView.LABEL_UNDER, MeterView.LABEL_ON_BAR)) {
            prefs.meterLabelPosition = mode
            // Landscape aspect (720 x 140)
            meter.measure(
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(140, View.MeasureSpec.EXACTLY)
            )
            meter.layout(0, 0, 720, 140)
            val bmp = Bitmap.createBitmap(720, 140, Bitmap.Config.ARGB_8888)
            meter.draw(Canvas(bmp))
            assertNull("landscape meter mode $mode failed", meter.lastRenderError)
            assertTrue("landscape meter mode $mode drew nothing", inkCount(bmp) > 150)

            // Portrait aspect (160 x 320)
            meter.measure(
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
            )
            meter.layout(0, 0, 160, 320)
            val bmpV = Bitmap.createBitmap(160, 320, Bitmap.Config.ARGB_8888)
            meter.draw(Canvas(bmpV))
            assertNull("portrait meter mode $mode failed", meter.lastRenderError)
            assertTrue("portrait meter mode $mode drew nothing", inkCount(bmpV) > 150)
        }
        prefs.meterLabelPosition = MeterView.LABEL_UNDER

        // Reworked frequency scale marks across linear, blended, log and zoomed spans.
        for (blend in floatArrayOf(0f, 0.5f, 1f)) {
            prefs.freqScaleBlend = blend
            val spec = SpectrumView(context)
            assertTrue("spectrum blend=$blend drew nothing", inkCount(render(spec)) > 400)
            assertNull(spec.lastRenderError)
        }
        hub.freqAxis.setRange(1000f, 1050f)
        val zoomedSpec = SpectrumView(context)
        assertTrue("zoomed spectrum drew nothing", inkCount(render(zoomedSpec)) > 400)
        assertNull(zoomedSpec.lastRenderError)
        // Step-aware tick formatting must preserve decimals when zoomed in close.
        org.junit.Assert.assertEquals("1.00k", zoomedSpec.formatTickHz(1000f, 10f))
        org.junit.Assert.assertEquals("1.01k", zoomedSpec.formatTickHz(1010f, 10f))
        org.junit.Assert.assertEquals("1.02k", zoomedSpec.formatTickHz(1020f, 10f))
        org.junit.Assert.assertEquals("1.025k", zoomedSpec.formatTickHz(1025f, 25f))
        org.junit.Assert.assertEquals("10.1k", zoomedSpec.formatTickHz(10100f, 100f))
        org.junit.Assert.assertEquals("1k", zoomedSpec.formatTickHz(1000f, 1000f))
        org.junit.Assert.assertEquals("10k", zoomedSpec.formatTickHz(10000f, 10000f))
        org.junit.Assert.assertEquals("440.5", zoomedSpec.formatTickHz(440.5f, 0.5f))
        hub.freqAxis.reset()
        prefs.freqScaleBlend = 1f
    }

    @Test
    fun levelMeterTracksPerChannelClipTimestamps() {
        val meter = com.litescope.audio.LevelMeter()
        val buf = FloatArray(128 * 2)
        // Clip left channel only; right channel stays quiet.
        for (i in 0 until 128) {
            buf[i * 2] = 1.0f
            buf[i * 2 + 1] = 0.2f
        }
        val frame = meter.process(buf, 128, 1500)
        assertTrue("left channel should have clipped", frame.clippedAtL > 0L)
        org.junit.Assert.assertEquals("right channel must not latch clip", 0L, frame.clippedAtR)
    }

    @Test
    fun launcherAndStatusIconsRenderCleanly() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val ids = intArrayOf(
            com.litescope.R.mipmap.ic_launcher,
            com.litescope.R.drawable.ic_launcher_background,
            com.litescope.R.drawable.ic_launcher_foreground,
            com.litescope.R.drawable.ic_launcher_monochrome,
            com.litescope.R.drawable.ic_stat_scope,
            com.litescope.R.drawable.ic_tile
        )
        for (resId in ids) {
            val drawable = androidx.core.content.ContextCompat.getDrawable(context, resId)
            org.junit.Assert.assertNotNull("failed to load drawable $resId", drawable)
            val bmp = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
            drawable!!.setBounds(0, 0, 192, 192)
            drawable.draw(Canvas(bmp))
            assertTrue("icon $resId drew nothing", inkCount(bmp) > 20)
        }
    }

    @Test
    fun cursorStoreClearResetsActiveCursor() {
        val store = com.litescope.core.CursorStore()
        val c = store.add(1000f)
        org.junit.Assert.assertSame(c, store.active)
        store.clear()
        assertNull(store.active)
        assertTrue(store.isEmpty)
    }
}
