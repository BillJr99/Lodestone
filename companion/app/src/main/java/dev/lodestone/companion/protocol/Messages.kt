// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** Request types (PC to radio). The numbers are the firmware's published ones. */
object Msg {
    const val HELLO = 0x01
    const val INFO = 0x02
    const val AUTH = 0x04
    const val SLOT = 0x16
    const val BAUD = 0x20
    const val READ = 0x10
    const val WRITE = 0x11
    const val CAP_DIGI = 8
    /** `what::SETTINGS` (LINK, Appendix "Link protocol v1"): the radio-wide settings, index 0. */
    const val WHAT_SETTINGS = 1
    const val WHAT_APRS = 5
    /** `what::RADIO` (LINK-66): Watch, Battery Save and the position the radio would use, index 0. */
    const val WHAT_RADIO = 14
    const val READ_MANY = 0x17
    /** Which indexes hold a record (LINK-39): what, then the first index (u16); the answer is the count, that first index, and the bitmap. */
    const val USED = 0x15
    /** Several whole records in one frame (LINK-41): what, then each record as index (u16), length (u8), bytes. */
    const val WRITE_MANY = 0x18
    /** A write session of N records starts (LINK-9): the radio shows its progress. */
    const val BEGIN = 0x13
    /** The write session ends. */
    const val END = 0x14
    /** A keypad key (the key code, then its action), the knob, or remote PTT ([KEY_PTT], LINK-20). */
    const val KEY = 0x30
    /** Remote PTT's action byte (LINK-20): [PTT_ON] then the slot, [PTT_ALIVE], or [PTT_OFF]. */
    const val KEY_PTT = 0x80
    const val PTT_OFF = 0
    const val PTT_ON = 1
    const val PTT_ALIVE = 2
    /** The slot byte for the active slot, as the radio's PTT A keys. */
    const val PTT_ACTIVE = 0xFF
    /** The rest of a long answer: UI's first byte is 1 while more follows. */
    const val MORE = 0x32
    const val UI = 0x33
    const val STATE = 0x34
    const val TUNE = 0x35
    const val BEACON = 0x36
    const val SUBSCRIBE = 0x50
    const val EVENT = 0x51
    const val HEARD = 0x52
    const val MSGS = 0x53
    const val MSG_SEND = 0x54
    /** Stop sending one of our APRS messages (LINK-49): to and text, as [MSG_SEND]'s. */
    const val MSG_STOP = 0x55
    const val MSG_DELETE = 0x59
    const val RAD950_CAL = 0x67
    /** FT8 transmit (M16 slice 3): carrier (u32, 10 Hz), slope (u32, milli-Hz per gain step), start (u32, ms), then 79 tones. */
    const val FT8 = 0x65
    /** Stop the FT8 transmission at once. */
    const val FT8_STOP = 0x66
    /** Card lode-pa-cal: the calibration session command (start, state, watts, skip, save, reset, cancel). */
    const val PA_CAL = 0x69
    const val LOG_READ = 0x40

    const val PA_CAL_START = 0
    const val PA_CAL_STATE = 1
    const val PA_CAL_WATTS = 2
    const val PA_CAL_SKIP = 3
    const val PA_CAL_SAVE = 4
    const val PA_CAL_RESET = 5
    const val PA_CAL_CANCEL = 6

    const val RAD950_CAL_GET = 0
    const val RAD950_CAL_SET = 1
    const val RAD950_CAL_TELEMETRY = 2
    const val RAD950_CAL_CLEAR_TELEMETRY = 3

    const val SUB_HEARD = 1
    const val SUB_MSGS = 2
    const val SUB_STATE = 16
    const val RENEW = 1

