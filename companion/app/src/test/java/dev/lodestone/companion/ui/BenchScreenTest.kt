// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Hello
import dev.lodestone.companion.protocol.Info
import dev.lodestone.companion.data.StorageProbe
import dev.lodestone.companion.data.benchChecks
import dev.lodestone.companion.data.pendingChecks
import dev.lodestone.companion.data.recoveryChecks
import dev.lodestone.companion.data.safeChecks
import dev.lodestone.companion.data.TX_SAFETY
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.Device
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class BenchScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun a_mark_is_recorded_and_the_shared_report_carries_it() {
        var shared = ""
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), share = { shared = it }) } }
        rule.onNodeWithTag("bench-B03-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B03-mark").assertTextEquals("Mark: PASS")
        rule.onNodeWithTag("bench-B12-FAIL").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        val lines = shared.trim().lines()
        assertTrue(lines[0], lines[0].startsWith("LODESTONE BENCH REPORT fw=unknown build=unknown pass=1 fail=1 skip=0 unrun=16"))
        assertEquals("B03 PASS", lines[3])
        assertEquals("B12 FAIL", lines[12])
    }

    @Test fun a_transmit_card_shows_the_fixed_safety_line() {
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), {}) } }
        for (id in listOf("B12", "B13", "B32", "B47")) {
            rule.onNodeWithTag("bench-$id-safety").performScrollTo().assertTextContains(TX_SAFETY, substring = true)
        }
    }

    @Test fun regular_bench_screen_offers_the_phone_storage_check() {
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), {}) } }
        rule.onNodeWithTag("bench-storage-result").assertTextContains("free=unknown", substring = true)
        rule.onNodeWithTag("bench-storage-measure").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-result").assertTextContains("required=unknown", substring = true)
    }

    @Test fun phone_storage_is_measured_on_demand_and_fails_closed() {
        val ui = AppUiState(
            connection = ConnectionUi(device = Device("radio-a", "Radio A", -50),
                info = Info("1.2.3", 1, 1, 1, "N0CALL", false, "uid-a")),
        )
        rule.setContent { LodestoneTheme(false) {
            BenchScreen(ui, {}, clock = { 0L }, storage = StorageProbe { 700L })
        } }
        rule.onNodeWithTag("bench-storage-result").assertTextContains("free=unknown", substring = true)
        rule.onNodeWithTag("bench-tel-backup_bytes").performScrollTo().performTextInput("500")
        rule.onNodeWithTag("bench-tel-uid").performScrollTo().performTextInput("uid-a")
        rule.onNodeWithTag("bench-storage-measure").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-result").assertTextContains("free=700", substring = true)
        rule.onNodeWithTag("bench-storage-result").assertTextContains("required=1000", substring = true)
        rule.onNodeWithTag("bench-storage-result").assertTextContains("not_enough_space", substring = true)
    }

    @Test fun phone_storage_eligibility_requires_identity_path_recovery_and_consent() {
        val ui = AppUiState(
            connection = ConnectionUi(device = Device("radio-a", "Radio A", -50),
                info = Info("1.2.3", 1, 1, 1, "N0CALL", false, "uid-a")),
        )
        rule.setContent { LodestoneTheme(false) {
            BenchScreen(ui, {}, clock = { 0L }, storage = StorageProbe { 1000L })
        } }
        rule.onNodeWithTag("bench-tel-backup_bytes").performScrollTo().performTextInput("500")
        rule.onNodeWithTag("bench-storage-measure").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-result").assertTextContains("identity_mismatch", substring = true)
        rule.onNodeWithTag("bench-tel-uid").performScrollTo().performTextInput("uid-a")
        rule.onNodeWithTag("bench-storage-measure").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-result").assertTextContains("restore_path_unverified", substring = true)
        rule.onNodeWithTag("bench-storage-path").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-recovery").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-consent").performScrollTo().performClick()
        rule.onNodeWithTag("bench-storage-result").assertTextContains("eligible", substring = true)
    }

    @Test fun a_recovery_mark_and_local_telemetry_ride_in_the_shared_report() {
        var shared = ""
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), share = { shared = it }) } }
        rule.onNodeWithTag("bench-R01-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-R03-UNKNOWN").performScrollTo().performClick()
        rule.onNodeWithTag("bench-R03-mark").assertTextEquals("Mark: UNKNOWN")
        rule.onNodeWithTag("bench-tel-board").performScrollTo().performTextInput("V2")
        rule.onNodeWithTag("bench-tel-backup_bytes").performScrollTo().performTextInput("4194304")
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        val lines = shared.trim().lines()
        assertTrue(lines[0], lines[0].startsWith("LODESTONE BENCH REPORT fw=unknown build=unknown pass=0 fail=0 skip=0 unrun=18"))
        val recovery = lines.indexOfFirst { it.startsWith("LODESTONE RECOVERY REPORT") }
        assertTrue("no recovery report in: $shared", recovery > 0)
        assertTrue(lines[recovery], lines[recovery].contains("pass=1 fail=0 skip=0 unrun=9 unknown=1"))
        assertTrue(lines[recovery + 1], lines[recovery + 1].contains("board=V2"))
        assertTrue(lines[recovery + 1], lines[recovery + 1].contains("backup_bytes=4194304"))
        assertTrue(lines[recovery + 1], lines[recovery + 1].contains("jedec=unknown"))
        assertEquals("R01 PASS", lines[recovery + 2])
        assertEquals("R03 UNKNOWN", lines[recovery + 4])
    }

    @Test fun run_bench_tests_marks_safe_checks_and_leaves_manual_pending() {
        rule.setContent {
            LodestoneTheme(false) {
                BenchScreen(
                    AppUiState(connection = ConnectionUi(stage = Stage.Ready, hello = Hello(1, 128, true, "0.9.16", 2, 0))),
                    share = { },
                    clock = { 0L },
                )
            }
        }
        rule.onNodeWithTag("bench-run").performScrollTo().performClick()
        rule.onNodeWithTag("bench-A03-mark").assertTextEquals("Mark: PASS")
        rule.onNodeWithTag("bench-A04-mark").assertTextEquals("Mark: PASS")
        rule.onNodeWithTag("bench-A05-mark").assertTextEquals("Mark: UNKNOWN")
        rule.onNodeWithTag("bench-B01-mark").assertTextEquals("Mark: UNRUN")
        rule.onNodeWithTag("bench-B19-mark").assertTextEquals("Mark: UNRUN")
        rule.onNodeWithTag("bench-R01-mark").assertTextEquals("Mark: UNRUN")
        rule.onNodeWithTag("bench-summary").performScrollTo().assertTextContains("Unknown 5", substring = true)
    }

    @Test fun start_records_manual_time_and_the_share_report_carries_it() {
        var shared = ""
        var now = 0L
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), { shared = it }, clock = { now }) } }
        rule.onNodeWithTag("bench-B01-start").performScrollTo().performClick()
        now = 42_000
        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 42s")
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("B01 PASS time=42s"))
    }

    @Test fun uid_never_leaves_even_when_other_identifiers_are_shared() {
        var shared = ""
        val uid = "00112233445566778899aabb"
        rule.setContent {
            LodestoneTheme(false) {
                BenchScreen(
                    AppUiState(connection = ConnectionUi(info = Info("0.9.16", 120, 4, 9, "N0CALL", false, uid))),
                    share = { shared = it },
                    clock = { 0L },
                )
            }
        }
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertFalse(shared, shared.contains(uid))
        assertTrue(shared, shared.contains("uid=unknown"))
    }

    @Test fun marks_and_timing_survive_leaving_and_reopening_the_screen() {
        var now = 0L
        var open by mutableStateOf(true)
        val ui = AppUiState(connection = ConnectionUi(device = Device("radio-a", "Radio A", -50)))
        rule.setContent { LodestoneTheme(false) { if (open) BenchScreen(ui, {}, clock = { now }) else Text("away") } }
        rule.onNodeWithTag("bench-B01-start").performScrollTo().performClick()
        now = 30_000
        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 30s")
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        rule.runOnUiThread { open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-mark").performScrollTo().assertTextEquals("Mark: PASS")
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 30s")
        rule.onNodeWithTag("bench-summary").assertTextContains("Pass 1", substring = true)
    }

    @Test fun switching_radios_resets_marks_timing_evidence_and_consent() {
        var now = 0L
        var open by mutableStateOf(true)
        var device by mutableStateOf("radio-a")
        var shared = ""
        rule.setContent {
            LodestoneTheme(false) {
                if (open) BenchScreen(
                    AppUiState(
                        connection = ConnectionUi(
                            stage = Stage.Ready,
                            hello = Hello(1, 128, true, "0.9.16", 2, 0),
                            device = Device(device, "Radio", -50),
                        )
                    ),
                    share = { shared = it },
                    clock = { now },
                ) else Text("away")
            }
        }
        rule.onNodeWithTag("bench-B01-start").performScrollTo().performClick()
        now = 40_000
        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 40s")
        rule.onNodeWithTag("bench-tel-board").performScrollTo().performTextInput("V2")
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share-ids").assertIsOn()

        // The same firmware on another radio: nothing from the first may carry over.
        rule.runOnUiThread { device = "radio-b" }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-mark").performScrollTo().assertTextEquals("Mark: UNRUN")
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 0s")
        rule.onNodeWithTag("bench-share-ids").performScrollTo().assertIsOff()
        rule.onNodeWithTag("bench-note").assertTextContains("Pending checks are preloaded", substring = true)
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertFalse(shared, shared.contains("board=V2"))
        assertTrue(shared, shared.contains("board=unknown"))

        // Reopening the second radio keeps its own (empty) session.
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        rule.runOnUiThread { open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-mark").performScrollTo().assertTextEquals("Mark: UNRUN")

        // Back to the first radio restores its own session.
        rule.runOnUiThread { device = "radio-a" }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-mark").performScrollTo().assertTextEquals("Mark: PASS")
        rule.onNodeWithTag("bench-B01-time").assertTextEquals("Time: 40s")
    }

    @Test fun typed_telemetry_survives_reopen_but_consent_must_be_given_again() {
        var open by mutableStateOf(true)
        var shared = ""
        val ui = AppUiState(connection = ConnectionUi(device = Device("radio-a", "Radio A", -50)))
        rule.setContent { LodestoneTheme(false) { if (open) BenchScreen(ui, { shared = it }, clock = { 0L }) else Text("away") } }
        rule.onNodeWithTag("bench-tel-board").performScrollTo().performTextInput("V2")
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share-ids").assertIsOn()
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        rule.runOnUiThread { open = true }
        rule.waitForIdle()

        // The hand-typed value stays local to this radio; the consent does not carry over.
        rule.onNodeWithTag("bench-share-ids").performScrollTo().assertIsOff()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("board=unknown"))
        assertFalse(shared, shared.contains("board=V2"))

        // One explicit opt-in after reopening shares the retained value.
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("board=V2"))
   }

    @Test fun sharing_consent_resets_when_the_screen_is_left_and_reopened() {
        var open by mutableStateOf(true)
        val ui = AppUiState(connection = ConnectionUi(device = Device("radio-a", "Radio A", -50)))
        rule.setContent { LodestoneTheme(false) { if (open) BenchScreen(ui, {}, clock = { 0L }) else Text("away") } }
        rule.onNodeWithTag("bench-share-ids").performScrollTo().performClick()
        rule.onNodeWithTag("bench-share-ids").assertIsOn()
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        rule.runOnUiThread { open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share-ids").performScrollTo().assertIsOff()
    }

    @Test fun the_summary_shows_the_total_number_of_checks() {
        var open by mutableStateOf(true)
        val ui = AppUiState(connection = ConnectionUi(device = Device("radio-a", "Radio A", -50)))
        rule.setContent { LodestoneTheme(false) { if (open) BenchScreen(ui, {}, clock = { 0L }) else Text("away") } }
        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        val total = safeChecks.size + benchChecks.size + pendingChecks.size + recoveryChecks.size
        assertEquals(total, safeChecks.size + benchChecks.size + pendingChecks.size + recoveryChecks.size)
        rule.onNodeWithTag("bench-summary").performScrollTo().assertTextContains("Total $total", substring = true)
        rule.onNodeWithTag("bench-B31-mark").performScrollTo().assertTextEquals("Mark: UNRUN")
    }

    @Test fun a_pending_check_can_record_unknown_not_just_fail() {
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), {}, clock = { 0L }) } }
        rule.onNodeWithTag("bench-B24-UNKNOWN").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B24-mark").performScrollTo().assertTextEquals("Mark: UNKNOWN")
        rule.onNodeWithTag("bench-summary").performScrollTo().assertTextContains("Unknown 1", substring = true)
    }

    @Test fun b26_throughput_is_recorded_and_shared_with_computed_bps() {
        var shared = ""
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), { shared = it }, clock = { 0L }) } }
        rule.onNodeWithTag("bench-tel-throughput_bytes").performScrollTo().performTextInput("2048")
        rule.onNodeWithTag("bench-tel-throughput_ms").performScrollTo().performTextInput("1000")
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("bluetooth_throughput bytes=2048 duration_ms=1000 bps=2048"))
    }

    @Test fun b26_missing_or_invalid_throughput_reads_unknown() {
        var shared = ""
        val ui = AppUiState(connection = ConnectionUi(device = Device("radio-a", "Radio A", -50)))
        rule.setContent { LodestoneTheme(false) { BenchScreen(ui, { shared = it }, clock = { 0L }) } }
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("bytes=unknown duration_ms=unknown bps=unknown"))
        rule.onNodeWithTag("bench-tel-throughput_bytes").performScrollTo().performTextInput("abc")
        rule.onNodeWithTag("bench-tel-throughput_ms").performScrollTo().performTextInput("0")
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, !shared.contains("bytes=abc"))
        assertTrue(shared, shared.contains("bytes=unknown duration_ms=unknown bps=unknown"))
    }

    @Test fun b26_throughput_survives_reopen_and_resets_on_radio_change() {
        var open by mutableStateOf(true)
        var device by mutableStateOf("radio-a")
        var shared = ""
        rule.setContent {
            LodestoneTheme(false) {
                if (open) BenchScreen(
                    AppUiState(connection = ConnectionUi(device = Device(device, "Radio", -50))),
                    share = { shared = it },
                    clock = { 0L },
                ) else Text("away")
            }
        }
        rule.onNodeWithTag("bench-tel-throughput_bytes").performScrollTo().performTextInput("4096")
        rule.onNodeWithTag("bench-tel-throughput_ms").performScrollTo().performTextInput("2000")
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        rule.runOnUiThread { open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("bytes=4096 duration_ms=2000 bps=2048"))

        rule.runOnUiThread { device = "radio-b" }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertTrue(shared, shared.contains("bytes=unknown duration_ms=unknown bps=unknown"))
    }

    private class FailingBenchIo : dev.lodestone.companion.data.BenchStoreIo {
        override fun load(key: String): String? = null
        override fun save(key: String, json: String): Boolean = false
        override fun clear(key: String) {}
    }

    @Test fun read_before_and_after_capture_the_radios_readback() {
        rule.setContent {
            LodestoneTheme(false) {
                BenchScreen(
                    AppUiState(), {}, clock = { 0L },
                    readTelemetry = { "firmware version=0.9.16 build=tx\npower mv=4012 pct=87" },
                )
            }
        }
        rule.onNodeWithTag("bench-B01-before-button").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-before").assertTextContains("firmware=0.9.16", substring = true)
        rule.onNodeWithTag("bench-B01-before").assertTextContains("battery_mv=4012", substring = true)
        rule.onNodeWithTag("bench-B01-after-button").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("bench-B01-after").assertTextContains("battery_pct=87", substring = true)
    }

    @Test fun a_failed_write_is_shown() {
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), {}, clock = { 0L }, io = FailingBenchIo()) } }
        rule.waitForIdle()
        rule.onNodeWithTag("bench-persist-warning").assertTextContains("could not be written", substring = true)
    }

    @Test fun clear_asks_first_then_forgets_the_marks_and_notes() {
        rule.setContent { LodestoneTheme(false) { BenchScreen(AppUiState(), {}, clock = { 0L }) } }
        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        rule.onNodeWithTag("bench-B01-note").performScrollTo().performTextInput("remember")
        rule.onNodeWithTag("bench-clear").performScrollTo().performClick()
        rule.onNodeWithTag("bench-clear-confirm").assertTextEquals("Clear")
        rule.onNodeWithTag("bench-clear-confirm").performClick()
        rule.onNodeWithTag("bench-B01-mark").performScrollTo().assertTextEquals("Mark: UNRUN")
    }

    @Test fun share_sends_the_saved_file_until_the_marks_change() {
        var sharedText = ""
        var files = 0
        val saver = BenchSaver { _, _, done -> done(Uri.parse("content://test/bench.json")) }
        rule.setContent {
            LodestoneTheme(false) {
                BenchScreen(
                    AppUiState(), share = { sharedText = it }, clock = { 0L },
                    shareFile = { files++ }, saver = saver,
                )
            }
        }
        rule.onNodeWithTag("bench-save").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertEquals(1, files)
        assertEquals("", sharedText)

        rule.onNodeWithTag("bench-B01-PASS").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertEquals(1, files)
        assertTrue(sharedText, sharedText.startsWith("LODESTONE BENCH REPORT"))
        rule.onNodeWithTag("bench-save-message").assertTextContains("Changed since the last save", substring = true)

        rule.onNodeWithTag("bench-save").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("bench-share").performScrollTo().performClick()
        assertEquals(2, files)
    }
}
