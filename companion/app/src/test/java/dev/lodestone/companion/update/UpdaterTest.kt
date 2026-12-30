// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import dev.lodestone.companion.data.MemoryTokenStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.security.MessageDigest

/** The updater with a fake network, a fake phone and a temporary folder: no network is ever used. */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {
    private val repo = "BillJr99/Lodestone"
    private val apkBytes = ByteArray(2000) { (it % 251).toByte() }
    private val apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }

    private class Call(val url: String, val token: String?)

    private inner class FakeHttp(var latest: Result<String>, var sums: String, var apk: ByteArray = apkBytes,
                                 var download: (File, () -> Boolean) -> Unit = { f, _ -> f.writeBytes(apk) }) : UpdateHttp {
        val calls = ArrayList<Call>()
        override fun getText(url: String, userAgent: String, token: String?, accept: String, maxBytes: Long): String {
            calls += Call(url, token)
            return if (url.endsWith("/releases/latest")) latest.getOrThrow() else sums
        }
        override fun download(url: String, userAgent: String, token: String?, dest: File, expectedSize: Long, progress: (Long) -> Unit, cancelled: () -> Boolean) {
            calls += Call(url, token)
            download(dest, cancelled)
            progress(apk.size.toLong())
        }
    }

    private class FakePlatform(var code: Long = 1, var version: String = "0.1.0", var archive: ArchiveFacts? = null, var allowed: Boolean = true,
                               var signers: Set<String> = setOf("aa")) : UpdatePlatform {
        override val packageName = "dev.lodestone.companion"
        override val installedVersionName get() = version
        override val installedVersionCode get() = code
        var installed = 0; var settingsOpened = 0; var metered = false; var clock = 1_000_000_000L
        override fun installedSigners() = signers
        override fun readArchive(file: File) = archive
        override fun isMetered() = metered
        override fun canInstall() = allowed
        override fun openInstallPermissionSettings() { settingsOpened++ }
        override fun install(file: File) { installed++; file.delete() }
        override fun now() = clock
    }

    private class FakePrefs : UpdatePrefs {
        override var dailyCheck = true; override var lastCheckAt = 0L; override var lastAttemptAt = 0L; override var skippedVersion: String? = null
    }

    private fun releaseJson(v: String = "0.2.0") = """{"tag_name":"v$v","draft":false,"prerelease":false,"body":"Fixes","assets":[
      {"id":11,"name":"LodestoneCompanion-$v.apk","size":${apkBytes.size},"url":"https://api.github.com/repos/$repo/releases/assets/11","browser_download_url":"https://github.com/$repo/releases/download/v$v/LodestoneCompanion-$v.apk"},
      {"id":12,"name":"SHA256SUMS","size":100,"url":"https://api.github.com/repos/$repo/releases/assets/12","browser_download_url":"https://github.com/$repo/releases/download/v$v/SHA256SUMS"}]}"""

    private fun TestScope.updater(http: FakeHttp, p: FakePlatform, prefs: FakePrefs = FakePrefs(), tokens: MemoryTokenStore = MemoryTokenStore("ghp_secret_token_value_123"), dir: File = createTempDir("upd")) =
        Updater(repo, prefs, tokens, http, p, backgroundScope, dir, UnconfinedTestDispatcher(testScheduler))

    private fun sums(v: String = "0.2.0", sha: String = apkSha) = "$sha  LodestoneCompanion-$v.apk\n"

    @Test fun anUpToDateAppSaysSo() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(Result.success(releaseJson("0.1.0")), ""), FakePlatform())
        u.check(manual = true)
        assertTrue(u.ui.value is UpdateUi.UpToDate)
    }

    @Test fun aNewerReleaseIsOffered() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(Result.success(releaseJson()), sums()), FakePlatform())
        u.check(manual = true)
        val a = u.ui.value as UpdateUi.Available
        assertEquals("0.2.0", a.version); assertEquals(apkBytes.size.toLong(), a.sizeBytes); assertEquals("Fixes", a.notes)
    }

    @Test fun withNoTokenA404ExplainsThatTheRepositoryIsPrivate() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.failure(HttpStatusException(404)), "")
        val u = updater(http, FakePlatform(), tokens = MemoryTokenStore())
        u.check(manual = true)
        val n = u.ui.value as UpdateUi.NeedsToken
        assertTrue(n.message.contains("private")); assertNull(http.calls.single().token)
    }

    @Test fun aRefusedTokenIsExplained() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(Result.failure(HttpStatusException(401)), ""), FakePlatform())
        u.check(manual = true)
        assertTrue((u.ui.value as UpdateUi.Failed).message.contains("access token"))
    }

    @Test fun aQuietDailyCheckHidesFailures() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(Result.failure(IOException("offline")), ""), FakePlatform())
        val before = u.ui.value
        u.check(manual = false)
        assertEquals(before, u.ui.value)
    }

    @Test fun dailyCheckHonoursTheSwitchTheScheduleAndMeteredNetworks() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakePrefs(); val p = FakePlatform(); val http = FakeHttp(Result.success(releaseJson()), sums())
        val u = updater(http, p, prefs)
        prefs.dailyCheck = false; u.maybeCheckDaily(); assertEquals(0, http.calls.size)
        prefs.dailyCheck = true; p.metered = true; u.maybeCheckDaily(); assertEquals(0, http.calls.size)
        p.metered = false; u.maybeCheckDaily(); assertTrue(http.calls.isNotEmpty()); assertTrue(u.ui.value is UpdateUi.Available)
        val n = http.calls.size; u.maybeCheckDaily(); assertEquals(n, http.calls.size)   // checked a moment ago
    }

    @Test fun notNowKeepsTheDailyCheckQuietForThatVersion() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakePrefs(); val u = updater(FakeHttp(Result.success(releaseJson()), sums()), FakePlatform(), prefs)
        u.check(manual = false); u.notNow()
        assertEquals("0.2.0", prefs.skippedVersion); assertTrue(u.ui.value is UpdateUi.Idle)
        u.check(manual = false); assertTrue(u.ui.value is UpdateUi.Idle)
        u.check(manual = true); assertTrue(u.ui.value is UpdateUi.Available)
    }

    @Test fun aGoodDownloadIsVerifiedAndHandedToTheInstaller() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p)
        u.check(manual = true); u.update()
        assertEquals(1, p.installed); assertTrue(u.ui.value is UpdateUi.Installing)
        // With a token, assets are fetched through the API address, and the token goes only there.
        val asset = http.calls.filter { !it.url.endsWith("/latest") }
        assertTrue(asset.all { it.url.startsWith("https://api.github.com/") && it.token != null })
    }

    @Test fun withoutATokenThePublicAddressesAreUsedAndNoTokenIsSent() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p, tokens = MemoryTokenStore())
        u.check(manual = true); u.update()
        val asset = http.calls.filter { !it.url.endsWith("/latest") }
        assertTrue(asset.all { it.url.startsWith("https://github.com/$repo/releases/download/") && it.token == null })
        assertEquals(1, p.installed)
    }

    @Test fun theTokenIsNeverSentToAnythingButTheApi() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p); u.check(manual = true); u.update()
        // The real client withholds the token from any address tokenAllowedFor refuses; every call the updater makes with one is an API address.
        assertTrue(http.calls.filter { it.token != null }.all { tokenAllowedFor(it.url) })
    }

    @Test fun aWrongChecksumIsRefusedAndNothingIsInstalled() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums(sha = "0".repeat(64))); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p); u.check(manual = true); u.update()
        assertEquals(0, p.installed); assertTrue((u.ui.value as UpdateUi.Failed).message.contains("SHA-256"))
    }

    @Test fun aDifferentSigningKeyIsRefused() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("bb")))
        val u = updater(http, p); u.check(manual = true); u.update()
        assertEquals(0, p.installed); assertTrue((u.ui.value as UpdateUi.Failed).message.contains("signed"))
    }

    @Test fun anOlderOrSameBuildIsRefused() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(code = 2, archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p); u.check(manual = true); u.update()
        assertEquals(0, p.installed); assertTrue((u.ui.value as UpdateUi.Failed).message.contains("not newer"))
    }

    @Test fun withoutInstallPermissionItWaitsThenContinues() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(Result.success(releaseJson()), sums()); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")), allowed = false)
        val u = updater(http, p); u.check(manual = true); u.update()
        assertTrue(u.ui.value is UpdateUi.NeedsPermission); assertEquals(0, p.installed)
        u.openInstallSettings(); assertEquals(1, p.settingsOpened)
        p.allowed = true; u.continueInstall()
        assertEquals(1, p.installed)
    }

    @Test fun downloadedFilesAreCleanedUp() = runTest(UnconfinedTestDispatcher()) {
        val dir = createTempDir("upd")
        val http = FakeHttp(Result.success(releaseJson()), sums(sha = "1".repeat(64))); val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        val u = updater(http, p, dir = dir); u.check(manual = true); u.update()
        assertTrue(File(dir, "updates").listFiles().orEmpty().isEmpty())
    }

    /** M1: the daily check does not start a second check while one is running. */
    @Test fun theDailyCheckDoesNotStartASecondCheckWhileOneRuns() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "sweep1c-daily") }
        try {
            val http = FakeHttp(Result.success(releaseJson()), sums()) { _, _ -> entered.countDown(); release.await() }
            val p = FakePlatform()
            val u = Updater(repo, FakePrefs(), MemoryTokenStore("ghp_secret_token_value_123"), http, p, backgroundScope,
                            createTempDir("upd"), io.asCoroutineDispatcher())
            u.check(manual = true)
            repeat(200) { runCurrent() }
            val started = CompletableFuture.supplyAsync { entered.await(20, TimeUnit.SECONDS) }
            assertTrue("the manual check never started", started.get())
            val n = http.calls.size
            u.maybeCheckDaily()
            assertEquals("the daily check started a second check", n, http.calls.size)
        } finally {
            release.countDown()
            io.shutdown()
        }
    }

    /** M2: a replaced job is joined, so it cannot still write the folder the new job uses. */
    @Test fun aReplacedJobIsJoinedBeforeTheNewOneStarts() = runTest {
        val firstDone = CountDownLatch(1)
        val release = CountDownLatch(1)
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "sweep1c-join") }
        try {
            val http = FakeHttp(Result.success(releaseJson()), sums()) { _, _ -> release.await(); firstDone.countDown() }
            val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
            val u = Updater(repo, FakePrefs(), MemoryTokenStore("ghp_secret_token_value_123"), http, p, backgroundScope,
                            createTempDir("upd"), io.asCoroutineDispatcher())
            u.check(manual = true)
            u.update()
            repeat(200) { runCurrent() }
            u.update()
            assertTrue("the replaced job was joined", firstDone.await(20, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            io.shutdown()
        }
    }

    /**
     * Sweep item 3: `job` was one field, so a second download ran beside the first and both deleted and wrote the
     * same file. A second [Updater.update] now cancels the first, so only one download body runs at a time.
     */
    @Test fun aSecondDownloadReplacesTheFirst() = runTest {
        val dir = createTempDir("upd")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = FakeHttp(Result.success(releaseJson()), sums(), download = { _, _ -> entered.countDown(); release.await() })
        val p = FakePlatform(archive = ArchiveFacts("dev.lodestone.companion", 2, setOf("aa")))
        // A real thread for the download body: it parks inside the body, the way a slow download does.
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "sweep1c-download") }
        try {
            val u = Updater(repo, FakePrefs(), MemoryTokenStore("ghp_secret_token_value_123"), http, p, backgroundScope, dir, io.asCoroutineDispatcher())
            u.check(manual = true)
            u.update()
            // The job's body parks inside the download on its own thread, so advanceUntilIdle would wait for it.
            // Give the scheduler the turns it needs, then wait off it for the download to enter.
            repeat(200) { runCurrent() }
            val started = CompletableFuture.supplyAsync { entered.await(20, TimeUnit.SECONDS) }
            assertTrue("the first download never started", started.get())
            val first = Updater::class.java.getDeclaredField("job").apply { isAccessible = true }.get(u) as Job
            assertTrue("the first download is running", first.isActive)
            u.update()
            assertFalse("the first download was not cancelled by the second", first.isActive)
            assertEquals("nothing was installed from the cancelled download", 0, p.installed)
        } finally {
            release.countDown()
            io.shutdown()
        }
    }
}