    /** `what::SAT` (LINK-63): a satellite, index 0-31, [dev.lodestone.companion.sat.SatWire.REC_LEN] bytes. */
    const val WHAT_SAT = 12
    /** `what::SAT_INFO` (LINK-64): index 0, [dev.lodestone.companion.sat.SatWire.INFO_LEN] bytes. */
    const val WHAT_SAT_INFO = 13
    /** The radio's satellite places (crates/ferrite-core/src/link.rs `SATS_MAX`). */
    const val SATS_MAX = 32
    /** `WRITE_MANY`'s "all" index: an empty `what::SAT` record there deletes every satellite (crates/ferrite-core/src/link.rs `ADD`). */
    const val ADD_INDEX = 0xFFFF

    const val EV_MSG = 2
    const val EV_MSG_STATE = 3
    const val EV_STATE = 6
}

/** The first byte of every answer. */
enum class Status(val code: Int) {
    Ok(0), BadFrame(1), UnknownType(2), BadArg(3), Refused(4), NotAuthorised(5), Pending(6), Busy(7), NotFound(8), Invalid(9), Cancelled(10);

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** An answer: the request's type, its seq, the status, and the bytes after the status. */
data class Answer(val type: Int, val seq: Int, val status: Status?, val rawStatus: Int, val data: ByteArray) {
    val ok get() = rawStatus == 0
    /** For Invalid and Refused: the radio's reason, as text. */
    fun reason(): String = if (data.isEmpty()) (status?.name ?: "status $rawStatus") else String(data, Charsets.US_ASCII)

