package com.mirrorpro.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** One tap from the "Tap to resume mirroring" notification: ask for screen capture again, resume. */
class ResumeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppState.running) { finish(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Ask for the whole default display, not the Android 14+/15 single-app default.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            @Suppress("DEPRECATION")
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        // Re-check the session: it may have been stopped while the consent dialog was open.
        // Starting the service then would hit its early-return path (H6).
        if (requestCode == REQ && resultCode == RESULT_OK && data != null && AppState.running) {
            startForegroundService(
                Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_RESUME).putExtra(MirrorService.EXTRA_DATA, data)
            )
        }
        finish()
    }

    companion object { private const val REQ = 1 }
}
