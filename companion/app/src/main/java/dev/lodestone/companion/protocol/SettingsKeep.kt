// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

/**
 * What the radio does with a settings record it is sent, so a save or a restore can tell "the radio keeps this as it
 * should" from "this did not arrive". The rules are the firmware's: `apply_settings`, `keep_protected`, `radio_record`
 * and `radio_apply` in crates/ferrite-app/src/link.rs, `aprs_apply` in crates/ferrite-app/src/link/sub.rs.
 *
 * A record only ever grows at its end, so the bytes an older, shorter record has mean the same in a newer one.
 */
object SettingsKeep {
    /** Bytes of the SETTINGS record the radio never takes over the link, with the name a person knows them by. */
    private class Kept(val at: Int, val len: Int, val name: String?)

    // The offsets are checked against the firmware by `settings_record_offsets_the_companion_uses`
    // (crates/ferrite-app/src/link/tests.rs).
    private const val EXTEND_TX_AT = 72
    private const val CABLE_PORT_AT = 251
    private const val KISS_PORT_AT = 375
    private const val LPM_AT = 306
    private const val LPM_BELOW_AT = 307
    private const val LPM_AUTO = 2
    const val SCAN_TX_AT = 345
    const val SCAN_TX_BIT = 1 shl 4
    const val VOX_AT = 389
    const val REMOTE_KEYS_AT = 436
    /** The SETTINGS record's length in the firmware this app ships with. */
    const val SETTINGS_LEN = 441

    private val kept = listOf(
        Kept(GeneralSettings.REGION_AT, 1, "region"),
        Kept(EXTEND_TX_AT, 2, "Extend TX"),
        Kept(80, 9, "PIN lock"), // mode, PIN, length, misses, wait: the PIN itself always reads as zeros
        Kept(96, 1, null), // setup has finished
        Kept(CABLE_PORT_AT, 1, "cable port"),
        Kept(308, 30, null), // spare, written back as zeros
        Kept(KISS_PORT_AT, 1, "KISS port"),
        Kept(397, 1, null), // spare
        Kept(402, 1, null), // spare
        Kept(REMOTE_KEYS_AT, 1, "Remote keys"),
    )

    /** In the RADIO record only Watch, Battery Save and the message sound are settings; the rest is the live position. */
    private val RADIO_TAKEN = listOf(0, 1, 3)

    private const val F5K_AT = 0
    private const val REPLY_TO_AT = 73
    private const val BEACON_AT = 2
    private const val DIGI_AT = 5
    private const val AFTER_VOICE_AT = 6

    private fun ByteArray.u8(at: Int): Int = getOrNull(at)?.let { it.toInt() and 0xFF } ?: 0

    private fun ByteArray.copyFrom(other: ByteArray, at: Int, len: Int) {
        for (i in at until minOf(at + len, size)) this[i] = other.getOrElse(i) { 0 }
    }

    /** Whether the radio holding [settings] lets the link arm transmit; [fallback] when the record is too short to say. */
    fun remoteKeys(settings: ByteArray, fallback: Boolean): Boolean =
        if (settings.size > REMOTE_KEYS_AT) settings.u8(REMOTE_KEYS_AT) != 0 else fallback

    fun region(settings: ByteArray): Int = settings.u8(GeneralSettings.REGION_AT)

    /**
     * The record to send so that the radio holding [now] gets everything [saved] has: as long as the radio's own, so a
     * setting that is newer than the snapshot keeps its value, and with the fields the radio never takes left as they
     * are, so none of them gets the whole record refused.
     */
    fun merged(what: Int, saved: ByteArray, now: ByteArray): ByteArray {
        val next = now.copyOf()
        saved.copyInto(next, 0, 0, minOf(saved.size, now.size))
        if (what == SettingWhat.SETTINGS) {
            for (k in kept) next.copyFrom(now, k.at, k.len)
            if (startsLowPower(saved, now)) next.copyFrom(now, LPM_AT, 2)
        }
        return next
    }

    /**
     * Whether the Low Power Mode of [saved] (off, on, or Auto below a battery level) could put the radio holding [now]
     * into it. The mode turns Bluetooth off, which ends the link with the rest of a restore still to go.
     */
    private fun startsLowPower(saved: ByteArray, now: ByteArray): Boolean {
        val mode = saved.u8(LPM_AT)
        return mode != 0 && (mode != now.u8(LPM_AT) || mode == LPM_AUTO && saved.u8(LPM_BELOW_AT) > now.u8(LPM_BELOW_AT))
    }

    /** The digipeater byte of an APRS record. */
    fun digi(aprs: ByteArray): Int = aprs.u8(DIGI_AT)

    fun withDigi(aprs: ByteArray, digi: Int): ByteArray = aprs.copyOf().also { if (it.size > DIGI_AT) it[DIGI_AT] = digi.toByte() }

