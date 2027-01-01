// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import dev.lodestone.companion.data.Contact
import dev.lodestone.companion.data.Ics213Form
import dev.lodestone.companion.data.NetSession
import dev.lodestone.companion.data.Traffic

import dev.lodestone.companion.data.ThemeChoice
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.Channel
import dev.lodestone.companion.protocol.PaCalState
import dev.lodestone.companion.session.SendResult
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode

/** The bottom tabs. Everything else (Connect, Live View, KISS, Backups, Firmware, Settings) is under More. */
enum class Tab(val label: String) { Radio("Radio"), Channels("Channels"), Aprs("APRS"), Sstv("SSTV"), More("More") }

enum class AprsTab(val label: String) { Stations("Stations"), Messages("Messages"), Radar("Radar"), Settings("Settings"), Map("Map"), Quick("Quick"), Contacts("Contacts") }

/** An SSTV picture in the gallery: from one of the radio's capture slots, or one this phone prepared. */
data class SstvItem(val id: Int, val title: String, val mode: dev.lodestone.companion.protocol.SstvMode, val slot: Int?, val from: String?, val agoSeconds: Long, val seed: Int)

data class SstvUi(
    val gallery: List<SstvItem> = emptyList(),
    /** False on a real radio: this build does not move pictures over the link yet, only the demo does. */
    val available: Boolean = false,
    val mode: dev.lodestone.companion.protocol.SstvMode = dev.lodestone.companion.protocol.SstvMode.Robot36,
    val status: String? = null,
)

/**
 * The snapshot screen's state: the saved snapshot's size and the radio it is of, the last message, and the latest diff.
 * [radioUnknown] is set while confirming when the app can not tell whether the snapshot is of the connected radio.
 */
data class SnapshotUi(
    val busy: Boolean = false,
    val saved: Boolean = false,
    val savedChannels: Int = 0,
    val message: String? = null,
    val error: Boolean = false,
    val progress: Pair<Int, Int>? = null,
    val diff: dev.lodestone.companion.protocol.SnapshotDiff? = null,
    val confirming: Boolean = false,
    val savedCallsign: String = "",
    val radioName: String = "",
    val radioUnknown: Boolean = false,
)

/** The channel packs and local-zone screens' state. */
data class ChannelsUi(
    val packsBusy: Boolean = false,
    val packsMessage: String? = null,
    val packsError: Boolean = false,
    val localLocating: Boolean = false,
    val localChannels: List<Channel> = emptyList(),
    val localMessage: String? = null,
    val localError: Boolean = false,
)

/**
 * The memory-file editor: a dump opened from the phone's storage, its channels, and the last message.
 * [readable] is false when the file could not be read whole; such a file is never edited or saved.
 */
data class MemoryEditorUi(
    val fileName: String? = null,
    val zones: List<String> = emptyList(),
    val channels: List<dev.lodestone.companion.data.MemoryFileChannel> = emptyList(),
    val problems: List<String> = emptyList(),
    val readable: Boolean = false,
    val dirty: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
)

data class SettingsUi(
    val theme: ThemeChoice = ThemeChoice.System,
    val fastLink: Boolean = false,
    val demo: Boolean = false,
    val dailyCheck: Boolean = true,
    val hasToken: Boolean = false,
    val versionName: String = "0.1.0",
    val versionCode: Int = 1,
)

/** The setup wizard's callsign and region steps. */
data class SetupWizardUi(
    val loading: Boolean = true,
    val callsign: String = "",
    val region: Int = 0,
    val regionName: String = "unset",
    /** The radio these values were read from ([Device.id]); null when nothing was loaded yet. */
    val loadedDeviceId: String? = null,
    val saving: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
)

