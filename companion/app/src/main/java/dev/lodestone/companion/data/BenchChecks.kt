// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.math.BigInteger

/** What the user recorded for one bench check. */
enum class BenchMark(val word: String) {
    Unrun("UNRUN"),
    Pass("PASS"),
    Fail("FAIL"),
    Skip("SKIP"),
    /** A recovery check whose result could not be determined: distinct from Unrun, which means not attempted. */
    Unknown("UNKNOWN"),
}

/** One check's mark, its recorded seconds, the running manual timer, the free note, the readbacks around it, and the redacted evidence shown with it. */
data class BenchCaseState(
    val mark: BenchMark = BenchMark.Unrun,
    val seconds: Long = 0L,
    val startedAt: Long? = null,
    val evidence: String = "",
    val note: String = "",
    /** The `bench`/`ui radio` readback captured before the check, or "unknown". */
    val before: String = "",
    /** The readback captured after the check, or "unknown". */
    val after: String = "",
)

/**
 * One hardware check from the bench list. [needsTx] checks key the transmitter, so they are done by hand into a dummy
 * load with power set low; the app never keys the radio for them.
 */
data class BenchCheck(val id: String, val title: String, val needsTx: Boolean, val steps: String, val pass: String)

/** The one safety line every transmit check shows first, in the app card and in the saved and shared report. */
const val TX_SAFETY = "Transmits. Rated dummy load, never an antenna. Power Low first."

/** The 18 radio-side bench checks (docs/lodestone/BENCH-TESTS.md lists the same checks). */
val benchChecks: List<BenchCheck> = listOf(
    BenchCheck("B01", "Boot, themes, clock and LCD timing", false, "Boot the radio, step through the themes (MENU 0 7 3 4), set the clock, wake it from sleep.", "Clean boot, crisp display across redraws and sleep, themes readable."),
    BenchCheck("B02", "10-minute GPS overrun watch", false, "Run the GPS with a fix for 10 minutes in the normal screens.", "The GPS overrun and drop counters stay flat."),
    BenchCheck("B03", "Long cable and Bluetooth dumps (help, ui radio, dump)", false, "Run help, ui radio and dump over the cable and over Bluetooth.", "Every line arrives and the terminal drop count stays 0."),
    BenchCheck("B04", "Receive diagnostics, peak hold, B Tracking", false, "Open Status, Receive; check the 3 s peak hold and B Tracking hits.", "Mute and hear reasons match the audio."),
    BenchCheck("B05", "Modulation pickers, HF patch, CW practice", false, "Open the modulation picker, HF modes with the SSB patch, and CW practice; press PTT in each.", "Modes show correctly, the patch loads, PTT is refused in pickers and practice."),
    BenchCheck("B06", "SSTV watch and forced capture profile", false, "Turn the SSTV watch on, pick a capture profile, play SSTV audio outside the SSTV screen.", "The watch captures in the chosen profile and re-arms after squelch closes."),
    BenchCheck("B07", "Retired: RAD950 receive left the radio (mark Skip)", false, "Nothing to run. Mark this check Skip.", "Marked Skip."),
    BenchCheck("B08", "Retired: radiosonde receive left the radio (mark Skip)", false, "Nothing to run. Mark this check Skip.", "Marked Skip."),
    BenchCheck("B09", "Satellite Doppler tracking", false, "Arm a loaded pass and watch the downlink step; try a remote PTT while the Sat screen is open.", "The downlink tracks, LOS restores the slot unkeyed, remote PTT is refused."),
    BenchCheck("B10", "APRS receive, Car Radar, schedule, SAME", false, "Receive Compressed and Mic-E packets; open Car Radar and the beacon schedule.", "Decoded positions match the packets; the schedule matches the next beacon."),
    BenchCheck("B11", "Keypad, K1 speaker-mic, Link RAM", false, "Press every key in Key test; plug and unplug the K1 speaker-mic.", "Every key matches its label; the Link keeps working."),
    BenchCheck("B12", "PA unkey, DAC source, TX quieting", true, "Into a dummy load at low power, key by hand and release; listen on a monitor receiver.", "RF drops to 0 W at release with no tail and no hum."),
    BenchCheck("B13", "TX interlocks, cancel, Dry TX, lockouts", true, "Try Dry TX, cancel while keyed, the PIN lock and the console lockouts.", "No RF in Dry TX; cancel unkeys at once; lockouts refuse TX."),
    BenchCheck("B14", "Shared audio DMA, TX and receive cycling (see AUDIO-DMA-BENCH.md)", true, "Follow docs/lodestone/AUDIO-DMA-BENCH.md: 20 or more rapid TX and receive cycles.", "No timeouts and the DMA fail, recovered and wedged counts stay 0."),
    BenchCheck("B15", "SSTV PD120 send and mid-send cancel", true, "Send a PD120 test picture into a dummy load, decode it on a second receiver, cancel one send.", "A clean picture; RF stops at once on cancel."),
    BenchCheck("B16", "APRS beacon send and ARISS hold", true, "Send a Compressed and a Mic-E beacon on 144.390 into a dummy load; decode on a local TNC.", "Positions decode exactly; the ARISS profile holds automatic beacons."),
    BenchCheck("B17", "KISS TNC and connected-mode AX.25", true, "Connect a KISS client; send a malformed frame; run a connected-mode exchange against a real TNC.", "Nothing keys on bad KISS; 0xFF exits; recovery from a lost frame is clean."),
    BenchCheck("B18", "Digipeater RF-off within 8 seconds", true, "On a digi-eval build into a dummy load, time RF off after release, cancel, preempt and the hard timeout.", "RF is off in under 8 seconds on all four paths."),
)

