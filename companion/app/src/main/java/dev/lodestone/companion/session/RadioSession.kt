// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.transport.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One app session with the radio over a [RadioTransport]: the HELLO handshake, requests and their answers, the
 * state and message events, and the KISS side. Everything the screens show comes from the flows here.
 */
class RadioSession(
    private val transport: RadioTransport,
    private val scope: CoroutineScope,
    private val requestTimeoutMs: Long = 4_000,
    private val keepaliveMs: Long = 5_000,
    /** Monotonic milliseconds; a [Snapshot] ages on this clock. Tests pass their own. */
    private val clock: () -> Long = ::monotonicMs,
    /**
     * Posts the user's notification for a new inbound message. The UI wires the real
     * NotificationManager here; the default is silent so headless runs stay quiet.
     */
    private val notifier: InboundNotifier = InboundNotifier { },
) {
    /** One call per new inbound message that is not already being shown by the screen. */
    fun interface InboundNotifier {
        fun onInbound(message: AprsMessage)
    }

    companion object {
        /** A repeat of the same peer and text inside this many milliseconds does not notify again. */
        const val NOTIFY_DEDUP_MS = 60_000L
    }
    private val _connection = MutableStateFlow(ConnectionUi())
    val connection: StateFlow<ConnectionUi> = _connection
    private val _radio = MutableStateFlow<RadioState?>(null)
    val radio: StateFlow<RadioState?> = _radio
    private val _messages = MutableStateFlow<List<AprsMessage>>(emptyList())
    val messages: StateFlow<List<AprsMessage>> = _messages
    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels
    private val _waypoints = MutableStateFlow<List<GpsWaypoint>>(emptyList())
    val waypoints: StateFlow<List<GpsWaypoint>> = _waypoints
    private val _stations = MutableStateFlow<List<Station>>(emptyList())
    val stations: StateFlow<List<Station>> = _stations
    private val _quick = MutableStateFlow<List<QuickMessage>>(emptyList())
    /** The radio's nine quick messages (LINK-54), in the order the APRS screen offers them. */
    val quick: StateFlow<List<QuickMessage>> = _quick
    private val _radioContacts = MutableStateFlow<List<RadioContact>>(emptyList())
    /** The radio's contact book (APRS-42), in the callsign order the radio keeps. */
    val radioContacts: StateFlow<List<RadioContact>> = _radioContacts
    private val _autoReply = MutableStateFlow<AutoReply?>(null)
    /** The radio's auto reply settings (APRS-57), or null before they are read. */
    val autoReply: StateFlow<AutoReply?> = _autoReply
    private val _screen = MutableStateFlow<List<String>>(emptyList())
    val screen: StateFlow<List<String>> = _screen
    private val _mirror = MutableStateFlow<Snapshot?>(null)
    /** The same text as [screen], with the session, Live View visit and time it was read at. Null when torn down. */
    val mirror: StateFlow<Snapshot?> = _mirror
    private val routeEpoch = java.util.concurrent.atomic.AtomicLong()
    /** Inbound unread messages we notified about (only inbound ones are ever written here), by peer and text, with the clock time of each, so a repeat inside [NOTIFY_DEDUP_MS] does not post twice. */
    private val notified = HashMap<Pair<String, String>, Long>()
    private val mirrorSeq = java.util.concurrent.atomic.AtomicLong()
    private val keyLock = Any()
    private var keyInflight: CompletableDeferred<KeyResult>? = null
    /** Hold-to-talk (LINK-20): one request at a time, the current press and its keepalive job. */
    private val pttMutex = Mutex()
    private val pttLock = Any()
    private var pttJob: Job? = null
    private var pttPress: PttPress? = null
    @Volatile private var pttGen = 0L
    /** Writes in flight (a backup, a file transfer, a flash): the button is disabled with a reason. Only touched
     * under [pttLock] (the [writing] wrapper), so the [pttDisabledReason] read is consistent. */
    @Volatile private var writesActive = 0
    /** The radio's transmit timeout in ms, read once and cached so the first ALIVE is not delayed. */
    @Volatile private var txTimeoutMs: Long? = null
    /** Set by the app: called when a hold ends by itself (a stale token, the cap or two refused keepalives). */
    @Volatile var onPttEnd: (() -> Unit)? = null
    private var refreshJob: Job? = null
    private val _kiss = MutableStateFlow(KissUi())
    val kiss: StateFlow<KissUi> = _kiss
    private val _rad950 = MutableStateFlow(Rad950Ui())
    val rad950: StateFlow<Rad950Ui> = _rad950

    private val mutex = Mutex()
    private val pending = java.util.concurrent.ConcurrentHashMap<Int, CompletableDeferred<Answer>>()
    private var seq = 0
    private var assembler = FrameAssembler()
    private var kissDecoder = KissDecoder()
    @Volatile private var mode = LinkMode.Link
    private val admission = Any()
    private var catGeneration = 0L
    private val catExchange = CatExchange(clock) { request, generation ->
        writeIf(request) { generation == catGeneration && ready(LinkMode.Cat) }
    }
    private var jobs = emptyList<Job>()
    private var incomingJob: Job? = null
    var demo = false

    /**
     * Connection generation. It increases once at the start of [connect] and once inside [disconnect],
     * before the connection snapshot is replaced, and it does not go back to zero.
     */
    @Volatile var session: Long = 0
        private set

    init {
        scope.launch {
            transport.state.collect { t ->
                if (transport.state.value != t) return@collect
                if (t.phase == Phase.Disconnected || t.phase == Phase.Failed) {
                    synchronized(admission) {
                        if (transport.state.value.phase == t.phase) resetCodecs()
                    }
                }
                _connection.update { c ->
                    // The emission is checked for staleness at the top, but the state can still change while this
                    // lambda runs (the synchronized block above lets connect() take the monitor and finish).
                    // A late Disconnected from before the connect would otherwise mark a Ready session Failed.
                    if (transport.state.value != t) return@update c
                    val lost = t.phase == Phase.Disconnected && (c.stage == Stage.Ready || c.stage == Stage.Handshake)
                    val stage = when (t.phase) {
                        Phase.Scanning -> Stage.Scanning
                        Phase.Connecting -> Stage.Connecting
                        Phase.Failed -> Stage.Failed
                        Phase.Disconnected -> if (lost) Stage.Failed else if (c.stage == Stage.NeedsPin || c.stage == Stage.Failed) c.stage else Stage.Idle
                        Phase.Connected -> c.stage
                    }
                    c.copy(
                        stage = stage,
                        devices = if (t.devices.isNotEmpty() || t.phase == Phase.Scanning) t.devices else c.devices,
                        device = t.connected ?: c.device,
                        error = t.error ?: if (lost) "The connection to the radio was lost." else c.error,
                    )
                }
            }
        }
    }

    fun startScan() { _connection.update { it.copy(error = null) }; transport.startScan() }
    fun stopScan() = transport.stopScan()

    /** Connects to a scanned radio and starts the session in [mode]. [pin] answers the radio's PIN lock. */
    suspend fun connect(
        deviceId: String,
        mode: LinkMode = LinkMode.Link,
        pin: String? = null,
        fast: Boolean = false,
    ) {
        synchronized(notified) { notified.clear() }
        val generation = synchronized(admission) {
            resetConnection(mode)
            _connection.update { it.copy(stage = Stage.Connecting, mode = mode, error = null, hello = null, info = null, baud = 9600, demo = demo) }
            session
        }
        val reader = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incoming.collect { onBytes(generation, it) }
        }
        synchronized(admission) {
            if (generation != session) {
                reader.cancel()
                return
            }
            incomingJob?.cancel()
            incomingJob = reader
        }
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        _kiss.value = KissUi()
        _radio.value = null
        _waypoints.value = emptyList()
        var connected = false
        try {
            transport.connect(deviceId)
            connected = generation == session && transport.state.value.phase == Phase.Connected
        } finally {
            if (!connected) {
                synchronized(admission) {
                    if (incomingJob === reader) incomingJob = null
                }
                reader.cancel()
            }
        }
        if (!connected) return
        if (mode != LinkMode.Link) {
            _kiss.value = KissUi(active = mode == LinkMode.Kiss)
            _connection.update { it.copy(stage = Stage.Ready) }
            return
        }
        _connection.update { it.copy(stage = Stage.Handshake) }
        try {
            var hello = Hello.parse(ask(Msg.HELLO, Requests.hello(), generation).requireOk().data)
            if (hello.protocol != LinkCodec.PROTOCOL) fail("The radio speaks link protocol ${hello.protocol}; this app speaks ${LinkCodec.PROTOCOL}.").also { return }
            if (!hello.authorised) {
                if (pin == null) { _connection.update { it.copy(stage = Stage.NeedsPin, hello = hello, error = "The radio's PIN lock is on. Enter its PIN.") }; return }
                val a = ask(Msg.AUTH, Requests.auth(pin), generation)
                if (!a.ok) { _connection.update { it.copy(stage = Stage.NeedsPin, hello = hello, error = if (a.status == Status.Busy) "The radio is locked out after wrong PINs. Wait, then try again." else "That PIN was refused.") }; return }
                hello = Hello.parse(ask(Msg.HELLO, Requests.hello(), generation).requireOk().data)
            }
            var baud = 9600
            if (fast && ask(Msg.BAUD, Requests.baud(115_200), generation).ok) {
                delay(150)
                val unlocked = mutex.withLock {
                    runAdmitted({ linkConnected(generation) }) { transport.unlockFastRate() } == true
                }
                if (unlocked) { hello = Hello.parse(ask(Msg.HELLO, Requests.hello(), generation).requireOk().data); baud = 115_200 }
            }
            val info = Info.parse(ask(Msg.INFO, generation = generation).requireOk().data)
            _connection.update { it.copy(hello = hello, info = info, baud = baud) }
            ask(Msg.SUBSCRIBE, Requests.subscribe(Msg.SUB_STATE or Msg.SUB_MSGS), generation).requireOk()
            refreshState()
            refreshMessages()
            bestEffort { refreshChannels() }
            bestEffort { refreshHeard() }
            bestEffort { refreshQuick() }
            bestEffort { refreshRadioContacts() }
            bestEffort { refreshAutoReply() }
            if (generation != session) return
            _connection.update { it.copy(stage = Stage.Ready) }
            jobs = listOf(scope.launch {
                while (isActive && generation == session) {
                    delay(keepaliveMs)
                    bestEffort { ask(Msg.SUBSCRIBE, Requests.subscribe(Msg.SUB_STATE or Msg.SUB_MSGS, renew = true), generation) }
                    if (_radio.value?.confirmed == false) bestEffort { refreshState() }
                }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (session == generation) fail(describe(e))
        }
    }

    private fun fail(msg: String) { _connection.update { it.copy(stage = Stage.Failed, error = msg) } }

    private fun describe(e: Exception) = when (e) {
        is RadioError -> e.message ?: "The radio refused the request."
        else -> e.message ?: e.javaClass.simpleName
    }

    fun disconnect() {
        synchronized(notified) { notified.clear() }
        val reader = synchronized(admission) {
            resetConnection(LinkMode.Link)
            _connection.value = ConnectionUi(demo = demo)
            incomingJob.also { incomingJob = null }
        }
        reader?.cancel()
        jobs.forEach { it.cancel() }; jobs = emptyList()
        transport.disconnect()
        _radio.value = null; _messages.value = emptyList(); _channels.value = emptyList(); _waypoints.value = emptyList(); _stations.value = emptyList(); _quick.value = emptyList(); _radioContacts.value = emptyList(); _autoReply.value = null; _screen.value = emptyList(); _kiss.value = KissUi(); _rad950.value = Rad950Ui()
    }

    private fun resetConnection(nextMode: LinkMode) {
        session += 1
        clearMirror()
        mode = nextMode
        assembler = FrameAssembler()
        txTimeoutMs = null
        pending.values.forEach { it.cancel() }
        pending.clear()
        resetCodecs()
    }

    private fun resetCodecs() {
        kissDecoder = KissDecoder()
        catExchange.reset(++catGeneration)
    }

    private fun ready(expectedMode: LinkMode) =
        mode == expectedMode && _connection.value.stage == Stage.Ready && transport.state.value.phase == Phase.Connected

    suspend fun exchangeCat(request: ByteArray, expect: CatFrames.Opcode): ExchangeResult {
        val generation = synchronized(admission) { catGeneration }
        return mutex.withLock { catExchange.exchange(request, expect, generation) }
    }

    suspend fun refreshState() { _radio.value = RadioState.parse(ask(Msg.STATE).requireOk().data) }

    /**
     * The result of a change that the radio answered. Its yes is the result: when the state can not be read after it,
     * the state on show is only marked, and the keepalive reads it again. The change itself is never sent again.
     */
    private suspend fun changed(a: Answer): String? {
        if (!a.ok) return "The radio refused the change (${a.reason()})."
        try { refreshState() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            _radio.update { it?.copy(confirmed = false) }
        }
        return null
    }

    suspend fun refreshMessages() {
        val all = ArrayList<AprsMessage>()
        var total = Int.MAX_VALUE
        while (all.size < total && all.size < 200) {
            val page = MessagesPage.parse(ask(Msg.MSGS, Requests.msgs(all.size)).requireOk().data)
            total = page.total
            if (page.messages.isEmpty()) break
            all += page.messages
        }
        _messages.value = all
    }

    suspend fun refreshChannels() {
        val all = ArrayList<Channel>()
        var from = 0
        var pages = 0
        // The store holds ChannelRecord.MAX_CHANNELS (4,000) records; a lower bound here silently dropped the rest. The
        // radio answers where it stopped, past any gap, so an empty page is no end; the walk ends at MAX_CHANNELS or
        // when the index does not move.
        while (from < ChannelRecord.MAX_CHANNELS) {
            val (next, page) = Channel.parseMany(ask(Msg.READ_MANY, Requests.readMany(Channel.WHAT, from, 64)).requireOk().data)
            all += page
            if (next <= from) break
            from = next
            pages++
            if (pages > ChannelRecord.MAX_CHANNELS) break
        }
        _channels.value = all.distinctBy { it.number }
    }

    /** Reads the radio's saved waypoints over Link, newest first. */
    suspend fun refreshWaypoints() {
        if (!ready(LinkMode.Link)) throw RadioError("Waypoints are only available in a connected Link session.")
        val generation = session
        val all = ArrayList<GpsWaypoint>()
        var from = 0
        while (from < GpsWaypoint.MAX) {
            val (next, page) = GpsWaypoint.parseMany(
                ask(Msg.READ_MANY, Requests.readMany(GpsWaypoint.WHAT, from, 8), generation).requireOk().data,
            )
            all += page
            if (page.isEmpty()) break
            if (next <= from || next > GpsWaypoint.MAX) throw RadioError("The radio's waypoint list did not advance.")
            from = next
        }
        if (session != generation) throw RadioError("The radio connection changed while reading waypoints.")
        _waypoints.value = all
    }

    /** Reads the radio's quick messages (LINK-54): nine records, factory text or the owner's. */
    suspend fun refreshQuick() {
        val all = ArrayList<QuickMessage>()
        var from = 0
        while (from < QuickMessage.COUNT) {
            val (next, page) = QuickMessage.parsePage(ask(Msg.READ_MANY, Requests.readMany(What.QUICK, from, QuickMessage.COUNT)).requireOk().data)
            all += page
            if (page.isEmpty() || next <= from || next >= QuickMessage.COUNT) break
            from = next
        }
        _quick.value = all.sortedBy { it.index }
    }

    /** Reads the radio's contact book (LINK-55): a record per saved callsign, in the radio's callsign order. */
    suspend fun refreshRadioContacts() {
        val all = ArrayList<RadioContact>()
        var from = 0
        while (from < 4096) {
            val (next, page) = RadioContact.parsePage(ask(Msg.READ_MANY, Requests.readMany(What.CONTACT, from, 16)).requireOk().data)
            all += page
            if (page.isEmpty() || next <= from) break
            from = next
        }
        _radioContacts.value = all
    }

    /**
     * Saves the owner's quick message at [index] ([text] null restores the factory text). Returns null when the radio
     * took it, else why it refused; the list is re-read either way so the screen shows what the radio holds.
     */
    suspend fun saveQuickMessage(index: Int, text: String?): String? = try {
        val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(What.QUICK, index, QuickMessage.record(own = text != null, text = text ?: "")))
        applied(a, "the quick message")
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    } finally {
        bestEffort { refreshQuick() } // the result above is what the screen waits for
    }

    /** Adds or renames the radio contact [call] (the callsign is the key). Returns null or why the radio refused. */
    suspend fun saveRadioContact(call: String, name: String): String? = try {
        val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(What.CONTACT, RadioContact.ADD, RadioContact.record(call, name)))
        applied(a, "the contact")
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    } finally {
        bestEffort { refreshRadioContacts() } // the result above is what the screen waits for
    }

    /** Deletes the radio contact by its callsign. Returns null or why the radio refused. */
    suspend fun deleteRadioContact(contact: RadioContact): String? = try {
        val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(What.CONTACT, contact.index, RadioContact.delete(contact.call)))
        applied(a, "the contact")
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    } finally {
        bestEffort { refreshRadioContacts() } // the result above is what the screen waits for
    }

    /**
     * Reads the radio's auto reply settings (APRS-57) from its APRS record (LINK-43). A radio that answers with a
     * shorter record keeps its defaults, so this never throws for a short answer.
     */
    suspend fun refreshAutoReply() {
        _autoReply.value = AutoReply.parse(readAprsRecord(), AutoReply.REPLY_AT)
    }

    /**
     * The whole APRS record (LINK-43) as the radio keeps it. A paged READ answers with the record's total length as
     * a u16 prefix, which is not part of the record, so it is dropped here.
     */
    private suspend fun readAprsRecord(): ByteArray {
        val d = ask(Msg.READ, Requests.aprsRead()).requireOk().data
        return if (d.size >= 2) d.copyOfRange(2, d.size) else ByteArray(0)
    }

    /**
     * Writes the radio's auto reply settings (APRS-57) into its APRS record (LINK-43), leaving the record's other
     * settings as the radio holds them. Returns null when the radio took it, else why it refused.
     */
    suspend fun saveAutoReply(reply: AutoReply): String? = try {
        val head = readAprsRecord()
        val slice = AutoReply.record(reply.on, reply.delayIndex, reply.pattern, reply.text)
        val a = askUntilNotBusy(Msg.WRITE, Requests.aprsWrite(head, slice, AutoReply.REPLY_AT))
        applied(a, "the auto reply")
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    } finally {
        bestEffort { refreshAutoReply() } // the result above is what the screen waits for
    }

    /**
     * The occupancy bitmap for `what::CHANNEL` (LINK-39): three asks of 1,880 indexes each cover 0 through 3,999.
     * A true bit means a channel record is stored at that number. Returns null when an answer is short, the
     * store changed under us, or the radio refuses, so the caller writes nothing.
     */
    suspend fun usedChannels(): BooleanArray? {
        val generation = session
        return try {
            val bits = BooleanArray(ChannelRecord.MAX_CHANNELS)
            var first = 0
            while (first < ChannelRecord.MAX_CHANNELS) {
                val r = Reader(ask(Msg.USED, Requests.used(Channel.WHAT, first), generation).requireOk().data)
                val count = r.u16()
                val answeredFirst = r.u16()
                if (answeredFirst != first || count != ChannelRecord.MAX_CHANNELS) return null
                // One ask maps at most USED_MAX (1,880) indexes: its bitmap is 235 bytes, not the whole 4,000's 500.
                val mapped = minOf((LinkCodec.MAX_PAYLOAD - 5) * 8, ChannelRecord.MAX_CHANNELS - first)
                val map = r.bytes((mapped + 7) / 8)
                for (k in first until first + mapped) {
                    if ((map[(k - first) / 8].toInt() shr ((k - first) % 8)) and 1 != 0) bits[k] = true
                }
                first += (LinkCodec.MAX_PAYLOAD - 5) * 8
            }
            bits
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The receive frequency (10 Hz) of every channel record the radio holds, for the duplicate check. It asks
     * `READ_MANY` in pages of 64 indexes from 0 until the returned next index is 4,000 (the radio strips the
     * indexes it does not hold, so an empty store is about 63 cheap answers); a page that does not advance, or a
     * connection change, returns null, and the caller writes nothing rather than miss a duplicate past a prefix.
     */
    suspend fun readAllChannelFrequencies(onProgress: (Int, Int) -> Unit = { _, _ -> }): Map<Int, Long>? {
        val generation = session
        return try {
            val out = LinkedHashMap<Int, Long>()
            var from = 0
            var pages = 0
            while (from < ChannelRecord.MAX_CHANNELS) {
                val (next, page) = Channel.parseMany(ask(Msg.READ_MANY, Requests.readMany(Channel.WHAT, from, 64), generation).requireOk().data)
                for (c in page) out[c.number] = c.freq10Hz
                if (next <= from) return null
                from = next
                pages++
                if (pages > ChannelRecord.MAX_CHANNELS) return null
                onProgress(from, ChannelRecord.MAX_CHANNELS)
            }
            if (session != generation) null else out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The radio's per-channel positions (`what::POSITION`, LINK-53), for the local zone. `READ_MANY` answers only
     * the channels that have one; a page that does not advance, or a connection change, returns null.
     */
    suspend fun readChannelPositions(): Map<Int, ChannelPosition>? {
        val generation = session
        return try {
            val out = LinkedHashMap<Int, ChannelPosition>()
            var from = 0
            var pages = 0
            while (from < ChannelRecord.MAX_CHANNELS) {
                val (next, page) = ChannelPositions.parseMany(
                    ask(Msg.READ_MANY, Requests.readMany(ChannelPositions.WHAT, from, 64), generation).requireOk().data,
                )
                for (p in page) out[p.number] = p
                if (next <= from) return null
                from = next
                pages++
                if (pages > ChannelRecord.MAX_CHANNELS) return null
            }
            if (session != generation) null else out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Writes receive-only airband channels into the lowest clear numbers of [free] (a true bit means occupied),
     * one `WRITE_MANY` per record inside a write session so the radio shows its progress. Nothing here tunes a
     * slot or transmits.
     *
     * The radio applies each record as its frame arrives and `END` commits the session, so an answer other than
     * Ok leaves the earlier records stored. The result therefore reports every record that *did* go through
     * ([AirbandWrite.attempted]), not just a message: the caller shows that set and can retry the rest
     * (a retry re-reads the listing, so the records already stored are skipped as held frequencies).
     */
    suspend fun writeAirbandChannels(
        records: List<ByteArray>,
        free: BooleanArray,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): AirbandWrite {
        if (mode != LinkMode.Link) return AirbandWrite.Refused("Channels are only written in Link mode (KISS or CAT mode is on).", emptyList())
        if (_connection.value.stage != Stage.Ready) return AirbandWrite.Refused("Connect to the radio first.", emptyList())
        if (records.isEmpty()) return AirbandWrite.Refused("No frequency was left to write.", emptyList())
        if (records.any { it.size != ChannelRecord.LEN }) return AirbandWrite.Refused("A channel record is not 41 bytes.", emptyList())
        val numbers = free.withIndex().filter { !it.value }.map { it.index }.take(records.size)
        if (numbers.size < records.size) {
            return AirbandWrite.Refused("The radio has ${numbers.size} free channel numbers; ${records.size} are needed. Nothing was written.", emptyList())
        }
        val generation = session
        if (!ready(LinkMode.Link)) return AirbandWrite.Refused("The link to the radio is not ready. Nothing was written.", emptyList())
        val attempted = ArrayList<Int>()
        return writing {
            try {
            ask(Msg.BEGIN, Requests.begin(records.size), generation).requireOk()
            records.forEachIndexed { k, rec ->
                val number = numbers[k]
                val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Channel.WHAT, number, rec), generation = generation)
                // The answer's first byte is how many records of that frame were applied; one frame is one record.
                if (a.ok && a.data.firstOrNull()?.toInt() == 1) attempted += number
                if (!a.ok) {
                    val why = if (a.status == Status.Invalid) "The radio refused channel ${number + 1}: ${String(a.data, Charsets.US_ASCII).drop(1)}" else "The radio did not take channel ${number + 1}: ${a.reason()}"
                    return@writing AirbandWrite.Refused(why, attempted)
                }
                if (a.data.firstOrNull()?.toInt() != 1) return@writing AirbandWrite.Refused("The radio did not apply channel ${number + 1}.", attempted)
                onProgress(k + 1, records.size)
            }
            return@writing AirbandWrite.Written(attempted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@writing AirbandWrite.Refused(describe(e), attempted)
        } finally {
            // A session left open would keep the radio in its write screens: end it whatever happened.
            withContext(NonCancellable) { runCatching { ask(Msg.END, ByteArray(0), generation) } }
            if (session == generation) bestEffort { refreshChannels() }
        }
        }
    }

    /**
     * A snapshot of the settings and channel records, for lode-slim-33: saved before a firmware update,
     * compared after, restored on one tap. `ask` is private, so the radio I/O lives here as session methods
     * while the bytes and the diff live in the pure `protocol.SettingsSnapshot` model.
     */

    /** One single settings record (`what` 1 SETTINGS, 5 APRS or 14 RADIO, index 0), read in `READ` parts. */
    suspend fun readSettingsRecord(what: Int, generation: Long = session): ByteArray {
        if (mode != LinkMode.Link) throw RadioError("Settings are only read in Link mode.")
        if (_connection.value.stage != Stage.Ready) throw RadioError("Connect to the radio first.")
        if (session != generation) throw RadioError("The radio connection changed.")
        val maxLen = LinkCodec.MAX_PAYLOAD - 3
        val (total, head) = SettingsRecords.parseReadAnswer(
            ask(Msg.READ, SettingsRecords.readRequest(what, 0, 0, maxLen), generation).requireOk().data,
        )
        if (total == 0) throw RadioError("The radio returned an empty settings record.")
        val out = ByteArray(total)
        if (head.size > total) throw RadioError("The settings answer was longer than asked.")
        head.copyInto(out)
        var off = head.size
        while (off < total) {
            val (seen, part) = SettingsRecords.parseReadAnswer(
                ask(Msg.READ, SettingsRecords.readRequest(what, 0, off, minOf(maxLen, total - off)), generation).requireOk().data,
            )
            if (seen != total) throw RadioError("The settings record changed size while it was read.")
            if (part.size > total - off) throw RadioError("The settings answer was longer than asked.")
            part.copyInto(out, off)
            off += part.size
            if (part.isEmpty()) throw RadioError("The radio stopped answering the settings record.")
        }
        if (session != generation) throw RadioError("The radio connection changed.")
        return out
    }

    /** Sends one single settings record in `WRITE` parts. Null when the radio took the last one, else why it refused. */
    private suspend fun sendSettingsRecord(what: Int, record: ByteArray, generation: Long): String? {
        for ((off, len) in SettingsRecords.writePlan(record.size)) {
            val a = ask(Msg.WRITE, SettingsRecords.writeRequest(what, 0, off, record.size, record.copyOfRange(off, off + len)), generation)
            if (!a.ok) return a.reason()
        }
        return null
    }

    /**
     * Writes one single settings record in `WRITE` parts, then reads it back. Null when the radio holds what it should
     * ([SettingsKeep.matches]); [region] is the radio's, which it uses to store an APRS frequency.
     */
    suspend fun writeSettingsRecord(what: Int, record: ByteArray, label: String, generation: Long = session, region: Int? = null): String? {
        if (mode != LinkMode.Link) return "Settings are only written in Link mode."
        if (_connection.value.stage != Stage.Ready) return "Connect to the radio first."
        if (session != generation) return "The radio connection changed."
        if (!ready(LinkMode.Link)) return "The link to the radio is not ready. Nothing was written."
        val result = writing {
            try {
                sendSettingsRecord(what, record, generation)?.let { return@writing "The radio refused the $label record: $it" }
                if (SettingsKeep.matches(what, record, readSettingsRecord(what, generation), region)) null
                else "The $label record did not read back the same; send again."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                describe(e)
            }
        }
        txTimeoutMs = null // the record may have changed the transmit timeout
        return result
    }

    /** Every channel record the radio holds, as raw 41-byte records by number. Null when a page stalls. */
    suspend fun readChannelRecords(generation: Long = session): Map<Int, ByteArray>? {
        if (session != generation) return null
        return try {
            val out = LinkedHashMap<Int, ByteArray>()
            var from = 0
            var pages = 0
            while (from < ChannelRecord.MAX_CHANNELS) {
                val (next, recs) = SettingsRecords.parseChannelManyRaw(
                    ask(Msg.READ_MANY, Requests.readMany(Channel.WHAT, from, 64), generation).requireOk().data,
                )
                out.putAll(recs)
                if (next <= from) return null
                from = next
                pages++
                if (pages > ChannelRecord.MAX_CHANNELS) return null
            }
            if (session != generation) null else out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The three settings records and every channel record. Null when any read fails. */
    suspend fun readSettingsSnapshot(onProgress: (Int, Int) -> Unit = { _, _ -> }): SettingsSnapshot? {
        val generation = session
        return try {
            val settings = readSettingsRecord(SettingsRecords.WHAT_SETTINGS, generation)
            onProgress(1, 4)
            val aprs = readSettingsRecord(SettingsRecords.WHAT_APRS, generation)
            onProgress(2, 4)
            val radio = readSettingsRecord(SettingsRecords.WHAT_RADIO, generation)
            onProgress(3, 4)
            val channels = readChannelRecords(generation) ?: return null
            onProgress(4, 4)
            val uid = readUid(generation)
            if (session != generation) null else SettingsSnapshot(settings, aprs, radio, channels, uid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The unique ID of the radio on this connection, asked now: it is zeros (null here) until the radio has read it. */
    private suspend fun readUid(generation: Long): String? {
        val a = ask(Msg.INFO, generation = generation)
        return if (a.ok) Info.parse(a.data).uid else null
    }

    /**
     * Restores a snapshot onto the radio it came from. Everything is read and checked before anything is written; then
     * the three settings records go, each read back, and only then the channels (those added since the snapshot are
     * cleared with an empty record), inside one write session so the radio shows its progress. Null when the radio holds
     * the snapshot, else why not, with what was and was not written. Nothing here tunes a slot.
     *
     * A setting the radio never takes over the link, or that is newer than the snapshot, keeps the radio's value
     * ([SettingsKeep.merged]); [onKept] gets the names of those that differ from the snapshot.
     * [radioConfirmed] says that the person confirmed this radio by name, which is needed only when the snapshot or the
     * radio has no unique ID to compare.
     */
    suspend fun restoreSettingsSnapshot(
        snap: SettingsSnapshot,
        radioConfirmed: Boolean = false,
        onKept: (List<String>) -> Unit = {},
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): String? {
        if (mode != LinkMode.Link) return "Snapshots only restore in Link mode (KISS or CAT mode is on)."
        if (_connection.value.stage != Stage.Ready) return "Connect to the radio first."
        val generation = session
        if (!ready(LinkMode.Link)) return "The link to the radio is not ready. Nothing was written."
        val saved = listOf(
            Triple("settings", SettingsRecords.WHAT_SETTINGS, snap.settings),
            Triple("APRS", SettingsRecords.WHAT_APRS, snap.aprs),
            Triple("radio", SettingsRecords.WHAT_RADIO, snap.radio),
        )
        for ((label, _, bytes) in saved) if (bytes.isEmpty()) return "The snapshot $label record is empty; nothing was written."
        if (snap.channels.values.any { it.size != ChannelRecord.LEN }) return "A snapshot channel is not 41 bytes; nothing was written."
        if (snap.channels.keys.any { it !in 0 until ChannelRecord.MAX_CHANNELS }) return "A snapshot channel has a number the radio does not have; nothing was written."

        // Everything the writes depend on, read and checked first.
        val current: Map<Int, ByteArray>
        val records = ArrayList<Triple<String, Int, ByteArray>>()
        val region: Int
        try {
            val uid = readUid(generation)
            if (snap.uid != null && uid != null && snap.uid != uid) return "This snapshot is of another radio. Nothing was written."
            if ((snap.uid == null || uid == null) && !radioConfirmed) {
                return "The app can not tell whether this snapshot is of this radio. Confirm the radio by name first. Nothing was written."
            }
            val now = saved.associate { (_, what, _) -> what to readSettingsRecord(what, generation) }
            val settings = now.getValue(SettingsRecords.WHAT_SETTINGS)
            region = SettingsKeep.region(settings)
            val remoteKeys = SettingsKeep.remoteKeys(settings, _connection.value.info?.remoteKeys == true)
            val kept = ArrayList(SettingsKeep.keptOnRadio(snap.settings, settings))
            for ((label, what, bytes) in saved) {
                val held = now.getValue(what)
                var next = SettingsKeep.merged(what, bytes, held)
                if (what == SettingsRecords.WHAT_APRS && digiExtended(generation) && SettingsKeep.digi(next) != SettingsKeep.digi(held)) {
                    next = SettingsKeep.withDigi(next, SettingsKeep.digi(held)) // only its own record changes it now
                    kept += "digipeater"
                }
                SettingsKeep.refusal(what, next, held, remoteKeys)?.let { return "The radio would not take the snapshot's $label record: $it. Nothing was written." }
                records += Triple(label, what, next)
            }
            current = readChannelRecords(generation) ?: return "The radio's channel list could not be read; nothing was written."
            onKept(kept)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "${describe(e)} Nothing was written."
        }

        val writes = snap.channels.keys.sorted()
        val clears = (current.keys - snap.channels.keys).sorted()
        val total = records.size + writes.size + clears.size
        val wrote = ArrayList<String>() // the labels of the records the radio holds now
        var channels = 0
        var cleared = 0
        var sending: String? = null // what is on its way: if the link drops here, nobody knows whether it arrived
        val refused = ArrayList<String>() // channels the radio will never take, each with its reason
        fun stopped(why: String): String = why + restoreOutcome(records.map { it.first }, wrote, writes.size, channels, clears.size, cleared, sending, refused)
        fun progressed() = onProgress(wrote.size + channels + cleared + refused.size, total)
        var began = false
        try {
            ask(Msg.BEGIN, Requests.begin(total), generation).requireOk()
            began = true
            onProgress(0, total)
            for ((label, what, bytes) in records) {
                sending = "the $label record"
                sendSettingsRecord(what, bytes, generation)?.let { sending = null; return stopped("The radio refused the $label record: $it.") }
                if (!SettingsKeep.matches(what, bytes, readSettingsRecord(what, generation), region)) return stopped("The $label record did not read back the same.")
                sending = null
                wrote += label
                progressed()
            }
            for (n in writes) {
                sending = "channel ${n + 1}"
                val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Channel.WHAT, n, snap.channels.getValue(n)), generation = generation)
                sending = null
                if (a.status == Status.Invalid) { // the record is wrong for this radio, for example its zone is gone: the next one may be fine
                    refused += "${n + 1} (${String(a.data, Charsets.US_ASCII).drop(1).ifEmpty { a.reason() }})"
                } else {
                    if (!a.ok || a.data.firstOrNull()?.toInt() != 1) return stopped("The radio did not take channel ${n + 1}: ${a.reason()}.")
                    channels++
                }
                progressed()
            }
            for (n in clears) {
                sending = "channel ${n + 1}"
                val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Channel.WHAT, n, ByteArray(0)), generation = generation)
                sending = null
                if (!a.ok || a.data.firstOrNull()?.toInt() != 1) return stopped("Channel ${n + 1}, added after the snapshot, could not be cleared: ${a.reason()}.")
                cleared++
                progressed()
            }
            if (refused.isEmpty()) return null
            return "The radio refused ${refused.size} of ${writes.size} channels: ${listed(refused)}. Everything else in the snapshot was restored."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return if (began) stopped(describe(e)) else "${describe(e)} Nothing was written."
        } finally {
            // Also when BEGIN got no answer: the radio may have opened the session.
            withContext(NonCancellable) { runCatching { ask(Msg.END, ByteArray(0), generation) } }
            if (session == generation) bestEffort { refreshChannels() }
        }
    }

    /** Whether the digipeater has options the APRS record does not show, which make the radio refuse a change there. */
    private suspend fun digiExtended(generation: Long): Boolean {
        if ((_connection.value.hello?.caps ?: 0) and Msg.CAP_DIGI == 0) return false
        val a = ask(Msg.READ, DigiRecord.readRequest(), generation)
        return a.ok && DigiRecord.parse(a.data).bits and DIGI_IN_APRS_RECORD.inv() != 0
    }

    suspend fun refreshHeard() {
        val all = ArrayList<Station>()
        var total = Int.MAX_VALUE
        while (all.size < total && all.size < 100) {
            val (n, page) = Station.parsePage(ask(Msg.HEARD, Requests.heard(all.size)).requireOk().data)
            total = n
            if (page.isEmpty()) break
            all += page
        }
        _stations.value = all
    }

    /** WRITE returns only status on success. WRITE_MANY also reports how many records it applied. */
    private fun applied(a: Answer, what: String) {
        if (a.status == Status.Invalid || a.status == Status.Refused) {
            throw RadioError(String(a.data, Charsets.US_ASCII).trim().ifEmpty { a.reason() })
        }
        if (a.status == Status.Busy) throw RadioError("The radio stayed busy writing $what; try again.")
        a.requireOk()
        if (a.type == Msg.WRITE_MANY && a.data.firstOrNull()?.toInt() != 1) throw RadioError("The radio did not apply $what.")
    }

    private fun clearMirror() { _screen.value = emptyList(); _mirror.value = null }

    /** A Live View visit starts: the mirror starts empty and answers read for an earlier visit are dropped. */
    fun enterLiveView() { routeEpoch.incrementAndGet(); synchronized(admission) { clearMirror() } }

    /** The visit ends: the mirror is torn down and an in-flight refresh is cancelled and its answer dropped. */
    fun leaveLiveView() {
        routeEpoch.incrementAndGet()
        synchronized(admission) { clearMirror() }
        refreshJob?.cancel()
    }

    internal fun cancelScreenRefresh() { refreshJob?.cancel() }

    /** Starts a refresh unless the previous tick is still reading, so slow links can finish a full snapshot. */
    fun launchRefreshScreen() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { bestEffort { refreshScreen() } }
    }

    /**
     * Reads the screen text: UI, then MORE while the radio says more follows, at most [SCREEN_MORE_MAX] times, all in
     * one hold of the request lock. The result is published only if the session and the Live View visit are still the
     * ones it started in.
     */
    suspend fun refreshScreen() {
        val startSession = session
        val epoch = routeEpoch.get()
        val lines = ArrayList<String>()
        var partial = false
        mutex.withLock {
            var a = exchange(Msg.UI, ByteArray(0), startSession).requireOk()
            var more = 0
            while (true) {
                lines += LiveView.parse(a.data)
                if (a.data.isEmpty() || a.data[0].toInt() == 0) break
                if (more == SCREEN_MORE_MAX) { partial = true; break }
                more++
                a = exchange(Msg.MORE, ByteArray(0), startSession).requireOk()
            }
            val screenReadAt = clock()
            val info = try {
                val response = exchange(Msg.INFO, ByteArray(0), startSession)
                if (response.ok) Info.parse(response.data) else null
            } catch (_: RadioError) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            // A queued KEY must see the INFO answer before it can acquire the request lock.
            synchronized(admission) {
                if (session != startSession || routeEpoch.get() != epoch) return
                _connection.update { it.copy(info = info ?: it.info?.copy(remoteKeys = null)) }
                _screen.value = lines
                _mirror.value = Snapshot(lines, partial, startSession, epoch, mirrorSeq.incrementAndGet(), screenReadAt)
            }
        }
    }

        /**
     * The radio's own read-only readback (`bench`, the terminal's `ui radio`), read over LINK-19 with what=4.
     * No command is sent that changes anything: this is the same list the cable terminal prints.
     */
    suspend fun readUiRadio(): List<String> {
        val startSession = session
        val epoch = routeEpoch.get()
        return mutex.withLock {
            val lines = ArrayList<String>()
            var a = exchange(Msg.UI, byteArrayOf(4), startSession).requireOk()
            var more = 0
            while (true) {
                val body = a.data
                if (body.isNotEmpty()) {
                    val text = String(body, 1, body.size - 1, Charsets.US_ASCII)
                    lines += text.split("\n").map { it.trimEnd('\r') }.filter { it.isNotBlank() }
                }
                if (body.isEmpty() || body[0].toInt() == 0) break
                if (more++ >= SCREEN_MORE_MAX) break
                a = exchange(Msg.MORE, ByteArray(0), startSession).requireOk()
            }
            if (session != startSession || routeEpoch.get() != epoch) throw RadioError("The radio connection changed.")
            lines
        }
    }

    /**
     * One keypad key to the radio, only while the mirror it was tapped on is current. A second call while one is
     * outstanding returns the first's result and sends nothing. Never retried: after a timeout the result is
     * [KeyResult.Unknown] and the next refresh shows what happened.
     */
    suspend fun key(code: Int, press: Press, tapped: Snapshot?): KeyResult {
        if (code !in 0..KEY_LAST_CODE || (press != Press.Short && press != Press.Long)) {
            return KeyResult.NotSent("That is not a keypad key.")
        }
        return keyRequest(byteArrayOf(code.toByte(), press.wire.toByte()), tapped)
    }

    suspend fun knob(steps: Int, tapped: Snapshot?): KeyResult {
        if (steps !in -KNOB_MAX..KNOB_MAX || steps == 0) return KeyResult.NotSent("That is not a knob step.")
        return keyRequest(byteArrayOf(KEY_KNOB.toByte(), steps.toByte()), tapped)
    }

    /** Why a hold-to-talk press cannot go now, or null when it can. */
    private fun pttProblem(): String? = when (_connection.value.info?.phonePtt) {
        false -> "Phone PTT is off on the radio."
        null -> "The radio did not report Phone PTT."
        else -> pttDisabledReason()
    }

    private fun pttDisabledReason(): String? = if (writesActive > 0) "The radio is busy writing. Try again." else null

    /** A write is in flight (a backup, a file transfer, a flash): the hold-to-talk button is disabled with a reason. */
    private suspend fun <T> writing(block: suspend () -> T): T {
        synchronized(pttLock) { writesActive++; pttUi(_connection.value.ptt.active) }
        try {
            return block()
        } finally {
            synchronized(pttLock) { writesActive--; pttUi(_connection.value.ptt.active) }
        }
    }

    private fun pttUi(active: Boolean, reason: String? = pttDisabledReason()) {
        _connection.update { it.copy(ptt = PttUi(active, reason)) }
    }

    /**
     * A hold-to-talk press (LINK-20, 0 9 2 6): `KEY` PTT `ON` once, then `ALIVE` every 500 ms while the finger stays
     * down. [press] is the gesture's token: [PttPress.release] marks it for ever, so a quick tap cannot key after
     * the finger is gone. [finger] is the UI's fresh token. No latch and no retry: a refused or unanswered `ON`
     * sends nothing more (an `Unknown` also sends `OFF`, because the `ON` may have reached the radio).
     */
    suspend fun pttDown(press: PttPress, slot: Int, finger: () -> Boolean = { true }): KeyResult {
        if (mode != LinkMode.Link) return KeyResult.NotSent("Push to talk is only available in a connected Link session.")
        if (!ready(LinkMode.Link)) return KeyResult.NotSent("The link to the radio is not ready. Nothing was sent.")
        pttProblem()?.let { return KeyResult.NotSent(it) }
        if (press.released) return KeyResult.NotSent("The push to talk gesture ended.")
        val generation = session
        // Register the press before the hold-cap read: a release while that read is in flight (an incoming call, a
        // window focus loss, ON_PAUSE) must find it, or the ON would go out after the gesture is gone.
        synchronized(pttLock) {
            if (press.released) return KeyResult.NotSent("The push to talk gesture ended.")
            pttPress = press
            pttGen = generation
            pttJob?.cancel() // a previous press's loop must not outlive this one
            pttJob = null
        }
        // A new press clears the last cut's message.
        if (_connection.value.pttMessage != null) _connection.update { it.copy(pttMessage = null) }
        val maxHold = try {
            // The hold cap is read before ON, so the first ALIVE is not delayed past the radio's dead man.
            pttMaxHoldMs()
        } catch (e: CancellationException) {
            synchronized(pttLock) { if (pttPress === press) { pttPress = null; pttUi(false) } }
            throw e
        }
        val result = try {
            pttMutex.withLock {
                try {
                    pttResult(ask(Msg.KEY, byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_ON.toByte(), slot.toByte()), generation) {
                        // A late key-down is dropped: the gesture ended, the finger token went stale or the session changed.
                        if (press.released || !finger() || generation != session) throw RadioError("The push to talk gesture ended.")
                        pttProblem()?.let { throw RadioError(it) }
                    })
                } catch (e: NoAnswer) {
                    KeyResult.Unknown
                } catch (e: RadioError) {
                    KeyResult.NotSent(e.message ?: "The push to talk was not sent.")
                }
            }
        } catch (e: CancellationException) {
            synchronized(pttLock) { if (pttPress === press) { pttPress = null; pttUi(false) } }
            throw e
        }
        if (result == KeyResult.Ok) {
            // A quick tap may have released during the ON: let go at once, no keepalive.
            if (press.released) {
                bestEffort { pttMutex.withLock { sendPttOff(generation) } }
                synchronized(pttLock) { if (pttPress === press) { pttPress = null; pttUi(false) } }
                return KeyResult.NotSent("The push to talk gesture ended.")
            }
            synchronized(pttLock) {
                if (pttPress === press) {
                    pttJob = scope.launch { pttKeepalive(press, generation, finger, maxHold) }
                    pttUi(active = true)
                }
            }
        } else {
            if (result == KeyResult.Unknown) {
                // The ON may have reached the radio: let go at once, best effort, after its answer or timeout.
                bestEffort { pttMutex.withLock { sendPttOff(generation) } }
            }
            synchronized(pttLock) { if (pttPress === press) { pttPress = null; pttUi(false) } }
        }
        return result
    }

    /** Lets go of a hold-to-talk press: the keepalive stops and one `OFF` follows, after any `ON` in flight. A null
     * [press] releases whatever press is current (a lifecycle pause or stop). */
    suspend fun pttUp(press: PttPress?) {
        val generation = synchronized(pttLock) {
            val p = press ?: pttPress ?: return
            p.release()
            if (pttPress !== p) return
            pttPress = null
            pttGen
        }
        pttJob?.cancel()
        pttJob = null
        pttUi(false)
        onPttEnd = null
        bestEffort { pttMutex.withLock { sendPttOff(generation) }
        }
    }

    private fun pttResult(a: Answer): KeyResult = when (a.status) {
        Status.Ok -> KeyResult.Ok
        Status.Refused -> KeyResult.Refused
        Status.Busy -> KeyResult.Busy
        Status.BadArg -> KeyResult.BadArg
        Status.Invalid -> if (a.data.isEmpty()) KeyResult.BadArg else KeyResult.Invalid(String(a.data, Charsets.US_ASCII))
        else -> KeyResult.Invalid(a.reason())
    }

    private suspend fun sendPttOff(generation: Long) {
        if (generation != session) return
        try {
            ask(Msg.KEY, byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_OFF.toByte()), generation) {
                if (generation != session) throw RadioError("The radio connection changed.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun pttKeepalive(press: PttPress, generation: Long, finger: () -> Boolean, maxHoldMs: Long) {
        val start = clock()
        var failures = 0
        while (currentCoroutineContext()[Job]?.isActive == true && generation == session && !press.released) {
            delay(PTT_KEEPALIVE_MS)
            if (!finger() || press.released || currentCoroutineContext()[Job]?.isActive != true || generation != session) break
            if (clock() - start >= maxHoldMs) break
            val answer = try {
                pttMutex.withLock {
                    if (generation != session || press.released || pttPress !== press) return@withLock null
                    ask(Msg.KEY, byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_ALIVE.toByte()), generation) {
                        if (generation != session || press.released || pttPress !== press) throw RadioError("The push to talk gesture ended.")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (answer?.status == Status.Ok) {
                failures = 0
            } else {
                failures++
                if (failures >= 2) {
                    _connection.update {
                        it.copy(pttMessage = when (answer?.status) {
                            Status.Refused -> KeyResult.Refused.message
                            Status.Invalid -> answer.data.takeIf { d -> d.isNotEmpty() }?.let { d -> String(d, Charsets.US_ASCII) } ?: "The radio ended the transmission."
                            else -> "No answer. The transmission was let go."
                        })
                    }
                    break
                }
            }
        }
        // A stale finger token, the hold cap or two failed keepalives lets go; a release ([pttUp]) already sent its OFF.
        if (!press.released) bestEffort { pttMutex.withLock { sendPttOff(generation) } }
        onPttEnd?.invoke()
        synchronized(pttLock) {
            if (pttPress === press) { pttPress = null; pttUi(false) }
        }
    }

    /** The app's longest hold: the radio's own transmit timeout, or the 120 s default when the record is unavailable. */
    private suspend fun pttMaxHoldMs(): Long {
        txTimeoutMs?.let { return it }
        val record = try {
            readSettingsRecord(SettingsRecords.WHAT_SETTINGS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val timeout = if (record == null) -1 else try { GeneralSettings.parse(record).txTimeout } catch (_: Exception) { -1 }
        // A failed read keeps the default without caching it, so a later press tries the radio again.
        if (timeout !in 1..20) return PTT_DEFAULT_MAX_HOLD_MS
        val ms = timeout * 30_000L
        txTimeoutMs = ms
        return ms
    }

    private suspend fun keyRequest(payload: ByteArray, tapped: Snapshot?): KeyResult {
        val mine = CompletableDeferred<KeyResult>()
        val running = synchronized(keyLock) { keyInflight ?: run { keyInflight = mine; null } }
        if (running != null) return running.await()
        var result: KeyResult = KeyResult.Unknown
        try {
            result = sendKey(payload, tapped)
            return result
        } finally {
            synchronized(keyLock) { keyInflight = null }
            mine.complete(result)
        }
    }

    private suspend fun sendKey(payload: ByteArray, tapped: Snapshot?): KeyResult {
        val s = session
        val epoch = routeEpoch.get()
        return try {
            val a = ask(Msg.KEY, payload, s) { checkKeyAllowed(s, epoch, tapped) }
            when (a.status) {
                Status.Ok -> KeyResult.Ok
                Status.Refused -> KeyResult.Refused
                Status.Busy -> KeyResult.Busy
                Status.BadArg -> KeyResult.BadArg
                Status.Invalid -> if (a.data.isEmpty()) KeyResult.BadArg else KeyResult.Invalid(String(a.data, Charsets.US_ASCII))
                else -> KeyResult.Invalid(a.reason())
            }
        } catch (e: NoAnswer) {
            KeyResult.Unknown
        } catch (e: RadioError) {
            KeyResult.NotSent(e.message ?: "The key was not sent.")
        }
    }

    /**
     * Sends one FT8 transmission (M16 slice 3): the 79 tones, the carrier in 10 Hz units, the measured slope in
     * milli-Hz per gain step and the start into the slot. The radio plans and keys it; nothing is sent until then.
     * Returns null on success, or a message for the screen.
     */
    suspend fun sendFt8(tones: IntArray, offsetHz: Double, slopeMilliHz: Int, startMs: Int): String? {
        if (mode != LinkMode.Link) return "FT8 transmit is only available in a connected Link session."
        if (!ready(LinkMode.Link)) return "The link to the radio is not ready. Nothing was sent."
        val payload = ByteArray(12 + tones.size)
        val offset = (offsetHz / 10.0).toInt()
        for (i in 0 until 4) {
            payload[i] = ((offset shr (8 * i)) and 0xFF).toByte()
            payload[4 + i] = (((slopeMilliHz and 0xFFFFFFFF.toInt()) shr (8 * i)) and 0xFF).toByte()
            payload[8 + i] = (((startMs and 0xFFFFFFFF.toInt()) shr (8 * i)) and 0xFF).toByte()
        }
        for ((i, t) in tones.withIndex()) payload[12 + i] = t.toByte()
        val a = ask(Msg.FT8, payload)
        return when (a.status) {
            Status.Ok -> null
            Status.Refused -> "The radio refused FT8 transmit (remote keys off)."
            Status.BadArg -> "The radio rejected the FT8 request."
            Status.Invalid -> a.data.takeIf { it.isNotEmpty() }?.let { String(it, Charsets.US_ASCII) } ?: "The radio refused the FT8 request."
            else -> "The radio did not accept the FT8 request."
        }
    }

    /** Stops the FT8 transmission at once (M16 slice 3). */
    suspend fun stopFt8(): String? {
        if (mode != LinkMode.Link) return null
        val a = ask(Msg.FT8_STOP)
        return if (a.status == Status.Ok) null else "The radio did not accept the FT8 stop."
    }

    /**
     * Card lode-pa-cal: one calibration command. Returns null on success, or a message for the screen.
     * `UnknownType` is the firmware without the feature: the screen then shows a row and no buttons.
     */
    private suspend fun paCal(payload: ByteArray): String? {
        if (mode != LinkMode.Link) return "The calibration needs a connected Link session."
        if (!ready(LinkMode.Link)) return "The link to the radio is not ready. Nothing was sent."
        val a = ask(Msg.PA_CAL, payload)
        return when (a.status) {
            Status.Ok -> null
            Status.UnknownType -> "This radio firmware has no amplifier calibration."
            Status.Invalid -> a.data.takeIf { it.isNotEmpty() }?.let { String(it, Charsets.US_ASCII) }
                ?: "The radio refused the calibration command."
            Status.BadArg -> "The radio rejected the calibration request."
            Status.Busy -> "The radio is busy; try again."
            else -> "The radio did not accept the calibration command."
        }
    }

    suspend fun paCalStart(confirmed: Boolean): String? = paCal(Requests.paCalStart(confirmed))

    suspend fun paCalCancel(): String? = paCal(Requests.paCalCancel())

    suspend fun paCalSave(): String? = paCal(Requests.paCalSave())

    suspend fun paCalReset(): String? = paCal(Requests.paCalReset())

    /** Record hundredths of a watt read at [point] (0..5). */
    suspend fun paCalWatts(point: Int, centiwatts: Int): String? = paCal(Requests.paCalWatts(point, centiwatts))

    suspend fun paCalSkip(point: Int): String? = paCal(Requests.paCalSkip(point))

    /** The session state, or null when the firmware has no calibration or the answer is not one. */
    suspend fun paCalState(): PaCalState? {
        if (mode != LinkMode.Link) return null
        if (!ready(LinkMode.Link)) return null
        val a = try { ask(Msg.PA_CAL, Requests.paCalState()) } catch (e: Exception) { return null }
        if (a.status != Status.Ok) return null
        return PaCalState.parse(String(a.data, Charsets.US_ASCII))
    }

    // Runs as the write's beforeSend, under the admission lock: it must not suspend and reads only volatile or atomic state.
    private fun checkKeyAllowed(startSession: Long, epoch: Long, snapshot: Snapshot?) {
        if (session != startSession || mode != LinkMode.Link || _connection.value.stage != Stage.Ready || routeEpoch.get() != epoch) {
            throw RadioError("The radio connection changed.")
        }
        when (_connection.value.info?.remoteKeys) {
            false -> throw RadioError("Remote keys is off on the radio.")
            null -> throw RadioError("The radio did not report Remote keys.")
            true -> Unit
        }
        if (snapshot == null || _mirror.value !== snapshot ||
            snapshot.session != startSession || snapshot.routeEpoch != epoch || snapshot.expired(clock())
        ) {
            throw RadioError("The screen copy is out of date. Wait for the next refresh.")
        }
    }

    /**
     * Reads the radio's event log. One LOG_READ at a time. The next [before] is the last decoded
     * record's sequence. Stops on an empty page, on [maxRequests], or at 40 records.
     */
    suspend fun readLog(most: Int = 8, maxRequests: Int = 5): List<LogRecord> {
        if (mode != LinkMode.Link) throw RadioError("The event log is only read in Link mode.")
        val cap = most.coerceIn(1, 8)
        val requests = maxRequests.coerceAtLeast(1)
        val out = ArrayList<LogRecord>()
        var before = 0xFFFF_FFFFL
        var previousLast: Long? = null
        repeat(requests) {
            if (out.size >= 40) return out
            val page = try {
                LogRecords.parseAnswer(ask(Msg.LOG_READ, Requests.logRead(before, cap)).requireOk().data)
            } catch (e: IllegalArgumentException) {
                throw RadioError("The log page was truncated.")
            }
            if (page.records.isEmpty()) return out
            val first = page.records.first().seq
            if (first >= before) throw RadioError("The log page did not move backward.")
            val last = page.records.last().seq
            if (previousLast != null && page.records.any { it.seq == previousLast }) {
                throw RadioError("The log page repeated a record.")
            }
            val room = 40 - out.size
            out.addAll(page.records.take(room))
            previousLast = last
            before = last
        }
        return out
    }

    /**
     * The setup wizard's load and save (lode-slim-31): the callsign and region out of the radio's
     * settings record, and a callsign write with a read-back check. Thin adapters over
     * [SettingsWizardLink]; the record rules themselves live in protocol/.
     */
    suspend fun loadWizardSettings(): WizardSettings? {
        if (!ready(LinkMode.Link)) return null
        val generation = session
        return try {
            SettingsWizardLink({ op, payload ->
                val a = ask(op, payload, generation)
                if (session != generation) throw RadioError("Superseded.")
                WizardAnswer(a.rawStatus, a.data)
            }).load()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    suspend fun saveWizardSettings(callsign: String, region: Int): WizardSaveResult {
        if (!ready(LinkMode.Link)) return WizardSaveResult.Failed("Connect to a radio first.")
        val generation = session
        return try {
            SettingsWizardLink({ op, payload ->
                val a = ask(op, payload, generation)
                if (session != generation) throw RadioError("Superseded.")
                WizardAnswer(a.rawStatus, a.data)
            }).save(callsign, region)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            WizardSaveResult.Failed(describe(e))
        }
    }

    suspend fun tuneChannel(slot: Int, channelNumber: Int): String? = try {
        val a = ask(Msg.TUNE, Requests.tuneChannel(slot, channelNumber)); changed(a)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    suspend fun setFrequency(slot: Int, mhz: Double): String? = try {
        val a = ask(Msg.SLOT, Requests.setFrequency(slot, Math.round(mhz * 100_000)))
        changed(a)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    suspend fun setMode(slot: Int, mode: Int): String? = try {
        val a = ask(Msg.SLOT, Requests.setMode(slot, mode)); changed(a)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    suspend fun getRad950Cal(): Rad950CalStatus =
        Rad950CalStatus.parse(ask(Msg.RAD950_CAL, Requests.rad950CalGet()).requireOk().data)

    suspend fun setRad950Cal(offsetMs: Int): Rad950CalStatus =
        Rad950CalStatus.parse(ask(Msg.RAD950_CAL, Requests.rad950CalSet(offsetMs)).requireOk().data)

    suspend fun readRad950Telemetry(from: Int = 0): Rad950TelemetryPage =
        Rad950TelemetryPage.parse(ask(Msg.RAD950_CAL, Requests.rad950Telemetry(from)).requireOk().data)

    suspend fun clearRad950Telemetry(): Rad950CalStatus =
        Rad950CalStatus.parse(ask(Msg.RAD950_CAL, Requests.rad950TelemetryClear()).requireOk().data)

    /** Refreshes RAD950 calibration status and paged capture telemetry into [rad950]. */
    suspend fun refreshRad950(): String? {
        _rad950.update { it.copy(busy = true, error = null) }
        return try {
            val st = getRad950Cal()
            val all = ArrayList<Rad950Attempt>()
            var total = st.totalAttempts
            var ringLen = st.ringLen
            var from = 0
            while (from == 0 || (all.size < ringLen && from < st.ringCap)) {
                val page = readRad950Telemetry(from)
                total = page.totalAttempts
                ringLen = page.ringLen
                if (page.entries.isEmpty()) break
                all += page.entries
                from += page.entries.size
            }
            _rad950.value = Rad950Ui(status = st, attempts = all, totalAttempts = total, busy = false)
            null
        } catch (e: CancellationException) {
            _rad950.update { it.copy(busy = false) } // or the buttons stay off
            throw e
        } catch (e: Exception) {
            val msg = describe(e)
            _rad950.update { it.copy(busy = false, error = msg) }
            msg
        }
    }

    /** Validates bounds locally (`-2000..+2000` ms), persists calibration on the radio, and refreshes [rad950]. */
    suspend fun applyRad950Offset(offsetMs: Int): String? {
        if (offsetMs < -2000 || offsetMs > 2000) {
            val msg = "Offset must be between -2000 and +2000 ms (got $offsetMs)."
            _rad950.update { it.copy(busy = false, message = null, error = msg) }
            return msg
        }
        _rad950.update { it.copy(busy = true, message = null, error = null) }
        return try {
            val st = setRad950Cal(offsetMs)
            _rad950.update {
                it.copy(
                    status = st,
                    totalAttempts = st.totalAttempts,
                    busy = false,
                    message = if (st.offsetMs == 0) "Calibration reset to 0 ms (UNCAL)." else "Saved calibration offset ${st.offsetMs} ms.",
                    error = null,
                )
            }
            val refreshErr = refreshRad950()
            if (refreshErr == null) {
                _rad950.update {
                    it.copy(message = if (st.offsetMs == 0) "Calibration reset to 0 ms (UNCAL)." else "Saved calibration offset ${st.offsetMs} ms.")
                }
            }
            refreshErr
        } catch (e: CancellationException) {
            _rad950.update { it.copy(busy = false) } // or the buttons stay off
            throw e
        } catch (e: Exception) {
            val msg = describe(e)
            _rad950.update { it.copy(busy = false, message = null, error = msg) }
            msg
        }
    }

    /** Clears the radio telemetry ring buffer and updates [rad950]. */
    suspend fun resetRad950Telemetry(): String? {
        _rad950.update { it.copy(busy = true, message = null, error = null) }
        return try {
            val st = clearRad950Telemetry()
            _rad950.value = Rad950Ui(
                status = st,
                attempts = emptyList(),
                totalAttempts = st.totalAttempts,
                busy = false,
                message = "Telemetry ring cleared.",
                error = null,
            )
            null
        } catch (e: CancellationException) {
            _rad950.update { it.copy(busy = false) } // or the buttons stay off
            throw e
        } catch (e: Exception) {
            val msg = describe(e)
            _rad950.update { it.copy(busy = false, message = null, error = msg) }
            msg
        }
    }

    /** The satellite records the radio holds (READ_MANY of `what::SAT`), by index: the raw 152-byte records. */
    suspend fun readSatellites(): Map<Int, ByteArray> {
        if (mode != LinkMode.Link) throw RadioError("Satellites are only read in Link mode.")
        val out = LinkedHashMap<Int, ByteArray>()
        var from = 0
        while (from < Msg.SATS_MAX) {
            val r = Reader(ask(Msg.READ_MANY, SatLink.readManySatRequest(from)).requireOk().data)
            val next = r.u16()
            var got = 0
            while (r.left > 0) { val i = r.u16(); val n = r.u8(); out[i] = r.bytes(n); got++ }
            if (got == 0 || next <= from) break
            from = next
        }
        return out
    }

    /** The radio's `what::SAT_INFO`, or null when it holds none. */
    suspend fun readSatInfo(): dev.lodestone.companion.sat.SatWire.Info? {
        val r = Reader(ask(Msg.READ_MANY, SatLink.readSatInfoRequest()).requireOk().data)
        r.u16()
        while (r.left > 0) { val i = r.u16(); val n = r.u8(); val b = r.bytes(n); if (i == 0 && n > 0) return dev.lodestone.companion.sat.SatWire.decodeInfo(b).getOrNull() }
        return null
    }

    /** A link write sent again while the radio answers Busy (its store still writing: link.rs Status::Busy, as tools/ferrite_link.py `_ok` does for 3 s). */
    private suspend fun askUntilNotBusy(type: Int, payload: ByteArray, tries: Int = SAT_BUSY_TRIES, generation: Long = session): Answer {
        var a = ask(type, payload, generation)
        var n = 1
        while (a.status == Status.Busy && n < tries) { delay(SAT_POLL_MS); a = ask(type, payload, generation); n++ }
        return a
    }

    /**
     * Replaces the radio's satellites with [records] (152 bytes each, at most 32) and writes [info], then reads them
     * back. The order the radio's store is kindest to (LINK-63): every satellite deleted at once (an empty record at
     * index 0xFFFF, one rewrite of the region), each record into its place, the info last, inside a write session
     * so the radio shows its progress. The radio stages one satellite at a time and answers Busy until its store has
     * written it (crates/ferrite-store/src/sats.rs `sat_stage_rec`, crates/ferrite-app/src/link/lists.rs SAT arm), so
     * each write is sent again while Busy; the clear runs in the radio's store task too, so the records go only once
     * the radio reads back empty. Every record is checked as the radio checks it before anything is deleted. When
     * [info] has no declination the radio's own is kept. The per-satellite choices (trim, transponder, power) stay
     * with the catalogue number on the radio. Nothing here transmits. Returns null when every record reads back the
     * same, else why not.
     */
    suspend fun syncSatellites(records: List<ByteArray>, info: dev.lodestone.companion.sat.SatWire.Info, onProgress: (Int, Int) -> Unit = { _, _ -> }): String? {
        if (mode != LinkMode.Link) return "Satellites are sent in Link mode only (${if (mode == LinkMode.Cat) "CAT" else "KISS"} mode is on)."
        if (_connection.value.stage != Stage.Ready) return "Connect to the radio first."
        if (records.size > Msg.SATS_MAX) return "The radio holds ${Msg.SATS_MAX} satellites at most."
        if (records.any { it.size != dev.lodestone.companion.sat.SatWire.REC_LEN }) return "A satellite record is not 152 bytes."
        records.forEachIndexed { k, rec ->
            dev.lodestone.companion.sat.SatWire.decode(rec).exceptionOrNull()?.let { return "Satellite ${k + 1} would be refused by the radio: ${it.message}. Nothing was sent." }
        }
        val total = records.size + 2
        return try {
            var keep: Int? = null
            if (info.decl == null) bestEffort { keep = readSatInfo()?.decl }
            val toWrite = if (keep != null) info.copy(decl = keep) else info
            try { // END goes even when the answer to BEGIN was lost: the radio may have opened the session
                ask(Msg.BEGIN, Requests.begin(total)).requireOk()
                fun Answer.applied(what: String) {
                    if (status == Status.Busy) throw RadioError("The radio stayed busy writing $what; send again.")
                    requireOk(); if (data.isEmpty() || data[0].toInt() != 1) throw RadioError("The radio did not apply $what.")
                }
                askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Msg.WHAT_SAT, Msg.ADD_INDEX, ByteArray(0))).applied("the clear")
                var left = readSatellites().size
                var polls = 0
                while (left > 0 && polls < SAT_BUSY_TRIES) { delay(SAT_POLL_MS); left = readSatellites().size; polls++ }
                if (left > 0) throw RadioError("The radio has not finished deleting its satellites; send again.")
                onProgress(1, total)
                records.forEachIndexed { k, rec ->
                    val a = askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Msg.WHAT_SAT, k, rec))
                    if (a.status == Status.Invalid) throw RadioError("The radio refused satellite ${k + 1}: ${String(a.data.copyOfRange(minOf(1, a.data.size), a.data.size), Charsets.US_ASCII)}")
                    a.applied("satellite ${k + 1}")
                    onProgress(k + 2, total)
                }
                askUntilNotBusy(Msg.WRITE_MANY, Requests.writeMany(Msg.WHAT_SAT_INFO, 0, dev.lodestone.companion.sat.SatWire.encodeInfo(toWrite))).applied("the satellite info")
                onProgress(total, total)
            } finally { withContext(NonCancellable) { runCatching { ask(Msg.END) } } }
            // the store may still be writing the last record: read again for a short while before calling it different
            var why: String? = "not read"
            var tries = 0
            while (why != null && tries < SAT_BUSY_TRIES) {
                if (tries > 0) delay(SAT_POLL_MS)
                val back = readSatellites()
                val same = records.indices.count { k -> back[k]?.contentEquals(records[k]) == true }
                why = when {
                    same != records.size -> "Read back $same of ${records.size} satellites the same; send again."
                    back.keys.any { it >= records.size } -> "The radio still holds satellites past the ${records.size} sent; send again."
                    else -> null
                }
                tries++
            }
            why
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { describe(e) }
    }

    /** Sends an APRS message through the radio. */
    suspend fun sendMessage(to: String, text: String): SendResult {
        val t = to.trim().uppercase()
        if (t.isEmpty() || t.length > 9) return SendResult.Failed("Enter the station's callsign, up to 9 characters (for example N0CALL-9).")
        if (text.isBlank()) return SendResult.Failed("Type a message first.")
        if (text.length > 67) return SendResult.Failed("An APRS message holds at most 67 characters; this one has ${text.length}.")
        return try {
            val a = ask(Msg.MSG_SEND, Requests.msgSend(t, text.trim()))
            if (!a.ok) SendResult.Failed(a.reason()) else {
                // The radio has the message now. A list that can not be read must not make it look unsent.
                bestEffort { refreshMessages() }
                // HF-19.2: the second byte is the number the APRS task gave it, for an ack handshake.
                SendResult.Queued(a.data.firstOrNull()?.toInt() == 1, a.data.getOrNull(1)?.toInt())
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { SendResult.Failed(describe(e)) }
    }

    /**
     * Stops the radio trying one of ours (LINK-49, APRS-13.1), as its own Stop sending does. Null when it was not
     * being tried; a refusal leaves the radio's next report showing the truth.
     */
    suspend fun stopSending(to: String, text: String): String? = try {
        val a = ask(Msg.MSG_STOP, Requests.msgStop(to.trim().uppercase(), text))
        if (a.ok) null else a.reason()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    }

    suspend fun deleteMessage(m: AprsMessage) {
        try {
            ask(Msg.MSG_DELETE, Requests.msgDelete(m.inbound, m.peer, m.text)); refreshMessages()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort, as before: the next refresh shows the truth. Cancellation is never swallowed.
        }
    }

    suspend fun step(slot: Int, steps: Int): String? = try {
        val a = ask(Msg.TUNE, Requests.tuneStep(slot, steps)); changed(a)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    suspend fun makeActive(slot: Int): String? = try {
        val a = ask(Msg.SLOT, Requests.makeActive(slot)); changed(a)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    suspend fun beacon(): String? = try {
        val a = ask(Msg.BEACON); if (a.ok) null else a.reason()
    } catch (e: CancellationException) { throw e } catch (e: Exception) { describe(e) }

    // KISS side

    suspend fun kissSendUi(source: String, destination: String, via: List<String>, info: String) {
        val frame = Ax25Frame.encodeUi(source, destination, via, info)
        val generation = session
        val written = mutex.withLock {
            writeIf(Kiss.encode(Kiss.CMD_DATA, frame)) { session == generation && ready(LinkMode.Kiss) }
        }
        if (!written || session != generation) return
        _kiss.update { it.copy(txFrames = it.txFrames + 1, heard = (listOf(HeardFrame("$source>$destination" + via.joinToString("") { v -> ",$v" }, info, true)) + it.heard).take(50)) }
    }

    suspend fun kissSetParams(txDelayMs: Int, p: Int, slotMs: Int) {
        val generation = session
        mutex.withLock {
            for (frame in listOf(Kiss.setTxDelayMs(txDelayMs), Kiss.setP(p), Kiss.setSlotTimeMs(slotMs))) {
                if (!writeIf(frame) { session == generation && ready(LinkMode.Kiss) }) return
            }
        }
        if (session != generation) return
        _kiss.update { it.copy(txDelayMs = txDelayMs, p = p, slotMs = slotMs) }
    }

    // Start the write before another thread can revoke admission. The monitor is released at its first suspension.
    private suspend fun <T> runAdmitted(allowed: () -> Boolean, operation: suspend () -> T): T? = coroutineScope {
        val started = synchronized(admission) {
            if (isActive && allowed()) async(start = CoroutineStart.UNDISPATCHED) { operation() } else null
        }
        started?.await()
    }

    private suspend fun writeIf(bytes: ByteArray, allowed: () -> Boolean) =
        runAdmitted(allowed) { transport.write(bytes) } != null

    /**
     * Runs a best-effort refresh, letting a cancellation through. Swallowing it (as `runCatching` does) would let a
     * cancelled call keep going and publish state as if it had finished.
     */
    private suspend fun bestEffort(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The refresh is optional; the connection state and the next refresh show the failure.
        }
    }

    // Plumbing

    private fun onBytes(generation: Long, b: ByteArray) {
        val snapshot = synchronized(admission) {
            if (generation != session) return
            mode to catGeneration
        }
        if (snapshot.first == LinkMode.Cat) {
            catExchange.onBytes(snapshot.second, b)
            return
        }
        if (snapshot.first == LinkMode.Kiss) {
            val (frames, dropped) = synchronized(admission) {
                if (generation != session || !ready(LinkMode.Kiss)) return
                val frames = kissDecoder.feed(b)
                frames to kissDecoder.dropped
            }
            _kiss.update { k ->
                var cur = k.copy(badFrames = dropped)
                for (f in frames) if (f.cmd == Kiss.CMD_DATA) {
                    val ax = Ax25Frame.parse(f.data)
                    cur = cur.copy(rxFrames = cur.rxFrames + 1, heard = (listOf(if (ax != null) HeardFrame(ax.header, ax.info, false) else HeardFrame("(not AX.25, ${f.data.size} bytes)", "", false)) + cur.heard).take(50))
                }
                cur
            }
            return
        }
        val decoded = synchronized(admission) {
            if (generation != session) return
            assembler.feed(b)
        }
        for (f in decoded) {
            if (generation != session) return
            if (f.type == Msg.EVENT) { onEvent(f.payload); continue }
            val a = Answer.of(f) ?: continue
            pending.remove(a.seq)?.complete(a)
        }
    }

    private fun onEvent(p: ByteArray) {
        if (p.isEmpty()) return
        val body = p.copyOfRange(1, p.size)
        try {
            when (p[0].toInt()) {
                Msg.EV_STATE -> _radio.value?.let { _radio.value = RadioState.applyEvent(it, body) }
                Msg.EV_MSG -> {
                    val r = Reader(body)
                    r.u16()
                    val message = MessagesPage.parseOne(r)
                    _messages.update { listOf(message) + it }
                    // Notify only what the screen is not already showing: an inbound
                    // unread message, deduped against the last one we notified about.
                    if (message.inbound && message.state == MessageState.Unread) {
                        val now = clock()
                        val fresh = synchronized(notified) {
                            notified.values.removeAll { now - it >= NOTIFY_DEDUP_MS }
                            notified.put(message.peer to message.text, now) == null
                        }
                        // Not a suspend call, so there is no cancellation to let through here.
                        if (fresh) runCatching { notifier.onInbound(message) }
                    }
                }
                Msg.EV_MSG_STATE -> scope.launch { bestEffort { refreshMessages() } }
            }
        } catch (_: IllegalArgumentException) { /* a short record: ignored, the next refresh fixes it */ }
    }

    private fun checkDigiSession(expectedSession: Long) {
        val c = _connection.value
        if (session != expectedSession || demo || c.demo || c.mode != LinkMode.Link || c.stage != Stage.Ready ||
            transport.state.value.phase != Phase.Connected ||
            c.hello?.let { it.authorised && it.caps and Msg.CAP_DIGI != 0 } != true
        ) throw RadioError("Reconnect to an authorised radio with digipeater settings.")
    }

    suspend fun readDigi(expectedSession: Long): DigiRecord {
        val answer = ask(Msg.READ, DigiRecord.readRequest()) { checkDigiSession(expectedSession) }
        checkDigiSession(expectedSession)
        return DigiRecord.parse(answer.requireOk().data)
    }

    suspend fun applyDigi(expectedSession: Long, expected: Int, desired: Int): DigiRecord {
        val answer = ask(Msg.WRITE, DigiRecord.writeRequest(expected, desired)) { checkDigiSession(expectedSession) }
        checkDigiSession(expectedSession)
        answer.requireOk()
        return readDigi(expectedSession)
    }

    private fun checkSettingsSession(expectedSession: Long) {
        val c = _connection.value
        if (session != expectedSession || demo || c.demo || c.mode != LinkMode.Link || c.stage != Stage.Ready ||
            transport.state.value.phase != Phase.Connected ||
            c.hello?.authorised != true
        ) throw RadioError("Reconnect to an authorised radio to edit its settings.")
    }

    /**
     * Reads a whole settings record (what 1 SETTINGS, 5 APRS or 14 RADIO, index 0),
     * paging READ windows until the radio's total. Nothing here tunes a slot or
     * transmits. Throws [RadioError] when the session moved or the radio refuses.
     */
    suspend fun readSettingRecord(expectedSession: Long, what: Int): ByteArray {
        if (!SettingWhat.isSetting(what)) throw RadioError("The radio holds no settings record $what.")
        val chunks = ArrayList<ByteArray>()
        var total = Int.MAX_VALUE
        var off = 0
        while (off < total) {
            val len = minOf(SETTING_CHUNK, total - off)
            val answer = ask(Msg.READ, Requests.readSetting(what, 0, off, len)) { checkSettingsSession(expectedSession) }
            checkSettingsSession(expectedSession)
            val data = answer.requireOk().data
            if (data.size < 2) throw RadioError("The settings answer was short.")
            val r = Reader(data)
            total = r.u16()
            val win = r.bytes(minOf(len, r.left))
            if (r.left != 0) throw RadioError("The settings answer was longer than asked.")
            if (win.isEmpty()) throw RadioError("The settings answer was empty.")
            chunks += win
            off += win.size
        }
        val out = ByteArray(total)
        var at = 0
        for (c in chunks) {
            if (at + c.size > total) throw RadioError("The settings answer was longer than asked.")
            c.copyInto(out, at)
            at += c.size
        }
        if (at != total) throw RadioError("The settings answer was short.")
        return out
    }

    /**
     * Writes a whole settings record (what 1 SETTINGS, 5 APRS or 14 RADIO, index 0)
     * in WRITE chunks, then reads it back: null when the read-back matches, else why
     * not. Only the three settings records go through here, never transmit paths.
     */
    suspend fun writeSettingRecord(expectedSession: Long, what: Int, record: ByteArray, region: Int? = null): String? {
        if (!SettingWhat.isSetting(what)) return "The radio holds no settings record $what."
        if (record.isEmpty()) return "There is nothing to write."
        if (record.size > SETTING_MAX_RECORD) return "A settings record holds at most $SETTING_MAX_RECORD bytes, which is the radio's own limit."
        return try {
            var off = 0
            while (off < record.size) {
                val end = minOf(off + SETTING_CHUNK, record.size)
                val a = ask(Msg.WRITE, Requests.writeSetting(what, 0, off, record.size, record.copyOfRange(off, end))) { checkSettingsSession(expectedSession) }
                checkSettingsSession(expectedSession)
                if (!a.ok) return a.reason()
                off = end
            }
            val back = readSettingRecord(expectedSession, what)
            if (!SettingsKeep.matches(what, record, back, region)) "The radio's settings read back does not match what was written. Check them on the radio." else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { describe(e) }
    }

    private val nearbyApply = Mutex()

    fun nearbyConnectionCurrent(bank: NearbyBank): Boolean =
        bank.owner === this && nearbyConnectionCurrent(bank.generation, bank.deviceId)

    private fun nearbyConnectionCurrent(generation: Long, deviceId: String): Boolean {
        val c = _connection.value
        val r = _radio.value
        return linkConnected(generation) && c.mode == LinkMode.Link && c.stage == Stage.Ready &&
            c.hello?.authorised == true && c.device?.id == deviceId && transport.state.value.connected?.id == deviceId &&
            r != null && !r.keysLocked && !r.transmitting
    }

    private fun checkNearby(generation: Long, deviceId: String, stillCurrent: () -> Boolean) {
        if (!nearbyConnectionCurrent(generation, deviceId) || !stillCurrent()) {
            throw RadioError("Nearby preview expired or the radio connection, lock or transmit state changed.")
        }
    }

    private suspend fun nearbyAsk(
        bank: NearbyBank,
        payload: ByteArray,
        stillCurrent: () -> Boolean,
    ): Answer = ask(NearbyWire.MESSAGE, payload, bank.generation) {
        checkNearby(bank.generation, bank.deviceId, stillCurrent)
        if (!bank.capability.canApply) throw RadioError("Nearby writes are unavailable on this radio.")
    }.also {
        checkNearby(bank.generation, bank.deviceId, stillCurrent)
        if (it.type != NearbyWire.MESSAGE) throw RadioError("Unexpected Nearby response.")
    }

    private suspend fun nearbySnapshot(bank: NearbyBank, index: Int, stillCurrent: () -> Boolean): NearbyWire.Snapshot {
        val payload = NearbyWire.read(bank.capability, index)
        repeat(10) {
            val answer = nearbyAsk(bank, payload, stillCurrent)
            if (answer.status != Status.Busy) return NearbyWire.parseSnapshot(answer.requireOk().data)
            delay(80)
        }
        throw RadioError("The Nearby store is still busy.")
    }

    /** Read-only negotiation and exact durable baseline for this Link connection. */
    suspend fun readNearbyBank(stillCurrent: () -> Boolean): NearbyBank {
        val generation = session
        val deviceId = _connection.value.device?.id ?: throw RadioError("Connect to the radio first.")
        val answer = ask(NearbyWire.MESSAGE, byteArrayOf(NearbyWire.INFO.toByte()), generation) {
            checkNearby(generation, deviceId, stillCurrent)
        }
        checkNearby(generation, deviceId, stillCurrent)
        if (answer.type != NearbyWire.MESSAGE || !answer.ok) throw RadioError("Nearby updates are unavailable on this radio.")
        val capability = NearbyWire.parseCapability(answer.data)
        if (!capability.canApply) throw RadioError("Nearby updates are unavailable for this radio region or build.")
        val bank = NearbyBank(this, generation, deviceId, capability, emptyMap())
        return NearbyBank(this, generation, deviceId, capability,
            capability.indices.associateWith { nearbySnapshot(bank, it, stillCurrent) })
    }

    /** Send each intended record at most once and require a matching durable READ before the next. */
    suspend fun applyNearbyPreview(
        bank: NearbyBank,
        replacements: Map<Int, NearbyWire.Tuning>,
        stillCurrent: () -> Boolean,
    ): NearbyWriteReport {
        if (!nearbyApply.tryLock()) return NearbyWriteReport(reason = "A Nearby update is already in progress.")
        val unchecked = bank.capability.indices.toMutableList()
        val verified = mutableListOf<Int>()
        var pending: Int? = null
        try {
            if (!nearbyConnectionCurrent(bank) || !bank.capability.canApply || bank.consumed ||
                replacements.keys.any { it !in bank.snapshots }
            ) throw RadioError("This Nearby preview is spent or no longer belongs to the connected radio.")
            bank.consumed = true
            val current = readNearbyBank(stillCurrent)
            if (current.generation != bank.generation || current.deviceId != bank.deviceId ||
                current.capability != bank.capability ||
                bank.snapshots.any { (index, old) -> !old.matches(current.snapshots.getValue(index)) }
            ) throw RadioError("The Nearby bank changed. Prepare a fresh preview.")
            val expected = current.snapshots.toMutableMap()
            for ((index, desired) in replacements) {
                val old = expected.getValue(index)
                if (old.tuning == desired) continue
                if (verified.isNotEmpty()) {
                    for ((slot, snapshot) in expected) {
                        if (!snapshot.matches(nearbySnapshot(current, slot, stillCurrent))) {
                            throw RadioError("The Nearby bank changed. Prepare a fresh preview.")
                        }
                    }
                }
                unchecked.remove(index)
                pending = index
                nearbyAsk(current, NearbyWire.apply(current.capability, index, old, desired), stillCurrent).requireOk()
                val durable = nearbySnapshot(current, index, stillCurrent)
                if (durable.tuning != desired) throw RadioError("Channel ${index + 1} did not match durable readback.")
                expected[index] = durable
                pending = null
                verified += index
            }
            return NearbyWriteReport(verified, unchecked)
        } catch (e: NoAnswer) {
            return NearbyWriteReport(verified, unchecked, listOfNotNull(pending), "The radio did not answer. Prepare a fresh preview before retrying.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return NearbyWriteReport(verified, unchecked, listOfNotNull(pending), describe(e))
        } finally {
            nearbyApply.unlock()
        }
    }

    open class RadioError(msg: String) : Exception(msg)

    /** The request may have gone out, and no usable answer came: the radio was silent, or the connection ended meanwhile. */
    class NoAnswer(msg: String) : RadioError(msg)

    private fun Answer.requireOk(): Answer {
        if (ok) return this
        throw RadioError(if (status == Status.NotAuthorised) "The radio wants its PIN first." else "The radio refused: ${reason()}")
    }

    private fun linkConnected(generation: Long) =
        generation == session && mode == LinkMode.Link && transport.state.value.phase == Phase.Connected

    private suspend fun ask(
        type: Int,
        payload: ByteArray = ByteArray(0),
        generation: Long = session,
        beforeSend: () -> Unit = {},
    ): Answer = mutex.withLock { exchange(type, payload, generation, beforeSend) }

    // One request and its answer; the caller holds [mutex].
    private suspend fun exchange(
        type: Int,
        payload: ByteArray,
        generation: Long,
        beforeSend: () -> Unit = {},
    ): Answer {
        val s = (++seq) and 0xFF
        val d = CompletableDeferred<Answer>()
        pending[s] = d
        try {
            val written = writeIf(LinkCodec.build(type, s, payload)) {
                beforeSend()
                linkConnected(generation)
            }
            if (!written) throw RadioError("Link mode is not connected.")
            val answer = withTimeout(requestTimeoutMs) { d.await() }
            if (generation != session) throw NoAnswer("The radio connection changed.")
            return answer
        } catch (e: CancellationException) {
            // The timeout's, or the waiting answer's when the connection was reset. Neither means that the caller was
            // cancelled, and every caller passes a CancellationException on, so it must not get out of here as one.
            currentCoroutineContext().ensureActive()
            throw NoAnswer(
                if (e is TimeoutCancellationException) "The radio did not answer. Is it on, in range, and is KISS mode off on it (menu 0 5 8)?"
                else "The radio connection changed.",
            )
        } finally { pending.remove(s) }
    }
}

/** The last keypad code (ferrite-core `link::key::LAST_CODE`); PTT and the codes above it are never sent. */
private const val KEY_LAST_CODE = 21
internal const val KEY_KNOB = 0x81
private const val KNOB_MAX = 20
/** Remote PTT keepalive cadence (LINK-20): the radio releases 2 s after the last one. */
private const val PTT_KEEPALIVE_MS = 500L
/** The longest hold when the radio's settings record is unavailable: the default transmit timeout. */
private const val PTT_DEFAULT_MAX_HOLD_MS = 120_000L
/** MORE continuations Live View reads after the first UI answer, before it calls the text partial. */
private const val SCREEN_MORE_MAX = 8

/** What a receive-only channel write did: every channel number it stored, and why it stopped. */
sealed interface AirbandWrite {
    /** [attempted]: the channel numbers (0-based indexes) the radio stored before it stopped. */
    val attempted: List<Int>
    val stored: Int get() = attempted.size

    /** Every record went in. */
    data class Written(override val attempted: List<Int>) : AirbandWrite

    /** Nothing was written. */
    data class Refused(val reason: String, override val attempted: List<Int> = emptyList()) : AirbandWrite
}

/** Satellite sync: how often and how long to ask again while the radio's store is busy (60 x 50 ms, 3 s, as tools/ferrite_link.py). */
private const val SAT_POLL_MS = 50L
private const val SAT_BUSY_TRIES = 60
/** A settings READ asks for this many bytes and a settings WRITE sends this many; both fit one frame. */
private const val SETTING_CHUNK = 128
/** A settings record is a few hundred bytes; this cap rejects a mistaken caller before it talks. */
/**
 * The longest settings record a WRITE assembles: `RECORD_MAX` in
 * crates/ferrite-app/src/link.rs, where `write()` refuses a total above it. The
 * app refuses a bigger record before any WRITE so the radio's own BadArg is
 * never the first answer.
 */
const val SETTING_MAX_RECORD = 512

/** The digipeater bits the APRS record shows (`DIGI_LEGACY`, crates/ferrite-app/src/aprs.rs); the rest are in its own record. */
private const val DIGI_IN_APRS_RECORD = 0x73

/** "a, b and c"; of a long list, the first ten and how many more. */
private fun listed(parts: List<String>): String {
    val shown = if (parts.size > 11) parts.take(10) + "${parts.size - 10} more" else parts
    return if (shown.size < 2) shown.joinToString() else shown.dropLast(1).joinToString() + " and " + shown.last()
}

/** What a restore that stopped did and did not write, in one or two sentences. */
internal fun restoreOutcome(
    records: List<String>, wrote: List<String>, channels: Int, channelsDone: Int, clears: Int, cleared: Int, sending: String?,
    refused: List<String> = emptyList(),
): String {
    fun n(count: Int, what: String) = "$count $what${if (count == 1) "" else "s"}"
    val done = wrote.map { "the $it record" } + listOfNotNull(
        "$channelsDone of ${n(channels, "channel")}".takeIf { channelsDone > 0 },
        "the clearing of $cleared of ${n(clears, "channel")} added since".takeIf { cleared > 0 },
    )
    val tried = channelsDone + refused.size
    val oneSent = if (sending?.startsWith("channel") == true) 1 else 0
    val channelsLeft = channels - tried - (if (tried < channels) oneSent else 0)
    val clearsLeft = clears - cleared - (if (tried == channels) oneSent else 0)
    val left = records.filter { it !in wrote && "the $it record" != sending }.map { "the $it record" } + listOfNotNull(
        (if (tried == 0 && oneSent == 0) "the channels" else n(channelsLeft, "channel")).takeIf { channelsLeft > 0 },
        "the clearing of ${n(clearsLeft, "channel")} added since".takeIf { clearsLeft > 0 },
    )
    return buildString {
        append(if (done.isEmpty() && sending == null) " Nothing was written." else if (done.isEmpty()) "" else " Written: ${listed(done)}.")
        if (refused.isNotEmpty()) append(" Refused by the radio: channel${if (refused.size == 1) "" else "s"} ${listed(refused)}.")
        if (left.isNotEmpty()) append(" Not written: ${listed(left)}.")
        if (sending != null) append(" Not sure: $sending.")
    }
}
