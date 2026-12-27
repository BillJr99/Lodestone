// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import org.junit.Assert.*
import org.junit.Test

class UpdateCoreTest {
    private val repo = "BillJr99/Lodestone"
    private fun release(tag: String = "v0.2.0", draft: Boolean = false, pre: Boolean = false, size: Long = 4_000_000, withApk: Boolean = true, withSums: Boolean = true, apkApi: String? = null): String {
        val v = tag.removePrefix("v")
        val assets = buildList {
            if (withApk) add("""{"id":11,"name":"LodestoneCompanion-$v.apk","size":$size,"url":"${apkApi ?: "https://api.github.com/repos/$repo/releases/assets/11"}","browser_download_url":"https://github.com/$repo/releases/download/$tag/LodestoneCompanion-$v.apk"}""")
            if (withSums) add("""{"id":12,"name":"SHA256SUMS","size":900,"url":"https://api.github.com/repos/$repo/releases/assets/12","browser_download_url":"https://github.com/$repo/releases/download/$tag/SHA256SUMS"}""")
            add("""{"id":13,"name":"lodestone-$v-rx.btf","size":5,"url":"https://api.github.com/repos/$repo/releases/assets/13","browser_download_url":"https://github.com/$repo/releases/download/$tag/lodestone-$v-rx.btf"}""")
        }
        return """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":"Notes here","assets":[${assets.joinToString(",")}]}"""
    }

    @Test fun versionsCompareNumerically() {
        val v = { s: String -> AppVersion.parse(s)!! }
        assertTrue(v("0.10.0") > v("0.9.9")); assertTrue(v("1.0.0") > v("0.99.99")); assertTrue(v("0.1.1") > v("0.1.0")); assertEquals(v("v1.2.3"), v("1.2.3"))
        assertNull(AppVersion.parse("1.2")); assertNull(AppVersion.parse("1.2.3-rc1")); assertNull(AppVersion.parse(null)); assertNull(AppVersion.parse("latest"))
        assertEquals("1.2.3", v("v1.2.3").toString())
    }

    @Test fun releaseJsonIsRead() {
        val r = (parseRelease(release(), repo) as ReleaseRead.Found).release
        assertEquals(AppVersion(0, 2, 0), r.version); assertEquals("LodestoneCompanion-0.2.0.apk", r.apk.name); assertEquals(4_000_000, r.apk.size)
        assertEquals("SHA256SUMS", r.sums!!.name); assertEquals("Notes here", r.notes)
    }

