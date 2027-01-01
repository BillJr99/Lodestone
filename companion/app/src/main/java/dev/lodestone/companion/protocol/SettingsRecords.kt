// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

/**
 * The full settings editor's records (lode-slim-30): the three settings
 * records the radio reads and writes over Link at index 0, from
 * crates/ferrite-app/src/link.rs read()/write() and link/sub.rs:
 *
 * - what 1 SETTINGS: the radio-wide settings (persist! order in persist.rs).
 *   Only the fields before xb are decoded here; the rest of the record is
 *   carried as bytes and kept untouched by every edit.
 * - what 5 APRS: the APRS settings (130 bytes, aprs_record()).
 * - what 14 RADIO: Watch, Battery Save and the position (14 bytes).
 *
 * Nothing here tunes a slot or transmits: writing a record changes stored
 * settings only, and the radio refuses a write that would arm transmit while
 * remote keys are off.
 */
object SettingWhat {
    const val SETTINGS = 1
    const val APRS = 5
    const val RADIO = 14

    fun isSetting(what: Int) = what == SETTINGS || what == APRS || what == RADIO
}

/** Fixed ASCII bytes up to the first zero, as text. */
private fun asciiZ(b: ByteArray): String {
    val n = b.indexOf(0.toByte()).let { if (it < 0) b.size else it }
    return String(b.copyOfRange(0, n), Charsets.US_ASCII)
}

/** True when every byte is zero or printable ASCII. */
private fun printableZ(b: ByteArray): Boolean {
    val n = b.indexOf(0.toByte()).let { if (it < 0) b.size else it }
    return b.copyOfRange(n, b.size).all { it == 0.toByte() } &&
        b.copyOfRange(0, n).all { it in 0x20..0x7E }
}

/**
 * The APRS settings record (what 5, 130 bytes): every MENU 0 5 value, in the
 * stored order of aprs_record() in crates/ferrite-app/src/link/sub.rs.
 * [validate] checks each field the way aprs_apply() checks it.
 */
