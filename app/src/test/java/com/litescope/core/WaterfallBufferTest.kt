package com.litescope.core

import com.litescope.dsp.Colormap
import com.litescope.dsp.Colormaps
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class WaterfallBufferTest {
    private fun buffer(rate: Float = 10f, rows: Int = 32) = WaterfallBuffer().apply {
        configure(8, rows, 1f, rate)
    }
    private fun raster(b: WaterfallBuffer, width: Int = 8, height: Int = 10,
        history: Float = 1f, top: Boolean = true, floor: Float = -100f,
        map: Colormap = Colormap.MAGMA): IntArray = WaterfallBuffer.Rasterizer().render(
        b.snapshot(), width, height, FloatArray(width + 1) { it * 8f / width },
        history, top, floor, 0f, map)

    @Test fun everyFrameContributesToBucketAndSnapshotsAreImmutable() {
        val b = buffer()
        b.append(FloatArray(8) { -100f }, 8, 0.01)
        val old = b.snapshot()
        val impulse = FloatArray(8) { -100f }.apply { this[3] = 0f }
        b.append(impulse, 8, 0.02)
        impulse[3] = -100f
        b.append(FloatArray(8) { -100f }, 8, 0.09)
        assertEquals(1, b.snapshot().rows.size)
        assertEquals(0f, b.snapshot().rows.single().db[3], 0f)
        assertEquals(-100f, old.rows.single().db[3], 0f)
    }

    @Test fun startupAndRealTimeGapsStayEmptyAndOrientationReversesExactly() {
        val b = buffer()
        b.append(FloatArray(8) { 0f }, 8, 0.0)
        b.append(FloatArray(8) { 0f }, 8, 0.8)
        val down = raster(b, top = false)
        val up = raster(b, top = true)
        assertTrue(down.any { it == 0 })
        assertTrue(down.any { it != 0 })
        for (y in 0 until 10) for (x in 0 until 8)
            assertEquals(down[y * 8 + x], up[(9 - y) * 8 + x])
        // The gap is real time, not compressed into adjacent rows.
        assertEquals(0, down[5 * 8])
    }

    @Test fun everySingleBinPeakSurvivesFrequencyReduction() {
        val bright = Colormaps.lut(Colormap.MAGMA).last()
        for (bin in 0 until 8) {
            val b = buffer()
            b.append(FloatArray(8) { if (it == bin) 0f else -100f }, 8, 0.0)
            assertTrue("lost bin $bin", raster(b, width = 2).any { it == bright })
        }
    }

    @Test fun rangeAndPaletteRemapExistingHistory() {
        val b = buffer()
        b.append(FloatArray(8) { -50f }, 8, 0.0)
        val first = raster(b)
        val remapped = raster(b, floor = -60f)
        assertFalse(first.contentEquals(remapped))
        assertEquals(-50f, b.snapshot().rows.single().db[0], 0f)
    }

    @Test fun wrapClearAndEpochRestartNeverExposeStaleRows() {
        val b = buffer(rows = 8)
        repeat(20) { b.append(FloatArray(8) { it.toFloat() }, 8, it / 10.0) }
        assertEquals(8, b.snapshot().rows.size)
        assertEquals(12L, b.snapshot().rows.first().bucket)
        b.append(FloatArray(8) { -42f }, 8, 0.0)
        assertEquals(1, b.snapshot().rows.size)
        b.clear()
        assertFalse(b.hasData)
        assertTrue(raster(b).all { it == 0 })
    }

    @Test fun logarithmicPixelFootprintsPreservePeaksAndZoomRemapsHistory() {
        val b = buffer()
        b.append(FloatArray(8) { if (it == 6) 0f else -100f }, 8, 0.0)
        val r = WaterfallBuffer.Rasterizer()
        val edges = floatArrayOf(0f, 0.25f, 0.5f, 1f, 2f, 4f, 8f)
        val pixels = r.render(b.snapshot(), 6, 1, edges, 0.1f, true, -100f, 0f, Colormap.MAGMA)
        assertEquals(Colormaps.lut(Colormap.MAGMA).last(), pixels[5])
        val zoomed = r.render(b.snapshot(), 2, 1, floatArrayOf(5f, 6f, 7f),
            0.1f, true, -100f, 0f, Colormap.MAGMA)
        assertTrue(zoomed.any { it == Colormaps.lut(Colormap.MAGMA).last() })
    }

    @Test fun concurrentSnapshotsRemainCoherentDuringWritesAndClears() {
        val b = buffer()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val writer = Thread {
            try {
                repeat(500) { i ->
                    if (i % 77 == 0) b.clear()
                    b.append(FloatArray(8) { i.toFloat() }, 8, i / 10.0)
                }
            } catch (t: Throwable) { failure.set(t) }
        }
        writer.start()
        repeat(500) {
            val snapshot = b.snapshot()
            assertTrue(snapshot.rows.size <= 32)
            assertTrue(snapshot.rows.zipWithNext().all { (a, c) -> a.bucket < c.bucket })
            assertTrue(snapshot.rows.all { row -> row.db.size == snapshot.bins })
        }
        writer.join()
        assertNull(failure.get())
    }

    @Test fun bucketArrivalJitterDoesNotMoveStoredTimeCoordinates() {
        val b = buffer()
        listOf(0.0, 0.031, 0.099, 0.101, 0.29, 0.301).forEach {
            b.append(FloatArray(8) { -30f }, 8, it)
        }
        assertEquals(listOf(0L, 1L, 2L, 3L), b.snapshot().rows.map { it.bucket })
        assertEquals(0.301, b.snapshot().timeSeconds, 0.0)
    }

    @Test fun rasterizerReportsCacheHitsToSkipRedundantBitmapUploads() {
        val b = buffer()
        b.append(FloatArray(8) { -20f }, 8, 0.0)
        val r = WaterfallBuffer.Rasterizer()
        val edges = FloatArray(9) { it.toFloat() }
        val snap = b.snapshot()
        r.render(snap, 8, 10, edges, 1f, true, -100f, 0f, Colormap.MAGMA)
        assertTrue(r.lastRenderChanged)
        // Identical inputs must hit the cache and signal no upload needed.
        r.render(snap, 8, 10, edges, 1f, true, -100f, 0f, Colormap.MAGMA)
        assertFalse(r.lastRenderChanged)
        // Changing colormap invalidates the cache.
        r.render(snap, 8, 10, edges, 1f, true, -100f, 0f, Colormap.ICE)
        assertTrue(r.lastRenderChanged)
    }
}
