// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.protocol.Rad950Attempt
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class Rad950ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun moreMenuReachesRad950ScreenAndControlsRadioCalibrationAndTelemetry() {
        val radio = MockRadio()
        radio.rad950Attempts.add(Rad950Attempt(1700000000L, 1699999999L, 0, 1, Short.MIN_VALUE.toInt(), Byte.MIN_VALUE.toInt(), 1, 1, 0, 0, 0))
        radio.rad950Attempts.add(Rad950Attempt(1700000010L, 1700000009L, 0, 2, -240, -10, 1, 1, 1, 1, 0))
        radio.rad950TotalAttempts = 2L

        val transport = MockTransport(radio)
        lateinit var session: RadioSession

        rule.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            session = remember {
                RadioSession(transport, scope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000).also { s ->
                    scope.launch { s.connect("00:00:00:00:00:01") }
                }
            }
            val conn by session.connection.collectAsState()
            val rad950 by session.rad950.collectAsState()
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            val actions = remember(session, scope) {
                object : AppActions() {
                    override fun refreshRad950() { scope.launch { session.refreshRad950() } }
                    override fun setRad950Offset(offsetMs: Int) { scope.launch { session.applyRad950Offset(offsetMs) } }
                    override fun resetRad950Offset() { scope.launch { session.applyRad950Offset(0) } }
                    override fun clearRad950Telemetry() { scope.launch { session.resetRad950Telemetry() } }
                }
            }
            LodestoneTheme(false) {
                AppContent(
                    ui = AppUiState(connection = conn, rad950 = rad950),
                    nav = nav,
                    onNav = { nav = it },
                    a = actions,
                )
            }
        }

        rule.waitUntil(timeoutMillis = 5_000) {
            session.connection.value.stage == Stage.Ready
        }

        // Open More -> RAD950 Calibration through real AppContent navigation.
        rule.onNodeWithTag("more-Rad950").performScrollTo().performClick()
        rule.onNodeWithTag("screen-rad950").assertIsDisplayed()

        // Verify initial GET + TELEMETRY round-trip populated UI from MockRadio.
        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithTag("rad950-attempt-0").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("rad950-cal-state").assertIsDisplayed()
        rule.onNodeWithText("Uncalibrated (UNCAL)").assertIsDisplayed()
        rule.onNodeWithTag("rad950-attempt-0").assertIsDisplayed()
        rule.onNodeWithTag("rad950-attempt-1").assertIsDisplayed()

        // Set a valid calibration offset and confirm radio reply + UI update.
        rule.onNodeWithTag("rad950-offset-input").performScrollTo().performTextInput("240")
        rule.onNodeWithTag("rad950-set-offset").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            radio.rad950OffsetMs == 240 && session.rad950.value.status?.offsetMs == 240
        }
        rule.onNodeWithText("Calibrated").assertIsDisplayed()
        rule.onNodeWithText("240 ms").assertIsDisplayed()

        // Negative offset entered directly into the text field works on signed keyboardType.Text.
        rule.onNodeWithTag("rad950-offset-input").performScrollTo().performTextClearance()
        rule.onNodeWithTag("rad950-offset-input").performTextInput("-500")
        rule.onNodeWithTag("rad950-set-offset").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            radio.rad950OffsetMs == -500 && session.rad950.value.status?.offsetMs == -500
        }
        rule.onNodeWithText("Calibrated").assertIsDisplayed()
        rule.onNodeWithText("-500 ms").assertIsDisplayed()

        // Sign toggle control allows negative offsets even on numeric-only software IMEs.
        rule.onNodeWithTag("rad950-offset-input").performScrollTo().performTextClearance()
        rule.onNodeWithTag("rad950-offset-input").performTextInput("320")
        rule.onNodeWithTag("rad950-toggle-sign").performClick()
        rule.onNodeWithTag("rad950-set-offset").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            radio.rad950OffsetMs == -320 && session.rad950.value.status?.offsetMs == -320
        }
        rule.onNodeWithText("-320 ms").assertIsDisplayed()

        // Out-of-bounds negative and positive inputs must fail locally without modifying MockRadio.
        rule.onNodeWithTag("rad950-offset-input").performScrollTo().performTextClearance()
        rule.onNodeWithTag("rad950-offset-input").performTextInput("-2500")
        rule.onNodeWithTag("rad950-set-offset").performScrollTo().performClick()
        rule.onNodeWithTag("rad950-error").performScrollTo().assertIsDisplayed()
        assertEquals(-320, radio.rad950OffsetMs)

        rule.onNodeWithTag("rad950-offset-input").performScrollTo().performTextClearance()
        rule.onNodeWithTag("rad950-offset-input").performTextInput("2500")
        rule.onNodeWithTag("rad950-set-offset").performScrollTo().performClick()
        rule.onNodeWithTag("rad950-error").performScrollTo().assertIsDisplayed()
        assertEquals(-320, radio.rad950OffsetMs)

        // Reset back to 0 (UNCAL).
        rule.onNodeWithTag("rad950-reset-offset").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            radio.rad950OffsetMs == 0 && session.rad950.value.status?.offsetMs == 0
        }
        rule.onNodeWithText("Uncalibrated (UNCAL)").assertIsDisplayed()

        // Clear telemetry ring through UI button and verify radio cleared.
        rule.onNodeWithTag("rad950-clear-telemetry").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            radio.rad950Attempts.isEmpty() && session.rad950.value.attempts.isEmpty()
        }
        rule.onNodeWithTag("rad950-telemetry-empty").performScrollTo().assertIsDisplayed()
        assertTrue(radio.rad950Attempts.isEmpty())
    }

    private fun waitIdleUntil(cond: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            cond()
        }
    }

    @Test
    fun appViewModelActionsRoundTripRad950InDemoMode() {
        AppPrefs(rule.activity.application).dailyCheck = false
        lateinit var vm: AppViewModel
        rule.setContent {
            vm = remember { AppViewModel(rule.activity.application) }
            val ui by vm.ui.collectAsState()
            var nav by remember { mutableStateOf(Nav()) }
            LodestoneTheme(false) {
                AppContent(ui, nav, { nav = it }, vm.actions)
            }
        }
        rule.waitForIdle()
        vm.actions.setDemo(true)
        vm.actions.scan()
        waitIdleUntil { vm.ui.value.connection.devices.isNotEmpty() }
        val firstDev = vm.ui.value.connection.devices.first()
        vm.actions.connect(firstDev, LinkMode.Link)
        waitIdleUntil { vm.ui.value.connection.stage == Stage.Ready }

        rule.onNodeWithTag("tab-More").performClick()
        rule.onNodeWithTag("more-Rad950").performScrollTo().performClick()
        rule.onNodeWithTag("screen-rad950").assertIsDisplayed()
        waitIdleUntil { vm.ui.value.rad950.status != null && !vm.ui.value.rad950.busy }
        assertEquals(0, vm.ui.value.rad950.status!!.offsetMs)

        vm.actions.setRad950Offset(-320)
        waitIdleUntil { vm.ui.value.rad950.status?.offsetMs == -320 && !vm.ui.value.rad950.busy }
        assertTrue(vm.ui.value.rad950.status!!.calibrated)

        vm.actions.resetRad950Offset()
        waitIdleUntil { vm.ui.value.rad950.status?.offsetMs == 0 && !vm.ui.value.rad950.busy }

        vm.actions.clearRad950Telemetry()
        waitIdleUntil { !vm.ui.value.rad950.busy && vm.ui.value.rad950.message == "Telemetry ring cleared." }
    }
}
