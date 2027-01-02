// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import dev.lodestone.companion.acars.AcarsScreen
import dev.lodestone.companion.data.AprsMailUi
import dev.lodestone.companion.data.Basemap
import dev.lodestone.companion.data.Ics213Sending
import dev.lodestone.companion.data.NetSession
import dev.lodestone.companion.guide.ShortwaveGuideUi
import dev.lodestone.companion.pocsag.PocsagScreen
import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.update.UpdateUi

/** Seed for the report screen. Screenshots pass synthetic records here. The live screen starts empty. */
data class ReportSeed(
    val records: List<LogRecord> = emptyList(),
    val includeLog: Boolean = false,
    val callsign: Boolean = false,
    val names: Boolean = false,
    val eventText: Boolean = false,
    val did: String = "",
    val expected: String = "",
    val got: String = "",
)

/** Everything the screens read, in one value: the app's real state, or a fixed one for a screenshot. */
data class AppUiState(
    val connection: ConnectionUi = ConnectionUi(),
    val radio: RadioState? = null,
    val channels: List<Channel> = emptyList(),
    val stations: List<Station> = emptyList(),
    val messages: List<AprsMessage> = emptyList(),
    val screenLines: List<String> = emptyList(),
    val kiss: KissUi = KissUi(),
    val settings: SettingsUi = SettingsUi(),
    val update: UpdateUi = UpdateUi.Idle("0.1.0", null, false),
    val sstv: SstvUi = SstvUi(),
    val repeaters: RepeaterUi = RepeaterUi(),
    val sstvPrepared: Boolean = false,
    val sendResult: SendResult? = null,
    val rad950: Rad950Ui = Rad950Ui(),
    val report: ReportSeed = ReportSeed(),
    val basemap: Basemap? = null,
    val sat: SatUi = SatUi(),
    val rtty: dev.lodestone.companion.rtty.RttyState = dev.lodestone.companion.rtty.RttyState(),
    val ft8: dev.lodestone.companion.ft8.Ft8State = dev.lodestone.companion.ft8.Ft8State(),
    val rad950Audio: dev.lodestone.companion.rad950.Rad950State = dev.lodestone.companion.rad950.Rad950State(),
    val airport: AirportUi = AirportUi(),
    val channelsUi: ChannelsUi = ChannelsUi(),
    val radiosondeUi: RadiosondeUi = RadiosondeUi(),
    val snapshot: SnapshotUi = SnapshotUi(),
    val mirror: Snapshot? = null,
    val mirrorNote: String? = null,
    val contacts: List<dev.lodestone.companion.data.Contact> = emptyList(),
    val contactError: String? = null,
    val netActive: NetSession? = null,
    val netHistory: List<NetSession> = emptyList(),
    val netError: String? = null,
    val ics213Note: String? = null,
    val ics213Sending: Ics213Sending? = null,
    val gpsWaypoints: List<GpsWaypoint> = emptyList(),
    val gpsLoading: Boolean = false,
    val gpsError: String? = null,
    /** Why the radio refused the last tune or slot change, or null when it took it. */
    val radioError: String? = null,
    /** The radio's quick messages and contact book (LINK-54, LINK-55). */
    val quick: List<dev.lodestone.companion.protocol.QuickMessage> = emptyList(),
    val radioContacts: List<dev.lodestone.companion.protocol.RadioContact> = emptyList(),
    /** The radio's auto reply settings (APRS-57), or null before they are read. */
    val autoReply: dev.lodestone.companion.protocol.AutoReply? = null,
    val setupWizardUi: SetupWizardUi = SetupWizardUi(),
    val outlook: OutlookUi = OutlookUi(),
    val eibi: EibiUi = EibiUi(),
    val guide: ShortwaveGuideUi = ShortwaveGuideUi(),
    val mail: AprsMailUi = AprsMailUi(),
    val memoryEditor: MemoryEditorUi = MemoryEditorUi(),
) {
    val unread get() = messages.count { it.inbound && it.state == MessageState.Unread }
}

/** Where the user is: a bottom tab, a sub-screen under More (or the compose and send pages), and the APRS sub-tab. */
data class Nav(val tab: Tab = Tab.Radio, val route: Route? = null, val aprs: AprsTab = AprsTab.Stations)

