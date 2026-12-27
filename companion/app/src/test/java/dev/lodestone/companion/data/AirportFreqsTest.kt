// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.ChannelRecord
import dev.lodestone.companion.repoFile
import org.junit.Assert.*
import org.junit.Test
import dev.lodestone.companion.session.AirbandWrite
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * The airport extract, its ranking and dedupe, the channel record and the shipped asset. Everything runs on a
 * synthetic extract, except the tests that read the shipped files; no network and no radio.
 */
class AirportFreqsTest {
    // A fix near Philadelphia. 0.01 degree of latitude is about 0.69 miles.
    private val lat = 40.0000
    private val lon = -75.2000

    /** The shipped extract, relative to the repository root (repoFile is given files only). */
    private val ASSET_PATH = "companion/app/src/main/assets/airports/us-airport-freqs.bin"

    /** A directory in the repo: repoFile only takes files, so this walks up the same way. */
    private fun repoDir(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(8) {
            val candidate = File(dir, relative)
            if (candidate.isDirectory) return candidate
            dir = dir?.parentFile
        }
        error("not found: $relative (started at ${System.getProperty("user.dir")})")
    }

    private fun rec(ident: String, kind: String, freq10: Long, lat: Double = this.lat, lon: Double = this.lon, name: String = "$ident airport") =
        AirportFreq(ident, name, lat, lon, freq10, kind)

    private fun extract(vararg rows: AirportFreq): AirportExtract =
        AirportExtract.load(ByteArrayInputStream(Synthetic.asset(rows.toList())))!!

    // Keep and drop rules

    @Test fun test_keeps_unic_app_and_ad() {
        assertEquals("UNIC", AirportKinds.keptKind("UNIC"))
        assertEquals("UNIC", AirportKinds.keptKind("unic"))
        assertEquals("APP", AirportKinds.keptKind("APP"))
        assertEquals("A/D", AirportKinds.keptKind("A/D"))
        assertEquals("A/D", AirportKinds.keptKind("a/d"))
    }

    @Test fun test_keeps_ctaf_app_dep_and_ctaf_unicom() {
        assertEquals("CTAF", AirportKinds.keptKind("CTAF"))
        assertEquals("APP/DEP", AirportKinds.keptKind("APP/DEP"))
        assertEquals("CTAF/UNICOM", AirportKinds.keptKind("CTAF/UNICOM"))
        assertEquals("CTAF/UNICOM", AirportKinds.keptKind("ctaf/unicom"))
    }

    @Test fun test_keeps_awos_asos_and_variants() {
        assertEquals("AWOS", AirportKinds.keptKind("AWOS"))
        assertEquals("ASOS", AirportKinds.keptKind("ASOS"))
        assertEquals("AWOS", AirportKinds.keptKind("AWOS-3"))
        assertEquals("ASOS", AirportKinds.keptKind("WX ASOS"))
        assertEquals("AWOS", AirportKinds.keptKind("awos"))
        assertEquals("ASOS", AirportKinds.keptKind("asos"))
        // A description is never a keep rule: only the type string is read, so a TWR row stays dropped.
        assertNull(AirportKinds.keptKind("TWR"))
    }

    @Test fun test_drops_atis_twr_atf_gnd_arr_dep_and_unicom() {
        for (t in listOf("ATIS", "TWR", "ATF", "GND", "ARR", "DEP", "UNICOM", "CLD", "CTR", "APP (E)", "CNTR")) {
            assertNull("$t must drop", AirportKinds.keptKind(t))
        }
    }

    @Test fun test_drops_closed_and_heliport() {
        // The drop happens in the generator (airport type closed or heliport), so the proof is in the shipped data:
        // closed airports and heliports with kept frequencies are absent, an open airport with one is present.
        val ex = AirportExtract.load(repoFile(ASSET_PATH).inputStream())!!
        for (dropped in listOf("29AZ", "K1A0", "K3I2", "K3M2", "2OH1", "05AL")) {
            assertTrue("$dropped must be dropped", ex.rows(dropped).isEmpty())
        }
        assertTrue("KPHX must be kept", ex.rows("KPHX").isNotEmpty())
    }

