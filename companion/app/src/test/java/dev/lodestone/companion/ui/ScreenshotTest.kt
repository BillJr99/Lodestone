package dev.lodestone.companion.ui

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.*
import dev.lodestone.companion.repoFile
import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.*
import dev.lodestone.companion.update.UpdateUi
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders every screen and its main states with the mock transport's data, in light and dark, at phone size, and
 * writes PNGs into docs/lodestone/screenshots/companion/. Nothing here touches Bluetooth or a radio.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /**
     * The window as a bitmap. Compose's own captureToImage waits for a draw on the same thread that has to run it, which
     * never happens under Robolectric's paused looper; Robolectric's PixelCopy shadow draws the window in one step.
     */
    private fun grab(): Bitmap {
        rule.waitForIdle()
        val window = rule.activity.window
        val v = window.decorView
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        var result = -1
        PixelCopy.request(window, bmp, { result = it }, Handler(Looper.getMainLooper()))
        shadowOf(Looper.getMainLooper()).idle()
        if (result != PixelCopy.SUCCESS) { bmp.eraseColor(0); v.draw(Canvas(bmp)) }
        return bmp
    }

    private fun looksDrawn(b: Bitmap): Boolean {
        val seen = HashSet<Int>()
        for (y in 0 until b.height step 7) for (x in 0 until b.width step 7) { seen.add(b.getPixel(x, y)); if (seen.size > 8) return true }
        return false
    }

    private class Shot(val name: String, val ui: AppUiState, val nav: Nav)

    private val devices = listOf(Device("00:00:00:00:00:01", "walkie-talkie", -58), Device("00:00:00:00:00:02", "walkie-talkie", -81))
    private val hello = Hello(1, 240, true, "Lodestone 0.1.0 (mock)", 0x41, 4)
    private val info = Info("Lodestone 0.1.0 (mock)", 120, 4, 2, "N0CALL-7")
    private val ready = ConnectionUi(Stage.Ready, devices, devices[0], LinkMode.Link, hello, info, 9600, null, true)
    private val radio = MockRadio.demoState()
    private val messages = MockRadio.demoMessages()
    private val stations = MockRadio.demoStations()
    private val channels = MockRadio.demoChannels()
    private val chirp = ChirpCsv.parse(sampleChirpCsv())
    private val settings = SettingsUi(versionName = "0.1.0", versionCode = 1, demo = true)
    private val connected = AppUiState(connection = ready, radio = radio, channels = channels, stations = stations, messages = messages, settings = settings,
        screenLines = MockRadio().screenText().split('\n'), kiss = KissUi(), sstv = demoSstvUi(), repeaters = repeaters())

    private fun demoSstvUi() = SstvUi(
        listOf(SstvItem(1, "N0CALL-9", SstvMode.Robot36, 1, "N0CALL-9", 420, 1), SstvItem(2, "Net check-in", SstvMode.MartinM1, 2, "N0CALL-1", 3_600, 2),
            SstvItem(3, "Summit view", SstvMode.PD90, 3, "N0CALL-2", 86_400, 3), SstvItem(4, "My test card", SstvMode.Robot36, null, null, 7_200, 4)), available = true)

    private fun repeaters(import: ImportStatus = ImportStatus.Idle, send: String? = null, params: SubsetParams = SubsetParams(radiusKm = 60.0, maxCount = 5, byteBudget = 1024), r: RadioState? = radio) =
        buildRepeaterUi(chirp.repeaters, r, params, import, send, canSend = true)

    private fun shots(): List<Shot> {
        val l = ArrayList<Shot>()
        fun add(name: String, ui: AppUiState, nav: Nav) { l += Shot(name, ui, nav) }
        val idle = AppUiState(settings = settings, sstv = SstvUi(), repeaters = RepeaterUi())
        val disc = idle.copy(connection = ConnectionUi(demo = true))
        val connect = Nav(Tab.More, Route.Connect)

        add("connect-1-disconnected", disc, connect)
        add("connect-2-scanning", disc.copy(connection = ConnectionUi(Stage.Scanning, devices, demo = true)), connect)
        add("connect-3-connecting", disc.copy(connection = ConnectionUi(Stage.Connecting, devices, devices[0], demo = true)), connect)
        add("connect-4-connected", connected, connect)
        add("connect-5-pin", disc.copy(connection = ConnectionUi(Stage.NeedsPin, devices, devices[0], hello = hello.copy(authorised = false), error = "The radio's PIN lock is on. Enter its PIN.", demo = true)), connect)
        add("connect-6-error", disc.copy(connection = ConnectionUi(Stage.Failed, devices, null, error = "The radio did not answer. Is it on, in range, and is KISS mode off on it (menu 0 5 8)?", demo = true)), connect)
        add("connect-7-fast-link", connected.copy(connection = ready.copy(baud = 115_200)), connect)

        add("radio-1-receiving", connected, Nav(Tab.Radio))
        add("radio-2-transmitting", connected.copy(radio = radio.copy(flags = 1, slots = radio.slots.mapIndexed { i, s -> if (i == 0) s.copy(flags = s.flags or 8 and 4.inv(), signalDbm = null) else s })), Nav(Tab.Radio))
        add("radio-4-slot-b-active", connected.copy(radio = radio.copy(activeSlot = 1)), Nav(Tab.Radio))
        add("radio-5-vfo-slot-c", connected.copy(radio = radio.copy(activeSlot = 2, slots = radio.slots.mapIndexed { i, s -> if (i == 2) s.copy(flags = 16 or 4, signalDbm = -91) else if (i == 1) s.copy(flags = 128) else s })), Nav(Tab.Radio))
        add("radio-6-low-battery", connected.copy(radio = radio.copy(batteryPercent = 9, batteryMv = 6600, flags = 8, gps = 1, latitude = null, longitude = null)), Nav(Tab.Radio))
        add("radio-7-not-connected", disc, Nav(Tab.Radio))

        add("channels-1-list", connected, Nav(Tab.Channels))
        add("channels-2-not-connected", disc, Nav(Tab.Channels))

        add("aprs-1-stations", connected, Nav(Tab.Aprs, aprs = AprsTab.Stations))
        add("aprs-2-stations-empty", connected.copy(stations = emptyList()), Nav(Tab.Aprs, aprs = AprsTab.Stations))
        add("aprs-3-messages", connected, Nav(Tab.Aprs, aprs = AprsTab.Messages))
        add("aprs-4-messages-empty", connected.copy(messages = emptyList()), Nav(Tab.Aprs, aprs = AprsTab.Messages))
        add("aprs-5-radar", connected, Nav(Tab.Aprs, aprs = AprsTab.Radar))
        add("aprs-12-radar-empty", connected.copy(stations = emptyList()), Nav(Tab.Aprs, aprs = AprsTab.Radar))
        add("aprs-6-settings", connected, Nav(Tab.Aprs, aprs = AprsTab.Settings))
        add("aprs-7-compose", connected, Nav(Tab.Aprs, Route.Compose))
        add("aprs-8-compose-queued", connected.copy(sendResult = SendResult.Queued(true)), Nav(Tab.Aprs, Route.Compose))
        add("aprs-9-compose-error", connected.copy(sendResult = SendResult.Failed("An APRS message holds at most 67 characters; this one has 80.")), Nav(Tab.Aprs, Route.Compose))

        val basemap = loadShipBasemap()
        check(basemap != null) { "basemap assets failed to load" }
        val ocean = radio.copy(latitude = 0.0, longitude = -160.0)
        val oceanStations = listOf(
            Station("N0TST-1", "Boat", 90, 2, 0.4, -159.2, "WIDE2-1", "open ocean"),
            Station("N0TST-2", "Boat", 400, 1, null, null, "WIDE2-1", "no position"),
        )
        add("aprs-10-map", connected.copy(radio = ocean, stations = oceanStations, basemap = basemap), Nav(Tab.Aprs, aprs = AprsTab.Map))
        add("aprs-11-map-no-position", connected.copy(radio = ocean.copy(latitude = null, longitude = null), stations = oceanStations, basemap = basemap), Nav(Tab.Aprs, aprs = AprsTab.Map))

        add("sstv-1-gallery", connected, Nav(Tab.Sstv))
        add("sstv-2-empty", connected.copy(sstv = SstvUi(available = true)), Nav(Tab.Sstv))
        add("sstv-3-real-radio", connected.copy(sstv = demoSstvUi().copy(available = false)), Nav(Tab.Sstv))
        add("sstv-4-prepare", connected, Nav(Tab.Sstv, Route.SstvSend))
        add("sstv-5-prepared", connected.copy(sstvPrepared = true, sstv = demoSstvUi().copy(mode = SstvMode.PD90, status = "Prepared: 320 x 256, PD90.")), Nav(Tab.Sstv, Route.SstvSend))

        add("repeaters-1-empty", connected.copy(repeaters = buildRepeaterUi(emptyList(), radio, SubsetParams(), ImportStatus.Idle, null, true)), Nav(Tab.More, Route.Repeaters))
        add("repeaters-2-list-and-subset", connected, Nav(Tab.More, Route.Repeaters))
        add("repeaters-3-no-position", connected.copy(repeaters = repeaters(r = radio.copy(latitude = null, longitude = null))), Nav(Tab.More, Route.Repeaters))
        add("repeaters-4-sent-demo", connected.copy(repeaters = repeaters(send = "Demo only: 5 repeaters were not sent anywhere.")), Nav(Tab.More, Route.Repeaters))
        add("repeaters-5-byte-limit", connected.copy(repeaters = repeaters(params = SubsetParams(radiusKm = 300.0, maxCount = 20, byteBudget = 128))), Nav(Tab.More, Route.Repeaters))
        add("import-1-idle", connected, Nav(Tab.More, Route.Import))
        add("import-2-result", connected.copy(repeaters = repeaters(ImportStatus.Parsed("repeaterbook.csv", 8, 7, 0, 8, emptyList()))), Nav(Tab.More, Route.Import))
        add("import-3-no-positions", connected.copy(repeaters = repeaters(ImportStatus.Parsed("chirp-export.csv", 8, 0, 2, 6, listOf("Line 4: no usable frequency (\"abc\")."))).copy()), Nav(Tab.More, Route.Import))
        add("import-4-error", connected.copy(repeaters = repeaters(ImportStatus.Error("No Frequency column: this is not a CHIRP CSV."))), Nav(Tab.More, Route.Import))

        // The EiBi shots use the demo radio tuned to 9600 kHz and a fixed UTC clock (Monday 1 June 2026,
        // 10:30, as EibiScreenTest), so the picture shows the same On the frequency, Next and Irregular rows
        // on every run instead of whatever the wall clock and the demo VFO happen to be.
        val eibiCsv = "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
            "9600;1000-1100;Mo,We;G;Test Berlin;D;Eu;b;1;;\n" +
            "9602;1100-1200;Mo;G;Next soon;D;Eu;b;1;;\n" +
            "9601;1000-1100;irr;G;Irregular;D;Eu;b;1;;\n"
        val eibiFile = dev.lodestone.companion.data.Eibi.parse(eibiCsv)
        val eibiClock = java.time.LocalDateTime.parse("2026-06-01T10:30:00").toEpochSecond(java.time.ZoneOffset.UTC)
        val eibiRadio = radio.copy(activeSlot = 2, slots = radio.slots.mapIndexed { i, s -> if (i == 2) s.copy(freq10Hz = 960_000, mode = 2, name = "40M BC") else s })
        val eibiConnected = connected.copy(radio = eibiRadio)
        add("eibi-1-empty", connected, Nav(Tab.More, Route.Eibi))
        add("eibi-2-list", eibiConnected.copy(eibi = EibiUi(parsed = eibiFile, overHttp = true, clockTick = eibiClock)), Nav(Tab.More, Route.Eibi))
        add("eibi-3-search", eibiConnected.copy(eibi = EibiUi(parsed = eibiFile, query = "Test", clockTick = eibiClock)), Nav(Tab.More, Route.Eibi))
        add("eibi-4-manual", eibiConnected.copy(eibi = EibiUi(parsed = eibiFile, manualKhz = dev.lodestone.companion.data.Khz.parse("9600"), manualText = "9600", clockTick = eibiClock)), Nav(Tab.More, Route.Eibi))

        add("home-status-1", connected, Nav(Tab.More, Route.HomeStatus))
        add("radio-settings-1", connected, Nav(Tab.More, Route.RadioSettings))
        val wizard = SetupWizardUi(loading = false, callsign = "N0CALL", region = 1, regionName = "United States", loadedDeviceId = devices[0].id)
        add("setup-wizard-1", connected.copy(setupWizardUi = wizard), Nav(Tab.More, Route.SetupWizard))
        val snap = SnapshotUi(saved = true, savedChannels = 120, savedCallsign = "N0CALL", radioName = "walkie-talkie, N0CALL-7")
        fun snapshot(name: String, ui: SnapshotUi) = add(name, connected.copy(snapshot = ui), Nav(Tab.More, Route.Snapshot))
        snapshot("snapshot-1-saved", snap.copy(message = "Saved the settings and 120 channels."))
        snapshot("snapshot-2-changes", snap.copy(diff = SnapshotDiff(true, false, false, added = listOf(120), removed = emptyList(), changed = listOf(3, 4))))
        snapshot("snapshot-3-confirm", snap.copy(confirming = true))
        snapshot("snapshot-4-unknown-radio", snap.copy(confirming = true, radioUnknown = true))
        snapshot("snapshot-5-stopped", snap.copy(error = true, message = "The radio did not answer. Is it on, in range, and is KISS mode off on it (menu 0 5 8)?" +
            dev.lodestone.companion.session.restoreOutcome(listOf("settings", "APRS", "radio"), listOf("settings", "APRS", "radio"), 120, 12, 1, 0, "channel 13")))

        add("liveview-1-screen", connected, Nav(Tab.More, Route.LiveView))
        add("liveview-2-waiting", connected.copy(screenLines = emptyList()), Nav(Tab.More, Route.LiveView))
        val longDump = (1..30).map { "row $it " + "x".repeat(if (it % 7 == 0) 55 else 12) }
        fun mirrorOf(lines: List<String>, ageMs: Long, partial: Boolean = false) = Snapshot(lines, partial, 1, 1, 1, SHOT_NOW - ageMs)
        // A fresh read, 40 columns wide pages: the dump is longer than one page and the last lines wrap.
        add("liveview-3-pages", connected.copy(screenLines = longDump, mirror = mirrorOf(longDump, 400, partial = true)), Nav(Tab.More, Route.LiveView))
        add("liveview-4-shared", connected.copy(mirror = mirrorOf(connected.screenLines, 400), mirrorNote = "Shared 1 page, 0s old."), Nav(Tab.More, Route.LiveView))
        add("liveview-5-expired-age", connected.copy(mirror = mirrorOf(connected.screenLines, 12_400)), Nav(Tab.More, Route.LiveView))
        add("kiss-1-not-started", connected, Nav(Tab.More, Route.Kiss))
        val kissConn = ready.copy(mode = LinkMode.Kiss, hello = null, info = null)
        add("kiss-2-idle", connected.copy(connection = kissConn, radio = null, kiss = KissUi(active = true)), Nav(Tab.More, Route.Kiss))
        add("kiss-3-active", connected.copy(connection = kissConn, radio = null, kiss = KissUi(true, 7, 2, 1, 250, 63, 100, listOf(
            HeardFrame("N0CALL-7>APLDST,WIDE1-1", ">Lodestone Companion test", true), HeardFrame("N0CALL-9>APRS,WIDE2-1", "!3800.00N/12300.00W>Mobile", false),
            HeardFrame("N0CALL-1>APRS", "!3801.00N/12301.00W#North hill digipeater", false)))), Nav(Tab.More, Route.Kiss))
        add("backups-1", connected, Nav(Tab.More, Route.Backups))
        add("firmware-1", connected, Nav(Tab.More, Route.Firmware))
        add("more-1-menu", connected, Nav(Tab.More))
        val netTime = 1_767_225_600_000L
        val net = NetSession(1, "Practice net", 146.52, "FM", netTime, entries = listOf(
            NetEntry("N0NORT", "North station", netTime + 60_000, traffic = Traffic.Priority),
            NetEntry("N0SOUT", "South station", netTime + 120_000, rollCall = RollCall.Answered),
        ))
        val netNav = Nav(Tab.More, Route.NetControl)
        val netHeard = listOf(
            Station("N0NORT", "", 30, 1, null, null, "", ""),
            Station("N0WEST", "", 60, 1, null, null, "", ""),
        )
        add("net-control-active", connected.copy(netActive = net, stations = netHeard), netNav)
        add("net-control-history", connected.copy(netHistory = listOf(net.copy(closedAtMs = netTime + 300_000))), netNav)
        add("settings-1", connected, Nav(Tab.More, Route.Settings))
        add("settings-2-token-saved", connected.copy(settings = settings.copy(hasToken = true)), Nav(Tab.More, Route.Settings))

        val upd = Nav(Tab.More, Route.Update)
        fun u(x: UpdateUi) = connected.copy(update = x)
        add("update-1-idle", u(UpdateUi.Idle("0.1.0", 1L, false)), upd)
        add("update-2-checking", u(UpdateUi.Checking("0.1.0")), upd)
        add("update-3-up-to-date", u(UpdateUi.UpToDate("0.1.0", 1L)), upd)
        add("update-4-available", u(UpdateUi.Available("0.1.0", "0.2.0", 4_300_000, "Adds the repeater subset.\nFixes the dial on small phones.")), upd)
        add("update-5-downloading", u(UpdateUi.Downloading("0.1.0", "0.2.0", 2_700_000, 4_300_000)), upd)
        add("update-6-verifying", u(UpdateUi.Verifying("0.1.0", "0.2.0")), upd)
        add("update-7-needs-permission", u(UpdateUi.NeedsPermission("0.1.0", "0.2.0")), upd)
        add("update-8-installing", u(UpdateUi.Installing("0.1.0", "0.2.0")), upd)
        add("update-9-needs-token", u(UpdateUi.NeedsToken("0.1.0", explainHttpText())), upd)
        add("update-10-failed-checksum", u(UpdateUi.Failed("0.1.0", "The download's SHA-256 does not match the release's SHA256SUMS. It was not installed.")), upd)
        add("update-11-failed-signature", u(UpdateUi.Failed("0.1.0", "The downloaded APK is not signed with this app's key. It was not installed.")), upd)

        val reportNav = Nav(Tab.More, Route.Report)
        val synthetic = LogRecord(4, 12, 0, 0, 1, 14_652_000, 3735928559L, 0, 0, 515074000, -1278000, "Tower", "synthetic check")
        add("report-1-default", connected.copy(report = ReportSeed(did = "Opened the report from More.", expected = "A text preview.", got = "The preview matched.")), reportNav)
        add("report-2-all", connected.copy(report = ReportSeed(records = listOf(synthetic), includeLog = true, callsign = true, names = true, eventText = true, did = "Turned on every switch.", expected = "Synthetic fields only.", got = "No live station.")), reportNav)
        return l
    }

    /** What the radio settings screen reads: the simulated radio's own records. */
    private val recordActions = object : AppActions() {
        private val store = MockRadio().settingsStore.mapValues { it.value.copyOf() }
            .also { it.getValue(SettingWhat.SETTINGS)[GeneralSettings.REGION_AT] = 1 }
        override suspend fun readSettingRecord(session: Long, what: Int): ByteArray = store.getValue(what)
    }

    private fun explainHttpText() = dev.lodestone.companion.update.explainHttp(404, false)

    private fun loadShipBasemap(): dev.lodestone.companion.data.Basemap? {
        fun one(name: String) = repoFile("companion/app/src/main/assets/basemap/$name").inputStream().use {
            dev.lodestone.companion.data.Basemap.load(it)
        }
        val land = one("land.bin") ?: return null
        val coast = one("coast.bin") ?: return null
        val borders = one("borders.bin") ?: return null
        return dev.lodestone.companion.data.Basemap(land.layers + coast.layers + borders.layers)
    }

    /** The fixed time every picture is drawn at, so the ages in them do not depend on how fast the run is. */
    private val SHOT_NOW = 1_000_000L

    /** Long screens are drawn in a tall window so nothing is cut off; the rest at a normal phone height. */
    private val tall = setOf("eibi-2-list", "eibi-3-search", "eibi-4-manual", "radio-1-receiving", "radio-2-transmitting", "radio-4-slot-b-active", "radio-5-vfo-slot-c", "connect-4-connected", "settings-1",
        "settings-2-token-saved", "repeaters-2-list-and-subset", "kiss-3-active", "backups-1", "firmware-1", "sstv-4-prepare", "sstv-5-prepared", "update-4-available",
        "report-1-default", "report-2-all", "liveview-3-pages", "net-control-active")

    @Test @Config(sdk = [34], qualifiers = "w411dp-h1500dp-hdpi") fun rendersLongScreensInFull() = renderAll(tall = true)

    @Test @Config(sdk = [34], qualifiers = "w320dp-h1500dp-hdpi") fun rendersReportAt320() {
        val dir = File(System.getProperty("lodestone.screenshots.dir") ?: "build/screenshots").also { it.mkdirs() }
        val all = shots().filter { it.name.startsWith("report-") }
        var shot by mutableStateOf(all[0]); var dark by mutableStateOf(false)
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalStaticProgress provides true) { LodestoneTheme(dark) { AppContent(shot.ui, shot.nav, {}, AppActions(), SHOT_NOW) } } }
        for (d in listOf(false, true)) for (s in all) {
            shot = s; dark = d
            if (s.name == "report-1-default") {
                assertEquals(0, rule.onAllNodesWithText("N0CALL-7", substring = true).fetchSemanticsNodes().size)
                assertEquals(0, rule.onAllNodesWithText("00:00:00:00:00:01", substring = true).fetchSemanticsNodes().size)
            }
            val bmp = grab()
            assertTrue(looksDrawn(bmp))
            File(dir, "${s.name}-320-${if (d) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }

    @Test fun rendersEveryScreenLightAndDark() = renderAll(tall = false)

    /** The pictures the Screenshot button shares for the long dump of liveview-3-pages. */
    @Test fun rendersTheSharedPagePictures() {
        val dir = File(System.getProperty("lodestone.screenshots.dir") ?: "build/screenshots").also { it.mkdirs() }
        val dump = (1..30).map { "row $it " + "x".repeat(if (it % 7 == 0) 55 else 12) }
        val pages = dev.lodestone.companion.mirror.MirrorPages.layout(dump, true, 0)
        assertEquals(2, pages.size)
        pages.forEachIndexed { i, p ->
            val png = dev.lodestone.companion.mirror.MirrorPages.png(p)
            assertTrue(png.size > 200)
            File(dir, "liveview-3-pages-shared-${i + 1}.png").writeBytes(png)
        }
    }

    @Test @Config(sdk = [34], qualifiers = "w320dp-h891dp-hdpi") fun rendersMapAt320() {
        val dir = File(System.getProperty("lodestone.screenshots.dir") ?: "build/screenshots").also { it.mkdirs() }
        val all = shots().filter { it.name == "aprs-10-map" || it.name == "aprs-11-map-no-position" }
        var shot by mutableStateOf(all[0]); var dark by mutableStateOf(false)
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalStaticProgress provides true) { LodestoneTheme(dark) { AppContent(shot.ui, shot.nav, {}, AppActions(), SHOT_NOW) } } }
        for (d in listOf(false, true)) for (s in all) {
            shot = s; dark = d
            val bmp = grab()
            assertTrue(looksDrawn(bmp))
            File(dir, "${s.name}-320-${if (d) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }

    private fun renderAll(tall: Boolean) {
        val dir = File(System.getProperty("lodestone.screenshots.dir") ?: "build/screenshots").also { it.mkdirs() }
        val all = shots().filter { (it.name in this.tall) == tall }
        var shot by mutableStateOf(all[0]); var dark by mutableStateOf(false)
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalStaticProgress provides true) { LodestoneTheme(dark) { AppContent(shot.ui, shot.nav, {}, recordActions, SHOT_NOW) } } }
        var written = 0
        val blank = ArrayList<String>()
        for (d in listOf(false, true)) for (s in all) {
            shot = s; dark = d
            if (s.name == "net-control-active") {
                rule.onNodeWithTag("screen-net-control").assertExists()
                rule.onNodeWithText("Practice net").assertIsDisplayed()
                rule.onNodeWithText("Priority stations").assertIsDisplayed()
            }
            if (s.name == "net-control-history") {
                rule.onNodeWithTag("screen-net-control").assertExists()
                rule.onNodeWithText("Closed nets").assertIsDisplayed()
                rule.onNodeWithText("Share").assertIsDisplayed()
            }
            if (s.name == "report-1-default") {
                assertEquals(0, rule.onAllNodesWithText("N0CALL-7", substring = true).fetchSemanticsNodes().size)
                assertEquals(0, rule.onAllNodesWithText("00:00:00:00:00:01", substring = true).fetchSemanticsNodes().size)
            }
            val bmp = grab()
            val name = "${s.name}-${if (d) "dark" else "light"}"
            if (!looksDrawn(bmp)) blank.add(name)
            File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
            written++
        }
        assertTrue("blank renders: $blank", blank.isEmpty())
        assertEquals(all.size * 2, written)
    }

    @Test @Config(sdk = [34], qualifiers = "w411dp-h1500dp-hdpi") fun keypadEntryShowsInTheBigFrequency() {
        val dir = File(System.getProperty("lodestone.screenshots.dir") ?: "build/screenshots").also { it.mkdirs() }
        var entered by mutableStateOf<Double?>(null)
        var dark by mutableStateOf(false)
        val a = object : AppActions() { override fun setFrequency(slot: Int, mhz: Double) { entered = mhz } }
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalStaticProgress provides true) { LodestoneTheme(dark) { AppContent(connected, Nav(Tab.Radio), {}, a) } } }
        listOf("1", "4", "6", ".", "5", "2", "0").forEach { rule.onNodeWithTextExact(it).performClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("big-frequency").assertTextEquals("146.520_")
        for (d in listOf(false, true)) {
            dark = d
            val bmp = grab()
            assertTrue(looksDrawn(bmp))
            File(dir, "radio-3-keypad-${if (d) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
        rule.onNodeWithTag("keypad-go").performScrollTo().performClick()
        assertEquals(146.52, entered!!, 1e-9)
    }

    @Test fun tappingTabsAndRoutesNavigates() {
        var nav by mutableStateOf(Nav())
        rule.setContent { LodestoneTheme(false) { AppContent(connected, nav, { nav = it }, AppActions()) } }
        rule.onNodeWithTag("screen-radio").assertExists()
        rule.onNodeWithTag("tab-Aprs").performClick(); rule.onNodeWithTag("screen-aprs").assertExists()
        rule.onNodeWithTag("tab-More").performClick(); rule.onNodeWithTag("more-Settings").performScrollTo().performClick(); rule.onNodeWithTag("screen-settings").assertExists()
        rule.onNodeWithTag("about-sat-credits").performScrollTo().assertTextContains("CC BY-SA 4.0", substring = true)
        rule.onNodeWithTag("open-update").performClick(); rule.onNodeWithTag("screen-update").assertExists()
        assertEquals(Route.Update, nav.route)
    }

    @Test fun airportScreenListsAndConfirms() {
        val near = listOf(
            dev.lodestone.companion.data.NearbyAirport("KPHL", "Philadelphia International Airport", 39.8719, -75.2411, 8.9),
            dev.lodestone.companion.data.NearbyAirport("KPNE", "Northeast Philadelphia Airport", 40.0819, -75.0106, 11.4),
        )
        val picked = near[0]
        val confirmed = AirportConfirm(picked.ident, picked.name, picked.miles, listOf(AirportChannel(10, "UNIC", 122_950_000)))
        rule.setContent { LodestoneTheme(false) { AppContent(connected.copy(airport = AirportUi(nearby = near, picked = picked, confirmed = confirmed)), Nav(Tab.More, Route.Airports), {}, AppActions()) } }
        rule.onNodeWithTag("screen-airports").assertExists()
        rule.onNodeWithTag("airport-locate").assertExists()
        rule.onNodeWithTag("airport-confirmed").assertExists()
        rule.onNodeWithTag("airport-confirm").assertExists()
        rule.onNodeWithTag("airport-cancel").assertExists()
        // The credit and the accuracy warning are on the screen.
        rule.onAllNodesWithText("OurAirports", substring = true).assertCountEquals(1)
    }

    @Test fun theSettingsTokenFieldHidesASavedToken() {
        rule.setContent { LodestoneTheme(false) { AppContent(connected.copy(settings = settings.copy(hasToken = true)), Nav(Tab.More, Route.Settings), {}, AppActions()) } }
        rule.onNodeWithTag("token-saved").assertExists()
        rule.onAllNodesWithText("Save token").assertCountEquals(0)
    }

    @Test fun repeaterScreenShowsTheSubsetAndHonoursTheRadioSideBudget() {
        rule.setContent { LodestoneTheme(false) { AppContent(connected, Nav(Tab.More, Route.Repeaters), {}, AppActions()) } }
        rule.onNodeWithTag("subset-summary").assertExists()
        assertEquals(5, connected.repeaters.subset!!.chosen.size)
        assertTrue(connected.repeaters.subset!!.bytes <= connected.repeaters.subset!!.budget)
    }
}

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNodeWithTextExact(t: String) = onNode(androidx.compose.ui.test.hasText(t, substring = false) and androidx.compose.ui.test.hasClickAction())
