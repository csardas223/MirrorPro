package com.mirrorpro.app

import android.app.Activity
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
 * Nothing is reported as "up to date" unless a valid version.json was read and its versionCode
 * is not newer than ours.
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

        const val BASE_URL = "https://csardas223.github.io/MirrorPro/"
        private const val ACTION_INSTALL_STATUS = "com.mirrorpro.app.INSTALL_STATUS"
        private const val MAX_APK_BYTES = 200L * 1024 * 1024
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
        if (needPermission && canInstall()) {
            needPermission = false
            val r = remote ?: return
            if (r.versionCode > currentCode) startUpdate()
        }
    }

    fun destroy() {
        receiving.set(false)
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
                downloading = false
                busy.set(false)
                post { listener.onState(ERROR, "Update failed: " + (e.message ?: "error") + ". Try again.", dName, dCode) }
            }
        }
    }

    /** Hand the downloaded APK to PackageInstaller and commit the install. */
    private fun installFile(file: File, len: Long, r: Remote) {
        val pi = activity.packageManager.packageInstaller
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setSize(len) }
            sessionId = pi.createSession(params)
            session = pi.openSession(sessionId)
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
            post { listener.onState(READY_TO_INSTALL, "Download complete. Installing version " + r.versionName + "...", r.versionName, r.versionCode) }
            session.commit(pending.intentSender)
        } catch (e: Throwable) {
            try { session?.abandon() } catch (_: Throwable) {}
            if (sessionId >= 0) try { pi.abandonSession(sessionId) } catch (_: Throwable) {}
            downloading = false
            busy.set(false)
            post { listener.onState(ERROR, "Install could not start: " + (e.message ?: "error") + ". Try again.", r.versionName, r.versionCode) }
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val r = remote
            downloading = false
            busy.set(false)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    post {
                        listener.onState(
                            READY_TO_INSTALL,
                            "Install screen is open. Tap Install to finish. Mirror Pro closes while it updates; open it again and start mirroring after.",
                            r?.versionName, r?.versionCode
                        )
                    }
                    if (confirm != null) {
                        try {
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            activity.startActivity(confirm)
                        } catch (_: Throwable) {}
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    post {
                        listener.onState(INSTALLED, "Update installed. Open Mirror Pro again to use the new version.", r?.versionName, r?.versionCode)
                    }
                }
                else -> {
                    val extra = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    val msg = when (status) {
                        PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled. Tap Update to try again."
                        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the install. Allow installs from Mirror Pro, then tap Update again."
                        PackageInstaller.STATUS_FAILURE_CONFLICT -> "The install clashed with an existing app. Tap Update to try again."
                        PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free space to install the update."
                        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update cannot be installed on this phone."
                        PackageInstaller.STATUS_FAILURE_INVALID -> "The downloaded file was not a valid update. Tap Update to try again."
                        else -> "Install failed" + (if (!extra.isNullOrBlank()) " (" + extra + ")" else "") + ". Tap Update to try again."
                    }
                    post {
                        val st = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) AVAILABLE else ERROR
                        listener.onState(st, msg, r?.versionName, r?.versionCode)
                    }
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
