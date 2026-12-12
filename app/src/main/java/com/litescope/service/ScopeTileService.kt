package com.litescope.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.litescope.R
import com.litescope.core.ScopeHub
import com.litescope.core.Tool
import com.litescope.ui.CaptureConsentActivity

/**
 * Quick Settings tile.
 *
 * While capture is running, tapping the tile shows/hides every floating scope window *without*
 * leaving the current app. When capture is not running yet, tapping raises a transparent consent
 * host directly over the current app to start playback capture and pop up the floating panels,
 * without ever jumping to `MainActivity`.
 */
class ScopeTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val hub = ScopeHub.get(this)
        val status = hub.status.get()
        if (status.active || status.testSignal) {
            val show = !anyToolVisible(hub)
            ScopeService.setAllTools(this, show)
            updateTile(overrideShowing = show)
        } else {
            launchConsentOverlay()
        }
    }

    private fun anyToolVisible(hub: ScopeHub): Boolean =
        Tool.entries.any { hub.prefs.toolVisible(it) }

    private fun updateTile(overrideShowing: Boolean? = null) {
        val tile = qsTile ?: return
        val hub = ScopeHub.get(this)
        val status = hub.status.get()
        val running = status.active || status.testSignal
        val showing = overrideShowing ?: (running && anyToolVisible(hub))
        tile.state = if (showing) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        tile.subtitle = when {
            !running -> "Start capture"
            showing -> {
                val count = Tool.entries.count { hub.prefs.toolVisible(it) }
                if (count > 0) "$count active" else "Shown"
            }
            else -> "Hidden"
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchConsentOverlay() {
        val intent = Intent(this, CaptureConsentActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                901,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestSync(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ScopeTileService::class.java)
                )
            } catch (_: Throwable) {
                // ignore when tile is not added
            }
        }
    }
}
