# Bench tests still to run on a radio

> [!CAUTION]
> UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.

Checks that host tests cannot make. The Companion app's More, Bench tests screen comes preloaded with every pending check and a **Run bench tests** button. The button evaluates only the safe local diagnostics (A01 to A10) from data already in the app: report redaction and shape, the link handshake, the build word, battery, GPS, radio info counts, slot state, no transmit in progress, and the app version. It sends no command and keys nothing; a fact it cannot see is marked UNKNOWN, distinct from FAIL. Manual marks are never overwritten. The 18 radio checks (B01 to B18) carry a Pass, Fail or Skip mark, the remaining repository items (B19 to B47) preload the same way with an extra UNKNOWN on B24, and each manual card has a Start button that times the case. The summary counts Pass, Fail, Skip, Unknown and Unrun with total and elapsed time.
**Share report** sends a plain-text report with the firmware, build, app version, test IDs, timings and safe measurements, or the saved JSON file once one exists. The locally recorded telemetry rides along under switches you set: board revision and JEDEC ID stay out until you turn them on, every shared field is scrubbed like the evidence, and the radio UID is local-only so it never leaves the phone. The B26 Bluetooth throughput line carries only the whole byte count, the duration in milliseconds and the computed B/s; a missing or invalid field reads unknown, and the dump contents are never recorded. Marks, timings and the hand-typed telemetry belong to the connected radio: switching radios starts clean, while the same radio keeps them across rotation and leaving or reopening Bench in the same app session. Sharing consent is asked again on every visit, so a retained value still stays local until you turn its switch on after reopening. Evidence and every shared field are scrubbed of secrets, callsigns, absolute paths, URLs, e-mail addresses, MAC addresses, hyphenated UUIDs, bare host names and IPv4 addresses. No raw log leaves the phone.

The radio itself only answers `bench` (the same lines as `ui radio`) so the report names the firmware that was tested. The radio has no Bench tests menu: the checks are in the app, which leaves the radio's flash for the radio.

**Save results** writes one JSON file through Android's file picker, named `lodestone-bench-YYYYMMDD-HHMM.json`. The file has `format: "lodestone-bench"`, `version: 1`, the app version, firmware, build, time, counts and the measured storage line, then every safe, radio, pending and recovery check once with its id, title, `needsTx`, mark, seconds, evidence, free note and the **Read before** / **Read after** readbacks. **Share report** sends that same file when one has been written this session, and the plain-text report before then. Read before/after uses only the radio's own read-only `bench`/`ui radio` readback; a field it does not answer stays `unknown` and is never written as zero, and no new firmware is needed. A failed save or write is shown on the screen. Marks, notes, timings and readbacks belong to the connected radio and are written straight to the phone, so they survive rotation and an app kill until you press **Clear** and confirm.

Companion lists cable recovery checks R01 through R11. Record the result of each check you perform. Leave the rest unrun.

The radio itself shows no untested warning. The README, the Companion and the install script carry it, so a radio with Lodestone on it gives no sign beyond "unofficial build" on its boot screen.

The checks that key the transmitter are marked yes in the Keys TX column below. Do them by hand; no agent and no app keys the radio for you.

Transmits. Rated dummy load, never an antenna. Power Low first.

| ID | Check | Keys TX |
|---|---|---|
| B01 | Boot, themes, clock and LCD timing | no |
| B02 | 10-minute GPS overrun watch | no |
| B03 | Long cable and Bluetooth dumps (help, ui radio, dump) | no |
| B04 | Receive diagnostics, peak hold, B Tracking | no |
| B05 | Modulation pickers, HF patch, CW practice | no |
| B06 | SSTV watch and forced capture profile | no |
| B07 | Retired: RAD950 receive left the radio (mark Skip) | no |
| B08 | Retired: radiosonde receive left the radio (mark Skip) | no |
| B09 | Satellite Doppler tracking | no |
| B10 | APRS receive, Car Radar, schedule, SAME | no |
| B11 | Keypad, K1 speaker-mic, Link RAM | no |
| B12 | PA unkey, DAC source, TX quieting | yes |
| B13 | TX interlocks, cancel, Dry TX, lockouts | yes |
| B14 | Shared audio DMA, TX and receive cycling (see AUDIO-DMA-BENCH.md) | yes |
| B15 | SSTV PD120 send and mid-send cancel | yes |
| B16 | APRS beacon send and ARISS hold | yes |
| B17 | KISS TNC and connected-mode AX.25 | yes |
| B18 | Digipeater RF-off within 8 seconds | yes |
| B19 | M3 threads: every stored message shows | no |
| B20 | Shared register changes hold interrupts off | yes |
| B21 | DAC control changes hold interrupts off | yes |
| B22 | CHIRP import keeps receive-only channels | no |
| B23 | Contact log fill and ADIF share | no |
| B24 | RAD950 timing calibration on hardware | no |
| B25 | K1 Live View keypad and remote key | no |
| B26 | Bluetooth ordinary data throughput (record bytes and ms) | no |
| B27 | HF band outlook against WWV | no |
| B29 | SSTV receive Martin M2, Scottie S2, Scottie DX and PD50 | no |
| B30 | RTTY reception in Companion | no |
| B31 | FM broadcast settings from the phone | no |
| B32 | Transmit timeout at 300 s | yes |
| B33 | SI4732 heard-frequency error against WWV | no |
| B34 | Shortwave guide names WWV or WWVH on the counter | no |
| B35 | APRSLink email to WLNK-1 on the bench | yes |
| B36 | FT8 transmit from Companion on the bench | yes |
| B37 | SI4732 drift after transmitting | yes |
| B38 | AGC gain in the audio sent to the Companion | no |
| B39 | SSB voice transmit into a dummy load | yes |
| B40 | PA calibration on the radio | yes |
| B41 | Hold BACK with PTT held stays on Transmit | yes |
| B42 | SI4732 receive frequency correction | no |
| B43 | A PTT release always stops the radio | yes |
| B44 | Two PTTs: the last release stops the radio | yes |
| B45 | Crossband never on a slot APRS or KISS holds | yes |
| B46 | A beacon asked with Beacon Off is dropped | yes |
| B47 | A time-out ends a transmission on any screen | yes |
| B50 | Phone PTT from Companion on the bench | yes |
| B51 | Dual scan walks both bands and pauses Watch | no |
| B52 | Tone search stops on the right tone | no |

B28, B48 and B49 are not used; the numbers are left free rather than renumbered so older notes and cards keep their ids.