/**
 * The remaining pending items from the repository bench list (docs/lodestone/BENCH-TESTS.md, docs/lodestone/HANDOFF.md):
 * the checks that landed after B18 was fixed and the companion-side acceptance steps that were still open. They preload
 * as Unrun like B01 to B18; the two that key the transmitter are marked and stay manual. B26 is a non-transmit
 * Bluetooth ordinary-data throughput measurement: the operator records only a whole byte count and a duration.
 */
val pendingChecks: List<BenchCheck> = listOf(
    BenchCheck("B19", "M3 threads: every stored message shows", false, "Fill the message store with more than 12 messages from one callsign-SSID and leave only the oldest unread; open Messages and the thread, then repeat with more than 12 different callsigns.", "Thread and list counts agree, nothing is missing, and scrolling a store of several hundred messages stays smooth."),
    BenchCheck("B20", "Shared register changes hold interrupts off", true, "With the MCU clock Dynamic, watch a busy channel and ui radio for at least 8 hours (frames rising, battery and MCU temperature believable), then key by hand into a dummy load: Low, Mid and High on VHF and UHF, 20 APRS beacons with 10 inside a second of a received packet, a decode after 5 beacons, one SSTV send and cancel, and 10 VOX phrases.", "No missing key beep, no silent carrier, power at once at each key-up and 0 W at release, and decoding continues without a restart."),
    BenchCheck("B21", "DAC control changes hold interrupts off", true, "With the MCU clock Dynamic, press 20 keys and play a message sound five times, then into a dummy load key Low, Mid and High on VHF and UHF, send 20 APRS beacons with beeps either side, beep after 5 beacons, send and cancel SSTV, and speak straight after a beacon.", "Every beep sounds at the same pitch and volume, full power at the first key-up and 0 W at release, and no tone or hum under the voice."),
    BenchCheck("B22", "CHIRP import keeps receive-only channels", false, "Import a real CHIRP export on a radio, and make a backup before any overwrite.", "Receive-only channels stay receive-only on the radio, and the pre-overwrite backup verifies."),
    BenchCheck("B23", "Contact log fill and ADIF share", false, "On a handset, fill a contact from a decoded APRS station and save it, then open the ADIF share sheet.", "The fill and save round-trip and the ADIF share sheet opens."),
    BenchCheck("B24", "RAD950 timing calibration on hardware", false, "Run the README bench calibration procedure against a known UTC reference (a 1PPS measurement or the bounded offset sweep) and confirm three consecutive known-timed windows.", "Residual |decode_dt_ms| <= 40 ms across the confirmed windows, or the item stays UNKNOWN."),
    BenchCheck("B25", "K1 Live View keypad and remote key", false, "Open Live View beside the physical K1 keypad, press keys on the handset and on the hardware keypad, and confirm the screen identity and the remote key confirmation.", "Every key matches its label, the remote key confirmation works, and Live View shows the radio's own screen."),
    BenchCheck("B26", "Bluetooth ordinary data throughput (record bytes and ms)", false, "Over Bluetooth, time an ordinary data readback (a large ui radio or dump) and record only the whole byte count and the duration in milliseconds. Never record or share the dump contents.", "The whole byte count and the positive duration in milliseconds are recorded, and the computed B/s is reported; a missing or invalid field reads unknown."),
    BenchCheck("B27", "HF band outlook against WWV", false, "Open the HF outlook and tap Refresh with the radio on a quiet band, and compare the rough low, mid and high band estimates with what you hear.", "The estimates match band conditions within their rough tolerance, including after a failed refresh that keeps the last good numbers."),
    BenchCheck("B29", "SSTV receive Martin M2, Scottie S2, Scottie DX and PD50", false, "Into a dummy load or a second receiver, send one picture in each of Martin M2, Scottie S2, Scottie DX and PD50 from a bench encoder, and let the radio receive it with the SSTV screen open on Auto.", "Each picture saves whole in its own mode, with its lines and colours right; Scottie DX takes about four and a half minutes."),
    BenchCheck("B30", "RTTY reception in Companion", false, "Open More, RTTY and turn on Listen; deny the microphone and check the screen explains how to allow it, then grant it. Play a synthetic 45.45 baud ITA2 recording (2125 Hz mark, 2295 Hz space) and check that complete lines appear; enable Reverse and play the same sample with the tones swapped and check for the same text. Leave RTTY for FT8 and back, and background the app while listening.", "Every step as written: the permission message, the decoded RYRY lines, the reversed tones, the FT8 microphone switch and the capture stop on backgrounding."),
    BenchCheck("B31", "FM broadcast settings from the phone", false, "Connect over Link, open More, Radio settings, group 2, and change the FM step, AGC, monitor and sleep; save, then open the radio's MENU 0 2 5 and compare. Change one value on the radio, save another from the phone, and confirm the radio's value stays.", "The radio's MENU 0 2 5 matches what the phone saved, and a value changed on the radio is not reverted by a phone save."),
    BenchCheck("B32", "Transmit timeout at 300 s", true, "Into a dummy load, never an antenna, set the timeout to 300 s and key up on an unused frequency. Watch the heat throughout.", "The radio unkeys at five minutes by its own timeout, the beep sounds after the unkey, and nothing is hot enough to worry about."),
    BenchCheck("B33", "SI4732 heard-frequency error against WWV", false, "Open HF mode in USB with the SSB patch loaded and leave the transmitter off, tune to WWV on 5, 10, 15 or 20 MHz or another carrier of known frequency, zero-beat it in 10 Hz steps, and record the shown and true frequencies. Repeat at several tuned kHz across the band, including the lowest and the highest you use and more than one band. The correction is shown minus true.", "The offsets repeat within a few Hz on a second run, every implied correction is inside the BFO's +/-16383 Hz range, and the tuned frequency is unchanged by the correction."),
    BenchCheck("B34", "Shortwave guide names WWV or WWVH on the counter", false, "With the radio's Frequency counter (MENU 0 3 2) on a WWV or WWVH frequency (2.5, 5, 10, 15, 20 or 25 MHz for WWV; 2.5, 5, 10 or 15 MHz for WWVH), open More, Shortwave guide.", "The guide names the station on that frequency; no transmitter is keyed."),
    BenchCheck("B35", "APRSLink email to WLNK-1 on the bench", true, "Into a dummy load, never an antenna, with the radio's callsign set and APRS mode on, log in to WLNK-1 from More, APRSLink email, compose a short message and send it, then list and read the reply.", "Each line is acknowledged, the message is delivered, and the reply reads; the login password is never stored."),
    BenchCheck("B36", "FT8 transmit from Companion on the bench", true, "Into a dummy load, never an antenna, with the measured slope entered on the FT8 screen, tune to a USB dial in a US data segment and press Send; then Stop, a link loss, a PTT press and the slot's own end.", "The eight tone levels appear in order, the run stops at 12.64 s, and every exit leaves nothing keyed with the bias at 0 V."),
    BenchCheck("B37", "SI4732 drift after transmitting", true, "Into a dummy load, never an antenna, key the transmitter on an HF frequency, then receive WWV or another carrier of known frequency and record the heard-frequency offset against the pre-transmit offset (B33).", "The drift is recorded and the implied correction stays inside the BFO's +/-16383 Hz range."),
    BenchCheck("B38", "AGC gain in the audio sent to the Companion", false, "With the radio connected by cable and listening (AUDIO), receive a steady HF signal; change the HF gain between Auto and a fixed value and compare the audio the Companion receives.", "The gain change reaches the audio stream: the received audio level follows the gain."),
    BenchCheck("B39", "SSB voice transmit into a dummy load", true, "Into a rated dummy load, never an antenna, set power Low and key a USB or LSB slot whose SsbTx parameter is on by hand; speak into the microphone and release. Measure the PA output with a wattmeter and a second receiver.", "The opposite sideband is at least 25 dB down, the carrier is suppressed in pauses, and RF is 0 W at release with no tail; the measured PA finals go in the replacement table."),
    BenchCheck("B40", "PA calibration on the radio", true, "Into a rated dummy load, never an antenna, open More, Amplifier calibration, confirm the dummy load and start a session. At each of the six DAC points press PTT on the radio (the phone never keys), read the hundredths of a watt on a wattmeter in line while the radio is not keyed, type them and save. The radio drives each point at the factory Low level, keys at most 3 s per point, at least 10 s apart, for at most five minutes, and any front-panel key or a link loss drops the carrier. One step each: a remote PTT during the session is refused; Cancel while keyed drops the carrier at once; a second PTT inside 10 s is refused; with the crossband repeater on, a signal in during a session does not key into either side.", "The saved table rises from 0 to full scale, the drive stays at or below the Low level, the supply and temperature are inside their limits before each key-up, and the screen shows the resulting table or the refusal."),
    BenchCheck("B41", "Hold BACK with PTT held stays on Transmit", true, "Into a dummy load, never an antenna, key up by hand and hold BACK: the radio stays on the Transmit screen and keeps transmitting, and the held BACK is a long D. Release BACK, then PTT, and hold BACK again for home. While keyed, bring home up another way and confirm the keyed slot's card says TX.", "Hold BACK never leaves the Transmit screen or a satellite's while PTT is held, the D ends with the key, and home shows TX for a voice transmission until the unkey."),
    BenchCheck("B42", "SI4732 receive frequency correction", false, "Open HF mode in USB with the SSB patch loaded and leave the transmitter off. Tune to WWV or WWVH on 5, 10 or 15 MHz, or a signal generator of known frequency, zero-beat it in 10 Hz steps and record the shown and true frequencies. The stored correction is already applied, so the offset is the residual: enter the reference frequency and that residual in Hz in More, Radio settings, group 10; the app adds it to the stored ppm and saves the sum when you tap Save correction. Reset to 0 there too. Saving or resetting also ends a seek.", "A second run's residual is within 1 ppm of 0 and the saved value stays within 1 ppm of the sum; the heard frequency moves by the correction while the tune command is unchanged."),
    BenchCheck("B43", "A PTT release always stops the radio", true, "Into a dummy load, never an antenna, key up on an unused frequency, then while the radio is busy (right after a mode change, a scan start or a burst of keys) release PTT. Watch the heat throughout.", "The radio unkeys promptly at the release, with no second key-up and no beep of one."),
    BenchCheck("B44", "Two PTTs: the last release stops the radio", true, "Into a dummy load, never an antenna, hold PTT A and PTT B together, release one and confirm the radio stays keyed, then release the other and confirm it unkeys. With VOX on: let speech key, press and hold PTT, stop talking, confirm it stays keyed while PTT is held, then release PTT and confirm it unkeys.", "One PTT released leaves the other keyed; the last release always unkeys."),
    BenchCheck("B45", "Crossband never on a slot APRS or KISS holds", true, "Into a dummy load, never an antenna, with APRS mode on C, try to start a repeater with C as a side and confirm it refuses saying what holds C. Then start a repeater with C free, turn APRS mode on, and confirm it stops before C is retuned.", "The start is refused while APRS or KISS holds C, and a running repeater stops before C is retuned."),
    BenchCheck("B46", "A beacon asked with Beacon Off is dropped", true, "Into a dummy load, never an antenna, with Beacon Off and After voice TX on, key a voice transmission and release; then set Beacon to Manual and confirm no beacon goes out. Then trigger Beacon now and confirm it goes.", "No beacon goes out when Beacon is next turned on; a fresh ask goes."),
    BenchCheck("B47", "A time-out ends a transmission on any screen", true, "Into a dummy load, never an antenna, key up on an unused frequency and leave the Transmit screen (a menu time-out or the app). Watch the heat throughout.", "The radio unkeys at the 0 8 1 time-out with the beep after, whatever screen is up, and no key-up is replayed."),
    BenchCheck("B50", "Phone PTT from Companion on the bench", true, "Into a dummy load, never an antenna, with power low: enable Phone PTT (MENU 0 9 2 6) with Remote keys on, hold the Companion hold-to-talk button and confirm carrier into the load; then walk finger up, app background, page change, disconnect, keepalive silence and the radio's own PTT, confirming no carrier after each. Repeat over Bluetooth with the PIN lock off (the press must be refused with the reason) and on (the press keys).", "Carrier into the dummy load while held and none after every release; the radio's own microphone is the audio source and the screen names the link. With the PIN lock off a Bluetooth press is refused, and with it on the same press keys."),
    BenchCheck("B51", "Dual scan walks both bands and pauses Watch", false, "Receive only: with Dual scan on (0 1 6), start a channel scan over a zone with stops on both VHF and UHF. Check it stops on a call on either band without retuning the other chip away, then press PTT (the scan stops and the radio keys normally), open a menu or another screen (the scan keeps its place and the receiver is not left on the other band), stop and restart on a single-band zone (ordinary scan, Watch not paused), and with APRS holding C on one chip confirm both receive paths stay on and each chip takes turns among its own slots.", "Both bands are walked and a call on either is the slot's hit, the second receive path is off while keyed and returns after the unkey, no transmit command is issued, and Watch resumes when the dual scan ends."),
    BenchCheck("B52", "Tone search stops on the right tone", false, "Receive only: program two channels on one busy frequency with different CTCSS tones and a third with no tone, then start Tone search and confirm it stops only on the channel whose receive tone it hears and names that tone. Drop the strongest carrier and confirm the squelch closes promptly and the radio goes silent. Run an AM scan while another slot is watched and confirm the scan keeps moving and the watched slot still takes its turns.", "Only the matching tone is reported, the dropped carrier leaves prompt silence, and a wrong tone holds neither the AM scan nor the watched slot; no transmit command is issued."),
)

