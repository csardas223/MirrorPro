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
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app update: reads version.json from the MirrorPro Worker, compares versionCode with this
 * app's versionCode, downloads the APK, verifies its sha256, package name, version and signing
 * certificate, then streams it into a PackageInstaller session and commits it.
 *
 * The install can never hang silently:
 *  - PENDING_USER_ACTION opens the confirmation directly when foreground, or posts a
 *    high-priority notification when backgrounded and notifications are enabled. The
 *    confirmation Intent is kept so returning to the app (onResume) or tapping Install can
 *    open it even when notifications are denied.
 *  - The real session/version state is polled while waiting/installing.
 *  - Every phase has a timeout (confirm: 10 minutes); on timeout or failure the state becomes
 *    ERROR with a clear message and the Update button becomes a Retry button.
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

        const val BASE_URL = UpdaterLogic.BASE_URL
        private const val ACTION_INSTALL_STATUS = "com.mirrorpro.app.INSTALL_STATUS"
        private const val EXTRA_NONCE = "com.mirrorpro.app.INSTALL_NONCE"
        private const val EXTRA_SESSION_ID = "com.mirrorpro.app.INSTALL_SESSION"
        private const val CHANNEL_INSTALL_CONFIRM = "install_confirm"
        private const val NOTIF_INSTALL_CONFIRM = UpdaterLogic.NOTIF_INSTALL_CONFIRM
    }

    private class CancelledUpdate : Exception()
    private class SignatureMismatchException : Exception()

    val currentName: String
    val currentCode: Long

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val receiving = AtomicBoolean(true)
    private val cancelled = AtomicBoolean(false)
    /** Random extra placed in the status PendingIntent; spoofed broadcasts are ignored. */
    private val nonce: String = UUID.randomUUID().toString()

    private var remote: UpdaterLogic.RemoteInfo? = null
    private var downloading = false
    private var needPermission = false
    private var receiverRegistered = false
    /** True while MirrorPro's screen is resumed: the install confirmation can be opened directly. */
    private var foreground = false

    // Install tracking.
    private var sessionId = -1
    private var phase = UpdaterLogic.PHASE_NONE
    private var deadlineAt = 0L
    /** PackageInstaller confirmation Intent kept for onResume recovery and the Install button. */
    private var pendingConfirm: Intent? = null
    /** True after STATUS_SUCCESS until the poller confirms the new version is really installed. */
    private var statusSuccessSeen = false

    // C2: this property MUST be declared before the init block. Kotlin initializes properties in
    // textual order, so registering the receiver from init while this declaration came later
    // passed null to registerReceiver and no PackageInstaller status ever arrived.
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            // Only accept status broadcasts created by our own PendingIntent (nonce check also
            // protects API 29-32 where dynamic receivers cannot be marked NOT_EXPORTED).
            if (intent.getStringExtra(EXTRA_NONCE) != nonce) return
            if (sessionId >= 0 && intent.getIntExtra(EXTRA_SESSION_ID, -1) != sessionId) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val r = remote
            when (UpdaterLogic.statusAction(status, phase)) {
                UpdaterLogic.StatusAction.IGNORE -> return
                UpdaterLogic.StatusAction.CONFIRM -> {
                    val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    downloading = false
                    if (confirm == null) {
                        // L2: nothing to open, so do not wait for a notification that never comes.
                        failUpdate("Android did not provide the install confirmation screen. Tap Retry to start the update again.", r?.versionName, r?.versionCode)
                        return
                    }
                    pendingConfirm = Intent(confirm)
                    phase = UpdaterLogic.PHASE_WAIT_CONFIRM
                    deadlineAt = SystemClock.uptimeMillis() + UpdaterLogic.CONFIRM_TIMEOUT_MS
                    startTracking()
                    val msg = UpdaterLogic.confirmMessage(r?.versionName ?: "", foreground, notificationsEnabled())
                    post { listener.onState(READY_TO_INSTALL, msg, r?.versionName, r?.versionCode) }
                    if (foreground) {
                        cancelInstallConfirm()
                        openInstallConfirmation()
                    } else if (notificationsEnabled()) {
                        showInstallConfirm(confirm, r)
                    }
                }
                UpdaterLogic.StatusAction.SUCCESS -> {
                    if (isNewVersionInstalled()) {
                        finishInstalled(r)
                    } else {
                        // Do not trust STATUS_SUCCESS alone: wait for PackageManager to report
                        // the new version; the poller/watchdog verify it within the deadline.
                        statusSuccessSeen = true
                        phase = UpdaterLogic.PHASE_COMMIT
                        deadlineAt = SystemClock.uptimeMillis() + UpdaterLogic.INSTALL_TIMEOUT_MS
                        startTracking()
                        post {
                            listener.onState(
                                READY_TO_INSTALL,
                                "Android finished installing version " + (r?.versionName ?: "") + ". Checking the installed version...",
                                r?.versionName, r?.versionCode
                            )
                        }
                    }
                }
                UpdaterLogic.StatusAction.FAILURE -> {
                    val extra = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    failUpdate(UpdaterLogic.installErrorMessage(status, extra), r?.versionName, r?.versionCode)
                }
            }
        }
    }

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
        // L4: a "update ready" notification from an earlier run must not linger.
        cancelInstallConfirm()
        registerReceiver()
    }

    /** True when the last valid version.json has a newer versionCode than this app. */
    fun updateAvailable(): Boolean {
        val r = remote ?: return false
        return r.versionCode > currentCode
    }

    /** True while Android is waiting for the user to confirm the install. */
    fun canOpenConfirmation(): Boolean =
        phase == UpdaterLogic.PHASE_WAIT_CONFIRM && pendingConfirm != null

    /** Open the install confirmation screen directly (Install button / onResume recovery). */
    fun openInstallConfirmation(): Boolean {
        if (phase != UpdaterLogic.PHASE_WAIT_CONFIRM) return false
        val c = pendingConfirm ?: return false
        cancelInstallConfirm() // no stale background notification once the screen is open
        return try {
            val direct = Intent(c)
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(direct)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Read version.json and compare versions. Never fakes "up to date". */
    fun check() {
        if (!busy.compareAndSet(false, true)) return
        post { listener.onState(CHECKING, "Checking for updates...", null, null) }
        executor.execute {
            try {
                val body = httpGet(BASE_URL + "version.json?t=" + System.currentTimeMillis(), 32768)
                val j = try { JSONObject(body) } catch (_: Throwable) { throw IOException("bad version file") }
                val r = UpdaterLogic.validateVersion(
                    j.optLong("versionCode", 0L),
                    j.optString("versionName", ""),
                    j.optString("apk", "MirrorPro.apk"),
                    j.optString("url", ""),
                    j.optString("sha256", ""),
                )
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

    /** Call from Activity.onResume: continue after permission and recover a waiting confirmation. */
    fun onResume() {
        foreground = true
        if (needPermission && canInstall()) {
            needPermission = false
            val r = remote
            if (r != null && r.versionCode > currentCode) startUpdate()
        }
        if (phase == UpdaterLogic.PHASE_WAIT_CONFIRM) {
            val r = remote
            val msg = UpdaterLogic.confirmMessage(r?.versionName ?: "", foreground = true, notificationsEnabled = notificationsEnabled())
            post { listener.onState(READY_TO_INSTALL, msg, r?.versionName, r?.versionCode) }
            openInstallConfirmation()
        }
    }

    /** Call from Activity.onPause: the install confirmation must then go through a notification. */
    fun onActivityPause() {
        foreground = false
        if (phase == UpdaterLogic.PHASE_WAIT_CONFIRM) {
            val r = remote
            val enabled = notificationsEnabled()
            pendingConfirm?.let { if (enabled) showInstallConfirm(it, r) }
            post {
                listener.onState(
                    READY_TO_INSTALL,
                    UpdaterLogic.confirmMessage(r?.versionName ?: "", foreground = false, notificationsEnabled = enabled),
                    r?.versionName, r?.versionCode
                )
            }
        }
    }

    fun destroy() {
        cancelled.set(true)
        receiving.set(false)
        pendingConfirm = null
        stopTracking()
        abandonSession()
        cancelInstallConfirm()
        try { if (receiverRegistered) activity.unregisterReceiver(receiver) } catch (_: Throwable) {}
        receiverRegistered = false
        downloading = false
        busy.set(false)
        executor.shutdownNow()
    }

    private fun canInstall(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 26) activity.packageManager.canRequestPackageInstalls() else true
        } catch (_: Throwable) {
            false
        }
    }

    private fun notificationsEnabled(): Boolean {
        return try {
            activity.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupOldDownloads(keep: File?) {
        try {
            activity.cacheDir.listFiles()?.forEach {
                if (it.isFile && it.name.startsWith("update-") && it.name.endsWith(".apk") && it != keep) {
                    try { it.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    private fun downloadAndInstall(r: UpdaterLogic.RemoteInfo) {
        if (!busy.compareAndSet(false, true)) return
        downloading = true
        phase = UpdaterLogic.PHASE_NONE
        pendingConfirm = null
        statusSuccessSeen = false
        post { listener.onState(DOWNLOADING, "Starting download of version " + r.versionName + " (about 15 MB)...", r.versionName, r.versionCode) }
        val dName = r.versionName
        val dCode = r.versionCode
        executor.execute {
            if (cancelled.get()) { downloading = false; busy.set(false); return@execute }
            val tmp = File(activity.cacheDir, "update-" + r.versionCode + ".apk")
            try {
                try { if (tmp.exists()) tmp.delete() } catch (_: Throwable) {}
                cleanupOldDownloads(tmp)
                val safeUrl = UpdaterLogic.validateUrl(r.url)
                val url = URL(safeUrl)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("Cache-Control", "no-cache")
                }
                var total = -1L
                val downloadDeadline = SystemClock.uptimeMillis() + UpdaterLogic.DOWNLOAD_TIMEOUT_MS
                try {
                    val resp = conn.responseCode
                    if (resp != HttpURLConnection.HTTP_OK) throw IOException("download failed (server said " + resp + ")")
                    val finalUrl = conn.url
                    if (!"https".equals(finalUrl.protocol, true) ||
                        !UpdaterLogic.ALLOWED_HOST.equals(finalUrl.host, ignoreCase = true)) {
                        throw IOException("bad update url")
                    }
                    total = conn.contentLengthLong
                    if (total > UpdaterLogic.MAX_APK_BYTES) throw IOException("download too large")
                    val usable = try { activity.cacheDir.usableSpace } catch (_: Throwable) { 0L }
                    if (!UpdaterLogic.hasSpace(usable, total)) throw IOException("not enough free space")
                    var done = 0L
                    var lastPct = -1
                    var lastAt = 0L
                    conn.inputStream.use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (!UpdaterLogic.mayDownload(cancelled.get())) throw CancelledUpdate()
                                if (UpdaterLogic.downloadExpired(SystemClock.uptimeMillis(), downloadDeadline)) {
                                    throw IOException("download timed out")
                                }
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done > UpdaterLogic.MAX_APK_BYTES) throw IOException("download too large")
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
                if (cancelled.get()) throw CancelledUpdate()
                val len = tmp.length()
                if (len <= 0) throw IOException("download was empty")
                // Verify the exact bytes before trusting the APK: sha256, zip header, package,
                // versionCode/versionName and signing certificate.
                val actualSha = UpdaterLogic.sha256Hex(tmp)
                if (!actualSha.equals(r.sha256, ignoreCase = true)) throw IOException("downloaded file checksum did not match")
                val header = ByteArray(2)
                tmp.inputStream().use { it.read(header) }
                if (!UpdaterLogic.looksLikeApk(header)) throw IOException("download was not an APK")
                verifyApk(tmp, r)
                if (cancelled.get()) throw CancelledUpdate()
                post { listener.onProgress(100, "Download complete (" + mb(len) + "). Opening the install screen...") }
                installFile(tmp, len, r)
            } catch (_: CancelledUpdate) {
                try { tmp.delete() } catch (_: Throwable) {}
                downloading = false
                busy.set(false)
            } catch (_: SignatureMismatchException) {
                try { tmp.delete() } catch (_: Throwable) {}
                if (!cancelled.get()) failUpdate(UpdaterLogic.SIGNATURE_MISMATCH_MESSAGE, dName, dCode)
                else { downloading = false; busy.set(false) }
            } catch (e: Throwable) {
                try { tmp.delete() } catch (_: Throwable) {}
                if (!cancelled.get()) {
                    failUpdate("Update failed: " + (e.message ?: "error") + ". Tap Retry.", dName, dCode)
                } else {
                    downloading = false
                    busy.set(false)
                }
            }
        }
    }

    /** Verify the downloaded archive matches the manifest and is signed by the installed key. */
    private fun verifyApk(file: File, r: UpdaterLogic.RemoteInfo) {
        val pm = activity.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw IOException("download was not a valid APK")
        if (archive.packageName != UpdaterLogic.PACKAGE_NAME) throw IOException("downloaded APK has the wrong package name")
        val vc = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else @Suppress("DEPRECATION") archive.versionCode.toLong()
        if (vc != r.versionCode) throw IOException("downloaded APK version does not match the update file")
        if (!archive.versionName.isNullOrEmpty() && archive.versionName != r.versionName) {
            throw IOException("downloaded APK version name does not match the update file")
        }
        val archiveSig = signerSha256(archive) ?: throw IOException("downloaded APK signature could not be read")
        val installedSig = try {
            signerSha256(pm.getPackageInfo(activity.packageName, flags))
        } catch (_: Throwable) {
            null
        }
        if (installedSig != null && !installedSig.equals(archiveSig, ignoreCase = true)) {
            throw SignatureMismatchException()
        }
    }

    private fun signerSha256(info: android.content.pm.PackageInfo): String? {
        return try {
            val si = info.signingInfo ?: return null
            val cert = si.apkContentsSigners?.firstOrNull() ?: si.signingCertificateHistory?.firstOrNull() ?: return null
            UpdaterLogic.sha256Hex(cert.toByteArray())
        } catch (_: Throwable) {
            null
        }
    }

    /** Hand the downloaded APK to PackageInstaller and commit the install. */
    private fun installFile(file: File, len: Long, r: UpdaterLogic.RemoteInfo) {
        if (cancelled.get()) {
            try { file.delete() } catch (_: Throwable) {}
            downloading = false
            busy.set(false)
            return
        }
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
                        if (cancelled.get()) throw CancelledUpdate()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                try { session.fsync(out) } catch (_: Throwable) {}
            } finally {
                try { out.close() } catch (_: Throwable) {}
            }
            if (cancelled.get()) throw CancelledUpdate()
            val status = Intent(ACTION_INSTALL_STATUS)
                .setPackage(activity.packageName)
                .putExtra(EXTRA_NONCE, nonce)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(activity, 1, status, flags)
            phase = UpdaterLogic.PHASE_COMMIT
            downloading = false
            pendingConfirm = null
            statusSuccessSeen = false
            deadlineAt = SystemClock.uptimeMillis() + UpdaterLogic.INSTALL_TIMEOUT_MS
            post { listener.onState(READY_TO_INSTALL, "Installing version " + r.versionName + "...", r.versionName, r.versionCode) }
            startTracking()
            if (!UpdaterLogic.canCommit(cancelled.get())) throw CancelledUpdate()
            session.commit(pending.intentSender)
        } catch (_: CancelledUpdate) {
            try { session?.abandon() } catch (_: Throwable) {}
            if (id >= 0) try { pi.abandonSession(id) } catch (_: Throwable) {}
            if (sessionId == id) sessionId = -1
            downloading = false
            busy.set(false)
        } catch (e: Throwable) {
            try { session?.abandon() } catch (_: Throwable) {}
            if (id >= 0) try { pi.abandonSession(id) } catch (_: Throwable) {}
            if (!cancelled.get()) {
                failUpdate("Install could not start: " + (e.message ?: "error") + ". Tap Retry.", r.versionName, r.versionCode)
            } else {
                downloading = false
                busy.set(false)
            }
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    // ---------------- install tracking, status polling, timeouts ----------------

    private val watchdog = object : Runnable {
        override fun run() {
            if (phase == UpdaterLogic.PHASE_NONE) return
            val r = remote
            if (SystemClock.uptimeMillis() < deadlineAt) {
                main.postDelayed(this, UpdaterLogic.WATCHDOG_MS)
                return
            }
            // Timeout: never hang at "Installing..." or "Waiting for Install confirmation".
            if (isNewVersionInstalled()) {
                finishInstalled(r)
                return
            }
            val wasConfirm = phase == UpdaterLogic.PHASE_WAIT_CONFIRM
            val sawSuccess = statusSuccessSeen
            abandonSession()
            stopTracking()
            cancelInstallConfirm()
            downloading = false
            busy.set(false)
            val msg = when {
                wasConfirm -> "Install was not confirmed in time. Tap Retry to start the update again."
                sawSuccess -> "Android reported success, but the installed version did not change. Tap Retry to install again."
                else -> "Install did not finish in time. Tap Retry to start the update again."
            }
            val name = r?.versionName
            val code = r?.versionCode
            post { listener.onState(ERROR, msg, name, code) }
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (phase == UpdaterLogic.PHASE_NONE) return
            val r = remote
            if (isNewVersionInstalled()) {
                finishInstalled(r)
                return
            }
            if (phase == UpdaterLogic.PHASE_WAIT_CONFIRM) {
                val name = r?.versionName ?: ""
                val code = r?.versionCode
                val msg = UpdaterLogic.confirmMessage(name, foreground, notificationsEnabled())
                post { listener.onState(READY_TO_INSTALL, msg, r?.versionName, code) }
            } else if (phase == UpdaterLogic.PHASE_COMMIT) {
                // Show the real session status from PackageInstaller.
                val info = try {
                    if (sessionId >= 0) activity.packageManager.packageInstaller.getSessionInfo(sessionId) else null
                } catch (_: Throwable) {
                    null
                }
                val name = r?.versionName ?: ""
                val msg = when {
                    info != null -> "Installing version " + name + "... Android installer session " + sessionId + " is active."
                    statusSuccessSeen -> "Android finished installing version " + name + ". Checking the installed version..."
                    else -> "Install session " + sessionId + " ended. Waiting for Android to report the result..."
                }
                post { listener.onState(READY_TO_INSTALL, msg, r?.versionName, r?.versionCode) }
            }
            main.postDelayed(this, UpdaterLogic.POLL_MS)
        }
    }

    private fun startTracking() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(poller)
        main.postDelayed(watchdog, UpdaterLogic.WATCHDOG_MS)
        main.postDelayed(poller, UpdaterLogic.POLL_MS)
    }

    private fun stopTracking() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(poller)
        phase = UpdaterLogic.PHASE_NONE
        pendingConfirm = null
        statusSuccessSeen = false
    }

    private fun installedVersionCode(): Long {
        return try {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun isNewVersionInstalled(): Boolean =
        UpdaterLogic.installedIsNew(installedVersionCode(), currentCode, remote?.versionCode ?: 0L)

    private fun abandonSession() {
        val id = sessionId
        sessionId = -1
        if (id >= 0) {
            try { activity.packageManager.packageInstaller.abandonSession(id) } catch (_: Throwable) {}
        }
    }

    private fun finishInstalled(r: UpdaterLogic.RemoteInfo?) {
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
     * confirmation Intent. Only posted when the app is not foreground and notifications are
     * enabled; otherwise the app relies on onResume recovery and the Install button.
     */
    private fun showInstallConfirm(confirm: Intent, r: UpdaterLogic.RemoteInfo?) {
        if (!notificationsEnabled()) return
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
                .setTimeoutAfter(UpdaterLogic.CONFIRM_TIMEOUT_MS)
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
        } catch (t: Throwable) {
            Log.w("MirrorProUpdater", "Could not register install status receiver", t)
        }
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
