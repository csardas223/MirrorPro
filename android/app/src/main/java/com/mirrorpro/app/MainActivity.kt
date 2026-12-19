package com.mirrorpro.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

class MainActivity : Activity() {

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var startButton: Button
    private lateinit var newCodeButton: Button
    private lateinit var controlButton: Button
    private lateinit var controlNote: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var wifiRadio: RadioButton
    private lateinit var bleRadio: RadioButton
    private lateinit var dimBox: CheckBox
    private lateinit var autoBox: CheckBox
    private lateinit var resumeButton: Button
    private lateinit var trackpadButton: Button
    private lateinit var qrView: ImageView
    private lateinit var updateCurrent: TextView
    private lateinit var updateState: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var updateButton: Button
    private lateinit var updateCheckButton: Button
    private lateinit var updateInstallButton: Button
    private var updater: Updater? = null
    private var updatePendingAfterNotif = false
    private var qrCode = ""
    private var autoStartPending = false
    private var writeAsked = false
    private var batteryAsked = false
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
        qrView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Pairing QR code" }
        col.addView(qrView, LinearLayout.LayoutParams(dp(200), dp(200)).apply { topMargin = dp(6) })
        col.addView(label("Scan this QR on the Chromebook (Scan QR on the page) or open the link it holds.").apply { textSize = 12f })
        newCodeButton = Button(this).apply {
            text = "New code"
            setOnClickListener { AppState.newCode(this@MainActivity); refresh() }
        }
        col.addView(newCodeButton)