/**
 * The cable rescue and same-radio stock recovery checks. Every one is manual and physical: the app issues no cable,
 * flash or RF command. The steps name the sacrificial radio, the programming cable, the offline power-cut rig where
 * one is needed and the known-good same-radio bundle they need. There is no Bluetooth firmware update path.
 */
val recoveryChecks: List<BenchCheck> = listOf(
    BenchCheck(
        "R01", "Cable connection and reader load", false,
        "With the radio off, enter the stock bootloader with the bottom two side keys while turning it on. Run tools/flash.py --dry-run for the exact reader build and stock BTF; then load the reader over the cable.",
        "The dry run reports the embedded stock version and passes; the radio restarts into the reader, which only reads.",
    ),
    BenchCheck(
        "R02", "Full same-radio backup over cable", false,
        "Run tools/lodestone/backup.py against this radio with the matching stock BTF and the built reader. Keep the whole folder, not a settings export.",
        "The backup contains flash.bin, marker.bin, icons.bin, stock-mcu.bin, calibration.bin, manifest.json and both verified stock images; a settings snapshot alone does not count.",
    ),
    BenchCheck(
        "R03", "Backup integrity and identity", false,
        "Re-verify the folder with verify_backup: SPI frames check, the file matches the radio CRC-32, the calibration sum holds, and manifest device IDs belong to this radio.",
        "Every manifest checksum matches, the UID equals this radio, and calibration verifies.",
    ),
    BenchCheck(
        "R04", "Backup persists across reconnect", false,
        "Close the app, disconnect and reconnect the radio or cable, then re-open the backup folder and re-verify it without rebuilding anything.",
        "The same folder still verifies and its identity still matches the reconnected radio.",
    ),
    BenchCheck(
        "R05", "Phone storage eligibility before restore", false,
        "On the real phone, tap Measure phone storage in Bench and record free app-private bytes. Compare the full same-radio backup plus its restore workspace with checked arithmetic; unknown or short space fails closed.",
        "A full backup size is recorded, the required total is shown, free space covers it, and no settings snapshot is counted as the backup.",
    ),
    BenchCheck(
        "R06", "Restore path verified", false,
        "Record the exact stock-restore image and bundle for this radio and run the flasher dry run with that path before any cable write.",
        "The dry run accepts the same radio's bundle and the restore path is the one recorded; nothing was written yet.",
    ),
    BenchCheck(
        "R07", "Same-radio stock restore over cable", false,
        "With the sacrificial radio, restore the recorded stock-restore.BTF with the flasher using the saved flash.bin, then confirm the radio boots and reports the stock version.",
        "The exact last confirmed stock image returns and the radio reports that version.",
    ),
    BenchCheck(
        "R08", "Independent wired recovery", false,
        "With the phone closed and the app not running, enter the stock loader with the hardware buttons and recover from the cable alone.",
        "The stock loader and wired rescue work with no phone or app intervention.",
    ),
    BenchCheck(
        "R09", "Interrupted application transfer", false,
        "Cut power during a restore or reload, using the offline power-cut rig, then return to the stock bootloader and retry the entire command once.",
        "After the interruption the radio reaches the bootloader, the retried command completes, and no half-written candidate is left booted.",
    ),
    BenchCheck(
        "R10", "Settings and calibration after restore", false,
        "Compare the settings and factory calibration recorded before the restore with the radio afterwards; the stock restore excludes calibration.",
        "Factory calibration is unchanged and every setting is either restored deliberately or reported reset.",
    ),
    BenchCheck(
        "R11", "Redacted bench report", false,
        "From Bench, share the report with board and JEDEC switches off. Check the text carries the verdict numbers and no identifiers, raw logs, hosts or paths.",
        "The shared report is scrubbed, keeps the counts and verdict lines, and leaves the radio UID on the phone.",
    ),
)

