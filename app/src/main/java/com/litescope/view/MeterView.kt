package com.litescope.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Peak / RMS meters.
 *
 * Design language (see the sketches in `ideas/`):
 *  * a latching red clip rectangle sits at the top of each channel's bar
 *  * each channel gets a rounded value pill: in the vertical layout the two pills sit side by side
 *    under the bars, i.e. between the two meters, and in the horizontal layout each sits at the head
 *    of its own bar
 *  * a dedicated loudness text block (peak / RMS / crest / balance / correlation) is drawn at the
 *    bottom for the vertical layout and at the left for the horizontal one
 *
 * The layout adapts to very narrow windows: the scale and the text block drop out first, then the
 * pills switch to a compact form, so a slim meter window still shows bars and levels.
 */
class MeterView(context: Context) : ScopeView(context, TOOL_ID) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val boxRect = RectF()

    private var gradientV: LinearGradient? = null
    private var gradVGood = 0
    private var gradVWarn = 0
    private var gradVBad = 0
    private var gradVTop = 0
    private var gradVBottom = 0

    private var gradientH: LinearGradient? = null
    private var gradHGood = 0
    private var gradHWarn = 0
    private var gradHBad = 0
    private var gradHLeft = 0
    private var gradHRight = 0

    /** Smoothed display values: rmsL, rmsR, peakL, peakR, rmsSum, peakSum. */
    private val display = FloatArray(6)
    private var lastFrameAt = 0L

    override fun drawScope(canvas: Canvas) {
        drawBackdrop(canvas)
        val p = palette
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 20f || h < 20f) return

        val levels = hub.levels.get()
        if (levels == null) {
            label(canvas, "no signal", dp(6f), dp(16f), p.dim)
            return
        }
        updateBallistics(levels)

        val vertical = h >= w * 0.72f
        if (vertical) drawVertical(canvas, w, h, levels) else drawHorizontal(canvas, w, h, levels)
    }

    /** Attack/release smoothing so the bars move like a real meter instead of flickering. */
    private fun updateBallistics(levels: com.litescope.dsp.LevelFrame) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameAt == 0L) 0.016f else ((now - lastFrameAt) / 1000f).coerceIn(0.001f, 0.5f)
        lastFrameAt = now
        val attack = 1f - exp(-dt / 0.025f)
        val release = 1f - exp(-dt / 0.32f)
        stepSlot(0, levels.rmsL, attack, release)
        stepSlot(1, levels.rmsR, attack, release)
        stepSlot(2, levels.peakL, attack, release)
        stepSlot(3, levels.peakR, attack, release)
        stepSlot(4, levels.sumRms, attack, release)
        stepSlot(5, levels.sumPeak, attack, release)
    }

    private fun stepSlot(index: Int, target: Float, attack: Float, release: Float) {
        val cur = display[index]
        val k = if (target > cur) attack else release
        display[index] = cur + (target - cur) * k
    }

    /** One drawable meter: left, right, or the literal L + R sum. */
    private class Channel(val label: String, val rmsIndex: Int, val peakIndex: Int, val accentAlt: Boolean)

    private fun channels(): List<Channel> = when (prefs.meterLayout) {
        1 -> CHANNELS_COMBINED
        2 -> CHANNELS_BOTH
        else -> CHANNELS_SPLIT
    }

    private fun Channel.accent(p: Palette): Int = if (accentAlt) p.accentAlt else p.accent

    private fun Channel.rms(): Float = display[rmsIndex]

    private fun Channel.peak(): Float = display[peakIndex]

    private fun Channel.hold(levels: com.litescope.dsp.LevelFrame): Float = when (label) {
        "L" -> levels.holdL
        "R" -> levels.holdR
        else -> max(levels.holdL, levels.holdR)
    }

    private fun Channel.clippedAt(levels: com.litescope.dsp.LevelFrame): Long = when (label) {
        "L" -> levels.clippedAtL
        "R" -> levels.clippedAtR
        else -> levels.clippedAt
    }

    // ------------------------------------------------------------------ vertical layout

    private fun drawVertical(canvas: Canvas, w: Float, h: Float, levels: com.litescope.dsp.LevelFrame) {
        val p = palette
        val pad = dp(5f)
        val showScale = prefs.meterShowScale && w > dp(112f)
        // Split L/R puts the dB scale in the gap between the two bars; combined/both keep it on the
        // right hand side.
        val split = prefs.meterLayout == 0
        val rightGutter = if (showScale && !split) dp(27f) else 0f
        val headerH = dp(13f)
        val clipH = dp(8f)
        val labelMode = prefs.meterLabelPosition
        val pillH = when {
            labelMode != LABEL_UNDER -> 0f
            w > dp(96f) -> dp(24f)
            else -> dp(18f)
        }
        val panel = panelLayout(w - pad * 2)
        val panelHeight = panelHeight(panel)

        val top = pad
        val barsTop = top + headerH + clipH + dp(2f)
        val barsBottom = h - pad - pillH - (if (pillH > 0f) dp(4f) else 0f) -
            (if (panelHeight > 0f) panelHeight + dp(4f) else 0f)
        if (barsBottom - barsTop < dp(16f)) {
            drawSlimVertical(canvas, w, h, levels)
            return
        }

        val list = channels()
        val areaLeft = pad
        val areaRight = w - pad - rightGutter
        val areaWidth = (areaRight - areaLeft).coerceAtLeast(dp(16f))
        val gap = if (split && showScale) dp(32f) else dp(5f)
        val slot = (areaWidth - gap * (list.size - 1)) / list.size
        val barWidth = if (prefs.meterSlim) min(dp(24f), slot) else slot
        val groupWidth = barWidth * list.size + gap * (list.size - 1)
        val groupLeft = areaLeft + (areaWidth - groupWidth) / 2f

        if (showScale) {
            if (split) {
                drawScaleInGap(canvas, groupLeft + barWidth, gap, barsTop, barsBottom)
            } else {
                drawScaleOnRight(canvas, w - pad, barsTop, barsBottom)
            }
        }

        list.forEachIndexed { index, channel ->
            val x = groupLeft + index * (barWidth + gap)
            val center = x + barWidth / 2f
            val accent = channel.accent(p)
            val peak = channel.peak()
            val rms = channel.rms()

            // Channel letter only: the numeric values live in the pills below, between the meters.
            label(
                canvas,
                channel.label,
                center,
                top + dp(9f),
                accent,
                Paint.Align.CENTER
            )
            drawClipRect(canvas, x, top + headerH, barWidth, clipH, channel.clippedAt(levels))

            trackPaint.color = if (p.isLight) 0x14000000 else 0x33000000
            rect.set(x, barsTop, x + barWidth, barsBottom)
            canvas.drawRoundRect(rect, dp(3f), dp(3f), trackPaint)

            if (rms > 1e-5f) {
                barPaint.shader = meterGradient(barsTop, barsBottom)
                rect.set(x, dbToY(rms, barsTop, barsBottom), x + barWidth, barsBottom)
                canvas.drawRoundRect(rect, dp(3f), dp(3f), barPaint)
                barPaint.shader = null
            }

            val peakY = dbToY(peak, barsTop, barsBottom)
            linePaint.color = p.text
            linePaint.strokeWidth = dp(2f)
            canvas.drawLine(x, peakY, x + barWidth, peakY, linePaint)

            val holdY = dbToY(channel.hold(levels), barsTop, barsBottom)
            linePaint.color = p.alpha(p.warn, 0.95f)
            linePaint.strokeWidth = dp(1.5f)
            canvas.drawLine(x, holdY, x + barWidth, holdY, linePaint)
            canvas.drawRect(center - dp(2f), holdY - dp(3f), center + dp(2f), holdY, linePaint)
        }

        drawVerticalLabels(canvas, list, w, groupLeft, barWidth, gap, barsTop, barsBottom, labelMode)

        if (panelHeight > 0f) {
            drawLoudness(canvas, pad, h - pad - panelHeight, w - pad, h - pad, panel, levels)
        }
    }

    /**
     * Per-channel value pills in the vertical layout. Both placements use the exact same unified
     * pill primitive so the visual design stays consistent across "Under bars" and "On bars".
     */
    private fun drawVerticalLabels(
        canvas: Canvas,
        list: List<Channel>,
        w: Float,
        groupLeft: Float,
        barWidth: Float,
        gap: Float,
        barsTop: Float,
        barsBottom: Float,
        mode: Int
    ) {
        val p = palette
        val midY = (barsTop + barsBottom) / 2f
        val pillH = if (w > dp(96f)) dp(22f) else dp(18f)

        when (mode) {
            LABEL_ON_BAR -> {
                val maxSlotW = if (list.size > 1) (barWidth + gap - dp(3f)) else (w - dp(10f))
                val pillW = max(barWidth, dp(36f)).coerceAtMost(maxSlotW)
                list.forEachIndexed { index, channel ->
                    val centerX = groupLeft + index * (barWidth + gap) + barWidth / 2f
                    drawValuePill(
                        canvas,
                        centerX - pillW / 2f,
                        midY - pillH / 2f,
                        centerX + pillW / 2f,
                        midY + pillH / 2f,
                        dbText(amplitudeToDb(channel.peak())),
                        channel.accent(p)
                    )
                }
            }
            else -> drawUnderRow(canvas, list, w, barsBottom + dp(4f), pillH)
        }
    }

    /** Centred row of pills under the bars. */
    private fun drawUnderRow(
        canvas: Canvas,
        list: List<Channel>,
        w: Float,
        top: Float,
        height: Float
    ) {
        val p = palette
        val gap = dp(5f)
        val groupCap = min(w - dp(10f), dp(168f))
        val pillWidth = (groupCap - gap * (list.size - 1)) / list.size
        val left = (w - groupCap) / 2f
        list.forEachIndexed { index, channel ->
            val x = left + index * (pillWidth + gap)
            drawValuePill(
                canvas,
                x,
                top,
                x + pillWidth,
                top + height,
                dbText(amplitudeToDb(channel.peak())),
                channel.accent(p)
            )
        }
    }

    /** Ultra slim window: bars plus tiny clip strip, everything else dropped. */
    private fun drawSlimVertical(canvas: Canvas, w: Float, h: Float, levels: com.litescope.dsp.LevelFrame) {
        val p = palette
        val pad = dp(4f)
        val top = pad
        val bottom = h - pad
        if (bottom - top < dp(12f)) return
        val list = channels()
        val gap = dp(4f)
        val barWidth = ((w - pad * 2 - gap * (list.size - 1)) / list.size).coerceAtLeast(dp(3f))
        drawClipRect(canvas, pad, pad, w - pad * 2, dp(7f), levels.clippedAt)
        val barsTop = pad + dp(9f)
        list.forEachIndexed { index, channel ->
            val x = pad + index * (barWidth + gap)
            trackPaint.color = if (p.isLight) 0x14000000 else 0x33000000
            rect.set(x, barsTop, x + barWidth, bottom)
            canvas.drawRoundRect(rect, dp(2f), dp(2f), trackPaint)
            val rms = channel.rms()
            if (rms > 1e-5f) {
                barPaint.shader = meterGradient(barsTop, bottom)
                rect.set(x, dbToY(rms, barsTop, bottom), x + barWidth, bottom)
                canvas.drawRoundRect(rect, dp(2f), dp(2f), barPaint)
                barPaint.shader = null
            }
            linePaint.color = p.text
            linePaint.strokeWidth = dp(1.5f)
            val peakY = dbToY(channel.peak(), barsTop, bottom)
            canvas.drawLine(x, peakY, x + barWidth, peakY, linePaint)
        }
    }

    /** dB scale drawn inside the gap between the two split bars, with a tick against each bar. */
    private fun drawScaleInGap(canvas: Canvas, gapLeft: Float, gap: Float, top: Float, bottom: Float) {
        val p = palette
        applyGridColors()
        val gapRight = gapLeft + gap
        for (db in scaleSteps()) {
            val y = dbToY(10f.pow(db / 20f), top, bottom)
            canvas.drawLine(gapLeft, y, gapLeft + dp(3f), y, gridPaint)
            canvas.drawLine(gapRight - dp(3f), y, gapRight, y, gridPaint)
            label(canvas, "$db", (gapLeft + gapRight) / 2f, y + dp(3f), p.dim, Paint.Align.CENTER)
        }
    }

    /** dB scale in the right hand gutter, used when there is no middle gap to put it in. */
    private fun drawScaleOnRight(canvas: Canvas, right: Float, top: Float, bottom: Float) {
        val p = palette
        applyGridColors()
        for (db in scaleSteps()) {
            val y = dbToY(10f.pow(db / 20f), top, bottom)
            canvas.drawLine(right - dp(21f), y, right - dp(17f), y, gridPaint)
            label(canvas, "$db", right, y + dp(3f), p.dim, Paint.Align.RIGHT)
        }
    }

    // ------------------------------------------------------------------ horizontal layout

    /**
     * Reworked landscape layout:
     * `[Compact loudness card] [Unified value pills (if Under)] [Ch tag] [Meter bars] [Clip bars]`
     * with a clean collision-free dB scale strip underneath the bars.
     */
    private fun drawHorizontal(canvas: Canvas, w: Float, h: Float, levels: com.litescope.dsp.LevelFrame) {
        val p = palette
        val pad = dp(6f)
        val gap = dp(5f)
        val list = channels()
        val labelMode = prefs.meterLabelPosition
        val wantPanel = (prefs.meterShowNumeric || prefs.meterShowCorrelation) && w >= dp(210f)
        val panel = panelLayout(dp(120f))
        val panelWidth = if (!wantPanel || panel.rows == 0) 0f else min(w * 0.30f, dp(110f))

        val pillWidth = if (labelMode == LABEL_UNDER) {
            if (w > dp(280f)) dp(44f) else dp(38f)
        } else 0f
        val hasSumLabel = list.any { it.label.length > 1 }
        val chTagWidth = if (hasSumLabel) dp(22f) else dp(12f)
        val clipW = dp(5f)
        val clipGutter = clipW + dp(4f)

        var cursorX = pad
        val panelLeft = cursorX
        if (panelWidth > 0f) {
            cursorX += panelWidth + gap
        }
        val pillsLeft = cursorX
        if (pillWidth > 0f) {
            cursorX += pillWidth + gap
        }
        val chTagCenterX = cursorX + chTagWidth / 2f
        cursorX += chTagWidth + dp(3f)

        val barsLeft = cursorX
        val barsRight = (w - pad - clipGutter).coerceAtLeast(barsLeft + dp(24f))
        val showScale = prefs.meterShowScale && h > dp(74f)
        val scaleH = if (showScale) dp(14f) else 0f
        val availH = (h - pad * 2 - scaleH).coerceAtLeast(dp(20f))
        val rowGap = dp(4f)
        val rawBarH = (availH - rowGap * (list.size - 1)) / list.size
        val barHeight = min(rawBarH, dp(26f)).coerceAtLeast(dp(8f))
        val groupH = barHeight * list.size + rowGap * (list.size - 1)
        val groupTop = pad + (availH - groupH) / 2f

        if (panelWidth > 0f) {
            drawLoudness(canvas, panelLeft, pad, panelLeft + panelWidth, h - pad, panel, levels)
        }

        val pillH = min(barHeight + dp(2f), dp(22f)).coerceAtLeast(dp(14f))
        list.forEachIndexed { index, channel ->
            val y = groupTop + index * (barHeight + rowGap)
            val midY = y + barHeight / 2f
            val accent = channel.accent(p)
            val peak = channel.peak()
            val rms = channel.rms()
            val peakStr = dbText(amplitudeToDb(peak))

            if (labelMode == LABEL_UNDER && pillWidth > 0f) {
                drawValuePill(
                    canvas,
                    pillsLeft,
                    midY - pillH / 2f,
                    pillsLeft + pillWidth,
                    midY + pillH / 2f,
                    peakStr,
                    accent
                )
            }

            // Dedicated channel letter outside the bar so it never clashes with the bar fill or pill.
            label(
                canvas,
                channel.label,
                chTagCenterX,
                midY + dp(3.2f),
                accent,
                Paint.Align.CENTER
            )

            trackPaint.color = if (p.isLight) 0x16000000 else 0x33000000
            rect.set(barsLeft, y, barsRight, y + barHeight)
            canvas.drawRoundRect(rect, dp(3.5f), dp(3.5f), trackPaint)

            if (rms > 1e-5f) {
                barPaint.shader = meterGradientH(barsLeft, barsRight)
                val fillRight = dbToX(rms, barsLeft, barsRight)
                if (fillRight > barsLeft + 0.5f) {
                    rect.set(barsLeft, y, fillRight, y + barHeight)
                    canvas.drawRoundRect(rect, dp(3.5f), dp(3.5f), barPaint)
                }
                barPaint.shader = null
            }

            val peakX = dbToX(peak, barsLeft, barsRight)
            linePaint.color = p.text
            linePaint.strokeWidth = dp(2f)
            canvas.drawLine(peakX, y, peakX, y + barHeight, linePaint)

            val holdX = dbToX(channel.hold(levels), barsLeft, barsRight)
            linePaint.color = p.alpha(p.warn, 0.95f)
            linePaint.strokeWidth = dp(1.5f)
            canvas.drawLine(holdX, y, holdX, y + barHeight, linePaint)

            if (labelMode == LABEL_ON_BAR) {
                val barSpan = barsRight - barsLeft
                val onBarW = min(dp(44f), barSpan * 0.45f)
                val onBarH = min(barHeight - dp(2f), dp(19f)).coerceAtLeast(dp(13f))
                val pillX = barsLeft + dp(5f)
                drawValuePill(
                    canvas,
                    pillX,
                    midY - onBarH / 2f,
                    pillX + onBarW,
                    midY + onBarH / 2f,
                    peakStr,
                    accent
                )
            }

            // Latching per-channel clip bar at the right head of each meter.
            drawClipBar(
                canvas,
                barsRight + dp(4f),
                y,
                clipW,
                barHeight,
                channel.clippedAt(levels)
            )
        }

        if (showScale) {
            applyGridColors()
            val ticksTop = groupTop + groupH + dp(2f)
            val labelY = (h - pad + dp(1f)).coerceAtLeast(ticksTop + dp(10f))
            var lastRight = -1e9f
            // Iterate left-to-right (-60 .. 0) so collision skipping is deterministic.
            val steps = scaleSteps()
            for (i in steps.size - 1 downTo 0) {
                val db = steps[i]
                val x = dbToX(10f.pow(db / 20f), barsLeft, barsRight)
                canvas.drawLine(x, ticksTop, x, ticksTop + dp(3f), gridMajorPaint)
                val text = "$db"
                val tw = labelWidth(text)
                val tx = (x - tw / 2f).coerceIn(barsLeft, barsRight - tw)
                if (tx >= lastRight + dp(4f)) {
                    label(canvas, text, tx, labelY, p.dim, Paint.Align.LEFT)
                    lastRight = tx + tw
                }
            }
        }
    }

    // ------------------------------------------------------------------ primitives

    /**
     * Single unified value pill used for BOTH "Under bars" and "On bars" placements (vertical and
     * horizontal), so the typography, radius, border and contrast match everywhere.
     */
    private fun drawValuePill(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String,
        accent: Int
    ) {
        val pillW = right - left
        val pillH = bottom - top
        if (pillW < dp(16f) || pillH < dp(11f)) return
        val p = palette
        val radius = dp(6f)
        boxRect.set(left, top, right, bottom)
        boxPaint.style = Paint.Style.FILL
        boxPaint.color = p.alpha(p.bg, if (p.isLight) 0.90f else 0.84f)
        canvas.drawRoundRect(boxRect, radius, radius, boxPaint)
        boxPaint.style = Paint.Style.STROKE
        boxPaint.strokeWidth = dp(1f)
        boxPaint.color = p.alpha(accent, 0.60f)
        canvas.drawRoundRect(boxRect, radius, radius, boxPaint)
        boxPaint.style = Paint.Style.FILL

        // Auto-fit text size cleanly inside the pill width & height.
        val baseSp = if (pillH >= dp(21f) && pillW >= dp(46f)) 11.5f else 9.5f
        var textPx = baseSp * density
        labelPaint.textSize = textPx
        val maxTextW = pillW - dp(6f)
        val measured = labelPaint.measureText(text)
        if (measured > maxTextW && measured > 0f) {
            textPx = (textPx * (maxTextW / measured)).coerceAtLeast(7.5f * density)
            labelPaint.textSize = textPx
        }
        label(
            canvas,
            text,
            (left + right) / 2f,
            (top + bottom) / 2f + textPx * 0.35f,
            p.text,
            Paint.Align.CENTER
        )
        labelPaint.textSize = 9f * density
    }

    /** Vertical clip indicator used by the horizontal layout (one per channel, outside the bar). */
    private fun drawClipBar(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        clippedAt: Long
    ) {
        val p = palette
        val age = SystemClock.elapsedRealtime() - clippedAt
        val lit = clippedAt > 0L && age in 0L until 2000L
        val fade = if (lit) (1f - age / 2000f).coerceIn(0.3f, 1f) else 0f
        boxPaint.style = Paint.Style.FILL
        boxPaint.color = if (lit) p.alpha(p.bad, fade) else p.alpha(p.bad, 0.22f)
        boxRect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(boxRect, dp(2f), dp(2f), boxPaint)
    }

    /** Latching clip rectangle in the meters' own design language. */
    private fun drawClipRect(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, clippedAt: Long) {
        val p = palette
        val age = SystemClock.elapsedRealtime() - clippedAt
        val lit = clippedAt > 0L && age in 0L until 2000L
        val fade = if (lit) (1f - age / 2000f).coerceIn(0.3f, 1f) else 0f
        boxPaint.style = Paint.Style.FILL
        boxPaint.color = if (lit) p.alpha(p.bad, fade) else p.alpha(p.bad, 0.22f)
        boxRect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(boxRect, dp(2f), dp(2f), boxPaint)
    }

    /** Dedicated loudness block: text values plus the correlation bar, adapting cleanly to box height. */
    private fun drawLoudness(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        layout: PanelLayout,
        levels: com.litescope.dsp.LevelFrame
    ) {
        val boxW = right - left
        val boxH = bottom - top
        if (boxW < dp(52f) || boxH < dp(20f)) return
        val p = palette
        boxPaint.style = Paint.Style.FILL
        boxPaint.color = p.panel
        boxRect.set(left, top, right, bottom)
        canvas.drawRoundRect(boxRect, dp(7f), dp(7f), boxPaint)

        canvas.save()
        canvas.clipRect(boxRect)

        val showHeader = boxH >= dp(92f)
        val headerH = if (showHeader) dp(11f) else 0f
        val corrExtra = if (prefs.meterShowCorrelation) dp(8f) else 0f
        val numRows = if (prefs.meterShowNumeric) (if (layout.twoColumns) 2 else 4) else 0
        val totalSlots = numRows + (if (prefs.meterShowCorrelation) 1 else 0)
        val availH = (boxH - dp(8f) - headerH - corrExtra).coerceAtLeast(dp(10f))
        val rowH = if (totalSlots > 0) min(dp(13f), availH / totalSlots) else dp(13f)
        val compact = boxW < dp(104f)
        val savedSize = labelPaint.textSize
        if (rowH < dp(11f)) labelPaint.textSize = 8f * density

        val textLeft = left + dp(5f)
        val textRight = right - dp(5f)
        var y = top + dp(4f) + rowH * 0.78f
        if (showHeader) {
            label(canvas, "LEVELS dBFS", textLeft, y, p.alpha(p.dim, 0.85f))
            y += headerH
        }

        if (prefs.meterShowNumeric) {
            val peakDb = 20f * log10(max(max(levels.peakL, levels.peakR), 1e-6f))
            val rmsDb = 20f * log10(max(max(levels.rmsL, levels.rmsR), 1e-6f))
            val crest = peakDb - rmsDb
            val balance = 20f * log10(max(levels.rmsR, 1e-6f) / max(levels.rmsL, 1e-6f))
            if (layout.twoColumns) {
                label(canvas, "PEAK", textLeft, y, p.dim)
                label(canvas, dbText(peakDb), textLeft + dp(42f), y, p.text)
                label(canvas, "RMS", textRight - dp(78f), y, p.dim, Paint.Align.RIGHT)
                label(canvas, dbText(rmsDb), textRight, y, p.text, Paint.Align.RIGHT)
                y += rowH
                label(canvas, "CREST", textLeft, y, p.dim)
                label(
                    canvas,
                    String.format(java.util.Locale.US, "%.1f dB", crest),
                    textLeft + dp(42f),
                    y,
                    p.text
                )
                label(canvas, "BAL", textRight - dp(78f), y, p.dim, Paint.Align.RIGHT)
                label(
                    canvas,
                    String.format(java.util.Locale.US, "%+.1f dB", balance),
                    textRight,
                    y,
                    p.text,
                    Paint.Align.RIGHT
                )
                y += rowH
            } else {
                fun row(labelText: String, valueText: String) {
                    label(canvas, labelText, textLeft, y, p.dim)
                    label(canvas, valueText, textRight, y, p.text, Paint.Align.RIGHT)
                    y += rowH
                }
                row(if (compact) "PK" else "PEAK", dbText(peakDb))
                row("RMS", dbText(rmsDb))
                row(if (compact) "CR" else "CREST", String.format(java.util.Locale.US, "%.1f", crest))
                row("BAL", String.format(java.util.Locale.US, "%+.1f", balance))
            }
        }

        if (prefs.meterShowCorrelation) {
            val corrLabelY = y + dp(1f)
            val barTop = corrLabelY + dp(3f)
            val barBottom = min(barTop + dp(5f), bottom - dp(4f))
            if (barBottom > barTop + dp(2f)) {
                trackPaint.color = if (p.isLight) 0x1A000000 else 0x33000000
                rect.set(textLeft, barTop, textRight, barBottom)
                canvas.drawRoundRect(rect, dp(2.5f), dp(2.5f), trackPaint)
                val corr = levels.correlation.coerceIn(-1f, 1f)
                val mid = (textLeft + textRight) / 2f
                applyGridColors()
                canvas.drawLine(mid, barTop - dp(1f), mid, barBottom + dp(1f), gridMajorPaint)
                val x = textLeft + (corr + 1f) / 2f * (textRight - textLeft)
                boxPaint.color = when {
                    corr < -0.2f -> p.bad
                    corr < 0.5f -> p.warn
                    else -> p.good
                }
                boxRect.set(x - dp(1.5f), barTop - dp(1f), x + dp(1.5f), barBottom + dp(1f))
                canvas.drawRoundRect(boxRect, dp(1.5f), dp(1.5f), boxPaint)
                label(
                    canvas,
                    String.format(java.util.Locale.US, "CORR %+.2f", corr),
                    textLeft,
                    corrLabelY,
                    p.dim
                )
            }
        }
        labelPaint.textSize = savedSize
        canvas.restore()
    }

    // ------------------------------------------------------------------ layout helpers

    /** Panel shape for a given width: two columns when there is room, one when there is not. */
    private class PanelLayout(val rows: Int, val twoColumns: Boolean)

    private fun panelLayout(widthPx: Float): PanelLayout {
        val twoColumns = widthPx >= dp(215f)
        var rows = 0
        if (prefs.meterShowNumeric) rows += if (twoColumns) 2 else 4
        if (prefs.meterShowCorrelation) rows += 1
        return PanelLayout(rows, twoColumns)
    }

    private fun panelHeight(layout: PanelLayout): Float {
        if (layout.rows == 0) return 0f
        var h = dp(13f) * layout.rows + dp(9f)
        if (prefs.meterShowCorrelation) h += dp(8f)
        if (h > dp(52f)) h += dp(11f)
        return h
    }

    /** dB values of the scale labels, denser near the top where it matters. */
    private fun scaleSteps(): IntArray = SCALE_STEPS

    private fun dbToY(amplitude: Float, top: Float, bottom: Float): Float =
        bottom - dbToFraction(amplitude) * (bottom - top)

    private fun dbToX(amplitude: Float, left: Float, right: Float): Float =
        left + dbToFraction(amplitude) * (right - left)

    private fun amplitudeToDb(amplitude: Float): Float = 20f * log10(max(amplitude, 1e-6f))

    private fun dbToFraction(amplitude: Float): Float {
        val db = amplitudeToDb(amplitude)
        return ((db - MIN_DB) / (0f - MIN_DB)).coerceIn(0f, 1f)
    }

    internal fun dbText(db: Float): String =
        if (db <= MIN_DB + 0.5f) "-∞" else String.format(java.util.Locale.US, "%.1f", db)

    private fun meterGradient(top: Float, bottom: Float): LinearGradient {
        val p = palette
        val t = top.toInt()
        val b = bottom.toInt()
        val cached = gradientV
        if (cached != null && gradVGood == p.good && gradVWarn == p.warn && gradVBad == p.bad &&
            gradVTop == t && gradVBottom == b
        ) {
            return cached
        }
        val shader = LinearGradient(
            0f, bottom, 0f, top,
            intArrayOf(p.good, p.good, p.warn, p.bad),
            floatArrayOf(0f, 0.55f, 0.8f, 1f),
            Shader.TileMode.CLAMP
        )
        gradientV = shader
        gradVGood = p.good
        gradVWarn = p.warn
        gradVBad = p.bad
        gradVTop = t
        gradVBottom = b
        return shader
    }

    private fun meterGradientH(left: Float, right: Float): LinearGradient {
        val p = palette
        val l = left.toInt()
        val r = right.toInt()
        val cached = gradientH
        if (cached != null && gradHGood == p.good && gradHWarn == p.warn && gradHBad == p.bad &&
            gradHLeft == l && gradHRight == r
        ) {
            return cached
        }
        val shader = LinearGradient(
            left, 0f, right, 0f,
            intArrayOf(p.good, p.good, p.warn, p.bad),
            floatArrayOf(0f, 0.55f, 0.8f, 1f),
            Shader.TileMode.CLAMP
        )
        gradientH = shader
        gradHGood = p.good
        gradHWarn = p.warn
        gradHBad = p.bad
        gradHLeft = l
        gradHRight = r
        return shader
    }

    companion object {
        const val TOOL_ID = "meters"
        private const val MIN_DB = -60f

        /** Value text placements. */
        const val LABEL_UNDER = 0
        const val LABEL_ON_BAR = 1

        private val SCALE_STEPS = intArrayOf(0, -6, -12, -20, -30, -45, -60)
        private val CHANNELS_SPLIT = listOf(Channel("L", 0, 2, false), Channel("R", 1, 3, true))
        private val CHANNELS_COMBINED = listOf(Channel("L+R", 4, 5, false))
        private val CHANNELS_BOTH = listOf(
            Channel("L", 0, 2, false),
            Channel("R", 1, 3, true),
            Channel("L+R", 4, 5, false)
        )
    }
}
