// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.mirror

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.Snapshot
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MirrorShareTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val min = 60_000L
    private var elapsed = 0L
    private var wall = 1_700_000_000_000L
    private var boot: String? = "boot-1"
    private val clock = ShareClock({ elapsed }, { wall }, { boot })
    private lateinit var root: File
    private lateinit var share: MirrorShare
    private var failOnPage = -1

    @Before fun setUp() {
        // FileProvider caches its path strategy per authority; each test has a new cache dir
        FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null).let { (it as MutableMap<*, *>).clear() }
        root = MirrorIntents.root(ctx)
        share = MirrorShare(root, clock) { page ->
            if (failOnPage >= 0 && page.first() == "page$failOnPage") throw java.io.IOException("disk full")
            page.joinToString("\n").toByteArray()
        }
    }

    private fun pages(n: Int = 2) = (1..n).map { listOf("page$it", "") }

    private fun at(minutes: Long): ShareOutcome { elapsed = minutes * min; return share.share(pages()) }
    private fun captured(o: ShareOutcome) = (o as ShareOutcome.Captured).also { assertTrue(it.files.all(File::exists)) }
    private fun dirs() = root.listFiles()!!.map { it.name }.sorted()
    private fun resolves(f: File) = FileProvider.getUriForFile(ctx, MirrorIntents.authority(ctx), f).path!!.endsWith(f.name) && f.exists()

    @Test fun allPagesSharedTogether() {
        val real = MirrorShare(root, clock, MirrorPages::png)
        val c = captured(real.share(MirrorPages.layout((1..30).map { "line $it" }, false, 2)))
        assertEquals(2, c.files.size)
        assertEquals(listOf("page-1.png", "page-2.png"), c.files.map { it.name })
        assertTrue(c.files.all { it.readBytes().take(4) == listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) })
        val send = MirrorIntents.send(ctx, c.files, "2s old")
        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        assertEquals("image/png", send.type)
        assertEquals(2, send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)!!.size)
        assertEquals(2, send.clipData!!.itemCount)
        assertEquals("2s old", send.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun expiredSnapshotCanBeSharedAndAgeIsVisible() {
        val snap = Snapshot(listOf("screen home", "bar lock=0"), false, 1, 1, 1, observedAt = 1_000)
        val age = snap.ageMs(13_000) / 1000
        assertTrue(snap.expired(13_000))
        val p = MirrorPages.layout(snap.lines, snap.partial, age)
        assertEquals("page 1 of 1, age 12s", p.single().last())
        val c = captured(share.share(p))
        assertTrue(String(c.files.single().readBytes()).contains("age 12s"))
        assertTrue(MirrorIntents.send(ctx, c.files, "The radio's screen as text, 12s old.").getStringExtra(Intent.EXTRA_TEXT)!!.contains("12s"))
    }

    @Test fun retentionKeepsRecentCapture() {
        val first = captured(at(0)); val second = captured(at(1))
        assertEquals(2, dirs().size)
        assertTrue(resolves(first.files[0]) && resolves(second.files[0]))
    }

    @Test fun fourthShareInsideTenMinutesIsRefused() {
        val c = listOf(captured(at(0)), captured(at(1)), captured(at(2)))
        val before = dirs()
        val grants = c.map { FileProvider.getUriForFile(ctx, MirrorIntents.authority(ctx), it.files[0]) }
        val r = at(3)
        assertTrue(r is ShareOutcome.Refused)
        assertEquals(before, dirs()); assertEquals(3, before.size)
        assertTrue(dirs().none { it.startsWith(".staging-") })
        assertTrue(c.all { resolves(it.files[0]) && resolves(it.files[1]) })
        assertEquals(grants, c.map { FileProvider.getUriForFile(ctx, MirrorIntents.authority(ctx), it.files[0]) })
    }

    @Test fun fourthShareAfterTenMinutesEvictsOldest() {
        val c = listOf(captured(at(0)), captured(at(1)), captured(at(2)))
        val d = captured(at(10))
        assertEquals(3, dirs().size)
        assertFalse(c[0].files[0].exists())
        assertTrue(c[1].files[0].exists() && c[2].files[0].exists() && d.files[0].exists())
        assertTrue(resolves(c[1].files[0]) && resolves(c[2].files[0]))
    }

    @Test fun refusalMessageCountsRemainingMinutes() {
        repeat(3) { captured(at(0)) }
        elapsed = 9 * min + 30_000
        assertEquals("Three screenshots were shared in the last 10 minutes. Try again in 1 min.", (share.share(pages()) as ShareOutcome.Refused).message)
        elapsed = 1
        assertEquals("Three screenshots were shared in the last 10 minutes. Try again in 10 min.", (share.share(pages()) as ShareOutcome.Refused).message)
        elapsed = 4 * min
        assertTrue((share.share(pages()) as ShareOutcome.Refused).message.endsWith("in 6 min."))
    }

    @Test fun failedRenderLeavesRetentionUntouched() {
        repeat(3) { captured(at(it.toLong())) }
        val before = dirs()
        failOnPage = 2
        val r = at(11)
        assertTrue(r is ShareOutcome.Failed)
        assertEquals(before, dirs())
        assertTrue(dirs().none { it.startsWith(".staging-") })
        failOnPage = -1
        captured(at(12))   // the oldest is evicted only now
        assertEquals(3, dirs().size)
    }

    @Test fun forwardWallClockJumpDoesNotEvictInProcessShare() {
        repeat(3) { captured(at(it.toLong())) }
        wall += 24 * 60 * min
        assertTrue(at(3) is ShareOutcome.Refused)
        assertEquals(3, dirs().size)
    }

    @Test fun rebootFallbackUsesLastModifiedMayExpireEarly() {
        repeat(3) { captured(at(it.toLong())) }
        boot = "boot-2"; elapsed = 0   // rebooted: the stored monotonic time no longer applies
        root.listFiles()!!.forEach { it.setLastModified(wall - 1 * min) }
        assertTrue(share.share(pages()) is ShareOutcome.Refused)
        // 11 minutes by the wall clock: evictable by the fallback, even though the real age may be shorter
        root.listFiles()!!.forEach { it.setLastModified(wall - 11 * min) }
        captured(share.share(pages()))
        assertEquals(3, dirs().size)
    }

    @Test fun updatesUriDoesNotResolve() {
        val apk = File(ctx.cacheDir, "updates/app.apk").also { it.parentFile!!.mkdirs(); it.writeText("x") }
        assertThrows(IllegalArgumentException::class.java) { FileProvider.getUriForFile(ctx, MirrorIntents.authority(ctx), apk) }
    }

    @Test fun grantIsReadOnly() {
        val c = captured(at(0))
        val send = MirrorIntents.send(ctx, c.files, "x")
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
    }
}
