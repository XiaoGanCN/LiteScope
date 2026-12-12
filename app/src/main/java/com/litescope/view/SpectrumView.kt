package com.litescope.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import com.litescope.core.Cursor
import com.litescope.core.FreqAxis
import com.litescope.dsp.Notes
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Real-time spectrum analyser with a blended linear/log frequency axis, peak hold, optional pink
 * tilt, pinch zoom, and draggable measurement cursors.
 *
 * Gestures: pinch = zoom, drag = pan, double tap = reset zoom (peak trace and cursors are kept),
 * tap = add/remove a cursor, long press = lock a cursor / clear the peak trace.
 */
@SuppressLint("ClickableViewAccessibility") // gesture surface: touches drive zoom/pan/cursors
class SpectrumView(context: Context) : FreqScopeView(context, TOOL_ID) {

    private var peakDb = FloatArray(0)
    private var lastPeakDraw = 0L
    private val path = Path()
    private val fillPath = Path()
    private val holdPath = Path()
    private var fillShader: LinearGradient? = null
    private var shaderAccent = 0
    private var shaderTop = 0
    private var shaderBottom = 0

    // Cached pixel-column to FFT-bin mapping so drawScope does zero xToHz() binary searches per frame.
    private var mapAxis: FreqAxis? = null
    private var mapAxisVersion = -1
    private var mapPixelCount = 0
    private var mapBins = 0
    private var mapBinHz = 0f
    private var binStart = IntArray(0)
    private var binEnd = IntArray(0)
    private var binLo = IntArray(0)
    private var binHi = IntArray(0)
    private var binFrac = FloatArray(0)
    private var binValid = BooleanArray(0)

    private var draggingCursor: Cursor? = null
    private var dragAllowed = true
    private var dragStartX = 0f
    private var cursorMoved = false
    private var cursorLongPressed = false

    /** Long press detection for cursor touches (they are consumed before the gesture detector). */
    private val cursorLongPress = Runnable {
        val cursor = draggingCursor ?: return@Runnable
        if (!cursorMoved) {
            cursorLongPressed = true
            cursors.toggleLock(cursor)
            invalidate()
        }
    }