    // Ranking

    @Test fun test_nearest_of_three() {
        val ex = extract(
            rec("KFAR", "CTAF", 122_800_000, lat + 0.20, lon, "Far airport"),
            rec("KNEAR", "CTAF", 122_800_000, lat + 0.01, lon, "Near airport"),
            rec("KMID", "CTAF", 122_800_000, lat + 0.10, lon, "Middle airport"),
        )
        val near = ex.nearest(lat, lon)
        assertEquals(listOf("KNEAR", "KMID", "KFAR"), near.map { it.ident })
        assertTrue(near[0].miles < near[1].miles && near[1].miles < near[2].miles)
        assertEquals(0.69, near[0].miles, 0.02) // 0.01 degree of latitude
        assertEquals(6.9, near[1].miles, 0.1)
    }

    @Test fun test_ranks_only_airports_with_a_kept_frequency() {
        // Only airports with a kept frequency are listed: KB's rows are all a dropped kind and KA has one.
        val ex = extract(rec("KA", "CTAF", 122_800_000, lat + 0.05, lon))
        assertEquals(listOf("KA"), ex.nearest(lat, lon).map { it.ident })
        // The shipped data proves the generator's drop: 07MT's only frequency is CNTR, so it has no kept row.
        val shipped = AirportExtract.load(repoFile(ASSET_PATH).inputStream())!!
        assertTrue(shipped.rows("07MT").isEmpty())
        assertTrue(shipped.nearest(48.421101, -106.528).none { it.ident == "07MT" })
        assertTrue(shipped.rows("KPHX").isNotEmpty())
    }

    @Test fun test_radius_is_25_miles() {
        // 0.362 degrees of latitude is about 25.0 statute miles (69.05 miles a degree).
        val on = extract(rec("KON", "CTAF", 122_800_000, lat + 0.360, lon))
        val off = extract(rec("KOFF", "CTAF", 122_800_000, lat + 0.375, lon))
        assertEquals(listOf("KON"), on.nearest(lat, lon).map { it.ident })
        assertTrue(off.nearest(lat, lon).isEmpty())
        assertEquals(25.0, AirportExtract.RADIUS_MILES, 0.0)
        // The screen says miles, never kilometres.
        val screen = repoFile("companion/app/src/main/java/dev/lodestone/companion/ui/AirportFreqsScreen.kt").readText()
        assertTrue(screen.contains(" mi"))
        assertFalse(screen.contains(" km"))
        assertFalse(screen.contains("kilomet"))
    }

    @Test fun test_offers_five_and_user_picks() {
        val rows = (0 until 6).map { rec("K${'A' + it}", "CTAF", 122_800_000 + it * 1000L, lat + (it + 1) * 0.01, lon) }
        val ex = extract(*rows.toTypedArray())
        val near = ex.nearest(lat, lon)
        assertEquals(5, near.size)
        assertEquals(listOf("KA", "KB", "KC", "KD", "KE"), near.map { it.ident })
        assertEquals(5, AirportExtract.OFFERED)
    }

    @Test fun test_cap_is_eight() {
        val rows = (0 until 9).map { rec("KPHX", "UNIC", 118_000_000 + it * 10_000L) }
        val ex = extract(*rows.toTypedArray())
        val set = ex.confirmed("KPHX", emptySet())
        assertEquals(8, AirportExtract.CAP)
        assertEquals(8, set.size)
        assertEquals(118_000_000L, set.first().freq10Hz)
        assertEquals("the highest is left out", 118_070_000L, set.last().freq10Hz)
    }