private fun title(n: Nav) = when (n.route) {
    Route.Repeaters -> "Repeaters"; Route.Import -> "Import repeaters"; Route.Connect -> "Connect"; Route.LiveView -> "Live View"; Route.Terminal -> "Terminal"; Route.Kiss -> "KISS TNC"; Route.Backups -> "Backups"; Route.Firmware -> "Firmware"
    Route.Settings -> "Settings"; Route.Update -> "Updates"; Route.Compose -> "New message"; Route.SstvSend -> "Prepare and send"; Route.Rad950 -> "RAD950 Calibration"; Route.Rad950Audio -> "RAD950 Audio"; Route.Report -> "Report a problem"; Route.Satellites -> "Satellites"; Route.Outlook -> "HF outlook"; Route.Ft8 -> "FT8 and FT4"; Route.Rtty -> "RTTY"; Route.Airports -> "Nearby airports"; Route.ContactLog -> "Contact log"; Route.CounterTone -> "Counter and tone search"
    Route.CwPractice -> "Morse practice"
    Route.EventLog -> "Event log"; Route.Diagnostics -> "Receive diagnostics"; Route.About -> "About"; Route.KeyTest -> "Key test"; Route.Status -> "Status"; Route.Bench -> "Bench tests"
    Route.Pocsag -> "POCSAG"
    Route.HomeStatus -> "Home status"
    Route.Acars -> "ACARS"
    Route.NetControl -> "Net control"
    Route.Ics213 -> "ICS-213 message"
    Route.ChannelPacks -> "Channel packs"; Route.SetupWizard -> "Setup wizard"
    Route.Snapshot -> "Snapshot and restore"
    Route.LocalZone -> "Local zone"
    Route.RadioSettings -> "Radio settings"
    Route.PaCal -> "Amplifier calibration"
    Route.Radiosonde -> "M10 radiosonde"
    Route.Eibi -> "Shortwave schedule"
    Route.ShortwaveGuide -> "Shortwave guide"
    Route.AprsMail -> "APRSLink email"
    Route.MemoryEditor -> "Memory file editor"
    Route.GpsPosition -> "GPS position"; Route.Waypoints -> "Waypoints"
    null -> when (n.tab) { Tab.Radio -> "Radio"; Tab.Channels -> "Channels"; Tab.Aprs -> "APRS"; Tab.Sstv -> "SSTV"; Tab.More -> "More" }
}