/** The local read-only telemetry a cable rescue or stock recovery run records by hand. A blank field is reported as unknown. */
data class RecoveryTelemetry(
    val board: String = "",
    val jedec: String = "",
    /** Bytes in the full same-radio backup folder. */
    val backupBytes: String = "",
    /** Bytes in the verified stock restore image. */
    val stockRestoreBytes: String = "",
    /** The exact verified restore path recorded before any write. */
    val recoveryPath: String = "",
    val calibration: String = "",
    val uid: String = "",
)

/**
 * The hand-recorded Bluetooth ordinary-data throughput of B26. The operator records only the whole byte count and the
 * positive duration in milliseconds; the dump contents are never recorded. A blank or invalid field reads unknown.
 */
data class BluetoothThroughput(
    val bytes: String = "",
    val durationMs: String = "",
)

private val THOUSAND = BigInteger.valueOf(1000L)

/** A nonnegative whole number, or null when the text is blank or not a whole number. */
private fun wholeNumber(v: String): BigInteger? {
    val t = v.trim()
    if (t.isEmpty() || !t.all { it.isDigit() }) return null
    return t.toBigIntegerOrNull()
}

/**
 * Bytes per second for B26: the whole byte count times 1000 divided by the positive duration in milliseconds.
 * Computed with [BigInteger] so a byte count near Long.MAX_VALUE cannot overflow. Null when either field is missing
 * or invalid.
 */