    @Test fun test_dedupes_same_frequency_in_the_confirmed_set() {
        val ex = extract(rec("KCEC", "UNIC", 122_800_000), rec("KCEC", "CTAF", 122_800_000))
        val set = ex.confirmed("KCEC", emptySet())
        assertEquals(1, set.size)
        assertEquals("CTAF", set[0].kind)
        assertEquals("KCEC CTAF", ChannelRecord.channelName(set[0].ident, set[0].kind))
        // Any other pair keeps the earlier kind in the list: A/D before CTAF.
        assertEquals("A/D", AirportKinds.winner("CTAF", "A/D"))
        assertEquals("UNIC", AirportKinds.winner("UNIC", "AWOS"))
    }

    @Test fun test_skips_a_frequency_held_later_in_the_listing() {
        val ex = extract(rec("KABC", "CTAF", 122_800_000), rec("KABC", "UNIC", 123_000_000))
        assertEquals(listOf(122_800_000L, 123_000_000L), ex.confirmed("KABC", emptySet()).map { it.freq10Hz })
        assertEquals(listOf(123_000_000L), ex.confirmed("KABC", setOf(122_800_000L)).map { it.freq10Hz })
        assertEquals(emptyList<Long>(), ex.confirmed("KABC", setOf(122_800_000L, 123_000_000L)).map { it.freq10Hz })
    }

    // The loader

    @Test fun test_header_mismatch_is_refused() {
        val rows = listOf(rec("KTEST", "CTAF", 122_800_000))
        val good = Synthetic.asset(rows)
        assertNotNull(AirportExtract.load(ByteArrayInputStream(good)))
        // One byte of the pinned commit changed: refused.
        val wrongCommit = good.copyOf().also { it[8] = if (it[8] == 'f'.code.toByte()) 'e'.code.toByte() else 'f'.code.toByte() }
        assertNull(AirportExtract.load(ByteArrayInputStream(wrongCommit)))
        // One histogram count changed (the first entry's u32 is right after its u8 length and its type bytes).
        val wrongHist = good.copyOf()
        val at = 8 + AirportExtract.COMMIT_LEN + 4 + 1 + 3 // the first entry: 1 length byte, "A/D", then its count
        wrongHist[at] = (wrongHist[at].toInt() + 1).toByte()
        assertNull(AirportExtract.load(ByteArrayInputStream(wrongHist)))
        // A truncated body and trailing bytes are refused.
        assertNull(AirportExtract.load(ByteArrayInputStream(good.copyOf(good.size - 3))))
        assertNull(AirportExtract.load(ByteArrayInputStream(good + byteArrayOf(0))))
    }

    @Test fun test_asset_within_byte_cap() {
        val f = repoFile(ASSET_PATH)
        assertEquals(1_048_576, AirportExtract.MAX_BYTES)
        assertTrue("${f.length()} bytes", f.length() <= AirportExtract.MAX_BYTES)
        assertNotNull("the shipped asset must load", AirportExtract.load(f.inputStream()))
        // A file over the cap is refused whole, not read part way.
        val big = Synthetic.asset(listOf(rec("KTEST", "CTAF", 122_800_000))) + ByteArray(AirportExtract.MAX_BYTES)
        assertNull(AirportExtract.load(ByteArrayInputStream(big)))
    }

