// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import android.app.Application
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.lodestone.companion.ft8.Ft8Controller
import dev.lodestone.companion.ft8.Ft8Mode
import dev.lodestone.companion.ft8.encodeTones
import dev.lodestone.companion.ft8.Ft8State
import dev.lodestone.companion.ft8.audio.AudioRecordSource
import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.guide.ShortwaveGuide
import dev.lodestone.companion.guide.ShortwaveGuideUi
import dev.lodestone.companion.rad950.Rad950Controller
import dev.lodestone.companion.rad950.Rad950Mode
import dev.lodestone.companion.rad950.Rad950State
import dev.lodestone.companion.rtty.RttyController
import dev.lodestone.companion.rtty.RttyState
import dev.lodestone.companion.sonde.M10AudioDecoder
import dev.lodestone.companion.data.*
import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.*
import dev.lodestone.companion.ui.*
import dev.lodestone.companion.update.*
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)
    private val tokens: TokenStore = runCatching { EncryptedTokenStore(app) }.getOrElse { MemoryTokenStore() }
    private val notifications = MessageNotifications(app)
    private val audio = getApplication<Application>().getSystemService(AudioManager::class.java)
    /** An incoming call or another app taking audio focus ends a hold-to-talk press. */
    private val audioFocus: AudioManager.OnAudioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) actions.pttUp(null)
    }
    /** Every new inbound message, for the APRSLink exchange's gateway; the notification is the same event. */
    private val _inbound = MutableSharedFlow<AprsMessage>(extraBufferCapacity = 64)
    val inbound: SharedFlow<AprsMessage> = _inbound
    private val notifier = RadioSession.InboundNotifier { m -> notifications.post(m); _inbound.tryEmit(m) }
    private val bleSession by lazy { RadioSession(BleTransport(app), viewModelScope, notifier = notifier) }
    /** Visible for tests: the demo session's transport, so tests can count the wizard's writes. */
    internal val mockTransport = MockTransport(MockRadio(nearbyWritable = true))
    private val mockSession by lazy {
        // The demo session feeds the same inbound flow as a real one, so the APRSLink exchange can hear
        // the demo radio's replies; it posts no notification of its own.
        RadioSession(mockTransport, viewModelScope, notifier = RadioSession.InboundNotifier { m -> _inbound.tryEmit(m) })
            .also { it.demo = true }
    }
    private val settings = MutableStateFlow(read())
    private val session = MutableStateFlow<RadioSession?>(null)
    private val sendResult = MutableStateFlow<SendResult?>(null)
    private val mailUi = MutableStateFlow(AprsMailUi())
    private var mail: AprsMail? = null
    private var mailGateway: SessionAprsMailGateway? = null
    private val ics213Note = MutableStateFlow<String?>(null)
    private val ics213Sending = MutableStateFlow<Ics213Sending?>(null)
    private val ics213SendGuard = Ics213SendGuard()
    private val gpsLoading = MutableStateFlow(false)
    private val gpsError = MutableStateFlow<String?>(null)
    /** Why the radio refused the last tune or slot change, or null when it took it. */
    private val radioError = MutableStateFlow<String?>(null)
    private val sstv = MutableStateFlow(SstvUi())
    private val prepared = MutableStateFlow(false)
    private val airportUi = MutableStateFlow(AirportUi())
    private val channelsUi = MutableStateFlow(ChannelsUi())
    private val setupWizardUi = MutableStateFlow(SetupWizardUi())
    private val guideUi = MutableStateFlow(ShortwaveGuideUi())
    private val radiosondeUi = MutableStateFlow(RadiosondeUi())
    private val memoryEditorUi = MutableStateFlow(MemoryEditorUi())
    private var memoryEditor: dev.lodestone.companion.data.MemoryEditor? = null
    private var memoryFileName: String? = null
    /** The file the open dump came from, so an activity recreate cannot lose the destination of Save. */
    var memoryUri: Uri? = null
    private val snapshotFile = java.io.File(app.filesDir, "settings_snapshot.bin")
    private var savedSnapshot: SettingsSnapshot? =
        runCatching { if (snapshotFile.isFile) SettingsSnapshot.decode(snapshotFile.readBytes()) else null }.getOrNull()
    /** The demo radio's snapshot: in memory only, so it never replaces the one of a real radio. */
    private var demoSnapshot: SettingsSnapshot? = null
    private val snapshotUi = MutableStateFlow(SnapshotUi().holding(savedSnapshot))
    /** The connection a restore was asked for on: the session object and its generation. */
    private var snapshotConfirmFor: Pair<RadioSession, Long>? = null

    private fun SnapshotUi.holding(snap: SettingsSnapshot?) =
        copy(saved = snap != null, savedChannels = snap?.channels?.size ?: 0, savedCallsign = snap?.callsign ?: "")

    private fun snapshotOf(radio: RadioSession) = if (radio.demo) demoSnapshot else savedSnapshot
    private var radiosondeThread: Thread? = null
    private var radiosondeInput: AudioRecordSource? = null
    private val airportExtract = MutableStateFlow<AirportExtract?>(null)
    /** Set by the activity: asks Android for one foreground coarse fix and hands the coordinates back once. */
    var locationRequest: ((onFix: (ForegroundFix) -> Unit, onError: (String) -> Unit) -> Unit)? = null

    private val store: RepeaterStore = runCatching { SqliteRepeaterStore(app) }.getOrElse { MemoryRepeaterStore() }
    /** One long-lived file store: every real-file mutation shares its mutex, across demo toggles. */
    private val fileContacts = FileContactLogStore(app)
    /** The store the log is read from and written to right now (the demo one is in memory only). */
    @Volatile private var contactStore: ContactLogStore = if (prefs.demo) newDemoContactStore() else fileContacts
    private val contactList = MutableStateFlow<List<Contact>>(emptyList())
    private val contactError = MutableStateFlow<String?>(null)
    /** Serializes store mutation plus the list refresh, so an older refresh can never overwrite a newer one. */
    private val contactJobs = kotlinx.coroutines.sync.Mutex()
    private val basemap = MutableStateFlow<Basemap?>(null)
    private val repeaterList = MutableStateFlow<List<Repeater>>(emptyList())
    private val subsetParams = MutableStateFlow(SubsetParams())
    private val importStatus = MutableStateFlow<ImportStatus>(ImportStatus.Idle)
    private val sendStatus = MutableStateFlow<String?>(null)
    private val realNetStore by lazy { FileNetStore(app) }
    private val demoNetStore by lazy {
        val opened = 1_765_046_400_000L
        val sample = NetSession(1L, "Demo practice net", 146.520, "FM", opened, opened + 900_000, entries = listOf(
            NetEntry("N0DEMO", checkedInAtMs = opened + 60_000, checkedOutAtMs = opened + 800_000, rollCall = RollCall.Answered),
            NetEntry("W0DEMO", checkedInAtMs = opened + 120_000, traffic = Traffic.Priority, rollCall = RollCall.NoAnswer),
        ))
        MemoryNetStore(NetState(history = listOf(sample)))
    }
    private val netError = MutableStateFlow<String?>(null)
    private val netEdits = Mutex()
    private val eibiRepo = EibiRepository(SeasonHttp(), FileEibiCache(java.io.File(app.filesDir, "eibi")), "Lodestone-Companion/${BuildConfig.VERSION_NAME}")
    private val eibiUi = MutableStateFlow(EibiUi())

    private suspend fun netStore(demo: Boolean): NetStore =
        if (demo) demoNetStore else withContext(Dispatchers.IO) { realNetStore }

    private val netState = settings.map { it.demo }.distinctUntilChanged().flatMapLatest { demo ->
        netStore(demo).state
    }.onStart { emit(NetState()) }

    private fun editNet(action: suspend NetStore.() -> Unit) {
        val demo = settings.value.demo
        viewModelScope.launch {
            netEdits.withLock {
                netError.value = null
                try {
                    netStore(demo).action()
                } catch (_: java.io.IOException) {
                    netError.value = "Could not save the net roster."
                }
            }
        }
    }
    private val nearbySource by lazy { NearbySource.create(app) }
    @Volatile private var nearbyRevision = 0L
    private var nearbySnapshot: NearbySnapshot? = null
    private val nearbyUi = MutableStateFlow<NearbyUi?>(NearbyUi())
    private var nearbyExpiry: Job? = null
    private var nearbyConnectionWatch: Job? = null
    private var nearbyBinding: NearbyBinding? = null
    private var nearbyPrepared: NearbyPrepared? = null

    private class NearbyBinding(val radio: RadioSession, val generation: Long, val dryTx: Boolean) {
        @Volatile var invalidated = false
    }
    private data class NearbyPrepared(val bank: NearbyBank, val replacements: Map<Int, NearbyWire.Tuning>)
    /** Set by the activity: opens Android's file picker. */
    var picker: (() -> Unit)? = null
    /** Set by the activity: opens Android's file picker for a .tle or CelesTrak .json file. */
    var tlePicker: (() -> Unit)? = null
    /** Set by the activity: opens Android's file picker for an EiBi season CSV. */
    var eibiPicker: (() -> Unit)? = null
    /** Set by the activity: opens Android's file picker for the shortwave guide's CSV. */
    var guidePicker: (() -> Unit)? = null
    /** Set by the activity: opens Android's file picker for a memory dump. */
    var memoryPicker: (() -> Unit)? = null
    /** Set by the activity: opens Android's save picker for a memory dump. */
    var memorySaver: (() -> Unit)? = null
    /** Set by the activity: writes the open memory dump back over itself, keeping the old bytes. */
    var memorySaverInPlace: (() -> Unit)? = null
    /** Set by the activity: opens a More route, so a screen's button can navigate. */
    var openRoute: ((Route) -> Unit)? = null
    var audioPermissionRequest: (() -> Unit)? = null
    var audioPermissionCancel: (() -> Unit)? = null
    /** The microphone source both audio features share; tests substitute a fake. */
    internal var audioSourceFactory: () -> AudioSource = { AudioRecordSource(app) }
    private val rtty = RttyController({ audioSourceFactory() })
    private val ft8 = Ft8Controller(viewModelScope, { audioSourceFactory() })
    private val rad950Audio = Rad950Controller(viewModelScope, { audioSourceFactory() })

    /** Which feature asked for the microphone, so a grant starts only that one. */
    private enum class AudioRequester { Ft8, Rad950, Radiosonde, Rtty }
    private var pendingAudioRequester: AudioRequester? = null
    private var audioHandoff: Job? = null
    @Volatile private var handoffGeneration = 0
    internal var micReleaseTimeoutMs = 2_000L
    private var radiosondePermissionPermanentlyDenied = false

    private fun cancelAudioHandoff() {
        handoffGeneration++
        audioHandoff?.cancel()
        audioHandoff = null
    }

    private fun AudioRequester.others() = AudioRequester.entries.filterNot { it == this }

    private fun AudioRequester.stopListening() = when (this) {
        AudioRequester.Ft8 -> ft8.stopListening()
        AudioRequester.Rtty -> rtty.stopListening()
        AudioRequester.Rad950 -> rad950Audio.stopListening()
        AudioRequester.Radiosonde -> stopRadiosonde()
    }

    private fun AudioRequester.awaitRelease(timeoutMs: Long): Boolean = when (this) {
        AudioRequester.Ft8 -> ft8.awaitRelease(timeoutMs)
        AudioRequester.Rtty -> rtty.awaitRelease(timeoutMs)
        AudioRequester.Rad950 -> rad950Audio.awaitRelease(timeoutMs)
        AudioRequester.Radiosonde -> awaitRadiosondeRelease(timeoutMs)
    }

    /** Wait for the radiosonde capture thread to finish, so the microphone is really free. */
    private fun awaitRadiosondeRelease(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (radiosondeThread?.isAlive == true && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20)
        }
        return radiosondeThread?.isAlive != true
    }

    private fun AudioRequester.failStart(message: String) {
        when (this) {
            AudioRequester.Ft8 -> ft8.failStart(message)
            AudioRequester.Rtty -> rtty.failStart(message)
            AudioRequester.Rad950 -> rad950Audio.failStart(message)
            AudioRequester.Radiosonde -> radiosondeUi.update { it.copy(error = message) }
        }
    }

    private fun AudioRequester.deliverPermission(granted: Boolean, permanent: Boolean) {
        when (this) {
            AudioRequester.Ft8 -> ft8.onPermission(granted, permanent)
            AudioRequester.Rtty -> rtty.onPermission(granted, permanent)
            AudioRequester.Rad950 -> rad950Audio.onPermission(granted, permanent)
            AudioRequester.Radiosonde -> {
                if (!granted) {
                    radiosondePermissionPermanentlyDenied = permanent
                    radiosondeUi.update { it.copy(error = "Microphone permission is required.") }
                } else {
                    startRadiosonde()
                }
            }
        }
    }

    fun onAudioPermission(granted: Boolean, permanent: Boolean) {
        val requester = pendingAudioRequester
        pendingAudioRequester = null
        if (granted) radiosondePermissionPermanentlyDenied = false
        if (granted && requester != null) {
            // One microphone: stop every other listener and wait until each has really released its
            // audio source before the requester opens the microphone. The stop and the wait run off
            // the main thread, and the requester is revalidated before the replacement starts.
            val others = requester.others()
            cancelAudioHandoff()
            val generation = handoffGeneration
            val job = viewModelScope.launch(Dispatchers.Default) {
                others.forEach { it.stopListening() }
                val released = others.all { it.awaitRelease(micReleaseTimeoutMs) }
                withContext(Dispatchers.Main) {
                    if (handoffGeneration != generation) return@withContext
                    audioHandoff = null
                    if (!released) {
                        requester.failStart("The microphone is still in use. Try again.")
                    } else {
                        requester.deliverPermission(granted, permanent)
                    }
                }
            }
            audioHandoff = job
            return
        }
        cancelAudioHandoff()
        requester?.deliverPermission(granted, permanent)
    }
    fun pauseFt8Capture() {
        // Keep pendingAudioRequester intact: Android pauses the activity while the system
        // permission dialog is visible, and MainActivity delivers the result on resume.
        cancelAudioHandoff()
        ft8.stopListening()
        rtty.stopListening()
        rad950Audio.stopListening()
        stopRadiosonde()
    }

    // Android grants the microphone to the app. Each listener shows its own denial.
    internal fun resolveAudioPermission(granted: Boolean, request: () -> Unit) {
        val denied = ft8.state.value.permissionPermanentlyDenied || rad950Audio.state.value.permissionPermanentlyDenied ||
            rtty.state.value.permissionPermanentlyDenied || radiosondePermissionPermanentlyDenied
        if (granted || denied) onAudioPermission(granted, permanent = !granted)
        else request()
    }

    override fun onCleared() {
        MessageNotifications.replyHandler = null
        cancelAudioHandoff()
        stopRadiosonde()
        ft8.close()
        rtty.close()
        rad950Audio.close()
        super.onCleared()
    }

    private fun startRadiosonde() {
        if (radiosondeThread?.isAlive == true) return
        val input = AudioRecordSource(getApplication())
        radiosondeInput = input
        radiosondeUi.update { it.copy(listening = true, error = null, inputName = null) }
        radiosondeThread = Thread({
            try {
                input.start(M10AudioDecoder.SAMPLE_RATE_HZ)
                val decoder = M10AudioDecoder()
                val buffer = ShortArray(960)
                while (radiosondeUi.value.listening) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    for (i in 0 until count) {
                        val fix = decoder.pushSample(buffer[i].toInt()) ?: continue
                        radiosondeUi.update {
                            if (it.listening) {
                                it.copy(inputName = input.routedName(), fixes = (listOf(fix) + it.fixes).take(100))
                            } else it
                        }
                    }
                }
            } catch (_: SecurityException) {
                radiosondeUi.update { if (it.listening) it.copy(error = "Microphone permission is required.") else it }
            } catch (_: Exception) {
                radiosondeUi.update { if (it.listening) it.copy(error = "Audio input is unavailable.") else it }
            } finally {
                runCatching { input.close() }
                radiosondeUi.update { it.copy(listening = false) }
            }
        }, "radiosonde audio capture").also { it.start() }
    }

    private fun stopRadiosonde() {
        radiosondeUi.update { it.copy(listening = false) }
        val input = radiosondeInput
        radiosondeInput = null
        runCatching { input?.stop() }
    }

    private val satRepo = dev.lodestone.companion.sat.SatRepository(dev.lodestone.companion.sat.HttpsSatHttp(), dev.lodestone.companion.sat.FileSatCache(java.io.File(app.filesDir, "satellites")), "Lodestone-Companion/${BuildConfig.VERSION_NAME}")
    private val satState = MutableStateFlow(dev.lodestone.companion.sat.SatState())
    private val outlookRepo = dev.lodestone.companion.outlook.OutlookRepository(dev.lodestone.companion.sat.HttpsSatHttp(), dev.lodestone.companion.sat.FileSatCache(java.io.File(app.filesDir, "outlook")), "Lodestone-Companion/${BuildConfig.VERSION_NAME}")
    private val outlookUi = MutableStateFlow(OutlookUi())
    private val satParamsFlow = MutableStateFlow(dev.lodestone.companion.sat.SatSubsetParams())
    private val satFlags = MutableStateFlow(SatFlags())
    private val mirrorNote = MutableStateFlow<String?>(null)
    private val mirrorShare = dev.lodestone.companion.mirror.MirrorShare(
        dev.lodestone.companion.mirror.MirrorIntents.root(app), dev.lodestone.companion.mirror.MirrorIntents.clock(), dev.lodestone.companion.mirror.MirrorPages::png,
    )    /** Where the radio was when the passes were last worked out: they are worked out again when it moves 10 km or more. */
    private val satPlace = MutableStateFlow<Pair<Double, Double>?>(null)
    private val satTick = MutableStateFlow(0L)
    private val satView: StateFlow<SatUi> = combine(satState, satParamsFlow, satPlace, satTick) { st, p, place, _ -> st to (p to place) }
        .mapLatest { (st, pp) -> SatUiBuilder.build(st, pp.second?.first, pp.second?.second, pp.first, System.currentTimeMillis() / 1000) }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, SatUi())

    val updater = Updater(BuildConfig.UPDATE_REPO, prefs, tokens, HttpsUpdateHttp(), AndroidUpdatePlatform(app), viewModelScope, app.cacheDir)

    private fun read() = SettingsUi(prefs.theme, prefs.fastLink, prefs.demo, prefs.dailyCheck, tokens.hasToken, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    private fun cur() = session.value ?: (if (prefs.demo) mockSession else bleSession).also { session.value = it }

    private inline fun <T> fromSession(crossinline f: (RadioSession) -> Flow<T>, initial: T): Flow<T> =
        session.filterNotNull().flatMapLatest { f(it) }.onStart { emit(initial) }

    val ui: StateFlow<AppUiState> = combine(
        listOf(
            fromSession({ it.connection }, ConnectionUi()), fromSession({ it.radio }, null), fromSession({ it.channels }, emptyList()),
            fromSession({ it.stations }, emptyList()), fromSession({ it.messages }, emptyList()), fromSession({ it.screen }, emptyList()),
            fromSession({ it.kiss }, KissUi()), settings, updater.ui, sstv, prepared, sendResult,
            repeaterList, subsetParams, importStatus, sendStatus, fromSession({ it.rad950 }, Rad950Ui()), basemap,
            satView, satFlags, ft8.state, airportUi, fromSession<Snapshot?>({ it.mirror }, null), mirrorNote,
            nearbyUi, netState, netError, contactList, contactError, ics213Note, ics213Sending,
            channelsUi, setupWizardUi,
            rad950Audio.state,
            radiosondeUi,
            fromSession({ it.waypoints }, emptyList()), gpsLoading, gpsError,
            fromSession({ it.quick }, emptyList()), fromSession({ it.radioContacts }, emptyList()),
            fromSession({ it.autoReply }, null),
            snapshotUi,
            radioError,
            outlookUi,
            eibiUi,
            guideUi,
            rtty.state,
            mailUi,
            memoryEditorUi,
        ),
    ) { v ->
        @Suppress("UNCHECKED_CAST")
        AppUiState(v[0] as ConnectionUi, v[1] as RadioState?, v[2] as List<Channel>, v[3] as List<Station>, v[4] as List<AprsMessage>, v[5] as List<String>,
            v[6] as KissUi, v[7] as SettingsUi, v[8] as UpdateUi, v[9] as SstvUi, sstvPrepared = v[10] as Boolean, sendResult = v[11] as SendResult?,
            repeaters = buildRepeaterUi(v[12] as List<Repeater>, v[1] as RadioState?, v[13] as SubsetParams, v[14] as ImportStatus, v[15] as String?, (v[7] as SettingsUi).demo).copy(nearby = v[24] as NearbyUi?),
            rad950 = v[16] as Rad950Ui, basemap = v[17] as Basemap?,
            sat = (v[19] as SatFlags).let { f -> (v[18] as SatUi).copy(busy = f.busy, message = f.message, syncing = f.syncing, syncProgress = f.progress, syncStatus = f.status) },
            ft8 = v[20] as Ft8State,
            airport = v[21] as AirportUi,
            mirror = v[22] as Snapshot?, mirrorNote = v[23] as String?,
            netActive = (v[25] as NetState).activeNet, netHistory = (v[25] as NetState).history,
            netError = v[26] as String?, contacts = v[27] as List<Contact>, contactError = v[28] as String?,
            ics213Note = v[29] as String?, ics213Sending = v[30] as Ics213Sending?,
            channelsUi = v[31] as ChannelsUi,
            setupWizardUi = v[32] as SetupWizardUi,
            rad950Audio = v[33] as Rad950State,
            radiosondeUi = v[34] as RadiosondeUi,
            gpsWaypoints = v[35] as List<GpsWaypoint>, gpsLoading = v[36] as Boolean, gpsError = v[37] as String?,
            quick = v[38] as List<QuickMessage>, radioContacts = v[39] as List<RadioContact>,
            autoReply = v[40] as dev.lodestone.companion.protocol.AutoReply?,
            snapshot = v[41] as SnapshotUi,
            radioError = v[42] as String?,
            outlook = v[43] as OutlookUi,
            eibi = v[44] as EibiUi,
            guide = v[45] as ShortwaveGuideUi,
            rtty = v[46] as RttyState,
            mail = v[47] as AprsMailUi,
            memoryEditor = v[48] as MemoryEditorUi)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AppUiState())

    init {
        // Quick reply from a notification goes out through the live session, like the Messages screen's send.
        MessageNotifications.replyHandler = { to, text -> session.value?.let { s -> viewModelScope.launch { s.sendMessage(to, text) } } }
        viewModelScope.launch {
            session.filterNotNull().flatMapLatest { current -> current.connection.map { current } }.collect { current ->
                if (current === session.value && current.connection.value.stage != Stage.Ready) {
                    gpsLoading.value = false
                    gpsError.value = null
                    radioError.value = null
                }
            }
        }
        viewModelScope.launch {
            // Another connection may be another radio: a restore waiting for its confirm ends, and so does the comparison.
            session.filterNotNull().flatMapLatest { current -> current.connection.map { current to (current.session to (it.stage == Stage.Ready)) } }
                .distinctUntilChanged().collect { (radio, _) ->
                    val u = snapshotUi.value
                    val ended = u.confirming && (snapshotConfirmFor != radio to radio.session || radio.connection.value.stage != Stage.Ready)
                    if (!u.busy) snapshotUi.value = u.holding(snapshotOf(radio)).let {
                        if (ended) it.copy(confirming = false, diff = null, error = true, message = "The connection changed, so the restore was not started.")
                        else if (u.confirming) it else it.copy(diff = null)
                    }
                }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            repeaterList.value = store.all()
            val loaded = eibiRepo.load()
            eibiUi.value = eibiUi.value.copy(parsed = loaded.parsed, seasonName = eibiRepo.seasonFile?.let { Eibi.seasonName(it) }, seasonFile = eibiRepo.seasonFile, downloadedAt = loaded.downloadedAt)
        }
        contactJob { }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { basemap.value = runCatching { readBasemap() }.getOrNull() }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // A refused asset (wrong pin, wrong histogram, bad body, over the byte cap) leaves the list empty: nothing is written.
            airportExtract.value = runCatching {
                getApplication<Application>().assets.open(AirportExtract.ASSET).use { AirportExtract.load(it) }
            }.getOrNull()
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { satState.value = runCatching { satRepo.load() }.getOrElse { dev.lodestone.companion.sat.SatState() } }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val st = runCatching { outlookRepo.load() }.getOrNull()
            if (st?.report != null) {
                outlookUi.update {
                    it.copy(
                        bands = st.bands,
                        flux = st.report.flux,
                        aIndex = st.report.aIndex,
                        kIndex = st.report.kIndex,
                        message = null,
                    )
                }
            }
        }
        // the radio's position: the passes follow it when it moves 10 km or more, and the list moves on every 5 minutes
        viewModelScope.launch {
            session.filterNotNull().flatMapLatest { it.radio }.collect { r ->
                val lat = r?.latitude; val lon = r?.longitude
                val last = satPlace.value
                if (lat != null && lon != null && (last == null || Geo.distanceKm(last.first, last.second, lat, lon) >= 10.0)) satPlace.value = lat to lon
            }
        }
        viewModelScope.launch { while (true) { kotlinx.coroutines.delay(300_000); satTick.value = satTick.value + 1 } }
        cur(); updater.maybeCheckDaily()
    }

    fun importTle(name: String, text: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val msg = satRepo.importElements(name, text)
            satState.value = satRepo.state
            satFlags.value = satFlags.value.copy(message = msg)
        }
    }

    /** One read for the process. A bad file leaves the map without that layer's neighbors: null, not a throw. */
    private fun readBasemap(): Basemap? {
        val assets = getApplication<Application>().assets
        val land = assets.open("basemap/land.bin").use { Basemap.load(it) } ?: return null
        val coast = assets.open("basemap/coast.bin").use { Basemap.load(it) } ?: return null
        val borders = assets.open("basemap/borders.bin").use { Basemap.load(it) } ?: return null
        return Basemap(land.layers + coast.layers + borders.layers)
    }

    /** Imports a season file the owner chose from the phone's storage. */
    fun importEibi(text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val msg = eibiRepo.import(text)
            eibiUi.update { it.copy(message = msg, error = msg.startsWith("Import failed:"), parsed = eibiRepo.state.parsed, overHttp = false, seasonName = null, seasonFile = null, downloadedAt = null) }
        }
    }

    /** Opens a memory dump the owner chose. A file that cannot be read whole is shown, never changed. */
    fun openMemoryEditor(name: String, text: String, uri: Uri? = null) {
        memoryEditor = dev.lodestone.companion.data.MemoryEditor(text)
        memoryFileName = name
        // The destination lives here, with the editor, so an activity recreate cannot lose it.
        memoryUri = uri
        publishMemoryEditor()
    }

    /** The rendered file to write, or null when nothing readable is open. */
    fun memoryEditorText(): String? {
        val e = memoryEditor ?: return null
        if (!e.readable) return null
        return e.render()
    }

    /** The in-place save wrote the file; the editor is clean. */
    fun memorySaved() {
        memoryEditor?.markSaved()
        publishMemoryEditor("Saved.", false)
    }

    /** The save failed; the message says what happened. */
    fun memorySaveFailed(message: String) {
        publishMemoryEditor(message, true)
    }

    private fun publishMemoryEditor(message: String? = null, error: Boolean = false) {
        val e = memoryEditor
        memoryEditorUi.value = if (e == null) {
            MemoryEditorUi()
        } else {
            MemoryEditorUi(
                fileName = memoryFileName,
                zones = e.zones,
                channels = e.channels(),
                problems = e.problems,
                readable = e.readable,
                dirty = e.dirty,
                message = message,
                error = error,
            )
        }
    }

    fun importCsv(name: String, text: String) {
        val revision = clearNearby()
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { ChirpCsv.parse(text) }
            if (r.repeaters.isEmpty()) { importStatus.value = ImportStatus.Error(r.warnings.firstOrNull() ?: "No repeaters were found in that file."); return@launch }
            val (added, rows) = withContext(Dispatchers.IO) {
                val count = store.addAll(r.repeaters)
                repeaterList.value = store.all()
                count to NearbyCsv.parse(text)
            }
            importStatus.value = ImportStatus.Parsed(name, r.repeaters.size, r.withPosition, r.skipped, added, r.warnings)
            if (nearbyRevision == revision) {
                nearbySnapshot = NearbySnapshot(revision, rows)
                updateNearbyUi(NearbyUi())
            }
        }
    }

    /**
     * The guide's CSV could not be read at all (the document died or the stream threw), so say that
     * instead of handing an empty string to [importGuideCsv], which would report an empty file.
     */
    fun guideImportFailed(name: String) {
        guideUi.value = ShortwaveGuideUi(
            problems = listOf("The file could not be read."),
            fileName = name,
        )
    }

    /** The shortwave guide's CSV: parse, keep the good rows, report the bad ones. Never fatal. */
    fun importGuideCsv(name: String, text: String) {
        val r = ShortwaveGuide.parse(text)
        guideUi.value = ShortwaveGuideUi(
            userRows = r.rows,
            problems = r.problems,
            badRows = r.badRows,
            fileName = name,
            truncated = r.truncated,
        )
    }

    private fun updateNearbyUi(state: NearbyUi) {
        nearbyUi.value = state.copy(hasCsv = nearbySnapshot != null)
    }

    private fun discardNearbyPreview(message: String? = null): Long {
        nearbyExpiry?.cancel()
        nearbyConnectionWatch?.cancel()
        nearbyBinding = null
        nearbyPrepared = null
        val revision = ++nearbyRevision
        updateNearbyUi(NearbyUi(message = message))
        return revision
    }

    private fun clearNearby(): Long {
        nearbySnapshot = null
        return discardNearbyPreview()
    }

    private fun findNearby() {
        if (nearbyUi.value?.let { it.locating || it.working } == true) return
        val request = locationRequest
        if (request == null) {
            updateNearbyUi(NearbyUi(message = "Location is not available on this phone."))
            return
        }
        val revision = discardNearbyPreview()
        updateNearbyUi(NearbyUi(locating = true))
        viewModelScope.launch {
            val fetched = nearbySource.fetchOnTap()
            if (revision != nearbyRevision) return@launch
            when (fetched) {
                is NearbyFetchResult.Success -> {
                    val snapshot = NearbySnapshot(revision, fetched.rows, NearbySourceKind.HearHam, fetched.fetchedAt)
                    locateNearby(snapshot, request)
                }
                is NearbyFetchResult.Refused -> updateNearbyUi(NearbyUi(
                    message = "HearHam refresh is available after ${fetched.retryAt}.",
                ))
                NearbyFetchResult.Failed -> updateNearbyUi(NearbyUi(message = "HearHam listings could not be loaded. A failed fetch uses the day's attempt."))
            }
        }
    }

    private fun previewNearby() {
        val snapshot = nearbySnapshot ?: return
        if (nearbyUi.value?.let { it.locating || it.working } == true) return
        val request = locationRequest
        if (request == null) {
            updateNearbyUi(NearbyUi(message = "Location is not available on this phone."))
            return
        }
        val current = snapshot.copy(revision = discardNearbyPreview())
        updateNearbyUi(NearbyUi(locating = true))
        locateNearby(current, request)
    }

    private fun locateNearby(
        snapshot: NearbySnapshot,
        request: ((ForegroundFix) -> Unit, (String) -> Unit) -> Unit,
    ) {
        request(
            { fix ->
                viewModelScope.launch {
                    val preview = withContext(Dispatchers.Default) {
                        NearbySelection.preview(snapshot, fix, SystemClock.elapsedRealtime(), Instant.now())
                    }
                    if (nearbyRevision != snapshot.revision) return@launch
                    val now = SystemClock.elapsedRealtime()
                    if (preview == null || !preview.isCurrent(snapshot.revision, now)) {
                        updateNearbyUi(NearbyUi(message = "A recent location and source snapshot are required."))
                        return@launch
                    }
                    val radio = session.value
                    val binding = radio?.radio?.value?.let { NearbyBinding(radio, radio.session, it.dryTx) }
                    if (binding != null && nearbyBound(binding)) {
                        nearbyBinding = binding
                        nearbyConnectionWatch = viewModelScope.launch {
                            combine(session, radio.connection, radio.radio) { _, _, _ -> nearbyBound(binding) }
                                .first { !it }
                            binding.invalidated = true
                            if (nearbyRevision == preview.sourceRevision && nearbyUi.value?.working != true) {
                                discardNearbyPreview("Connection or radio state changed. Make a fresh preview.")
                            }
                        }
                    }
                    updateNearbyUi(NearbyUi(preview = preview, canPrepare = nearbyBinding != null))
                    nearbyExpiry = viewModelScope.launch {
                        delay(preview.expiresAtMs - now)
                        if (nearbyRevision == preview.sourceRevision && nearbyUi.value?.working != true) {
                            discardNearbyPreview("Preview expired.")
                        }
                    }
                }
            },
            { why -> if (nearbyRevision == snapshot.revision) updateNearbyUi(NearbyUi(message = why)) },
        )
    }

    private fun nearbyBound(binding: NearbyBinding): Boolean {
        val radio = binding.radio
        val state = radio.radio.value ?: return false
        val connection = radio.connection.value
        return !binding.invalidated && session.value === radio && binding.generation == radio.session &&
            connection.stage == Stage.Ready && connection.mode == LinkMode.Link &&
            connection.hello?.authorised == true && !state.keysLocked && !state.transmitting &&
            state.dryTx == binding.dryTx
    }

    private fun nearbyCurrent(preview: NearbyPreview, binding: NearbyBinding) =
        preview.isCurrent(nearbyRevision, SystemClock.elapsedRealtime()) && nearbyBound(binding)

    private fun confirmNearbyAccess(index: Int, confirmed: Boolean) {
        val ui = nearbyUi.value ?: return
        val preview = ui.preview ?: return
        val binding = nearbyBinding ?: return
        if (ui.working || !nearbyCurrent(preview, binding) ||
            preview.candidates.getOrNull(index)?.accessUnverified != true
        ) return
        nearbyPrepared = null
        val checks = if (confirmed) ui.confirmedAccess + index else ui.confirmedAccess - index
        updateNearbyUi(ui.copy(confirmedAccess = checks, changes = emptyList(), message = null))
    }

    private fun prepareNearbyUpdate() {
        val ui = nearbyUi.value ?: return
        val preview = ui.preview ?: return
        val binding = nearbyBinding ?: return
        if (ui.working || !nearbyCurrent(preview, binding)) return
        nearbyPrepared = null
        val candidates = preview.candidates.mapIndexedNotNull { index, candidate ->
            if (candidate.accessUnverified && index !in ui.confirmedAccess) return@mapIndexedNotNull null
            val c = candidate.channel
            runCatching {
                require(c.rxHz % 10L == 0L && c.txHz % 10L == 0L)
                NearbyWire.Tuning(c.rxHz / 10, c.txHz / 10, c.mode == NearbyMode.NarrowFm,
                    c.rxToneTenths, c.txToneTenths, candidate.name)
            }.getOrNull()
        }.distinct()
        if (candidates.isEmpty()) {
            updateNearbyUi(ui.copy(changes = emptyList(), message = "No selected listing can be written. Verify access where offered."))
            return
        }
        updateNearbyUi(ui.copy(working = true, changes = emptyList(), message = null))
        viewModelScope.launch {
            try {
                val bank = binding.radio.readNearbyBank { nearbyCurrent(preview, binding) }
                if (!nearbyCurrent(preview, binding)) return@launch
                val available = bank.slots.toMutableMap()
                val replacements = linkedMapOf<Int, NearbyWire.Tuning>()
                // Keep identical records in place before choosing slots for new records.
                val remaining = candidates.filter { candidate ->
                    val same = available.entries.firstOrNull { it.value == candidate } ?: return@filter true
                    replacements[same.key] = candidate
                    available.remove(same.key)
                    false
                }
                for (candidate in remaining) {
                    val index = available.entries.firstOrNull { it.value == null }?.key ?: available.keys.first()
                    replacements[index] = candidate
                    available.remove(index)
                }
                val changes = bank.slots.map { (index, previous) ->
                    NearbySlotChange(index, previous, replacements[index])
                }
                nearbyPrepared = NearbyPrepared(bank, replacements)
                updateNearbyUi(ui.copy(changes = changes, message = null))
            } catch (e: RadioSession.NoAnswer) {
                if (nearbyRevision == preview.sourceRevision) {
                    discardNearbyPreview("The radio did not answer. Make a fresh preview before retrying.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (nearbyRevision == preview.sourceRevision) {
                    updateNearbyUi(ui.copy(canPrepare = false, confirmedAccess = emptySet(), changes = emptyList(),
                        message = e.message ?: "The Nearby bank could not be read."))
                }
            } finally {
                if (nearbyRevision == preview.sourceRevision && nearbyUi.value?.working == true) {
                    discardNearbyPreview("Connection or source changed. Make a fresh preview.")
                }
            }
        }
    }

    private fun applyNearbyPreview() {
        val ui = nearbyUi.value ?: return
        val preview = ui.preview ?: return
        val binding = nearbyBinding ?: return
        val prepared = nearbyPrepared ?: return
        if (ui.working || !nearbyCurrent(preview, binding) || !binding.radio.nearbyConnectionCurrent(prepared.bank)) return
        if (ui.changes.none { it.replacement != null && it.replacement != it.previous }) return
        nearbyPrepared = null
        updateNearbyUi(ui.copy(working = true, changes = emptyList(), confirmedAccess = emptySet(), message = null))
        viewModelScope.launch {
            val result = binding.radio.applyNearbyPreview(prepared.bank, prepared.replacements) {
                nearbyCurrent(preview, binding)
            }
            if (nearbyRevision != preview.sourceRevision) return@launch
            discardNearbyPreview()
            updateNearbyUi(NearbyUi(report = result))
        }
    }

    private fun importText(name: String, text: String) = importCsv(name, text)

    /**
     * Two fictional contacts for the demo log and the screenshots. The calls are not issuable: a US call sign is
     * at most one or two prefix letters, a digit and one to three letters, so a one-letter prefix with a four-letter
     * suffix (N0CALL, N0DEMO) can never belong to a real operator.
     */
    private fun demoContact(call: String, mhz: Double, mode: String, agoSec: Int): Contact = Contact(
        id = java.util.UUID.randomUUID().toString(),
        callsign = call,
        epochMs = System.currentTimeMillis() - agoSec * 1000L,
        freqMhz = mhz,
        mode = mode,
        rstSent = "59",
        rstRcvd = "59",
        name = if (call == "N0CALL") "Net control" else null,
        comment = if (call == "N0CALL") "Weekly check-in" else null,
        stationLat = 38.0,
        stationLon = -123.0,
        ownLat = 38.0001,
        ownLon = -123.0001,
    )

    /** The one place a demo contact store is built: seeded before anything can read it, in memory only. */
    private fun newDemoContactStore(): ContactLogStore =
        MemoryContactLogStore(listOf(demoContact("N0CALL", 146.940, "FM", 60), demoContact("N0DEMO", 146.520, "FM", 120)))

    /**
     * Runs one store job off the main thread, serialized with the other contact jobs, then refreshes the list from
     * the same store if it is still the active one. An I/O or store failure becomes a message, never a crash.
     */
    private fun contactJob(block: suspend (ContactLogStore) -> Unit) {
        val target = contactStore
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            contactJobs.withLock {
                try {
                    block(target)
                    val list = target.loadAll()
                    if (contactStore === target) { contactList.value = list; contactError.value = null }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    contactError.value = "The contact log could not be updated: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private val keypad = Keypad.PressCycle()
    val actions = object : AppActions() {
        override fun startNet(name: String, frequencyMhz: Double, mode: String) =
            editNet { startNet(name, frequencyMhz, mode) }
        override fun checkIn(callsign: String, nameNote: String, lat: Double?, lon: Double?, traffic: Traffic?) =
            editNet { checkIn(callsign, nameNote, lat, lon, traffic) }
        override fun setTraffic(callsign: String, traffic: Traffic) = editNet { setTraffic(callsign, traffic) }
        override fun answerRollCall(callsign: String, answered: Boolean) = editNet { answerRollCall(callsign, answered) }
        override fun checkOut(callsign: String) = editNet { checkOut(callsign) }
        override fun closeNet() = editNet { closeNet() }
        override fun netReportText(net: NetSession): String = report(net)


        override fun scan() = cur().startScan()
        override fun stopScan() = cur().stopScan()
        override fun connect(device: Device, mode: LinkMode) {
            viewModelScope.launch {
                val current = cur()
                if (current.demo) mockTransport.radio.mode = mode
                current.connect(device.id, mode, fast = prefs.fastLink)
            }
        }
        override fun disconnect() = cur().disconnect()
        override fun refreshWaypoints() {
            val current = cur()
            if (gpsLoading.value || current.connection.value.stage != Stage.Ready || current.connection.value.mode != LinkMode.Link) return
            gpsLoading.value = true
            gpsError.value = null
            val generation = current.session
            viewModelScope.launch {
                try {
                    current.refreshWaypoints()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (session.value === current && current.session == generation) gpsError.value = "The radio's waypoint list could not be read."
                } finally {
                    if (session.value === current && current.session == generation) gpsLoading.value = false
                }
            }
        }
        override fun submitPin(pin: String) {
            val current = cur()
            val connection = current.connection.value
            val device = connection.device ?: return
            viewModelScope.launch { current.connect(device.id, connection.mode, pin, prefs.fastLink) }
        }
        override fun step(slot: Int, steps: Int) { viewModelScope.launch { radioError.value = cur().step(slot, steps) } }
        override fun makeActive(slot: Int) { viewModelScope.launch { radioError.value = cur().makeActive(slot) } }
        override fun tuneChannel(slot: Int, number: Int) { viewModelScope.launch { radioError.value = cur().tuneChannel(slot, number) } }
        override fun setFrequency(slot: Int, mhz: Double) { viewModelScope.launch { radioError.value = cur().setFrequency(slot, mhz) } }
        override fun setMode(slot: Int, mode: Int) { viewModelScope.launch { radioError.value = cur().setMode(slot, mode) } }
        override fun beacon() { viewModelScope.launch { cur().beacon() } }
        override fun refreshScreen() { if (!keypad.busy) cur().launchRefreshScreen() }
        override suspend fun readBenchTelemetry(): String? {
            if (keypad.busy) return null
            val current = cur()
            if (current.connection.value.stage != Stage.Ready || current.connection.value.mode != LinkMode.Link) return null
            return try { current.readUiRadio().joinToString("\n") } catch (_: Exception) { null }
        }
        override suspend fun pressLiveKey(snapshot: Snapshot, code: Int, press: Press, steps: Int): KeyResult? {
            val radio = cur()
            if (radio.mirror.value !== snapshot) return KeyResult.NotSent("The screen copy is out of date. Wait for the next refresh.")
            val available = Keypad.available(radio.connection.value.info?.remoteKeys, radio.mirror.value, monotonicMs())
            return keypad.run(
                available,
                press,
                send = {
                    radio.cancelScreenRefresh()
                    if (code == Keypad.KNOB) radio.knob(steps, snapshot) else radio.key(code, press, snapshot)
                },
                refresh = {
                    if (cur() === radio) {
                        runCatching { radio.refreshScreen() }.onFailure {
                            if (it is CancellationException) throw it
                        }
                    }
                },
            )
        }
        override fun enterLiveView() { mirrorNote.value = null; cur().enterLiveView() }
        override fun leaveLiveView() { cur().leaveLiveView() }
        override suspend fun pttDown(press: PttPress, slot: Int, finger: () -> Boolean): KeyResult? {
            val s = cur()
            val granted = audio?.requestAudioFocus(audioFocus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!granted) return KeyResult.NotSent("A call is using the audio. Try again.")
            s.onPttEnd = { audio?.abandonAudioFocus(audioFocus) }
            val result = s.pttDown(press, slot, finger)
            if (result != KeyResult.Ok) audio?.abandonAudioFocus(audioFocus)
            return result
        }
        override fun pttUp(press: PttPress?) {
            viewModelScope.launch { cur().pttUp(press) }
            audio?.abandonAudioFocus(audioFocus)
        }
        override fun screenshot() {
            val s = cur()
            val snap = s.mirror.value ?: return
            val ctx = getApplication<Application>()
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val age = snap.ageMs(monotonicMs()) / 1000
                val pages = dev.lodestone.companion.mirror.MirrorPages.layout(snap.lines, snap.partial, age)
                when (val r = mirrorShare.share(pages)) {
                    is dev.lodestone.companion.mirror.ShareOutcome.Captured -> {
                        mirrorNote.value = "Shared ${r.files.size} page${if (r.files.size == 1) "" else "s"}, ${age}s old."
                        val send = dev.lodestone.companion.mirror.MirrorIntents.send(ctx, r.files, "The radio's screen as text, ${age}s old when shared. Not a live capture.")
                        ctx.startActivity(android.content.Intent.createChooser(send, "Share screenshot").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }
                    is dev.lodestone.companion.mirror.ShareOutcome.Refused -> mirrorNote.value = r.message
                    is dev.lodestone.companion.mirror.ShareOutcome.Failed -> mirrorNote.value = r.message
                }
            }
        }
        override fun ft8Mode(mode: Ft8Mode) { ft8.setMode(mode) }
        override fun ft8Send(message: String, dialMHz: Double, slopeMilliHz: Int) {
            val s = cur()
            viewModelScope.launch {
                val err = runCatching { s.sendFt8(encodeTones(message), dialMHz * 1_000_000.0, slopeMilliHz, 0) }.getOrNull()
                ft8.setStatus(err)
            }
        }
        override fun ft8Stop() {
            val s = cur()
            viewModelScope.launch { s.stopFt8() }
        }
        override suspend fun paCalStart(confirmed: Boolean) = cur().paCalStart(confirmed)
        override suspend fun paCalCancel() = cur().paCalCancel()
        override suspend fun paCalSave() = cur().paCalSave()
        override suspend fun paCalReset() = cur().paCalReset()
        override suspend fun paCalWatts(point: Int, watts: Int) = cur().paCalWatts(point, watts)
        override suspend fun paCalSkip(point: Int) = cur().paCalSkip(point)
        override suspend fun paCalState(): dev.lodestone.companion.protocol.PaCalState? = cur().paCalState()
        override fun ft8Listen(enabled: Boolean) {
            if (enabled) {
                cancelAudioHandoff()
                pendingAudioRequester = AudioRequester.Ft8
                audioPermissionRequest?.invoke()
            } else {
                cancelAudioHandoff()
                audioPermissionCancel?.invoke()
                ft8.stopListening()
                if (pendingAudioRequester == AudioRequester.Ft8) pendingAudioRequester = null
            }
        }
        override fun rttyReverse(enabled: Boolean) { rtty.setReverse(enabled) }
        override fun rttyListen(enabled: Boolean) {
            if (enabled) {
                cancelAudioHandoff()
                pendingAudioRequester = AudioRequester.Rtty
                audioPermissionRequest?.invoke()
            } else {
                cancelAudioHandoff()
                audioPermissionCancel?.invoke()
                rtty.stopListening()
                if (pendingAudioRequester == AudioRequester.Rtty) pendingAudioRequester = null
            }
        }
        override fun rad950AudioMode(mode: Rad950Mode) { rad950Audio.setMode(mode) }
        override fun rad950AudioListen(enabled: Boolean) {
            if (enabled) {
                cancelAudioHandoff()
                pendingAudioRequester = AudioRequester.Rad950
                audioPermissionRequest?.invoke()
            } else {
                cancelAudioHandoff()
                audioPermissionCancel?.invoke()
                rad950Audio.stopListening()
                if (pendingAudioRequester == AudioRequester.Rad950) pendingAudioRequester = null
            }
        }
        override fun refreshRad950() { viewModelScope.launch { cur().refreshRad950() } }
        override fun setRad950Offset(offsetMs: Int) { viewModelScope.launch { cur().applyRad950Offset(offsetMs) } }
        override fun resetRad950Offset() { viewModelScope.launch { cur().applyRad950Offset(0) } }
        override fun clearRad950Telemetry() { viewModelScope.launch { cur().resetRad950Telemetry() } }
        override fun send(to: String, text: String) { viewModelScope.launch { sendResult.value = cur().sendMessage(to, text) } }
        override fun clearSendResult() { sendResult.value = null }

        override fun sendIcs213(form: Ics213Form) {
            viewModelScope.launch {
                if (!ics213SendGuard.tryBegin()) return@launch   // one send at a time; a second tap is ignored
                try {
                    val problems = ics213Validate(form)
                    if (problems.isNotEmpty()) { ics213Note.value = problems.first(); return@launch }
                    val session = cur()
                    // The radio's four-slot outgoing queue is global: with four messages to any
                    // station still being tried, a new message cannot start.
                    if (ics213InFlight(session.messages.value) >= 4) {
                        ics213Note.value = "The radio's outgoing queue is full (4 messages still being tried); try again when one is acknowledged."
                        return@launch
                    }
                    val filled = ics213WithDate(form)
                    val to = ics213Addressee(filled.to)
                    // The whole form goes out: the header fields lead the numbered parts.
                    val parts = ics213Parts(ics213FullText(filled))
                    val report = ics213SendParts(
                        parts,
                        send = { part -> session.sendMessage(to, part) },
                        inFlight = { ics213InFlight(session.messages.value) },
                        onPart = { k, n -> ics213Sending.value = Ics213Sending(k, n) },
                    )
                    ics213Note.value = ics213SendNote(report, ics213SummaryLine(filled))
                } finally {
                    ics213Sending.value = null
                    ics213SendGuard.end()
                }
            }
        }

        override fun clearIcs213Note() { ics213Note.value = null }

        // APRSLink (WLNK-1) email. The password is typed for one exchange and never stored; the gateway
        // feeds the exchange from the session's new-message flow and sends through the radio's own APRS path.
        override fun mailPassword(password: String) { mailUi.value = mailUi.value.copy(password = password) }
        override fun mailTo(to: String) { mailUi.value = mailUi.value.copy(to = to) }
        override fun mailSubject(subject: String) { mailUi.value = mailUi.value.copy(subject = subject) }
        override fun mailLine(line: String) { mailUi.value = mailUi.value.copy(line = line) }
        override fun mailClearNote() { mailUi.value = mailUi.value.copy(note = null) }

        private fun openMail(password: String): AprsMail {
            mailGateway?.close()
            val gateway = SessionAprsMailGateway(cur(), inbound, viewModelScope)
            mailGateway = gateway
            return AprsMail(gateway, password = password)
        }

        private fun mail(): AprsMail {
            val existing = mail
            if (existing != null) return existing
            val m = openMail(mailUi.value.password)
            mail = m
            return m
        }

        private fun mailSnapshot(m: AprsMail): AprsMailUi = mailUi.value.copy(
            to = m.to, subject = m.subject, lines = m.lines.toList(),
            complete = m.complete, composing = m.composing, failure = m.failure, inbox = m.list(),
        )

        override fun mailLogin(password: String) {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null, failure = null, complete = false)
                val m = openMail(password)
                mail = m
                val ok = m.login()
                mailUi.value = mailSnapshot(m).copy(busy = false, note = if (ok) "Logged in to WLNK-1." else null)
            }
        }

        override fun mailBegin(to: String, subject: String) {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null, failure = null)
                val m = mail()
                val ok = m.begin(to, subject)
                mailUi.value = mailSnapshot(m).copy(busy = false, note = if (ok) "Compose started." else null)
            }
        }

        override fun mailSendLine(line: String) {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null, failure = null, line = line)
                val m = mail()
                val ok = m.sendLine(line)
                // The user can type the next line while the ack is in flight. On success, clear the
                // field only when it still holds the draft that went out; on failure, leave the
                // newest text alone.
                val snap = mailSnapshot(m)
                val typed = snap.line
                mailUi.value = snap.copy(busy = false, line = if (ok && typed == line) "" else typed, note = if (ok) "Line sent." else null)
            }
        }

        override fun mailFinish() {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null, failure = null)
                val m = mail()
                val ok = m.finish()
                mailUi.value = mailSnapshot(m).copy(busy = false, note = if (ok) "Message sent." else null)
            }
        }

        override fun mailCancel() {
            val m = mail ?: return
            viewModelScope.launch {
                m.cancel()
                mailUi.value = mailSnapshot(m).copy(busy = false)
            }
        }

        override fun mailRefreshInbox() {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null)
                val m = mail()
                val ok = m.refreshList()
                mailUi.value = mailSnapshot(m).copy(busy = false, note = if (ok) "Inbox updated." else null)
            }
        }

        override fun mailRead(number: String) {
            viewModelScope.launch {
                mailUi.value = mailUi.value.copy(busy = true, note = null)
                val m = mail()
                val body = m.read(number.toIntOrNull() ?: 0)
                mailUi.value = mailUi.value.copy(busy = false, read = body, note = if (body != null) null else "No reply read.")
            }
        }

        override fun delete(m: AprsMessage) { viewModelScope.launch { cur().deleteMessage(m) } }
        override fun saveQuickMessage(index: Int, text: String?, onResult: (String?) -> Unit) {
            viewModelScope.launch { onResult(cur().saveQuickMessage(index, text)) }
        }
        override fun saveRadioContact(call: String, name: String, onResult: (String?) -> Unit) {
            viewModelScope.launch { onResult(cur().saveRadioContact(call, name)) }
        }
        override suspend fun readAutoReply() = cur().refreshAutoReply().let { cur().autoReply.value }
        override suspend fun saveAutoReply(reply: dev.lodestone.companion.protocol.AutoReply): String? = cur().saveAutoReply(reply)
        override fun deleteRadioContact(contact: RadioContact, onResult: (String?) -> Unit) {
            viewModelScope.launch { onResult(cur().deleteRadioContact(contact)) }
        }
        override fun kissParams(txDelayMs: Int, p: Int, slotMs: Int) { viewModelScope.launch { cur().kissSetParams(txDelayMs, p, slotMs) } }
        override fun kissSend(source: String, text: String) { viewModelScope.launch { cur().kissSendUi(source.ifBlank { "N0CALL" }, "APLDST", listOf("WIDE1-1"), text) } }
        override fun logContact(c: Contact) {
            // The id is minted here, at creation, so two entries with the same callsign stay distinct.
            val entry = if (c.id.isBlank()) c.copy(id = java.util.UUID.randomUUID().toString()) else c
            contactJob { it.add(entry) }
        }
        override fun updateContact(c: Contact) = contactJob { it.update(c) }
        override fun deleteContact(id: String) = contactJob { it.delete(id) }
        override fun clearContacts() = contactJob { it.clear() }
        /** The log as ADIF text (the share writes it to a file; this is for tests and previews). */
        override fun adifText(): String {
            val version = getApplication<Application>().packageManager.getPackageInfo(getApplication<Application>().packageName, 0).versionName ?: "0.0.0"
            return dev.lodestone.companion.data.Adif.adif(contactList.value, version)
        }
        override fun shareAdifSnapshot() {
            val ctx = getApplication<Application>()
            // Captured synchronously, at the tap: a share can never read the other mode's contacts.
            val snapshot = contactList.value.toList()
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
                    val text = dev.lodestone.companion.data.Adif.adif(snapshot, version)
                    val dir = java.io.File(ctx.cacheDir, "adif-exports").also { it.mkdirs() }
                    // Exports hold contact data: drop the ones from earlier shares (older than a day) first.
                    dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
                    val stamp = java.time.Instant.now().toString().replace(':', '-').replace('.', '-')
                    var file: java.io.File
                    do {
                        file = java.io.File(dir, "lodestone-contacts-$stamp-${java.util.UUID.randomUUID().toString().take(8)}.adi")
                    } while (!file.createNewFile())
                    file.writeText(text)
                    val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.adif", file)
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(android.content.Intent.createChooser(send, "Share the contact log").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    contactError.value = "The contact log could not be shared: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
        override fun setTheme(t: ThemeChoice) { prefs.theme = t; settings.value = read() }
        override fun setFastLink(on: Boolean) { prefs.fastLink = on; settings.value = read() }
        override fun setDemo(on: Boolean) {
            cur().disconnect()
            prefs.demo = on
            session.value = if (on) mockSession else bleSession
            sstv.value = if (on) demoSstv() else SstvUi()
            // The demo log is in memory and never touches the real file; leaving demo restores the shared file store.
            contactStore = if (on) newDemoContactStore() else fileContacts
            contactJob { }
            settings.value = read()
        }
        override fun setDailyCheck(on: Boolean) { prefs.dailyCheck = on; settings.value = read() }
        override fun saveToken(token: String) { tokens.set(token); settings.value = read(); updater.tokenChanged() }
        override fun clearToken() { tokens.clear(); settings.value = read(); updater.tokenChanged() }
        override fun checkUpdate() = updater.checkNow()
        override fun startUpdate() = updater.update()
        override fun notNowUpdate() = updater.notNow()
        override fun cancelUpdate() = updater.cancel()
        override fun allowInstall() = updater.openInstallSettings()
        override fun continueInstall() = updater.continueInstall()
        override fun dismissUpdate() = updater.dismiss()
        override fun pickCsv() { picker?.invoke() }
        override fun importCsvSample() { importText("sample.csv", sampleChirpCsv()) }
        override fun openMemoryEditor() { openRoute?.invoke(Route.MemoryEditor) }
        override fun pickMemoryFile() { memoryPicker?.invoke() }
        override fun editMemoryChannel(number: Int, edit: dev.lodestone.companion.data.MemoryChannelEdit) {
            val refused = memoryEditor?.edit(number, edit)
            publishMemoryEditor(refused, refused != null)
        }
        override fun saveMemoryEditorAs() { memorySaver?.invoke() }
        override fun saveMemoryEditor() {
            if (memoryUri == null && memoryEditor?.dirty == true) {
                memorySaveFailed("No file is open to write back. Use Save as to choose where it goes.")
                return
            }
            memorySaverInPlace?.invoke()
        }
        override fun closeMemoryEditor() {
            memoryEditor = null
            memoryFileName = null
            memoryUri = null
            publishMemoryEditor()
        }
        override fun openEibi() { openRoute?.invoke(Route.Eibi) }
        override fun eibiDownload() {
            eibiUi.update { it.copy(busy = true, message = null, error = false) }
            viewModelScope.launch(Dispatchers.IO) {
                val msg = eibiRepo.download()
                eibiUi.update {
                    it.copy(busy = false, message = msg, error = msg.startsWith("Download failed:"), parsed = eibiRepo.state.parsed,
                        overHttp = eibiRepo.overHttp, seasonName = eibiRepo.seasonFile?.let { f -> Eibi.seasonName(f) }, seasonFile = eibiRepo.seasonFile, downloadedAt = eibiRepo.state.downloadedAt)
                }
            }
        }
        override fun eibiPickFile() { eibiPicker?.invoke() }
        override fun eibiRemove() {
            eibiRepo.clear()
            eibiUi.update {
                it.copy(parsed = eibiRepo.state.parsed, seasonName = null, seasonFile = null, downloadedAt = null, overHttp = false,
                    message = "The season file was removed.", error = false)
            }
        }
        override fun eibiSetManual() {
            val text = eibiUi.value.manualText
            val khz = Khz.parse(text) ?: return
            eibiUi.update { it.copy(manualKhz = khz) }
        }
        override fun eibiClearManual() { eibiUi.update { it.copy(manualKhz = null) } }
        override fun eibiManualText(text: String) { eibiUi.update { it.copy(manualText = text.filter { c -> c.isDigit() || c == '.' }) } }
        override fun eibiSearch(text: String) { eibiUi.update { it.copy(query = text) } }
        override fun eibiTick() { eibiUi.update { it.copy(clockTick = System.currentTimeMillis() / 1000) } }
        override fun pickGuideCsv() { guidePicker?.invoke() }
        override fun clearGuideCsv() { guideUi.value = ShortwaveGuideUi() }
        override fun clearRepeaters() {
            clearNearby()
            viewModelScope.launch(Dispatchers.IO) {
                store.clear()
                repeaterList.value = emptyList()
                importStatus.value = ImportStatus.Idle
            }
        }
        override fun nearbyPreview() = previewNearby()
        override fun findNearby() = this@AppViewModel.findNearby()
        override fun confirmNearbyAccess(index: Int, confirmed: Boolean) = this@AppViewModel.confirmNearbyAccess(index, confirmed)
        override fun prepareNearbyUpdate() = this@AppViewModel.prepareNearbyUpdate()
        override fun applyNearbyPreview() = this@AppViewModel.applyNearbyPreview()
        override fun cancelNearbyPreview() {
            if (nearbyUi.value?.working != true) discardNearbyPreview()
        }
        override fun setSubsetParams(p: SubsetParams) { subsetParams.value = p }
        override fun airportLocate() {
            val request = locationRequest
            if (request == null) {
                airportUi.value = airportUi.value.copy(locating = false, error = true, message = "Location is not available on this phone.")
                return
            }
            airportUi.value = AirportUi(locating = true)
            request(
                { fix ->
                    // Only the list is kept; the fix itself is dropped as soon as it has been used.
                    viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val ex = extractOrNull()
                        if (ex == null) {
                            airportUi.value = AirportUi(error = true, message = "The airport list is missing or was refused; nothing was changed.")
                            return@launch
                        }
                        val near = ex.nearest(fix.latitude, fix.longitude)
                        airportUi.value = AirportUi(
                            nearby = near,
                            message = if (near.isEmpty()) "No airport with a kept frequency is within 25 miles." else null,
                        )
                    }
                },
                { why -> airportUi.value = AirportUi(error = true, message = why) },
            )
        }

        override fun airportPick(airport: dev.lodestone.companion.data.NearbyAirport) {
            val ex = extractOrNull() ?: return
            // The tap shows it is working while the whole listing is read (a full store is several hundred answers).
            airportUi.value = airportUi.value.copy(picked = airport, confirmed = null, error = false, reading = 0 to 0, message = "Reading the radio's channels.")
            viewModelScope.launch {
                val listing = cur().readAllChannelFrequencies { done, total ->
                    airportUi.value = airportUi.value.copy(reading = done to total)
                }
                if (listing == null) {
                    airportUi.value = airportUi.value.copy(reading = null, error = true, message = "The radio's channel list could not be read completely; nothing will be written.")
                    return@launch
                }
                val used = cur().usedChannels()
                val rows = ex.confirmed(airport.ident, listing.values.toSet())
                airportUi.value = airportUi.value.copy(
                    reading = null,
                    confirmed = AirportConfirm(airport.ident, airport.name, airport.miles, rows.map { AirportChannel(-1, it.kind, it.freq10Hz) }),
                    message = when {
                        rows.isEmpty() -> "Nothing to write: the radio already holds these frequencies, or this airport has none left."
                        used == null -> "The radio's free channel numbers could not be read. Nothing will be written."
                        else -> null
                    },
                    error = rows.isEmpty() || used == null,
                )
            }
        }

        override fun airportConfirm() {
            val picked = airportUi.value.picked
            val confirmed = airportUi.value.confirmed
            if (picked == null || confirmed == null || confirmed.rows.isEmpty()) return
            val ex = extractOrNull() ?: return
            airportUi.value = airportUi.value.copy(busy = true, error = false, message = "Writing the channels.")
            viewModelScope.launch {
                val used = cur().usedChannels()
                val listing = cur().readAllChannelFrequencies()
                if (used == null || listing == null) {
                    airportUi.value = airportUi.value.copy(busy = false, error = true, message = "The radio's channel list could not be read; nothing was written.")
                    return@launch
                }
                val rows = ex.confirmed(picked.ident, listing.values.toSet())
                if (rows.isEmpty()) {
                    airportUi.value = airportUi.value.copy(busy = false, confirmed = null, error = true, message = "Nothing to write: no frequency is left.")
                    return@launch
                }
                val numbers = used.indices.filter { !used[it] }.take(rows.size)
                if (numbers.size < rows.size) {
                    airportUi.value = airportUi.value.copy(busy = false, error = true, message = "The radio has ${numbers.size} free channel numbers; ${rows.size} are needed. Nothing was written.")
                    return@launch
                }
                val names = rows.map { dev.lodestone.companion.protocol.ChannelRecord.channelName(it.ident, it.kind) }
                if (names.any { it == null }) {
                    airportUi.value = airportUi.value.copy(busy = false, error = true, message = "A channel name cannot be written; nothing was written.")
                    return@launch
                }
                // The index is the channel number in the radio's store (the record's own number field is not read), so
                // the record is encoded with the number it will take.
                val records = rows.mapIndexed { k, r ->
                    dev.lodestone.companion.protocol.ChannelRecord.airbandRxOnly(numbers[k], r.freq10Hz, names[k]!!)
                }
                val result = cur().writeAirbandChannels(records, used)
                // A partial write keeps exactly the rows the radio took, so a retry sends only the rest.
                val stored = result.attempted.toSet()
                val shown = rows.mapIndexed { k, r -> AirportChannel(numbers[k], r.kind, r.freq10Hz) }
                val kept = shown.filterIndexed { k, _ -> numbers[k] in stored }
                val failed = rows.filterIndexed { k, _ -> numbers[k] !in stored }
                airportUi.value = airportUi.value.copy(
                    busy = false,
                    confirmed = if (failed.isEmpty()) null else AirportConfirm(picked.ident, picked.name, picked.miles, failed.map { AirportChannel(-1, it.kind, it.freq10Hz) }, retryNumbers = null),
                    written = when (result) {
                        is AirbandWrite.Written -> "Written: ${kept.size} receive-only ${if (kept.size == 1) "channel" else "channels"} (${kept.joinToString(", ") { "${it.number + 1} ${it.kind}" }})."
                        is AirbandWrite.Refused -> kept.takeIf { it.isNotEmpty() }?.joinToString("", prefix = "Stored before the failure: ", postfix = ". ")?.plus(result.reason) ?: result.reason
                    },
                    error = result is AirbandWrite.Refused,
                    message = if (result is AirbandWrite.Refused) "Tap Write again to send the remaining ${failed.size} ${if (failed.size == 1) "channel" else "channels"}." else null,
                )
            }
        }

        override fun airportCancel() {
            airportUi.value = AirportUi()
        }

        override fun loadSetupWizard() {
            setupWizardUi.value = SetupWizardUi(loading = true)
            viewModelScope.launch {
                val radio = cur()
                val deviceId = radio.connection.value.device?.id
                val settings = radio.loadWizardSettings()
                if (settings == null) {
                    setupWizardUi.value = SetupWizardUi(loading = false, message = "The radio's settings could not be read.", error = true)
                    return@launch
                }
                if (cur().connection.value.device?.id != deviceId) {
                    setupWizardUi.value = SetupWizardUi(loading = false, message = "The radio changed while reading. Read them again.", error = true)
                    return@launch
                }
                setupWizardUi.value = SetupWizardUi(
                    loading = false,
                    callsign = settings.callsign,
                    region = settings.region,
                    regionName = if (settings.region in 1..SettingsWizard.REGION_NAMES.size) SettingsWizard.REGION_NAMES[settings.region - 1] else "unset",
                    loadedDeviceId = deviceId,
                )
            }
        }

        override fun saveSetupWizard(callsign: String) {
            val ui = setupWizardUi.value
            if (ui.saving) return
            val radio = cur()
            val deviceId = radio.connection.value.device?.id
            if (ui.loadedDeviceId == null) {
                setupWizardUi.value = ui.copy(message = "The radio's settings have not been read. Read them again.", error = true)
                return
            }
            if (ui.loadedDeviceId != deviceId) {
                setupWizardUi.value = ui.copy(message = "The radio changed since these settings were read. Read them again.", error = true)
                return
            }
            setupWizardUi.value = ui.copy(saving = true, message = null, error = false)
            viewModelScope.launch {
                val result = radio.saveWizardSettings(callsign.trim(), ui.region)
                setupWizardUi.value = when (result) {
                    is WizardSaveResult.Saved -> ui.copy(
                        saving = false, callsign = SettingsWizard.normalizeCallsign(callsign.trim()),
                        message = "Callsign saved and read back from the radio.", error = false,
                    )
                    is WizardSaveResult.Refused -> ui.copy(saving = false, message = result.reason, error = true)
                    is WizardSaveResult.Failed -> ui.copy(saving = false, message = result.reason, error = true)
                }
            }
        }

        override fun loadChannelPack(packId: Int) {
            val id = ChannelPacks.all.firstOrNull { it.id.ordinal == packId }?.id ?: return
            if (channelsUi.value.packsBusy) return
            channelsUi.value = channelsUi.value.copy(packsBusy = true, packsMessage = null, packsError = false)
            viewModelScope.launch {
                val radio = cur()
                val used = radio.usedChannels()
                if (used == null) {
                    channelsUi.value = channelsUi.value.copy(packsBusy = false, packsError = true, packsMessage = "The radio's channel list could not be read; nothing was written.")
                    return@launch
                }
                val pack = ChannelPacks.byId(id)
                val numbers = used.indices.filter { !used[it] }.take(pack.rows.size)
                if (numbers.size < pack.rows.size) {
                    channelsUi.value = channelsUi.value.copy(packsBusy = false, packsError = true, packsMessage = "The radio has ${numbers.size} free channel numbers; ${pack.rows.size} are needed. Nothing was written.")
                    return@launch
                }
                val records = ChannelPacks.records(id, ChannelRecord.NO_ZONE, numbers)
                val result = radio.writeAirbandChannels(records, used)
                channelsUi.value = channelsUi.value.copy(
                    packsBusy = false,
                    packsError = result is AirbandWrite.Refused,
                    packsMessage = when (result) {
                        is AirbandWrite.Written -> "Loaded ${result.attempted.size} ${id.label} channels into the free numbers."
                        is AirbandWrite.Refused -> result.reason
                    },
                )
            }
        }

        override fun localZoneLocate() {
            if (channelsUi.value.localLocating) return
            val request = locationRequest
            if (request == null) {
                channelsUi.value = channelsUi.value.copy(localLocating = false, localError = true, localMessage = "Location is not available on this phone.")
                return
            }
            channelsUi.value = channelsUi.value.copy(localLocating = true, localMessage = null, localError = false)
            request(
                { fix ->
                    viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val radio = cur()
                        val positions = radio.readChannelPositions()
                        if (positions == null) {
                            channelsUi.value = channelsUi.value.copy(localLocating = false, localError = true, localMessage = "The radio's channel positions could not be read; nothing is sorted.")
                            return@launch
                        }
                        val near = ChannelPositions.nearest(radio.channels.value, positions, fix.latitude, fix.longitude)
                        channelsUi.value = channelsUi.value.copy(
                            localLocating = false,
                            localChannels = near,
                            localError = false,
                            localMessage = if (near.isEmpty()) "No channel with a position is within 50 km." else null,
                        )
                    }
                },
                { why -> channelsUi.value = channelsUi.value.copy(localLocating = false, localError = true, localMessage = why) },
            )
        }

        private fun channelCount(n: Int) = "$n ${if (n == 1) "channel" else "channels"}"

        /** Runs one snapshot action. However it ends, the card is free again and shows the snapshot of the radio in use now. */
        private fun snapshotWork(radio: RadioSession, block: suspend () -> Unit) {
            viewModelScope.launch {
                try {
                    block()
                } finally {
                    val now = cur()
                    snapshotUi.update { (if (now === radio) it else it.copy(diff = null)).copy(busy = false, progress = null).holding(snapshotOf(now)) }
                }
            }
        }

        override fun snapshotSave() {
            if (snapshotUi.value.busy) return
            val radio = cur()
            val kept = snapshotOf(radio)
            snapshotUi.value = SnapshotUi(busy = true).holding(kept)
            snapshotWork(radio) {
                val snap = radio.readSettingsSnapshot { d, t -> snapshotUi.value = snapshotUi.value.copy(progress = d to t) }
                if (snap == null) {
                    snapshotUi.value = SnapshotUi(error = true, message = "The snapshot could not be read; nothing was saved.")
                    return@snapshotWork
                }
                if (radio.demo) {
                    demoSnapshot = snap
                } else {
                    // Sweep item 4: a write that failed used to be reported as saved, because runCatching's result was dropped.
                    val wrote = runCatching {
                        val tmp = java.io.File(snapshotFile.parentFile, "${snapshotFile.name}.tmp")
                        tmp.writeBytes(SettingsSnapshot.encode(snap))
                        if (!tmp.renameTo(snapshotFile)) {
                            snapshotFile.writeBytes(SettingsSnapshot.encode(snap))
                            tmp.delete()
                        }
                    }
                    if (wrote.isFailure) {
                        snapshotUi.value = SnapshotUi(error = true, message = "The snapshot could not be saved: ${wrote.exceptionOrNull()?.message ?: "the write failed"}.")
                        return@snapshotWork
                    }
                    savedSnapshot = snap
                }
                snapshotUi.value = SnapshotUi(message = "Saved the settings and ${channelCount(snap.channels.size)}.")
            }
        }

        override fun snapshotCheck() {
            if (snapshotUi.value.busy) return
            val radio = cur()
            val saved = snapshotOf(radio)
            if (saved == null) {
                snapshotUi.value = snapshotUi.value.copy(error = true, message = "Save a snapshot first.")
                return
            }
            snapshotUi.value = snapshotUi.value.copy(busy = true, error = false, message = null, progress = null, diff = null)
            snapshotWork(radio) {
                val now = radio.readSettingsSnapshot { d, t -> snapshotUi.value = snapshotUi.value.copy(progress = d to t) }
                if (now == null) {
                    snapshotUi.value = snapshotUi.value.copy(error = true, message = "The radio could not be read; the snapshot is unchanged.")
                    return@snapshotWork
                }
                if (saved.uid != null && now.uid != null && saved.uid != now.uid) {
                    snapshotUi.value = snapshotUi.value.copy(error = true, message = "This snapshot is of another radio; there is nothing to compare.")
                    return@snapshotWork
                }
                val diff = diffSnapshots(saved, now)
                snapshotUi.value = snapshotUi.value.copy(
                    diff = diff, error = false,
                    message = if (diff.isClean) "No changes since the snapshot." else null,
                )
            }
        }

        override fun snapshotRestore() {
            if (snapshotUi.value.busy) return
            val radio = cur()
            val saved = snapshotOf(radio) ?: return
            val c = radio.connection.value
            snapshotConfirmFor = radio to radio.session
            snapshotUi.value = snapshotUi.value.copy(
                confirming = true, error = false, message = null,
                radioName = listOfNotNull(c.device?.name, c.info?.callsign?.ifEmpty { null }).joinToString(", "),
                radioUnknown = saved.uid == null || c.info?.uid == null,
            )
        }

        override fun snapshotCancel() {
            snapshotConfirmFor = null
            snapshotUi.value = snapshotUi.value.copy(confirming = false)
        }

        override fun snapshotConfirm(sameRadio: Boolean) {
            if (snapshotUi.value.busy) return
            val radio = cur()
            val saved = snapshotOf(radio)
            val asked = snapshotConfirmFor
            snapshotConfirmFor = null
            if (saved == null || asked != radio to radio.session) {
                snapshotUi.value = snapshotUi.value.copy(
                    confirming = false, error = true,
                    message = if (saved == null) "Save a snapshot first." else "The connection changed, so the restore was not started.",
                )
                return
            }
            snapshotUi.value = snapshotUi.value.copy(busy = true, confirming = false, error = false, message = null, progress = null)
            snapshotWork(radio) {
                var kept = emptyList<String>()
                val why = radio.restoreSettingsSnapshot(saved, sameRadio, onKept = { kept = it }) { d, t -> snapshotUi.value = snapshotUi.value.copy(progress = d to t) }
                snapshotUi.value = snapshotUi.value.copy(
                    diff = null, error = why != null,
                    message = (why ?: "Restored the settings and ${channelCount(saved.channels.size)}.") +
                        if (kept.isEmpty()) "" else " Different from the snapshot, and left as the radio has it: ${kept.joinToString()}.",
                )
            }
        }

        override fun radiosondeListen(enabled: Boolean) {
            if (enabled) {
                cancelAudioHandoff()
                pendingAudioRequester = AudioRequester.Radiosonde
                audioPermissionRequest?.invoke()
            } else {
                cancelAudioHandoff()
                audioPermissionCancel?.invoke()
                stopRadiosonde()
                if (pendingAudioRequester == AudioRequester.Radiosonde) pendingAudioRequester = null
            }
        }

        private fun extractOrNull(): AirportExtract? {
            airportExtract.value?.let { return it }
            val ex = runCatching { getApplication<Application>().assets.open(AirportExtract.ASSET).use { AirportExtract.load(it) } }.getOrNull()
            airportExtract.value = ex
            return ex
        }
        override fun sendSubset() { val n = ui.value.repeaters.subset?.chosen?.size ?: 0; sendStatus.value = "Demo only: $n repeaters were not sent anywhere." }
        override fun satRefresh() {
            if (satFlags.value.busy) return
            satFlags.value = satFlags.value.copy(busy = true, message = null)
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val msg = runCatching { satRepo.refresh() }.getOrElse { "Refresh failed: ${it.message}" }
                satState.value = satRepo.state
                satFlags.value = satFlags.value.copy(busy = false, message = msg)
            }
        }
        override fun outlookRefresh() {
            if (outlookUi.value.fetching) return
            outlookUi.update { it.copy(fetching = true, message = null, messageIsError = false) }
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val msg = runCatching { outlookRepo.refresh() }.getOrElse { "Refresh failed: ${it.message}" }
                val st = outlookRepo.state
                val time = st.at?.let { SimpleDateFormat("MMM d HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(it * 1000)) + " UTC" }
                outlookUi.update {
                    it.copy(
                        bands = st.bands,
                        flux = st.report?.flux,
                        aIndex = st.report?.aIndex,
                        kIndex = st.report?.kIndex,
                        updatedAt = time?.let { t -> "Updated $t" },
                        fetching = false,
                        message = msg,
                        messageIsError = st.lastError != null,
                    )
                }
            }
        }
        override fun satImport() { tlePicker?.invoke() }
        override fun satTogglePin(norad: Int) { viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { satRepo.togglePin(norad); satState.value = satRepo.state } }
        override fun satParams(p: dev.lodestone.companion.sat.SatSubsetParams) { satParamsFlow.value = p }
        override fun satAddCustom(e: dev.lodestone.companion.sat.CustomEntry) { viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { satRepo.setCustom(e); satState.value = satRepo.state } }
        override fun satRemoveCustom(norad: Int) { viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { satRepo.removeCustom(norad); satState.value = satRepo.state } }
        override fun satSync() {
            if (satFlags.value.syncing) return
            val view = satView.value
            if (view.chosen.isEmpty()) return
            satFlags.value = satFlags.value.copy(syncing = true, status = null, progress = 0 to view.chosen.size + 2)
            viewModelScope.launch {
                val now = System.currentTimeMillis() / 1000
                val records = runCatching { view.syncRecords(now) }.getOrElse { e ->
                    satFlags.value = satFlags.value.copy(syncing = false, status = "A satellite cannot be sent: ${e.message}")
                    return@launch
                }
                val st = satState.value
                val info = dev.lodestone.companion.sat.SatWire.Info(null, st.elementsAt ?: st.newestEpoch ?: 0L, now)
                val err = cur().syncSatellites(records, info) { d, t -> satFlags.value = satFlags.value.copy(progress = d to t) }
                satFlags.value = satFlags.value.copy(syncing = false, status = err ?: "Sent and read back ${records.size} satellites. On the radio: MENU 0 3 6.")
            }
        }
        override fun sstvMode(m: SstvMode) { sstv.value = sstv.value.copy(mode = m) }
        override fun sstvPrepare() { prepared.value = true; sstv.value = sstv.value.copy(status = "Prepared: ${SstvImage.WIDTH} x ${SstvImage.HEIGHT}, ${sstv.value.mode.label}.") }
        override fun sstvSend() { sstv.value = sstv.value.copy(status = "Demo only: nothing was transmitted.") }
        override fun sstvExport(item: SstvItem) { sstv.value = sstv.value.copy(status = "Export is a demo here; real pictures export as PNG.") }
        override fun sessionId(): Long = cur().session
        override suspend fun readDigi(session: Long) = cur().readDigi(session)
        override suspend fun applyDigi(session: Long, expected: Int, desired: Int) = cur().applyDigi(session, expected, desired)
        override suspend fun readSettingRecord(session: Long, what: Int) = cur().readSettingRecord(session, what)
        override suspend fun writeSettingRecord(session: Long, what: Int, record: ByteArray, region: Int?) = cur().writeSettingRecord(session, what, record, region)

        override fun readLog(onResult: (Result<List<LogRecord>>) -> Unit) {
            viewModelScope.launch {
                // A cancellation here means the caller left, so the read stops and no result
                // is delivered. Any other failure is delivered with its own message.
                onResult(allowThrough { cur().readLog() })
            }
        }
    }
}

fun demoSstv() = SstvUi(
    gallery = listOf(
        SstvItem(1, "N0CALL-9", SstvMode.Robot36, 1, "N0CALL-9", 420, 1), SstvItem(2, "Net check-in", SstvMode.MartinM1, 2, "N0CALL-1", 3_600, 2),
        SstvItem(3, "Summit view", SstvMode.PD90, 3, "N0CALL-2", 86_400, 3), SstvItem(4, "My test card", SstvMode.Robot36, null, null, 7_200, 4),
    ),
    available = true,
)

/** The Satellites screen's moving parts kept outside the data: a refresh or a send under way, and their outcome. */
data class SatFlags(val busy: Boolean = false, val message: String? = null, val syncing: Boolean = false, val progress: Pair<Int, Int>? = null, val status: String? = null)