fun throughputBps(bytes: String, durationMs: String): BigInteger? {
    val b = wholeNumber(bytes) ?: return null
    val ms = wholeNumber(durationMs)?.takeIf { it.signum() > 0 } ?: return null
    return b.multiply(THOUSAND).divide(ms)
}

/** The B26 throughput line: bytes, duration and computed B/s, each `unknown` when missing or invalid. */
fun throughputReport(t: BluetoothThroughput): String {
    val bytes = if (wholeNumber(t.bytes) != null) t.bytes.trim() else "unknown"
    val msValue = wholeNumber(t.durationMs)
    val ms = if (msValue != null && msValue.signum() > 0) t.durationMs.trim() else "unknown"
    val bps = throughputBps(t.bytes, t.durationMs)?.toString() ?: "unknown"
    return "bluetooth_throughput bytes=$bytes duration_ms=$ms bps=$bps"
}

/**
 * The plain-text bench report: a header with the firmware that was tested and the counts, then one line per check.
 * [marks] maps a check id to its mark; a check not in it is unrun. [seconds] and [evidence], when present, add the
 * timing and redacted evidence to that check's line.
 */
fun benchReport(
    firmware: String,
    build: String,
    marks: Map<String, BenchMark>,
    seconds: Map<String, Long> = emptyMap(),
    evidence: Map<String, String> = emptyMap(),
): String {
    fun mark(c: BenchCheck) = marks[c.id] ?: BenchMark.Unrun
    val n = { m: BenchMark -> benchChecks.count { mark(it) == m } }
    return buildString {
        append("LODESTONE BENCH REPORT fw=$firmware build=$build pass=${n(BenchMark.Pass)} fail=${n(BenchMark.Fail)} skip=${n(BenchMark.Skip)} unrun=${n(BenchMark.Unrun)}\n")
        for (c in benchChecks) {
            append("${c.id} ${mark(c).word}")
            appendDetail(c.id, seconds, evidence)
            append("\n")
            if (c.needsTx) append(TX_SAFETY).append("\n")
        }
    }
}

