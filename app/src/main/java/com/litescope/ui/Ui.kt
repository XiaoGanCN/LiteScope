package com.litescope.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.button.MaterialButton
import com.litescope.view.Palette

/**
 * Small styling helpers so the settings page and the activity follow the same accent/background
 * theme as the scopes, instead of being locked to the app's default dark palette.
 */
object Ui {

    /** Rounded surface with an optional outline, built from the current palette. */
    fun surface(context: Context, fill: Int, stroke: Int?, radiusDp: Float): GradientDrawable {
        val density = context.resources.displayMetrics.density
        val radius = radiusDp * density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (stroke != null) setStroke((density).toInt().coerceAtLeast(1), stroke)
        }
    }

    /** Circular drawable for swatches and icon toggle discs. */
    fun circle(context: Context, fill: Int, stroke: Int? = null): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (stroke != null) setStroke(density.toInt().coerceAtLeast(1), stroke)
        }
    }

    /** Card behind a settings section. */
    fun card(context: Context, palette: Palette): GradientDrawable =
        surface(context, palette.panel, palette.alpha(palette.accent, 0.16f), 12f)

    /** Subtle rounded pill for status badges and inline editable readouts. */
    fun pill(context: Context, fill: Int, stroke: Int? = null): GradientDrawable =
        surface(context, fill, stroke, 99f)

    /** Option chip, selected or not. */
    fun chip(context: Context, palette: Palette, selected: Boolean): GradientDrawable = if (selected) {
        surface(context, palette.accent, null, 12f)
    } else {
        surface(context, palette.alpha(palette.text, 0.06f), palette.alpha(palette.text, 0.14f), 12f)
    }

    fun chipTextColor(palette: Palette, selected: Boolean): Int =
        if (selected) palette.bg else palette.dim

    /** Thin hairline divider between rows inside a condensed settings card. */
    fun divider(context: Context, palette: Palette, verticalMarginDp: Int = 5): View {
        val d = context.resources.displayMetrics.density
        return View(context).apply {
            setBackgroundColor(palette.alpha(palette.text, if (palette.isLight) 0.10f else 0.07f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                d.toInt().coerceAtLeast(1)
            ).apply {
                topMargin = (verticalMarginDp * d).toInt()
                bottomMargin = (verticalMarginDp * d).toInt()
            }
        }
    }

    fun tint(color: Int): ColorStateList = ColorStateList.valueOf(color)

    /**
     * Buttons derive their fill, text and ripple colours from the accent theme overlay, so only the
     * compact geometry needs to be set here.
     */
    fun styleButton(button: MaterialButton, palette: Palette, context: Context) {
        val d = context.resources.displayMetrics.density
        button.isAllCaps = false
        button.cornerRadius = (10 * d).toInt()
        button.letterSpacing = 0f
        button.textSize = 12.5f
        button.minHeight = (36 * d).toInt()
        button.minimumHeight = (36 * d).toInt()
        button.insetTop = 0
        button.insetBottom = 0
        button.setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt())
    }

    /**
     * Material 3 switches already render the Android 14 look from the theme (primary thumb, tonal
     * track), so they only need to be left alone - the accent theme overlay recolours them.
     */
    fun styleSwitch(toggle: SwitchCompat, palette: Palette) {
        toggle.isAllCaps = false
    }

    fun styleTitle(view: TextView, palette: Palette) {
        view.setTextColor(palette.text)
    }

    fun styleSummary(view: TextView, palette: Palette) {
        view.setTextColor(palette.dim)
    }
}
