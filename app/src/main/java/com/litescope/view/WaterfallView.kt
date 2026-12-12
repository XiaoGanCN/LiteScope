package com.litescope.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.litescope.dsp.Colormap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Scrolling spectrogram.
 *
 * Shares the frequency axis with the spectrum scope when *linked*, which also mirrors the
 * measurement cursors, so the two tools stay column-aligned when snapped together. Time labels live
 * in the dedicated gutter on the left; frequency labels sit under the plot.
 *
 * Gestures: pinch = zoom frequency, drag = pan, tap = freeze/unfreeze, long press = clear history,
 * double tap = reset zoom.
 */
class WaterfallView(context: Context) : FreqScopeView(context, TOOL_ID) {

    // Nearest neighbour on purpose: filtering blends neighbouring rows together, which reads as a
    // smearing "jelly" edge at high row rates or with a short history.
    private val bitmapPaint = Paint()
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rasterizer = com.litescope.core.WaterfallBuffer.Rasterizer()
    private var image: Bitmap? = null
    private val imageRect = RectF()
    private var frequencyEdges = FloatArray(0)
    private var edgesAxis: com.litescope.core.FreqAxis? = null
    private var edgesAxisVersion = -1
    private var edgesWidth = -1

    override fun drawScope(canvas: Canvas) {
        drawBackdrop(canvas)
        val p = palette
        val showLabels = width > dp(140f) && height > dp(70f)
        val left = if (showLabels) dp(ScopeMetrics.GUTTER_LEFT_DP) else dp(ScopeMetrics.PAD_DP)
        val top = dp(ScopeMetrics.PAD_DP)
        val right = width - dp(ScopeMetrics.PAD_DP)
        val bottom = height - (if (showLabels) dp(ScopeMetrics.GUTTER_BOTTOM_DP) else dp(ScopeMetrics.PAD_DP))
        if (right - left < 8f || bottom - top < 8f) return
        setPlot(left, right - left)

        val snapshot = hub.waterfall.snapshot()
        if (snapshot.rows.isNotEmpty()) {
            val pixelWidth = (right - left).roundToInt().coerceAtLeast(1)
            val pixelHeight = (bottom - top).roundToInt().coerceAtLeast(1)
            val a = axis()
            if (edgesAxis !== a || edgesAxisVersion != a.version || edgesWidth != pixelWidth) {
                if (frequencyEdges.size != pixelWidth + 1) frequencyEdges = FloatArray(pixelWidth + 1)
                val invW = 1f / pixelWidth
                for (x in frequencyEdges.indices) {
                    frequencyEdges[x] = a.xToHz(x * invW, 1f)
                }
                edgesAxis = a
                edgesAxisVersion = a.version
                edgesWidth = pixelWidth
            }
            val floorDb = prefs.dbFloor.toFloat()
            val topDb = prefs.dbTop.toFloat().coerceAtLeast(floorDb + 10f)
            val pixels = rasterizer.render(snapshot, pixelWidth, pixelHeight, frequencyEdges,
                prefs.waterfallHistorySec, prefs.waterfallNewestOnTop,
                floorDb, topDb, Colormap.fromOrdinal(prefs.waterfallColormap))
            var bmp = image
            val recreated = bmp == null || bmp.width != pixelWidth || bmp.height != pixelHeight
            if (recreated) {
                // Do not recycle a bitmap that a hardware display list may still reference.
                bmp = Bitmap.createBitmap(pixelWidth, pixelHeight, Bitmap.Config.ARGB_8888)
                image = bmp
            }
            if (recreated || rasterizer.lastRenderChanged) {
                bmp!!.setPixels(pixels, 0, pixelWidth, 0, 0, pixelWidth, pixelHeight)
            }
            imageRect.set(left, top, right, bottom)
            canvas.drawBitmap(bmp!!, null, imageRect, bitmapPaint)
        } else {
            label(canvas, "waterfall history empty", left + dp(6f), top + dp(16f), p.dim)
        }

        applyGridColors()
        drawFrequencyGrid(canvas, left, top, right, bottom, bottom + dp(10f))
        if (showLabels) drawTimeGutter(canvas, top, bottom, left)
        drawCursors(canvas, top, bottom, handleAtBottom = true, drawLabels = true) { cursor ->
            val level = snapshot.rows.lastOrNull()?.let { row ->
                val i = (cursor.hz / snapshot.binHz).roundToInt().coerceIn(0, snapshot.bins - 1)
                row.db[i]
            }
            val hzText = formatHzForSpan(cursor.hz, axis().spanHz)
            val base = if (level != null) {
                String.format(java.util.Locale.US, "%s  %.1f dB", hzText, level)
            } else {
                hzText
            }
            if (prefs.cursorNoteEnabled) {
                val note = com.litescope.dsp.Notes.describe(cursor.hz, prefs.tuningHz.toFloat())
                if (note.isNotEmpty()) "$base  $note" else base
            } else {
                base
            }
        }
        if (prefs.showReadout) drawReadout(canvas, left, top, right, bottom)
    }

