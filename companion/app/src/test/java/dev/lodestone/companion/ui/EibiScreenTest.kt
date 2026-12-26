package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.sampleEibiCsv
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.transport.MockRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The shortwave schedule screen: the tuned frequency, the listings on it, the next ones and the search. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class EibiScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val parsed = dev.lodestone.companion.data.Eibi.parse(sampleEibiCsv())

    /** A fixed UTC reading (Monday 1 June 2026, 10:30), so the listings a test asserts do not depend on the day it runs. */
    private val clock = java.time.LocalDateTime.parse("2026-06-01T10:30:00")

    private fun ui(radio: RadioState? = null, query: String = "", clockTick: Long = clock.toEpochSecond(java.time.ZoneOffset.UTC)) = EibiUi(
        parsed = parsed,
        radio = radio,
        query = query,
        manualText = "9600",
        clockTick = clockTick,
    )

    private fun demoRadio(khz: Long) = MockRadio.demoState().copy(
        activeSlot = 2,
        slots = MockRadio.demoState().slots.mapIndexed { i, s -> if (i == 2) s.copy(freq10Hz = khz * 100) else s },
    )

    @Test fun moreOpensTheScheduleScreen() {
        rule.setContent {
            var nav by mutableStateOf(Nav(tab = Tab.More))
            LodestoneTheme(false) { AppContent(AppUiState(eibi = ui()), nav, { nav = it }, AppActions()) }
        }
        rule.onNodeWithTag("more-Eibi").performScrollTo().performClick()
        rule.onNodeWithTag("screen-eibi").assertIsDisplayed()
        rule.onNodeWithTag("eibi-not-proof").assertIsDisplayed()
    }

    @Test fun theHfScreenOffersTheScheduleAndOpensIt() {
        var opened: Route? = null
        val action = object : AppActions() { override fun openEibi() { opened = Route.Eibi } }
        rule.setContent {
            LodestoneTheme(false) {
                RadioScreen(demoRadio(9600), dev.lodestone.companion.session.ConnectionUi(stage = dev.lodestone.companion.session.Stage.Ready), action)
            }
        }
        rule.onNodeWithTag("open-eibi").assertExists()
        rule.onNodeWithText("Who is listed on 9600 kHz?").assertExists()
        rule.onNodeWithTag("open-eibi").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(Route.Eibi, opened) }
    }

    @Test fun theHfButtonIsAbsentAboveThirtyMhz() {
        rule.setContent { LodestoneTheme(false) { RadioScreen(demoRadio(146_520), dev.lodestone.companion.session.ConnectionUi(stage = dev.lodestone.companion.session.Stage.Ready), AppActions()) } }
        rule.onNodeWithTag("open-eibi").assertDoesNotExist()
    }

    @Test fun theScreenSaysTheTunedFrequencyAndTheListingsOnIt() {
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = ui()), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        rule.onNodeWithTag("screen-eibi").assertIsDisplayed()
        // A listing may sit below the fold of the lazy list; it is in the tree either way.
        rule.onAllNodesWithText("Test Berlin").onFirst().assertExists()
        // The row's third line is the site, the start-in note and the days, in one text.
        rule.onAllNodesWithText("site b", substring = true).onFirst().assertExists()
    }

    @Test fun withNoFileTheScreenOffersDownloadAndImport() {
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = EibiUi()), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        rule.onNodeWithTag("eibi-empty").assertIsDisplayed()
        rule.onNodeWithTag("eibi-download").assertIsDisplayed()
        rule.onNodeWithTag("eibi-import").assertIsDisplayed()
    }

    @Test fun searchFiltersTheListings() {
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = ui(query = "Night owl")), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        rule.onNodeWithTag("screen-eibi").assertIsDisplayed()
        rule.onAllNodesWithText("Night owl").onFirst().assertExists()
        rule.onNodeWithText("Test Berlin").assertDoesNotExist()
    }

    @Test fun aTypedFrequencyReplacesTheRadioAndCanBeCleared() {
        var cleared = false
        val action = object : AppActions() { override fun eibiClearManual() { cleared = true } }
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = ui().copy(manualKhz = dev.lodestone.companion.data.Khz.parse("9600"))), Nav(Tab.More, Route.Eibi), {}, action) } }
        rule.onNodeWithTag("eibi-clear-manual").performClick()
        rule.runOnIdle { assertTrue(cleared) }
    }

    @Test fun theScreenNamesTheCredit() {
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = ui()), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("EiBi", substring = true)).fetchSemanticsNodes().size >= 1)
    }

    // M1: the screen names the season and when it was downloaded.
    @Test fun theScreenNamesTheSeasonAndWhenItWasDownloaded() {
        val u = ui().copy(seasonName = "Winter 2026/2027", downloadedAt = 1_767_000_000L)
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Winter 2026/2027", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Downloaded", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    // M4: a day token the reader cannot use is shown, not dropped.
    @Test fun anUnreadableDayTokenIsShownOnTheScreen() {
        val r = dev.lodestone.companion.data.Eibi.parse(
            "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
                "9600;1000-1100;irr;G;Test Irregular;D;Eu;b;1;;\n")
        val u = ui().copy(parsed = r)
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Test Irregular", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("irr", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    // H3: a listing that starts tomorrow says how long on the screen, not a negative wait.
    @Test fun aListingThatStartsTomorrowSaysSoOnTheScreen() {
        val r = dev.lodestone.companion.data.Eibi.parse(
            "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
                "9600;0010-0100;;G;Just after midnight;D;Eu;b;1;;\n")
        val tick = java.time.LocalDateTime.parse("2026-06-05T23:30:00").toEpochSecond(java.time.ZoneOffset.UTC)
        val u = ui(clockTick = tick).copy(parsed = r)
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("starts in 40 min", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    // M4: only the irregular stations within 5 kHz of the tuned frequency are listed.
    @Test fun irregularListsOnlyTheTunedFrequency() {
        val r = dev.lodestone.companion.data.Eibi.parse(
            "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
                "9600;1000-1100;irr;G;Near;D;Eu;b;1;;\n" +
                "15000;1000-1100;irr;G;Far;D;Eu;b;1;;\n")
        val u = ui().copy(parsed = r)
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Near", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Far", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    // With a file on the phone the owner can still update, import and remove it.
    @Test fun withAFileTheScreenOffersUpdateImportAndRemove() {
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = ui()), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        rule.onNodeWithTag("eibi-update").assertIsDisplayed()
        rule.onNodeWithTag("eibi-import").assertIsDisplayed()
        rule.onNodeWithTag("eibi-remove").assertIsDisplayed()
    }

    @Test fun aMessageIsShownWithAFileToo() {
        val u = ui().copy(message = "2 listings downloaded.", error = false)
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("2 listings downloaded.", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun aSeasonOverNoteIsShownWhenTheFileIsStale() {
        val tick = java.time.LocalDateTime.parse("2026-06-01T10:30:00").toEpochSecond(java.time.ZoneOffset.UTC)
        val u = ui(clockTick = tick).copy(seasonName = "Winter 2025/2026", seasonFile = "sked-B25.csv")
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        rule.onNodeWithTag("eibi-season-over").assertIsDisplayed()
    }

    // The screenshot data (ScreenshotTest): the demo radio at 9600 kHz and the fixed clock must show
    // On the frequency, Next and Irregular, so the pictures do not depend on the wall clock.
    @Test fun theScreenshotDataShowsEveryRow() {
        val csv = "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
            "9600;1000-1100;Mo,We;G;Test Berlin;D;Eu;b;1;;\n" +
            "9602;1100-1200;Mo;G;Next soon;D;Eu;b;1;;\n" +
            "9601;1000-1100;irr;G;Irregular;D;Eu;b;1;;\n"
        val tick = java.time.LocalDateTime.parse("2026-06-01T10:30:00").toEpochSecond(java.time.ZoneOffset.UTC)
        val u = ui(clockTick = tick).copy(parsed = dev.lodestone.companion.data.Eibi.parse(csv))
        rule.setContent { LodestoneTheme(false) { AppContent(AppUiState(radio = demoRadio(9600), eibi = u), Nav(Tab.More, Route.Eibi), {}, AppActions()) } }
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("On the frequency", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Next, within", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Irregular (1)", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("Next soon", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }
}