data class AprsSettings(
    /** Frequency in 5 kHz units; 0 keeps the region's. */
    val f5k: Int,
    val beacon: Int,
    val power: Int,
    val path: Int,
    val digi: Int,
    val afterVoice: Boolean,
    val ssid: Int,
    val custom: ByteArray,
    val fx25: Int,
    val sound: Int,
    val symbol: Int,
    val txDelay: Int,
    val txLevel: Int,
    val comment: ByteArray,
    val ambiguity: Int,
    val micE: Int,
    val telemetry: Boolean,
    val reply: Int,
    val replyTo: ByteArray,
    val replyText: ByteArray,
    val textEvery: Int,
    val retries: Int,
    val positionFormat: Int,
) {
    /** The frequency in MHz, or null when the record keeps the region's. */
    fun frequencyMhz(): Double? = if (f5k == 0) null else f5k / 200.0

    fun commentText(): String = asciiZ(comment)

    /** Null when the radio would take the record; else why it would refuse it. */
    fun validate(): String? {
        val n = custom.indexOf(0.toByte()).let { if (it < 0) CUSTOM_LEN else it }
        if (custom.copyOfRange(n, CUSTOM_LEN).any { it != 0.toByte() } ||
            (n > 0 && !pathOk(custom.copyOfRange(0, n)))
        ) return "custom path: one or two entries like WIDE2-2"
        if (sound !in 0..5) return "message sound out of range"
        if (symbol !in 0..9) return "symbol out of range"
        if (txDelay !in 10..100) return "TX delay: 10-100 (in 10 ms)"
        if (txLevel !in 0..2) return "Deviation: 0-2"
        if (!printableZ(comment)) return "comment: up to 40 characters"
        if (ambiguity !in 0..4) return "ambiguity out of range"
        if (micE !in 0..7) return "Mic-E out of range"
        if (retries !in 0..4) return "message retries: 0-4"
        if (textEvery !in 0..3) return "text rate: 0-3 (all, every 2nd, 4th or 8th)"
        if (positionFormat !in 0..2) return "position format: 0 uncompressed, 1 compressed, 2 Mic-E"
        val r = replyTo
        val rn = r.indexOf(0.toByte()).let { if (it < 0) REPLY_TO_LEN else it }
        val t = replyText
        val tn = t.indexOf(0.toByte()).let { if (it < 0) REPLY_TEXT_LEN else it }
        if (reply and 0x31.inv() != 0) return "auto reply: on/off and a delay of 0-3"
        if (r.copyOfRange(rn, REPLY_TO_LEN).any { it != 0.toByte() } ||
            r.copyOfRange(0, rn).any { !(it.isAsciiUppercase() || it.isAsciiDigit() || it == '-'.code.toByte() || it == '*'.code.toByte()) }
        ) return "auto reply to: capitals, digits, - and *, up to 9"
        if (t.copyOfRange(tn, REPLY_TEXT_LEN).any { it != 0.toByte() } ||
            t.copyOfRange(0, tn).any { it !in 0x20..0x7E }
        ) return "auto reply: up to 45 printable characters"
        if (f5k != 0 && f5k !in Freq5k.APRS_BAND) return "frequency: APRS takes 64-300 MHz"
        if (beacon and 0x7F >= 18) return "beacon mode out of range"
        if (power !in 0..2) return "power: 0-2"
        if (path !in 0..5 || (path == 3 && n == 0)) return "path: none, WIDE1-1, WIDE1-1,WIDE2-1, APRSAT, ARISS, or custom once set"
        if (digi and 0x73.inv() != 0 || digi shr 4 and 7 > 5) return "digipeater out of range"
        if (positionFormat == 1 && ambiguity != 0) return "compressed format needs exact position (ambiguity 0)"
        if (positionFormat == 2 && micE !in 1..7) return "Mic-E format needs a Mic-E status"
        if (ssid !in 0..15) return "SSID: 0-15"
        if (fx25 !in FX25) return "FX.25: 0 (off), 16, 32 or 64 check bytes"
        return null
    }

    fun encode(): ByteArray {
        val w = Writer()
        w.u16(f5k)
        w.u8(beacon).u8(power).u8(path).u8(digi).u8(if (afterVoice) 1 else 0).u8(ssid)
        w.bytes(custom.copyOf(CUSTOM_LEN))
        w.u8(fx25).u8(sound).u8(symbol).u8(txDelay).u8(txLevel)
        w.bytes(comment.copyOf(COMMENT_LEN))
        w.u8(ambiguity).u8(micE).u8(if (telemetry) 1 else 0)
        w.u8(reply)
        w.bytes(replyTo.copyOf(REPLY_TO_LEN))
        w.bytes(replyText.copyOf(REPLY_TEXT_LEN))
        w.u8(textEvery).u8(retries).u8(positionFormat)
        return w.toBytes()
    }

    companion object {
        const val LEN = 130
        const val CUSTOM_LEN = 16
        const val COMMENT_LEN = 40
        const val REPLY_TO_LEN = 9
        const val REPLY_TEXT_LEN = 45
        val FX25 = listOf(0, 16, 32, 64)

        fun parse(data: ByteArray): AprsSettings {
            require(data.size == LEN) { "an APRS record is $LEN bytes, not ${data.size}" }
            val r = Reader(data)
            val f5k = r.u16()
            val beacon = r.u8(); val power = r.u8(); val path = r.u8(); val digi = r.u8()
            val after = r.u8(); require(after <= 1) { "beacon after voice out of range" }
            val ssid = r.u8()
            val custom = r.bytes(CUSTOM_LEN)
            val fx25 = r.u8(); val sound = r.u8(); val symbol = r.u8(); val txDelay = r.u8(); val txLevel = r.u8()
            val comment = r.bytes(COMMENT_LEN)
            val ambiguity = r.u8(); val micE = r.u8(); val telemetry = r.u8(); require(telemetry <= 1) { "telemetry out of range" }
            val reply = r.u8()
            val replyTo = r.bytes(REPLY_TO_LEN)
            val replyText = r.bytes(REPLY_TEXT_LEN)
            val textEvery = r.u8(); val retries = r.u8(); val positionFormat = r.u8()
            require(r.left == 0) { "an APRS record is $LEN bytes" }
            return AprsSettings(
                f5k, beacon, power, path, digi, after == 1, ssid, custom,
                fx25, sound, symbol, txDelay, txLevel, comment, ambiguity, micE, telemetry == 1,
                reply, replyTo, replyText, textEvery, retries, positionFormat,
            )
        }

        /** The path names of PATHS in crates/ferrite-app/src/aprs.rs (index 3 is the custom path). */
        val PATH_NAMES = listOf("None", "WIDE1-1", "WIDE1-1,WIDE2-1", "Custom", "APRSAT", "ARISS")

        private fun pathOk(t: ByteArray): Boolean {
            if (t.isEmpty() || t.size > CUSTOM_LEN) return false
            return t.toString(Charsets.US_ASCII).split(",").let { it.size <= 2 && it.all { e -> entryOk(e) } }
        }

        private fun entryOk(e: String): Boolean {
            val (call, ssid) = e.split("-").let { it[0] to it.getOrNull(1) }
            if (call.length !in 1..6 || !call.all { it.isUpperCase() || it.isDigit() }) return false
            if (ssid != null) {
                if (ssid.isEmpty() || ssid.length > 2 || !ssid.all { it.isDigit() } || ssid[0] == '0') return false
                if (ssid.toInt() !in 1..15) return false
            }
            return true
        }
    }
}

