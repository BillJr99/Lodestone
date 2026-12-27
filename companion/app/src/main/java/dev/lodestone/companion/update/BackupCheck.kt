// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import org.json.JSONObject
import java.security.MessageDigest


/*
 * The backup folder and firmware checks the PC tools already do, as plain functions so the unit tests need no
 * phone and no radio: every file tools/lodestone/backup.py's manifest lists is present, the right size and its
 * SHA-256 matches; calibration.bin is the copy of flash.bin's factory calibration sector 0x00F000-0x00FFFF; and
 * a firmware file is listed in SHA256SUMS and matches it. One problem string per failure, as verify_backup does.
 */

private const val CALIBRATION_START = 0x00F000
private const val CALIBRATION_END = 0x010000

fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** Problems with a backup folder. An empty list means it verifies. */
fun verifyBackup(files: Map<String, ByteArray>, manifestJson: String): List<String> {
    val manifest = try {
        JSONObject(manifestJson)
    } catch (e: Exception) {
        return listOf("manifest.json is not valid JSON")
    }
    if (manifest.optString("format") != "lodestone-backup") {
        return listOf("manifest.json is not a lodestone-backup (no \"format\": \"lodestone-backup\")")
    }
    val declared = manifest.optJSONObject("files") ?: return listOf("manifest.json lists no files")
    val problems = mutableListOf<String>()
    for (name in REQUIRED_BACKUP_FILES) {
        if (!declared.has(name)) problems.add("$name: not listed in the manifest")
        if (!files.containsKey(name)) problems.add("$name: missing")
    }
    for (name in declared.keys()) {
        val record = declared.optJSONObject(name)
        if (record == null) {
            problems.add("$name: malformed entry (not an object)")
            continue
        }
        val data = files[name]
        if (data == null) {
            if (name !in REQUIRED_BACKUP_FILES) problems.add("$name: missing")
            continue
        }
        val rawBytes = if (record.has("bytes") && !record.isNull("bytes")) record.opt("bytes") else null
        val bytes = when (rawBytes) {
            is Int -> rawBytes.toLong()
            is Long -> rawBytes
            else -> null
        }
        if (bytes == null || bytes < 0L) {
            problems.add("$name: manifest record has no valid integer bytes count")
        } else if (data.size.toLong() != bytes) {
            problems.add("$name: ${data.size} bytes, the manifest says $bytes")
        }
        val sha = record.optString("sha256", "")
        if (!SHA256_HEX.matches(sha)) {
            problems.add("$name: manifest record has no valid SHA-256")
        } else if (!sha.equals(sha256Hex(data), ignoreCase = true)) {
            problems.add("$name: SHA-256 differs from the manifest")
        }
    }
    val flash = files["flash.bin"]
    val calibration = files["calibration.bin"]
    if (flash != null && flash.size < CALIBRATION_END) {
        problems.add("flash.bin: ${flash.size} bytes, shorter than the 0x00F000-0x00FFFF calibration sector")
    }
    if (calibration != null) {
        if (calibration.size != CALIBRATION_END - CALIBRATION_START) {
            problems.add(
                "calibration.bin: ${calibration.size} bytes, expected ${CALIBRATION_END - CALIBRATION_START}",
            )
        }
        if (calibration.isNotEmpty() && (calibration.all { it == 0.toByte() } || calibration.all { it == 0xFF.toByte() })) {
            problems.add("calibration.bin: looks erased (all ${if (calibration[0] == 0.toByte()) "0x00" else "0xFF"})")
        }
        if (flash != null && flash.size >= CALIBRATION_END &&
            !calibration.contentEquals(flash.copyOfRange(CALIBRATION_START, CALIBRATION_END))
        ) {
            problems.add("calibration.bin: not flash.bin's calibration sector 0x00F000-0x00FFFF")
        }
    }
    return problems
}

/** The two files a restorable backup must always contain (tools/lodestone/restorable_backup.py). */
private val REQUIRED_BACKUP_FILES = listOf("flash.bin", "calibration.bin")

private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

/** Problems with a firmware file against a release's SHA256SUMS. An empty list means it verifies. */
fun verifyFfw(name: String, bytes: ByteArray, sha256sums: String): List<String> {
    val expected = parseSha256Sums(sha256sums)[name]
        ?: return listOf("$name is not listed in SHA256SUMS")
    if (!expected.equals(sha256Hex(bytes), ignoreCase = true)) {
        return listOf("$name does not match SHA256SUMS (a damaged or tampered download)")
    }
    return emptyList()
}