/** Everything the screens do; the defaults do nothing so previews and screenshots need no wiring. */
open class AppActions {
    open fun scan() {}
    open fun stopScan() {}
    open fun connect(device: Device, mode: LinkMode) {}
    open fun disconnect() {}
    open fun submitPin(pin: String) {}
    open fun step(slot: Int, steps: Int) {}
    open fun makeActive(slot: Int) {}
    open fun beacon() {}
    open fun tuneChannel(slot: Int, number: Int) {}
    /** Loads a built-in channel pack into the radio's free channel numbers; the local zone reads positions. */
    open fun loadChannelPack(packId: Int) {}
    /** Opens the memory-file editor (Channels, Edit a memory file). */
    open fun openMemoryEditor() {}
    /** Opens Android's file picker for a memory dump. */
    open fun pickMemoryFile() {}
    /** Applies the edit dialog's values to one channel; the message says why a refused edit was refused. */
    open fun editMemoryChannel(number: Int, edit: dev.lodestone.companion.data.MemoryChannelEdit) {}
    /** Writes the rendered file to a new place the person picks. */
    open fun saveMemoryEditorAs() {}
    /** Writes the rendered file back over the one that was opened, keeping the old bytes as a backup. */
    open fun saveMemoryEditor() {}
    /** Closes the editor and forgets the file. */
    open fun closeMemoryEditor() {}
    /** Reads the radio's settings record for the setup wizard's callsign and region steps. */
    open fun loadSetupWizard() {}
    /** Writes the wizard's callsign to the radio and verifies the read-back. */
    open fun saveSetupWizard(callsign: String) {}
    open fun localZoneLocate() {}
    /** Saves the settings and channel records before an update, diffs them after, and restores them. */
    open fun snapshotSave() {}
    open fun snapshotCheck() {}
    open fun snapshotRestore() {}
    /** [sameRadio]: the person confirmed the radio by name, where the app could not tell. */
    open fun snapshotConfirm(sameRadio: Boolean = false) {}
    open fun snapshotCancel() {}
    /** M10 radiosonde capture from audio; receive only, nothing stored. */
    open fun radiosondeListen(enabled: Boolean) {}
    /** Fetches the latest HF outlook report from NOAA SWPC; receive only, cached on the phone. */
    open fun outlookRefresh() {}
    open fun setFrequency(slot: Int, mhz: Double) {}
    open fun setMode(slot: Int, mode: Int) {}
    open fun refreshScreen() {}
    /** Reads the radio's own read-only `bench`/`ui radio` readback; null when it cannot be read. */
    open suspend fun readBenchTelemetry(): String? = null
    open fun refreshWaypoints() {}
    open suspend fun pressLiveKey(
        snapshot: dev.lodestone.companion.session.Snapshot,
        code: Int,
        press: dev.lodestone.companion.session.Press,
        steps: Int,
    ): dev.lodestone.companion.session.KeyResult? = null
    /** Live View hold-to-talk (0 9 2 6): [press] is the gesture's token, [finger] its fresh token. */
    open suspend fun pttDown(press: dev.lodestone.companion.session.PttPress, slot: Int, finger: () -> Boolean): dev.lodestone.companion.session.KeyResult? = null
    /** Lets go of a hold-to-talk press; a null press releases whatever is current. */
    open fun pttUp(press: dev.lodestone.companion.session.PttPress?) {}
    /** Live View opened or closed: a visit's mirror is torn down when it ends. */
    open fun enterLiveView() {}
    open fun leaveLiveView() {}
    /** Shares the mirror's pages as pictures. */
    open fun screenshot() {}
    open fun ft8Mode(mode: dev.lodestone.companion.ft8.Ft8Mode) {}
    /** Sends one FT8 transmission: the message, the USB dial in MHz and the measured slope in milli-Hz per gain step. */
    open fun ft8Send(message: String, dialMHz: Double, slopeMilliHz: Int) {}
    /** Stops the FT8 transmission at once. */
    open fun ft8Stop() {}
    /** Card lode-pa-cal: one calibration command; the result is null on success or a message for the screen. */
    open suspend fun paCalStart(confirmed: Boolean): String? = null
    open suspend fun paCalCancel(): String? = null
    open suspend fun paCalSave(): String? = null
    open suspend fun paCalReset(): String? = null
    open suspend fun paCalWatts(point: Int, watts: Int): String? = null
    open suspend fun paCalSkip(point: Int): String? = null
    /** The session state, or null when the firmware has no calibration or the link is not ready. */
    open suspend fun paCalState(): PaCalState? = null
    open fun rttyListen(enabled: Boolean) {}
    open fun rttyReverse(enabled: Boolean) {}
    open fun ft8Listen(enabled: Boolean) {}
    open fun rad950AudioMode(mode: dev.lodestone.companion.rad950.Rad950Mode) {}
    open fun rad950AudioListen(enabled: Boolean) {}
    open fun refreshRad950() {}
    open fun setRad950Offset(offsetMs: Int) {}
    open fun resetRad950Offset() {}
    open fun clearRad950Telemetry() {}
    open fun sstvMode(m: dev.lodestone.companion.protocol.SstvMode) {}
    open fun sstvPrepare() {}
    open fun sstvSend() {}
    open fun sstvExport(item: SstvItem) {}
    open fun importCsvSample() {}
    open fun pickCsv() {}
    /** The shortwave guide's own CSV picker (More, Shortwave guide, Import CSV). */
    open fun pickGuideCsv() {}
    open fun clearGuideCsv() {}
    open fun nearbyPreview() {}
    open fun findNearby() {}
    open fun confirmNearbyAccess(index: Int, confirmed: Boolean) {}
    open fun prepareNearbyUpdate() {}
    open fun applyNearbyPreview() {}
    open fun cancelNearbyPreview() {}
    open fun clearRepeaters() {}
    open fun setSubsetParams(p: dev.lodestone.companion.data.SubsetParams) {}
    /** The shortwave schedule: open it from the HF screen, download the season file, import one, type a frequency. */
    open fun openEibi() {}
    open fun eibiDownload() {}
    open fun eibiPickFile() {}
    open fun eibiRemove() {}
    open fun eibiSetManual() {}
    open fun eibiClearManual() {}
    open fun eibiManualText(text: String) {}
    open fun eibiSearch(text: String) {}
    /** Bumps the screen's UTC clock, so the readout and the listings follow the passing time. */
    open fun eibiTick() {}
    /** The airport list: one foreground coarse fix, a pick, a confirm that writes the channels, and a cancel. */
    open fun airportLocate() {}
    open fun airportPick(airport: dev.lodestone.companion.data.NearbyAirport) {}
    open fun airportConfirm() {}
    open fun airportCancel() {}
    open fun sendSubset() {}
    open fun satRefresh() {}
    open fun satImport() {}
    open fun satSync() {}
    open fun satTogglePin(norad: Int) {}
    open fun satParams(p: dev.lodestone.companion.sat.SatSubsetParams) {}
    open fun satAddCustom(e: dev.lodestone.companion.sat.CustomEntry) {}
    open fun satRemoveCustom(norad: Int) {}
    open fun send(to: String, text: String) {}
    open fun delete(m: AprsMessage) {}
    /** Saves a quick message on the radio (LINK-54); a null text restores the radio's own. The result is null or why it refused. */
    open fun saveQuickMessage(index: Int, text: String?, onResult: (String?) -> Unit) {}
    /** Adds or renames a radio contact (APRS-42). The result is null or why the radio refused. */
    open fun saveRadioContact(call: String, name: String, onResult: (String?) -> Unit) {}
    open fun deleteRadioContact(contact: dev.lodestone.companion.protocol.RadioContact, onResult: (String?) -> Unit) {}
    /** Reads the radio's auto reply settings (APRS-57); the result is null or why it refused. */
    open suspend fun readAutoReply(): dev.lodestone.companion.protocol.AutoReply? = null
    /** Writes the radio's auto reply settings (APRS-57); the result is null or why it refused. */
    open suspend fun saveAutoReply(reply: dev.lodestone.companion.protocol.AutoReply): String? = null
    open fun clearSendResult() {}
    /** Sends an ICS-213 general message as numbered APRS parts (validated first); a later card adds Winlink. */
    open fun sendIcs213(form: Ics213Form) {}
    open fun clearIcs213Note() {}
    /** APRSLink (WLNK-1) email over ordinary APRS messages; the password is typed for one exchange. */
    open fun mailPassword(password: String) {}
    open fun mailTo(to: String) {}
    open fun mailSubject(subject: String) {}
    open fun mailLine(line: String) {}
    open fun mailLogin(password: String) {}
    open fun mailBegin(to: String, subject: String) {}
    open fun mailSendLine(line: String) {}
    open fun mailFinish() {}
    open fun mailCancel() {}
    open fun mailRefreshInbox() {}
    open fun mailRead(number: String) {}
    open fun mailClearNote() {}
    open fun kissParams(txDelayMs: Int, p: Int, slotMs: Int) {}
    open fun kissSend(source: String, text: String) {}
    open fun setTheme(t: ThemeChoice) {}
    open fun setFastLink(on: Boolean) {}
    open fun setDemo(on: Boolean) {}
    open fun logContact(c: Contact) {}
    open fun updateContact(c: Contact) {}
    open fun deleteContact(id: String) {}
    open fun clearContacts() {}
    open fun shareAdifSnapshot() {}
    open fun adifText(): String = ""
    open fun setDailyCheck(on: Boolean) {}
    open fun saveToken(token: String) {}
    open fun clearToken() {}
    open fun checkUpdate() {}
    open fun startUpdate() {}
    open fun notNowUpdate() {}
    open fun cancelUpdate() {}
    open fun allowInstall() {}
    open fun continueInstall() {}
    open fun dismissUpdate() {}
    /** Connection generation from the radio session. Zero when the screen has no session. */
    open fun sessionId(): Long = 0
    open suspend fun readDigi(session: Long): dev.lodestone.companion.protocol.DigiRecord? = null
    open suspend fun applyDigi(session: Long, expected: Int, desired: Int): dev.lodestone.companion.protocol.DigiRecord? = null
    /** Reads a whole settings record (what 1 SETTINGS, 5 APRS or 14 RADIO); throws on a stale session or a refusal. */
    open suspend fun readSettingRecord(session: Long, what: Int): ByteArray = byteArrayOf()
    /** Writes a whole settings record and reads it back; null when the read-back matches. [region] is the general record's region, which the radio uses to normalize an APRS frequency. */
    open suspend fun writeSettingRecord(session: Long, what: Int, record: ByteArray, region: Int? = null): String? = "Not connected."
    /** Reads the event log. The screen calls this only after the opt-in switch is turned on. */
    open fun readLog(onResult: (Result<List<dev.lodestone.companion.protocol.LogRecord>>) -> Unit) {}

