package com.litescope.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.litescope.R
import com.litescope.core.Prefs
import com.litescope.core.ScopeHub
import com.litescope.core.Tool
import com.litescope.service.ScopeService
import com.google.android.material.button.MaterialButton
import com.litescope.view.MeterView
import com.litescope.view.Palette
import com.litescope.view.ScopeTheme
import com.litescope.view.SpectrumView
import com.litescope.view.VectorScopeView
import com.litescope.view.WaterfallView
import com.litescope.view.WaveformView

/**
 * Setup and configuration screen: permissions, capture control, per-tool toggles (the same ones the
 * notification exposes), a live in-app preview of the enabled tools and the full settings tree.
 *
 * The activity binds to [ScopeService] so it shares the same [ScopeHub] as the overlay windows.
 */
class MainActivity : AppCompatActivity(), SettingsScreen.Actions, Prefs.Listener {

    private val prefs: Prefs by lazy { Prefs.get(this) }
    private val hub: ScopeHub by lazy { ScopeHub.get(this) }
    private val handler = Handler(Looper.getMainLooper())

    private var service: ScopeService? = null
    private var bound = false

    private lateinit var statusBadge: TextView
    private lateinit var statusDetail: TextView
    private lateinit var permissionCard: LinearLayout
    private lateinit var toolsCard: LinearLayout
    private lateinit var previewContainer: LinearLayout
    private lateinit var previewLabel: TextView
    private lateinit var settingsScreen: SettingsScreen
    private lateinit var recordButton: MaterialButton

    private class ToolDockTile(val disc: View, val icon: ImageView, val label: TextView)
    private val toolTiles = LinkedHashMap<Tool, ToolDockTile>()
    private val previewViews = LinkedHashMap<Tool, View>()
    // Resolved lazily: a field initialiser would run before the activity context is attached.
    private var paletteCache: Palette? = null