    override fun drawScope(canvas: Canvas) {
        drawBackdrop(canvas)
        val p = palette
        val showLabels = width > dp(150f) && height > dp(72f)
        val left = if (showLabels) dp(ScopeMetrics.GUTTER_LEFT_DP) else dp(ScopeMetrics.PAD_DP)
        val top = dp(ScopeMetrics.PAD_DP)
        val right = width - dp(ScopeMetrics.PAD_DP)
        val bottom = height - (if (showLabels) dp(ScopeMetrics.GUTTER_BOTTOM_DP) else dp(ScopeMetrics.PAD_DP))
        if (right - left < 8f || bottom - top < 8f) return
        setPlot(left, right - left)

        applyGridColors()
        drawFrequencyGrid(canvas, left, top, right, bottom, bottom + dp(10f))
        drawDbGrid(canvas, left, top, right, bottom, showLabels)

        val frame = hub.spectrum.get()
        if (frame == null || frame.bins == 0) {
            drawHint(canvas, left, top, "waiting for playback audio…")
            drawCursors(canvas, top, bottom, handleAtBottom = false, drawLabels = false)
            return
        }
        val floorDb = prefs.dbFloor.toFloat()
        val topDb = prefs.dbTop.toFloat().coerceAtLeast(floorDb + 10f)
        val invSpan = 1f / (topDb - floorDb).coerceAtLeast(1f)
        val plotHeight = bottom - top

        if (peakDb.size != frame.bins) peakDb = FloatArray(frame.bins) { floorDb }

        // ---- peak hold -------------------------------------------------------
        val now = SystemClock.uptimeMillis()
        val dt = if (lastPeakDraw == 0L) 0f else (now - lastPeakDraw) / 1000f
        lastPeakDraw = now
        val showHold = prefs.peakHold
        if (showHold && dt > 0f) {
            val decay = prefs.peakDecayDbPerSec * dt
            val dbArr = frame.db
            for (i in 0 until frame.bins) {
                val held = peakDb[i] - decay
                val cur = dbArr[i]
                peakDb[i] = if (cur > held) cur else held
            }
        } else if (!showHold && dt > 0f) {
            java.util.Arrays.fill(peakDb, floorDb)
        }

        val a = axis()
        val pixelCount = (right - left).toInt().coerceAtLeast(1) + 1
        ensureBinMap(a, pixelCount, right - left, frame.bins, frame.binHz)

        // ---- single-pass spectrum & peak-hold curves -------------------------
        // Preserves single-bin peaks when zoomed out and interpolates smoothly when zoomed in.
        path.reset()
        fillPath.reset()
        if (showHold) holdPath.reset()
        val dbArr = frame.db
        val pkArr = peakDb
        var started = false
        var lastX = left
        for (px in 0 until pixelCount) {
            if (!binValid[px]) continue
            val x = left + px
            val s = binStart[px]
            val e = binEnd[px]
            val db: Float
            val pk: Float
            if (e >= s) {
                var maxDb = dbArr[s]
                var maxPk = if (showHold) pkArr[s] else floorDb
                var b = s + 1
                while (b <= e) {
                    val v = dbArr[b]
                    if (v > maxDb) maxDb = v
                    if (showHold) {
                        val pv = pkArr[b]
                        if (pv > maxPk) maxPk = pv
                    }
                    b++
                }
                db = maxDb
                pk = maxPk
            } else {
                val lo = binLo[px]
                val hi = binHi[px]
                val frac = binFrac[px]
                val v0 = dbArr[lo]
                db = v0 + (dbArr[hi] - v0) * frac
                pk = if (showHold) {
                    val p0 = pkArr[lo]
                    p0 + (pkArr[hi] - p0) * frac
                } else floorDb
            }
            val y = top + (1f - (db - floorDb) * invSpan) * plotHeight
            if (!started) {
                path.moveTo(x, y)
                fillPath.moveTo(x, bottom)
                fillPath.lineTo(x, y)
                if (showHold) {
                    val hy = top + (1f - (pk - floorDb) * invSpan) * plotHeight
                    holdPath.moveTo(x, hy)
                }
                started = true
            } else {
                path.lineTo(x, y)
                fillPath.lineTo(x, y)
                if (showHold) {
                    val hy = top + (1f - (pk - floorDb) * invSpan) * plotHeight
                    holdPath.lineTo(x, hy)
                }
            }
            lastX = x
        }
        if (started) {
            fillPath.lineTo(lastX, bottom)
            fillPath.close()
            traceFillPaint.shader = gradient(top, bottom)
            canvas.drawPath(fillPath, traceFillPaint)
            traceFillPaint.shader = null
            tracePaint.color = p.accent
            drawTraced(canvas, path, tracePaint)
            if (showHold) {
                secondaryPaint.color = p.alpha(p.hold, 0.85f)
                canvas.drawPath(holdPath, secondaryPaint)
            }
        }

        drawCursors(canvas, top, bottom, handleAtBottom = false, drawLabels = true) { cursor ->
            val level = String.format(
                java.util.Locale.US,
                "%s  %.1f dB",
                formatHzForSpan(cursor.hz, a.spanHz),
                interpolate(frame, cursor.hz)
            )
            if (prefs.cursorNoteEnabled) {
                val note = Notes.describe(cursor.hz, prefs.tuningHz.toFloat())
                if (note.isNotEmpty()) "$level  $note" else level
            } else {
                level
            }
        }
        drawReadout(canvas, frame, left, top, right, bottom, showLabels)
    }

    private fun ensureBinMap(a: FreqAxis, pixelCount: Int, spanWidth: Float, bins: Int, binHz: Float) {
        if (mapAxis === a && mapAxisVersion == a.version && mapPixelCount == pixelCount &&
            mapBins == bins && mapBinHz == binHz
        ) return
        if (binStart.size < pixelCount) {
            binStart = IntArray(pixelCount)
            binEnd = IntArray(pixelCount)
            binLo = IntArray(pixelCount)
            binHi = IntArray(pixelCount)
            binFrac = FloatArray(pixelCount)
            binValid = BooleanArray(pixelCount)
        }
        val nyquist = binHz * bins
        val invBinHz = 1f / binHz
        val maxBinF = (bins - 1).toFloat()
        for (px in 0 until pixelCount) {
            val hzCenter = a.xToHz(px.toFloat(), spanWidth)
            val valid = hzCenter <= nyquist
            binValid[px] = valid
            if (!valid) continue
            val hz0 = a.xToHz((px - 0.5f).coerceAtLeast(0f), spanWidth)
            val hz1 = a.xToHz((px + 0.5f).coerceAtMost(spanWidth), spanWidth)
            val s = ceil(hz0 * invBinHz).toInt().coerceIn(0, bins)
            val e = floor(hz1 * invBinHz).toInt().coerceIn(-1, bins - 1)
            binStart[px] = s
            binEnd[px] = e
            if (e < s) {
                val pos = (hzCenter * invBinHz).coerceIn(0f, maxBinF)
                val lo = pos.toInt()
                val hi = (lo + 1).coerceAtMost(bins - 1)
                binLo[px] = lo
                binHi[px] = hi
                binFrac[px] = pos - lo
            }
        }
        mapAxis = a
        mapAxisVersion = a.version
        mapPixelCount = pixelCount
        mapBins = bins
        mapBinHz = binHz
    }

