// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * The backup folder and firmware checks, with synthetic bytes only: no radio data, no real device. The rules are
 * the PC installer's (tools/lodestone/backup.py and lodestone-install.py check_sums): every file the manifest
 * lists is present, the right size, and its SHA-256 matches, and calibration.bin is the copy of flash.bin's
 * factory calibration sector 0x00F000-0x00FFFF.
 */
class BackupCheckTest {
    private fun flash(): ByteArray = ByteArray(0x10000) { i -> ((i * 31 + i / 251) and 0xFF).toByte() }
    private fun calibration(flash: ByteArray): ByteArray = flash.copyOfRange(0xF000, 0x10000)
    private fun manifest(files: Map<String, ByteArray>): String =
        files.entries.joinToString(",", "\"files\":{", "}") { (n, d) ->
            "\"$n\":{\"bytes\":${d.size},\"sha256\":\"${sha256Hex(d)}\"}"
        }.let { "{\"format\":\"lodestone-backup\",\"version\":1,$it}" }

    @Test fun goodBackupPasses() {
        val f = flash(); val c = calibration(f)
        val files = mapOf("flash.bin" to f, "calibration.bin" to c)
        assertEquals(emptyList<String>(), verifyBackup(files, manifest(files)))
        val sums = sha256Hex(f) + "  lodestone-1.0.0-rx.ffw\n"
        assertEquals(emptyList<String>(), verifyFfw("lodestone-1.0.0-rx.ffw", f, sums))
    }

    @Test fun flippedCalibrationByteFails() {
        val f = flash(); val c = calibration(f)
        val flipped = c.copyOf(); flipped[0] = (flipped[0] + 1).toByte()
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to flipped))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to flipped), m)
        assertTrue(p.any { it.contains("calibration.bin") && it.contains("0x00F000-0x00FFFF") })
    }

    @Test fun manifestShaMismatchFails() {
        val f = flash(); val c = calibration(f)
        val damaged = f.copyOf(); damaged[0] = (damaged[0] + 1).toByte()
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to damaged, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("flash.bin") && it.contains("SHA-256") })
    }

    @Test fun manifestSizeMismatchFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f + f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("flash.bin") && it.contains("bytes") })
    }

    @Test fun missingCalibrationFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f), m)
        assertTrue(p.any { it.contains("calibration.bin") && it.contains("missing") })
    }

    @Test fun ffwNotInSumsFails() {
        val p = verifyFfw("lodestone-9.9.9-rx.ffw", ByteArray(10), sha256Hex(flash()) + "  lodestone-1.0.0-rx.ffw\n")
        assertTrue(p.any { it.contains("not listed in SHA256SUMS") })
    }

    @Test fun ffwHashMismatchFails() {
        val p = verifyFfw("lodestone-1.0.0-rx.ffw", ByteArray(8), sha256Hex(flash()) + "  lodestone-1.0.0-rx.ffw\n")
        assertTrue(p.any { it.contains("does not match SHA256SUMS") })
    }

    // Fix round 1 review findings, red-first.

    @Test fun manifestMissingCalibrationDeclarationFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("calibration.bin") })
    }

    @Test fun manifestMissingFlashDeclarationFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("flash.bin") })
    }

    @Test fun declaredFileWithNoRecordObjectFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
            .replace("\"calibration.bin\":{\"bytes\":${c.size},\"sha256\":\"${sha256Hex(c)}\"}", "\"calibration.bin\":null")
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("calibration.bin") })
    }

    @Test fun declaredFileWithoutBytesFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
            .replace("\"calibration.bin\":{\"bytes\":${c.size},", "\"calibration.bin\":{")
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("calibration.bin") && it.contains("bytes") })
    }

    @Test fun declaredFileWithoutShaFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
            .replace(",\"sha256\":\"${sha256Hex(c)}\"}", "}")
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("calibration.bin") && it.contains("SHA-256") })
    }

    @Test fun truncatedFlashReportsAProblem() {
        val f = ByteArray(0x8000) { i -> ((i * 31 + i / 251) and 0xFF).toByte() }
        val c = ByteArray(0x1000) { 0 }
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue("truncated flash must be reported: $p", p.any { it.contains("flash.bin") })
    }

    @Test fun calibrationWithTheWrongSizeFails() {
        val f = flash(); val c = ByteArray(0x800) { 0x2E }
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("calibration.bin") })
    }

    @Test fun manifestWithoutTheLodestoneFormatFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c)).replace("\"format\":\"lodestone-backup\",", "")
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue(p.any { it.contains("format") })
    }

    @Test fun erasedCalibrationSectorFailsWhenAllZeros() {
        val f = flash()
        val c = ByteArray(0x1000) { 0 }
        f.fill(0.toByte(), 0xF000, 0x10000)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue("all-zero calibration must be rejected: $p", p.any { it.contains("calibration.bin") && it.contains("erased") })
    }

    @Test fun erasedCalibrationSectorFailsWhenAllOnes() {
        val f = flash()
        val c = ByteArray(0x1000) { 0xFF.toByte() }
        for (i in 0xF000 until 0x10000) f[i] = 0xFF.toByte()
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue("all-ones calibration must be rejected: $p", p.any { it.contains("calibration.bin") && it.contains("erased") })
    }

    @Test fun emptyCalibrationReportsWrongSizeWithoutThrowing() {
        val f = flash()
        val c = ByteArray(0)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue("empty calibration must report wrong size: $p", p.any { it.contains("calibration.bin") && it.contains("expected") })
    }

    @Test fun missingExtraDeclaredFileFails() {
        val f = flash(); val c = calibration(f)
        val m = manifest(mapOf("flash.bin" to f, "calibration.bin" to c, "mcu.bin" to ByteArray(16) { 1 }))
        val p = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), m)
        assertTrue("missing declared file must be reported: $p", p.any { it.contains("mcu.bin") && it.contains("missing") })
    }

    @Test fun fractionalOrNonIntegerBytesCountFails() {
        val f = flash(); val c = calibration(f)
        val base = manifest(mapOf("flash.bin" to f, "calibration.bin" to c))
        val fractional = base.replace("\"calibration.bin\":{\"bytes\":${c.size},", "\"calibration.bin\":{\"bytes\":${c.size}.5,")
        val pFrac = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), fractional)
        assertTrue("fractional bytes count must fail: $pFrac", pFrac.any { it.contains("calibration.bin") && it.contains("bytes") })

        val stringCount = base.replace("\"calibration.bin\":{\"bytes\":${c.size},", "\"calibration.bin\":{\"bytes\":\"${c.size}\",")
        val pStr = verifyBackup(mapOf("flash.bin" to f, "calibration.bin" to c), stringCount)
        assertTrue("string bytes count must fail: $pStr", pStr.any { it.contains("calibration.bin") && it.contains("bytes") })
    }
}
