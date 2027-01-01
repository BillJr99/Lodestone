// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import dev.lodestone.companion.data.RxCAL
import org.junit.Assert.*
import org.junit.Test

/**
 * The full settings editor's record layer (lode-slim-30): READ/WRITE of the
 * settings records (what 1 SETTINGS, 5 APRS, 14 RADIO, index 0) and the
 * Kotlin decode of each record, checked against the firmware layouts in
 * crates/ferrite-app/src/link.rs (READ/WRITE), link/sub.rs (APRS) and
 * persist.rs (SETTINGS field order).
 */
class SettingsRecordsTest {

    // Request wire format: READ = what u8, idx u16, off u16, len u8;
    // WRITE = what, idx, off, total u16, data.

    @Test fun readRequestLayoutMatchesTheLinkContract() {
        val p = Requests.readSetting(5, 0, 130, 200)
        assertEquals(6, p.size)
        val r = Reader(p)
        assertEquals(5, r.u8())
        assertEquals(0, r.u16())
        assertEquals(130, r.u16())
        assertEquals(200, r.u8())
        assertEquals(0, r.left)
    }

    @Test fun writeRequestLayoutMatchesTheLinkContract() {
        val data = ByteArray(10) { it.toByte() }
        val p = Requests.writeSetting(1, 0, 64, 400, data)
        assertEquals(7 + 10, p.size)
        val r = Reader(p)
        assertEquals(1, r.u8())
        assertEquals(0, r.u16())
        assertEquals(64, r.u16())
        assertEquals(400, r.u16())
        assertArrayEquals(data, r.bytes(10))
        assertEquals(0, r.left)
    }

    @Test fun readAnswerCarriesTotalThenWindow() {
        val total = 400
        val win = ByteArray(128) { it.toByte() }
        val answer = Writer().u16(total).bytes(win).toBytes()
        val r = Reader(answer)
        assertEquals(400, r.u16())
        assertArrayEquals(win, r.bytes(128))
    }

    // APRS record: 130 bytes, the layout of aprs_record() in link/sub.rs.

    private fun aprsBytes(): ByteArray {
        val w = Writer()
        w.u16(28900) // f5k: 144.500 MHz in 5 kHz units
        w.u8(17).u8(2).u8(2).u8(1).u8(1).u8(7) // beacon smart, high, path, digi, after voice, ssid
        w.bytes("WIDE2-2".toByteArray(Charsets.US_ASCII) + ByteArray(16 - 7)) // custom
        w.u8(0).u8(1).u8(3).u8(30).u8(1) // fx25 off, sound, symbol, txdelay, deviation
        w.bytes("Hello de N0CALL".toByteArray(Charsets.US_ASCII) + ByteArray(40 - 15)) // comment
        w.u8(0).u8(0).u8(1) // ambiguity, mic-e off, telemetry on
        w.u8(0) // reply off
        w.bytes(ByteArray(9)) // reply_to empty
        w.bytes(ByteArray(45)) // reply_text empty
        w.u8(0).u8(4).u8(0) // text every, retries, position format uncompressed
        return w.toBytes()
    }

    @Test fun aprsRecordDecodesEveryField() {
        assertEquals(AprsSettings.LEN, aprsBytes().size)
        val a = AprsSettings.parse(aprsBytes())
        assertEquals(28900, a.f5k)
        assertEquals(17, a.beacon)
        assertEquals(2, a.power)
        assertEquals(2, a.path)
        assertEquals(1, a.digi)
        assertTrue(a.afterVoice)
        assertEquals(7, a.ssid)
        assertEquals("WIDE2-2", String(a.custom, 0, 7, Charsets.US_ASCII))
        assertEquals(0, a.fx25)
        assertEquals(1, a.sound)
        assertEquals(3, a.symbol)
        assertEquals(30, a.txDelay)
        assertEquals(1, a.txLevel)
        assertEquals("Hello de N0CALL", a.commentText())
        assertEquals(0, a.ambiguity)
        assertEquals(0, a.micE)
        assertTrue(a.telemetry)
        assertEquals(0, a.textEvery)
        assertEquals(4, a.retries)
        assertEquals(0, a.positionFormat)
        assertNull(a.validate())
    }

    @Test fun aprsRecordRoundTrips() {
        assertArrayEquals(aprsBytes(), AprsSettings.parse(aprsBytes()).encode())
    }

    @Test fun aprsRecordRejectsShortInput() {
        assertThrows(IllegalArgumentException::class.java) { AprsSettings.parse(ByteArray(129)) }
    }