    private fun interpolate(frame: com.litescope.dsp.SpectrumFrame, hz: Float): Float {
        val pos = hz / frame.binHz
        val i0 = pos.toInt()
        val frac = pos - i0
        val v0 = frame.db[i0.coerceIn(0, frame.bins - 1)]
        val v1 = frame.db[(i0 + 1).coerceIn(0, frame.bins - 1)]
        return v0 + (v1 - v0) * frac.coerceIn(0f, 1f)
    }

    private fun drawDbGrid(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        showLabels: Boolean
    ) {
        applyGridColors()
        val floor = prefs.dbFloor
        val ceil = prefs.dbTop.coerceAtLeast(floor + 10)
        val range = (ceil - floor).toFloat()
        val plotH = (bottom - top).coerceAtLeast(1f)
        // Pick a clean dB step so labels always have at least ~18 dp vertical breathing room.
        val minSpacing = dp(18f)
        val step = when {
            plotH / (range / 5f) >= minSpacing -> 5
            plotH / (range / 10f) >= minSpacing -> 10
            plotH / (range / 15f) >= minSpacing -> 15
            plotH / (range / 20f) >= minSpacing -> 20
            else -> 30
        }
        val notch = dp(3f)
        // Snap grid lines to clean multiples of `step` (always highlighting 0 dBFS).
        var db = kotlin.math.floor(ceil.toDouble() / step).toInt() * step
        var lastLabelY = -1e9f
        while (db >= floor) {
            val y = top + (1f - (db - floor) / range) * plotH
            val isZero = db == 0
            val paint = if (isZero) gridMajorPaint else gridPaint
            canvas.drawLine(left, y, right, y, paint)
            if (showLabels) {
                canvas.drawLine(left - notch, y, left, y, gridMajorPaint)
                val labelY = (y + dp(3f)).coerceIn(top + dp(8f), bottom - dp(1f))
                if (labelY - lastLabelY >= dp(12f)) {
                    label(
                        canvas,
                        "$db",
                        left - notch - dp(2f),
                        labelY,
                        if (isZero) palette.text else palette.dim,
                        Paint.Align.RIGHT
                    )
                    lastLabelY = labelY
                }
            }
            db -= step
        }
    }

    private fun drawHint(canvas: Canvas, left: Float, top: Float, text: String) {
        label(canvas, text, left + dp(6f), top + dp(16f), palette.dim)
    }

    private fun drawReadout(
        canvas: Canvas,
        frame: com.litescope.dsp.SpectrumFrame,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        showLabels: Boolean
    ) {
        if (!prefs.showReadout) return
        val p = palette
        val note = if (prefs.cursorNoteEnabled) Notes.describe(frame.peakHz, prefs.tuningHz.toFloat()) else ""
        val chLabel = when (prefs.spectrumChannel) {
            1 -> "L"
            2 -> "R"
            else -> "L+R"
        }
        val text = if (note.isNotEmpty()) {
            String.format(
                java.util.Locale.US,
                "%s  %.1f dB  %s  [%s]",
                formatHz(frame.peakHz),
                frame.peakDb,
                note,
                chLabel
            )
        } else {
            String.format(
                java.util.Locale.US,
                "%s  %.1f dB  [%s]",
                formatHz(frame.peakHz),
                frame.peakDb,
                chLabel
            )
        }
        val w = labelWidth(text) + dp(10f)
        drawPanel(canvas, left + dp(3f), top + dp(3f), left + dp(3f) + w, top + dp(17f))
        label(canvas, text, left + dp(7f), top + dp(14f), p.text)

        val visible = cursors.visible()
        if (visible.size >= 2) {
            val (c0, c1) = deltaPair(visible)
            val dHz = abs(c1.hz - c0.hz)
            val dDb = abs(interpolate(frame, c1.hz) - interpolate(frame, c0.hz))
            val delta = String.format(
                java.util.Locale.US,
                "Δ %s  %.1f dB",
                formatHz(dHz),
                dDb
            )
            val dw = labelWidth(delta) + dp(10f)
            drawPanel(canvas, right - dw - dp(3f), top + dp(3f), right - dp(3f), top + dp(17f))
            label(canvas, delta, right - dw + dp(2f), top + dp(14f), p.accent)
        }
        if (showLabels) drawRangeText(canvas, right, bottom)
    }