/** The whole app for one state and place: the frame and the screen in it. Stateless, so a screenshot test can draw any of them. */
@Composable
fun AppContent(ui: AppUiState, nav: Nav, onNav: (Nav) -> Unit, a: AppActions, nowMs: Long = monotonicMs()) {
    LaunchedEffect(nav.route, ui.connection.stage, ui.connection.mode) {
        if ((nav.route == Route.GpsPosition || nav.route == Route.Waypoints) && ui.connection.stage == Stage.Ready && ui.connection.mode == LinkMode.Link) {
            a.refreshWaypoints()
        }
    }
    val back: (() -> Unit)? = nav.route?.let { r ->
        {
            onNav(when (r) { Route.Update -> nav.copy(route = Route.Settings); Route.Import -> nav.copy(route = Route.Repeaters); Route.Compose -> nav.copy(route = null, tab = Tab.Aprs, aprs = AprsTab.Messages); Route.SstvSend -> nav.copy(route = null, tab = Tab.Sstv)
                else -> nav.copy(route = null, tab = Tab.More) })
        }
    }
    val inMore = nav.route != null && nav.route != Route.Compose && nav.route != Route.SstvSend
    val shownTab = if (nav.route == Route.Compose) Tab.Aprs else if (nav.route == Route.SstvSend) Tab.Sstv else if (inMore) Tab.More else nav.tab
    AppFrame(shownTab, title(nav), { onNav(Nav(tab = it, aprs = nav.aprs)) }, back, ui.unread) {
        when (nav.route) {
            Route.Repeaters -> RepeatersScreen(ui.repeaters, a) { onNav(nav.copy(route = Route.Import)) }
            Route.Import -> ImportScreen(ui.repeaters, a)
            Route.Connect -> ConnectScreen(ui.connection, a, ui.settings.fastLink)
            Route.LiveView -> LiveViewScreen(ui.screenLines, ui.connection, a, ui.mirror, ui.mirrorNote, nowMs)
            Route.CwPractice -> CwPracticeScreen()
            Route.Terminal -> TerminalScreen(ui.screenLines, ui.connection)
            Route.CounterTone -> CounterToneScreen(ui, a)
            Route.Pocsag -> PocsagScreen()
            Route.Acars -> AcarsScreen()
            Route.Kiss -> KissScreen(ui.kiss, ui.connection, a)
            Route.Backups -> BackupsScreen(ui.connection)
            Route.Firmware -> FirmwareScreen(ui.connection, "${ui.settings.versionName} (build ${ui.settings.versionCode})")
            Route.Settings -> SettingsScreen(ui.settings, a) { onNav(nav.copy(route = Route.Update)) }
            Route.Update -> UpdateScreen(ui.update, a)
            Route.Compose -> ComposeScreen(ui.sendResult, a)
            Route.SstvSend -> SstvPrepareScreen(ui.sstv, a, ui.sstvPrepared)
            Route.Rad950 -> Rad950Screen(ui.rad950, ui.connection, a)
            Route.Rad950Audio -> dev.lodestone.companion.rad950.Rad950AudioScreen(ui.rad950Audio, a)
            Route.Report -> ReportScreen(ui, a)
            Route.Satellites -> SatellitesScreen(ui.sat, ui.connection, a)
            Route.Outlook -> OutlookScreen(ui.outlook, a)
            Route.HomeStatus -> HomeStatusScreen(ui.radio, ui.stations)
            Route.ContactLog -> ContactLogScreen(ui, a)
            Route.EventLog -> EventLogScreen(ui, a)
            Route.Diagnostics -> DiagnosticsScreen(ui)
            Route.About -> AboutScreen(ui)
            Route.KeyTest -> KeyTestScreen(ui, a)
            Route.Status -> StatusScreen(ui)
            Route.Bench -> {
                val context = LocalContext.current
                BenchScreen(
                    ui,
                    share = { text ->
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Lodestone bench report")
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        context.startActivity(Intent.createChooser(send, "Share bench report"))
                    },
                    readTelemetry = { a.readBenchTelemetry() },
                    shareFile = { uri ->
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(send, "Share bench results"))
                    },
                )
            }
            Route.Rtty -> RttyScreen(ui.rtty, a)
            Route.Ft8 -> Ft8Screen(ui.ft8, a)
            Route.Airports -> AirportFreqsScreen(ui.airport, ui.connection, a)
            Route.ChannelPacks -> ChannelPacksScreen(ui.channelsUi, ui.connection, a)
            Route.Snapshot -> SnapshotScreen(ui.snapshot, ui.connection, a)
            Route.SetupWizard -> SetupWizardScreen(ui.setupWizardUi, ui.connection, a)
            Route.LocalZone -> LocalZoneScreen(ui.channelsUi, ui.connection, a)
            Route.RadioSettings -> RadioSettingsScreen(ui.connection, a)
            Route.PaCal -> PaCalScreen(ui.connection, a)
            Route.Radiosonde -> RadiosondeScreen(ui.radiosondeUi, a)
            Route.Eibi -> EibiScreen(ui.eibi.copy(radio = ui.radio), a)
            Route.ShortwaveGuide -> ShortwaveGuideScreen(ui, a)
            Route.AprsMail -> AprsMailScreen(ui.mail, a)
            Route.MemoryEditor -> MemoryEditorScreen(ui.memoryEditor, a)
            Route.GpsPosition -> GpsPositionScreen(ui.radio, ui.gpsWaypoints, ui.connection, ui.gpsLoading, ui.gpsError, a::refreshWaypoints)
            Route.Waypoints -> WaypointsScreen(ui.radio, ui.gpsWaypoints, ui.connection, ui.gpsLoading, ui.gpsError, a::refreshWaypoints)
            Route.Ics213 -> {
                val context = LocalContext.current
                Ics213Screen(ui.ics213Note, ui.ics213Sending, a, shareText = { subject, text ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(send, "Share the ICS-213 message"))
                })
            }
            Route.NetControl -> {
                val context = LocalContext.current
                val slot = ui.radio?.takeIf { ui.connection.stage == Stage.Ready }?.let { it.slots.getOrNull(it.activeSlot) }
                NetControlScreen(ui.netActive, ui.netHistory, ui.stations, slot?.freqMhz, slot?.modeName, a, shareReport = { net ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, net.name)
                        putExtra(Intent.EXTRA_TEXT, a.netReportText(net))
                    }
                    context.startActivity(Intent.createChooser(send, "Share net report"))
                }, error = ui.netError)
            }
            null -> when (nav.tab) {
                Tab.Radio -> RadioScreen(ui.radio, ui.connection, a, radioError = ui.radioError)
                Tab.Channels -> ChannelsScreen(ui.channels, ui.radio, ui.connection, a)
                Tab.Aprs -> AprsScreen(nav.aprs, { onNav(nav.copy(aprs = it)) }, ui.connection, ui.radio, ui.stations, ui.messages, ui.basemap, a, ui.quick, ui.radioContacts, ui.autoReply) { onNav(nav.copy(route = Route.Compose)) }
                Tab.Sstv -> SstvScreen(ui.sstv, a) { onNav(nav.copy(route = Route.SstvSend)) }
                Tab.More -> MoreScreen(ui.connection, ui.unread) { onNav(nav.copy(route = it)) }
            }
        }
    }
}
