// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BenchChecksTest {
    @Test
    fun there_are_eighteen_checks_and_only_the_last_seven_key_the_transmitter() {
        assertEquals((1..18).map { "B%02d".format(it) }, benchChecks.map { it.id })
        assertEquals(listOf("B12", "B13", "B14", "B15", "B16", "B17", "B18"), benchChecks.filter { it.needsTx }.map { it.id })
        assertTrue(benchChecks.all { it.steps.isNotBlank() && it.pass.isNotBlank() })
    }

    @Test
    fun the_report_names_the_firmware_counts_the_marks_and_lists_every_check() {
        val r = benchReport("0.9.13", "abc1234", mapOf("B01" to BenchMark.Pass, "B02" to BenchMark.Fail, "B12" to BenchMark.Skip))
        val lines = r.trim().lines()
        assertEquals("LODESTONE BENCH REPORT fw=0.9.13 build=abc1234 pass=1 fail=1 skip=1 unrun=15", lines[0])
        assertEquals(19, lines.size)
        assertEquals("B01 PASS", lines[1])
        assertEquals("B02 FAIL", lines[2])
        assertEquals("B12 SKIP", lines[12])
        assertEquals("B18 UNRUN", lines[18])
    }

    @Test
    fun the_header_is_read_from_the_radios_firmware_line() {
        assertEquals("0.9.13" to "abc1234", parseBenchHeader("firmware version=0.9.13 build=abc1234 official=0 tx=1 bench=1"))
        assertNull(parseBenchHeader("mcu idcode=0x1"))
    }

    @Test
    fun there_are_eleven_recovery_checks_covering_the_recovery_plan() {
        assertEquals((1..11).map { "R%02d".format(it) }, recoveryChecks.map { it.id })
        assertTrue(recoveryChecks.all { it.steps.isNotBlank() && it.pass.isNotBlank() })
        val titles = recoveryChecks.joinToString(" ") { it.title.lowercase() }
        for (topic in listOf("cable", "full same-radio backup", "identity", "reconnect", "phone storage",
            "restore path", "stock restore", "independent wired recovery", "calibration", "redacted bench report")) {
            assertTrue("recovery checks miss $topic", titles.contains(topic))
        }
    }

    @Test
    fun the_recovery_report_counts_marks_and_names_unknown_telemetry() {
        val r = recoveryReport(
            "0.9.13", "abc1234",
            mapOf("R01" to BenchMark.Pass, "R02" to BenchMark.Fail, "R03" to BenchMark.Unknown),
            RecoveryTelemetry(),
        )
        val lines = r.trim().lines()
        assertEquals("LODESTONE RECOVERY REPORT fw=0.9.13 build=abc1234 pass=1 fail=1 skip=0 unrun=8 unknown=1", lines[0])
        assertEquals(
            "telemetry board=unknown jedec=unknown backup_bytes=unknown stock_restore_bytes=unknown recovery_path=unknown calibration=unknown uid=unknown",
            lines[1],
        )
        assertEquals(13, lines.size)
        assertEquals("R01 PASS", lines[2])
        assertEquals("R03 UNKNOWN", lines[4])
        assertEquals("R11 UNRUN", lines[12])
    }

    @Test
    fun recorded_telemetry_replaces_the_unknown_defaults() {
        val t = RecoveryTelemetry(
            board = "V2", jedec = "EF4016", backupBytes = "4194304", stockRestoreBytes = "4194304",
            recoveryPath = "/backups/radio-a", calibration = "ok", uid = "001122334455",
        )
        val line = recoveryReport("v", "b", emptyMap(), t).trim().lines()[1]
        assertEquals(
            "telemetry board=V2 jedec=EF4016 backup_bytes=4194304 stock_restore_bytes=4194304 recovery_path=/backups/radio-a calibration=ok uid=001122334455",
            line,
        )
    }

    @Test
    fun unknown_is_a_mark_of_its_own() {
        assertNotEquals(BenchMark.Unrun, BenchMark.Unknown)
        assertEquals("UNKNOWN", BenchMark.Unknown.word)
    }

    @Test
    fun the_repo_bench_list_remaining_pending_items_are_preloaded() {
        val fm = pendingChecks.single { it.id == "B31" }
        assertEquals("FM broadcast settings from the phone", fm.title)
        assertFalse(fm.needsTx)
        val tx = pendingChecks.single { it.id == "B32" }
        assertEquals("Transmit timeout at 300 s", tx.title)
        assertTrue(tx.needsTx)
        assertEquals(((19..27) + listOf(29, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47)).map { "B%02d".format(it) }, pendingChecks.map { it.id })
        assertTrue(pendingChecks.all { it.steps.isNotBlank() && it.pass.isNotBlank() })
        assertEquals(listOf("B20", "B21", "B32", "B35", "B36", "B37", "B39", "B40", "B41", "B43", "B44", "B45", "B46", "B47"), pendingChecks.filter { it.needsTx }.map { it.id })
        val titles = pendingChecks.joinToString("\n") { it.title.lowercase() }
        for (topic in listOf("stored message", "register changes", "dac control", "chirp", "contact log", "rad950", "live view", "bluetooth", "sstv receive", "fm broadcast", "timeout", "si4732", "hf band outlook", "shortwave guide", "ft8 transmit", "ssb voice", "drift", "agc")) {
            assertTrue("pending checks miss $topic", titles.contains(topic))
        }
    }

    @Test
    fun b40_is_a_pending_tx_pa_calibration_check() {
        val b40 = pendingChecks.single { it.id == "B40" }
        assertTrue(b40.needsTx)
        val text = (b40.title + " " + b40.steps + " " + b40.pass).lowercase()
        for (topic in listOf("dummy load", "wattmeter", "ptt", "3 s", "table", "supply", "temperature", "refus")) {
            assertTrue("B40 misses $topic: $text", text.contains(topic))
        }
    }

    @Test
    fun b41_is_a_pending_tx_hold_back_check() {
        val b41 = pendingChecks.single { it.id == "B41" }
        assertTrue(b41.needsTx)
        val text = (b41.title + " " + b41.steps + " " + b41.pass).lowercase()
        for (topic in listOf("hold back", "ptt", "transmit screen", "dummy load", "tx")) {
            assertTrue("B41 misses $topic: $text", text.contains(topic))
        }
    }

    @Test
    fun b43_to_b47_are_pending_tx_checks_into_a_dummy_load() {
        for (id in listOf("B43", "B44", "B45", "B46", "B47")) {
            val c = pendingChecks.single { it.id == id }
            assertTrue("$id must key the transmitter", c.needsTx)
            val text = (c.title + " " + c.steps + " " + c.pass).lowercase()
            for (topic in listOf("dummy load", "antenna")) {
                assertTrue("$id misses $topic: $text", text.contains(topic))
            }
        }
    }

    @Test
    fun b34_is_a_pending_non_tx_shortwave_guide_check() {
        val b34 = pendingChecks.single { it.id == "B34" }
        assertFalse(b34.needsTx)
        val text = (b34.title + " " + b34.steps + " " + b34.pass).lowercase()
        for (topic in listOf("shortwave guide", "wwv", "wwvh", "counter")) assertTrue("B34 misses $topic: $text", text.contains(topic))
    }

    @Test
    fun b39_is_a_pending_tx_ssb_voice_check_into_a_dummy_load() {
        val b39 = pendingChecks.single { it.id == "B39" }
        assertTrue(b39.needsTx)
        val text = (b39.title + " " + b39.steps + " " + b39.pass).lowercase()
        for (topic in listOf("ssb", "dummy load", "low", "antenna")) {
            assertTrue("B39 misses $topic: $text", text.contains(topic))
        }
    }

    @Test
    fun b29_is_a_pending_non_tx_sstv_receive_check() {
        val b29 = pendingChecks.single { it.id == "B29" }
        assertFalse(b29.needsTx)
        val text = (b29.title + " " + b29.steps + " " + b29.pass).lowercase()
        for (topic in listOf("martin m2", "scottie s2", "scottie dx", "pd50", "sstv")) {
            assertTrue("B29 misses $topic: $text", text.contains(topic))
        }
    }

    @Test
    fun b26_is_a_pending_non_tx_bluetooth_throughput_check() {
        val b26 = pendingChecks.single { it.id == "B26" }
        assertFalse(b26.needsTx)
        val text = (b26.title + " " + b26.steps + " " + b26.pass).lowercase()
        for (topic in listOf("bluetooth", "throughput", "byte count", "millisecond")) {
            assertTrue("B26 misses $topic: $text", text.contains(topic))
        }
        assertTrue("B26 must say the dump contents are never recorded", text.contains("never record"))
    }

    @Test
    fun throughput_bps_is_bytes_times_1000_over_the_duration() {
        assertEquals(BigInteger("1234"), throughputBps("1234", "1000"))
        assertEquals(BigInteger("0"), throughputBps("0", "500"))
        assertEquals(BigInteger("2500"), throughputBps("1000", "400"))
    }

    @Test
    fun throughput_bps_is_unknown_when_a_field_is_missing_or_invalid() {
        assertNull(throughputBps("", "1000"))
        assertNull(throughputBps("1000", ""))
        assertNull(throughputBps("abc", "1000"))
        assertNull(throughputBps("1000", "0"))
        assertNull(throughputBps("-1", "1000"))
        assertNull(throughputBps("1.5", "1000"))
    }

    @Test
    fun throughput_bps_does_not_overflow_on_a_huge_byte_count() {
        val huge = "9223372036854775807" // Long.MAX_VALUE: bytes * 1000 wraps in a Long.
        assertEquals(BigInteger(huge).multiply(BigInteger.valueOf(1000)), throughputBps(huge, "1"))
        assertNotEquals(BigInteger.valueOf(-1000L), throughputBps(huge, "1"))
        assertEquals(BigInteger("100000000000000000000"), throughputBps("100000000000000000", "1"))
    }

    @Test
    fun the_throughput_line_reports_unknown_for_missing_fields_and_values_for_valid_ones() {
        assertEquals("bluetooth_throughput bytes=unknown duration_ms=unknown bps=unknown", throughputReport(BluetoothThroughput()))
        assertEquals("bluetooth_throughput bytes=1000 duration_ms=400 bps=2500", throughputReport(BluetoothThroughput("1000", "400")))
        assertEquals("bluetooth_throughput bytes=007 duration_ms=400 bps=17", throughputReport(BluetoothThroughput("007", "400")))
        assertEquals("bluetooth_throughput bytes=1000 duration_ms=unknown bps=unknown", throughputReport(BluetoothThroughput("1000", "0")))
        assertEquals("bluetooth_throughput bytes=unknown duration_ms=400 bps=unknown", throughputReport(BluetoothThroughput("abc", "400")))
    }

    @Test
    fun a_dump_in_the_byte_field_is_never_reported() {
        val dump = "dump contents: N0CALL>APRS 146.520 sk-live-ABCDEFGH"
        assertEquals("bluetooth_throughput bytes=unknown duration_ms=unknown bps=unknown", throughputReport(BluetoothThroughput(dump, "")))
        assertFalse(throughputReport(BluetoothThroughput(dump, "1000")).contains("N0CALL"))
    }

    @Test
    fun there_are_ten_safe_checks_that_run_from_local_data() {
        assertEquals((1..10).map { "A%02d".format(it) }, safeChecks.map { it.id })
        assertTrue(safeChecks.all { it.steps.isNotBlank() && it.pass.isNotBlank() })
    }

    @Test
    fun safe_diagnostics_pass_on_a_connected_snapshot() {
        val s = BenchSnapshot(
            ready = true, firmware = "0.9.16", buildName = "tx-dry",
            batteryPercent = 87, batteryMv = 4012, gps = "fix", satellites = 8, transmitting = false,
            channels = 120, zones = 4, presets = 9, slots = 2, appVersion = "0.1.0",
        )
        val r = runSafeChecks(s)
        for (c in safeChecks) assertEquals("${c.id} marked ${r.marks[c.id]}", BenchMark.Pass, r.marks[c.id])
        assertTrue(r.measurements, r.measurements.contains("battery=87%/4012mV"))
        assertTrue(r.measurements, r.measurements.contains("gps=fix"))
        assertTrue(r.times.values.all { it >= 0L })
        assertFalse("A01 fixture leaked a path", r.evidence["A01"].orEmpty().contains("/home/"))
    }

    @Test
    fun safe_diagnostics_mark_missing_data_unavailable_not_failed() {
        val r = runSafeChecks(BenchSnapshot())
        assertEquals(BenchMark.Pass, r.marks["A01"])
        assertEquals(BenchMark.Pass, r.marks["A02"])
        for (id in listOf("A03", "A04", "A05", "A06", "A07", "A08", "A09")) {
            assertEquals("$id should be unavailable", BenchMark.Unknown, r.marks[id])
        }
        assertEquals(BenchMark.Fail, r.marks["A10"])
    }

    @Test
    fun share_report_redacts_telemetry_by_user_choice() {
        val t = RecoveryTelemetry(
            board = "V2", jedec = "EF4016", backupBytes = "4194304", stockRestoreBytes = "4194304",
            recoveryPath = "/backups/radio-a", calibration = "ok", uid = "00112233445566778899aabb",
        )
        val closed = shareReport("fw", "build", "app", emptyMap(), emptyMap(), emptyMap(), t, TelemetrySharing(), null, 0L)
        val closedTel = closed.trim().lines().first { it.startsWith("telemetry ") }
        assertTrue(closedTel, closedTel.contains("board=unknown"))
        assertTrue(closedTel, closedTel.contains("jedec=unknown"))
        assertTrue(closedTel, closedTel.contains("uid=unknown"))
        assertTrue(closedTel, closedTel.contains("backup_bytes=4194304"))
        assertTrue(closedTel, closedTel.contains("calibration=ok"))
        val open = shareReport("fw", "build", "app", emptyMap(), emptyMap(), emptyMap(), t, TelemetrySharing(hardwareIds = true), null, 0L)
        val openTel = open.trim().lines().first { it.startsWith("telemetry ") }
        assertTrue(openTel, openTel.contains("board=V2"))
        assertTrue(openTel, openTel.contains("jedec=EF4016"))
        assertTrue(openTel, openTel.contains("uid=unknown"))
        assertFalse(openTel, openTel.contains("00112233445566778899aabb"))
    }

    @Test
    fun included_telemetry_fields_are_scrubbed_not_raw() {
        val t = RecoveryTelemetry(board = "V2 sk-live-ABCDEFGHIJ user@host /opt/bench/run", jedec = "EF4016", backupBytes = "4194304", stockRestoreBytes = "4194304", recoveryPath = "/backups/radio-a", calibration = "ok")
        val text = shareReport("fw", "build", "app", emptyMap(), emptyMap(), emptyMap(), t, TelemetrySharing(hardwareIds = true), null, 0L)
        val tel = text.trim().lines().first { it.startsWith("telemetry ") }
        for (leak in listOf("sk-live-ABCDEFGHIJ", "user@host", "/opt/bench/run")) {
            assertFalse("telemetry leaked $leak: $tel", tel.contains(leak))
        }
        assertTrue(tel, tel.contains("[secret redacted]"))
        assertTrue(tel, tel.contains("jedec=EF4016"))
    }

    @Test
    fun share_report_carries_the_bluetooth_throughput_line() {
        val text = shareReport(
            "fw", "build", "app", emptyMap(), emptyMap(), emptyMap(),
            RecoveryTelemetry(), TelemetrySharing(), null, 0L,
            throughput = BluetoothThroughput("4096", "2000"),
        )
        assertTrue(text, text.contains("bluetooth_throughput bytes=4096 duration_ms=2000 bps=2048"))
    }

    @Test
    fun aClockInMillisecondsIsRecordedAsMilliseconds() {
        var now = 0L
        val r = runSafeChecks(BenchSnapshot(), clock = { now += 5; now })
        assertTrue("a check took no time", r.times.getValue("A03") >= 5L)
        assertTrue(r.times.values.all { it >= 0L })
    }

    @Test
    fun aValueWithAnInlineSlashIsNotAPath() {
        val out = safeBenchText("bands VHF/UHF ratio 1/2 /opt/bench/run")
        assertTrue(out, out.contains("VHF/UHF"))
        assertTrue(out, out.contains("1/2"))
        assertFalse(out, out.contains("/opt/bench/run"))
    }

    @Test
    fun anUnexpectedGpsWordFailsInsteadOfPassing() {
        val s = BenchSnapshot(ready = true, firmware = "0.9.16", buildName = "receive", gps = "sideways", satellites = 3)
        assertEquals(BenchMark.Fail, runSafeChecks(s).marks["A06"])
    }

    @Test
    fun network_identifiers_are_scrubbed_before_they_are_shared() {
        val dirty = "mac AA:BB:CC:DD:EE:FF uuid 550e8400-e29b-41d4-a716-446655440000 host switch.example.net ip 192.0.2.10"
        val out = safeBenchText(dirty)
        for (leak in listOf("AA:BB:CC:DD:EE:FF", "550e8400-e29b-41d4-a716-446655440000", "550e8400", "e29b", "446655440000", "switch.example.net", "192.0.2.10")) {
            assertFalse("evidence leaked $leak: $out", out.contains(leak))
        }
        assertTrue(out, out.contains("[host redacted]"))
        assertTrue(out, out.contains("[id redacted]"))
        self_check_inline_values_survive(out)
    }

    private fun self_check_inline_values_survive(out: String) {
        val values = safeBenchText("bands VHF/UHF ratio 1/2 version 0.9.16")
        assertTrue(values, values.contains("VHF/UHF"))
        assertTrue(values, values.contains("1/2"))
        assertTrue(values, values.contains("0.9.16"))
        assertTrue(out, out.isNotBlank())
    }

    @Test
    fun evidence_is_scrubbed_before_it_is_shared() {
        val dirty = "token=sk-live-ABCDEFGHIJ user@host /opt/bench/run https://h.test uid=0011223344556677 caller N0CALL"
        val out = safeBenchText(dirty)
        for (leak in listOf("sk-live-ABCDEFGHIJ", "user@host", "/opt/bench/run", "https://h.test", "0011223344556677", "N0CALL")) {
            assertFalse("evidence leaked $leak: $out", out.contains(leak))
        }
        assertTrue(out, out.contains("[secret redacted]"))
        assertTrue(out, out.contains("[callsign redacted]"))
    }

    @Test
    fun safe_report_carries_version_test_ids_timings_and_measurements() {
        val s = BenchSnapshot(
            ready = true, firmware = "0.9.16", buildName = "receive", batteryPercent = 50, batteryMv = 3900,
            gps = "searching", satellites = 3, channels = 10, zones = 1, presets = 2, slots = 2,
        )
        val text = safeReport("0.1.0", runSafeChecks(s), 9L)
        val lines = text.trim().lines()
        assertTrue(lines[0], lines[0].startsWith("LODESTONE SAFE DIAGNOSTICS app=0.1.0"))
        assertTrue(lines[0], lines[0].contains("elapsed=9s"))
        assertTrue(lines[1], lines[1].startsWith("measurements "))
        assertEquals(safeChecks.size + 2, lines.size)
        assertTrue(text, text.contains("A01 PASS time="))
    }

    @Test
    fun pending_report_lists_every_pending_check_with_timings() {
        val text = pendingReport("fw", "build", mapOf("B19" to BenchMark.Pass), mapOf("B19" to 5L), mapOf("B19" to "manual pass"))
        val lines = text.trim().lines()
        assertEquals("LODESTONE PENDING REPORT fw=fw build=build pass=1 fail=0 skip=0 unrun=${pendingChecks.size - 1} unknown=0", lines[0])
        assertEquals(pendingChecks.size + 2, lines.size)
        assertEquals("B19 PASS time=5s evidence=manual pass", lines[1])
        assertEquals("B25 UNRUN", lines[7])
        assertEquals("B26 UNRUN", lines[8])
        assertEquals("B27 UNRUN", lines[9])
        assertEquals("B29 UNRUN", lines[10])
        assertEquals("B31 UNRUN", lines[11])
        assertEquals("B32 UNRUN", lines[12])
        assertEquals("B33 UNRUN", lines[13])
        assertEquals("B34 UNRUN", lines[14])
        assertEquals("B35 UNRUN", lines[15])
        assertEquals("B36 UNRUN", lines[16])
        assertEquals("B37 UNRUN", lines[pendingChecks.indexOfFirst { it.id == "B37" } + 1])
        assertEquals("B38 UNRUN", lines[pendingChecks.indexOfFirst { it.id == "B38" } + 1])
        assertEquals("B39 UNRUN", lines[pendingChecks.indexOfFirst { it.id == "B39" } + 1])
        assertEquals("B41 UNRUN", lines[pendingChecks.indexOfFirst { it.id == "B41" } + 1])
        assertEquals("B42 UNRUN", lines[pendingChecks.indexOfFirst { it.id == "B42" } + 1])
        assertEquals("bluetooth_throughput bytes=unknown duration_ms=unknown bps=unknown", lines[pendingChecks.size + 1])
    }

    @Test
    fun an_unknown_pending_check_is_counted_in_the_header_and_kept_in_the_rows() {
        val text = pendingReport("fw", "build", mapOf("B24" to BenchMark.Unknown))
        val lines = text.trim().lines()
        assertEquals("LODESTONE PENDING REPORT fw=fw build=build pass=0 fail=0 skip=0 unrun=${pendingChecks.size - 1} unknown=1", lines[0])
        assertEquals(pendingChecks.size + 2, lines.size)
        assertEquals(pendingChecks.size + 1, lines.drop(1).size)
        assertEquals("B24 UNKNOWN", lines[6])
        assertEquals("B26 UNRUN", lines[8])
        assertEquals("B27 UNRUN", lines[9])
        assertEquals("B29 UNRUN", lines[10])
        assertEquals("B31 UNRUN", lines[11])
        assertEquals("B32 UNRUN", lines[12])
        assertEquals("B33 UNRUN", lines[13])
        assertEquals("B34 UNRUN", lines[14])
        assertEquals("B35 UNRUN", lines[15])
        assertEquals("B36 UNRUN", lines[16])
        assertEquals("B37 UNRUN", lines[17])
        assertEquals("B38 UNRUN", lines[18])
        assertEquals("B39 UNRUN", lines[19])
    }

    @Test
    fun the_pending_report_carries_the_recorded_bluetooth_throughput() {
        val text = pendingReport("fw", "build", emptyMap(), throughput = BluetoothThroughput("2048", "1000"))
        val lines = text.trim().lines()
        assertEquals("bluetooth_throughput bytes=2048 duration_ms=1000 bps=2048", lines.last())
    }
}