/**
 * The radio record (what 14, 14 bytes): Watch, Battery Save, then the
 * position the radio would use, from radio_record() in
 * crates/ferrite-app/src/link.rs. The fix, position and age read back the
 * radio's state; a write takes Watch, Battery Save and the message sound,
 * and the radio ignores the rest.
 */
data class RadioSettings(
    val watch: Int,
    val batterySave: Int,
    val fix: Int,
    val sound: Int,
    val lat: Int,
    val lon: Int,
    val ageSecs: Int,
) {
    /** Null when the radio would take the record; else why it would refuse it. */
    fun validate(): String? {
        if (watch !in 0..2) return "Watch: 0-2"
        if (batterySave !in 0..3) return "Battery save: 0-3"
        if (sound !in 0..5) return "message sound out of range"
        return null
    }

    fun encode(): ByteArray {
        val w = Writer()
        w.u8(watch).u8(batterySave).u8(fix).u8(sound)
        w.u32(lat.toLong() and 0xFFFFFFFFL).u32(lon.toLong() and 0xFFFFFFFFL)
        w.u16(ageSecs)
        return w.toBytes()
    }

    companion object {
        const val LEN = 14

        fun parse(data: ByteArray): RadioSettings {
            require(data.size == LEN) { "a radio record is $LEN bytes, not ${data.size}" }
            val r = Reader(data)
            val watch = r.u8(); val bsave = r.u8(); val fix = r.u8(); val sound = r.u8()
            val lat = r.u32().toInt(); val lon = r.u32().toInt()
            val age = r.u16()
            require(r.left == 0) { "a radio record is $LEN bytes" }
            return RadioSettings(watch, bsave, fix, sound, lat, lon, age)
        }
    }
}

/**
 * The radio-wide settings record (what 1): the persist! field order in
 * crates/ferrite-app/src/persist.rs. Only the scalars before xb are exposed;
 * every edit copies the record and changes those bytes alone, so fields this
 * app does not understand round-trip untouched. Region, PIN and setup stay
 * read-only here: the radio keeps its own on every write.
 */
class GeneralSettings(val record: ByteArray) {
    val callsign: String get() = asciiZ(record.copyOfRange(CALL_AT, CALL_AT + CALL_LEN))
    val region: Int get() = record[REGION_AT].toInt() and 0xFF
    val tz: Int get() = record[TZ_AT].toInt() and 0xFF
    val clock: Int get() = record[CLOCK_AT].toInt() and 0xFF
    val clockGps: Boolean get() = record[CLOCK_GPS_AT].toInt() != 0
    val units: Int get() = record[UNITS_AT].toInt() and 0xFF
    val layout: Int get() = record[LAYOUT_AT].toInt() and 0xFF
    val theme: Int get() = record[THEME_AT].toInt() and 0xFF
    val bluetooth: Boolean get() = record[BT_AT].toInt() != 0
    val sameAlerts: Boolean get() = record[SAME_AT].toInt() != 0
    val fmStep: Int get() = if (fmFieldsPresent) record[FM_STEP_AT].toInt() and 0xFF else -1
    val fmAgc: Int get() = if (fmFieldsPresent) record[FM_AGC_AT].toInt() and 0xFF else -1
    val fmMonitor: Boolean get() = fmFieldsPresent && record[FM_MONITOR_AT].toInt() != 0
    /** The three FM fields end at byte 95; a record that stops there still carries them. */
    val fmFieldsPresent: Boolean get() = record.size > FM_MONITOR_AT