        col.addView(label("Mode").apply { setPadding(0, dp(16), 0, 0) })
        wifiRadio = RadioButton(this).apply { id = android.view.View.generateViewId(); text = "Wi-Fi" }
        bleRadio = RadioButton(this).apply { id = android.view.View.generateViewId(); text = "Bluetooth" }
        modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(wifiRadio); addView(bleRadio)
            check(if (savedMode() == MirrorService.MODE_BLE) bleRadio.id else wifiRadio.id)
            setOnCheckedChangeListener { _, id ->
                prefs().edit().putString("mode", if (id == bleRadio.id) MirrorService.MODE_BLE else MirrorService.MODE_WIFI).apply()
            }
        }
        col.addView(modeGroup)

        dimBox = CheckBox(this).apply {
            text = "Dim screen while mirroring"
            isChecked = prefs().getBoolean("dim", true)
            setOnCheckedChangeListener { _, on -> prefs().edit().putBoolean("dim", on).apply() }
        }
        col.addView(dimBox)

        autoBox = CheckBox(this).apply {
            text = "Start mirroring when the app opens"
            isChecked = prefs().getBoolean("autostart", true)
            setOnCheckedChangeListener { _, on -> prefs().edit().putBoolean("autostart", on).apply() }
        }
        col.addView(autoBox)

        startButton = Button(this).apply { setOnClickListener { writeAsked = false; onStartStop() } }
        col.addView(startButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        resumeButton = Button(this).apply {
            text = "Resume"
            setOnClickListener { askForCapture(REQ_RESUME) }
        }
        col.addView(resumeButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        trackpadButton = Button(this).apply {
            text = "Trackpad mode"
            setOnClickListener {
                if (!AppState.running) {
                    AppState.setStatus("Start mirroring first")
                } else if (!ControlService.isEnabled(this@MainActivity)) {
                    AppState.setStatus("Enable control first. Trackpad mode needs it.")
                } else {
                    // Only a cursor appears on the phone screen; the phone keeps its normal UI.
                    ControlService.setTrackpadMode(!ControlService.trackpadOn)
                }
                refresh()
            }
        }
        col.addView(trackpadButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        statusView = TextView(this).apply { setPadding(0, dp(8), 0, dp(16)) }
        col.addView(statusView)

        // In-app update: current version, new version when there is one, Update button, progress.
        col.addView(label("App update").apply { setPadding(0, dp(4), 0, 0) })
        updateCurrent = TextView(this).apply { text = "Installed version: " + appVersionName() }
        col.addView(updateCurrent)
        updateState = TextView(this).apply { text = "Checking for updates..." }
        col.addView(updateState)
        updateProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = android.view.View.GONE
        }
        col.addView(updateProgress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val updateRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        updateCheckButton = Button(this).apply {
            text = "Check for updates"
            setOnClickListener { updater?.check() }
        }
        updateButton = Button(this).apply {
            text = "Update"
            visibility = android.view.View.GONE
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    updatePendingAfterNotif = true
                    statusView.text = "Status: Allow notifications so Mirror Pro can show the install and resume prompts. The update still works while the app stays open."
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_UPD_NOTIF)
                } else {
                    updater?.startUpdate()
                }
            }
        }
        updateInstallButton = Button(this).apply {
            text = "Install"
            visibility = android.view.View.GONE
            setOnClickListener {
                if (updater?.openInstallConfirmation() != true) {
                    updateState.text = "Return to Mirror Pro and tap Install again, or open the Mirror Pro update ready notification."
                }
            }
        }
        updateRow.addView(updateCheckButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        updateRow.addView(updateButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        updateRow.addView(updateInstallButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(updateRow)
        col.addView(label("The update downloads and installs inside the app. Mirroring stops while it installs; start it again after the update.").apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        })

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
        if (!AppState.running) {
            // In case a session was killed mid-way.
            restoreName(this)
            ScreenDim.restore(this)
            ScreenRotate.restore(this)
            ShowTaps.restore(this)
        }
        updater = Updater(this, object : Updater.Listener {
            override fun onState(state: Int, message: String, remoteName: String?, remoteCode: Long?) {
                updateState.text = message
                updateCurrent.text = "Installed version: " + (updater?.currentName ?: appVersionName())
                val hasUpdate = state == Updater.AVAILABLE || state == Updater.NEED_PERMISSION ||
                    (state == Updater.ERROR && updater?.updateAvailable() == true)
                updateButton.visibility = if (hasUpdate) android.view.View.VISIBLE else android.view.View.GONE
                updateButton.text = if (state == Updater.ERROR) "Retry" else "Update"
                val waitingConfirm = state == Updater.READY_TO_INSTALL && updater?.canOpenConfirmation() == true
                updateInstallButton.visibility = if (waitingConfirm) android.view.View.VISIBLE else android.view.View.GONE
                val busyState = state == Updater.CHECKING || state == Updater.DOWNLOADING || state == Updater.READY_TO_INSTALL
                updateButton.isEnabled = !busyState && (state != Updater.NEED_PERMISSION || updater?.updateAvailable() == true)
                updateCheckButton.isEnabled = !busyState && state != Updater.NEED_PERMISSION
                if (state == Updater.CHECKING) { updateProgress.visibility = android.view.View.GONE; updateProgress.progress = 0 }
                if (state == Updater.DOWNLOADING) updateProgress.visibility = android.view.View.VISIBLE
                if (state == Updater.UP_TO_DATE || state == Updater.ERROR || state == Updater.INSTALLED ||
                    state == Updater.READY_TO_INSTALL || state == Updater.NEED_PERMISSION) updateProgress.visibility = android.view.View.GONE
            }

            override fun onProgress(percent: Int, message: String) {
                updateProgress.visibility = android.view.View.VISIBLE
                updateProgress.progress = percent
                updateState.text = message
                updateCheckButton.isEnabled = false
                updateButton.isEnabled = false
            }
        })
        updater?.check()
        // Opening the app starts mirroring by itself: one tap on the system screen-capture prompt.
        autoStartPending = savedInstanceState == null && !AppState.running && prefs().getBoolean("autostart", true)
    }

    private fun appVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    private fun prefs() = getSharedPreferences("mirrorpro", MODE_PRIVATE)
    private fun savedMode() = prefs().getString("mode", MirrorService.MODE_WIFI) ?: MirrorService.MODE_WIFI
    private fun isBle() = savedMode() == MirrorService.MODE_BLE

    override fun onResume() {
        super.onResume()
        AppState.addListener(listener)
        refresh()
        updater?.onResume()
        if (updater?.canOpenConfirmation() == true) {
            updateInstallButton.visibility = android.view.View.VISIBLE
            updateCheckButton.isEnabled = false
            updateButton.visibility = android.view.View.GONE
        }
        if (autoStartPending) {
            autoStartPending = false
            window.decorView.post {
                if (!isFinishing && !isDestroyed && !AppState.running) {
                    writeAsked = false
                    batteryAsked = false
                    onStartStop()
                }
            }
        }
    }

    override fun onPause() {
        updater?.onActivityPause()
        AppState.removeListener(listener)
        super.onPause()
    }

    override fun onDestroy() {
        updater?.destroy()
        updater = null
        super.onDestroy()
    }

    private fun refresh() {
        val running = AppState.running
        val code = AppState.code(this)
        codeView.text = code
        if (qrCode != code) {
            qrCode = code
            qrView.setImageBitmap(qrBitmap("https://" + getString(R.string.web_url) + "/#" + code))
        }
        startButton.text = if (running) "Stop" else "Start"
        newCodeButton.isEnabled = !running
        wifiRadio.isEnabled = !running
        bleRadio.isEnabled = !running
        dimBox.isEnabled = !running
        autoBox.isEnabled = !running
        trackpadButton.isEnabled = running
        trackpadButton.text = if (ControlService.trackpadOn) "Trackpad mode: ON" else "Trackpad mode"
        resumeButton.visibility = if (running && AppState.paused) android.view.View.VISIBLE else android.view.View.GONE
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
        if (isBle()) {
            if (Build.VERSION.SDK_INT >= 31) {
                val need = arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
                    .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), REQ_BT); return }
            }
            if (!bluetoothOn()) { askBluetoothOn(); return }
        }
        if (!ScreenDim.canWrite(this) && !writeAsked) {
            // Dimming, rotate and show-taps need "Modify system settings"; without it mirroring still works.
            writeAsked = true
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")), REQ_WRITE)
                return
            } catch (_: Throwable) {}
        }
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (!batteryAsked && pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            // Keeps the service and the Bluetooth / Wi-Fi link alive with the screen off.
            batteryAsked = true
            try {
                @android.annotation.SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_BATTERY)
                return
            } catch (_: Throwable) {}
        }
        askNotifThenCapture()
    }

    private fun bluetoothOn(): Boolean =
        getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true

    @android.annotation.SuppressLint("MissingPermission") // BLUETOOTH_CONNECT was checked just before
    private fun askBluetoothOn() {
        if (getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter == null) {
            statusView.text = "Status: This phone has no Bluetooth"
            return
        }
        @Suppress("DEPRECATION")
        try {
            startActivityForResult(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON)
        } catch (_: Throwable) {
            statusView.text = "Status: Turn on Bluetooth, then press Start"
        }
    }

    // Ask notifications first with a short reason (update and "Tap to resume" prompts), then the
    // optional microphone permission for phone audio, then open the screen-capture prompt.
    private fun askNotifThenCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            statusView.text = "Status: Allow notifications so Android can show the update installer and the resume prompt. You can skip it; the app still works."
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        askMicThenCapture()
    }

    private fun askMicThenCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "Status: Allow microphone for phone audio in Wi-Fi mode (optional; it is not used in Bluetooth mode)."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        askForCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) askMicThenCapture() // works either way; notifications are just hidden if denied
        if (requestCode == REQ_MIC) askForCapture() // optional; audio is simply silent if denied
        if (requestCode == REQ_UPD_NOTIF) {
            if (updatePendingAfterNotif) {
                updatePendingAfterNotif = false
                updater?.startUpdate()
            }
        }
        if (requestCode == REQ_BT) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) onStartStop()
            else statusView.text = "Status: Bluetooth mode needs the Nearby devices permission"
        }
    }

    private fun askForCapture(req: Int = REQ_CAPTURE) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14 QPR2+/15 defaults to "Share a single app"; ask for the whole default display.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            @Suppress("DEPRECATION")
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, req)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT_ON) {
            // Continue the normal start chain (Modify system settings, battery, notifications, capture).
            if (bluetoothOn()) onStartStop() else statusView.text = "Status: Bluetooth is off"
            return
        }
        if (requestCode == REQ_WRITE || requestCode == REQ_BATTERY) {
            if (!AppState.running) onStartStop()
            return
        }
        if (requestCode == REQ_RESUME) {
            if (resultCode == RESULT_OK && data != null && AppState.running) {
                startForegroundService(
                    Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_RESUME).putExtra(MirrorService.EXTRA_DATA, data)
                )
            }
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            statusView.text = "Status: Screen capture was not allowed"
            return
        }
        val i = Intent(this, MirrorService::class.java)
            .setAction(MirrorService.ACTION_START)
            .putExtra(MirrorService.EXTRA_DATA, data)
            .putExtra(MirrorService.EXTRA_MODE, savedMode())
        startForegroundService(i)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** QR for the pairing URL (the controller page reads the code from the #hash). */
    private fun qrBitmap(text: String): Bitmap? = try {
        val size = 480
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val black = Color.BLACK
        val white = Color.WHITE
        val px = IntArray(size * size)
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) px[row + x] = if (m[x, y]) black else white
        }
        bmp.setPixels(px, 0, size, 0, 0, size, size)
        bmp
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val REQ_NOTIF = 10
        private const val REQ_MIC = 17
        private const val REQ_UPD_NOTIF = 18
        private const val REQ_CAPTURE = 11
        private const val REQ_BT = 12
        private const val REQ_BT_ON = 13
        private const val REQ_WRITE = 14
        private const val REQ_BATTERY = 15
        private const val REQ_RESUME = 16
    }
}