    @Test fun test_channel_record_matches_golden() {
        val golden = Files.readAllBytes(repoFile("companion/app/src/test/resources/airport-channel-record.golden").toPath())
        assertEquals(ChannelRecord.LEN, golden.size)
        val made = ChannelRecord.airbandRxOnly(42, 12_280_000, "KTEST CTAF")
        assertArrayEquals(golden, made)
        assertEquals(
            "2a 00 ff ff c0 60 bb 00 4b 54 45 53 54 20 43 54 41 46 00 00 00 00 00 00 07 01 00 00 00 00 00 00 00 00 00 0b 04 00 00 04 00",
            made.joinToString(" ") { "%02x".format(it) },
        )
        // Number 42, NO_ZONE, 122.800 MHz, NAM narrow, the 25 kHz step, squelch 4, FLAG_RX_ONLY, tones off.
        assertEquals(42, readU16(made, 0))
        assertEquals(0xFFFF, readU16(made, 2))
        assertEquals(12_280_000L, readU32(made, 4))
        assertEquals("KTEST CTAF", String(made.copyOfRange(8, 24), Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals(ChannelRecord.NAM, made[24].toInt())
        assertEquals(1, made[25].toInt())
        assertEquals(ChannelRecord.STEP_25K, made[35].toInt())
        assertEquals(ChannelRecord.SQUELCH, made[36].toInt())
        assertEquals(ChannelRecord.FLAG_RX_ONLY, made[39].toInt())
        assertEquals(0, made[40].toInt())
    }

    @Test fun test_channel_name_falls_back_to_the_ident() {
        assertEquals("KPHX UNIC", ChannelRecord.channelName("KPHX", "UNIC"))
        assertEquals("ABCDEFGHIJ", ChannelRecord.channelName("ABCDEFGHIJ", "CTAF/UNICOM"))
        assertEquals("ABCDEFGHIJKL", ChannelRecord.channelName("ABCDEFGHIJKL", "APP/DEP"))
        assertNull(ChannelRecord.channelName("AB\u00e9", "UNIC"))
        assertNull(ChannelRecord.channelName("ABCDEFGHIJKLMNOPQ", "APP"))
        assertNull(ChannelRecord.channelName("", "APP"))
    }

    @Test fun test_app_source_has_no_ourairports_url() {
        val root = repoDir("companion/app/src")
        val hits = ArrayList<String>()
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val text = runCatching { f.readText() }.getOrNull() ?: return@forEach
            // The Natural Earth source note predates this card and names its own download URLs, which the
            // airport asset must not reuse: no ourairports URL anywhere, no GitHub raw URL outside that note.
            val basemapNote = f.path.endsWith("assets/basemap/SOURCE.txt")
            if (text.contains("ourairports" + ".com") || (!basemapNote && text.contains("raw.githubusercontent" + ".com"))) hits.add(f.path)
        }
        assertTrue("urls found in $hits", hits.isEmpty())
    }

    @Test fun test_readme_credits_ourairports() {
        val readme = repoFile("README.md").readText()
        val start = readme.indexOf("# Credits and licences")
        assertTrue(start >= 0)
        val section = readme.substring(start)
        assertTrue(section.contains("OurAirports"))
        assertTrue(section.contains("public domain"))
        assertTrue(section.contains("not stored"))
        assertTrue(section.contains("not uploaded"))
        assertTrue(section.contains("not sent to the radio"))
    }

    @Test fun test_location_sentence_before_dialog() {
        val ui = repoDir("companion/app/src/main/java/dev/lodestone/companion/ui")
        val screen = File(ui, "AirportFreqsScreen.kt").readText()
        assertTrue(screen.contains("coarse location"))
        assertTrue(screen.contains("not stored"))
        assertTrue(screen.contains("not uploaded"))
        assertTrue(screen.contains("not sent to the radio"))
        // The screen asks for a fix and never sends PHONE_POS (0x37) or tunes a slot.
        assertFalse(screen.contains("PHONE_POS"))
        assertFalse(screen.contains("tuneChannel"))
        val activity = repoFile("companion/app/src/main/java/dev/lodestone/companion/MainActivity.kt").readText()
        assertTrue(activity.contains("ACCESS_COARSE_LOCATION"))
        assertTrue(activity.contains("LocationManager.NETWORK_PROVIDER"))
        assertFalse(activity.contains("GPS_PROVIDER"))
        assertFalse(activity.contains("PHONE_POS"))
        val manifest = repoFile("companion/app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("<uses-permission android:name=\"android.permission.ACCESS_COARSE_LOCATION\" />"))
        assertTrue(manifest.contains("android:name=\"android.permission.ACCESS_FINE_LOCATION\" android:maxSdkVersion=\"30\""))
        assertFalse(manifest.contains("ACCESS_BACKGROUND_LOCATION"))
    }