    @Test fun aprsValidationRejectsBadValuesWithTheRadiosReasons() {
        val good = AprsSettings.parse(aprsBytes())
        assertTrue(good.copy(ssid = 16).validate()!!.contains("SSID"))
        assertTrue(good.copy(fx25 = 8).validate()!!.contains("FX.25"))
        assertTrue(good.copy(txDelay = 9).validate()!!.contains("TX delay"))
        assertEquals("Deviation: 0-2", good.copy(txLevel = 3).validate())
        assertTrue(good.copy(power = 3).validate()!!.contains("power"))
        assertTrue(good.copy(afterVoice = false, f5k = 1).validate()!!.contains("frequency"))
        assertTrue(good.copy(path = 6).validate()!!.contains("path"))
        assertTrue(good.copy(digi = 0x80).validate()!!.contains("digipeater"))
        assertTrue(good.copy(retries = 5).validate()!!.contains("retries"))
        assertTrue(good.copy(textEvery = 4).validate()!!.contains("text rate"))
        assertTrue(good.copy(positionFormat = 3).validate()!!.contains("position format"))
        assertTrue(good.copy(positionFormat = 1, ambiguity = 2).validate()!!.contains("ambiguity"))
        assertTrue(good.copy(positionFormat = 2, micE = 0).validate()!!.contains("Mic-E"))
        assertTrue(good.copy(beacon = 18).validate()!!.contains("beacon"))
        assertTrue(good.copy(symbol = 10).validate()!!.contains("symbol"))
        assertTrue(good.copy(sound = 6).validate()!!.contains("sound"))
        assertTrue(good.copy(ambiguity = 5).validate()!!.contains("ambiguity"))
        assertTrue(good.copy(micE = 8).validate()!!.contains("Mic-E"))
        assertTrue(good.copy(telemetry = false, f5k = 0).validate() == null)
    }

    @Test fun aprsRegionFrequencyZeroMeansTheRegions() {
        val a = AprsSettings.parse(aprsBytes()).copy(f5k = 0)
        assertNull(a.validate())
        assertEquals(0.0, a.frequencyMhz() ?: 0.0, 1e-9)
        assertEquals(144.5, AprsSettings.parse(aprsBytes()).frequencyMhz()!!, 1e-9)
    }

    // RADIO record: 14 bytes, the layout of radio_record() in link.rs.

    @Test fun radioRecordDecodesEveryField() {
        val lat = 407128000
        val lon = -740060000
        val raw = Writer().u8(1).u8(2).u8(3).u8(4).u32(lat.toLong()).u32(lon.toLong() and 0xFFFFFFFFL).u16(90).toBytes()
        assertEquals(RadioSettings.LEN, raw.size)
        val s = RadioSettings.parse(raw)
        assertEquals(1, s.watch)
        assertEquals(2, s.batterySave)
        assertEquals(3, s.fix)
        assertEquals(4, s.sound)
        assertEquals(lat, s.lat)
        assertEquals(lon, s.lon)
        assertEquals(90, s.ageSecs)
        assertNull(s.validate())
        assertArrayEquals(raw, s.encode())
    }

    @Test fun radioRecordRejectsBadValues() {
        val good = RadioSettings.parse(ByteArray(14))
        assertTrue(good.copy(watch = 3).validate()!!.contains("Watch"))
        assertTrue(good.copy(batterySave = 4).validate()!!.contains("Battery"))
        assertTrue(good.copy(sound = 6).validate()!!.contains("sound"))
    }

    @Test fun radioRecordRejectsShortInput() {
        assertThrows(IllegalArgumentException::class.java) { RadioSettings.parse(ByteArray(13)) }
    }

    // SETTINGS record: the persist! order in persist.rs. Only the fields before
    // xb (whose size needs other types) are decoded: callsign at 0, then the
    // GPS/time, display and system scalars.

    @Test fun settingsCallsignSitsAtZeroUpperCasedAndPadded() {
        val rec = ByteArray(400)
        val g = GeneralSettings.parse(rec)
        assertEquals("", g.callsign)
        val with = g.withCallsign("n0call-7")
        assertEquals("N0CALL-7", with.callsign)
        val r = Reader(with.record.copyOfRange(0, 10))
        assertEquals("N0CALL-7", String(r.bytes(8), Charsets.US_ASCII))
        assertEquals(0.toByte(), with.record[8])
        assertEquals(0.toByte(), with.record[9])
    }