    private val palette: Palette
        get() = paletteCache ?: ScopeTheme.palette(prefs).also { paletteCache = it }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? ScopeService.LocalBinder)?.service
            bound = service != null
            // Restore the floating windows the user had enabled before the process last stopped.
            service?.overlays?.syncVisibility()
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    /** Accent palette index -> theme overlay resource, applied before any view is inflated. */
    private fun accentThemeRes(index: Int): Int = when (index.coerceIn(0, 7)) {
        0 -> R.style.Theme_LiteScope_Teal
        1 -> R.style.Theme_LiteScope_Amber
        2 -> R.style.Theme_LiteScope_Violet
        3 -> R.style.Theme_LiteScope_Ice
        4 -> R.style.Theme_LiteScope_Mono
        5 -> R.style.Theme_LiteScope_Rose
        6 -> R.style.Theme_LiteScope_Lime
        else -> R.style.Theme_LiteScope_Ember
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Applied *after* super.onCreate: AppCompat re-applies the DayNight theme during its own
        // onCreate and would otherwise discard this accent overlay.
        setTheme(accentThemeRes(prefs.accentTheme))
        settingsScreen = SettingsScreen(this, prefs, this)
        setContentView(buildContent())
        settingsScreen.attach()
    }

    override fun onStart() {
        super.onStart()
        try {
            bindService(Intent(this, ScopeService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            bound = false
        }
        prefs.addListener(this)
        handler.post(ticker)
        rebuildPreview()
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOn()
        refreshStatus()
        rebuildTools()
        rebuildPermissions()
    }

    /** Re-applies the accent/background theme to the parts of the page built in code. */
    private fun applyTheme() {
        paletteCache = ScopeTheme.palette(prefs)
        findViewById<View>(android.R.id.content)?.setBackgroundColor(palette.bg)
    }

    override fun onPrefsChanged(keys: Set<String>) {
        if (keys.contains("keep_screen_on")) {
            applyKeepScreenOn()
        }
        if (keys.contains("preview_in_app")) {
            rebuildPreview()
            refreshStatus()
        }
        if (keys.any { it.startsWith("tool_") }) {
            syncToolSwitches()
            rebuildPreview()
        }
        if (!keys.contains("accent_theme") && !keys.contains("scope_bg")) return
        // Material widgets read their colours from the theme, which cannot change in place, so the
        // activity is recreated with the new accent/background theme overlay.
        if (keys.contains("scope_bg")) {
            AppCompatDelegate.setDefaultNightMode(
                if (ScopeTheme.isLightBackground(prefs.scopeBackground)) {
                    AppCompatDelegate.MODE_NIGHT_NO
                } else {
                    AppCompatDelegate.MODE_NIGHT_YES
                }
            )
        }
        recreate()
    }

    override fun onStop() {
        prefs.removeListener(this)
        handler.removeCallbacks(ticker)
        if (bound) {
            try {
                unbindService(connection)
            } catch (t: Throwable) {
                // ignore
            }
            bound = false
            service = null
        }
        clearPreview()
        super.onStop()
    }

    override fun onDestroy() {
        settingsScreen.detach()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ layout

    private fun buildContent(): View {
        paletteCache = ScopeTheme.palette(prefs)
        val p = palette
        // Sync system bars with the active scope background theme (including light themes).
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = p.bg
            window.navigationBarColor = p.bg
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = p.isLight
            isAppearanceLightNavigationBars = p.isLight
        }

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(p.bg)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(p.bg))
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(10), dp(10), dp(10), dp(16))
        scroll.addView(root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Compact Header: brand title + live status pill
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(2), 0, dp(2), dp(2))
        val title = TextView(this)
        title.text = getString(R.string.app_name)
        title.setTextColor(p.text)
        title.textSize = 19f
        title.setTypeface(Typeface.DEFAULT_BOLD)
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusBadge = TextView(this)
        statusBadge.textSize = 10.5f
        statusBadge.typeface = Typeface.MONOSPACE
        statusBadge.setPadding(dp(9), dp(3), dp(9), dp(3))
        header.addView(statusBadge)
        root.addView(header)

        // Control Deck Card
        val statusCard = card(root, topDp = 8)
        statusDetail = TextView(this)
        statusDetail.setTextAppearance(R.style.RowSummary)
        statusDetail.typeface = Typeface.MONOSPACE
        statusDetail.textSize = 10.5f
        statusDetail.setLineSpacing(dp(2).toFloat(), 1f)
        statusCard.addView(statusDetail)

        val buttons = LinearLayout(this)
        buttons.orientation = LinearLayout.HORIZONTAL
        val startButton = MaterialButton(this)
        startButton.text = "Start capture"
        Ui.styleButton(startButton, p, this)
        startButton.setOnClickListener { beginCaptureFlow() }
        buttons.addView(startButton, gridParams(top = 8, end = 3))
        val stopButton = MaterialButton(this)
        stopButton.text = "Stop"
        Ui.styleButton(stopButton, p, this)
        stopButton.setOnClickListener {
            service?.stopEverything() ?: ScopeService.stopService(this)
            handler.postDelayed({ refreshStatus() }, 300L)
        }
        buttons.addView(stopButton, gridParams(top = 8, start = 3))
        statusCard.addView(buttons)

        val extra = LinearLayout(this)
        extra.orientation = LinearLayout.HORIZONTAL
        recordButton = MaterialButton(this)
        recordButton.text = "Record WAV"
        Ui.styleButton(recordButton, p, this)
        recordButton.setOnClickListener { toggleRecording() }
        extra.addView(recordButton, gridParams(top = 6, end = 3))
        val layoutButton = MaterialButton(this)
        layoutButton.text = "Reset windows"
        Ui.styleButton(layoutButton, p, this)
        layoutButton.setOnClickListener { resetWindowLayout() }
        extra.addView(layoutButton, gridParams(top = 6, start = 3))
        statusCard.addView(extra)

        // Permissions (auto-hidden once all granted) + 5-column Tools Dock
        permissionCard = card(root, topDp = 8)
        toolsCard = card(root, topDp = 8)

        // Preview
        previewLabel = TextView(this)
        previewLabel.setTextAppearance(R.style.SectionHeader)
        previewLabel.setTextColor(p.accent)
        previewLabel.text = "LIVE PREVIEW"
        root.addView(previewLabel)
        previewContainer = LinearLayout(this)
        previewContainer.orientation = LinearLayout.VERTICAL
        root.addView(previewContainer)

        // Settings
        root.addView(settingsScreen.build())

        val about = TextView(this)
        about.setTextAppearance(R.style.RowSummary)
        Ui.styleSummary(about, p)
        about.textSize = 10.5f
        about.setPadding(dp(2), dp(10), dp(2), dp(12))
        about.text = "AudioPlaybackCapture (Android 10+) · Apps opting out or DRM streams stay silent."
        root.addView(about)
        return scroll
    }

    /** Weighted button slot with the gutters the two button rows need. */
    private fun gridParams(top: Int = 0, start: Int = 0, end: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = dp(top)
            marginStart = dp(start)
            marginEnd = dp(end)
        }

    private fun card(parent: LinearLayout, topDp: Int = 8): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = Ui.card(this, palette)
        card.setPadding(dp(10), dp(8), dp(10), dp(8))
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.topMargin = dp(topDp)
        parent.addView(card, params)
        return card
    }

    // ------------------------------------------------------------------ status

    private fun refreshStatus() {
        val p = palette
        val status = service?.captureStatus() ?: hub.status.get()
        val active = status.active || service?.isCapturing() == true
        val testing = service?.isTestSignalRunning() ?: hub.generator.isRunning

        val badgeColor = when {
            active -> p.accent
            testing -> p.warn
            else -> p.dim
        }
        statusBadge.text = when {
            testing -> "● TEST"
            active -> String.format(java.util.Locale.US, "● %.1fkHz", status.sampleRate / 1000f)
            else -> "○ IDLE"
        }
        statusBadge.setTextColor(badgeColor)
        statusBadge.background = Ui.pill(this, p.alpha(badgeColor, 0.14f), p.alpha(badgeColor, 0.45f))

        Ui.styleSummary(statusDetail, p)
        statusDetail.text = buildString {
            when {
                testing -> append("Generator active · 48.0kHz")
                active -> {
                    append(String.format(java.util.Locale.US, "%.1fkHz %s", status.sampleRate / 1000f,
                        if (status.channels >= 2) "stereo" else "mono"))
                    if (prefs.analysisDivisor > 1) append(" · ÷${prefs.analysisDivisor}")
                }
                else -> append(status.message.ifEmpty { "Ready to capture" })
            }
            append(" · FFT ${prefs.fftSize} · ${prefs.renderFps}fps")
            append("\nService: ")
            append(if (bound) "on" else "off")
            append(" · Overlay: ")
            append(if (canDrawOverlays()) "on" else "blocked")
            if (hub.recorder.isRecording) {
                append(String.format(java.util.Locale.US, " · REC %.1fs", hub.recorder.recordedSeconds))
            }
        }
        recordButton.text = if (hub.recorder.isRecording) "Stop recording" else "Record WAV"
        previewLabel.visibility = if (prefs.previewInApp) View.VISIBLE else View.GONE
        previewContainer.visibility = if (prefs.previewInApp) View.VISIBLE else View.GONE
    }

    private fun rebuildPermissions() {
        val needsMic = !hasMic()
        val needsOverlay = !canDrawOverlays()
        val needsNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (!needsMic && !needsOverlay && !needsNotif) {
            permissionCard.visibility = View.GONE
            return
        }
        permissionCard.visibility = View.VISIBLE
        permissionCard.removeAllViews()
        val header = TextView(this)
        header.setTextAppearance(R.style.SectionHeader)
        header.setTextColor(palette.warn)
        header.setPadding(0, 0, 0, dp(2))
        header.text = "PERMISSIONS NEEDED"
        permissionCard.addView(header)

        if (needsMic) {
            permissionRow(
                permissionCard,
                getString(R.string.perm_audio),
                "Grant"
            ) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
        }
        if (needsOverlay) {
            permissionRow(
                permissionCard,
                getString(R.string.perm_overlay),
                "Grant"
            ) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
        if (needsNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionRow(
                permissionCard,
                getString(R.string.perm_notif),
                "Grant"
            ) { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIF) }
        }
    }

    private fun permissionRow(
        parent: LinearLayout,
        title: String,
        actionLabel: String,
        action: () -> Unit
    ) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(4), 0, 0)
        val text = TextView(this)
        text.setTextAppearance(R.style.RowSummary)
        text.text = "• $title"
        Ui.styleTitle(text, palette)
        row.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val button = MaterialButton(this)
        button.text = actionLabel
        Ui.styleButton(button, palette, this)
        button.setOnClickListener { action() }
        row.addView(button)
        parent.addView(row)
    }

    private fun syncToolSwitches() {
        val p = palette
        for ((tool, tile) in toolTiles) {
            styleToolTile(tile, prefs.toolVisible(tool), p)
        }
    }

    private fun styleToolTile(tile: ToolDockTile, on: Boolean, p: Palette) {
        tile.disc.background = Ui.circle(
            this,
            if (on) p.accent else p.alpha(p.text, 0.08f),
            if (on) null else p.alpha(p.accent, 0.28f)
        )
        tile.icon.setColorFilter(if (on) p.bg else p.accent)
        tile.label.setTextColor(if (on) p.text else p.dim)
    }

    private fun toolIconRes(tool: Tool): Int = when (tool) {
        Tool.SPECTRUM -> R.drawable.ic_tool_spectrum
        Tool.WATERFALL -> R.drawable.ic_tool_waterfall
        Tool.WAVEFORM -> R.drawable.ic_tool_wave
        Tool.VECTOR -> R.drawable.ic_tool_vector
        Tool.METERS -> R.drawable.ic_tool_meters
    }

    private fun rebuildTools() {
        val p = palette
        toolsCard.removeAllViews()
        toolTiles.clear()

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(0, 0, 0, dp(6))
        val header = TextView(this)
        header.setTextAppearance(R.style.SectionHeader)
        header.setTextColor(p.accent)
        header.setPadding(0, 0, 0, 0)
        header.text = "TOOLS"
        head.addView(header, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val hint = TextView(this)
        hint.text = "also in notification & QS tile"
        hint.textSize = 10f
        hint.setTextColor(p.dim)
        head.addView(hint)
        toolsCard.addView(head)

        // 5-column visual icon dock matching the notification control panel.
        val dock = LinearLayout(this)
        dock.orientation = LinearLayout.HORIZONTAL
        dock.gravity = Gravity.CENTER
        for (tool in Tool.notificationOrder) {
            val slot = LinearLayout(this)
            slot.orientation = LinearLayout.VERTICAL
            slot.gravity = Gravity.CENTER_HORIZONTAL
            slot.setPadding(dp(2), dp(2), dp(2), dp(2))
            slot.isClickable = true

            val discSize = dp(38)
            val disc = FrameLayout(this)
            val icon = ImageView(this)
            icon.setImageResource(toolIconRes(tool))
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            val iconSize = dp(20)
            disc.addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
            slot.addView(disc, LinearLayout.LayoutParams(discSize, discSize))

            val label = TextView(this)
            label.text = tool.title
            label.textSize = 10.5f
            label.maxLines = 1
            label.gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(4)
            slot.addView(label, lp)

            val tile = ToolDockTile(disc, icon, label)
            styleToolTile(tile, prefs.toolVisible(tool), p)
            slot.setOnClickListener {
                slot.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                val next = !prefs.toolVisible(tool)
                prefs.setToolVisible(tool, next)
                val svc = service
                if (svc != null) {
                    svc.overlays.attach()
                    svc.overlays.syncVisibility()
                    svc.refreshNotification()
                } else {
                    ScopeService.setToolVisible(this, tool, next)
                }
                if (next && !canDrawOverlays()) {
                    toast("Grant \"display over other apps\" to float this tool")
                }
                if (next && !hasMic()) {
                    toast("Microphone permission is required to capture playback")
                }
            }
            toolTiles[tool] = tile
            dock.addView(slot, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        toolsCard.addView(dock)
    }

    // ------------------------------------------------------------------ preview

    private fun rebuildPreview() {
        clearPreview()
        if (!prefs.previewInApp) return
        val p = palette
        for (tool in Tool.notificationOrder) {
            if (!prefs.toolVisible(tool)) continue
            val view = createScopeView(tool)
            val wrapper = LinearLayout(this)
            wrapper.orientation = LinearLayout.VERTICAL
            wrapper.setPadding(dp(4), dp(4), dp(4), dp(4))
            wrapper.background = Ui.surface(this, p.panel, p.alpha(p.accent, 0.22f), 11f)
            wrapper.clipToOutline = true
            val caption = TextView(this)
            caption.text = tool.title.uppercase(java.util.Locale.US)
            caption.textSize = 9.5f
            caption.letterSpacing = 0.08f
            caption.setTypeface(Typeface.DEFAULT_BOLD)
            caption.setTextColor(p.accent)
            caption.setPadding(dp(4), 0, 0, dp(2))
            wrapper.addView(caption)
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(if (tool == Tool.VECTOR || tool == Tool.METERS) 176 else 146)
            )
            wrapper.addView(view, params)
            val wrapperParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            wrapperParams.topMargin = dp(6)
            previewContainer.addView(wrapper, wrapperParams)
            previewViews[tool] = view
        }
        if (previewViews.isEmpty()) {
            val hint = TextView(this)
            hint.setTextAppearance(R.style.RowSummary)
            Ui.styleSummary(hint, p)
            hint.setPadding(dp(2), dp(2), dp(2), dp(4))
            hint.text = "Tap a tool above to preview it here."
            previewContainer.addView(hint)
        }
    }

    private fun clearPreview() {
        previewContainer.removeAllViews()
        previewViews.clear()
    }

    private fun createScopeView(tool: Tool): View = when (tool) {
        Tool.SPECTRUM -> SpectrumView(this)
        Tool.WATERFALL -> WaterfallView(this)
        Tool.WAVEFORM -> WaveformView(this)
        Tool.VECTOR -> VectorScopeView(this)
        Tool.METERS -> MeterView(this)
    }

    // ------------------------------------------------------------------ capture flow

    private fun beginCaptureFlow() {
        if (!hasMic()) {
            toast("Microphone permission is required to capture playback audio")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIF)
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            toast("MediaProjection is not available on this device")
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) return
        if (resultCode == RESULT_OK && data != null) {
            if (!anyToolVisible()) {
                prefs.setToolVisible(Tool.SPECTRUM, true)
                rebuildTools()
                rebuildPreview()
            }
            ScopeService.startWithProjection(this, resultCode, data)
            handler.postDelayed({ refreshStatus() }, 700L)
        } else {
            toast("Screen capture permission was denied — LiteScope needs it to read playback audio")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        rebuildPermissions()
        if (requestCode == REQUEST_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            beginCaptureFlow()
        }
    }

    // ------------------------------------------------------------------ actions

    override fun effectiveCaptureRate(): Int {
        val live = service?.hub?.bus?.sampleRate ?: hub.bus.sampleRate
        return if (live > 0) live else hub.status.get().sampleRate
    }

    override fun isRecording(): Boolean = hub.recorder.isRecording

    override fun toggleRecording() {
        val svc = service
        if (svc == null) {
            toast("Start capture first")
            return
        }
        svc.toggleRecording()
        handler.postDelayed({ refreshStatus() }, 200L)
    }

    override fun setTestSignal(enabled: Boolean) {
        val svc = service
        if (svc != null) {
            svc.setTestSignal(enabled)
        } else {
            prefs.testSignal = enabled
            toast("Capture service is not running — open LiteScope and start capture first")
        }
        handler.postDelayed({ refreshStatus() }, 250L)
    }

    override fun isTestSignalRunning(): Boolean =
        service?.isTestSignalRunning() ?: hub.generator.isRunning

    override fun clearCursors() {
        hub.cursors.clear()
        toast("Measurement cursors cleared")
    }

    override fun resetWindowLayout() {
        service?.overlays?.resetLayout()
        toast("Window layout reset")
    }

    override fun resetAllSettings() {
        prefs.clearAll()
        settingsScreen.onPrefsChanged(emptySet())
        rebuildTools()
        rebuildPreview()
        toast("Settings reset")
    }

    // ------------------------------------------------------------------ helpers

    private fun anyToolVisible(): Boolean = Tool.entries.any { prefs.toolVisible(it) }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun canDrawOverlays(): Boolean = try {
        Settings.canDrawOverlays(this)
    } catch (t: Throwable) {
        false
    }

    private fun applyKeepScreenOn() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun View.buzz() {
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_PROJECTION = 1001
        private const val REQUEST_MIC = 1002
        private const val REQUEST_NOTIF = 1003
    }
}
