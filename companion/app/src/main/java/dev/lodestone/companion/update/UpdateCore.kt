// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import org.json.JSONObject

/*
 * The in-app update rules, as plain functions so the unit tests can check them with no network and no phone:
 * comparing versions, reading GitHub's release JSON, reading SHA256SUMS, explaining a refusal, deciding whether to
 * offer a release, and the checks a downloaded APK must pass before Android's installer sees it. Modelled on the
 * updater of the author's other Android app, with one addition: the SHA-256 of the APK must match the release's
 * SHA256SUMS, because the repository is private and downloads go through the API with a token.
 */

const val APK_PREFIX = "LodestoneCompanion-"
const val SUMS_NAME = "SHA256SUMS"

/** The app's own host for API calls; the token goes only here. */
const val API_HOST = "api.github.com"

/** An APK is a few MB; anything far bigger is refused before it is downloaded. */
const val MAX_APK_BYTES = 200L * 1024 * 1024
const val MAX_SUMS_BYTES = 256L * 1024

fun latestReleaseUrl(repo: String) = "https://$API_HOST/repos/$repo/releases/latest"

/** The one place the access token may be sent: HTTPS to api.github.com. Never a redirect target, never any other host. */
fun tokenAllowedFor(url: String): Boolean = url.startsWith("https://$API_HOST/")

/** A version like 1.4.2. A leading v is accepted (tags are v1.4.2). */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int {
        compareValues(major, other.major).let { if (it != 0) return it }
        compareValues(minor, other.minor).let { if (it != 0) return it }
        return compareValues(patch, other.patch)
    }

    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val pattern = Regex("""^v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})$""")
        fun parse(text: String?): AppVersion? {
            val m = pattern.matchEntire(text?.trim() ?: return null) ?: return null
            val (a, b, c) = m.destructured
            return AppVersion(a.toInt(), b.toInt(), c.toInt())
        }
    }
}

/** A release asset: its name, GitHub's id, the API URL (works with a token) and the public URL. */
data class Asset(val name: String, val id: Long, val apiUrl: String, val publicUrl: String, val size: Long)

data class ReleaseInfo(val version: AppVersion, val tag: String, val apk: Asset, val sums: Asset?, val notes: String)

sealed interface ReleaseRead {
    data class Found(val release: ReleaseInfo) : ReleaseRead
    data class Skipped(val reason: String) : ReleaseRead
}

/** Reads GitHub's release JSON. A draft, a prerelease, a tag that is not a version or a release with no APK offers nothing. */
fun parseRelease(json: String, repo: String): ReleaseRead {
    val o = JSONObject(json)
    if (o.optBoolean("draft", false)) return ReleaseRead.Skipped("The newest release is a draft.")
    if (o.optBoolean("prerelease", false)) return ReleaseRead.Skipped("The newest release is a prerelease.")
    val tag = o.optString("tag_name", "")
    val version = AppVersion.parse(tag) ?: return ReleaseRead.Skipped("The newest release ($tag) has no version number.")
    val apkName = "$APK_PREFIX$version.apk"
    val assets = o.optJSONArray("assets") ?: return ReleaseRead.Skipped("Release $version has no files yet.")
    var apk: Asset? = null
    var sums: Asset? = null
    for (i in 0 until assets.length()) {
        val a = assets.optJSONObject(i) ?: continue
        val name = a.optString("name")
        if (name != apkName && name != SUMS_NAME) continue
        val asset = Asset(name, a.optLong("id"), a.optString("url"), a.optString("browser_download_url"), a.optLong("size"))
        val apiOk = asset.apiUrl.startsWith("https://$API_HOST/repos/$repo/releases/assets/")
        val publicOk = asset.publicUrl.startsWith("https://github.com/$repo/releases/download/") && asset.publicUrl.endsWith("/$name")
        if (!apiOk || !publicOk) return ReleaseRead.Skipped("Release $version's $name is not on this repository's release page.")
        if (name == apkName) apk = asset else sums = asset
    }
    apk ?: return ReleaseRead.Skipped("Release $version has no $apkName.")
    if (apk.size <= 0 || apk.size > MAX_APK_BYTES) return ReleaseRead.Skipped("Release $version's APK has an unexpected size.")
    return ReleaseRead.Found(ReleaseInfo(version, tag, apk, sums, o.optString("body", "")))
}

/** SHA256SUMS lines: 64 hex digits, then a space and the file name (a leading * marks binary mode). Name to lowercase hash. */
fun parseSha256Sums(text: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val line = Regex("""^([0-9a-fA-F]{64}) [ *](.+)$""")
    for (l in text.lineSequence()) {
        val m = line.matchEntire(l.trimEnd('\r')) ?: continue
        out[m.groupValues[2].trim().removePrefix("./")] = m.groupValues[1].lowercase()
    }
    return out
}