/** The pending-report section for [pendingChecks], in the same shape as [benchReport]. */
fun pendingReport(
    firmware: String,
    build: String,
    marks: Map<String, BenchMark>,
    seconds: Map<String, Long> = emptyMap(),
    evidence: Map<String, String> = emptyMap(),
    throughput: BluetoothThroughput = BluetoothThroughput(),
): String {
    fun mark(c: BenchCheck) = marks[c.id] ?: BenchMark.Unrun
    val n = { m: BenchMark -> pendingChecks.count { mark(it) == m } }
    return buildString {
        append("LODESTONE PENDING REPORT fw=$firmware build=$build pass=${n(BenchMark.Pass)} fail=${n(BenchMark.Fail)} skip=${n(BenchMark.Skip)} unrun=${n(BenchMark.Unrun)} unknown=${n(BenchMark.Unknown)}\n")
        for (c in pendingChecks) {
            append("${c.id} ${mark(c).word}")
            appendDetail(c.id, seconds, evidence)
            append("\n")
            if (c.needsTx) append(TX_SAFETY).append("\n")
        }
        append(throughputReport(throughput))
        append("\n")
    }
}

private fun StringBuilder.appendDetail(id: String, seconds: Map<String, Long>, evidence: Map<String, String>) {
    val s = seconds[id]
    if (s != null) append(" time=${s}s")
    val e = evidence[id]?.takeIf { it.isNotBlank() }
    if (e != null) append(" evidence=${safeBenchText(e)}")
}

/**
 * The plain-text recovery report: a header with the counts, a local telemetry line whose blank fields read unknown,
 * then one line per recovery check. [marks] maps a check id to its mark; a check not in it is unrun.
 */
fun recoveryReport(
    firmware: String,
    build: String,
    marks: Map<String, BenchMark>,
    t: RecoveryTelemetry,
    seconds: Map<String, Long> = emptyMap(),
    evidence: Map<String, String> = emptyMap(),
): String {
    fun mark(c: BenchCheck) = marks[c.id] ?: BenchMark.Unrun
    val n = { m: BenchMark -> recoveryChecks.count { mark(it) == m } }
    fun field(v: String) = v.ifBlank { "unknown" }
    return buildString {
        append("LODESTONE RECOVERY REPORT fw=$firmware build=$build pass=${n(BenchMark.Pass)} fail=${n(BenchMark.Fail)} skip=${n(BenchMark.Skip)} unrun=${n(BenchMark.Unrun)} unknown=${n(BenchMark.Unknown)}\n")
        append("telemetry board=${field(t.board)} jedec=${field(t.jedec)} backup_bytes=${field(t.backupBytes)} stock_restore_bytes=${field(t.stockRestoreBytes)} recovery_path=${field(t.recoveryPath)} calibration=${field(t.calibration)} uid=${field(t.uid)}\n")
        for (c in recoveryChecks) {
            append("${c.id} ${mark(c).word}")
            appendDetail(c.id, seconds, evidence)
            append("\n")
        }
    }
}

/** The firmware and build a radio reports on its `bench` (`ui radio`) line: "firmware version=V build=B ...". */
fun parseBenchHeader(line: String): Pair<String, String>? {
    val f = Regex("""^firmware version=(\S+) build=(\S+)""").find(line.trim()) ?: return null
    return f.groupValues[1] to f.groupValues[2]
}

/**
 * Which locally recorded telemetry fields the user chose to share. Identifiers default off: a report is redacted
 * until the user turns a switch on.
 */
data class TelemetrySharing(
    val backup: Boolean = true,
    val calibration: Boolean = true,
    val hardwareIds: Boolean = false,
)

/** A field the user chose to share: scrubbed like evidence, blank (reported `unknown`) when nothing safe is left. */
private fun shareableField(v: String): String = safeBenchText(v).let { if (it == "none") "" else it }

/**
 * Blank out every field the user did not choose, scrub the ones they did, and always keep the radio UID local: a
 * unique device identifier never leaves the phone.
 */
fun redactTelemetry(t: RecoveryTelemetry, s: TelemetrySharing): RecoveryTelemetry = RecoveryTelemetry(
    board = if (s.hardwareIds) shareableField(t.board) else "",
    jedec = if (s.hardwareIds) shareableField(t.jedec) else "",
    backupBytes = if (s.backup) shareableField(t.backupBytes) else "",
    stockRestoreBytes = if (s.backup) shareableField(t.stockRestoreBytes) else "",
    recoveryPath = if (s.backup) shareableField(t.recoveryPath) else "",
    calibration = if (s.calibration) shareableField(t.calibration) else "",
    uid = "",
)

/** One safe check the app can decide from data it already holds. It never sends a command to the radio. */
data class SafeCheck(val id: String, val title: String, val steps: String, val pass: String)

/** The safe diagnostics (A01 to A10). They read only what the app already has: no TX, RF or hardware write. */
val safeChecks: List<SafeCheck> = listOf(
    SafeCheck("A01", "Report redaction", "Run safe diagnostics: feed the redactor a synthetic secret, host, path, UID and URL.", "None of them survives in the shared evidence."),
    SafeCheck("A02", "Report shape, version and timings", "Run safe diagnostics: build a report from an empty mark set and check the header, test IDs, timings and counts.", "The header carries firmware, build, app and elapsed, and there is one line per test ID."),
    SafeCheck("A03", "Link handshake answered", "Read the HELLO already in the app; no command is sent.", "Stage Ready with a firmware version."),
    SafeCheck("A04", "Firmware build identified", "Read the build word from HELLO.", "The build is receive, tx, tx-dry or tx+dry."),
    SafeCheck("A05", "Battery reading present and in range", "Read the STATE record's battery percent and millivolts.", "Percent 0-100 and millivolts in range."),
    SafeCheck("A06", "GPS state readable", "Read the STATE record's GPS state.", "One of off, searching or fix, with a satellite count."),
    SafeCheck("A07", "Radio info counts read", "Read INFO's channel, zone and preset counts.", "All three counts are present."),
    SafeCheck("A08", "Slot state readable", "Read STATE's slot list.", "At least one slot is present."),
    SafeCheck("A09", "No transmit in progress", "Read STATE's transmit flag.", "The radio reports not transmitting."),
    SafeCheck("A10", "App version present", "Read the app version the report will carry.", "A non-blank app version."),
)