    // The radio side: the occupancy bitmap, the whole listing, and the write

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun runSession(mock: MockRadio, body: suspend (MockTransport, RadioSession) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(mock)
        val s = RadioSession(t, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        s.connect("00:00:00:00:00:01")
        assertEquals(Stage.Ready, s.connection.value.stage)
        body(t, s)
    }

    @Test fun test_nothing_written_before_confirm() = runSession(MockRadio()) { t, s ->
        // Merely reading the listing and the bitmap writes nothing: the confirm is the only path to a write.
        val listing = s.readAllChannelFrequencies()
        assertNotNull(listing)
        assertEquals(10, listing!!.size)
        val used = s.usedChannels()
        assertNotNull(used)
        assertEquals(10, used!!.count { it })
        assertTrue(t.radio.channelWrites.isEmpty())
        // A write with no records is refused before anything goes on the wire.
        val why = s.writeAirbandChannels(emptyList(), used!!)
        assertTrue(why is AirbandWrite.Refused && why.attempted.isEmpty())
        assertTrue(t.radio.channelWrites.isEmpty())
    }

    @Test fun test_too_few_free_numbers_writes_none() = runSession(MockRadio()) { t, s ->
        val used = s.usedChannels()!!
        // Occupy every number but three: four records cannot fit, so nothing is written.
        for (n in 0 until ChannelRecord.MAX_CHANNELS) used[n] = true
        for (n in listOf(0, 1, 2)) used[n] = false
        val records = (0 until 4).map { ChannelRecord.airbandRxOnly(it, 122_800_000L + it, "KTEST CTAF") }
        val why = s.writeAirbandChannels(records, used)
        assertTrue(why is AirbandWrite.Refused)
        assertTrue((why as AirbandWrite.Refused).reason.contains("3 free channel numbers"))
        assertEquals(emptyList<Int>(), why.attempted)
        assertTrue(t.radio.channelWrites.isEmpty())
    }

    @Test fun test_skips_a_frequency_held_past_channel_1000() = runSession(MockRadio()) { t, s ->
        // The listing is the whole 4,000, not an eight-number prefix: a match past channel 1000 is seen.
        t.radio.channelStore[1500] = dev.lodestone.companion.protocol.Channel(1500, 0, 122_800_000L, "HELD FAR OUT")
        val listing = s.readAllChannelFrequencies()!!
        assertEquals(11, listing.size)
        assertEquals(122_800_000L, listing[1500])
        val ex = extract(rec("KABC", "CTAF", 122_800_000), rec("KABC", "UNIC", 123_000_000))
        assertEquals(listOf(123_000_000L), ex.confirmed("KABC", listing.values.toSet()).map { it.freq10Hz })
    }

    @Test fun test_writes_the_lowest_free_numbers() = runSession(MockRadio()) { t, s ->
        val used = s.usedChannels()!!
        // Free the numbers 20 and 21 (the demo radio holds 0-9) and write two records: they take 10 and 11, the lowest free.
        val records = listOf(122_800_000L, 123_000_000L).mapIndexed { k, f -> ChannelRecord.airbandRxOnly(10 + k, f, "KABC CTAF") }
        val numbers = used.withIndex().filter { !it.value }.map { it.index }.take(records.size)
        assertEquals(listOf(10, 11), numbers)
        val result = s.writeAirbandChannels(records, used)
        assertTrue("$result", result is AirbandWrite.Written)
        assertEquals(listOf(10, 11), result.attempted)
        assertEquals(2, t.radio.channelWrites.size)
        assertEquals(listOf(10, 11), t.radio.channelWrites.map { it.first })
        assertEquals(122_800_000L, t.radio.channelStore[10]!!.freq10Hz)
        assertEquals(123_000_000L, t.radio.channelStore[11]!!.freq10Hz)
        assertEquals("KABC CTAF", t.radio.channelStore[10]!!.name)
    }

    @Test fun test_used_bitmap_covers_4000_in_three_asks() = runSession(MockRadio()) { t, s ->
        val used = s.usedChannels()
        assertNotNull(used)
        assertEquals(4000, used!!.size)
        assertEquals(listOf(0, 1880, 3760), t.radio.usedAsks)
        // A frozen occupied number high up is occupied, and the lowest index stays the lowest free one.
        t.radio.channelStore[3999] = dev.lodestone.companion.protocol.Channel(3999, 0, 121_500_000L, "FROZEN")
        val again = s.usedChannels()!!
        assertTrue(again[3999])
        assertEquals(10, again.indexOfFirst { !it })
    }

    @Test fun test_partial_write_reports_stored_records_then_retry_sends_the_rest() = runSession(MockRadio()) { t, s ->
        val used = s.usedChannels()!!
        val records = listOf(122_800_000L, 123_000_000L, 123_450_000L).mapIndexed { k, f ->
            ChannelRecord.airbandRxOnly(10 + k, f, "KABC CTAF")
        }
        // The mock refuses the third record (a channel write refuses a record whose name is not printable, as the radio
        // does); the first two are already stored when the answer comes back.
        val bad = records.toMutableList().also { it[2] = it[2].copyOf().also { rec -> rec[9] = 0x7F } }
        val result = s.writeAirbandChannels(bad, used)
        assertTrue("$result", result is AirbandWrite.Refused)
        assertEquals(listOf(10, 11), result.attempted)
        assertEquals(setOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), t.radio.channelStore.keys.toSet())
        // A retry re-reads: the two stored frequencies are now held, so only the third is left and it takes 12.
        val listing = s.readAllChannelFrequencies()!!
        assertTrue(122_800_000L in listing.values && 123_000_000L in listing.values)
        val retry = listOf(ChannelRecord.airbandRxOnly(12, 123_450_000L, "KABC CTAF"))
        assertTrue(s.writeAirbandChannels(retry, s.usedChannels()!!) is AirbandWrite.Written)
        assertEquals(123_450_000L, t.radio.channelStore[12]!!.freq10Hz)
    }