/** What a failed request means for the user. 404 on a private repository looks the same as "no such release". */
fun explainHttp(code: Int, hasToken: Boolean): String = when {
    code == 401 -> "GitHub refused the access token (it may be wrong or expired). Enter a new one in Settings, or clear it."
    code == 403 -> "GitHub refused the request (rate limit, or the token lacks read access to the repository's releases)."
    code == 404 && !hasToken ->
        "The release page was not found. This repository is private, so updates need a read-only GitHub access token (Settings), or a public release."
    code == 404 -> "The release page was not found. Check that the token can read this repository's releases."
    code in 500..599 -> "GitHub had a problem (HTTP $code). Try again later."
    else -> "GitHub answered HTTP $code."
}

sealed interface Decision {
    data object UpToDate : Decision
    data class Offer(val release: ReleaseInfo) : Decision
    /** A newer release exists but the daily check stays quiet about it (Not now was tapped for it). */
    data class Quiet(val release: ReleaseInfo) : Decision
    data class NoUpdate(val reason: String) : Decision
}

/** Offer a newer release, unless Not now skipped this exact version and the user did not ask. */
fun decide(installed: AppVersion?, read: ReleaseRead, skipped: String?, manual: Boolean): Decision = when (read) {
    is ReleaseRead.Skipped -> Decision.NoUpdate(read.reason)
    is ReleaseRead.Found -> when {
        installed == null -> Decision.NoUpdate("The installed version could not be read.")
        read.release.version <= installed -> Decision.UpToDate
        !manual && read.release.version.toString() == skipped -> Decision.Quiet(read.release)
        else -> Decision.Offer(read.release)
    }
}

/** When the daily check runs: at most once a day, and after a failure not again for an hour. */
object UpdateSchedule {
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val RETRY_MS = 60L * 60 * 1000
    fun dailyDue(enabled: Boolean, now: Long, lastCheckAt: Long, lastAttemptAt: Long): Boolean {
        if (!enabled) return false
        val dayPassed = lastCheckAt <= 0 || now < lastCheckAt || now - lastCheckAt >= DAY_MS
        val retryPassed = lastAttemptAt <= 0 || now < lastAttemptAt || now - lastAttemptAt >= RETRY_MS
        return dayPassed && retryPassed
    }
}

/** What Android reads from a downloaded APK. */
data class ArchiveFacts(val packageName: String, val versionCode: Long, val signers: Set<String>)

sealed interface Verdict {
    data object Ok : Verdict
    data class Refused(val reason: String) : Verdict
}

/**
 * The checks before install, in order: the file is the size the release lists; its SHA-256 equals the release's
 * SHA256SUMS line for it (a release with no SUMS is refused); Android can read it; it is this app; it is newer than
 * the installed build; and it is signed by the installed app's own certificates (the same set).
 */
fun verifyDownload(
    apkName: String,
    actualSha256: String,
    sums: Map<String, String>?,
    archive: ArchiveFacts?,
    fileSize: Long,
    expectedSize: Long,
    installedPackage: String,
    installedVersionCode: Long,
    installedSigners: Set<String>,
): Verdict {
    if (fileSize != expectedSize) return Verdict.Refused("The download is $fileSize bytes, but the release lists $expectedSize. It was not installed.")
    val expected = sums?.get(apkName) ?: return Verdict.Refused("The release has no SHA256SUMS line for $apkName, so the download cannot be checked. It was not installed.")
    if (!expected.equals(actualSha256, ignoreCase = true)) return Verdict.Refused("The download's SHA-256 does not match the release's SHA256SUMS. It was not installed.")
    archive ?: return Verdict.Refused("Android could not read the downloaded APK. It was not installed.")
    if (archive.packageName != installedPackage) return Verdict.Refused("The downloaded APK is ${archive.packageName}, not Lodestone Companion. It was not installed.")
    if (archive.versionCode <= installedVersionCode) return Verdict.Refused("The downloaded APK (build ${archive.versionCode}) is not newer than this one (build $installedVersionCode). It was not installed.")
    if (installedSigners.isEmpty() || archive.signers.isEmpty() ||
        archive.signers.map { it.lowercase() }.toSet() != installedSigners.map { it.lowercase() }.toSet()
    ) return Verdict.Refused("The downloaded APK is not signed with this app's key. It was not installed.")
    return Verdict.Ok
}

/** What the Update screen shows. */
sealed interface UpdateUi {
    val installed: String
    data class Idle(override val installed: String, val lastCheckAt: Long?, val hasToken: Boolean, val note: String? = null) : UpdateUi
    data class Checking(override val installed: String) : UpdateUi
    data class UpToDate(override val installed: String, val checkedAt: Long?) : UpdateUi
    data class Available(override val installed: String, val version: String, val sizeBytes: Long, val notes: String) : UpdateUi
    data class Downloading(override val installed: String, val version: String, val done: Long, val total: Long) : UpdateUi
    data class Verifying(override val installed: String, val version: String) : UpdateUi
    data class NeedsPermission(override val installed: String, val version: String) : UpdateUi
    data class Installing(override val installed: String, val version: String) : UpdateUi
    /** The repository needs a token (or a public release) and none is saved. */
    data class NeedsToken(override val installed: String, val message: String) : UpdateUi
    data class Failed(override val installed: String, val message: String) : UpdateUi
}