    /** The sleep setting is far later in the record, so it has its own bound. */
    val fmSleepPresent: Boolean get() = record.size > FM_SLEEP_AT

    val fmSleep: Int get() = if (fmSleepPresent) record[FM_SLEEP_AT].toInt() and 0xFF else -1

    /** The transmit timeout choice, stored 1-20 in 30 s steps, or -1 when the record predates it. */
    val txTimeout: Int get() = if (txTimeoutPresent) record[TX_TIMEOUT_AT].toInt() and 0xFF else -1

    /** A record from the radio holds the timeout byte; anything shorter predates it. */
    val txTimeoutPresent: Boolean get() = record.size > TX_TIMEOUT_AT

    /** M15 row 95: the SI4732 receive correction in ppm, signed, or 0 when the record predates it. */
    val rxPpm: Int get() = if (rxPpmPresent) record[RX_PPM_AT].toInt() else 0

    /** A record from the radio holds the correction byte (the old spare_local); anything shorter reads 0. */
    val rxPpmPresent: Boolean get() = record.size > RX_PPM_AT

    fun regionName(): String = if (region in 1..8) REGIONS[region - 1] else "Not set"

    fun tzText(): String {
        val q = TIME_ZONES[tz.coerceIn(0, TIME_ZONES.size - 1)]
        if (q == 0) return "UTC"
        val sign = if (q < 0) "-" else "+"
        val a = if (q < 0) -q else q
        return "UTC$sign${a / 4}:${if (a % 4 == 0) "00" else "${(a % 4) * 15}"}"
    }

    fun themeName(): String = THEMES[theme.coerceIn(0, THEMES.size - 1)]

    /** Null when the radio would take the record; else the first bad field. */
    fun validate(): String? {
        if (tz !in TIME_ZONES.indices) return "time zone out of range"
        if (clock !in CLOCKS.indices) return "Clock out of range"
        if (units !in UNITS.indices) return "Units out of range"
        if (layout !in LAYOUTS.indices) return "Layout out of range"
        if (theme !in THEMES.indices) return "Theme out of range"
        if (rxPpm !in -RX_PPM_MAX..RX_PPM_MAX) return "receive correction out of range"
        return null
    }

    fun withCallsign(call: String): GeneralSettings {
        callsignProblem(call)?.let { throw IllegalArgumentException(it) }
        val next = record.copyOf()
        val upper = call.uppercase().toByteArray(Charsets.US_ASCII)
        upper.copyInto(next, CALL_AT)
        next.fill(0, CALL_AT + upper.size, CALL_AT + CALL_LEN)
        return GeneralSettings(next)
    }

    private fun withByte(at: Int, v: Int): GeneralSettings {
        if (record.size <= at) {
            // Nothing to write into a short record from an older radio.
            return this
        }
        val next = record.copyOf()
        next[at] = v.toByte()
        return GeneralSettings(next)
    }

    private fun withFlag(at: Int, on: Boolean): GeneralSettings = withByte(at, if (on) 1 else 0)

    fun withTz(v: Int) = withByte(TZ_AT, v)
    fun withClock(v: Int) = withByte(CLOCK_AT, v)
    fun withClockGps(on: Boolean) = withFlag(CLOCK_GPS_AT, on)
    fun withUnits(v: Int) = withByte(UNITS_AT, v)
    fun withLayout(v: Int) = withByte(LAYOUT_AT, v)
    fun withTheme(v: Int) = withByte(THEME_AT, v)
    fun withBluetooth(on: Boolean) = withFlag(BT_AT, on)
    fun withSameAlerts(on: Boolean) = withFlag(SAME_AT, on)
    fun withFmStep(v: Int) = withByte(FM_STEP_AT, v)
    fun withFmAgc(v: Int) = withByte(FM_AGC_AT, v)
    fun withFmMonitor(on: Boolean) = withFlag(FM_MONITOR_AT, on)
    fun withFmSleep(v: Int) = withByte(FM_SLEEP_AT, v)
    fun withTxTimeout(v: Int) = withByte(TX_TIMEOUT_AT, v)
    fun withRxPpm(ppm: Int) = withByte(RX_PPM_AT, ppm)