B19 to B21 are the further checks already written in this document below. B22 to B25 come from the open bench items in `docs/lodestone/HANDOFF.md`: the CHIRP conversion import, the Companion contact log, the RAD950 hardware timing calibration, and the K1 Live View keypad with the handset remote-key confirmation. B26 is the non-transmit Bluetooth ordinary-data throughput measurement: record only the whole byte count and the duration in milliseconds, never the dump contents. B27 is the HF band outlook against WWV: compare the rough low, mid and high estimates with what you hear. B29 is the receive check for the four modes this slice added (Martin M2, Scottie S2, Scottie DX, PD50): a picture in each, from a bench encoder into a dummy load or a second receiver, saved whole on the radio. Follow [B31](#fm-broadcast-settings-from-the-phone) to compare the phone's FM broadcast settings with the radio menu. Record [HF-SI4732-01](#hf-mode-change-and-si4732-recovery) separately because it has no Companion checklist entry. B32 is the 300 s transmit timeout: key up into a dummy load with the timeout at 300 s and confirm the radio unkeys at five minutes with the beep after, and watch the heat throughout. B33 is the receive-only check for the SI4732 heard-frequency error: zero-beat WWV or another known carrier, record the offset, and keep every correction inside the BFO's range. Each stays open until it is run on a radio or a handset. B34 checks that the shortwave guide names WWV or WWVH from the radio's counter. B35 is the APRSLink email check: into a dummy load, never an antenna, with the callsign set and APRS mode on, log in to WLNK-1, send a short message and read the reply; it keys the transmitter by hand. B36 is the FT8 transmit check: into a dummy load, never an antenna, with the measured slope entered on the Companion's FT8 screen, send a message and check the eight tone levels and the 12.64 s run, then the Stop, link-loss, PTT and slot-end exits (the steps are the [FT8 transmit from Companion](#ft8-transmit-from-companion-firmware-caller) section); it keys the transmitter by hand. B37 is the drift check after transmitting: key into a dummy load, then measure the heard-frequency offset against B33 and confirm the correction stays inside the BFO's range. B38 is the receive-only gain check: compare the audio the Companion receives while the HF gain changes. B39 is the SSB voice check: into a rated dummy load, never an antenna, power Low, key a USB or LSB slot whose SsbTx parameter is on by hand, speak and release, and measure the PA output with a wattmeter and a second receiver (the steps are the [SSB voice on the radio](#ssb-voice-on-the-radio) section); it keys the transmitter by hand. B40 is the PA calibration check: into a rated dummy load, never an antenna, confirm the dummy load in More, Amplifier calibration, then at each of the six DAC points press PTT on the radio (the phone never keys), read the hundredths of a watt on a wattmeter in line while the radio is not keyed, type them and save; the radio drives each point at the factory Low level, keys at most 3 s per point, at least 10 s apart, for at most five minutes, and any front-panel key or a link loss drops the carrier. One step each: a remote PTT during the session is refused, Cancel while keyed drops the carrier at once, a second PTT inside 10 s is refused, and with the crossband repeater on a signal in during a session does not key into either side. The saved table rises from 0 to full scale, the drive stays at or below the Low level, the supply and temperature are inside their limits before each key-up, and the screen shows the resulting table or the refusal. B41 is the hold-BACK check: into a dummy load, never an antenna, key up by hand, hold BACK and confirm the radio stays on the Transmit screen and keeps transmitting, then release PTT and hold BACK again for home; it also confirms home says TX for a voice transmission. B42 is the receive-only frequency self-calibration: measure the SI4732's residual offset against WWV/WWVH or a signal generator with the stored correction applied, enter it in More, Radio settings, group 10, and the app stores the stored ppm plus the residual in Lodestone's own settings. A second run's residual is within 1 ppm of 0 and the saved value stays within 1 ppm. B43 is the release check into a dummy load: key up, then while the radio is busy release PTT and confirm it unkeys at once with no second key-up. B44 is the two-PTT check into a dummy load: hold two PTTs, release one and confirm the other keeps the radio keyed, then release the last; the VOX part presses PTT while VOX has the transmitter and stops talking. B45 is the crossband check into a dummy load: with APRS mode on C, a repeater with C as a side is refused, and one running stops before C is retuned when APRS takes it. B46 is the beacon check into a dummy load: with Beacon Off and After voice TX on, a voice transmission asks for a beacon that must not go out when Beacon is next turned on. B47 is the time-out check into a dummy load: key up, leave the Transmit screen, and confirm the radio unkeys at the 0 8 1 time-out with the beep after, with no key-up replayed. B50 is the phone push-to-talk check: into a dummy load, never an antenna, with power low, enable Phone PTT (MENU 0 9 2 6) with Remote keys on, hold the Companion hold-to-talk button and confirm carrier into the load, then walk every release (finger up, app background, page change, disconnect, keepalive silence and the radio's own PTT) and confirm no carrier after each; it keys the transmitter by hand and the operator confirms the load before any step. B51 is the dual-scan check: receive only, turn Dual scan on (0 1 6), walk a zone with stops on both bands and confirm both chips, a call on either as the hit, PTT, menu release and Watch paused. B52 is the tone-search check: receive only, stop on the matching CTCSS tone, prompt silence when the carrier drops, and an AM scan beside a watched slot. The steps and pass criteria for each are in `companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt`.. The steps and pass criteria for each are in `companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt`.

## HF band outlook against WWV

Verifies B27. It sends no radio command and keys nothing: open the More, HF outlook screen, tap Refresh, and compare the rough low, mid and high band estimates with what you hear on a quiet band. The rule under test is the one the screen states: K 5 or higher makes every band Poor, K 3 to 4 caps every band at Fair, and otherwise the flux picks the bands (high about 120, mid about 100, low Good below about 150).

1. In Companion, More, HF outlook, note the flux, A and K values.
2. Tap Refresh and confirm the numbers update.
3. Compare the low, mid and high estimates with band conditions.
4. Pass: the estimates match within their rough tolerance, including after a failed refresh that keeps the last good numbers.

## Bluetooth ordinary data throughput

Verifies B26. It does not key the transmitter and it sends no radio command: it only times an ordinary Bluetooth data readback and records two numbers. Never record or share the dump contents.

1. Over Bluetooth, run an ordinary data readback (a large `ui radio` or `dump`) and note the whole byte count it reports.
2. Note the duration in milliseconds the readback took.
3. In Companion, Bench tests, enter the whole byte count and the duration in milliseconds under Bluetooth throughput (B26).
4. Pass: the report shows the byte count, the duration and the computed B/s; a missing or invalid field reads unknown, and no dump contents appear.

## Shortwave guide

Verifies B34. It does not key the transmitter and it sends no radio command: the radio's own frequency counter is read.

1. On the radio, open Frequency counter (MENU 0 3 2) and set it on a WWV or WWVH frequency: 2.5, 5, 10, 15, 20 or 25 MHz for WWV, or 2.5, 5, 10 or 15 MHz for WWVH.
2. In Companion, open More, Shortwave guide.
3. Pass: the guide names the station on that frequency. The frequency is read from the radio's counter; the app never tunes.

## APRSLink email

Verifies B35. It keys the transmitter: into a dummy load, never an antenna, with the radio's callsign set and APRS mode on. The login password is typed for the exchange and is never stored.

1. In Companion, open More, APRSLink email, type the Winlink password and log in to WLNK-1.
2. Compose a short message to an address, send each line, and finish with /EX.
3. List the inbox and read the reply.
4. Pass: each line is acknowledged, the message is delivered, and the reply reads. The radio's own APRS transmit rules (path, Dry TX) apply.

## SI4732 drift after transmitting

Verifies B37. It keys the transmitter: into a dummy load, never an antenna. The heard-frequency correction is the BFO-only one from B33.

1. Receive WWV or another carrier of known frequency and record the offset as in B33.
2. Key the transmitter on an HF frequency into the dummy load, then unkey and let the receiver settle.
3. Measure the same carrier again and record the new offset against the first.
4. Pass: the drift is recorded and the implied correction stays inside the BFO's +/-16383 Hz range.

## AGC gain in the audio to the Companion

Verifies B38. It does not key the transmitter and it sends no radio command: it only listens (AUDIO) over the cable.

1. Connect the radio by cable and start listening (AUDIO) in the Companion or the host tool.
2. Receive a steady HF signal and note the audio level.
3. Change the HF gain between Auto and a fixed value and note the audio level again.
4. Pass: the gain change reaches the audio stream; the received audio level follows the gain.

## Transmit effect of the compiler size changes

Every step of the size work recompiles the transmit code. After a build that carries the changes, run these on a handheld into a dummy load; never key a real antenna.

1. Key-up and unkey timing: key the PTT, speak a short phrase, release. The carrier is at full power at the first key-up and reads 0 W at release, with no delay and no tail.
2. APRS into a dummy load: send 20 APRS beacons with the beeps either side; a decode returns after 5 beacons and none is lost.
3. Voice into a dummy load: send a voice message and cancel it mid-send; the carrier drops at once and the next key-up is clean.
4. Redraw speed: open a busy channel and the message thread while transmitting; the screen keeps up with no missed frames.
5. SSTV receive: receive a PD120 image; the picture completes and the mode reads PD120.

Pass: full power at key-up, 0 W at release, no lost beacons, no stuck carrier, a smooth redraw and a complete PD120 image.

## HF mode change and SI4732 recovery

**HF-SI4732-01** is a manual, receive-only check. Leave the transmitter off.
Record the ID, firmware build and result in your bench notes. Companion excludes
this check from its checklist and report totals.

1. On the radio, open HF mode (MENU 0 3 3) at 27 to 29 MHz.
2. Switch AM to FM, and FM back to AM, without moving the frequency; the audio and the mode label must change each time.
3. Leave HF mode and re-enter it ten times, staying on the same frequency; each entry must tune and play.
4. Pass: every switch and every re-entry takes effect, with no stuck mode and no silent receiver.

## SI4732 heard-frequency error against WWV

Verifies B33. It sends no radio command and keys nothing: no key-up and no dummy load. Record the tuned kHz,
the displayed frequency at zero beat and the correction it implies in your bench notes.

The SI4732 hears a little off the frequency shown, and the error repeats for each tuned kHz (up to about
300 Hz on one radio measured by PocketFox). `correction_hz` in `crates/ferrite-core/src/ssb.rs` is 0 until
this measurement fills it, so the numbers below are what the owner records to set it.

1. On the radio, open HF mode in USB with the SSB patch loaded. Leave the transmitter off.
2. Tune to a known carrier: WWV on 5, 10, 15 or 20 MHz, or another station whose frequency you know to 1 Hz.
3. Zero-beat the carrier: nudge the frequency in 10 Hz steps until the carrier is a steady tone. Record the
   frequency the radio shows (D) and the carrier's true frequency (T).
4. The error is heard minus shown, so at zero beat it is T - D, and `correction_hz` is its opposite: D - T.
   Record that number for the tuned kHz.
5. Repeat at several tuned kHz across the band, including the lowest and the highest you use, and in more
   than one band. The error repeats per tuned kHz, so a correction table may key on the tuned kHz.
6. Check each correction stays inside the BFO's +/-16383 Hz range. With a correction in place the tune
   command is unchanged, so the radio still tunes to the same grid point and only the heard frequency moves.
7. Pass: the offsets repeat within a few Hz on a second run, every correction is inside the BFO range, and
   the tuned frequency is the same before and after the correction.

## FM broadcast settings from the phone

Verifies B31. It does not key the transmitter and sends no transmit path: it only reads and writes the settings record over Link.

1. Connect over Link and open More, Radio settings, group 2.
2. Change the FM step, AGC, monitor and sleep, and tap Save FM broadcast. The screen reports a matching read-back.
3. On the radio, open `MENU 0 2 5` and compare the four values with what the phone shows.
4. Change one value on the radio, then save a different FM value from the phone. The value changed on the radio stays.

Pass: the radio's `MENU 0 2 5` matches what the phone saved, and a value changed on the radio is not reverted by a phone save.

## A muted or off broadcast slot cannot be heard, and off powers the receiver down

Verifies BCR-6.1 (upstream `ebb3d1bd` #679 and `a580dc9f` HF-19). Receive only: it does not key the transmitter. Before this change the SI4732 powered up unmuted and stayed unmuted while its slot was muted from the start, so a broadcast slot muted from the start kept playing and leaked whenever another slot opened the shared speaker, and an off slot left the chip running.

1. Switch the radio off and on. Tune slot A to a broadcast station in the band (87.5-108 MHz), so the broadcast plays and its card shows the station, and tune slot B to a strong FM channel.
2. Press \* once on slot A (HOME-15: muted). The station stops. With slot B active, open the speaker with a signal on B (or press keys with key beeps on): only B is heard, never A's station underneath it.
3. Press \* again within a second (HOME-15.1: \* \* turns the slot off). Slot A's card shows off. On the cable terminal run `ui radio` and read the receive lines: no FM broadcast receiver is on, where the release before this one left the SI4732 running for the off slot.
4. Press \* a third time to put slot A on. The broadcast plays again from the same station.
5. With slot B active and a known AM signal present, tune to 7.200 MHz (40 m) and enter HF mode in AM. Below 18 MHz the radio uses the SI4732 for AM. You should hear the signal immediately without pressing another key.

Pass: every step as written. A muted broadcast slot heard under another slot's audio, an off slot still showing an FM receiver in `ui radio`, a broadcast that does not come back with \*, or silent HF AM is a fail; note the step and save the `ui radio` output.

## Packet terminal: dial, send a line and release

Verifies the connected-mode packet terminal (M5 slice 3, screen C3f). The radio dials a peer you run on the
bench; the test's own `Packet` peer answers. It keys the transmitter: put a dummy load on both radios, run the
peer at low power, and keep the session on the packet frequency at 1200 baud.

1. Set a callsign (MENU 0 1) and turn KISS off (MENU 0 2 7). Put the radio on the packet frequency and open the
   APRS list (MENU 0 5), then the last row, Packet. Type a peer's callsign as the target and press OK. The
   header reads `Try 1/6` while it dials.
2. With the bench peer running, the header reads Connected and the pane shows the peer's frames. Press 1 on the
   radio: it sends the stored line `L`. The peer answers, and the pane shows both directions.
   With default shortcuts, verify that 0 opens a blank editor. Cancel it and check that 2, 3 and 4 send
   `R`, `S` and `B` respectively. Reconnect if the peer signs off after `B`.
3. Press 2, 3 and 4 in turn: each sends its stored line (`R`, `S`, `B`). Press 0 and type a line, then OK: the
   line goes out once and is not stored (a later 0 opens the editor again). Press 5 and type a line, then OK: it
   is stored, and a later 5 sends it.
4. Turn the knob and press the up and down keys: the pane scrolls back through the transcript and forward again.
   Press BACK: the session releases and the APRS list comes back.
5. Leave the peer down and press OK again: after six tries the header reads Not connected and the radio drops the
   session, so the screen is usable again.

6. Press BACK, then OK again: the first session ends with a DISC the peer sees, and a second session opens
   (a radio that keeps its one session per boot refuses the second).
7. With the peer keyed (a carrier on the packet frequency), press 1: the frame waits for the channel to clear
   rather than keying over the peer.
8. Hold the carrier past five seconds: the pane reports the channel busy and the frame is dropped. Drop the
   carrier and press 1 again: the line goes out with no reboot. While a beacon or another automatic frame is
   due with the session open, pressing 1 never replaces it: the session frame waits its own turn.
9. With another transmission owning C (hold the microphone PTT, or start an SSTV picture), press 1: the stored
   line waits instead of keying. End the other transmission: the line goes out.
10. Press 1 and immediately press BACK while the frame is keying: the session releases and the frame still goes
    out. Open a new session and press 1: the new line goes out, and the previous session's finished handoff
    does not take it.
11. Repeat with the channel busy and cancel the dial before the channel clears. Verify that the
    previous dial never starts after release and the peer sees the release frame. Reopen to the
    same peer. A late confirmation must not consume the first frame of the new session.
12. In the offline packet simulator, refuse one frame for 2,000 processing turns. Expect one
    attempt and one refusal log entry. Repeat with key-up blocked and with no reply from the
    simulated radio. In each case the task releases the frame and accepts a fresh offer.

Pass: every step as written. A peer that never answers and leaves the radio stuck in Try, a stored line that is
not sent, a transcript that will not scroll, a line 0 that is stored rather than sent once, BACK that does not
release, a second session that will not open, a frame that keys over a busy channel, a line that never goes
out after the channel clears, or a line lost when the session changes is a fail; note the step and save the
transcript.

## Transmit timeout at 300 s

Verifies B32. It keys the transmitter: use a dummy load, never an antenna, and watch the heat throughout.

1. On the radio, open `MENU 0 8 1` and set the timeout to 300 s (5:00). On the phone, More, Radio settings, group 8 shows the same 300 s choice.
2. Key up on an unused frequency into the dummy load and leave it keyed.
3. At 4:50 the transmit bar turns amber (the 10 s pre-alert). At 5:00 the radio unkeys, shows "TX timeout", and beeps once after the unkey.
4. Release PTT. Set the timeout back to its previous value.

Pass: the radio unkeys at five minutes by its own timeout, the beep sounds after the unkey, and nothing is hot enough to worry about.

## Hold BACK with PTT held

Verifies B41. It keys the transmitter: use a dummy load, never an antenna, and watch the heat throughout.

1. Key up by hand on an unused frequency into the dummy load. The Transmit screen shows and the radio is on the air.
2. Hold BACK. The radio stays on the Transmit screen and keeps transmitting; the held BACK is a long D on air. Release BACK, then release PTT, and hold BACK again for home.
3. Key up again and, while keyed, bring home up another way (leave the screen timeout to run, or use the app). The keyed slot's card says TX with its red border.
4. Release PTT. The TX word goes at the unkey.

Pass: hold BACK never leaves the Transmit screen or a satellite's while PTT is held, the D ends with the key, and home shows TX for a voice transmission until the unkey.

## Ferrite 0.9.20 transmit fixes on the bench

Verifies B43 to B46. Each keys the transmitter: use a dummy load, never an antenna, and watch the heat throughout.

1. B43: key up on an unused frequency, then while the radio is busy (right after a mode change, a scan start or a burst of keys) release PTT. The radio unkeys at once, with no second key-up.
2. B44: hold PTT A and PTT B together, release one (the radio stays keyed), then release the other (it unkeys). With VOX on, let speech key, press and hold PTT, stop talking (it stays keyed), then release PTT (it unkeys).
3. B45: with APRS mode on C, try to start a repeater with C as a side (refused, saying what holds C). Start one with C free, then turn APRS mode on: it stops before C is retuned.
4. B46: with Beacon Off and After voice TX on, key a voice transmission and release, then set Beacon to Manual: no beacon goes out. Trigger Beacon now: it goes.

Pass: a release always stops the radio, the last PTT release always unkeys, a repeater never runs on a slot APRS or KISS holds, and a beacon asked with Beacon Off is dropped.

## A time-out on any screen

Verifies B47. It keys the transmitter: use a dummy load, never an antenna, and watch the heat throughout.

1. On the radio, open `MENU 0 8 1` and set the time-out to 30 s. Key up on an unused frequency into the dummy load.
2. Leave the Transmit screen (let a menu time-out run, or use the app).
3. At 30 s the radio unkeys, shows the time-out and beeps once after the unkey.

Pass: the radio unkeys at the time-out whatever screen is up, and no key-up is replayed.

## Cable recovery checks

Use [the stock recovery guide](BACKUP.md) and a spare radio. The following checks stay manual.

- R01 Factory loader starts over USB without the application.
- R02 Save a full backup from the same radio.
- R03 Verify stock provenance and calibration.
- R04 Reopen and verify the saved bundle after reconnecting.
- R05 Check available phone storage.
- R06 Verify the wired restore plan without writing.
- R07 Restore the matching stock image on a spare radio.
- R08 Enter the loader after an application failure.
- R09 Retry an interrupted application transfer on a spare radio.
- R10 Compare settings and calibration after restore.
- R11 Check the shared report for private data.

The sections below are further checks, one per change. Each one needs the radio in hand and says so when it keys the transmitter.

## Saved microphone gain after restart

Manual check for VOX-15.3. Use the low-power dummy load setup above. Only the operator may key the radio.

1. Record the original Mic gain setting. Set it to 10 and measure the deviation with a fixed audio input on the bench.
2. Save the setting and restart. Before opening the settings menu, repeat the measurement with the same input. The deviation should match the reading before restart within measurement repeatability.
3. Repeat for 11 and 12. Compare with 9 to make sure the setup distinguishes the levels. If it cannot, record the result as inconclusive.
4. Restore the original setting.

## A failed SSB patch load is made again

Verifies `lode-ssb-patch-retry` (Ferrite `f39addb9` and `3b3a3295`). What the radio transmits has not changed, and no step keys the transmitter. Watch the lines of the cable log that start with `hf`.

1. Enter HF mode in USB on 7.200 MHz with the SSB patch stored. The log shows `hf ssb patch ms` and then `hf si ssb ok`, and speech is clear.
2. Change to LSB, CW and back to USB. No new `hf ssb patch ms` line appears: the patch is kept.
3. Change to AM and back to USB. A new `hf ssb patch ms` line appears before `hf si ssb ok`.
4. Tune from USB on 14.200 MHz to AM on 28.400 MHz, then back to USB. A new `hf ssb patch ms` line appears again.
5. Leave HF mode and enter it in USB 5 times. Every entry has its own `hf ssb patch ms` line.
6. Only on an opened bench radio: hold the SI4732's reset line low while you enter HF mode in USB. The screen says "SSB failed. Tune to try again." within about 2 seconds, and the keys still work. Let the reset line go and turn the knob one step. The bar runs, `hf si ssb ok` follows, and the message is gone.
7. With USB playing on the SI4732, pull its reset line low and let it go while it is in use, then turn the knob across 28 kHz twice. The whole load runs the second time and sound returns. Until the follow-up fix the screen kept saying "SSB failed. Tune to try again."

Pass: every step as written. A silent second tune in step 7 is a fail. If step 6 is not possible, mark it Skip: the load that fails part way is tested on a model of the chip only.

## M3 threads: every stored message shows

Verifies `lode-m3-threads` (grouped APRS thread list and open thread). It does not key the transmitter.

1. Fill the message store with more than 12 messages from one callsign-SSID (the simulator's `Messages` fixture or a long chat) and leave only the oldest unread.
2. Open Messages. The thread row shows the full count and a new mark; the list header counts one new message.
3. Open the thread. Every message is listed oldest first, the header says "N messages, 1 new", and the unread dot is on the last row.
4. Repeat with more than 12 different callsigns: each one has a row.
5. Pass: the counts in steps 2 and 3 agree, nothing is missing, and scrolling a store of several hundred messages stays smooth.

## APRS-31: the beacon waits for a GPS fix

Verifies `lodestone/lode-ferrite-0916-s4` (upstream `704547fb`, APRS-31 decision 581). It keys the transmitter: dummy load, power set low.

1. Set the position source to GPS and turn GPS on with no fix yet (indoors, antenna covered), and wait for a beacon slot.
2. No beacon goes out carrying the fixed position as if it were a fix.
3. Turn GPS off: the next beacon carries the fixed position.
4. With a fixed position set and GPS in Auto: while the receiver is off, beacons carry the fixed position; open the GPS screen so the module powers up with still no fix, and the next slot sends nothing.
5. Pass: step 2 sends nothing position-like, steps 3 and 4 send the fixed position only while the receiver is off.

## GPS-25: Auto keeps the last fix while the module sleeps

Verifies `lodestone/lode-gps-auto-fix` (upstream `64d15820`, GPS-25, ferrite#749). It keys the transmitter: dummy load, power set low.

1. Set the position source to GPS, GPS to Auto, and a fixed position in Position Entry (`0 6 9`); leave "beacons send the fixed position" (`0 5 5 4`) off, so the beacon uses the receiver's fix. Take a real fix.
2. Fresh fix: while the module is powered and the fix is seconds old, open the APRS card: the Beacon holder says "GPS fix". Wait for a beacon slot: the beacon carries that position.
3. Sleeping module: leave the radio alone until Auto powers the module down (nothing needs a position, and the status bar's GPS mark goes out, GPS-6), with the fix still under three minutes old. The Beacon holder still says "GPS fix", and the next beacon slot carries the last position, a few minutes old. The module does not power up to get a new one.
4. Fix past three minutes: keep the module asleep and take no new fix for more than three minutes. The Beacon holder now says "fixed pos", and the next beacon slot carries the fixed position, as if the receiver were off.
5. GPS Off: with a fix under three minutes old, set GPS Off. The Beacon holder says "fixed pos" at once, and the next beacon slot carries the fixed position; the last GPS position is gone.
6. Pass: step 3 sends the position from the fix (a few minutes old, not the fixed one) without waking the module, and steps 4 and 5 send the fixed position.

## PIN-11: nothing sent while the power-on PIN is up

Verifies `lodestone/lode-ferrite-0916-s4` (upstream `8753a568`, ferrite#604). It keys the transmitter: dummy load, power set low.

1. Set a power-on PIN, APRS beacons on, and power the radio on: the PIN ask shows, the speaker is silent.
2. Key PTT: nothing keys. Wait for a beacon slot: no beacon goes out, not even a listening check.
3. Enter the right PIN: the speaker comes back, and the next beacon slot sends.
4. Pass: silent and nothing sent in steps 1 and 2, normal audio and beacons in step 3.

## SAT-10.1: PTT on a pass page keys the uplink

Verifies `lodestone/lode-ferrite-0916-s4` (upstream `d3d0f943`). It keys the transmitter: dummy load, power set low.

1. With C the active APRS slot, open a satellite pass page during a pass.
2. Press PTT: the uplink keys (the transmit screen shows the uplink frequency), no Send Message screen opens.
3. Release PTT: the uplink unkeys at once.
4. Pass: keyed only while held in step 2, released in step 3, never a message screen.

## HF-23.2: PTT in HF mode with C active

Verifies `lodestone/lode-ferrite-0916-s4` (upstream HF-23.2). It keys the transmitter: dummy load, power set low.

1. With C the active APRS slot, open HF mode.
2. Press PTT: the HF frequency keys, no Send Message screen opens.
3. Lock the keypad and press PTT: the locked toast shows, nothing keys.
4. Pass: HF keyed in step 2, nothing keyed in step 3.

## A key-up that waited is dropped when it is over

Verifies `lode-late-keyup`. The radio used to key for a moment, up to about 3 seconds late, when PTT was tapped while the SSB patch was loading. Every step keys the transmitter or tries to: a person keys by hand, into a 50 ohm dummy load, at Low power, with a wattmeter in line.

1. Set slot A to a channel you may transmit on. Enter HF mode in USB on 28.400 MHz. While the bar is filling, press EXIT to go home, press PTT for half a second and let go. The wattmeter stays at 0 W, and the cable log shows `tx dropped, already let go, slot 0`. Repeat 10 times.
2. Do step 1 again, but keep PTT held. The radio keys when the load ends, and drops to 0 W when you let go. Repeat 5 times.
3. Do step 1 again, but tap PTT twice and then hold it. The radio keys once, for the held press only.
4. With nothing loading, key slot A by PTT 20 times, some as quick taps of about a quarter of a second. Every press keys, and power drops to 0 W at each release.
5. Turn VOX on and speak 10 short phrases at home. Each one keys, and releases after the tail. Turn VOX off.
6. Send 10 APRS beacons, and have a second radio, also at Low power and into its own dummy load, send 5 APRS messages to this one. A second receiver or a TNC decodes every beacon and every acknowledgement.
7. Dial a DTMF sequence 5 times. Each goes out whole. If your build allows remote keying, key and unkey 10 times from the computer. Each one keys and releases.
8. Send one SSTV picture. It decodes cleanly on a second receiver.
9. On the satellite screen, key the uplink by PTT 5 times. Each press keys and releases.

Pass: every step as written. A carrier with PTT up in step 1, or a missing key-up in steps 2 to 9, is a fail; note the step and save the cable log.

## Shared register changes hold interrupts off

Verifies `lode-ferrite-0916-s2` (Ferrite's APRS fix `3a4a74b3`). ADC1's control register and the peripheral clock enables are now changed with interrupts off for one read and one write. Nothing should look, sound or transmit differently. Steps 1 to 3 do not key the transmitter. Steps 4 to 8 do: a person keys by hand, into a 50 ohm dummy load, at Low power unless a step says otherwise.

Receive:

1. Set the MCU clock to Dynamic (MENU 0 9 8 3); on Fixed the run hardly tests this change. Set slot C to 144.390 with APRS decoding on, GPS on and set to switch off around received signals, key beeps on and VOX off. Leave it on a busy channel, or a signal generator sending a packet every 30 seconds, for at least 8 hours. Press keys now and then so beeps fall near packets.
2. Read `ui radio` at the start, every hour and at the end. On the `decode` line, `frames` keeps rising as packets come in; on a bench build `captures` rises each time the squelch opens. Packets are still decoded in the last hour, with no restart.
3. In the same run the battery level and the MCU temperature in the `ui radio` readback stay believable (no drop to 0), and the GPS gets its fix back after each time it was switched off.

Transmit, into the dummy load:

4. Switch the radio off and on, then key slot A by PTT once each at Low, Mid and High, on VHF and on UHF. Power on the wattmeter comes up at once each time and matches the same radio on the release before this one. At release it drops to 0 W with no tail.
5. Send 20 APRS beacons, at least 10 of them started within a second of a packet being received. A second receiver or a TNC decodes all 20. None of them is a silent carrier.
6. Right after each of 5 beacons, let the generator send a packet. The radio decodes it.
7. Send one SSTV picture and cancel a second one halfway. The first decodes cleanly on a second receiver, and RF stops at once on the cancel.
8. Turn VOX on and speak 10 short phrases. Each one keys the transmitter, and it releases after the tail. Turn VOX off.

On a `tx-bench` build only, with Dry TX turned off by hand and the dummy load connected:

9. Arm `txtest afsk-bk` and key by PTT 5 times. The tone changes are steady and the cable log shows no more `txtest afsk-bk missed` changes than the release before this one.

Pass: every step as written. A missing key beep, a silent carrier, no power at a key-up, or decoding that stops until a restart is a fail; note the step and save the `ui radio` output.

## Receive goes on through sounds, a broadcast start and a dead capture

Verifies `lode-ferrite-0916-s3` (Ferrite `92ea0e65`, `01324eee`, `418e11f1` and `9e2b7b7f`). What the radio transmits has not changed. Steps 1 to 7 do not key the transmitter. Step 8 does: a person keys by hand, into a 50 ohm dummy load, at Low power.

`ui radio` on the cable terminal shows two new numbers. `decoder_gap`, on the `mcu` line, is the longest time in milliseconds between two reads of the weather alert receiver in the last 10 seconds, or 0 when it is not listening. `capture_restarts`, on the `decode` line, appears only after the radio has found its receive audio stopped and started it again.

1. Put slot A on a NOAA weather channel with Weather alerts on and key beeps on, and nothing else watched. Wait 20 seconds and read `ui radio`. `decoder_gap` is more than 0 and less than 80.
2. Press MENU and EXIT about once a second for 25 seconds and read it again. `decoder_gap` is still less than 80. The release before this one waited through each beep, about 100 ms.
3. Feed the radio a recorded SAME warning from a signal generator through a cable, never over the air. Leave the alert screen beeping, then send a second warning with a different event code. The second warning is shown too. Repeat 10 times, with the second warning at a different moment each time.
4. Turn on DTMF decoding on slot A, on a channel that is not a weather channel. Let the generator send a string of 16 digits, each 100 ms long, while you play a message sound. Every digit is shown.
5. With slot A on the weather channel, send the warning again and turn the FM broadcast on within half a second of its start. The alert is raised and the broadcast plays.
6. Enter HF mode in USB with the SSB patch stored. The bar fills smoothly, and `ui` sent during the load answers before it ends. Note how long the load takes: Ferrite measured about 3.3 seconds. Sound is normal afterwards. Then leave HF and enter it again 5 times.
7. Leave the radio for at least 8 hours on a busy APRS channel. Packets still decode at the end. If `capture_restarts` shows up, note its value and what the radio was doing: the radio recovered from a fault that should not happen any more. A number that keeps rising is a fail.

Transmit, into the dummy load:

8. Set slot A to a channel you may transmit on, then enter HF mode in USB on 28.400 MHz. While the bar is filling, press EXIT to go home, press PTT for one second and let go. Do it again from AM: in HF mode on AM, change to USB, change to FM while the bar is filling, then press PTT for one second and let go. Each time the load ends first, and the wattmeter stays at 0 W. After the load, USB refuses PTT, as before. At home, and in HF mode on FM, PTT keys and releases as usual.

Pass: every step as written. The simulator cannot check any of this, because the decoders, the capture and the broadcast receiver run only on the radio.

## DAC control changes hold interrupts off

Verifies `lode-dac-ctrl-shared`. The DAC's control register holds the PA drive (channel 2) and the transmit audio and beeps (channel 1). Each change to it is now made with interrupts off for one read and one write. Nothing should look, sound or transmit differently. Steps 1 and 2 do not key the transmitter. Steps 3 to 8 do: a person keys by hand, into a 50 ohm dummy load, at Low power unless a step says otherwise. Set the MCU clock to Dynamic (MENU 0 9 8 3) for all steps.

Beeps:

1. Switch the radio off and on, and do not transmit. Turn key beeps on and press 20 keys. Every beep sounds, at the same pitch and volume as on the release before this one, and the speaker is silent between them.
2. Play a message sound from its menu page 5 times. Every note sounds.

Transmit, into the dummy load, with a second receiver listening:

3. Switch the radio off and on, then key slot A by PTT once each at Low, Mid and High, on VHF and on UHF. The first key-up after power on gives full power at once. Each reading on the wattmeter matches the same radio on the release before this one, and drops to 0 W at release with no tail.
4. Press 20 keys again, now that the radio has transmitted. Every beep still sounds. The wattmeter stays at 0 W throughout.
5. Send 20 APRS beacons. Press keys right before and right after each one, so that beeps fall close to the key-up and the release. A second receiver or a TNC decodes all 20. None is a silent carrier, and power is steady through each one.
6. After each of 5 beacons, wait for the release and press a key. The beep sounds clean, with no packet noise in it.
7. Send one SSTV picture and cancel a second one halfway. The first decodes cleanly, and RF stops at once on the cancel. Press a key right after the cancel: the beep sounds.
8. Key by PTT straight after a beacon ends, 5 times, and speak. The voice is clean on the second receiver, with no tone or hum under it.

Pass: every step as written. A missing beep, a silent carrier, low or no power at a key-up, power left after a release, or a tone under the voice is a fail; note the step and save the `ui radio` output.

## Restore answers while the PC listens

Verifies `lode-restore-term-out-lock`. It does not key the transmitter, and it erases and writes nothing: it only asks for checksums. Use a `tx-bench` build, because only a bench build sends audio all the time. Have a verified backup of this radio first.

1. Connect the cable, switch the radio on, and close every other program that uses the cable.
2. From the repository folder run `python3 tools/restorelisten.py PORT`. The radio shows "Back to stock".
3. Wait for the result line. It takes a few minutes.
4. Switch the radio off and on. It starts as usual, with its channels and settings as before.

Pass: the last line is `PASS`, which means 20000 good answers, 0 lost or wrong, and more than 1000 audio frames in between. With fewer audio frames the run proves nothing, and the tool says `NO RESULT`. It stops early with `FAIL` if the radio does not answer START, or 10 requests in a row. On the release before this one a few answers may be lost. If none are lost there, the fault may still have been present, because it needs a very short moment.
## A beep cannot stop a playback, and a cut playback cannot hang

Verifies `lode-tone-playback-owner`. A tone and a playback share DAC1 and TMR6. A tone now refuses while a playback owns them, and a playback that gets no half for 50 ms stops; a packet playback stops when the carrier goes. Steps 1 and 2 do not key the transmitter; steps 3 to 5 do, into a 50 ohm dummy load at Low power unless a step says otherwise.

1. Switch the radio off and on. Turn key beeps on, press 20 keys with no transmit. Every beep sounds, at the same pitch and volume as on the release before this one, and the speaker is silent between them.
2. Send an APRS beacon and press a key while it plays. No beep sounds (beeps are skipped while keyed, by design). The beacon goes out intact and decodes on a second receiver.
3. Send 20 APRS beacons, pressing keys around each one. All 20 decode; none is a silent carrier; `ui radio` decode keeps rising.
4. Send one SSTV picture. Cancel a second halfway with BACK. RF stops within about a third of a second, not 140 s; once RF has stopped, a beep sounds; the first picture decodes on a second receiver.
5. After step 4, receive APRS for a few minutes. Decoding continues with no restart, and later sends are not silent carriers.

Pass: every step as written. A missing beep, a silent carrier, decoding that stops until a restart, or an SSTV cancel that holds RF is a fail; note the step and save the `ui radio` output.

## SCAN-28: a channel scan receives as each stop does

Verifies the port of Alex Harvey's upstream SCAN-28: while a channel list scans, each stop is tuned with its own mode,
bandwidth and receive tone, and the slot's own settings come back when the scan ends. It does not key the transmitter.

1. On a slot set to FM narrow with no tone, start a channel list that contains an AM channel (for example 88.5 MHz, AM,
   tone 88.5) and one FM channel.
2. Watch the card while it walks. On the AM stop the mode chip reads AM and the tone chip reads 88.5; on the FM stop they
   read the FM channel's own values, not the slot's.
3. Stop the scan with Stop. The card returns to the slot's own FM narrow, no tone, and the receiver shows that.
4. End it on a hit with Resume "Stop" instead. The slot moves onto the hit's channel (its number and name show, not
   the start channel's) and keeps that channel's mode, bandwidth and tone; a key-up then plans transmit from that
   channel. A scan that ends with nothing left puts the slot's own back.
5. Pass: every stop reads as its own channel, a normal end restores the slot's own, an end on a hit leaves the slot on
   that channel with that channel's settings and transmit plan, and nothing keys.
## Battery Save keeps a watched slot's turns

Verifies WATCH-8.1 (Ferrite `681a0e4f`). Receive only; it does not key the transmitter.

1. Set A and B to channels on the same band and the same chip, with A active.
2. Turn on APRS mode so C is kept on the other chip, then turn on Battery Save.
3. Put a steady signal on B's frequency (a second radio into the dummy load, or a shielded coupler) and listen.

Pass: with Battery Save cycling the receivers, B's signal still opens the speaker in its turns, alternating with A. Before this change every wake gave the shared chip back to A, and B was never heard between sleeps.

## Bounded UART sends still complete

Check that the GPS, cable and Bluetooth ports still work after the change to bounded UART waits. Keep the transmitter off.

1. Set the position source to GPS and turn GPS on with a clear view of the sky. Wait for a fix. Check that the GPS page shows a position and the GPS count rises.
2. Over the cable, run `help`, a large `dump`, then `help` again. Check that each response finishes and the prompt returns. Check the cable output directly because `bt stat` reports a different port.
3. Over Bluetooth, record `bt stat`, run an ordinary data readback and the B26 throughput check, then record `bt stat` again. Check that the transmit count advances and the receiver got the entire response.

A polled write counts bytes handed to the UART. An asynchronous send counts the buffer when accepted. A busy port that times out rejects the new buffer without adding its length. The counter alone cannot prove delivery.

Pass if GPS gets a fix, both data transfers finish, and the radio responds afterwards without a restart. A hang or a short response fails the check. Record the port and step and save the `ui radio` output.

## Speaker mic: cable quiet and its own gain

Verifies the speaker mic bias and cable hold (SND-14, VOX-15.4). It does not key the transmitter and sends no radio command.

1. With no speaker mic in, connect a programming cable and confirm Console answers `HELLO` with the radio's version (the UART works as before).
2. Plug a speaker mic into the side connector. The radio shows the speaker mic icon and the cable stays quiet: Console gets nothing while the mic is in (no noise on the mic bias).
3. With the speaker mic still in, send `HELLO` from Console: the radio answers (the pin goes back to the UART for that session), then goes quiet again after the session ends.
4. Open `MENU 0 8 3` and confirm two items: Radio mic (1-12) and Speaker mic (1-12, default 9). Set Speaker mic to a different value, release, and key up on a dummy load: the speaker mic's gain follows its own setting, not Radio mic's.
5. Unplug the speaker mic and confirm the cable answers Console again.

Pass: the cable is quiet while a speaker mic is in (no UART noise on the mic), Console still answers through the mic (ferrite#421), and Speaker mic gain (0 8 3 2) moves its own level without touching Radio mic's.

## Transmit timeout warning beep

Verifies TX-30.6 (ferrite#537): a short beep 30 s before 0 8 1's timeout. It keys the transmitter.

1. Open `MENU 0 8 1` and set the timeout to 60 s.
2. Key up on an unused frequency into a dummy load and leave it keyed.
3. At 30 s (half the timeout) a short beep sounds on the radio's speaker while still keyed. On a monitor receiver, the carrier goes quiet for about 0.2 s (the microphone off for the beep).
4. At 60 s the radio unkeys with the usual timeout behaviour.

Pass: the beep comes 30 s before the timeout on the speaker, the microphone drops out for it (about 0.2 s of quiet carrier on a second receiver), and the timeout itself still works. Not for data key-ups: APRS and SSTV send with no beep.

## APRSLink email over WLNK-1

Run steps 1 through 8 only when the screen and radio gateway are available. These checks
key the transmitter. Use a dummy load, low power and a simulated [APRSLink](APRSLINK.md)
gateway on the bench. Keep the setup isolated from the air. Steps 9 through 12 use the
test gateway alone.

1. APRS on, a beacon sent so APRSLink knows your callsign, and the radio's APRS message retries at their default.
2. Compose to an invented address, one short body line, and send. The exchange is `SP <address> <subject>`, the line, then `/EX`; each waits for its ack.
3. Pass: every line goes out once in order and the gateway confirms `/EX`.
4. Cancel half way: no further line goes out after the cancel, and the report names how many went.
5. Lost ack: with the radio's retries used up, the exchange stops at the line that failed and does not start again from `/EX`.
6. Inbox: `L` lists the pending replies; `R#` reads one. A reply whose text is not numbered is shown exactly as it arrived.
7. Login: the password is typed for the session, never stored, and the RESP carries the three characters the challenge asks for.
8. Pass: steps 3, 4, 5 and 6 behave as written, and nothing anywhere records the password.
9. With the simulated gateway, start a fresh compose for each of `R2` and `K1`. Enter the command alone as a body line and verify the gateway receives only the opening `SP`. Confirm that ordinary prose such as `SPRING cleaning` still goes through.
10. Let the radio assign number 42 after the opening line. Return a late `ack1`, then `rej42`. Check that the app stops line 1 and that the radio receives one stop request for its peer and text.
11. Acknowledge the login prompt and withhold the challenge. Check that the app reports a missing challenge after 30 seconds. With a valid challenge, withhold the response acknowledgement and check that the error omits the answer.
12. Return a numbered list entry for 5 and answer `R5` with a body starting with 2. Check that only 5 appears in the list. Return no entries on the next `L` and check that the list is empty.

The screen shows this sentence before the first send: APRS is public, anyone can read this email.

## Voice audio filters: transmit and receive

Verifies SND-15 (Ferrite `41453360`), the BK4829's four voice filters as menu rows `0 8 8 6` to `0 8 8 9`. It keys the transmitter for the transmit checks; use a dummy load, low power and an unused frequency.

1. Open `MENU 0 8 8` and confirm four items: TX high-pass, TX pre-emphasis, RX high-pass, RX de-emphasis, each On by default.
2. Set all four Off. Save and power-cycle the radio: the four read Off again (they are one record byte at the end of the settings).
3. Receive: tune a slot to a clean FM signal with no CTCSS or DCS. With both RX filters On the received audio is the stock's; turn RX high-pass and de-emphasis Off and compare on the same signal: the sound is duller and hissier. Turn them back On.
4. Receive with a CTCSS tone: set a slot's RX tone, then turn RX high-pass Off. The tone still opens the squelch, so the high-pass stays in on a side with a tone (the radio does not cut it).
5. Transmit into a dummy load with the filters On: key up, speak, unkey. Repeat with TX high-pass and TX pre-emphasis Off: a second receiver hears flatter, less clipped speech. Return both to On.
6. With a sub-tone on the transmit side, turn TX high-pass Off and check on a second receiver that the sub-tone still goes out (the radio keeps the high-pass in on a side with a sub-tone).
7. Crossband repeater: start the repeater, then turn RX high-pass Off and confirm the repeated audio is unchanged from before, because the repeater does not take a voice filter.
8. Data: send an APRS burst with the filters Off and confirm it still decodes on a second radio, because APRS data keeps its own REG_2B.

Pass: every row changes only its own filter, the settings survive a power cycle, the tone/sub-tone guards hold on both sides, and neither the crossband repeater nor APRS data changes with them.

## SND-16 receive noise gate

Use a shielded signal source and leave PTT untouched.

1. Load settings saved before SND-16. Check that `0 7 5 7` reads Off and that all four voice filter settings are unchanged.
2. Listen to weak FM speech on a home slot. Toggle the gate while listening. Check for the stock gate with On and more continuous background hiss with Off. Verify that the receive filter settings stay unchanged.
3. Save On, restart and check that On persists. Repeat with Off.
4. Compare AM reception and APRS decoding at both settings with identical input. Neither should change. Check the crossband input selection in the simulator only.

## SSB bias and sequencing on the host

Leave the radio disconnected. Run `cargo test -p ussb` and
`cargo test -p ferrite-core ssbtx`. Check that silence produces zero bias,
the selected table controls the output and shutdown sets the bias to zero
before stopping the timer. A late sample must produce no writes and leave
the bias at zero until the next key-up.
Check that a second start fails before the first sample and after a stall.
Complete shutdown, then start the same simulator again. Verify that it accepts
the new session, rejects non-US plans and counts a gap of 500 microseconds
as three missed periods at 6 kHz.
Record the commit and both test results. These tests cannot establish the
calibration of a physical radio. Before any later hardware test, the operator
must confirm the transmit limits, attach a rated dummy load and verify the
idle bias. Do not transmit over the air for this check.

The host executor tests (`cargo test -p ferrite-radio ssbexec`) replay the key-up and every
exit on a recording radio and BK4829 bus, and cover the failure cases the model tests cannot:
a register read-back that disagrees, a chip whose key read-back fails, a failure part-way
through a key-up, the mic chip's restore, and a full action log. They still cannot establish
physical calibration.

## SSB voice on the radio

Verifies B39. It keys the transmitter: a rated dummy load, never an antenna, power Low. Key a USB or LSB slot whose
SsbTx parameter is on by hand, speak into the microphone, and release. On a second receiver through
the load, check that the opposite sideband is at least 25 dB down, that the carrier drops in pauses,
and that RF is 0 W at release with no tail. Measure the PA finals into the replacement `PaBias`
table (envelope in, DAC out, knee noted) and record the commit and the results. No agent keys a
radio; the operator confirms the transmit limits and attaches the load before any check, and nothing
is sent over the air.

With the same dummy load attached and power set to Low, have the operator repeat B39 for PTT release, an active-slot retune, disabling SSB and a link cut. Check for zero output before the receive settling delay, one 100 ms delay per exit, microphone release and no automatic restart. Check that a new request is required after FT8 ends and after a stop retry.

For B39 and B36, keep the rated dummy load attached and power on Low. Have the operator enable watch and change squelch during a run. Check that the speaker stays quiet, the carrier stays on frequency and receive returns on the same channel after release. For B36 repeat in HF mode and measure the 12.64-second slot. Record any delay before receive resumes.

For B36 and B39, use the same rated dummy load and Low power. Have the operator change the receive correction and Battery Save or Low Power during the run. Verify that the carrier stays put, the new correction applies on return to HF receive and the receiver follows the selected sleep cycle after its wake interval. Compare idle current with the reading before the run.

Keep fault injection in the emulator. Fail five LDO writes and send no further command. Verify that PA drive stays at zero and receive resumes after the automatic retry. Repeat with a persistent fault and check that retries occur at most once per 100 ms. Queue Stop behind FT8 start and verify that tone power never comes on. Simulate a battery drop under load in both modes and verify shutdown at the next sample.

With the radio disconnected, run `cargo test -p ferrite-radio txemu`. Check the command and cleanup matrix, cancellation during setup, FT8 followed by an SSB timeout, a stalled FT8 task, delayed trim updates and the 250 ms watchdog threshold across clock wrap. Verify that both chip selects get a POWER-off write at boot even when ID detection fails. Record the build revision, test output and any differences from the operator's measurements.

## FT8 transmit sequencer on the host

Leave the radio disconnected. Run `cargo test -p ferrite-radio ft8exec`. Check that a second
start is refused while the first is keyed and after the owner's `path_keyed` flag, that a conflict
that appears after planning (busy, PIN, CAT, remote, dry, a late start) is refused at start, that
the slot cuts off at the 79th tone and on a user stop, that every failure leaves nothing keyed and
the bias at 0 V, and that a second start is accepted only after a clean release. These tests cannot
establish the calibration of a physical radio.

Off-air bench, with a rated dummy load and no antenna: key the transmitter into the load at low
power and run `synthfsk cal`; read the gain-to-Hz slope on a receiver and enter it as the FT8 slope
setting. Start an FT8 transmission and check, on a second receiver through the load, that the eight
tone levels appear in order, that the run stops at 12.64 s, and that a user stop ends it at once.
Record the commit and the results. No agent keys a radio; the operator confirms the transmit limits
and attaches the load before any check, and nothing is sent over the air.

## FT8 transmit from Companion (firmware caller)

Host, no radio: `cargo test -p ferrite-radio ft8exec` runs the sequencer (the first tick writes the first
tone's gain, the slot ends at 12.64 s, a stop and every fault leave nothing keyed and the bias at 0 V);
`cargo test -p ferrite-app --features tx ft8_from_the_link` checks the Companion's frame (a valid request is
queued, a short frame, a tone above 7, remote keys off and a PIN lock refuse, and `FT8_STOP` queues a stop).
These tests cannot establish the calibration of a physical radio.

Off-air bench, with a rated dummy load and no antenna, the slope measured by `synthfsk cal` entered on the
Companion's FT8 screen:

1. Tune the radio to a USB dial frequency in a US data segment (14.074 MHz), attach the load, and press Send.
   On a second receiver through the load, check the eight tone levels in order and the 12.64 s run.
2. Press Stop mid-slot. Check the carrier is gone at once and nothing is keyed.
3. Send again, then close the link (Bluetooth off, or the cable out). Check the carrier is gone at once.
4. Send again, then press the radio's PTT. Check the FT8 slot ends at once and the PTT keys the radio.
5. Send again and let the slot run. Check it ends on its own at 12.64 s with the bias at 0 V.
6. With no slope entered, press Send. Check the radio refuses and nothing is sent.

Record the commit and the results. No agent keys a radio; the operator confirms the transmit limits and
attaches the load before any check, and nothing is sent over the air.

## SI4732 receive frequency correction

Receive only: no transmitter is keyed and no transmit register is written. The SI4732 hears a little off the
frequency shown (PocketFox reports up to 300 Hz, repeatable for each tuned kHz). The correction is one ppm
value, measured against a known carrier and stored in Lodestone's own settings (never the factory calibration),
applied to the SI4732 tuning only.

1. Open HF mode in USB with the SSB patch loaded and leave the transmitter off. Tune to WWV or WWVH on 5, 10
   or 15 MHz, or a signal generator of known frequency.
2. Zero-beat the carrier in 10 Hz steps and record the shown and true frequencies; the offset is shown minus
   true. Repeat at a second tuned kHz and confirm the offsets repeat within one ppm step.
3. On the phone, open More, Radio settings, group 10. Enter the reference carrier in MHz and the offset in Hz.
   The app computes ppm (rounded, inside +/-50) and shows it.
4. Confirm with Save correction. The radio reads the record back; only a matching read-back counts. Reset to 0
   restores no correction. Saving or resetting also ends a seek.
5. Tune again and confirm the heard frequency moved by the correction while the tune command is unchanged.

Host tests cover the sign, the rounding, the +/-50 ppm clamp and the correction at the top of the HF range.
The leakage method (a BK4829 reference into the SI4732) was left out because it writes transmit registers.
The Companion and the firmware ship together: the radio requires the 442-byte settings record, so an older
Companion's 441-byte save is refused whole rather than dropping the correction byte.

## B30. RTTY reception in Companion

Use a speaker and a synthetic 45.45 baud ITA2 recording of repeated RYRY TEST lines. No radio connection is needed.

1. Open More > RTTY and turn on Listen. Deny microphone access and check that the screen explains how to allow it. Grant access and listen again.
2. Play the sample with a 2125 Hz mark and 2295 Hz space. Check that complete lines appear. Stop, enable Reverse and play the same sample with the tones swapped. Listen again and check for the same text.
3. Leave RTTY and start FT8. Check that the microphone switches to FT8. Return to RTTY and check that listening stays off until you start it again.
4. While listening, put the app in the background. Check that capture stops. Restart the app with a fresh process and check that the decoded lines are gone.

## B50. Phone PTT from Companion on the bench

Host, no radio: `cargo test -p ferrite-app link::tests::phone_ptt` covers the gate (Phone PTT off refuses a
remote key-up and keepalive), the INFO bit, the settings round trip, a late ALIVE after a cut or an OFF never
re-keying, turning Phone PTT off ending a transmission; the
Companion unit tests cover the hold, the 500 ms keepalive, every release path and the button's hiding.

Who may key over the link: the cable is trusted (LINK-7). The BT513 BLE bridge takes a connection with no pairing
or bond (`companion/app/src/main/java/dev/lodestone/companion/transport/BleTransport.kt:126` `connectGatt`, no
`createBond`), so a Bluetooth press is refused unless the PIN lock is on and the session gave the PIN: `remote_ptt`
checks `by == BY_BT && !(pin_required && pin_ok)` (`crates/ferrite-app/src/link.rs`), and INFO bit 1 is clear on
that port so the app can show why. With the PIN lock off only the cable (and the terminal) keys; with it on, a
Bluetooth client gives the PIN over `AUTH` (LINK-30) and the press keys. Turning the PIN lock off while keyed over
Bluetooth ends it (`remote_tick`).

Off-air bench, with a rated dummy load and no antenna, power low:

1. On the radio, set Remote keys (MENU 0 9 2 5) and Phone PTT (MENU 0 9 2 6) to On. Connect the Companion over
   cable and open Live View. Confirm the hold-to-talk button is shown.
2. Hold the button. Check the carrier into the dummy load, and that the Transmit screen names the link (Remote
   cable). The radio's own microphone is the audio source.
3. Release the button. Check the carrier is gone at once.
4. Connect over Bluetooth with the PIN lock off. Check a press is refused with the reason and nothing keys.
5. Set the PIN lock on, connect over Bluetooth, give the PIN, and check the button is shown and a press keys
   (the Transmit screen says Remote BT).
6. Hold again, then background the app, rotate the screen, open another page, and close the link. Check the carrier
   is gone on each path.
7. Hold again, then press the radio's own PTT. Check the remote transmission ends and the PTT keys the radio.
8. Hold again, then hold BACK on the radio's Transmit screen. Check the radio stays on the Transmit screen and the
   transmission continues (B41); release the button to end it.
9. While keyed over Bluetooth, turn the PIN lock off. Check the carrier is gone.
10. Leave the button held with the app's screen off or the link silent for more than 2 s. Check the radio unkeys by
   its keepalive dead man.

Record the commit and the results. No agent keys a radio; the operator confirms the transmit limits and attaches
the load before any check, and nothing is sent over the air.

## B51. Dual scan walks both bands and pauses Watch

Receive only: the transmitter is never keyed and no transmit register is written. A zone (or a slot's zone with
digits) needs at least one stop on VHF and one on UHF, none needing the HF relay, and no more than 512 stops.

1. Open the Scan group, turn Dual scan on (0 1 6), and start a channel scan over the mixed zone. Watch the card:
   both chips are walked, and the scan stops on a call on either band without retuning the other chip away.
2. Press PTT. The scan stops and the radio keys the slot as a normal PTT would; the second receive path is off
   while keyed and comes back after the unkey.
3. While the scan runs, open any menu or another screen. The scan keeps its place, Dual scan keeps its setting,
   and Watch stays paused; leaving the screen does not leave the receiver on the other band.
4. Stop the scan and start it again on a single-band zone. It behaves as an ordinary scan, and Watch is not
   paused.
5. With APRS mode holding C on one chip and a slot on the other, listen: both receive paths stay on, each chip
   takes turns among its own slots, and the speaker takes the first slot that opens until it closes.

Record the commit and the results. Host tests cover stopping on either chip, the wrong-tone memory, a PTT and a
menu during the scan, and that no transmit command is issued. No agent keys a radio; nothing is sent over the air.

## B52. Tone search stops on the right tone

Receive only: the transmitter is never keyed and no transmit register is written.

1. Program two channels on one busy frequency with different CTCSS tones, and a third with no tone. Start Tone
   search. It stops only on the channel whose receive tone it hears, and names that tone.
2. With the strongest carrier present, drop it (stop the signal). The squelch closes promptly and the radio is
   silent again rather than hanging on noise.
3. Run an AM scan while another slot is watched. The scan keeps moving and the watched slot still takes its turns;
   a wrong tone on one stop does not hold either of them.

Record the commit and the results. Host tests cover the tone match, the drop's silence, and the AM scan beside a
watched slot. No agent keys a radio; nothing is sent over the air.