    @Test fun test_listing_progress_is_reported() = runSession(MockRadio()) { t, s ->
        val pages = ArrayList<Int>()
        val listing = s.readAllChannelFrequencies { done, total -> pages += done }
        assertNotNull(listing)
        assertEquals(4000, pages.lastOrNull())
        assertTrue("pages reported: $pages", pages.size >= 63)
    }

    private fun readU16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun readU32(b: ByteArray, at: Int) = readU16(b, at).toLong() or (readU16(b, at + 2).toLong() shl 16)
}

/** Builds a valid asset from records, under the pinned header, so the loader's own path is what the tests exercise. */
private object Synthetic {
    fun asset(records: List<AirportFreq>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(AirportExtract.MAGIC.toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(AirportExtract.VERSION).array())
        out.write(AirportExtract.COMMIT.toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(AirportExtract.HISTOGRAM.size).array())
        for ((type, count) in AirportExtract.HISTOGRAM.entries.sortedBy { it.key }) {
            val bytes = type.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(count).array())
        }
        val sorted = records.sortedWith(compareBy({ it.ident }, { it.freq10Hz }, { AirportKinds.rank(it.kind) }))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sorted.size).array())
        for (r in sorted) {
            val ident = r.ident.toByteArray(Charsets.US_ASCII)
            val name = r.name.toByteArray(Charsets.UTF_8)
            out.write(ident.size)
            out.write(ident)
            out.write(name.size and 0xFF)
            out.write(name.size shr 8)
            out.write(name)
            val body = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            body.putInt(Math.round(r.lat * 1e7).toInt())
            body.putInt(Math.round(r.lon * 1e7).toInt())
            body.putInt(r.freq10Hz.toInt())
            body.put(AirportKinds.rank(r.kind).toByte())
            out.write(body.array())
        }
        return out.toByteArray()
    }
}
