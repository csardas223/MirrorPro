package com.mirrorpro.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app update: reads docs/version.json from the MirrorPro site, compares its versionCode with
 * this app's versionCode, and (when a newer one exists) streams docs/MirrorPro.apk straight into
 * a PackageInstaller session and commits it. The APK is signed with the same committed keystore
 * as every build, so Android replaces the old app in place.
 *
 * The install can never hang silently:
 *  - PENDING_USER_ACTION posts a high-priority notification with the confirmation PendingIntent
 *    (background activity starts are blocked on Android 10+; the notification brings the
 *    confirmation to the front), and also opens it directly when the app is in the foreground.
 *  - The real session/version state is polled while waiting/installing.
 *  - Every phase has a timeout; on timeout or failure the state becomes ERROR with a clear
 *    message and the Update button becomes a Retry button.
 */
class Updater(private val activity: Activity, private val listener: Listener) {

    interface Listener {
        /** state is one of the constants below; runs on the main thread. */
        fun onState(state: Int, message: String, remoteName: String?, remoteCode: Long?)
        /** Download progress 0..100; runs on the main thread. */
        fun onProgress(percent: Int, message: String)
    }

    companion object {
        const val CHECKING = 0
        const val UP_TO_DATE = 1
        const val AVAILABLE = 2
        const val DOWNLOADING = 3
        const val READY_TO_INSTALL = 4
        const val NEED_PERMISSION = 5
        const val ERROR = 6
        const val INSTALLED = 7

        const val BASE_URL = "https://mirrorpro-gate.mirrorpro-nathan.workers.dev/"
        private const val ACTION_INSTALL_STATUS = "com.mirrorpro.app.INSTALL_STATUS"
        private const val MAX_APK_BYTES = 200L * 1024 * 1024
        private const val CHANNEL_INSTALL_CONFIRM = "install_confirm"
        private const val NOTIF_INSTALL_CONFIRM = 3
        private const val CONFIRM_TIMEOUT_MS = 120_000L
        private const val INSTALL_TIMEOUT_MS = 120_000L
        private const val POLL_MS = 750L
        private const val PHASE_NONE = 0
        private const val PHASE_WAIT_CONFIRM = 1
        private const val PHASE_COMMIT = 2
    }

    val currentName: String
    val currentCode: Long

    private data class Remote(val versionName: String, val versionCode: Long, val apk: String)

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val receiving = AtomicBoolean(true)

    private var remote: Remote? = null
    private var downloading = false
    private var needPermission = false
    private var receiverRegistered = false
    /** True while MirrorPro's screen is resumed: the install confirmation can be opened directly. */
    private var foreground = false

    // Install tracking.
    private var sessionId = -1
    private var phase = PHASE_NONE
    private var deadlineAt = 0L

    init {
        var name = "?"
        var code = 0L
        try {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            name = info.versionName ?: "?"
            code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Throwable) {}
        currentName = name
        currentCode = code
        registerReceiver()
    }

    /** True when the last valid version.json has a newer versionCode than this app. */
    fun updateAvailable(): Boolean {
        val r = remote ?: return false
        return r.versionCode > currentCode
    }

    /** Read version.json and compare versions. Never fakes "up to date". */
    fun check() {
        if (!busy.compareAndSet(false, true)) return
        post { listener.onState(CHECKING, "Checking for updates...", null, null) }
        executor.execute {
            try {
                val body = httpGet(BASE_URL + "version.json?t=" + System.currentTimeMillis(), 32768)
                val j = JSONObject(body)
                val code = j.optLong("versionCode", 0L)
                val name = j.optString("versionName", "").trim()
                if (code <= 0L || name.isEmpty()) throw IOException("bad version file")
                var apk = j.optString("apk", "MirrorPro.apk").replace(Regex("[^A-Za-z0-9._-]"), "")
                if (apk.isEmpty() || !apk.endsWith(".apk")) apk = "MirrorPro.apk"
                val r = Remote(name, code, apk)
                remote = r
                if (r.versionCode > currentCode) {
                    post { listener.onState(AVAILABLE, "New version " + r.versionName + " is available (installed: " + currentName + ").", r.versionName, r.versionCode) }
                } else {
                    post { listener.onState(UP_TO_DATE, "Up to date. Installed version " + currentName + " is the newest.", r.versionName, r.versionCode) }
                }
            } catch (e: Throwable) {
                post {
                    listener.onState(
                        ERROR,
                        "Could not check for updates. Check the internet connection and try again." +
                            (e.message?.let { " (" + it + ")" } ?: ""),
                        null, null
                    )
                }
            } finally {
                busy.set(false)
            }
        }
    }