    open fun startNet(name: String, frequencyMhz: Double, mode: String) {}
    open fun checkIn(callsign: String, nameNote: String, lat: Double?, lon: Double?, traffic: Traffic? = null) {}
    open fun setTraffic(callsign: String, traffic: Traffic) {}
    open fun answerRollCall(callsign: String, answered: Boolean) {}
    open fun checkOut(callsign: String) {}
    open fun closeNet() {}
    open fun netReportText(net: NetSession): String = ""
}

typealias SendOutcome = SendResult?

sealed interface ImportStatus {
    data object Idle : ImportStatus
    data class Parsed(val fileName: String, val repeaters: Int, val withPosition: Int, val skipped: Int, val added: Int, val warnings: List<String>) : ImportStatus
    data class Error(val message: String) : ImportStatus
}

/** One row of the repeater list: the repeater, its distance and bearing from the radio, and whether it is in the subset for the radio. */
data class RepeaterRow(val repeater: dev.lodestone.companion.data.Repeater, val distanceKm: Double?, val bearingDeg: Double?, val inSubset: Boolean)

data class RepeaterUi(
    val total: Int = 0,
    val withPosition: Int = 0,
    val rows: List<RepeaterRow> = emptyList(),
    val params: dev.lodestone.companion.data.SubsetParams = dev.lodestone.companion.data.SubsetParams(),
    val subset: dev.lodestone.companion.data.SubsetResult? = null,
    /** Whether the radio's position is known (the subset needs it). */
    val hasOrigin: Boolean = false,
    val import: ImportStatus = ImportStatus.Idle,
    val sendStatus: String? = null,
    /** True in demo mode: a real radio's channel record format is not wired in this build yet. */
    val canSend: Boolean = false,
    val nearby: NearbyUi? = null,
)

