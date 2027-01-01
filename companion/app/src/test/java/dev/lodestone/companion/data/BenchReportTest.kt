// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class BenchReportTest {
    private fun report(
        telemetry: RecoveryTelemetry = RecoveryTelemetry(),
        sharing: TelemetrySharing = TelemetrySharing(hardwareIds = true),
        safe: List<Pair<SafeCheck, BenchCaseState>> = safeChecks.map { it to BenchCaseState(mark = BenchMark.Pass) },
        radio: List<Pair<BenchCheck, BenchCaseState>> = benchChecks.map { it to BenchCaseState(mark = BenchMark.Pass) },
        pending: List<Pair<BenchCheck, BenchCaseState>> = pendingChecks.map { it to BenchCaseState(mark = BenchMark.Skip) },
        recovery: List<Pair<BenchCheck, BenchCaseState>> = recoveryChecks.map { it to BenchCaseState(mark = BenchMark.Unknown) },
    ): String = buildBenchJson(
        appVersion = "0.1.0", firmware = "0.9.16", build = "tx-dry", timeMs = 0L, elapsedSeconds = 7L,
        safe = safe, radio = radio, pending = pending, recovery = recovery,
        throughput = BluetoothThroughput("2048", "1000"), telemetry = telemetry, sharing = sharing,
        storageNote = "storage free=700 required=1000",
    )

    @Test
    fun saved_json_parses_and_holds_every_check_id_once() {
        val json = report()
        val data = parseBenchJson(json)
        assertNotNull(data)
        val expected = (safeChecks.map { it.id } + benchChecks.map { it.id } +
            pendingChecks.map { it.id } + recoveryChecks.map { it.id })
        assertEquals(expected.size, data!!.checks.size)
        assertEquals("an id appeared twice or went missing", expected.toSet(), data.checks.map { it.id }.toSet())
        assertEquals(expected, data.checks.map { it.id })
        assertEquals(10, data.safe.size)
        assertEquals(18, data.radio.size)
        assertEquals(pendingChecks.size, data.pending.size)
        assertEquals(recoveryChecks.size, data.recovery.size)
        assertEquals(mapOf("pass" to 28, "fail" to 0, "skip" to pendingChecks.size, "unknown" to recoveryChecks.size, "unrun" to 0), data.counts)
        assertEquals("0.9.16", data.firmware)
        assertEquals("tx-dry", data.build)
        assertEquals("0.1.0", data.appVersion)
        assertEquals(7L, data.elapsedSeconds)
        assertTrue(data.time.isNotBlank())
    }

    @Test
    fun the_radio_uid_never_reaches_the_saved_file() {
        val uid = "00112233445566778899aabb"
        val json = report(telemetry = RecoveryTelemetry(board = "V2", jedec = "EF4016", uid = uid))
        assertFalse(json, json.contains(uid))
        val parsed = parseBenchJson(json)!!
        assertEquals("V2", parsed.telemetry.board)
        assertEquals("EF4016", parsed.telemetry.jedec)
        assertEquals("", parsed.telemetry.uid)
    }

    @Test
    fun board_and_jedec_stay_out_until_their_switch_is_on() {
        val t = RecoveryTelemetry(board = "V2", jedec = "EF4016")
        val closed = parseBenchJson(report(telemetry = t, sharing = TelemetrySharing(hardwareIds = false)))!!
        assertEquals("", closed.telemetry.board)
        assertEquals("", closed.telemetry.jedec)
        val open = parseBenchJson(report(telemetry = t, sharing = TelemetrySharing(hardwareIds = true)))!!
        assertEquals("V2", open.telemetry.board)
        assertEquals("EF4016", open.telemetry.jedec)
    }

    @Test
    fun notes_and_readbacks_ride_with_their_check_and_scrub_clean() {
        val radio = benchChecks.map {
            it to BenchCaseState(mark = BenchMark.Fail, note = "leak sk-live-ABCDEFGHIJ", before = "fw=1", after = "fw=2")
        }
        val data = parseBenchJson(report(radio = radio))!!
        val b01 = data.radio.first { it.id == "B01" }
        assertEquals(BenchMark.Fail, b01.mark)
        assertEquals("fw=1", b01.before)
        assertEquals("fw=2", b01.after)
        assertFalse(b01.note, b01.note.contains("sk-live-ABCDEFGHIJ"))
        assertTrue(b01.note, b01.note.contains("[secret redacted]"))
    }

    @Test
    fun a_missing_readback_value_is_unknown_never_zero() {
        val summary = summarizeUiRadio(listOf("firmware version=1.0 build=receive"))
        assertTrue(summary, summary.contains("firmware=1.0"))
        assertTrue(summary, summary.contains("battery_mv=unknown"))
        assertTrue(summary, summary.contains("battery_pct=unknown"))
        assertTrue(summary, summary.contains("mcu_temp=unknown"))
        assertFalse(summary, summary.contains("battery_mv=0"))
        assertFalse(summary, summary.contains("battery_pct=0"))
    }

    @Test
    fun identifiers_are_dropped_from_a_readback() {
        val lines = listOf(
            "firmware version=0.9.16 build=tx official=0 tx=1 bench=1 dry=0 region=0",
            "mcu idcode=0x1234 ok=1 uid=0011223344556677 mhz=120 temp=41 stack_free=1 ram_statics=2 decoder_gap_ms=0",
            "flash id=0xdeadbeef mb=16 store=mounted layout=3 found=3",
            "power mv=4012 pct=87 low=1 cutoff=1 spkmic=0",
            "gps state=fix sats=8 clock=1 bt_on=1 bt=2",
        )
        val summary = summarizeUiRadio(lines)
        assertFalse(summary, summary.contains("0011223344556677"))
        assertFalse(summary, summary.contains("idcode"))
        assertFalse(summary, summary.contains("flash id"))
        assertTrue(summary, summary.contains("battery_mv=4012"))
        assertTrue(summary, summary.contains("battery_pct=87"))
        assertTrue(summary, summary.contains("gps_state=fix"))
        assertTrue(summary, summary.contains("satellites=8"))
        assertTrue(summary, summary.contains("mcu_mhz=120"))
    }

    @Test
    fun a_foreign_or_broken_file_does_not_parse() {
        assertNull(parseBenchJson("{\"format\":\"other\",\"version\":1}"))
        assertNull(parseBenchJson("{\"format\":\"lodestone-bench\",\"version\":2}"))
        assertNull(parseBenchJson("not json"))
    }

    @Test
    fun the_saved_file_carries_the_safety_line_for_transmit_checks_only() {
        val data = parseBenchJson(report())!!
        for (c in data.radio.filter { it.needsTx }) assertEquals("${c.id} safety", TX_SAFETY, c.safety)
        for (c in data.radio.filter { !it.needsTx }) assertEquals("${c.id} safety empty", "", c.safety)
        for (c in data.pending.filter { it.needsTx }) assertEquals("${c.id} safety", TX_SAFETY, c.safety)
        for (c in data.pending.filter { !it.needsTx }) assertEquals("${c.id} safety empty", "", c.safety)
    }
}
