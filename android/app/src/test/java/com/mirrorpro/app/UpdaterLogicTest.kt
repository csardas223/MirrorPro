package com.mirrorpro.app

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdaterLogicTest {
    private val shaAbc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val workerUrl = "https://mirrorpro-gate.mirrorpro-nathan.workers.dev/MirrorPro.apk"
    private val goodSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private fun validate(
        code: Long = 14L,
        name: String = "1.0.13",
        apk: String = "MirrorPro.apk",
        url: String = workerUrl,
        sha: String = goodSha,
    ) = UpdaterLogic.validateVersion(code, name, apk, url, sha)

    private fun assertBad(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected rejection")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun validatesVersionFieldsAndNormalizesSha() {
        val r = validate(sha = goodSha.uppercase())
        assertEquals("1.0.13", r.versionName)
        assertEquals(14L, r.versionCode)
        assertEquals("MirrorPro.apk", r.apk)
        assertEquals(workerUrl, r.url)
        assertEquals(goodSha, r.sha256)
        assertEquals("1.0.13", validate(name = "  1.0.13  ").versionName)
    }

    @Test
    fun rejectsBadVersionFields() {
        assertBad { validate(code = 0L) }
        assertBad { validate(code = -1L) }
        assertBad { validate(name = "") }
        assertBad { validate(name = "   ") }
        assertBad { validate(sha = "") }
        assertBad { validate(sha = "abc") }
        assertBad { validate(sha = "z".repeat(64)) }
        assertBad { validate(sha = "a".repeat(63)) }
        assertBad { validate(sha = "a".repeat(65)) }
        assertBad { validate(url = "http://mirrorpro-gate.mirrorpro-nathan.workers.dev/MirrorPro.apk") }
        assertBad { validate(url = "https://evil.example/MirrorPro.apk") }
    }

    @Test
    fun sanitizesApkNameAndDerivesUrlWhenMissing() {
        val r = validate(apk = "../../evil name.apk", url = "")
        assertFalse(r.apk.contains("/"))
        assertFalse(r.apk.contains(" "))
        assertTrue(r.apk.endsWith(".apk"))
        assertEquals(UpdaterLogic.BASE_URL + r.apk, r.url)
        // A name that is not an .apk falls back to the safe default.
        assertEquals("MirrorPro.apk", validate(apk = "evil.exe", url = "").apk)
        assertEquals("MirrorPro.apk", validate(apk = "../../..", url = "").apk)
        assertEquals("MirrorPro.apk", validate(apk = ".hidden.apk", url = "").apk)
    }

    @Test
    fun updateUrlMustBeHttpsOnAllowedWorkerHostWithApkPath() {
        assertEquals(workerUrl, UpdaterLogic.validateUrl(workerUrl))
        for (bad in listOf(
            "http://mirrorpro-gate.mirrorpro-nathan.workers.dev/MirrorPro.apk",
            "https://csardas223.github.io/MirrorPro/MirrorPro.apk",
            "https://mirrorpro-gate.mirrorpro-nathan.workers.dev.evil.example/MirrorPro.apk",
            "https://user@mirrorpro-gate.mirrorpro-nathan.workers.dev/MirrorPro.apk",
            "https://mirrorpro-gate.mirrorpro-nathan.workers.dev/",
            "https://mirrorpro-gate.mirrorpro-nathan.workers.dev/index.html",
            "not a url",
        )) {
            assertBad { UpdaterLogic.validateUrl(bad) }
        }
        assertBad { validate(url = "http://mirrorpro-gate.mirrorpro-nathan.workers.dev/MirrorPro.apk") }
        assertBad { validate(url = "https://evil.example/MirrorPro.apk") }
        assertNotNull(validate(url = workerUrl))
    }

    @Test
    fun sha256MatchesKnownVectorForBytesStreamAndFile() {
        val bytes = "abc".toByteArray(Charsets.UTF_8)
        assertEquals(shaAbc, UpdaterLogic.sha256Hex(bytes))
        assertEquals(shaAbc, UpdaterLogic.sha256Hex(bytes.inputStream()))
        val tmp = File.createTempFile("updater-test-", ".bin")
        try {
            tmp.writeBytes(bytes)
            assertEquals(shaAbc, UpdaterLogic.sha256Hex(tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun apkHeaderCheckRequiresZipMagic() {
        assertTrue(UpdaterLogic.looksLikeApk(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertTrue(UpdaterLogic.looksLikeApk(byteArrayOf(0x50, 0x4B)))
        assertFalse(UpdaterLogic.looksLikeApk(byteArrayOf(0x50)))
        assertFalse(UpdaterLogic.looksLikeApk(byteArrayOf(0x3C, 0x68))) // "<h" HTML
        assertFalse(UpdaterLogic.looksLikeApk(byteArrayOf(0x4B, 0x50)))
        assertFalse(UpdaterLogic.looksLikeApk(ByteArray(0)))
    }

    @Test
    fun installedVersionMustIncreaseAndReachOfferedVersion() {
        assertTrue(UpdaterLogic.installedIsNew(14, 13, 14))
        assertTrue(UpdaterLogic.installedIsNew(15, 13, 14))
        assertFalse(UpdaterLogic.installedIsNew(13, 13, 14))
        assertFalse(UpdaterLogic.installedIsNew(12, 13, 14))
        assertFalse(UpdaterLogic.installedIsNew(14, 13, 15))
        assertFalse(UpdaterLogic.installedIsNew(0, 13, 14))
    }

    @Test
    fun statusTransitionsIgnoreStaleCallbacksAndClassifyResults() {
        assertEquals(UpdaterLogic.StatusAction.IGNORE, UpdaterLogic.statusAction(PackageInstaller.STATUS_PENDING_USER_ACTION, UpdaterLogic.PHASE_NONE))
        assertEquals(UpdaterLogic.StatusAction.CONFIRM, UpdaterLogic.statusAction(PackageInstaller.STATUS_PENDING_USER_ACTION, UpdaterLogic.PHASE_COMMIT))
        assertEquals(UpdaterLogic.StatusAction.CONFIRM, UpdaterLogic.statusAction(PackageInstaller.STATUS_PENDING_USER_ACTION, UpdaterLogic.PHASE_WAIT_CONFIRM))
        assertEquals(UpdaterLogic.StatusAction.IGNORE, UpdaterLogic.statusAction(PackageInstaller.STATUS_SUCCESS, UpdaterLogic.PHASE_NONE))
        assertEquals(UpdaterLogic.StatusAction.SUCCESS, UpdaterLogic.statusAction(PackageInstaller.STATUS_SUCCESS, UpdaterLogic.PHASE_COMMIT))
        assertEquals(UpdaterLogic.StatusAction.FAILURE, UpdaterLogic.statusAction(PackageInstaller.STATUS_FAILURE, UpdaterLogic.PHASE_COMMIT))
        assertEquals(UpdaterLogic.StatusAction.FAILURE, UpdaterLogic.statusAction(PackageInstaller.STATUS_FAILURE_ABORTED, UpdaterLogic.PHASE_NONE))
    }

    @Test
    fun installErrorMessagesMapEachStatus() {
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_ABORTED, null).contains("cancelled"))
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_BLOCKED, null).contains("blocked"))
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_CONFLICT, null).contains("clashed"))
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_STORAGE, null).contains("free space"))
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, null).contains("cannot be installed"))
        assertTrue(UpdaterLogic.installErrorMessage(PackageInstaller.STATUS_FAILURE_INVALID, null).contains("not a valid update"))
        val generic = UpdaterLogic.installErrorMessage(999, "boom")
        assertTrue(generic.contains("boom"))
        assertTrue(generic.contains("Retry"))
        assertFalse(UpdaterLogic.installErrorMessage(999, null).contains("()"))
    }

    @Test
    fun timeoutsAreSensibleAndDeadlineCheckWorks() {
        assertTrue(UpdaterLogic.CONFIRM_TIMEOUT_MS >= 5 * 60 * 1000L)
        assertTrue(UpdaterLogic.CONFIRM_TIMEOUT_MS <= 15 * 60 * 1000L)
        assertTrue(UpdaterLogic.INSTALL_TIMEOUT_MS >= 60_000L)
        assertTrue(UpdaterLogic.DOWNLOAD_TIMEOUT_MS >= 60_000L)
        assertTrue(UpdaterLogic.POLL_MS >= 250L && UpdaterLogic.POLL_MS <= 2000L)
        assertFalse(UpdaterLogic.downloadExpired(1000L, 2000L))
        assertFalse(UpdaterLogic.downloadExpired(2000L, 2000L))
        assertTrue(UpdaterLogic.downloadExpired(2001L, 2000L))
    }

    @Test
    fun freeSpaceCheckKeepsMargin() {
        assertTrue(UpdaterLogic.hasSpace(20L * 1024 * 1024, 10L * 1024 * 1024))
        assertFalse(UpdaterLogic.hasSpace(17L * 1024 * 1024, 10L * 1024 * 1024))
        assertTrue(UpdaterLogic.hasSpace(32L * 1024 * 1024, -1L))
        assertFalse(UpdaterLogic.hasSpace(31L * 1024 * 1024, -1L))
    }

    @Test
    fun confirmMessageExplainsRecoveryWhenNotificationsAreOff() {
        val fg = UpdaterLogic.confirmMessage("1.0.13", foreground = true, notificationsEnabled = false)
        assertTrue(fg.contains("Tap Install"))
        val bgOn = UpdaterLogic.confirmMessage("1.0.13", foreground = false, notificationsEnabled = true)
        assertTrue(bgOn.contains("Tap Install") || bgOn.contains("notification"))
        val bgOff = UpdaterLogic.confirmMessage("1.0.13", foreground = false, notificationsEnabled = false)
        assertTrue(bgOff.contains("Notifications are off"))
        assertTrue(bgOff.contains("tap Install"))
    }

    @Test
    fun destroyedUpdaterCannotDownloadOrCommit() {
        assertTrue(UpdaterLogic.mayDownload(false))
        assertFalse(UpdaterLogic.mayDownload(true))
        assertTrue(UpdaterLogic.canCommit(false))
        assertFalse(UpdaterLogic.canCommit(true))
    }

    private fun repoFile(rel: String): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, rel)
            if (f.exists()) return f
            d = d.parentFile
        }
        throw AssertionError("repo file not found: $rel")
    }

    private fun jsonString(text: String, key: String): String {
        val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]*)\"").find(text)
        return m?.groupValues?.get(1) ?: ""
    }

    private fun jsonLong(text: String, key: String): Long {
        val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(\\d+)").find(text)
        return m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    @Test
    fun hostedVersionJsonMatchesApkAndWorkflowPublishesSha256() {
        val versionText = repoFile("docs/version.json").readText()
        val apkFile = repoFile("docs/MirrorPro.apk")
        val code = jsonLong(versionText, "versionCode")
        val name = jsonString(versionText, "versionName")
        val apk = jsonString(versionText, "apk")
        val url = jsonString(versionText, "url")
        val sha = jsonString(versionText, "sha256")
        val r = UpdaterLogic.validateVersion(code, name, apk, url, sha)
        assertEquals("1.0.12", r.versionName)
        assertEquals(13L, r.versionCode)
        assertEquals(workerUrl, r.url)
        assertEquals(UpdaterLogic.sha256Hex(apkFile), r.sha256)

        val workflow = repoFile(".github/workflows/android.yml").readText()
        assertTrue(workflow.contains("hashlib.sha256"))
        assertTrue(workflow.contains("\"sha256\": sha"))
        assertTrue(workflow.contains("testReleaseUnitTest"))
        assertTrue(workflow.contains("assembleRelease"))
        assertTrue(workflow.contains("node --test web/tests/"))
        assertTrue(workflow.contains("KEYSTORE_BASE64"))
        assertTrue(workflow.contains("github.ref == 'refs/heads/main'"))
        assertTrue(workflow.contains("git reset --hard origin/main"))
        assertFalse(workflow.contains("81718271"))

        val strings = repoFile("android/app/src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"web_url\">mirrorpro-gate.mirrorpro-nathan.workers.dev</string>"))
        assertFalse(strings.contains("github.io"))
    }

    @Test
    fun readmeDoesNotPublishSecrets() {
        val readme = repoFile("README.md").readText()
        assertFalse(readme.contains("81718271"))
        assertFalse(readme.contains("mirrorpro.keystore"))
        assertTrue(readme.contains("KEYSTORE_BASE64"))
        assertTrue(readme.contains("sha256"))
    }

    @Test
    fun versionJsonBadValuesAreRejectedIndividually() {
        assertBad { validate(code = 0L, name = "1.0.13", apk = "MirrorPro.apk", url = "", sha = goodSha) }
        assertBad { validate(code = 14L, name = "", apk = "MirrorPro.apk", url = "", sha = goodSha) }
        assertBad { validate(code = 14L, name = "1.0.13", apk = "MirrorPro.apk", url = "", sha = "bad") }
    }
}