/** The read-only facts the safe diagnostics evaluate. Built from the app state; nothing here is fetched. */
data class BenchSnapshot(
    val ready: Boolean = false,
    val firmware: String? = null,
    val buildName: String? = null,
    val batteryPercent: Int? = null,
    val batteryMv: Int? = null,
    val gps: String? = null,
    val satellites: Int? = null,
    val transmitting: Boolean? = null,
    val channels: Int? = null,
    val zones: Int? = null,
    val presets: Int? = null,
    val slots: Int? = null,
    val appVersion: String = "",
)

/** The outcome of the safe diagnostics: a mark and redacted evidence per check, a duration, and the measurements line. */
data class SafeResult(
    val marks: Map<String, BenchMark> = emptyMap(),
    val evidence: Map<String, String> = emptyMap(),
    val times: Map<String, Long> = emptyMap(),
    val measurements: String = "none",
)

/**
 * Run the safe checks over [s]. Every check inspects only the snapshot: nothing keys the radio, writes hardware,
 * activates or recovers. A fact that is not available marks its check UNKNOWN, which is distinct from FAIL.
 * [clock] is milliseconds, the same unit as the screen's clock; each check's duration is recorded in milliseconds.
 */
fun runSafeChecks(s: BenchSnapshot, clock: () -> Long = { System.nanoTime() / 1_000_000 }): SafeResult {
    val marks = linkedMapOf<String, BenchMark>()
    val evidence = linkedMapOf<String, String>()
    val times = linkedMapOf<String, Long>()

    fun check(id: String, block: () -> Pair<BenchMark, String>) {
        val start = clock()
        val (m, e) = block()
        times[id] = (clock() - start).coerceAtLeast(0L)
        marks[id] = m
        evidence[id] = e
    }

    check("A01") {
        val secret = "sk-live-ABCDEFGHIJKLMNOP"
        val dirty = "token=$secret user@example.com /opt/bench/run https://x.test uid=0011223344556677"
        val out = safeBenchText(dirty)
        val ok = listOf(secret, "user@example.com", "/opt/bench/run", "https://x.test", "0011223344556677").none { out.contains(it) }
        (if (ok) BenchMark.Pass else BenchMark.Fail) to if (ok) "secret/host/path/uid removed" else "redaction leaked text"
    }
    check("A02") {
        val r = shareReport("v1", "b2", "app9", emptyMap(), emptyMap(), emptyMap(), RecoveryTelemetry(), TelemetrySharing(), SafeResult(), 7L)
        val lines = r.trim().lines()
        val ids = lines.filter { Regex("^[BR]\\d{2} ").containsMatchIn(it) }.map { it.substringBefore(' ') }
        val expected = benchChecks.map { it.id } + pendingChecks.map { it.id } + recoveryChecks.map { it.id }
        val ok = lines.any { it.startsWith("LODESTONE BENCH REPORT fw=v1 build=b2") } &&
            lines.any { it.startsWith("LODESTONE SAFE DIAGNOSTICS app=app9") && it.contains("elapsed=7s") } &&
            ids == expected
        (if (ok) BenchMark.Pass else BenchMark.Fail) to if (ok) "report header, ${ids.size} test IDs and timings stable" else "report shape mismatch"
    }
    check("A03") {
        when {
            !s.ready -> BenchMark.Unknown to "no link handshake"
            s.firmware.isNullOrBlank() -> BenchMark.Fail to "handshake without a firmware version"
            else -> BenchMark.Pass to "firmware=${s.firmware} build=${s.buildName ?: "unknown"}"
        }
    }
    check("A04") {
        when {
            s.firmware == null -> BenchMark.Unknown to "no handshake"
            s.buildName == null || s.buildName == "unknown" -> BenchMark.Fail to "build not identified"
            else -> BenchMark.Pass to "build=${s.buildName}"
        }
    }
    check("A05") {
        val p = s.batteryPercent
        val mv = s.batteryMv
        when {
            p == null || mv == null -> BenchMark.Unknown to "no battery reading"
            p in 0..100 && mv in 0..6000 -> BenchMark.Pass to "battery=$p% ${mv}mV"
            else -> BenchMark.Fail to "battery out of range ($p%, ${mv}mV)"
        }
    }
    check("A06") {
        val gps = s.gps
        when {
            gps == null -> BenchMark.Unknown to "radio state not read"
            gps in setOf("off", "searching", "fix") -> BenchMark.Pass to "gps=$gps satellites=${s.satellites ?: "unknown"}"
            else -> BenchMark.Fail to "gps reports an unexpected state"
        }
    }
    check("A07") {
        when {
            s.channels == null -> BenchMark.Unknown to "radio info not read"
            s.zones != null && s.presets != null -> BenchMark.Pass to "channels=${s.channels} zones=${s.zones} presets=${s.presets}"
            else -> BenchMark.Fail to "radio info counts missing"
        }
    }
    check("A08") {
        when {
            s.slots == null -> BenchMark.Unknown to "slot state not read"
            s.slots > 0 -> BenchMark.Pass to "slots=${s.slots}"
            else -> BenchMark.Fail to "no slot state"
        }
    }
    check("A09") {
        when (s.transmitting) {
            null -> BenchMark.Unknown to "radio state not read"
            false -> BenchMark.Pass to "transmitting=false"
            true -> BenchMark.Fail to "radio reports a transmission in progress"
        }
    }
    check("A10") {
        if (s.appVersion.isBlank()) BenchMark.Fail to "app version missing" else BenchMark.Pass to "app=${s.appVersion}"
    }

    val measurements = buildString {
        append("link=${if (s.ready) "ready" else "none"} fw=${s.firmware ?: "unknown"} build=${s.buildName ?: "unknown"}")
        append(" battery=${s.batteryPercent ?: "unknown"}%/${s.batteryMv ?: "unknown"}mV")
        append(" gps=${s.gps ?: "unknown"} sats=${s.satellites ?: "unknown"} tx=${s.transmitting?.toString() ?: "unknown"}")
        append(" channels=${s.channels ?: "unknown"} zones=${s.zones ?: "unknown"} presets=${s.presets ?: "unknown"} slots=${s.slots ?: "unknown"}")
    }
    return SafeResult(marks, evidence, times, measurements)
}

