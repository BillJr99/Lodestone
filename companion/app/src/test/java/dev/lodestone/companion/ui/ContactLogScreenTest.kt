// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.data.Contact
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class ContactLogScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun await(predicate: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            predicate()
        }
    }

    private fun realFile() = File(rule.activity.application.filesDir, "contact-log.json")
    private fun vm(demo: Boolean): AppViewModel {
        val app = rule.activity.application
        AppPrefs(app).apply { dailyCheck = false; this.demo = demo }
        lateinit var vm: AppViewModel
        rule.runOnUiThread { vm = AppViewModel(app) }
        return vm
    }
    private fun entry(call: String = "N0TEST") = Contact("", call, System.currentTimeMillis(), 146.52, "FM")

    @Test fun coldStartInDemoUsesTheDemoLogAndNeverTheRealFile() {
        val vm = vm(demo = true)
        await { vm.ui.value.contacts.size == 2 }
        assertEquals(setOf("N0CALL", "N0DEMO"), vm.ui.value.contacts.map { it.callsign }.toSet())
        // Demo contacts are in the past, not 1-2 minutes ahead.
        assertTrue(vm.ui.value.contacts.all { it.epochMs <= System.currentTimeMillis() })
        rule.runOnIdle { vm.actions.logContact(entry()) }
        await { vm.ui.value.contacts.size == 3 }
        rule.runOnIdle { vm.actions.deleteContact(vm.ui.value.contacts.first { it.callsign == "N0CALL" }.id) }
        await { vm.ui.value.contacts.size == 2 }
        rule.runOnIdle { vm.actions.clearContacts() }
        await { vm.ui.value.contacts.isEmpty() }
        assertFalse("demo mode must never create the real log", realFile().exists())
    }

    @Test fun demoToggleSeedsBothContactsEveryTimeAndRestoresTheRealLog() {
        val vm = vm(demo = false)
        rule.runOnIdle { vm.actions.logContact(entry("N0REAL")) }
        await { vm.ui.value.contacts.map { it.callsign } == listOf("N0REAL") }
        repeat(3) {
            rule.runOnIdle { vm.actions.setDemo(true) }
            await { vm.ui.value.contacts.size == 2 && vm.ui.value.contacts.none { it.callsign == "N0REAL" } }
            rule.runOnIdle { vm.actions.setDemo(false) }
            await { vm.ui.value.contacts.map { it.callsign } == listOf("N0REAL") }
        }
    }

    @Test fun storeFailureShowsAMessageAndDoesNotCrashOrOverwrite() {
        assertTrue(realFile().mkdir())  // unreadable "log": a directory in its place
        val vm = vm(demo = false)
        await { vm.ui.value.contactError != null }
        rule.runOnIdle { vm.actions.logContact(entry()) }
        rule.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
        assertNotNull(vm.ui.value.contactError)
        assertTrue(realFile().isDirectory)
    }

    @Test fun shareWritesAnExclusiveFilePrunesOldOnesAndOpensTheChooser() {
        val vm = vm(demo = true)
        await { vm.ui.value.contacts.size == 2 }
        val dir = File(rule.activity.application.cacheDir, "adif-exports").also { it.mkdirs() }
        val stale = File(dir, "stale.adi").also { it.writeText("old"); it.setLastModified(System.currentTimeMillis() - 2 * 86_400_000L) }
        rule.runOnIdle { vm.actions.shareAdifSnapshot() }
        // The export file can exist before the IO coroutine has written its contents.
        await { shadowOf(rule.activity.application).nextStartedActivity != null }
        assertFalse(stale.exists())
        assertTrue(dir.listFiles()!!.single { it.name.startsWith("lodestone-contacts-") }.readText().contains("<CALL:6>N0CALL"))
    }

    @Test fun deleteAsksFirst() {
        var deleted: String? = null
        val c = Contact("id-1", "N0TEST", 1_700_000_000_000L, 146.52, "FM")
        val actions = object : AppActions() { override fun deleteContact(id: String) { deleted = id } }
        rule.setContent {
            LodestoneTheme(false) { CompositionLocalProvider(LocalStaticProgress provides true) { ContactLogScreen(AppUiState(contacts = listOf(c)), actions) } }
        }
        rule.onNodeWithTag("contact-delete-id-1").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(null, deleted) }
        rule.onNodeWithTag("contact-delete-confirm").assertIsDisplayed()
        rule.onNodeWithTag("contact-delete-keep").performClick()
        rule.runOnIdle { assertEquals(null, deleted) }
        rule.onNodeWithTag("contact-delete-id-1").performScrollTo().performClick()
        rule.onNodeWithTag("contact-delete-confirm").performClick()
        rule.runOnIdle { assertEquals("id-1", deleted) }
    }

    @Test fun formRulesRejectNonFiniteAbsurdBlankAndModelessEntries() {
        assertTrue(contactFormValid("N0TEST", "146.52", "FM"))
        assertFalse(contactFormValid("N0TEST", "Infinity", "FM"))
        assertFalse(contactFormValid("N0TEST", "NaN", "FM"))
        assertFalse(contactFormValid("N0TEST", "1e300", "FM"))
        assertFalse(contactFormValid("N0TEST", "0", "FM"))
        assertFalse(contactFormValid("", "146.52", "FM"))
        assertFalse(contactFormValid(" ", "146.52", "FM"))
        assertFalse(contactFormValid("N0TEST", "146.52", ""))
    }

    @Test fun callsignAndFrequencyFormatting() {
        assertEquals("N0TEST/P", cleanCallsign(" n0 test/p<> "))
        assertEquals("N0CALL", cleanCallsign("N0CALL-9"))
        assertEquals("N0CALL", cleanCallsign("n0call-15"))
        assertEquals("N0CALL/P", cleanCallsign("N0CALL/P"))
        assertEquals("N0CALL/P", cleanCallsign("n0call/p"))
        assertEquals("146.520", formatMhz(146.52))
        assertEquals("146.52125", formatMhz(146.52125))
        assertEquals("0.136", formatMhz(0.136))
    }

    /**
     * Fill copies Station.call verbatim into the form and Save stores cleanCallsign(form text). The open editor dialog never
     * reports idle under Robolectric (blinking cursor), so the dialog itself is not driven; this runs the Station call through
     * the same save-time clean-up and a real file store.
     */
    @Test fun aprsStationWithSsidIsStoredAsTheBaseCall() {
        val st = dev.lodestone.companion.protocol.Station("N0CALL-9", "Car", 60, 1, 40.0, -75.0, "", "")
        val form = Contact("", st.call, 1_700_000_000_000L, 146.52, "FM", stationLat = st.lat, stationLon = st.lon)
        val store = dev.lodestone.companion.data.FileContactLogStore(File(rule.activity.cacheDir, "aprs-fill-${System.nanoTime()}.json"))
        kotlinx.coroutines.runBlocking { store.add(form.copy(id = "id-1", callsign = cleanCallsign(form.callsign))) }
        assertEquals(listOf("N0CALL"), kotlinx.coroutines.runBlocking { store.loadAll() }.map { it.callsign })
    }
}
