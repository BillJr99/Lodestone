// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import android.content.pm.PackageInstaller
import dev.lodestone.companion.data.TokenStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

interface UpdatePrefs {
    var dailyCheck: Boolean
    var lastCheckAt: Long
    var lastAttemptAt: Long
    var skippedVersion: String?
}

/**
 * Checks this repository's newest GitHub release for LodestoneCompanion-X.Y.Z.apk, compares versions, downloads the
 * APK into the app's cache, verifies it (size, SHA-256 against the release's SHA256SUMS, same package, higher
 * build, same signing certificates) and hands it to Android's installer. Nothing reaches the network unless the
 * daily switch is on and a day has passed, or the user asks.
 */
class Updater(
    private val repo: String,
    private val prefs: UpdatePrefs,
    private val tokens: TokenStore,
    private val http: UpdateHttp,
    private val platform: UpdatePlatform,
    private val scope: CoroutineScope,
    cacheDir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val dir = File(cacheDir, "updates")
    private val userAgent = "LodestoneCompanion/${platform.installedVersionName}"
    private val installed get() = platform.installedVersionName
    private val _ui = MutableStateFlow<UpdateUi>(idle())
    val ui: StateFlow<UpdateUi> = _ui

    @Volatile private var cancelled = false
    private var job: Job? = null

    /**
     * Runs [block] as the one job, after cancelling whatever ran before it.
     *
     * Sweep item 3: `job` was a single field overwritten by maybeCheckDaily, checkNow, update and continueInstall, so a
     * second check or download ran beside the first and both deleted and wrote the same folder. Only one runs now.
     */
    private fun guarded(block: suspend () -> Unit) {
        val old = job
        job = scope.launch {
            // cancel() alone does not wait, so the job being replaced could still be deleting or
            // writing the same folder while this one starts.
            old?.cancelAndJoin()
            block()
        }
    }
    private var offered: ReleaseInfo? = null
    private var pending: File? = null
    private var sums: Map<String, String>? = null

    init {
        UpdateEvents.listener = ::installResult
        scope.launch(io) { runCatching { dir.listFiles()?.forEach { it.delete() } } }
    }

    private fun idle(note: String? = null) = UpdateUi.Idle(installed, prefs.lastCheckAt.takeIf { it > 0 }, tokens.hasToken, note)

    /** On app start: checks when the switch is on, a day has passed and the network is not metered. */
    fun maybeCheckDaily() {
        if (_ui.value is UpdateUi.Checking || job?.isActive == true) return
        if (!UpdateSchedule.dailyDue(prefs.dailyCheck, platform.now(), prefs.lastCheckAt, prefs.lastAttemptAt) || platform.isMetered()) return
        guarded { check(manual = false) }
    }

    fun checkNow() { if (_ui.value !is UpdateUi.Checking) guarded { check(manual = true) } }

    suspend fun check(manual: Boolean) {
        val before = _ui.value
        if (manual) _ui.value = UpdateUi.Checking(installed)
        val now = platform.now()
        prefs.lastAttemptAt = now
        val token = tokens.get()
        try {
            val json = withContext(io) { http.getText(latestReleaseUrl(repo), userAgent, token, "application/vnd.github+json", 1024L * 1024) }
            prefs.lastCheckAt = now
            val read = parseRelease(json, repo)
            val d = decide(AppVersion.parse(installed), read, prefs.skippedVersion, manual)
            _ui.value = when (d) {
                is Decision.Offer -> { offered = d.release; UpdateUi.Available(installed, d.release.version.toString(), d.release.apk.size, d.release.notes) }
                is Decision.UpToDate -> UpdateUi.UpToDate(installed, now)
                is Decision.Quiet -> before.takeIf { !manual } ?: idle()
                is Decision.NoUpdate -> if (manual) idle("No update to install. ${d.reason}") else before
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            if (manual) _ui.value = if (e.code == 404 && token == null) UpdateUi.NeedsToken(installed, explainHttp(404, false)) else UpdateUi.Failed(installed, explainHttp(e.code, token != null))
        } catch (e: Exception) {
            if (manual) _ui.value = UpdateUi.Failed(installed, "Could not check for updates: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun notNow() { (_ui.value as? UpdateUi.Available)?.let { prefs.skippedVersion = it.version }; _ui.value = idle() }

    fun update() {
        val r = offered ?: return
        guarded { download(r) }
    }

    suspend fun download(r: ReleaseInfo) {
        cancelled = false
        val token = tokens.get()
        val file = File(dir, r.apk.name)
        val v = r.version.toString()
        _ui.value = UpdateUi.Downloading(installed, v, 0, r.apk.size)
        try {
            val actualSha = withContext(io) {
                dir.mkdirs(); dir.listFiles()?.forEach { it.delete() }
                sums = r.sums?.let { parseSha256Sums(http.getText(if (token != null) it.apiUrl else it.publicUrl, userAgent, token, "application/octet-stream", MAX_SUMS_BYTES)) }
                var shown = -1L
                http.download(if (token != null) r.apk.apiUrl else r.apk.publicUrl, userAgent, token, file, r.apk.size, { n ->
                    val step = n * 100 / r.apk.size
                    if (step != shown) { shown = step; _ui.value = UpdateUi.Downloading(installed, v, n, r.apk.size) }
                }, { cancelled })
                _ui.value = UpdateUi.Verifying(installed, v)
                sha256Of(file)
            }
            if (cancelled) { discard(file); _ui.value = idle(); return }
            pending = file
            val verdict = verifyDownload(r.apk.name, actualSha, sums, platform.readArchive(file), file.length(), r.apk.size, platform.packageName, platform.installedVersionCode, platform.installedSigners())
            if (verdict is Verdict.Refused) { discard(file); _ui.value = UpdateUi.Failed(installed, verdict.reason); return }
            if (!platform.canInstall()) { _ui.value = UpdateUi.NeedsPermission(installed, v); return }
            install(v)
        } catch (e: CancellationException) {
            discard(file); throw e
        } catch (e: HttpStatusException) {
            discard(file); _ui.value = UpdateUi.Failed(installed, explainHttp(e.code, token != null))
        } catch (e: Exception) {
            discard(file); _ui.value = if (cancelled) idle() else UpdateUi.Failed(installed, "The download failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun install(version: String) {
        val file = pending ?: return
        pending = null
        _ui.value = UpdateUi.Installing(installed, version)
        try { withContext(io) { platform.install(file) } }
        catch (e: CancellationException) { discard(file); throw e }
        catch (e: Exception) { discard(file); _ui.value = UpdateUi.Failed(installed, "Android's installer refused the update: ${e.message ?: e.javaClass.simpleName}") }
    }

    /** After the user allowed Install unknown apps and came back. */
    fun continueInstall() {
        val v = (_ui.value as? UpdateUi.NeedsPermission)?.version ?: return
        if (!platform.canInstall()) return
        guarded { install(v) }
    }

    fun openInstallSettings() {
        runCatching { platform.openInstallPermissionSettings() }
            .onFailure { _ui.value = UpdateUi.Failed(installed, "Could not open Android's settings. Allow Lodestone Companion under Install unknown apps, then try again.") }
    }

    fun cancel() { cancelled = true; job?.cancel(); pending?.let { discard(it) }; pending = null; _ui.value = idle() }

    fun dismiss() { _ui.value = idle() }

    private fun installResult(status: Int, message: String?) {
        if (status == PackageInstaller.STATUS_SUCCESS) return // the app is replaced and restarts
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) { _ui.value = idle("The installation was cancelled."); return }
        _ui.value = UpdateUi.Failed(installed, "Android's installer reported: ${message ?: "failure ($status)"}")
    }

    private fun discard(f: File) { runCatching { f.delete() } }

    /** Re-reads the token flag after Settings changed it. */
    fun tokenChanged() { if (_ui.value is UpdateUi.Idle || _ui.value is UpdateUi.NeedsToken) _ui.value = idle() }
}
