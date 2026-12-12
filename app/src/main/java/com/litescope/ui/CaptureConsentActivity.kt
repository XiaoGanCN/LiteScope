package com.litescope.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.litescope.core.Prefs
import com.litescope.core.Tool
import com.litescope.service.ScopeService
import com.litescope.service.ScopeTileService

/**
 * Transparent, no-history trampoline activity launched from the Quick Settings tile when capture
 * is not yet running.
 *
 * `MediaProjection` consent must be requested from an Activity, so this invisible host raises the
 * system capture dialog directly over whatever app the user is in, starts [ScopeService] (which
 * spawns the floating scope windows immediately), and finishes without ever opening [MainActivity].
 */
class CaptureConsentActivity : Activity() {

    private var requested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finishQuietly()
            return
        }
        proceed()
    }

    private fun proceed() {
        if (requested) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Toast.makeText(this, "MediaProjection is not available on this device", Toast.LENGTH_SHORT).show()
            finishQuietly()
            return
        }
        requested = true
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            proceed()
        } else {
            Toast.makeText(
                this,
                "Microphone permission is required to capture playback audio",
                Toast.LENGTH_SHORT
            ).show()
            finishQuietly()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PROJECTION && resultCode == RESULT_OK && data != null) {
            val prefs = Prefs.get(this)
            if (Tool.entries.none { prefs.toolVisible(it) }) {
                prefs.setToolVisible(Tool.SPECTRUM, true)
            }
            ScopeService.startWithProjection(this, resultCode, data)
            ScopeTileService.requestSync(this)
        }
        finishQuietly()
    }

    private fun finishQuietly() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val REQUEST_PROJECTION = 2001
        private const val REQUEST_MIC = 2002
    }
}