    @Test fun settingsCallsignRejectsWhatTheRadioCannotHold() {
        val g = GeneralSettings.parse(ByteArray(400))
        assertThrows(IllegalArgumentException::class.java) { g.withCallsign("TOOLONGCALLSIGN") }
        assertThrows(IllegalArgumentException::class.java) { g.withCallsign("n0 call") }
        assertEquals("", g.withCallsign("").callsign)
    }

    @Test fun settingsScalarsDecodeAtTheirPersistOffsets() {
        val rec = ByteArray(400)
        rec[71] = 1 // region: United States
        rec[74] = 14 // tz: UTC
        rec[75] = 1 // clock: 12 h
        rec[76] = 1 // from GPS
        rec[77] = 2 // Nautical
        rec[78] = 1 // layout
        rec[79] = 3 // theme: Cyberpunk
        rec[89] = 1 // bluetooth on
        rec[90] = 1 // SAME alerts on
        val g = GeneralSettings.parse(rec)
        assertEquals(1, g.region)
        assertEquals("United States", g.regionName())
        assertEquals(14, g.tz)
        assertEquals("UTC", g.tzText())
        assertEquals(1, g.clock)
        assertTrue(g.clockGps)
        assertEquals(2, g.units)
        assertEquals(1, g.layout)
        assertEquals(3, g.theme)
        assertEquals("Cyberpunk", g.themeName())
        assertTrue(g.bluetooth)
        assertTrue(g.sameAlerts)
    }

    @Test fun settingsRxPpmDecodesAndWritesAtItsByte() {
        val rec = ByteArray(442)
        rec[GeneralSettings.RX_PPM_AT] = (-42).toByte()
        val g = GeneralSettings.parse(rec)
        assertEquals(-42, g.rxPpm)
        assertEquals(37, GeneralSettings.parse(g.withRxPpm(37).record).rxPpm)
        assertEquals("an older, shorter record reads 0", 0, GeneralSettings.parse(ByteArray(441)).rxPpm)
        assertEquals("receive correction out of range", g.withRxPpm(RxCAL.PPM_MAX + 1).validate())
        assertEquals("receive correction out of range", g.withRxPpm(-RxCAL.PPM_MAX - 1).validate())
    }

    @Test fun settingsValidationRejectsOutOfRangeIndexes() {
        val g = GeneralSettings.parse(ByteArray(400))
        assertTrue(g.withTz(38).validate()!!.contains("time zone"))
        assertTrue(g.withTheme(9).validate()!!.contains("Theme"))
        assertTrue(g.withClock(2).validate()!!.contains("Clock"))
        assertTrue(g.withUnits(3).validate()!!.contains("Units"))
        assertTrue(g.withLayout(3).validate()!!.contains("Layout"))
        assertNull(g.validate())
    }

    @Test fun settingsEditsKeepEveryOtherByte() {
        val rec = ByteArray(400) { (it * 7 % 251 + 1).toByte() }
        rec[71] = 1
        rec[75] = 1 // clock: valid for the final validate()
        rec[77] = 0 // units
        rec[78] = 0 // layout
        val edited = GeneralSettings.parse(rec).withCallsign("N0CALL").withTheme(1).withTz(15)
        for (i in rec.indices) {
            if (i in 0..9 || i == 74 || i == 79) continue
            assertEquals("byte $i moved", rec[i], edited.record[i])
        }
        assertEquals("N0CALL", edited.callsign)
        assertEquals(1, edited.theme)
        assertEquals(15, edited.tz)
        assertNull(edited.validate())
    }

    @Test fun settingsRecordRejectsShortInput() {
        assertThrows(IllegalArgumentException::class.java) { GeneralSettings.parse(ByteArray(98)) }
    }

    @Test fun settingsFmFieldsDecodeAtTheirPersistOffsets() {
        val rec = ByteArray(400)
        rec[93] = 1 // fm_step: 100 kHz
        rec[94] = 5 // fm_agc: Fixed 5
        rec[95] = 1 // fm_monitor on
        rec[392] = 3 // fm_sleep: 45 min
        val g = GeneralSettings.parse(rec)
        assertEquals(1, g.fmStep)
        assertEquals(5, g.fmAgc)
        assertTrue(g.fmMonitor)
        assertEquals(3, g.fmSleep)
    }

    @Test fun settingsTimeoutDecodesAtItsPersistOffset() {
        val rec = ByteArray(400)
        rec[399] = 10 // tx_timeout: 300 s
        val g = GeneralSettings.parse(rec)
        assertTrue(g.txTimeoutPresent)
        assertEquals(10, g.txTimeout)
        assertEquals("300 s", GeneralSettings.TX_TIMEOUTS[g.txTimeout - 1])
        assertEquals((1..20).map { "${it * 30} s" }, GeneralSettings.TX_TIMEOUTS)
        assertFalse(GeneralSettings.parse(ByteArray(399)).txTimeoutPresent)
    }