    /** Download and install the newer APK, or ask for the install permission first. */
    fun startUpdate() {
        val r = remote ?: return
        if (r.versionCode <= currentCode) {
            post { listener.onState(UP_TO_DATE, "Up to date. Installed version " + currentName + " is the newest.", r.versionName, r.versionCode) }
            return
        }
        if (downloading) return
        if (busy.get()) return
        if (!canInstall()) {
            needPermission = true
            post {
                listener.onState(
                    NEED_PERMISSION,
                    "Android needs your OK first: allow installs from Mirror Pro on the next screen, then come back. The update starts by itself.",
                    r.versionName, r.versionCode
                )
            }
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName)))
            } catch (_: Throwable) {}
            return
        }
        needPermission = false
        downloadAndInstall(r)
    }

    /** Call from Activity.onResume: continue the update after the user allowed installs. */
    fun onResume() {
        foreground = true
        if (needPermission && canInstall()) {
            needPermission = false
            val r = remote ?: return
            if (r.versionCode > currentCode) startUpdate()
        }
    }

    /** Call from Activity.onPause: the install confirmation must then go through a notification. */
    fun onActivityPause() {
        foreground = false
    }

    fun destroy() {
        receiving.set(false)
        stopTracking()
        cancelInstallConfirm()
        try { if (receiverRegistered) activity.unregisterReceiver(receiver) } catch (_: Throwable) {}
        receiverRegistered = false
        executor.shutdownNow()
    }

    private fun canInstall(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 26) activity.packageManager.canRequestPackageInstalls() else true
        } catch (_: Throwable) {
            false
        }
    }

    private fun downloadAndInstall(r: Remote) {
        if (!busy.compareAndSet(false, true)) return
        downloading = true
        phase = PHASE_NONE
        post { listener.onState(DOWNLOADING, "Starting download of version " + r.versionName + " (about 15 MB)...", r.versionName, r.versionCode) }
        val dName = r.versionName
        val dCode = r.versionCode
        executor.execute {
            val tmp = File(activity.cacheDir, "update-" + r.versionCode + ".apk")
            try {
                val url = URL(BASE_URL + r.apk)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("Cache-Control", "no-cache")
                }
                var total = -1L
                try {
                    val resp = conn.responseCode
                    if (resp != HttpURLConnection.HTTP_OK) throw IOException("download failed (server said " + resp + ")")
                    total = conn.contentLengthLong
                    if (total > MAX_APK_BYTES) throw IOException("download too large")
                    var done = 0L
                    var lastPct = -1
                    var lastAt = 0L
                    conn.inputStream.use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done > MAX_APK_BYTES) throw IOException("download too large")
                                val now = SystemClock.uptimeMillis()
                                if (total > 0) {
                                    val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct && (now - lastAt >= 120 || pct == 100)) {
                                        lastPct = pct
                                        lastAt = now
                                        val d = done
                                        val t = total
                                        post { listener.onProgress(pct, "Downloading version " + dName + ": " + pct + "% (" + mb(d) + " of " + mb(t) + ")") }
                                    }
                                } else if (now - lastAt >= 250) {
                                    lastAt = now
                                    val d = done
                                    post { listener.onProgress(0, "Downloading version " + dName + ": " + mb(d) + "...") }
                                }
                            }
                        }
                    }
                    if (total > 0 && done != total) throw IOException("download stopped early")
                } finally {
                    try { conn.disconnect() } catch (_: Throwable) {}
                }
                val len = tmp.length()
                if (len <= 0) throw IOException("download was empty")
                // Quick check that the file is an APK (zip) before handing it to the installer.
                val magic = ByteArray(2)
                tmp.inputStream().use { it.read(magic) }
                if (magic[0] != 0x50.toByte() || magic[1] != 0x4B.toByte()) throw IOException("download was not an APK")
                post { listener.onProgress(100, "Download complete (" + mb(len) + "). Opening the install screen...") }
                installFile(tmp, len, r)
            } catch (e: Throwable) {
                try { tmp.delete() } catch (_: Throwable) {}
                failUpdate("Update failed: " + (e.message ?: "error") + ". Tap Retry.", dName, dCode)
            }
        }
    }

    /** Hand the downloaded APK to PackageInstaller and commit the install. */
    private fun installFile(file: File, len: Long, r: Remote) {
        val pi = activity.packageManager.packageInstaller
        var id = -1
        var session: PackageInstaller.Session? = null
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setSize(len) }
            id = pi.createSession(params)
            sessionId = id
            session = pi.openSession(id)
            val out = session.openWrite("MirrorPro.apk", 0L, len)
            try {
                file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                try { session.fsync(out) } catch (_: Throwable) {}
            } finally {
                try { out.close() } catch (_: Throwable) {}
            }
            val status = Intent(ACTION_INSTALL_STATUS).setPackage(activity.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(activity, 1, status, flags)
            phase = PHASE_COMMIT
            downloading = false
            deadlineAt = SystemClock.uptimeMillis() + INSTALL_TIMEOUT_MS
            post { listener.onState(READY_TO_INSTALL, "Installing version " + r.versionName + "...", r.versionName, r.versionCode) }
            startTracking()
            session.commit(pending.intentSender)
        } catch (e: Throwable) {
            try { session?.abandon() } catch (_: Throwable) {}
            if (id >= 0) try { pi.abandonSession(id) } catch (_: Throwable) {}
            failUpdate("Install could not start: " + (e.message ?: "error") + ". Tap Retry.", r.versionName, r.versionCode)
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    // ---------------- install tracking, status polling, timeouts ----------------

    private val watchdog = object : Runnable {
        override fun run() {
            if (phase == PHASE_NONE) return
            val r = remote
            if (SystemClock.uptimeMillis() < deadlineAt) {
                main.postDelayed(this, 500L)
                return
            }
            // Timeout: never hang at "Installing..." or "Waiting for Install confirmation".
            if (isNewVersionInstalled()) {
                finishInstalled(r)
                return
            }
            val wasConfirm = phase == PHASE_WAIT_CONFIRM
            abandonSession()
            stopTracking()
            cancelInstallConfirm()
            downloading = false
            busy.set(false)
            val msg = if (wasConfirm) {
                "Install was not confirmed in time. Tap Retry to start the update again."
            } else {
                "Install did not finish in time. Tap Retry to start the update again."
            }
            val name = r?.versionName
            val code = r?.versionCode
            post { listener.onState(ERROR, msg, name, code) }
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (phase == PHASE_NONE) return
            val r = remote
            if (isNewVersionInstalled()) {
                finishInstalled(r)
                return
            }
            if (phase == PHASE_WAIT_CONFIRM) {
                val name = r?.versionName ?: ""
                val code = r?.versionCode
                post {
                    listener.onState(
                        READY_TO_INSTALL,
                        "Waiting for Install confirmation for version " + name + ". Tap the notification or Install on the screen.",
                        r?.versionName, code
                    )
                }
            } else if (phase == PHASE_COMMIT) {
                // Show the real session status from PackageInstaller.
                val info = try {
                    if (sessionId >= 0) activity.packageManager.packageInstaller.getSessionInfo(sessionId) else null
                } catch (_: Throwable) {
                    null
                }
                val name = r?.versionName ?: ""
                val msg = if (info != null) {
                    "Installing version " + name + "... Android installer session " + sessionId + " is active."
                } else {
                    "Install session " + sessionId + " ended. Waiting for Android to report the result..."
                }
                post { listener.onState(READY_TO_INSTALL, msg, r?.versionName, r?.versionCode) }
            }
            main.postDelayed(this, POLL_MS)
        }
    }

    private fun startTracking() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(poller)
        main.postDelayed(watchdog, 500L)
        main.postDelayed(poller, POLL_MS)
    }

    private fun stopTracking() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(poller)
        phase = PHASE_NONE
    }

    private fun installedVersionCode(): Long {
        return try {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun isNewVersionInstalled(): Boolean = installedVersionCode() > currentCode

    private fun abandonSession() {
        val id = sessionId
        sessionId = -1
        if (id >= 0) {
            try { activity.packageManager.packageInstaller.abandonSession(id) } catch (_: Throwable) {}
        }
    }

    private fun finishInstalled(r: Remote?) {
        stopTracking()
        abandonSession()
        cancelInstallConfirm()
        downloading = false
        busy.set(false)
        post {
            listener.onState(INSTALLED, "Update installed. Open Mirror Pro again to use the new version.", r?.versionName, r?.versionCode)
        }
    }

    private fun failUpdate(message: String, name: String?, code: Long?) {
        stopTracking()
        abandonSession()
        cancelInstallConfirm()
        downloading = false
        busy.set(false)
        post { listener.onState(ERROR, message, name, code) }
    }

    /**
     * Background install confirmation: a high-priority notification with the PackageInstaller
     * confirmation Intent. On Android 10+ a background app cannot start the confirmation
     * activity itself, so the heads-up notification brings it to the front when tapped.
     */
    private fun showInstallConfirm(confirm: Intent, r: Remote?) {
        try {
            val nm = activity.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(
                    CHANNEL_INSTALL_CONFIRM,
                    "Install update",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "Confirmation to install a downloaded Mirror Pro update" }
                nm.createNotificationChannel(ch)
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                activity, 2, confirm,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = Notification.Builder(activity, CHANNEL_INSTALL_CONFIRM)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Mirror Pro update ready")
                .setContentText("Tap to install version " + (r?.versionName ?: "update") + ".")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(Notification.PRIORITY_HIGH)
                .build()
            nm.notify(NOTIF_INSTALL_CONFIRM, n)
        } catch (_: Throwable) {
        }
    }

    private fun cancelInstallConfirm() {
        try {
            activity.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_INSTALL_CONFIRM)
        } catch (_: Throwable) {
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val r = remote
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    downloading = false
                    phase = PHASE_WAIT_CONFIRM
                    deadlineAt = SystemClock.uptimeMillis() + CONFIRM_TIMEOUT_MS
                    startTracking()
                    val name = r?.versionName ?: ""
                    val code = r?.versionCode
                    post {
                        listener.onState(
                            READY_TO_INSTALL,
                            "Waiting for Install confirmation for version " + name + ". Tap the notification or Install on the screen.",
                            r?.versionName, code
                        )
                    }
                    if (confirm != null) {
                        // Always post the high-priority notification so the confirmation can be
                        // brought to the front even when the app is in the background.
                        showInstallConfirm(confirm, r)
                        if (foreground) {
                            try {
                                val direct = Intent(confirm)
                                direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                activity.startActivity(direct)
                            } catch (_: Throwable) {
                                // Notification is already posted above.
                            }
                        }
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    finishInstalled(r)
                }
                else -> {
                    val extra = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    val msg = when (status) {
                        PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled. Tap Retry to try again."
                        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the install. Allow installs from Mirror Pro, then tap Retry."
                        PackageInstaller.STATUS_FAILURE_CONFLICT -> "The install clashed with an existing app. Tap Retry to try again."
                        PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free space to install the update."
                        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update cannot be installed on this phone."
                        PackageInstaller.STATUS_FAILURE_INVALID -> "The downloaded file was not a valid update. Tap Retry to try again."
                        else -> "Install failed" + (if (!extra.isNullOrBlank()) " (" + extra + ")" else "") + ". Tap Retry to try again."
                    }
                    stopTracking()
                    abandonSession()
                    cancelInstallConfirm()
                    downloading = false
                    busy.set(false)
                    post { listener.onState(ERROR, msg, r?.versionName, r?.versionCode) }
                }
            }
        }
    }

    private fun registerReceiver() {
        try {
            val filter = IntentFilter(ACTION_INSTALL_STATUS)
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                activity.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun httpGet(urlStr: String, maxBytes: Int): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 10000
            instanceFollowRedirects = true
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("server said " + code)
            val buf = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val chunk = CharArray(4096)
                while (true) {
                    val n = r.read(chunk)
                    if (n < 0) break
                    buf.append(chunk, 0, n)
                    if (buf.length > maxBytes) throw IOException("version file too large")
                }
            }
            return buf.toString()
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun mb(bytes: Long): String {
        val tenths = bytes * 10.0 / (1024.0 * 1024.0)
        val whole = (tenths / 10).toInt()
        val frac = Math.round(tenths - whole * 10).toInt()
        return if (whole == 0) String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0)) else "$whole.$frac MB"
    }

    private fun post(block: () -> Unit) {
        main.post {
            if (!receiving.get()) return@post
            val a = activity
            if (a.isFinishing || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed)) return@post
            try { block() } catch (_: Throwable) {}
        }
    }
}