    companion object {
        const val CALL_AT = 0
        const val CALL_LEN = 10
        const val REGION_AT = 71
        const val TZ_AT = 74
        const val CLOCK_AT = 75
        const val CLOCK_GPS_AT = 76
        const val UNITS_AT = 77
        const val LAYOUT_AT = 78
        const val THEME_AT = 79
        const val BT_AT = 89
        const val SAME_AT = 90
        const val FM_STEP_AT = 93
        const val FM_AGC_AT = 94
        const val FM_MONITOR_AT = 95
        const val FM_SLEEP_AT = 392
        const val TX_TIMEOUT_AT = 399
        /** M15 row 95: the receive correction byte, after the voice-filter byte at the record's end. */
        const val RX_PPM_AT = 441
        /** ssb::RX_PPM_MAX: the range the crystal can need. */
        const val RX_PPM_MAX = 50
        /** The first byte this class does not decode (home_ch ends here; xb follows). */
        const val MIN_LEN = 99

        val REGIONS = listOf(
            "United States", "Canada", "United Kingdom", "Europe",
            "Australia", "New Zealand", "Japan", "Other",
        )

        /** TIME_ZONES in crates/ferrite-app/src/settings.rs, in quarter hours. */
        val TIME_ZONES = listOf(
            -48, -44, -40, -38, -36, -32, -28, -24, -20, -16, -14, -12, -8, -4, 0, 4, 8, 12, 14, 16,
            18, 20, 22, 23, 24, 26, 28, 32, 35, 36, 38, 40, 42, 44, 48, 51, 52, 56,
        )

        /** Why the app does not send [call] as the radio's callsign, or null: one rule for the editor and the setup wizard. */
        fun callsignProblem(call: String): String? = when {
            call.length > CALL_LEN -> "A callsign holds at most $CALL_LEN characters."
            !call.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '/' } -> "A callsign holds letters, digits, - and /."
            else -> null
        }

        val CLOCKS = listOf("24 h", "12 h")
        val UNITS = listOf("Metric", "Imperial", "Nautical")
        val LAYOUTS = listOf("Watch", "Single + scope", "Watch + activity")
        /** FM_STEPS in crates/ferrite-app/src/settings.rs (0 2 5 1), the step's names. */
        val FM_STEPS = listOf("50 kHz", "100 kHz", "200 kHz")
        /** 0 2 5 2: 0 is Auto, 1-10 a fixed gain, as agc_text() names them. */
        val FM_AGC = listOf("Auto") + (1..10).map { "Fixed $it" }
        /** SLEEP_TIMES in crates/ferrite-app/src/settings.rs (0 2 5 4), in minutes. */
        val FM_SLEEP = listOf("Off", "15 min", "30 min", "45 min", "60 min", "90 min", "120 min")
        /** The 0 8 1 timeout in 30 s steps, stored 1-20, as the radio names them. */
        val TX_TIMEOUTS = (1..20).map { "${it * 30} s" }
        val THEMES = listOf(
            "Dark", "Daylight", "Night red", "Cyberpunk", "Green phosphor",
            "Amber", "Oldtimer", "Green LCD", "Custom",
        )

        fun parse(record: ByteArray): GeneralSettings {
            require(record.size >= MIN_LEN) { "a settings record holds at least $MIN_LEN bytes, not ${record.size}" }
            return GeneralSettings(record.copyOf())
        }
    }
}

private fun Byte.isAsciiUppercase() = this in 'A'.code.toByte()..'Z'.code.toByte()
private fun Byte.isAsciiDigit() = this in '0'.code.toByte()..'9'.code.toByte()