data class NearbyUi(
    val hasCsv: Boolean = false,
    val locating: Boolean = false,
    val message: String? = null,
    val preview: dev.lodestone.companion.data.NearbyPreview? = null,
    val canPrepare: Boolean = false,
    val confirmedAccess: Set<Int> = emptySet(),
    val working: Boolean = false,
    val changes: List<NearbySlotChange> = emptyList(),
    val report: dev.lodestone.companion.session.NearbyWriteReport? = null,
)

data class NearbySlotChange(
    val index: Int,
    val previous: dev.lodestone.companion.protocol.NearbyWire.Tuning?,
    val replacement: dev.lodestone.companion.protocol.NearbyWire.Tuning?,
)

/** One channel a confirm would write: its number, the kind it keeps and its 10 Hz frequency. */
data class AirportChannel(val number: Int, val kind: String, val freq10Hz: Long)

/** A picked airport whose frequencies are waiting for a confirm: the rows and the numbers they would take. */
data class AirportConfirm(
    val ident: String,
    val name: String,
    val miles: Double,
    val rows: List<AirportChannel>,
    /** The numbers this confirm would take, once the free numbers are known; empty until then. */
    val retryNumbers: List<Int>? = null,
)

/**
 * The nearby airports screen's state: the last fix's nearest list, the picked airport's confirm, a message, and
 * whether a location request is out. Nothing here carries a stored fix: the coordinates live only for one lookup.
 */
data class AirportUi(
    val nearby: List<dev.lodestone.companion.data.NearbyAirport> = emptyList(),
    val picked: dev.lodestone.companion.data.NearbyAirport? = null,
    val confirmed: AirportConfirm? = null,
    val locating: Boolean = false,
    /** While the whole channel listing is being read: pages done and total index; null when not reading. */
    val reading: Pair<Int, Int>? = null,
    /** A write is under way. */
    val busy: Boolean = false,
    /** What the last write did, including a partial one, for the user to read. */
    val written: String? = null,
    val message: String? = null,
    val error: Boolean = false,
)