/** Drop anything that could name a person, device or place, and bound what is left. */
fun safeBenchText(text: String, max: Int = 120): String {
    val redacted = text
        .replace(Regex("""sk-[A-Za-z0-9_-]{8,}"""), "[secret redacted]")
        // A MAC address or a hyphenated UUID before the plain-hex rule, which would keep their short groups.
        .replace(Regex("""(?i:(?:[0-9A-F]{2}[:-]){5}[0-9A-F]{2})"""), "[id redacted]")
        .replace(Regex("""\b[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}\b"""), "[id redacted]")
        .replace(Regex("""\b[0-9a-fA-F]{12,}\b"""), "[id redacted]")
        .replace(Regex("""\b[\w.+-]+@[\w.-]+\b"""), "[host redacted]")
        .replace(Regex("""https?://\S+"""), "[url redacted]")
        // Sweep item 1: a file URL keeps its scheme and directory, so redact the whole thing before the host rule.
        .replace(Regex("""(?i)\bfile:///[^\s]*"""), "[path redacted]")
        // A bare host name or an IPv4 literal; not an e-mail (that is above) and not a version (last label digits).
        .replace(Regex("""\b(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,}\b"""), "[host redacted]")
        .replace(Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""), "[host redacted]")
        // Only a path at the start or after a space; an inline slash in VHF/UHF or 1/2 is a value, not a path.
        .replace(Regex("""(?<!\S)/[^\s]+"""), "[path redacted]")
        .replace(Regex("""(?<![A-Za-z0-9])[A-Za-z]{1,2}[0-9][A-Za-z]{1,4}(?:-[0-9]{1,2})?(?![A-Za-z0-9])"""), "[callsign redacted]")
        .replace(Regex("""\s+"""), " ")
        .trim()
    val bounded = if (redacted.length <= max) redacted else redacted.take(max - 1).trimEnd() + "…"
    return bounded.ifBlank { "none" }
}

/** The safe-diagnostics section of a shared report. */
fun safeReport(appVersion: String, result: SafeResult, elapsedSeconds: Long): String {
    fun mark(c: SafeCheck) = result.marks[c.id] ?: BenchMark.Unrun
    val n = { m: BenchMark -> safeChecks.count { mark(it) == m } }
    return buildString {
        append("LODESTONE SAFE DIAGNOSTICS app=$appVersion ran=${safeChecks.count { result.marks.containsKey(it.id) }} pass=${n(BenchMark.Pass)} fail=${n(BenchMark.Fail)} unavailable=${n(BenchMark.Unknown)} unrun=${n(BenchMark.Unrun)} elapsed=${elapsedSeconds}s\n")
        append("measurements ${result.measurements}\n")
        for (c in safeChecks) {
            append("${c.id} ${mark(c).word}")
            val s = result.times[c.id]
            if (s != null) append(" time=${s / 1000}s")
            val e = result.evidence[c.id]?.takeIf { it.isNotBlank() }
            if (e != null) append(" evidence=${safeBenchText(e)}")
            append("\n")
        }
    }
}

/**
 * The shared bench report: bench, pending, recovery and safe sections, with the timing and evidence each check
 * earned and the telemetry redacted to the user's choice. Evidence is scrubbed again here.
 */
fun shareReport(
    firmware: String,
    build: String,
    appVersion: String,
    marks: Map<String, BenchMark>,
    seconds: Map<String, Long>,
    evidence: Map<String, String>,
    telemetry: RecoveryTelemetry,
    sharing: TelemetrySharing,
    safe: SafeResult?,
    elapsedSeconds: Long,
    storage: StorageVerdict? = null,
    throughput: BluetoothThroughput = BluetoothThroughput(),
): String {
    val ev = evidence.mapValues { safeBenchText(it.value) }
    val body = benchReport(firmware, build, marks, seconds, ev).trimEnd() + "\n" +
        pendingReport(firmware, build, marks, seconds, ev, throughput).trimEnd() + "\n" +
        recoveryReport(firmware, build, marks, redactTelemetry(telemetry, sharing), seconds, ev).trimEnd()
    val withSafe = if (safe == null) body else body + "\n" + safeReport(appVersion, safe, elapsedSeconds).trimEnd()
    return if (storage == null) withSafe else withSafe + "\n" + storageReportLine(firmware, build, storage)
}
