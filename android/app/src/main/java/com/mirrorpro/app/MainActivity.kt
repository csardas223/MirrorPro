package com.mirrorpro.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var startButton: Button
    private lateinit var newCodeButton: Button
    private lateinit var controlButton: Button
    private lateinit var controlNote: TextView
    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun label(s: String) = TextView(this).apply { text = s }

        col.addView(label("Pairing code"))
        codeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        col.addView(codeView)
        newCodeButton = Button(this).apply {
            text = "New code"
            setOnClickListener { AppState.newCode(this@MainActivity); refresh() }
        }
        col.addView(newCodeButton)

        startButton = Button(this).apply { setOnClickListener { onStartStop() } }
        col.addView(startButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })

        statusView = TextView(this).apply { setPadding(0, dp(8), 0, dp(16)) }
        col.addView(statusView)

        controlButton = Button(this).apply {
            text = "Enable control"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        col.addView(controlButton)
        controlNote = label(
            "In Accessibility, open Installed apps, choose \"Mirror Pro control\" and turn it on.\n" +
                "Samsung: if the switch is greyed out, open App info for Mirror Pro, tap the ⋮ menu, " +
                "choose \"Allow restricted settings\", then try again."
        ).apply { setPadding(0, dp(8), 0, 0) }
        col.addView(controlNote)
        val appInfo = Button(this).apply {
            text = "App info"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        col.addView(appInfo)
        controlNote.tag = appInfo

        col.addView(label("On the Chromebook open " + getString(R.string.web_url)).apply { setPadding(0, dp(24), 0, 0) })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        AppState.addListener(listener)
        refresh()
    }

    override fun onPause() {
        AppState.removeListener(listener)
        super.onPause()
    }

    private fun refresh() {
        val running = AppState.running
        codeView.text = AppState.code(this)
        startButton.text = if (running) "Stop" else "Start"
        newCodeButton.isEnabled = !running
        statusView.text = "Status: " + AppState.status
        val enabled = ControlService.isEnabled(this)
        controlButton.text = if (enabled) "Control enabled" else "Enable control"
        val vis = if (enabled) android.view.View.GONE else android.view.View.VISIBLE
        controlNote.visibility = vis
        (controlNote.tag as? android.view.View)?.visibility = vis
    }

    private fun onStartStop() {
        if (AppState.running) {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        askForCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) askForCapture() // works either way; the notification is just hidden if denied
    }

    private fun askForCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            statusView.text = "Status: Screen capture was not allowed"
            return
        }
        val i = Intent(this, MirrorService::class.java)
            .setAction(MirrorService.ACTION_START)
            .putExtra(MirrorService.EXTRA_DATA, data)
        startForegroundService(i)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_NOTIF = 10
        private const val REQ_CAPTURE = 11
    }
}