    /** The settings in [saved] that differ from [now] and that [merged] leaves as they are. */
    fun keptOnRadio(saved: ByteArray, now: ByteArray): List<String> = kept.filter { k ->
        k.name != null && (k.at until minOf(k.at + k.len, saved.size, now.size)).any { saved[it] != now[it] }
    }.mapNotNull { it.name } + listOfNotNull("Low Power Mode".takeIf { startsLowPower(saved, now) })

    /** Why the radio holding [now] would refuse [next] (from [merged]), or null. */
    fun refusal(what: Int, next: ByteArray, now: ByteArray, remoteKeys: Boolean): String? {
        fun turnsOn(at: Int, bits: Int) = next.u8(at) and now.u8(at).inv() and bits != 0
        val arms = when (what) {
            SettingWhat.SETTINGS -> listOfNotNull(
                "VOX".takeIf { next.u8(VOX_AT) != 0 && now.u8(VOX_AT) == 0 },
                "transmit while scanning".takeIf { turnsOn(SCAN_TX_AT, SCAN_TX_BIT) },
            )
            SettingWhat.APRS -> listOfNotNull(
                "the beacon".takeIf { next.u8(BEACON_AT) and 0x7F != 0 && now.u8(BEACON_AT) and 0x7F == 0 },
                "beacon after voice".takeIf { next.u8(AFTER_VOICE_AT) != 0 && now.u8(AFTER_VOICE_AT) == 0 },
                "the digipeater".takeIf { turnsOn(DIGI_AT, 3) },
            )
            else -> emptyList()
        }
        if (arms.isNotEmpty() && !remoteKeys) {
            return "it would turn on ${arms.joinToString(" and ")}, and the radio takes that only with Remote keys on (MENU 0 9 2 5)"
        }
        return when {
            what == SettingWhat.APRS && next.size >= AprsSettings.LEN ->
                runCatching { AprsSettings.parse(next.copyOf(AprsSettings.LEN)).validate() }.getOrElse { it.message }
            what == SettingWhat.RADIO && next.size >= RadioSettings.LEN -> RadioSettings.parse(next.copyOf(RadioSettings.LEN)).validate()
            else -> null
        }
    }

    /** [record] with what is not a setting, or not the link's to change, blanked. */
    private fun compared(what: Int, record: ByteArray): ByteArray {
        val out = record.copyOf()
        when (what) {
            SettingWhat.SETTINGS -> for (k in kept) for (i in k.at until minOf(k.at + k.len, out.size)) out[i] = 0
            SettingWhat.RADIO -> for (i in out.indices) if (i !in RADIO_TAKEN) out[i] = 0
        }
        return out
    }

    /** [sent] as the radio stores it: each field it rewrites, on its own, so several at once are still understood. */
    private fun stored(what: Int, sent: ByteArray, region: Int?): ByteArray {
        val out = sent.copyOf()
        when (what) {
            SettingWhat.SETTINGS -> for (i in 0 until minOf(GeneralSettings.CALL_LEN, out.size)) {
                if (out[i] in 'a'.code.toByte()..'z'.code.toByte()) out[i] = (out[i] - 32).toByte() // LINK-26: capitals
            }
            SettingWhat.APRS -> {
                // The region's own frequency is kept as 0, "the region's".
                if (out.size >= 2 && (out.u8(F5K_AT) or (out.u8(F5K_AT + 1) shl 8)) == regionF5k(region)) out.fill(0, F5K_AT, F5K_AT + 2)
                // An empty "reply to" is kept as *, everyone.
                val end = REPLY_TO_AT + AprsSettings.REPLY_TO_LEN
                if (out.size >= end && (REPLY_TO_AT until end).all { out[it] == 0.toByte() }) out[REPLY_TO_AT] = '*'.code.toByte()
            }
        }
        return out
    }

    /** Whether [back], read after [sent] was written, is what the radio should hold now. */
    fun matches(what: Int, sent: ByteArray, back: ByteArray, region: Int?): Boolean {
        if (sent.size != back.size) return false
        val held = compared(what, back)
        return held.contentEquals(compared(what, sent)) || held.contentEquals(compared(what, stored(what, sent, region)))
    }

    /** Whether two reads of a record hold the same settings: the live position and settings only one has do not count. */
    fun sameSettings(what: Int, a: ByteArray, b: ByteArray): Boolean {
        val n = minOf(a.size, b.size)
        fun view(r: ByteArray) = r.copyOf(n).also { out ->
            if (what == SettingWhat.RADIO) for (i in out.indices) if (i !in RADIO_TAKEN) out[i] = 0
            if (what == SettingWhat.SETTINGS) for (k in kept) if (k.name == null) for (i in k.at until minOf(k.at + k.len, n)) out[i] = 0
        }
        return view(a).contentEquals(view(b))
    }

    /** The region's own APRS frequency in 5 kHz units (`region_freq`, crates/ferrite-app/src/aprs.rs). */
    fun regionF5k(region: Int?): Int = when (region) {
        3, 4 -> 28_960 // 144.800
        5 -> 29_035 // 145.175
        6 -> 28_915 // 144.575
        7 -> 28_928 // 144.640
        else -> 28_878 // 144.390
    }
}