    /**
     * The two cursors the delta readout refers to: the one the user just touched and its closest
     * neighbour, or simply the two lowest ones when nothing was touched yet. This keeps the readout
     * meaningful with any number of cursors on screen.
     */
    private fun deltaPair(visible: List<Cursor>): Pair<Cursor, Cursor> {
        val active = cursors.active
        if (active != null && visible.any { it === active }) {
            val other = visible.filter { it !== active }.minByOrNull { abs(it.hz - active.hz) }
            if (other != null) {
                return if (other.hz <= active.hz) other to active else active to other
            }
        }
        val sorted = visible.sortedBy { it.hz }
        return sorted[0] to sorted[1]
    }

    /** Shows the visible band in the bottom right, but never on top of the tick labels. */
    private fun drawRangeText(canvas: Canvas, right: Float, bottom: Float) {
        val a = axis()
        val span = a.spanHz
        val text = "${formatHzForSpan(a.startHz, span)} – ${formatHzForSpan(a.endHz, span)}"
        val w = labelWidth(text)
        val x = right - dp(4f) - w
        if (x < lastTickLabelRight + dp(8f)) return
        label(canvas, text, right - dp(4f), bottom - dp(2f), palette.dim, Paint.Align.RIGHT)
    }

    private fun gradient(top: Float, bottom: Float): LinearGradient {
        val p = palette
        val t = top.toInt()
        val b = bottom.toInt()
        val cached = fillShader
        if (cached != null && shaderAccent == p.accent && shaderTop == t && shaderBottom == b) return cached
        val shader = LinearGradient(
            0f, top, 0f, bottom,
            intArrayOf(p.alpha(p.accent, 0.42f), p.alpha(p.accent, 0.10f), p.alpha(p.accent, 0f)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        fillShader = shader
        shaderAccent = p.accent
        shaderTop = t
        shaderBottom = b
        return shader
    }

    // ------------------------------------------------------------------ cursors

    /** Finds the visible cursor closest to screen coordinate [touchX] within 22 dp. */
    private fun nearestVisibleCursorPx(touchX: Float): Cursor? {
        val tolerancePx = dp(22f)
        var best: Cursor? = null
        var bestDist = tolerancePx
        for (c in cursors.visible()) {
            val d = abs(hzToX(c.hz) - touchX)
            if (d <= bestDist) {
                bestDist = d
                best = c
            }
        }
        return best
    }

    override fun onCursorTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = nearestVisibleCursorPx(event.x)
                if (hit != null) {
                    draggingCursor = hit
                    dragAllowed = !hit.locked
                    dragStartX = event.x
                    cursorMoved = false
                    cursorLongPressed = false
                    cursors.markActive(hit)
                    removeCallbacks(cursorLongPress)
                    postDelayed(cursorLongPress, LONG_PRESS_MS)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val cursor = draggingCursor ?: return false
                if (!dragAllowed) {
                    // A locked cursor is pinned: consume the gesture but never move it.
                    return true
                }
                if (abs(event.x - dragStartX) > dp(3f)) {
                    cursorMoved = true
                    removeCallbacks(cursorLongPress)
                }
                cursor.hz = xToHz(event.x).coerceAtLeast(0f)
                cursors.touch()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(cursorLongPress)
                val cursor = draggingCursor
                draggingCursor = null
                if (cursor == null) return false
                if (!cursorMoved && !cursorLongPressed && !cursor.locked) {
                    // A tap right on an unlocked marker removes it; locked ones need unlocking first.
                    cursors.remove(cursor)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(cursorLongPress)
                draggingCursor = null
                return false
            }
        }
        return false
    }

    override fun onScopeTap(x: Float, y: Float) {
        // Taps on a cursor are consumed above; reaching this point means "add a cursor here".
        if (x < plotLeft || x > plotLeft + plotWidth) return
        cursors.add(xToHz(x))
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
    }

    override fun onScopeLongPress(x: Float, y: Float) {
        val hit = nearestVisibleCursorPx(x)
        if (hit != null) {
            cursors.toggleLock(hit)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        } else {
            // Long press on empty space still clears the peak-hold trace.
            java.util.Arrays.fill(peakDb, prefs.dbFloor.toFloat())
        }
        invalidate()
    }

    override fun resetView() {
        super.resetView()
        peakDb = FloatArray(0)
        cursors.touch()
        invalidate()
    }

    companion object {
        const val TOOL_ID = "spectrum"
        private const val LONG_PRESS_MS = 500L
    }
}
