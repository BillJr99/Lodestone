// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.AprsSettings
import dev.lodestone.companion.protocol.GeneralSettings
import dev.lodestone.companion.protocol.RadioSettings
import dev.lodestone.companion.protocol.Requests
import dev.lodestone.companion.protocol.SettingWhat
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The settings editor, from what a person types to the record that goes to the radio. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class RadioSettingsScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private open class Radio(f5k: Int = 0) : AppActions() {
        val aprs = AprsSettings.parse(Requests.aprsRecordDefaults()).copy(f5k = f5k).encode()
        val written = ArrayList<Pair<Int, ByteArray>>()
        override fun sessionId() = 1L
        override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
            SettingWhat.SETTINGS -> ByteArray(439).also { it[GeneralSettings.REGION_AT] = 1 }
            SettingWhat.APRS -> aprs
            else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
        }
        override suspend fun writeSettingRecord(session: Long, what: Int, record: ByteArray, region: Int?): String? {
            written += what to record
            return null
        }
    }

    private fun show(radio: AppActions) {
        rule.setContent { LodestoneTheme(false) { RadioSettingsScreen(ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link), radio) } }
        rule.waitForIdle()
    }

    private fun type(label: String, text: String) {
        rule.onNode(hasSetTextAction() and hasText(label, substring = true)).performScrollTo().performTextReplacement(text)
    }

    private fun saveAprs() {
        rule.onNodeWithTag("settings-save-aprs").performScrollTo().performClick()
        rule.waitForIdle()
    }

    /** H1: the US APRS frequency. 144.385 went to the radio, and every beacon with it. */
    @Test fun typing144Point39SavesExactlyThat() {
        val radio = Radio()
        show(radio)
        type("Frequency MHz", "144.39")
        saveAprs()
        assertEquals(28_878, AprsSettings.parse(radio.written.single().second).f5k)
    }

    /** H1: the field was not touched, only the comment. */
    @Test fun savingAnotherFieldDoesNotMoveTheFrequency() {
        val radio = Radio(f5k = 28_915)
        show(radio)
        type("Comment", "hello")
        saveAprs()
        val saved = AprsSettings.parse(radio.written.single().second)
        assertEquals("hello", saved.commentText())
        assertEquals("144.575 MHz", 28_915, saved.f5k)
    }

    @Test fun aFrequencyBetweenTwoStepsIsRefusedWithTheReason() {
        val radio = Radio()
        show(radio)
        type("Frequency MHz", "144.3925")
        saveAprs()
        assertTrue("nothing is written", radio.written.isEmpty())
        rule.onNodeWithTag("settings-note").performScrollTo().assertTextContains("5 kHz step", substring = true)
    }

    /** L4: while one save is on its way, no group can start another. */
    @Test fun aRunningSaveHoldsEverySaveButton() {
        val gate = CompletableDeferred<Unit>()
        val radio = object : Radio() {
            override suspend fun writeSettingRecord(session: Long, what: Int, record: ByteArray, region: Int?): String? {
                gate.await()
                return super.writeSettingRecord(session, what, record, region)
            }
        }
        show(radio)
        val buttons = listOf("Save watch and battery", "Save message sound", "Save APRS settings", "Save GPS and time", "Save display", "Save callsign", "Save timeout", "Save system", "Save FM broadcast")
        rule.onNodeWithText("Save display").performScrollTo().performClick()
        rule.waitForIdle()
        for (b in buttons) rule.onNodeWithText(b).assertIsNotEnabled()
        rule.onNodeWithText("Save callsign").performScrollTo().performClick()
        gate.complete(Unit)
        rule.waitForIdle()
        for (b in buttons) rule.onNodeWithText(b).assertIsEnabled()
        assertEquals(1, radio.written.size)
    }

    /** The radio's record is read again before a save, so a change made there since the screen loaded is kept. */
    @Test fun aChangeOnTheRadioSurvivesSavingAnFmField() {
        val radio = object : Radio() {
            var theme = 3
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> ByteArray(439).also {
                    it[GeneralSettings.REGION_AT] = 1
                    it[GeneralSettings.THEME_AT] = theme.toByte()
                }
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        radio.theme = 5 // changed on the radio after the screen read it
        rule.onNodeWithText("100 kHz").performScrollTo().performClick()
        rule.onNodeWithText("Save FM broadcast").performScrollTo().performClick()
        rule.waitForIdle()
        val saved = radio.written.single().second
        assertEquals(5, saved[GeneralSettings.THEME_AT].toInt() and 0xFF)
        assertEquals(1, saved[GeneralSettings.FM_STEP_AT].toInt() and 0xFF)
    }

    /**
     * H1: each field is keyed on its own value, so a save of another SETTINGS group (which refreshes
     * the merged general record) does not leave an untouched field holding the screen's old value.
     */
    @Test fun savingAnotherSettingsGroupDoesNotPutTheRadioSNewFmStepBack() {
        val radio = object : Radio() {
            var fmStep = 0
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> ByteArray(439).also {
                    it[GeneralSettings.REGION_AT] = 1
                    it[GeneralSettings.FM_STEP_AT] = fmStep.toByte()
                }
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        radio.fmStep = 2                       // changed on the radio after the screen read it
        // The watch/battery group writes SettingWhat.RADIO and never refreshes the general record;
        // a SETTINGS group does, which is the refresh this regression is about.
        rule.onNodeWithText("Save GPS and time").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("200 kHz").performScrollTo().assertIsSelected()
        rule.onNodeWithText("Save FM broadcast").performScrollTo().performClick()
        rule.waitForIdle()
        val saved = GeneralSettings.parse(radio.written.last().second).record
        assertEquals(2, saved[GeneralSettings.FM_STEP_AT].toInt() and 0xFF)
    }

    @Test fun aChangedFmFieldIsWrittenAndReadBack() {
        val radio = Radio()
        show(radio)
        rule.onNodeWithText("Fixed 5").performScrollTo().performClick()
        rule.onNodeWithText("Save FM broadcast").performScrollTo().performClick()
        rule.waitForIdle()
        val saved = radio.written.single().second
        assertEquals(5, saved[GeneralSettings.FM_AGC_AT].toInt() and 0xFF)
    }

    /** An FM value this app does not know is kept as it is, not rewritten to a choice. */
    @Test fun anUnknownStoredFmValueIsNotRewritten() {
        val radio = object : Radio() {
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> ByteArray(439).also {
                    it[GeneralSettings.REGION_AT] = 1
                    it[GeneralSettings.FM_AGC_AT] = 200.toByte()
                }
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        rule.onNodeWithText("100 kHz").performScrollTo().performClick()
        rule.onNodeWithText("Save FM broadcast").performScrollTo().performClick()
        rule.waitForIdle()
        val saved = radio.written.single().second
        assertEquals(1, saved[GeneralSettings.FM_STEP_AT].toInt() and 0xFF)
        assertEquals(200, saved[GeneralSettings.FM_AGC_AT].toInt() and 0xFF)
    }

    /**
     * Sweep item 5: a save writes the record merged with what the radio says now, and the screen shows that merged
     * record. The callback used to keep the unmerged object, so a change made on the radio since the screen loaded was
     * shown as the old value.
     */
    @Test fun theScreenShowsTheRecordThatWentOutAfterASave() {
        val radio = object : Radio() {
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> ByteArray(439).also {
                    it[GeneralSettings.REGION_AT] = 1
                    it[97] = 20          // the home channel changed on the radio
                    it[98] = 0
                }
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        rule.onNodeWithText("Home channel", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("100 kHz").performScrollTo().performClick()
        rule.onNodeWithText("Save FM broadcast").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, radio.written.size)
        assertEquals(20, radio.written.single().second[97].toInt() and 0xFF)
        // group 2 now reads the merged record, so the home channel the radio has is what the screen shows
        rule.onNodeWithText("21").assertExists()
    }

    /**
     * Sweep item 6: the shortest record the radio can send (MIN_LEN, 99 bytes) already holds the FM block at 93-95, so
     * group 2 shows it. Its sleep byte is at 392 and is not there, so the sleep reads unknown instead of throwing.
     */
    @Test fun aShortGeneralRecordStillShowsTheFmRowsAndHidesNoSleep() {
        val radio = object : Radio() {
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> ByteArray(GeneralSettings.MIN_LEN)
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        rule.onNodeWithText("Save FM broadcast").performScrollTo().assertExists()
        rule.onNodeWithText("FM sleep").performScrollTo().assertExists()
    }

    /** M15 row 95: the stored correction is already applied when the offset is measured, so Save writes their sum. */
    @Test fun correctionSavesStoredPlusMeasured() {
        val settings = ByteArray(442).also {
            it[GeneralSettings.REGION_AT] = 1
            it[GeneralSettings.RX_PPM_AT] = 10
        }
        val radio = object : Radio() {
            override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = when (what) {
                SettingWhat.SETTINGS -> settings
                SettingWhat.APRS -> aprs
                else -> RadioSettings(1, 1, 0, 0, 0, 0, 0).encode()
            }
        }
        show(radio)
        type("Reference carrier (MHz)", "10.00000")
        type("Measured offset (Hz)", "20")
        rule.onNodeWithText("Save correction").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, radio.written.size)
        assertEquals(12, GeneralSettings.parse(radio.written.single().second).rxPpm)
        assertEquals("the radio's own record is untouched", 10, settings[GeneralSettings.RX_PPM_AT].toInt())
    }

    /** M15 row 95: a record from before the correction byte has nothing to save into, so both buttons are off. */
    @Test fun anOlderRadioWithoutThePpmByteDisablesTheButtons() {
        val radio = Radio()
        show(radio)
        rule.onNodeWithText("Save correction").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Reset to 0").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("This radio firmware has no receive correction").assertExists()
    }

}
