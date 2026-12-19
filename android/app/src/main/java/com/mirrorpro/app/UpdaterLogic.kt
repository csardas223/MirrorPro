package com.mirrorpro.app

import android.content.pm.PackageInstaller
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure, Android-free helpers for the in-app updater: version.json validation (including the
 * APK sha256 and HTTPS URL allowlist), hashing, APK header checks, timeout constants and
 * install status classification. Keeping these here lets JVM unit tests cover them.
 */
object UpdaterLogic {
    const val BASE_URL = "https://mirrorpro-gate.mirrorpro-nathan.workers.dev/"
    const val ALLOWED_HOST = "mirrorpro-gate.mirrorpro-nathan.workers.dev"
    const val PACKAGE_NAME = "com.mirrorpro.app"
    const val MAX_APK_BYTES = 200L * 1024 * 1024
    const val MIN_FREE_MARGIN = 8L * 1024 * 1024
    const val UNKNOWN_TOTAL_FREE_NEED = 32L * 1024 * 1024
    const val CONFIRM_TIMEOUT_MS = 10L * 60 * 1000
    const val INSTALL_TIMEOUT_MS = 120_000L
    const val DOWNLOAD_TIMEOUT_MS = 5L * 60 * 1000
    const val POLL_MS = 750L
    const val WATCHDOG_MS = 500L
    const val NOTIF_INSTALL_CONFIRM = 3

    const val PHASE_NONE = 0
    const val PHASE_WAIT_CONFIRM = 1
    const val PHASE_COMMIT = 2

    const val SIGNATURE_MISMATCH_MESSAGE =
        "This update is signed with a different key than the installed Mirror Pro. " +
            "Uninstall Mirror Pro, then install the new APK from the website."

    data class RemoteInfo(
        val versionName: String,
        val versionCode: Long,
        val apk: String,
        val url: String,
        val sha256: String,
    )

    enum class StatusAction { IGNORE, CONFIRM, SUCCESS, FAILURE }

    private val SHA256_RE = Regex("^[0-9a-f]{64}$")

    /** Validate version.json fields (JSON parsing stays in Updater). Throws IllegalArgumentException. */
    fun validateVersion(
        rawCode: Long,
        rawName: String,
        rawApk: String,
        rawUrl: String,
        rawSha256: String,
        baseUrl: String = BASE_URL,
        allowedHost: String = ALLOWED_HOST,
    ): RemoteInfo {
        val name = rawName.trim()
        if (rawCode <= 0L || name.isEmpty()) throw IllegalArgumentException("bad version file")
        var apk = rawApk.replace(Regex("[^A-Za-z0-9._-]"), "")
        if (apk.isEmpty() || apk.startsWith(".") || !apk.endsWith(".apk")) apk = "MirrorPro.apk"
        val sha = rawSha256.trim().lowercase(Locale.US)
        if (!SHA256_RE.matches(sha)) throw IllegalArgumentException("bad version file (missing sha256)")
        val rawUrl = rawUrl.trim()
        val url = if (rawUrl.isEmpty()) {
            validateUrl(baseUrl + apk, allowedHost)
        } else {
            validateUrl(rawUrl, allowedHost)
        }
        return RemoteInfo(name, rawCode, apk, url, sha)
    }

    /** Only HTTPS URLs on the allowed Worker host with an .apk path are accepted. */
    fun validateUrl(raw: String, allowedHost: String = ALLOWED_HOST): String {
        val uri = try {
            URI(raw)
        } catch (_: Throwable) {
            throw IllegalArgumentException("bad update url")
        }
        if (!"https".equals(uri.scheme, true)) throw IllegalArgumentException("bad update url")
        if (uri.userInfo != null) throw IllegalArgumentException("bad update url")
        val host = uri.host?.lowercase(Locale.US) ?: throw IllegalArgumentException("bad update url")
        if (host != allowedHost.lowercase(Locale.US)) throw IllegalArgumentException("bad update url")
        val path = uri.path ?: ""
        if (!path.lowercase(Locale.US).endsWith(".apk")) throw IllegalArgumentException("bad update url")
        return uri.toString()
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return hex(md.digest(bytes))
    }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) md.update(buf, 0, n)
        }
        return hex(md.digest())
    }

    fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it) }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    fun looksLikeApk(header: ByteArray): Boolean {
        return header.size >= 2 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
    }

    /** True only when the newly installed version is higher than before and at least the offered version. */
    fun installedIsNew(installed: Long, current: Long, remote: Long): Boolean {
        return installed > current && installed >= remote
    }

    fun statusAction(status: Int, phase: Int): StatusAction = when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION ->
            if (phase == PHASE_NONE) StatusAction.IGNORE else StatusAction.CONFIRM
        PackageInstaller.STATUS_SUCCESS ->
            if (phase == PHASE_NONE) StatusAction.IGNORE else StatusAction.SUCCESS
        else -> StatusAction.FAILURE
    }

    fun installErrorMessage(status: Int, extra: String?): String = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled. Tap Retry to try again."
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the install. Allow installs from Mirror Pro, then tap Retry."
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "The install clashed with an existing app. Tap Retry to try again."
        PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free space to install the update."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update cannot be installed on this phone."
        PackageInstaller.STATUS_FAILURE_INVALID -> "The downloaded file was not a valid update. Tap Retry to try again."
        else -> "Install failed" + (if (!extra.isNullOrBlank()) " (" + extra + ")" else "") + ". Tap Retry to try again."
    }

    fun hasSpace(usable: Long, total: Long): Boolean {
        val need = if (total > 0L) total + MIN_FREE_MARGIN else UNKNOWN_TOTAL_FREE_NEED
        return usable >= need
    }

    fun downloadExpired(now: Long, deadlineAt: Long): Boolean = now > deadlineAt

    /** A destroyed updater (abandoned session) must never commit or keep downloading. */
    fun mayDownload(cancelled: Boolean): Boolean = !cancelled

    fun canCommit(cancelled: Boolean): Boolean = !cancelled

    fun confirmMessage(versionName: String, foreground: Boolean, notificationsEnabled: Boolean): String {
        return if (foreground || notificationsEnabled) {
            "Waiting for Install confirmation for version $versionName. Tap Install or open the install screen."
        } else {
            "Waiting for Install confirmation for version $versionName. Notifications are off: return to Mirror Pro and tap Install."
        }
    }
}