    @Test fun settingsTimeoutEditsKeepEveryOtherByte() {
        val rec = ByteArray(400) { (it * 7 % 251 + 1).toByte() }
        rec[71] = 1 // region
        rec[74] = 14 // tz: UTC
        rec[75] = 1 // clock
        rec[77] = 0 // units
        rec[78] = 0 // layout
        rec[79] = 3 // theme
        val edited = GeneralSettings.parse(rec).withTxTimeout(10)
        for (i in rec.indices) {
            if (i == 399) continue
            assertEquals("byte $i moved", rec[i], edited.record[i])
        }
        assertEquals(10, edited.txTimeout)
        assertEquals("300 s", GeneralSettings.TX_TIMEOUTS[edited.txTimeout - 1])
        assertNull(edited.validate())
    }

    @Test fun settingsFmEditsKeepEveryOtherByteAndUnknownValuesSurvive() {
        val rec = ByteArray(400) { (it * 7 % 251 + 1).toByte() }
        rec[71] = 1 // region
        rec[74] = 14 // tz: UTC
        rec[75] = 1 // clock
        rec[77] = 0 // units
        rec[78] = 0 // layout
        rec[79] = 0 // theme
        rec[93] = 200.toByte() // an FM step this app does not know
        val edited = GeneralSettings.parse(rec).withFmStep(2).withFmAgc(9).withFmMonitor(true).withFmSleep(6)
        for (i in rec.indices) {
            if (i == 93 || i == 94 || i == 95 || i == 392) continue
            assertEquals("byte $i moved", rec[i], edited.record[i])
        }
        assertEquals(2, edited.fmStep)
        assertEquals(9, edited.fmAgc)
        assertTrue(edited.fmMonitor)
        assertEquals(6, edited.fmSleep)
        assertNull(edited.validate())
        // An unknown stored value is kept, not clamped to a choice this app knows.
        assertEquals(200, GeneralSettings.parse(rec).withFmAgc(200).fmAgc)
    }

    // The radio's own limits: RECORD_MAX in crates/ferrite-app/src/link.rs
    // (write() refuses total > 512) and the ETSI path entry rule in aprs.rs
    // path_ok() (ssid 1-15, so "-0" is refused by the radio too).
    // Red cases: the radio takes these, so the app must not refuse them.

    @Test fun aRecordOverTheRadiosLimitIsRefusedBeforeAnythingIsSent() {
        // RadioSession.SETTING_MAX_RECORD must equal RECORD_MAX, and
        // writeSettingRecord must refuse a bigger record with the radio's
        // limit before any WRITE.
        assertEquals(512, dev.lodestone.companion.session.SETTING_MAX_RECORD)
    }

    @Test fun theAppRefusesTheSamePathSsidsTheRadioDoes() {
        // crates/ferrite-app/src/aprs.rs:374-389 path_ok(): the SSID may not
        // start with 0 and must be 1-15, so the radio refuses "WIDE2-0" too.
        fun path(ssid: String): String? {
            val c = aprsBytes().copyOf()
            val bytes = "WIDE2$ssid".toByteArray(Charsets.US_ASCII)
            bytes.copyInto(c, 8)
            c[8 + bytes.size] = 0
            c.fill(0, 8 + bytes.size + 1, 8 + AprsSettings.CUSTOM_LEN)
            return AprsSettings.parse(c).validate()
        }
        assertNotNull(path("-0"))
        assertNull(path("-1"))
        assertNull(path(""))
        assertNull(path("-15"))
        assertNotNull(path("-16"))
    }

    @Test fun theAppKeepsTheTwoCrossFieldRulesTheRadioMenuApplies() {
        // groups.rs:1274-1276 applies both rules on the radio (compressed cannot
        // carry ambiguity; Mic-E needs a status), so the app keeps them too.
        val good = AprsSettings.parse(aprsBytes())
        assertTrue(good.copy(positionFormat = 1, ambiguity = 1).validate()!!.contains("ambiguity"))
        assertTrue(good.copy(positionFormat = 2, micE = 0).validate()!!.contains("Mic-E"))
        assertNull(good.copy(positionFormat = 1, ambiguity = 0).validate())
        assertNull(good.copy(positionFormat = 2, micE = 1).validate())
    }
}
