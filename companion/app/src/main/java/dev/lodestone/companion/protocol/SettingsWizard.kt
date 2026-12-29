// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

/**
 * The setup wizard's settings record (the radio wizard's callsign and region steps, SETUP-2 and
 * SETUP-3): the callsign at bytes [0..10) and the region at byte 71 of the `what::SETTINGS`
 * record, as the radio's `persist!(Settings { callsign, owner, boot_card, region, ... })` order
 * has them (crates/ferrite-app/src/persist.rs; `Text<N>` saves N raw bytes).
 *
 * The radio applies a patched record as its own editors do (crates/ferrite-app/src/link.rs
 * `apply_settings`, LINK-5): a changed callsign sticks (uppercased); a changed region refuses the
 * whole record without Remote keys, and never changes with them (`keep_protected`). The wizard
 * therefore sends the region back unchanged and shows where to change it instead.
 */
object SettingsWizard {
    /** `what::SETTINGS` (crates/ferrite-core/src/link.rs `what`). */
    const val WHAT_SETTINGS = 1

    /** The callsign field: offset and length (SETUP-12, capitals). */
    const val CALLSIGN_OFFSET = 0
    const val CALLSIGN_LEN = 10

    /** The region field: offset (0 9 4, 0 = not chosen yet). */
    const val REGION_OFFSET = 71

    /** The regions as the radio's lists show them (crates/ferrite-app/src/settings.rs `REGION_LIST`). */
    val REGION_NAMES = listOf(
        "United States", "Canada", "United Kingdom", "Europe",
        "Australia", "New Zealand", "Japan", "Other",
    )

    /** A settings record that is too short to hold the region byte. */
    const val MIN_RECORD_LEN = REGION_OFFSET + 1
}

/** The wizard's callsign and region, as the settings record holds them. */
data class WizardSettings(val callsign: String, val region: Int)

/** The wizard save's outcome: the radio keeps only a matching read-back (LINK-5). */
sealed interface WizardSaveResult {
    data object Saved : WizardSaveResult
    data class Refused(val reason: String) : WizardSaveResult
    data class Failed(val reason: String) : WizardSaveResult
}

/** One request's answer: the status code and the bytes after the status. */
data class WizardAnswer(val status: Int, val data: ByteArray)

/**
 * The callsign and region out of a settings record, or null when the record is too short.
 */
fun SettingsWizard.parseSettingsRecord(bytes: ByteArray): WizardSettings? {
    if (bytes.size < SettingsWizard.MIN_RECORD_LEN) return null
    val name = String(bytes.copyOfRange(SettingsWizard.CALLSIGN_OFFSET, SettingsWizard.CALLSIGN_OFFSET + SettingsWizard.CALLSIGN_LEN), Charsets.US_ASCII)
    val region = bytes[SettingsWizard.REGION_OFFSET].toInt() and 0xFF
    return WizardSettings(name.trimEnd('\u0000'), region)
}

/** The callsign as the radio keeps it: capitals (SETUP-12), at most 10 bytes. */
fun SettingsWizard.normalizeCallsign(callsign: String): String =
    callsign.uppercase().take(SettingsWizard.CALLSIGN_LEN)

/**
 * The record with the callsign patched in (zero-padded); every other byte, including the region,
 * comes back unchanged so the radio never refuses the record for a field the wizard did not mean
 * to change.
 */
fun SettingsWizard.patchSettingsRecord(bytes: ByteArray, callsign: String): ByteArray {
    val out = bytes.copyOf()
    val name = normalizeCallsign(callsign).toByteArray(Charsets.US_ASCII).copyOf(SettingsWizard.CALLSIGN_LEN)
    name.copyInto(out, SettingsWizard.CALLSIGN_OFFSET)
    return out
}

/**
 * The wizard's load and save over windowed record frames (`READ`/`WRITE` opcodes, LINK-21): reads
 * page the record until the radio's total, writes send chunks and only a matching read-back counts
 * as saved.
 */
class SettingsWizardLink(
    private val exchange: suspend (op: Int, payload: ByteArray) -> WizardAnswer,
    private val window: Int = 64,
) {
    suspend fun load(): WizardSettings? {
        val record = readRawRecord() ?: return null
        return SettingsWizard.parseSettingsRecord(record)
    }

    /** The raw settings record, paged through windows until the radio's total. */
    suspend fun readRawRecord(): ByteArray? {
        val out = mutableListOf<Byte>()
        var total = -1
        var off = 0
        while (true) {
            val answer = exchange(Msg.READ, Requests.readRecord(SettingsWizard.WHAT_SETTINGS, 0, off, minOf(window, 255)))
            if (answer.status != Status.Ok.code) return null
            if (answer.data.size < 2) return null
            val r = Reader(answer.data)
            total = r.u16()
            val got = answer.data.copyOfRange(2, answer.data.size)
            if (off + got.size > total) return null
            if (got.isEmpty() && off < total) return null
            got.forEach { out.add(it) }
            if (off + got.size >= total) break
            off += got.size
            if (off > total || out.size > 4096) return null
        }
        return out.toByteArray()
    }

    suspend fun save(callsign: String, region: Int): WizardSaveResult {
        val current = readRawRecord() ?: return WizardSaveResult.Failed("The radio's settings could not be read; nothing was written.")
        val parsed = SettingsWizard.parseSettingsRecord(current)
            ?: return WizardSaveResult.Failed("The radio's settings record is too short; nothing was written.")
        if (region != parsed.region) {
            return WizardSaveResult.Refused("The region stays ${regionName(parsed.region)}; change it on the radio (menu 0 9 4). The callsign was not written either.")
        }
        GeneralSettings.callsignProblem(callsign)?.let { return WizardSaveResult.Refused("$it Nothing was written.") }
        val patched = SettingsWizard.patchSettingsRecord(current, callsign)
        val writeStatus = writeRecord(patched) ?: return WizardSaveResult.Failed("The callsign could not be written.")
        if (writeStatus != Status.Ok.code) {
            return WizardSaveResult.Refused("The radio refused the callsign (${Status.of(writeStatus)?.name ?: "status $writeStatus"}); nothing was written.")
        }
        val back = readRawRecord() ?: return WizardSaveResult.Failed("The callsign was written but could not be read back.")
        val verified = SettingsWizard.parseSettingsRecord(back)
        if (verified?.callsign != SettingsWizard.normalizeCallsign(callsign)) {
            return WizardSaveResult.Failed("The radio's settings read back does not match what was written. Check them on the radio.")
        }
        return WizardSaveResult.Saved
    }

    private suspend fun writeRecord(record: ByteArray): Int? {
        var off = 0
        while (off < record.size) {
            val end = minOf(record.size, off + window)
            val answer = exchange(Msg.WRITE, Requests.writeRecord(SettingsWizard.WHAT_SETTINGS, 0, off, record.size, record.copyOfRange(off, end)))
            if (answer.status != Status.Ok.code) return answer.status
            off = end
        }
        return Status.Ok.code
    }

    private fun regionName(region: Int): String =
        if (region in 1..SettingsWizard.REGION_NAMES.size) SettingsWizard.REGION_NAMES[region - 1]
        else "unset"
}