    @Test fun draftsPrereleasesAndOddReleasesOfferNothing() {
        assertTrue(parseRelease(release(draft = true), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(pre = true), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(tag = "nightly"), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(withApk = false), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(size = 0), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(size = MAX_APK_BYTES + 1), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease("""{"tag_name":"v1.0.0"}""", repo) is ReleaseRead.Skipped)
    }

    @Test fun anAssetOnAnotherRepositoryIsRefused() {
        assertTrue(parseRelease(release(apkApi = "https://api.github.com/repos/evil/other/releases/assets/11"), repo) is ReleaseRead.Skipped)
        assertTrue(parseRelease(release(apkApi = "https://evil.example/repos/$repo/releases/assets/11"), repo) is ReleaseRead.Skipped)
    }

    @Test fun releaseWithoutSumsIsStillFoundButCannotBeVerified() {
        val r = (parseRelease(release(withSums = false), repo) as ReleaseRead.Found).release
        assertNull(r.sums)
        val v = verifyDownload(r.apk.name, "aa", null, ArchiveFacts("p", 5, setOf("s")), 10, 10, "p", 1, setOf("s"))
        assertTrue((v as Verdict.Refused).reason.contains("SHA256SUMS"))
    }

    @Test fun sha256SumsParsing() {
        val h1 = "a".repeat(64); val h2 = "B".repeat(64)
        val m = parseSha256Sums("$h1  LodestoneCompanion-0.2.0.apk\r\n$h2 *lodestone-0.2.0-rx.btf\nnot a line\n${"c".repeat(63)}  short\n$h1  ./dot.txt\n")
        assertEquals(h1, m["LodestoneCompanion-0.2.0.apk"]); assertEquals("b".repeat(64), m["lodestone-0.2.0-rx.btf"]); assertEquals(h1, m["dot.txt"])
        assertEquals(3, m.size); assertTrue(parseSha256Sums("").isEmpty())
    }

    @Test fun decisionRules() {
        val found = parseRelease(release("v0.2.0"), repo)
        val inst = AppVersion(0, 1, 0)
        assertTrue(decide(inst, found, null, false) is Decision.Offer)
        assertTrue(decide(AppVersion(0, 2, 0), found, null, true) is Decision.UpToDate)
        assertTrue(decide(AppVersion(0, 3, 0), found, null, true) is Decision.UpToDate)
        assertTrue(decide(inst, found, "0.2.0", false) is Decision.Quiet)   // Not now was tapped; the daily check stays quiet
        assertTrue(decide(inst, found, "0.2.0", true) is Decision.Offer)     // but a manual check offers it again
        assertTrue(decide(inst, found, "0.1.5", false) is Decision.Offer)
        assertTrue(decide(null, found, null, true) is Decision.NoUpdate)
        assertTrue(decide(inst, parseRelease(release(draft = true), repo), null, true) is Decision.NoUpdate)
    }

    @Test fun theTokenGoesOnlyToTheApiHost() {
        assertTrue(tokenAllowedFor("https://api.github.com/repos/x/y/releases/latest"))
        assertFalse(tokenAllowedFor("http://api.github.com/repos/x"))
        assertFalse(tokenAllowedFor("https://github.com/x/y/releases/download/v1/a.apk"))
        assertFalse(tokenAllowedFor("https://objects.githubusercontent.com/abc"))
        assertFalse(tokenAllowedFor("https://api.github.com.evil.example/repos"))
        assertFalse(tokenAllowedFor("https://evil.example/https://api.github.com/"))
    }

    @Test fun httpFailuresAreExplained() {
        assertTrue(explainHttp(404, false).contains("token")); assertTrue(explainHttp(404, false).contains("private"))
        assertTrue(explainHttp(404, true).contains("can read")); assertTrue(explainHttp(401, true).contains("refused the access token"))
        assertTrue(explainHttp(403, true).contains("rate limit")); assertTrue(explainHttp(502, false).contains("502"))
    }

    @Test fun dailySchedule() {
        val day = UpdateSchedule.DAY_MS; val hour = UpdateSchedule.RETRY_MS
        assertFalse(UpdateSchedule.dailyDue(false, 10 * day, 0, 0))
        assertTrue(UpdateSchedule.dailyDue(true, 10 * day, 0, 0))
        assertFalse(UpdateSchedule.dailyDue(true, 10 * day, 10 * day - hour, 0))
        assertTrue(UpdateSchedule.dailyDue(true, 10 * day, 9 * day, 9 * day))
        assertFalse(UpdateSchedule.dailyDue(true, 10 * day, 8 * day, 10 * day - 1000))   // a failed try an instant ago
        assertTrue(UpdateSchedule.dailyDue(true, 5 * day, 9 * day, 0))                    // a clock set back
    }

    @Test fun downloadVerificationOrderAndEachRefusal() {
        val sha = "d".repeat(64); val sums = mapOf("a.apk" to sha)
        val good = ArchiveFacts("dev.lodestone.companion", 5, setOf("AA", "bb"))
        fun v(archive: ArchiveFacts? = good, actual: String = sha, size: Long = 100, sm: Map<String, String>? = sums, signers: Set<String> = setOf("aa", "BB")) =
            verifyDownload("a.apk", actual, sm, archive, size, 100, "dev.lodestone.companion", 4, signers)
        assertEquals(Verdict.Ok, v())
        assertTrue((v(size = 99) as Verdict.Refused).reason.contains("bytes"))
        assertTrue((v(actual = "e".repeat(64)) as Verdict.Refused).reason.contains("SHA-256"))
        assertTrue((v(sm = mapOf("other.apk" to sha)) as Verdict.Refused).reason.contains("no SHA256SUMS line"))
        assertTrue((v(archive = null) as Verdict.Refused).reason.contains("could not read"))
        assertTrue((v(archive = good.copy(packageName = "com.other")) as Verdict.Refused).reason.contains("com.other"))
        assertTrue((v(archive = good.copy(versionCode = 4)) as Verdict.Refused).reason.contains("not newer"))
        assertTrue((v(archive = good.copy(versionCode = 3)) as Verdict.Refused).reason.contains("not newer"))
        assertTrue((v(archive = good.copy(signers = setOf("cc"))) as Verdict.Refused).reason.contains("signed"))
        assertTrue((v(archive = good.copy(signers = setOf("aa"))) as Verdict.Refused).reason.contains("signed"))   // a subset is not the same set
        assertTrue((v(signers = emptySet()) as Verdict.Refused).reason.contains("signed"))
    }
}
