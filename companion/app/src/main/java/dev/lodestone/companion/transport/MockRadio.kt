// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.transport

import dev.lodestone.companion.protocol.*

enum class LinkMode { Link, Kiss, Cat }

/**
 * A simulated radio that speaks the real wire protocols (link frames, or KISS), so the app's own protocol code
 * runs unchanged against it. It models the radio's three slots, its APRS messages and a KISS TNC. Never talks
 * to hardware.
 */
class MockRadio(
    mode: LinkMode = LinkMode.Link,
    /** The radio's PIN lock (Bluetooth sessions must AUTH); null for none. */
    val pin: String? = null,
    var state: RadioState = demoState(),
    val messages: MutableList<AprsMessage> = demoMessages().toMutableList(),
    val callsign: String = "N0CALL-7",
    /** The channels the mock radio holds, by number: the demo ones, plus whatever the app writes. */
    val channelStore: LinkedHashMap<Int, Channel> = LinkedHashMap(),
    val stations: List<Station> = demoStations(),
    private val digiCap: Boolean = false,
    private val nearbyWritable: Boolean? = null,
    val waypoints: MutableList<GpsWaypoint> = demoWaypoints().toMutableList(),
    /** The unique ID INFO answers (LINK-35.1, 24 hex digits); null answers zeros, as a radio that has not read it. */
    var uid: String? = "4d4f434b5241444f00000001",
) {
    init { demoChannels().forEach { channelStore[it.number] = it } }

    /** The channels the mock holds now, as `READ_MANY` lists them. */
    val channels: List<Channel> get() = channelStore.values.toList()
    /** Every `MSG_SEND` of ours the app made, in order: the station and the text it asked to send. */
    val sentMessages = ArrayList<Pair<String, String>>()
    /** The number the last `MSG_SEND` answered with (HF-19.2), as the radio's APRS task assigns it. */
    private var msgId = 1
    /** Every `WRITE_MANY` of `what::CHANNEL` the app sent, in order: (index, length, the record). */
    val channelWrites = ArrayList<Triple<Int, Int, ByteArray>>()
    /** Settings records the mock holds by `what` (1 SETTINGS, 5 APRS, 14 RADIO), served on READ/WRITE, as long as the
     *  firmware's. The APRS record (LINK-43) starts at the radio's defaults; auto reply at [AutoReply.REPLY_AT]. */
    val settingsStore: LinkedHashMap<Int, ByteArray> = linkedMapOf(
        // The record the setup wizard reads and writes: the callsign, then the region.
        SettingsWizard.WHAT_SETTINGS to ByteArray(SettingsKeep.SETTINGS_LEN).also {
            "N0CALL".toByteArray(Charsets.US_ASCII).copyInto(it)
            it[SettingsWizard.REGION_OFFSET] = 1
        },
        Msg.WHAT_APRS to Requests.aprsRecordDefaults(),
        // Watch A, Battery Save 1, a 3D fix: the position and its age are the radio's own, new on every read.
        SettingWhat.RADIO to RadioSettings(watch = 1, batterySave = 1, fix = 3, sound = 0, lat = 390_000_000, lon = -980_000_000, ageSecs = 0).encode(),
    )
    /** The age of the fix in record 14, one second more on every read: the live position is never the one saved. */
    private var fixAge = 0
    /** When set, a WRITE of this settings record is answered Refused, as a firmware with a newer check would. */
    var refuseSettingsWrite: Int? = null
    /** How many zones the radio holds: a channel of another zone is refused (link.rs `apply`). */
    var zones = ChannelRecord.NO_ZONE
    /** When true, settings WRITEs store one flipped bit, so the read-back mismatches (tests). */
    var corruptSettingsWrites: Boolean = false
    /** When set, settings READs answer this total with the stored bytes: a malformed radio (tests). */
    var lieSettingsTotal: Int? = null
    /** Every `USED` the app sent, in order: the first index asked for. */
    val usedAsks = ArrayList<Int>()
    /** Applied writes of the SETTINGS record (what 1). */
    var settingsWrites = 0
        private set
    /** The record being assembled from WRITE parts: which (what, total), the bytes so far, and where the next part goes. */
    private var settingsKey: Pair<Int, Int>? = null
    private var settingsParts = ByteArray(0)

    private var assembler = FrameAssembler()
    private var kissDecoder = KissDecoder()
    @Volatile var mode: LinkMode = mode
        set(value) {
            field = value
            resetParsers()
        }

    internal fun resetParsers() {
        assembler = FrameAssembler()
        kissDecoder = KissDecoder()
        catRequestSize = 0
    }
    private var authed = pin == null
    private var digiBits = 0

    /** The mock's digipeater record (what::APRS index 1): version 1, the bits, armed, inhibited. */
    private fun digiRecord(): ByteArray = byteArrayOf(1, digiBits.toByte(), 0, 0)

    /** The mock's quick messages (LINK-54), factory text until the app writes one. */
    private val quickStore = LinkedHashMap<Int, QuickMessage>()

    /** The mock's contact book (LINK-55), in callsign order like the radio. */
    private val contactStore2 = LinkedHashMap<Int, RadioContact>()
    private var contactSeq = 0
    private var subMask = 0
    private var eventSeq = 0

    var kissRxFrames = 0; private set
    var kissTxFrames = 0; private set
    var kissTxDelayMs = 300; private set
    var kissP = 63; private set
    var kissSlotMs = 100; private set
    val kissSent = ArrayList<ByteArray>()
    private val catLog = ArrayDeque<ByteArray>()
    val catFrames: List<ByteArray> get() = synchronized(catLog) { catLog.toList() }
    @Volatile var catActiveSlot: Int? = 0
    @Volatile var catModeA = 0x08
    @Volatile var catModeB = 0x08
    @Volatile var catStrength = 0x09
    @Volatile var catTxStatus = 0xFF
    @Volatile var catNackNext = false
    @Volatile var catReply: ((ByteArray) -> List<ByteArray>)? = null
    private val catFrequencies = longArrayOf(145_500_000, 146_520_000)
    private val catRequest = ByteArray(5)
    private var catRequestSize = 0

    var nearbyRegion = NearbyWire.US
    var nearbyLayout = 1L
    var nearbyBusyReadsAfterApply = 0
    var nearbyRefuseIndex: Int? = null
    var nearbyCorruptReadback = false
    val nearbyApplies = ArrayList<Int>()
    private val nearbyStore = mutableMapOf<Int, NearbyWire.Tuning>()
    private var nearbyBusyReads = 0

    private fun nearbyAnswer(f: Frame): ByteArray {
        val writable = nearbyWritable ?: return answer(f, Status.NotFound)
        return try {
            val reader = Reader(f.payload)
            val operation = reader.u8()
            val cap = NearbyWire.Capability(writable, nearbyRegion, nearbyLayout, (3995..3999).toList())
            if (operation == NearbyWire.INFO) {
                require(reader.left == 0)
                return answer(f, Status.Ok, cap.encode())
            }
            if (reader.u32() != cap.layout) return answer(f, Status.Invalid)
            val index = reader.u16()
            if (index !in cap.indices) return answer(f, Status.Invalid)
            val record = nearbyStore[index]
            val token = ByteArray(NearbyWire.TOKEN_BYTES) { 0xff.toByte() }.also {
                record?.encode()?.copyInto(it)
            }
            when (operation) {
                NearbyWire.READ -> {
                    require(reader.left == 0)
                    if (nearbyBusyReads > 0) {
                        nearbyBusyReads--
                        return answer(f, Status.Busy)
                    }
                    val readback = if (nearbyCorruptReadback && nearbyApplies.lastOrNull() == index) null else record
                    val result = Writer().bytes(token).u8(if (readback == null) 0 else 1)
                    readback?.let { result.bytes(it.encode()) }
                    answer(f, Status.Ok, result.toBytes())
                }
                NearbyWire.APPLY -> {
                    nearbyApplies += index
                    if (!cap.canApply || state.transmitting || state.keysLocked || index == nearbyRefuseIndex) {
                        return answer(f, Status.Refused)
                    }
                    if (!reader.bytes(NearbyWire.TOKEN_BYTES).contentEquals(token)) return answer(f, Status.Invalid)
                    val tuning = NearbyWire.parseTuning(reader)
                    require(reader.left == 0)
                    nearbyStore[index] = tuning
                    nearbyBusyReads = nearbyBusyReadsAfterApply
                    answer(f, Status.Ok)
                }
                else -> answer(f, Status.BadArg)
            }
        } catch (_: IllegalArgumentException) {
            answer(f, Status.Invalid)
        }
    }

    var baud = 9600; private set
    var beacons = 0; private set
    var rad950OffsetMs = 0
    var rad950LockQuality = 1
    var rad950PhaseErrMs = 0
    val rad950Attempts = ArrayList<Rad950Attempt>()
    var rad950TotalAttempts = 0L
    val requests = ArrayList<Int>()
    /** Every KEY payload received, in order. */
    val keys = ArrayList<ByteArray>()
    /** When set, KEY answers Refused (the radio's Remote keys setting is Off). */
    @Volatile var refuseKeys = false
    var remoteKeys = false
    /** Phone PTT (0 9 2 6): the INFO bit and the KEY PTT gate. */
    var phonePtt = false
    /** Whether the mock's remote PTT is keyed, so a late ALIVE is refused. */
    var pttKeyed = false
    var nowMs = 0L
    var longReleaseAtMs = 0L; private set
    val keyWrites get() = keys.size
    var keyAnswer: Status? = null
    var keyAnswerText = ByteArray(0)
    /** When set, UI answers the first page and MORE the rest, the way a long screen dump is split. */
    var screenPages: List<String>? = null
    private var screenPage = 0
    val logScript = ArrayDeque<ByteArray>()
    val logSeen = ArrayList<Pair<Long, Int>>()
    var holdLog = false
    /** The satellite places (`what::SAT`, 0-31) and `what::SAT_INFO`, kept as the radio's store keeps them. */
    val sats = arrayOfNulls<ByteArray>(Msg.SATS_MAX)
    var satInfo: ByteArray? = null
    /** Every satellite write the app made, in order: (what, index, length). */
    val satWrites = ArrayList<Triple<Int, Int, Int>>()
    var sessions = 0; private set
    /**
     * How the radio's store lags (crates/ferrite-store/src/sats.rs, lists.rs SAT arm): each satellite write is
     * answered Busy this many times before it is taken, and a clear takes effect only after this many reads of the
     * list (the store task runs it later). An identical record while a clear is pending answers Ok without writing,
     * as the radio's `sat_rec(k) == Some(s)` check does, and the clear then deletes it.
     */
    var satBusyAnswers = 0
    var satClearLagReads = 0
    var satBusyCount = 0; private set
    private var clearPending = -1
    private var busyLeft = -1
    var refuseLog = false
    private val heldLog = ArrayList<ByteArray>()

    fun releaseLog(): List<ByteArray> {
        val out = heldLog.toList()
        heldLog.clear()
        return out
    }

    /** Bytes in from the app; the bytes the radio answers with (frames or none), in order. */
    fun receive(bytes: ByteArray): List<ByteArray> = when (mode) {
        LinkMode.Link -> assembler.feed(bytes).flatMap { handle(it) }
        LinkMode.Kiss -> { kissDecoder.feed(bytes).forEach { handleKiss(it) }; emptyList() }
        LinkMode.Cat -> buildList {
            for (b in bytes) {
                catRequest[catRequestSize++] = b
                if (catRequestSize == catRequest.size) {
                    catRequestSize = 0
                    val frame = catRequest.copyOf()
                    synchronized(catLog) {
                        if (catLog.size == 256) catLog.removeFirst()
                        catLog.addLast(frame)
                    }
                    val custom = catReply
                    if (custom != null) addAll(custom(frame)) else handleCat(frame)?.let { add(it) }
                }
            }
        }
    }

    private fun handleCat(frame: ByteArray): ByteArray? {
        val slot = catActiveSlot
        val mode = if (slot == 0) catModeA else catModeB
        val ack = byteArrayOf(0)
        val nack = byteArrayOf(0xF0.toByte())
        return when (val opcode = CatFrames.requestOpcode(frame)) {
            CatFrames.Opcode.ReadFreqMode ->
                if (slot == null || CatFrames.modeFromWire(mode) == null) null
                else CatFrames.encodeFrequency(catFrequencies[slot]) + mode.toByte()
            CatFrames.Opcode.VfoQuery -> slot?.let { byteArrayOf(it.toByte(), 0) }
            CatFrames.Opcode.RxStatus -> byteArrayOf(catStrength.toByte())
            CatFrames.Opcode.TxStatus -> byteArrayOf(catTxStatus.toByte())
            CatFrames.Opcode.SetFreq, CatFrames.Opcode.SetMode, CatFrames.Opcode.ToggleVfo -> {
                if (catNackNext) {
                    catNackNext = false
                    return nack
                }
                if (slot == null) return nack
                when (opcode) {
                    CatFrames.Opcode.SetFreq -> {
                        val hz = CatFrames.decodeFrequency(frame) ?: return nack
                        if (CatFrames.modeFromWire(mode) == null || !CatFrames.isScannable(hz)) return nack
                        catFrequencies[slot] = hz
                    }
                    CatFrames.Opcode.SetMode -> {
                        val requested = frame[0].toInt() and 0xFF
                        if (CatFrames.modeFromWire(requested) == null || !CatFrames.isScannable(catFrequencies[slot])) return nack
                        if (slot == 0) catModeA = requested else catModeB = requested
                    }
                    CatFrames.Opcode.ToggleVfo -> catActiveSlot = 1 - slot
                    else -> error("Unexpected CAT setter")
                }
                ack
            }
            null -> nack
        }
    }

    private fun answer(f: Frame, status: Status, data: ByteArray = ByteArray(0)): ByteArray =
        LinkCodec.build(f.type or LinkCodec.ANSWER, f.seq, byteArrayOf(status.code.toByte()) + data)

    private fun handle(f: Frame): List<ByteArray> {
        requests.add(f.type)
        if (f.type != Msg.HELLO && f.type != Msg.AUTH && !authed) return listOf(answer(f, Status.NotAuthorised))
        val p = f.payload
        return when (f.type) {
            Msg.HELLO -> {
                val w = Writer().u8(LinkCodec.PROTOCOL).u8(LinkCodec.MAX_PAYLOAD).u8(if (authed) 1 else 0)
                    .text("Lodestone 0.1.0 (mock)").u8(1 or 0x40).u8(4 or if (digiCap) Msg.CAP_DIGI else 0).u16(0).u32(0)
                listOf(answer(f, Status.Ok, w.toBytes()))
            }
            NearbyWire.MESSAGE -> listOf(nearbyAnswer(f))
            Msg.READ -> {
                if (digiCap && p.contentEquals(DigiRecord.readRequest())) {
                    listOf(answer(f, Status.Ok, Writer().u16(4).u8(1).u8(digiBits).u8(0).u8(0).toBytes()))
                } else {
                    val data = settingsRead(p)
                    if (data != null) listOf(answer(f, Status.Ok, data)) else listOf(answer(f, Status.BadArg))
                }
            }
            Msg.WRITE -> {
                // The digipeater's compare-and-set WRITE (what::APRS index 1, the 10-byte form).
                if (digiCap && p.size == 10 && p[0].toInt() and 0xFF == Msg.WHAT_APRS && Reader(p, 1).u16() == 1) {
                    val desired = p.last().toInt() and 0xFF
                    if (!p.contentEquals(DigiRecord.writeRequest(digiBits, desired))) listOf(answer(f, Status.Invalid))
                    else { digiBits = desired; listOf(answer(f, Status.Ok)) }
                } else settingsWrite(p).let { (status, why) -> listOf(answer(f, status, why.toByteArray(Charsets.US_ASCII))) }
            }
            Msg.AUTH -> if (pin == null || String(p, Charsets.US_ASCII) == pin) { authed = true; listOf(answer(f, Status.Ok)) } else listOf(answer(f, Status.Refused))
            Msg.INFO -> listOf(answer(f, Status.Ok, Writer().text("Lodestone 0.1.0 (mock)").u16(120).u16(4).u8(2).u16(300).u8(1).text(callsign).u8(1 or 0x40).bytes(uid?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() ?: ByteArray(Info.UID_LEN)).u8(0).u8(0).u8((if (remoteKeys) Info.FLAG_REMOTE_KEYS else 0) or (if (remoteKeys && phonePtt) Info.FLAG_PHONE_PTT else 0)).toBytes()))
            Msg.STATE -> listOf(answer(f, Status.Ok, encodeState(state)))
            Msg.SUBSCRIBE -> { subMask = p.firstOrNull()?.toInt() ?: 0; listOf(answer(f, Status.Ok, Writer().u8(subMask).u8(1).u16(0).toBytes())) }
            Msg.MSGS -> {
                val from = Reader(p).u16().coerceAtMost(messages.size)
                val w = Writer().u16(messages.size)
                for (m in messages.drop(from).take(6)) writeMessage(w, m)
                listOf(answer(f, Status.Ok, w.toBytes()))
            }
            Msg.MSG_SEND -> {
                val r = Reader(p); val to = r.text(); val text = r.text()
                if (to.isBlank() || text.isBlank()) listOf(answer(f, Status.BadArg))
                else {
                    sentMessages += to to text
                    val m = AprsMessage(false, MessageState.Pending, 1, 0, to, text)
                    messages.add(0, m)
                    // The firmware's own cycle (crates/ferrite-app/src/aprs_live.rs): 1..99, then back to 1.
                    val id = msgId
                    msgId = if (msgId >= 99) 1 else msgId + 1
                    listOf(answer(f, Status.Ok, byteArrayOf(1, id.toByte())))
                }
            }
            Msg.MSG_STOP -> {
                // LINK-49, APRS-13.1: the newest of ours to that station with that text still being tried stops,
                // kept as cancelled, exactly as the firmware's Stop sending does.
                val r = Reader(p); val to = r.text(); val text = r.text()
                val i = messages.indexOfFirst {
                    !it.inbound && (it.state == MessageState.Pending || it.state == MessageState.Retrying) &&
                        it.peer.equals(to, ignoreCase = true) && it.text == text
                }
                when {
                    i < 0 -> listOf(answer(f, Status.Invalid, "not being sent".toByteArray(Charsets.US_ASCII)))
                    else -> {
                        messages[i] = messages[i].copy(state = MessageState.Cancelled)
                        listOf(answer(f, Status.Ok))
                    }
                }
            }
            Msg.MSG_DELETE -> {
                val r = Reader(p); val inbound = r.u8() != 0; val peer = r.text(); val text = r.text()
                val i = messages.indexOfFirst { it.inbound == inbound && it.peer == peer && it.text == text }
                if (i < 0) listOf(answer(f, Status.NotFound)) else { messages.removeAt(i); listOf(answer(f, Status.Ok)) }
            }
            Msg.TUNE -> {
                val r = Reader(p); val slot = r.u8(); val op = r.u8()
                val channel = if (slot <= 2 && op == 1) channelStore[r.u16()] else null
                if (slot > 2) listOf(answer(f, Status.BadArg))
                else if (op == 1 && channel == null) listOf(answer(f, Status.Invalid, "no channel by that number".toByteArray(Charsets.US_ASCII)))
                else {
                    val s = state.slots[slot]
                    if (channel != null) {
                        updateSlot(slot, s.copy(flags = s.flags or 1, channel = channel.number, zone = channel.zone, freq10Hz = channel.freq10Hz, mode = CHANNEL_MODE, name = channel.name))
                    } else if (op == 2) {
                        val ch = (s.channel + r.u8().toByte().toInt()).coerceIn(0, 119)
                        updateSlot(slot, s.copy(channel = ch, name = "CH ${ch + 1}"))
                    }
                    listOf(answer(f, Status.Ok))
                }
            }
            Msg.SLOT -> {
                val r = Reader(p); val slot = r.u8()
                if (slot > 2) listOf(answer(f, Status.BadArg))
                else {
                    val mask = if (r.left > 0) r.u8() else 0
                    var s = state.slots[slot]
                    if (mask and 1 != 0) s = s.copy(freq10Hz = r.u32(), channel = 0xFFFF, name = "")
                    if (mask and 2 != 0) s = s.copy(mode = r.u8())
                    if (mask and 4 != 0) s = s.copy(power = r.u8())
                    updateSlot(slot, s)
                    if (mask and 64 != 0) state = state.copy(activeSlot = slot)
                    listOf(answer(f, Status.Ok))
                }
            }
            Msg.BEGIN -> { sessions++; listOf(answer(f, Status.Ok)) }
            Msg.END -> listOf(answer(f, Status.Ok))
            Msg.WRITE_MANY -> handleWriteMany(f, p)
            Msg.READ_MANY -> {
                val r = Reader(p); val what = r.u8(); val first = r.u16(); val count = r.u16()
                if (what == Msg.WHAT_SAT || what == Msg.WHAT_SAT_INFO) listOf(answer(f, Status.Ok, readSats(what, first, count)))
                else if (what == GpsWaypoint.WHAT) listOf(answer(f, Status.Ok, readWaypoints(first, count)))
                else if (what == What.QUICK || what == What.CONTACT) listOf(answer(f, Status.Ok, readList(what, first, count)))
                else if (what != Channel.WHAT) listOf(answer(f, Status.NotFound))
                else {
                    // Scans `count` indexes from `first` and includes the ones held while they fit a frame, the answer
                    // the radio gives: the next index to ask from (u16), then each record as index (u16), length (u8), bytes.
                    val end = minOf(first.toLong() + count.toLong(), ChannelRecord.MAX_CHANNELS.toLong()).toInt()
                    val recs = Writer()
                    var i = first
                    while (i < end) {
                        val c = channelStore[i]
                        if (c != null) {
                            // A whole 41-byte record like the radio answers: the number, zone, frequency and
                            // name the mock holds, then default slot fields (the snapshot treats them opaquely).
                            val rec = Writer().u16(c.number).u16(c.zone).u32(c.freq10Hz).bytes(c.name.toByteArray(Charsets.US_ASCII).copyOf(16))
                                .u8(CHANNEL_MODE).u8(0).u16(0).u16(0).u32(0).u8(1).u8(11).u8(4).u8(0).u8(0).u8(0).u8(0).toBytes()
                            if (2 + recs.toBytes().size + 3 + rec.size > LinkCodec.MAX_PAYLOAD) break
                            recs.u16(i).u8(rec.size).bytes(rec)
                        }
                        i++
                    }
                    val next = if (i > first) i else first + 1
                    listOf(answer(f, Status.Ok, Writer().u16(next).bytes(recs.toBytes()).toBytes()))
                }
            }
            Msg.USED -> {
                val r = Reader(p); val what = r.u8(); val first = if (r.left >= 2) r.u16() else 0
                if (what != Channel.WHAT) listOf(answer(f, Status.NotFound))
                else {
                    usedAsks.add(first)
                    val n = ChannelRecord.MAX_CHANNELS
                    val end = minOf(first.toLong() + (LinkCodec.MAX_PAYLOAD - 5) * 8, n.toLong()).toInt()
                    val bits = ByteArray((end - first + 7) / 8)
                    for (k in first until end) if (channelStore.containsKey(k)) bits[(k - first) / 8] = (bits[(k - first) / 8].toInt() or (1 shl ((k - first) % 8))).toByte()
                    listOf(answer(f, Status.Ok, Writer().u16(n).u16(first).bytes(bits).toBytes()))
                }
            }
            Msg.HEARD -> {
                val from = (p.firstOrNull()?.toInt() ?: 0).coerceAtMost(stations.size)
                val w = Writer().u8(stations.size)
                for (st in stations.drop(from).take(4)) Station.write(w, st)
                listOf(answer(f, Status.Ok, w.toBytes()))
            }
            Msg.UI -> {
                screenPage = 0
                listOf(answer(f, Status.Ok, screenPageBytes()))
            }
            Msg.MORE -> { screenPage++; listOf(answer(f, Status.Ok, screenPageBytes())) }
            Msg.KEY -> {
                keys.add(p)
                val forced = keyAnswer
                val text = keyAnswerText
                keyAnswer = null
                keyAnswerText = ByteArray(0)
                listOf(when {
                    forced != null -> answer(f, forced, if (forced == Status.Invalid) text else ByteArray(0))
                    refuseKeys || !remoteKeys -> answer(f, Status.Refused)
                    (p.firstOrNull()?.toInt() ?: -1) and 0xFF == Msg.KEY_PTT -> {
                        if (!phonePtt) answer(f, Status.Refused)
                        else when (p.getOrNull(1)?.toInt()) {
                            Msg.PTT_ON -> { pttKeyed = true; answer(f, Status.Ok, byteArrayOf(p.getOrElse(2) { 0 })) }
                            Msg.PTT_ALIVE -> if (pttKeyed) answer(f, Status.Ok) else answer(f, Status.Invalid, "not keyed".toByteArray(Charsets.US_ASCII))
                            Msg.PTT_OFF -> { pttKeyed = false; answer(f, Status.Ok) }
                            else -> answer(f, Status.BadArg)
                        }
                    }
                    nowMs < longReleaseAtMs -> answer(f, Status.Busy)
                    else -> {
                        if (p.size == 2 && (p[0].toInt() and 0xff) in 0..21 && p[1].toInt() == 3) {
                            longReleaseAtMs = nowMs + 750
                        }
                        answer(f, Status.Ok)
                    }
                })
            }
            Msg.BEACON -> { beacons++; listOf(answer(f, Status.Ok)) }
            Msg.BAUD -> { val r = Reader(p).u32(); if (r == 115_200L) { baud = 115_200; listOf(answer(f, Status.Ok)) } else listOf(answer(f, Status.BadArg)) }
            Msg.RAD950_CAL -> handleRad950Cal(f, p)
            Msg.LOG_READ -> handleLogRead(f, p)
            else -> listOf(answer(f, Status.UnknownType))
        }
    }

    /** READ_MANY of satellites: the next index to ask from, then each held record (index, length, bytes) that fits a frame. */
    private fun readSats(what: Int, first: Int, count: Int): ByteArray {
        if (what == Msg.WHAT_SAT_INFO) {
            val w = Writer().u16(1)
            satInfo?.let { if (first == 0) w.u16(0).u8(it.size).bytes(it) }
            return w.toBytes()
        }
        if (clearPending == 0) { sats.fill(null); clearPending = -1 } else if (clearPending > 0) clearPending--
        val out = Writer()
        val recs = Writer()
        var room = LinkCodec.MAX_PAYLOAD - 1 - 2
        var i = first
        val end = minOf(Msg.SATS_MAX, first + count)
        while (i < end) {
            val rec = sats[i]
            if (rec != null) {
                if (3 + rec.size > room) break
                recs.u16(i).u8(rec.size).bytes(rec); room -= 3 + rec.size
            }
            i++
        }
        return out.u16(i).bytes(recs.toBytes()).toBytes()
    }

    private fun readWaypoints(first: Int, count: Int): ByteArray {
        val end = minOf(first.toLong() + count, GpsWaypoint.MAX.toLong()).toInt()
        val recs = Writer()
        var i = first
        while (i < end) {
            val waypoint = waypoints.getOrNull(i)
            if (waypoint != null) {
                val rec = waypoint.recordBytes()
                if (2 + recs.toBytes().size + 3 + rec.size > LinkCodec.MAX_PAYLOAD) break
                recs.u16(i).u8(rec.size).bytes(rec)
            }
            i++
        }
        val next = if (i > first) i else first + 1
        return Writer().u16(next).bytes(recs.toBytes()).toBytes()
    }

    /**
     * WRITE_MANY of satellites, checked as the radio checks them (crates/ferrite-app/src/link/lists.rs, `what::SAT` and
     * `what::SAT_INFO`): the answer is the status, how many records were applied, and a refusal's reason.
     */
    private fun handleWriteMany(f: Frame, p: ByteArray): List<ByteArray> {
        if (p.isEmpty()) return listOf(answer(f, Status.BadArg))
        val what = p[0].toInt() and 0xFF
        if (what == Channel.WHAT) return handleChannelWrites(f, p)
        if (what == What.QUICK || what == What.CONTACT) return handleListWrites(f, what, p)
        if (what != Msg.WHAT_SAT && what != Msg.WHAT_SAT_INFO) return listOf(answer(f, Status.BadArg))
        val r = Reader(p, 1)
        var done = 0
        while (r.left > 0) {
            if (r.left < 3) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val idx = r.u16(); val n = r.u8()
            if (r.left < n) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val rec = r.bytes(n)
            satWrites.add(Triple(what, idx, n))
            val s = when {
                what == Msg.WHAT_SAT && idx == Msg.ADD_INDEX && n == 0 -> { if (satClearLagReads > 0) clearPending = satClearLagReads else sats.fill(null); null }
                what == Msg.WHAT_SAT && idx < Msg.SATS_MAX && n == 0 -> { sats[idx] = null; null }
                what == Msg.WHAT_SAT && idx < Msg.SATS_MAX -> {
                    if (n != dev.lodestone.companion.sat.SatWire.REC_LEN) Status.BadArg
                    else if (sats[idx]?.contentEquals(rec) == true) null
                    else if (satBusyAnswers > 0 && busyLeft != 0) {
                        if (busyLeft < 0) busyLeft = satBusyAnswers
                        busyLeft--; satBusyCount++
                        return listOf(answer(f, Status.Busy, byteArrayOf(done.toByte())))
                    }
                    else dev.lodestone.companion.sat.SatWire.decode(rec).fold({ sats[idx] = rec; busyLeft = -1; null }, { e -> return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte()) + (e.message ?: "").toByteArray(Charsets.US_ASCII))) })
                }
                what == Msg.WHAT_SAT_INFO && idx == 0 -> when (n) {
                    0 -> { satInfo = null; null }
                    dev.lodestone.companion.sat.SatWire.INFO_LEN -> dev.lodestone.companion.sat.SatWire.decodeInfo(rec).fold({ satInfo = rec; null }, { e -> return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte()) + (e.message ?: "").toByteArray(Charsets.US_ASCII))) })
                    else -> Status.BadArg
                }
                else -> Status.NotFound
            }
            if (s != null) return listOf(answer(f, s, byteArrayOf(done.toByte())))
            done++
        }
        return listOf(answer(f, Status.Ok, byteArrayOf(done.toByte())))
    }

    /** READ_MANY of the quick messages or the contact book: the next index, then each held record. */
    private fun readList(what: Int, first: Int, count: Int): ByteArray {
        val recs = Writer()
        var next = first
        if (what == What.QUICK) {
            // Every index the radio holds, factory text until the owner saves one.
            for (index in first until minOf(first + count, QuickMessage.COUNT)) {
                val m = quickStore[index]
                val rec = QuickMessage.record(own = m?.own ?: false, text = m?.text ?: "Factory ${index + 1}")
                if (2 + recs.toBytes().size + 3 + rec.size > LinkCodec.MAX_PAYLOAD) break
                recs.u16(index).u8(rec.size).bytes(rec)
                next = index + 1
            }
        } else {
            val held = contactStore2.entries.sortedBy { it.key }.filter { it.key >= first }
            for ((index, c) in held.take(count)) {
                val rec = RadioContact.record(c.call, c.name)
                if (2 + recs.toBytes().size + 3 + rec.size > LinkCodec.MAX_PAYLOAD) break
                recs.u16(index).u8(rec.size).bytes(rec)
                next = index + 1
            }
        }
        return Writer().u16(next).bytes(recs.toBytes()).toBytes()
    }

    /** WRITE_MANY of the quick messages or the contact book, checked as the radio checks them. */
    private fun handleListWrites(f: Frame, what: Int, p: ByteArray): List<ByteArray> {
        val r = Reader(p, 1)
        var done = 0
        while (r.left > 0) {
            if (r.left < 3) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val idx = r.u16(); val n = r.u8()
            if (r.left < n) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val rec = r.bytes(n)
            if (what == What.QUICK) {
                if (idx >= QuickMessage.COUNT) return listOf(answer(f, Status.NotFound, byteArrayOf(done.toByte())))
                val m = runCatching { QuickMessage.parse(idx, rec) }.getOrNull()
                    ?: return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte())))
                quickStore[idx] = if (m.own) m else QuickMessage(idx, own = false, text = "Factory ${idx + 1}")
            } else {
                val c = runCatching { RadioContact.parse(idx, rec) }.getOrNull()
                    ?: return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte())))
                if (idx == RadioContact.ADD) {
                    val at = (contactStore2.keys.maxOrNull()?.plus(1)) ?: 0
                    contactStore2[at] = c
                } else if (rec[22].toInt() and RadioContact.DELETE != 0) {
                    contactStore2.entries.removeIf { it.value.call.equals(c.call, ignoreCase = true) }
                } else contactStore2[idx] = c
            }
            done++
        }
        return listOf(answer(f, Status.Ok, byteArrayOf(done.toByte())))
    }

    /**
     * WRITE_MANY of channels, as the radio's `apply` takes them: the record's own number is not read (the index
     * rules), a 41-byte record must parse, a zero-length record deletes. The record is kept whole for a read-back.
     */
    private fun handleChannelWrites(f: Frame, p: ByteArray): List<ByteArray> {
        val r = Reader(p, 1)
        var done = 0
        while (r.left > 0) {
            if (r.left < 3) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val idx = r.u16(); val n = r.u8()
            if (r.left < n) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val rec = r.bytes(n)
            channelWrites.add(Triple(idx, n, rec))
            if (n == 0) { channelStore.remove(idx); done++; continue }
            if (n != ChannelRecord.LEN || idx >= ChannelRecord.MAX_CHANNELS) return listOf(answer(f, Status.BadArg, byteArrayOf(done.toByte())))
            val name = String(rec.copyOfRange(8, 24), Charsets.US_ASCII).trimEnd('\u0000', ' ')
            val zone = Reader(rec, 2).u16()
            if (zone != ChannelRecord.NO_ZONE && zone >= zones) {
                return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte()) + "zone: no such zone".toByteArray(Charsets.US_ASCII)))
            }
            // The radio's own check (crates/ferrite-app/src/link.rs `name_of`): printable ASCII only, else Invalid with a reason.
            if (!ChannelRecord.printableName(name)) {
                return listOf(answer(f, Status.Invalid, byteArrayOf(done.toByte()) + "name: printable ASCII only".toByteArray(Charsets.US_ASCII)))
            }
            val freq = Reader(rec, 4).u32()
            channelStore[idx] = Channel(idx, Reader(rec, 2).u16(), freq, name)
            done++
        }
        return listOf(answer(f, Status.Ok, byteArrayOf(done.toByte())))
    }

    /** The two values the mock also keeps outside the records: Remote keys and the digipeater's own record. */
    private fun syncStore() {
        settingsStore[SettingWhat.SETTINGS]?.let { if (it.size > SettingsKeep.REMOTE_KEYS_AT) it[SettingsKeep.REMOTE_KEYS_AT] = if (remoteKeys) 1 else 0 }
        if (digiCap) settingsStore[SettingWhat.APRS]?.let { if (it.size > 5) it[5] = (digiBits and 0x73).toByte() }
    }

    private fun at(rec: ByteArray, i: Int): Int = rec.getOrElse(i) { 0 }.toInt() and 0xFF

    /** The `what` values that hold single settings records (firmware `what::SETTINGS/APRS/RADIO`). */
    private fun isSettingsWhat(what: Int) = what == 1 || what == 5 || what == 14

    /** READ of one settings record: what (u8), index 0 (u16), offset (u16), length (u8); the answer is the total (u16) and the window. */
    private fun settingsRead(p: ByteArray): ByteArray? {
        if (p.size != 6) return null
        val r = Reader(p)
        val what = r.u8()
        if (!isSettingsWhat(what)) return null
        if (r.u16() != 0) return null // index 1 is the digipeater record, answered above
        val off = r.u16()
        val len = r.u8()
        val rec = settingsStore[what] ?: return null
        syncStore()
        if (what == SettingWhat.RADIO && rec.size == RadioSettings.LEN && off == 0) { // radio_record: the fix as it is now
            fixAge++
            rec[RadioSettings.LEN - 2] = fixAge.toByte()
            rec[RadioSettings.LEN - 1] = (fixAge shr 8).toByte()
        }
        if (off > rec.size) return null
        val total = lieSettingsTotal ?: rec.size
        val end = (off + len).coerceAtMost(rec.size)
        return Writer().u16(total).bytes(rec.copyOfRange(off, end)).toBytes()
    }

    /**
     * WRITE of one settings record: what (u8), index 0 (u16), offset (u16), total (u16), then the chunk. Parts come in
     * order and of one record, the whole is applied with the last one, and the answer is the radio's own: the status and,
     * for Invalid, its reason (crates/ferrite-app/src/link.rs `write`, `apply_settings`, `radio_apply`; link/sub.rs
     * `aprs_apply`).
     */
    private fun settingsWrite(p: ByteArray): Pair<Status, String> {
        val bad = Status.BadArg to ""
        if (p.size < 7) return bad
        val r = Reader(p)
        val what = r.u8()
        if (!isSettingsWhat(what)) return bad
        if (r.u16() != 0) return bad // index 1 is the digipeater record, answered above
        val off = r.u16()
        val total = r.u16()
        val chunk = r.bytes(r.left)
        if (total > RECORD_MAX || off + chunk.size > total) return bad
        if (off == 0) {
            settingsKey = what to total
            settingsParts = ByteArray(0)
        } else if (settingsKey != what to total || off != settingsParts.size) return bad
        settingsParts += chunk
        if (settingsParts.size < total) return Status.Ok to ""
        settingsKey = null
        val sent = settingsParts
        syncStore()
        val now = settingsStore[what] ?: return bad
        if (refuseSettingsWrite == what) return Status.Refused to ""
        val next = when (what) {
            SettingWhat.SETTINGS -> {
                val takes = now.copyOf().also { sent.copyInto(it, 0, 0, minOf(sent.size, it.size)) }
                // Checked before the protected fields are put back: a region change or an armed transmit refuses it all.
                // In order: region, Extend TX, KISS port, VOX, then the scan-transmit bit.
                val arms = at(takes, 71) != at(now, 71) || listOf(72, 375, 389).any { at(takes, it) != 0 && at(now, it) == 0 } ||
                    at(takes, 345) and 0x10 != 0 && at(now, 345) and 0x10 == 0
                if (!remoteKeys && arms) return Status.Refused to ""
                // keep_protected: region, Extend TX and its warning, PIN lock, setup, cable port, KISS port, Remote keys.
                for (i in listOf(71..73, 80..88, 96..96, 251..251, 375..375, 436..436).flatten()) if (i < takes.size) takes[i] = now[i]
                for (i in listOf(308..337, 397..397, 402..402).flatten()) if (i < takes.size) takes[i] = 0 // spare
                for (i in 0 until minOf(10, takes.size)) takes[i] = takes[i].toInt().toChar().uppercaseChar().code.toByte()
                takes
            }
            SettingWhat.APRS -> {
                // A whole record, or one that stops where an older firmware's did.
                if (sent.size != now.size && (sent.size > now.size || sent.size !in APRS_LENGTHS)) return bad
                val takes = now.copyOf().also { sent.copyInto(it) }
                if (takes.size == AprsSettings.LEN) {
                    val why = runCatching { AprsSettings.parse(takes).validate() }.getOrElse { it.message }
                    if (why != null) return Status.Invalid to why
                }
                val arms = at(takes, 2) and 0x7F != 0 && at(now, 2) and 0x7F == 0 || at(takes, 6) != 0 && at(now, 6) == 0 ||
                    at(takes, 5) and at(now, 5).inv() and 3 != 0 // beacon, beacon after voice, digipeater
                val full = digiCap && digiBits and 0x73.inv() != 0
                if (full && at(takes, 5) != digiBits and 0x73) return Status.Invalid to "digipeater changed: use the dedicated record"
                if (!remoteKeys && arms) return Status.Refused to ""
                if (digiCap && !full) digiBits = at(takes, 5)
                val khz = when (settingsStore[SettingWhat.SETTINGS]?.let { at(it, 71) }) { 3, 4 -> 800; 5 -> 1175; 6 -> 575; 7 -> 640; else -> 390 }
                if ((at(takes, 0) or (at(takes, 1) shl 8)) * 5 == 144_000 + khz) takes.fill(0, 0, 2) // the region's, kept as such
                if (takes.size >= 82 && (73..81).all { takes[it] == 0.toByte() }) takes[73] = '*'.code.toByte() // reply to everyone
                takes
            }
            else -> {
                if (sent.size < 2) return bad
                val takes = now.copyOf()
                for (i in listOf(0, 1, 3)) if (i < minOf(sent.size, takes.size)) takes[i] = sent[i]
                if (takes[0] !in 0..2 || takes[1] !in 0..3 || (takes.size > 3 && takes[3] !in 0..5)) return Status.Invalid to ""
                takes
            }
        }
        if (corruptSettingsWrites && next.isNotEmpty()) next[0] = (next[0].toInt().inv() and 0xff).toByte()
        settingsStore[what] = next
        if (what == SettingsWizard.WHAT_SETTINGS) settingsWrites++
        return Status.Ok to ""
    }

    private fun handleRad950Cal(f: Frame, p: ByteArray): List<ByteArray> {
        fun statusBytes(): ByteArray {
            val flags = (if (rad950OffsetMs != 0) 1 else 0) or 4
            return Writer().u16(rad950OffsetMs).u16(2000).u8(flags).u8(rad950LockQuality)
                .u16(rad950PhaseErrMs).u32(rad950TotalAttempts).u8(rad950Attempts.size).u8(12).toBytes()
        }
        val op = p.firstOrNull()?.toInt()?.and(0xFF)
        return when {
            op == Msg.RAD950_CAL_GET && p.size == 1 -> listOf(answer(f, Status.Ok, statusBytes()))
            op == Msg.RAD950_CAL_SET && p.size == 3 -> {
                val r = Reader(p); r.u8(); val off = r.i16()
                if (off !in -2000..2000) listOf(answer(f, Status.Invalid, "offset out of range (-2000..=2000 ms)".toByteArray(Charsets.US_ASCII)))
                else {
                    rad950OffsetMs = off
                    rad950LockQuality = if (off != 0) 2 else 1
                    listOf(answer(f, Status.Ok, statusBytes()))
                }
            }
            op == Msg.RAD950_CAL_TELEMETRY && p.size in 1..2 -> {
                val from = if (p.size == 2) p[1].toInt() and 0xFF else 0
                val slice = rad950Attempts.drop(from).take(10)
                val w = Writer().u32(rad950TotalAttempts).u8(rad950Attempts.size).u8(slice.size)
                for (a in slice) {
                    w.u32(a.windowUtcS).u32(a.anchorUtcS).u16(a.offsetMs).u16(a.phaseErrMs).u16(a.decodeDtMs)
                        .u8(a.bestSnrDb).u8(a.lockQuality).u8(a.mode).u8(a.result).u8(a.decodedCount).u8(a.flags)
                }
                listOf(answer(f, Status.Ok, w.toBytes()))
            }
            op == Msg.RAD950_CAL_CLEAR_TELEMETRY && p.size == 1 -> {
                rad950Attempts.clear(); rad950TotalAttempts = 0L
                listOf(answer(f, Status.Ok, statusBytes()))
            }
            else -> listOf(answer(f, Status.BadArg))
        }
    }

    private fun handleLogRead(f: Frame, p: ByteArray): List<ByteArray> {
        if (p.size < 4) return listOf(answer(f, Status.BadArg))
        val r = Reader(p)
        val before = r.u32()
        val most = if (r.left > 0) r.u8() else 0
        logSeen.add(before to most)
        if (refuseLog) return listOf(answer(f, Status.NotAuthorised))
        val data = if (logScript.isEmpty()) Writer().u32(0).u16(0).u8(0).toBytes() else logScript.removeFirst()
        val frame = answer(f, Status.Ok, data)
        return if (holdLog) {
            heldLog.add(frame)
            emptyList()
        } else listOf(frame)
    }

    private fun updateSlot(i: Int, s: SlotState): List<ByteArray> {
        state = state.copy(slots = state.slots.toMutableList().also { it[i] = s })
        return emptyList()
    }

    /** Frames the radio pushes unasked because the app subscribed: a message arrived. */
    fun pushMessage(m: AprsMessage): List<ByteArray> {
        messages.add(0, m)
        if (subMask and Msg.SUB_MSGS == 0) return emptyList()
        val w = Writer().u8(Msg.EV_MSG).u16(messages.size)
        writeMessage(w, m)
        return listOf(LinkCodec.build(Msg.EVENT, eventSeq++ and 0xFF, w.toBytes()))
    }

    /** A STATE event with every part, as the radio sends the first one after a subscription. */
    fun stateEvent(): List<ByteArray> {
        if (subMask and Msg.SUB_STATE == 0) return emptyList()
        val rec = encodeState(state)
        val parts = Writer().u8(0x0F).bytes(rec.copyOfRange(0, RadioState.RADIO_LEN))
        for (i in 0 until 3) parts.bytes(rec.copyOfRange(RadioState.RADIO_LEN + i * RadioState.SLOT_LEN, RadioState.RADIO_LEN + (i + 1) * RadioState.SLOT_LEN))
        return listOf(LinkCodec.build(Msg.EVENT, eventSeq++ and 0xFF, byteArrayOf(Msg.EV_STATE.toByte()) + parts.toBytes()))
    }

    private fun handleKiss(f: KissFrame) {
        when (f.cmd) {
            Kiss.CMD_DATA -> { kissTxFrames++; kissSent.add(f.data) }
            Kiss.CMD_TXDELAY -> kissTxDelayMs = (f.data.firstOrNull()?.toInt()?.and(0xFF) ?: 30) * 10
            Kiss.CMD_P -> kissP = f.data.firstOrNull()?.toInt()?.and(0xFF) ?: 63
            Kiss.CMD_SLOTTIME -> kissSlotMs = (f.data.firstOrNull()?.toInt()?.and(0xFF) ?: 10) * 10
        }
    }

    private fun screenPageBytes(): ByteArray {
        val pages = screenPages ?: return byteArrayOf(0) + screenText().toByteArray(Charsets.US_ASCII)
        // Sweep item 10: coerceIn(0, -1) on an empty list threw, so a radio with no pages failed the read.
        if (pages.isEmpty()) return byteArrayOf(0) + screenText().toByteArray(Charsets.US_ASCII)
        val i = screenPage.coerceIn(0, pages.size - 1)
        return byteArrayOf(if (i < pages.size - 1) 1 else 0) + pages[i].toByteArray(Charsets.US_ASCII)
    }

    /** What the radio's screen shows, as the Live View text. */
    fun screenText(): String {
        val a = state.slots[state.activeSlot]
        return "screen home\nbar lock=${if (state.keysLocked) 1 else 0} battery=${state.batteryPercent}\n" +
            "card A active=${if (state.activeSlot == 0) 1 else 0} freq=${Format.frequency(state.slots[0].freq10Hz)} name=\"${state.slots[0].name}\"\n" +
            "card B active=${if (state.activeSlot == 1) 1 else 0} freq=${Format.frequency(state.slots[1].freq10Hz)} name=\"${state.slots[1].name}\"\n" +
            "card C active=${if (state.activeSlot == 2) 1 else 0} freq=${Format.frequency(state.slots[2].freq10Hz)} name=\"${state.slots[2].name}\"\n" +
            "hints \"MENU  Zone  Scan  Slot\"\nactive ${a.modeName} ${a.powerName}"
    }

    /** An AX.25 frame the radio's modem heard, as the KISS bridge hands it to the app. */
    fun kissHeard(frame: ByteArray): ByteArray { kissRxFrames++; return Kiss.encode(Kiss.CMD_DATA, frame) }

    companion object {
        /** The mode of every channel the mock holds, which keeps none of its own: NFM. */
        private const val CHANNEL_MODE = 1

        /** The longest record a WRITE assembles (crates/ferrite-app/src/link.rs `RECORD_MAX`). */
        private const val RECORD_MAX = 512
        /** Where an older firmware's APRS record ended (crates/ferrite-app/src/link/sub.rs `aprs_apply`). */
        private val APRS_LENGTHS = listOf(24, 25, 72, 127, 128, 129, 130)

        fun writeMessage(w: Writer, m: AprsMessage) {
            w.u8(if (m.inbound) 1 else 0).u8(m.state.ordinal).u8(m.tries).u32(m.agoSeconds).text(m.peer).text(m.text)
        }

        fun encodeState(s: RadioState): ByteArray {
            val w = Writer().u8(1).u8(s.activeSlot).u8(s.flags).u8(s.batteryPercent).u16(s.batteryMv).u8(s.gps).u8(s.satellites)
            w.u32((s.latitude?.let { Math.round(it * 1e7).toInt() } ?: Int.MAX_VALUE).toLong() and 0xFFFFFFFFL)
            w.u32((s.longitude?.let { Math.round(it * 1e7).toInt() } ?: Int.MAX_VALUE).toLong() and 0xFFFFFFFFL)
            for (sl in s.slots) {
                w.u8(sl.flags).u16(sl.channel).u16(sl.zone).u32(sl.freq10Hz).u8(sl.mode).u8(sl.power)
                    .u16(sl.signalDbm ?: Short.MIN_VALUE.toInt())
                val name = sl.name.toByteArray(Charsets.US_ASCII).copyOf(16)
                w.bytes(name)
            }
            return w.toBytes()
        }

        fun demoState() = RadioState(
            activeSlot = 0, flags = 0, batteryPercent = 78, batteryMv = 7620, gps = 2, satellites = 9,
            latitude = 38.0, longitude = -123.0,
            slots = listOf(
                SlotState(flags = 1 or 4 or 16, channel = 11, zone = 0, freq10Hz = 14_652_000, mode = 0, power = 2, signalDbm = -79, name = "N0CALL-1"),
                SlotState(flags = 1, channel = 24, zone = 0, freq10Hz = 14_695_000, mode = 1, power = 1, signalDbm = null, name = "SIMPLEX 2"),
                SlotState(flags = 16, channel = 0xFFFF, zone = 0xFFFF, freq10Hz = 14_439_000, mode = 0, power = 2, signalDbm = null, name = ""),
            ),
        )

        fun demoChannels() = listOf(
            Channel(0, 0, 14_652_000, "N0CALL-1"), Channel(1, 0, 14_694_000, "SIMPLEX 1"), Channel(2, 0, 14_695_000, "SIMPLEX 2"),
            Channel(3, 0, 14_639_000, "APRS LOCAL"), Channel(4, 0, 14_775_000, "NORTH RPT"), Channel(5, 1, 44_325_000, "70CM CALL"),
            Channel(6, 1, 44_700_000, "ARES 70"), Channel(7, 1, 46_220_000, "SAT DOWN"), Channel(8, 2, 16_270_000, "WX 1"), Channel(9, 2, 16_255_000, "WX 3"),
        )

        fun demoStations() = listOf(
            Station("N0CALL-1", "Car", 120, 14, 38.0100, -123.0100, "WIDE1-1", "Mobile, monitoring 146.52"),
            Station("N0CALL-2", "Home", 600, 6, 38.0000, -123.0000, "direct", "Home station"),
            Station("N0CALL-3", "Digi", 45, 41, 38.0200, -122.9900, "direct", "North hill digipeater"),
            Station("N0CALL-4", "WX", 300, 22, 37.9900, -123.0100, "WIDE2-1", "Weather 54F 61%"),
            Station("N0CALL-5", "HT", 1_800, 3, 38.0300, -123.0200, "WIDE1-1", "On foot"),
            Station("N0CALL-6", "Truck", 3_600, 2, null, null, "direct", "No position"),
        )

        fun demoWaypoints() = listOf(
            GpsWaypoint(0, "North hill", 38.0100, -123.0100, 0),
            GpsWaypoint(1, "Far east", 37.9900, -122.9900, 1),
        )

        fun demoMessages() = listOf(
            AprsMessage(true, MessageState.Unread, 0, 140, "N0CALL-1", "Net starts at 8 on the repeater"),
            AprsMessage(false, MessageState.Acked, 1, 900, "N0CALL-1", "QSL, I will be there"),
            AprsMessage(true, MessageState.Read, 0, 4_000, "N0CALL-2", "Thanks for the contact today"),
            AprsMessage(false, MessageState.Failed, 4, 9_000, "N0CALL-3", "Are you on the summit?"),
        )
    }
}