    /** Age labels down the dedicated left gutter, with clean adaptive time steps and ticks. */
    private fun drawTimeGutter(canvas: Canvas, top: Float, bottom: Float, plotLeft: Float) {
        val seconds = prefs.waterfallHistorySec
        if (seconds <= 0f) return
        val plotH = (bottom - top).coerceAtLeast(1f)
        val p = palette
        tickPaint.color = p.gridMajor
        tickPaint.strokeWidth = dp(1f)

        val targetTicks = (plotH / dp(30f)).coerceIn(2f, 8f)
        val rawStep = seconds / targetTicks
        val step = TIME_STEPS.firstOrNull { it >= rawStep } ?: 60f
        val notch = dp(3f)
        val newestOnTop = prefs.waterfallNewestOnTop

        var age = step
        var lastLabelY = -1e9f
        var minLabelY = Float.MAX_VALUE
        while (age <= seconds + 0.01f) {
            val fraction = (age / seconds).coerceIn(0f, 1f)
            val y = top + (if (newestOnTop) fraction else 1f - fraction) * plotH
            canvas.drawLine(plotLeft - notch, y, plotLeft + dp(3f), y, tickPaint)
            val labelY = (y + dp(3f)).coerceIn(top + dp(8f), bottom - dp(2f))
            val fits = if (newestOnTop) (labelY - lastLabelY >= dp(12f)) else (minLabelY - labelY >= dp(12f))
            if (fits) {
                label(canvas, formatAge(age), plotLeft - notch - dp(2f), labelY, p.dim, Paint.Align.RIGHT)
                lastLabelY = labelY
                minLabelY = labelY
            }
            age += step
        }
    }

    private fun formatAge(sec: Float): String {
        val s = sec.roundToInt()
        return when {
            sec >= 60f && s % 60 == 0 -> "-${s / 60}m"
            sec >= 60f -> "-${s / 60}m${s % 60}"
            kotlin.math.abs(sec - s) < 0.05f -> "-${s}s"
            else -> String.format(java.util.Locale.US, "-%.1fs", sec)
        }
    }

    private fun drawReadout(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val p = palette
        val wf = hub.waterfall
        val wanted = prefs.waterfallRowsPerSecond(wf.bins.coerceAtLeast(1))
        val rowsPerSecond = hub.actualWaterfallRowsPerSecond
            .takeIf { it > 0.5f }?.coerceAtMost(wanted) ?: wanted
        val map = Colormap.fromOrdinal(prefs.waterfallColormap).label
        val linkedTag = if (linked) " · linked" else ""
        val frozen = if (prefs.waterfallFreeze) " · HOLD" else ""
        val text = String.format(
            java.util.Locale.US,
            "%.1fs · %.0f rows/s · %s%s%s",
            prefs.waterfallHistorySec,
            rowsPerSecond,
            map,
            linkedTag,
            frozen
        )
        val w = labelWidth(text) + dp(10f)
        drawPanel(canvas, left + dp(3f), top + dp(3f), min(left + dp(3f) + w, right), top + dp(17f))
        label(
            canvas,
            text,
            left + dp(7f),
            top + dp(14f),
            if (prefs.waterfallFreeze) p.warn else p.text
        )
        val a = axis()
        val span = a.spanHz
        val rangeText = "${formatHzForSpan(a.startHz, span)} – ${formatHzForSpan(a.endHz, span)}"
        val rangeWidth = labelWidth(rangeText)
        if (right - dp(4f) - rangeWidth >= lastTickLabelRight + dp(8f)) {
            label(canvas, rangeText, right - dp(4f), bottom - dp(2f), p.dim, Paint.Align.RIGHT)
        }
    }

    override fun onScopeLongPress(x: Float, y: Float) {
        hub.clearWaterfall()
        invalidate()
    }

    override fun onScopeTap(x: Float, y: Float) {
        prefs.waterfallFreeze = !prefs.waterfallFreeze
        invalidate()
    }

    override fun resetAxis() {
        super.resetAxis()
        invalidate()
    }

    companion object {
        const val TOOL_ID = "waterfall"
        private val TIME_STEPS = floatArrayOf(0.5f, 1f, 2f, 3f, 5f, 10f, 15f, 20f, 30f, 60f)
    }
}