    companion object {
        fun of(f: Frame): Answer? {
            if (f.type and LinkCodec.ANSWER == 0 || f.payload.isEmpty()) return null
            val s = f.payload[0].toInt() and 0xFF
            return Answer(f.type and 0x7F, f.seq, Status.of(s), s, f.payload.copyOfRange(1, f.payload.size))
        }
    }
}

/** Little-endian reading helpers over a byte array. */
class Reader(private val b: ByteArray, var pos: Int = 0) {
    val left get() = b.size - pos
    fun u8(): Int { need(1); return b[pos++].toInt() and 0xFF }
    fun u16(): Int { val v = u8(); return v or (u8() shl 8) }
    fun i16(): Int = u16().toShort().toInt()
    fun u32(): Long { val lo = u16().toLong(); return lo or (u16().toLong() shl 16) }
    fun i32(): Int = u32().toInt()
    fun bytes(n: Int): ByteArray { need(n); val r = b.copyOfRange(pos, pos + n); pos += n; return r }
    /** A length-prefixed ASCII text. */
    fun text(): String = String(bytes(u8()), Charsets.US_ASCII)
    private fun need(n: Int) { if (pos + n > b.size) throw IllegalArgumentException("short record") }
}

/** Little-endian writing helpers. */
class Writer {
    private val out = java.io.ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
    fun u32(v: Long) = apply { u16((v and 0xFFFF).toInt()); u16((v shr 16).toInt()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun text(s: String) = apply { val b = s.toByteArray(Charsets.US_ASCII); u8(b.size); bytes(b) }
    fun toBytes(): ByteArray = out.toByteArray()
}

enum class DigipeatMode(val bits: Int, val label: String) {
    Off(0, "Off"), FillIn(1, "Fill-in"), Full(5, "Full")
}

data class DigiRecord(val bits: Int, val armed: Boolean, val inhibited: Boolean) {
    val mode get() = DigipeatMode.entries.firstOrNull { it.bits == (bits and 5) } ?: DigipeatMode.Off
    val aliasesOwn get() = bits and 2 != 0
    val hops get() = if (bits and 8 != 0) 1 else 2
    val wait get() = bits shr 4 and 7
    val viscous get() = bits and 0x80 != 0

    companion object {
        fun parse(data: ByteArray): DigiRecord {
            val r = Reader(data)
            require(r.u16() == 4 && r.u8() == 1)
            val bits = r.u8()
            val armed = r.u8()
            val inhibited = r.u8()
            require(armed in 0..1 && inhibited in 0..1 && r.left == 0)
            return DigiRecord(bits, armed == 1, inhibited == 1)
        }

        fun desired(mode: DigipeatMode, own: Boolean, hops: Int, wait: Int, viscous: Boolean): Int {
            require(hops in 1..2 && wait in 0..5 && (!viscous || wait != 0))
            return mode.bits or (if (own) 2 else 0) or (if (hops == 1) 8 else 0) or
                (wait shl 4) or (if (viscous) 0x80 else 0)
        }

        fun readRequest() = Writer().u8(Msg.WHAT_APRS).u16(1).u16(0).u8(4).toBytes()
        fun writeRequest(expected: Int, desired: Int) =
            Writer().u8(Msg.WHAT_APRS).u16(1).u16(0).u16(3).u8(1).u8(expected).u8(desired).toBytes()
    }
}

/** HELLO's answer (after the status): protocol, the biggest payload, whether the session may go on, the version text, build, caps. */
data class Hello(val protocol: Int, val maxPayload: Int, val authorised: Boolean, val version: String, val build: Int, val caps: Int) {
    val transmits get() = (build and 0x3F) != 0
    val unofficial get() = build and 0x40 != 0
    val buildName: String get() = when (build and 0x3F) { 0 -> "receive"; 1 -> "tx"; 2 -> "tx-dry"; 3 -> "tx+dry"; else -> "unknown" }

    companion object {
        fun parse(d: ByteArray): Hello {
            val r = Reader(d)
            val p = r.u8(); val max = r.u8(); val auth = r.u8() != 0
            val v = r.text()
            val build = if (r.left > 0) r.u8() else 0
            val caps = if (r.left > 0) r.u8() else 0
            return Hello(p, max, auth, v, build, caps)
        }
    }
}

/** INFO's answer: what the radio holds. */
data class Info(val version: String, val channels: Int, val zones: Int, val presets: Int, val callsign: String, val remoteKeys: Boolean? = null,
    /** The radio's unique ID (LINK-35.1), 24 hex digits; null when the radio sent none or has not read it yet. */
    val uid: String? = null,
    /** Phone PTT (0 9 2 6) is allowed: Remote keys on and the phone's hold-to-talk on. Null before an INFO answer. */
    val phonePtt: Boolean? = null,
) {
    companion object {
        const val FLAG_REMOTE_KEYS = 0x01
        const val FLAG_PHONE_PTT = 0x02
        const val UID_LEN = 12

        fun parse(d: ByteArray): Info {
            val r = Reader(d)
            val v = r.text(); val ch = r.u16(); val z = r.u16(); val p = r.u8(); r.u16(); r.u8()
            val callsign = r.text()
            // Build (1), unique ID (12, zeros until the radio has read it), layout versions (2), then flags.
            val uid = if (r.left >= UID_LEN + 1) {
                r.u8()
                r.bytes(UID_LEN).takeIf { id -> id.any { it != 0.toByte() } }?.joinToString("") { "%02x".format(it) }
            } else null
            val flags = if (r.left >= 3) {
                r.pos += 2
                r.u8()
            } else null
            val remoteKeys = if (flags != null) flags and FLAG_REMOTE_KEYS != 0 else null
            val phonePtt = if (flags != null) flags and FLAG_PHONE_PTT != 0 else null
            return Info(v, ch, z, p, callsign, remoteKeys, uid, phonePtt)
        }
    }
}

/** One slot of the radio state record. */
data class SlotState(
    val flags: Int, val channel: Int, val zone: Int, val freq10Hz: Long, val mode: Int, val power: Int,
    val signalDbm: Int?, val name: String,
) {
    val onChannel get() = flags and 1 != 0
    val scanning get() = flags and 2 != 0
    val open get() = flags and 4 != 0
    val transmitting get() = flags and 8 != 0
    val aprs get() = flags and 16 != 0
    val broadcast get() = flags and 32 != 0
    val muted get() = flags and 64 != 0
    val off get() = flags and 128 != 0
    val freqMhz: Double get() = freq10Hz / 100_000.0
    val modeName get() = when (mode) { 0 -> "FM"; 1 -> "NFM"; 2 -> "AM"; 6 -> "WFM"; else -> "?" }
    val powerName get() = when (power) { 0 -> "Low"; 1 -> "Mid"; 2 -> "High"; else -> "?" }
    val channelNumber: Int? get() = if (channel == 0xFFFF) null else channel + 1
}

/** The whole radio state (STATE's answer, LINK-67). */
data class RadioState(
    val activeSlot: Int, val flags: Int, val batteryPercent: Int, val batteryMv: Int, val gps: Int, val satellites: Int,
    val latitude: Double?, val longitude: Double?, val slots: List<SlotState>,
    /** False after a change that the radio accepted, until the state has been read again: what is shown may be old. */
    val confirmed: Boolean = true,
) {
    val transmitting get() = flags and 1 != 0
    val dryTx get() = flags and 2 != 0
    val keysLocked get() = flags and 4 != 0
    val batteryLow get() = flags and 8 != 0
    val gpsName get() = when (gps) { 0 -> "off"; 1 -> "searching"; else -> "fix" }

    companion object {
        const val RADIO_LEN = 16
        const val SLOT_LEN = 29
        const val LEN = RADIO_LEN + 3 * SLOT_LEN
        private const val NO_POS = Int.MAX_VALUE

        fun parse(d: ByteArray): RadioState {
            val r = Reader(d)
            val radio = parseRadioPart(r)
            val slots = List(3) { parseSlot(r) }
            return radio.copy(slots = slots)
        }

        private fun parseRadioPart(r: Reader): RadioState {
            r.u8() // record version
            val active = r.u8(); val flags = r.u8(); val pct = r.u8(); val mv = r.u16(); val gps = r.u8(); val sats = r.u8()
            val lat = r.i32(); val lon = r.i32()
            val has = lat != NO_POS && lon != NO_POS
            return RadioState(active, flags, pct, mv, gps, sats, if (has) lat / 1e7 else null, if (has) lon / 1e7 else null, emptyList())
        }

        private fun parseSlot(r: Reader): SlotState {
            val flags = r.u8(); val ch = r.u16(); val zone = r.u16(); val f = r.u32(); val mode = r.u8(); val pw = r.u8()
            val sig = r.i16()
            val name = String(r.bytes(16), Charsets.US_ASCII).trimEnd('\u0000', ' ')
            return SlotState(flags, ch, zone, f, mode, pw, if (sig == Short.MIN_VALUE.toInt()) null else sig, name)
        }

        /** A STATE event's payload (after the kind): the parts mask, then the parts that changed, applied to [prev]. */
        fun applyEvent(prev: RadioState, payload: ByteArray): RadioState {
            val r = Reader(payload)
            val mask = r.u8()
            var cur = prev
            if (mask and 1 != 0) cur = parseRadioPart(r).copy(slots = cur.slots, confirmed = cur.confirmed)
            val slots = cur.slots.toMutableList()
            // A short row list keeps its unknown rows: the payload bytes still
            // belong to slot i, so they are read and dropped instead of indexed blindly.
            for (i in 0 until 3) if (mask and (2 shl i) != 0) {
                val row = parseSlot(r)
                if (i < slots.size) slots[i] = row
            }
            return cur.copy(slots = slots)
        }
    }
}

/** An APRS message as MSGS gives it (LINK-44). */
data class AprsMessage(val inbound: Boolean, val state: MessageState, val tries: Int, val agoSeconds: Long, val peer: String, val text: String)

/** The radio's own states (LINK-44), in its order: `Rejected` is APRS-34, `Cancelled` is a sender's Stop sending. */
enum class MessageState { Unread, Read, Pending, Acked, Retrying, Failed, Rejected, Cancelled;
    companion object { fun of(i: Int) = entries.getOrElse(i) { Failed } }
}

/** MSGS's answer: how many the radio holds, then the page. */
data class MessagesPage(val total: Int, val messages: List<AprsMessage>) {
    companion object {
        fun parse(d: ByteArray): MessagesPage {
            val r = Reader(d)
            val total = r.u16()
            val list = ArrayList<AprsMessage>()
            while (r.left > 0) list.add(parseOne(r))
            return MessagesPage(total, list)
        }

        fun parseOne(r: Reader): AprsMessage {
            val inbound = r.u8() != 0; val st = r.u8(); val tries = r.u8(); val ago = r.u32()
            val peer = r.text(); val text = r.text()
            return AprsMessage(inbound, MessageState.of(st), tries, ago, peer, text)
        }
    }
}

/** Request builders: each returns the payload for [LinkCodec.build]. */
object Requests {
    fun hello(clientName: String = "Lodestone Companion"): ByteArray =
        Writer().u8(LinkCodec.PROTOCOL).u8(0).bytes(ByteArray(7)).bytes(clientName.toByteArray(Charsets.US_ASCII)).toBytes()

    fun auth(pin: String): ByteArray = pin.toByteArray(Charsets.US_ASCII)
    fun baud(rate: Long): ByteArray = Writer().u32(rate).toBytes()
    /** SUBSCRIBE: the event mask, and with [renew] the keepalive form (UI gap 0, RENEW flag). */
    fun subscribe(mask: Int, renew: Boolean = false): ByteArray =
        if (renew) Writer().u8(mask).u8(0).u8(Msg.RENEW).toBytes() else Writer().u8(mask).toBytes()
    fun msgs(from: Int): ByteArray = Writer().u16(from).toBytes()
    fun msgSend(to: String, text: String): ByteArray = Writer().text(to).text(text).toBytes()

    /** MSG_STOP: the station and the message to stop, as [msgSend]. */
    fun msgStop(to: String, text: String): ByteArray = Writer().text(to).text(text).toBytes()
    fun msgDelete(inbound: Boolean, peer: String, text: String): ByteArray = Writer().u8(if (inbound) 1 else 0).text(peer).text(text).toBytes()
    /** TUNE: slot, op, argument. */
    fun tuneStep(slot: Int, steps: Int): ByteArray = Writer().u8(slot).u8(2).u8(steps).toBytes()
    fun tuneChannel(slot: Int, channel0: Int): ByteArray = Writer().u8(slot).u8(1).u16(channel0).toBytes()
    fun makeActive(slot: Int): ByteArray = Writer().u8(slot).u8(64).toBytes()
    /** SLOT with the FREQ field (a VFO's frequency in 10 Hz), then the slot made active if asked. */
    fun setFrequency(slot: Int, freq10Hz: Long): ByteArray = Writer().u8(slot).u8(1).u32(freq10Hz).toBytes()
    fun setMode(slot: Int, mode: Int): ByteArray = Writer().u8(slot).u8(2).u8(mode).toBytes()
    fun setPower(slot: Int, power: Int): ByteArray = Writer().u8(slot).u8(4).u8(power).toBytes()
    fun readMany(what: Int, first: Int, count: Int): ByteArray = Writer().u8(what).u16(first).u16(count).toBytes()

    /**
     * READ of a paged record (LINK-21): what, index, offset and the bytes wanted. The radio answers the record's
     * total length, then that many bytes from [offset].
     */
    fun readRecord(what: Int, index: Int, offset: Int, length: Int): ByteArray =
        Writer().u8(what).u16(index).u16(offset).u8(length).toBytes()

    /** WRITE of a whole record (LINK-21): what, index, offset 0, the total length, then the record. */
    fun writeRecord(what: Int, index: Int, record: ByteArray): ByteArray =
        Writer().u8(what).u16(index).u16(0).u16(record.size).bytes(record).toBytes()

    /** WRITE of one chunk of a record (LINK-21): what, index, offset, total, the chunk; the last chunk applies. */
    fun writeRecord(what: Int, index: Int, off: Int, total: Int, chunk: ByteArray): ByteArray =
        Writer().u8(what).u16(index).u16(off).u16(total).bytes(chunk).toBytes()

    /** READ the whole APRS record (LINK-43), which carries auto reply at [AutoReply.REPLY_AT]. */
    fun aprsRead(): ByteArray = readRecord(What.APRS, 0, 0, LinkCodec.MAX_PAYLOAD - 3)

    /** WRITE the whole APRS record (LINK-43): [head] is the radio's own record with [slice] replaced at [at]. */
    fun aprsWrite(head: ByteArray, slice: ByteArray, at: Int): ByteArray {
        require(at + slice.size <= head.size) { "the record is shorter than the slice" }
        val out = head.copyOf()
        slice.copyInto(out, at)
        return writeRecord(What.APRS, 0, out)
    }

    /**
     * The mock/test APRS record: the radio's defaults, so the first READ of a
     * record the app never read back is still the shape the radio holds.
     */
    fun aprsRecordDefaults(): ByteArray = ByteArray(AutoReply.REPLY_AT + AutoReply.LEN + 3).also { rec ->
        rec[7] = 7             // SSID, as AprsCfg::DEFAULT
        rec[4] = 2             // path, PATH_DEFAULT
        rec[8 + 16] = 16       // fx25, 16 check bytes
        rec[8 + 16 + 1] = 3    // sound
        rec[8 + 16 + 2] = 0    // symbol
        rec[8 + 16 + 3] = 30   // txdelay, TXDELAY_DEFAULT
        rec[8 + 16 + 4] = 1    // tx_level
        rec[AutoReply.REPLY_AT + 1] = '*'.code.toByte() // reply to: everyone
        rec[rec.size - 2] = 4  // message retries, RETRIES_DEFAULT
    }
    /** READ of a settings record (LINK): what, index, offset, length. The answer is the total (u16), then the window. */
    fun readSetting(what: Int, index: Int, offset: Int, length: Int): ByteArray =
        Writer().u8(what).u16(index).u16(offset).u8(length).toBytes()
    /** WRITE of a settings record (LINK): what, index, offset, total length, then the bytes. */
    fun writeSetting(what: Int, index: Int, offset: Int, total: Int, data: ByteArray): ByteArray =
        Writer().u8(what).u16(index).u16(offset).u16(total).bytes(data).toBytes()
    /** USED: what, then the first index to map (0 without it). */
    fun used(what: Int, first: Int = 0): ByteArray = Writer().u8(what).u16(first).toBytes()
    /** WRITE_MANY of one record: what, index, length, the record (an empty record deletes). */
    fun writeMany(what: Int, index: Int, record: ByteArray): ByteArray {
        require(record.size <= 255 && 4 + record.size <= LinkCodec.MAX_PAYLOAD) { "record too long for one frame" }
        return Writer().u8(what).u16(index).u8(record.size).bytes(record).toBytes()
    }
    /** BEGIN: how many records the session writes. */
    fun begin(total: Int): ByteArray = Writer().u16(total).toBytes()
    fun heard(from: Int): ByteArray = Writer().u8(from).toBytes()
    fun rad950CalGet(): ByteArray = byteArrayOf(Msg.RAD950_CAL_GET.toByte())
    fun rad950CalSet(offsetMs: Int): ByteArray = Writer().u8(Msg.RAD950_CAL_SET).u16(offsetMs).toBytes()
    fun rad950Telemetry(from: Int = 0): ByteArray = Writer().u8(Msg.RAD950_CAL_TELEMETRY).u8(from).toBytes()
    fun rad950TelemetryClear(): ByteArray = byteArrayOf(Msg.RAD950_CAL_CLEAR_TELEMETRY.toByte())
    /** Card lode-pa-cal: start a session (the dummy load confirmed), or ask the state. */
    fun paCalStart(confirmed: Boolean): ByteArray =
        byteArrayOf(Msg.PA_CAL_START.toByte(), if (confirmed) 1 else 0)

    fun paCalState(): ByteArray = byteArrayOf(Msg.PA_CAL_STATE.toByte())

    /** Record the hundredths of a watt read at [point] (0..5). */
    fun paCalWatts(point: Int, centiwatts: Int): ByteArray =
        Writer().u8(Msg.PA_CAL_WATTS).u8(point).u32(centiwatts.toLong()).toBytes()

    fun paCalSkip(point: Int): ByteArray = Writer().u8(Msg.PA_CAL_SKIP).u8(point).toBytes()

    fun paCalSave(): ByteArray = byteArrayOf(Msg.PA_CAL_SAVE.toByte())
    fun paCalReset(): ByteArray = byteArrayOf(Msg.PA_CAL_RESET.toByte())
    fun paCalCancel(): ByteArray = byteArrayOf(Msg.PA_CAL_CANCEL.toByte())
    /** LOG_READ: records older than [before], at most [most] of them (1 to 8). */
    fun logRead(before: Long, most: Int): ByteArray = Writer().u32(before).u8(most).toBytes()

    /** The FF31 module-control write that unlocks 115200: 3F 3F 3F 3F 02 then 15 random bytes. */
    fun speedUnlock(random: ByteArray): ByteArray {
        require(random.size == 15)
        return byteArrayOf(0x3F, 0x3F, 0x3F, 0x3F, 0x02) + random
    }
}

/** RAD950 NMEA phase calibration status and lock summary (`RAD950_CAL` GET/SET/CLEAR). */
data class Rad950CalStatus(
    val offsetMs: Int,
    val maxOffsetMs: Int,
    val flags: Int,
    val lockQuality: Int,
    val lastPhaseErrMs: Int,
    val totalAttempts: Long,
    val ringLen: Int,
    val ringCap: Int,
) {
    val calibrated get() = flags and 1 != 0
    val epochReferenced get() = flags and 2 != 0
    val hasUtc get() = flags and 4 != 0

    companion object {
        fun parse(d: ByteArray): Rad950CalStatus {
            val r = Reader(d)
            return Rad950CalStatus(r.i16(), r.i16(), r.u8(), r.u8(), r.i16(), r.u32(), r.u8(), r.u8())
        }
    }
}

/** One RAD950 capture window telemetry entry (`RAD950_CAL` TELEMETRY). */
data class Rad950Attempt(
    val windowUtcS: Long,
    val anchorUtcS: Long,
    val offsetMs: Int,
    val phaseErrMs: Int,
    val decodeDtMs: Int,
    val bestSnrDb: Int,
    val lockQuality: Int,
    val mode: Int,
    val result: Int,
    val decodedCount: Int,
    val flags: Int,
) {
    val calibrated get() = flags and 1 != 0

    companion object {
        fun parse(r: Reader): Rad950Attempt = Rad950Attempt(
            r.u32(), r.u32(), r.i16(), r.i16(), r.i16(),
            r.u8().toByte().toInt(), r.u8(), r.u8(), r.u8(), r.u8(), r.u8(),
        )
    }
}

data class Rad950TelemetryPage(val totalAttempts: Long, val ringLen: Int, val entries: List<Rad950Attempt>) {
    companion object {
        fun parse(d: ByteArray): Rad950TelemetryPage {
            val r = Reader(d)
            val total = r.u32()
            val ringLen = r.u8()
            val count = r.u8()
            val entries = List(count) { Rad950Attempt.parse(r) }
            return Rad950TelemetryPage(total, ringLen, entries)
        }
    }
}

/** Display helpers. */
object Format {
    fun frequency(freq10Hz: Long): String = "%d.%05d".format(freq10Hz / 100_000, freq10Hz % 100_000)

    /** S units (0-9) and dB over S9 for a dBm reading: S9 is -73 dBm and each S unit is 6 dB. */
    fun sMeter(dbm: Int?): Pair<Int, Int> {
        if (dbm == null) return 0 to 0
        if (dbm >= -73) return 9 to (dbm + 73)
        return ((dbm + 127) / 6).coerceIn(0, 9) to 0
    }

    fun sMeterText(dbm: Int?): String {
        val (s, over) = sMeter(dbm)
        return if (dbm == null) "no signal" else if (over > 0) "S9+$over dB" else "S$s"
    }

    fun ago(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s ago"
        seconds < 3600 -> "${seconds / 60} min ago"
        seconds < 86_400 -> "${seconds / 3600} h ago"
        else -> "${seconds / 86_400} d ago"
    }
}
