# Lodestone handoff

This page is for a reader who takes over Lodestone after the current work. It says what the project is, whose work it builds on, how much memory the measured builds left free, what "done" has meant so far, what still needs a real radio, and what remains open. Every number here is copied from the plan or the license file in this repository. Where no such number exists this page says "not measured" and does not estimate one.

## 1. What Lodestone is

Lodestone is an unofficial build based on Ferrite, the free firmware for the Radtel RT-950 Pro handheld radio, plus the Lodestone Companion Android app. It is not supported by the Ferrite project, and it is a personal, noncommercial project built for its owner's own radio. In scope of this handoff, M0 builds and tests clean in Docker on the unmodified Ferrite base, and the milestones since then added the Lodestone name and mark, slot roles, the receive meter, channel packs, tracking, APRS maps, satellite Doppler, and the companion features the plan lists.

## 2. Credits

Lodestone is based on Ferrite by Alex Harvey and contributors (https://github.com/FerriteFW/ferrite, https://ferritefw.dev/). The imported revision is tag v0.9.8, commit 54a1c627d1365f6b0ef0462e8081e4a4d0413a01. Ferrite itself is under the PolyForm Noncommercial License 1.0.0 (LICENSE.md), kept unchanged with its Required Notice. Lodestone is a personal, noncommercial project. CHANGES-LODESTONE.md records the downstream changes. UPSTREAM.md lists the selected Ferrite v0.9.9 and v0.9.10 safety fixes and the v0.9.11 ports, with credit to AxisRay for the transmit screen and signal meter fixes and to ElectroBananas for the display timing measurements.

RAD-950 (`urad950`, https://github.com/RAD950-Mode/rad950) publishes a weak-signal digital mode specification and an embedded `no_std` decoder crate under the MIT Licence. Lodestone vendors `urad950` v0.1.13 at pinned commit `c010767c935d931556d5c74ce3ebbf06e629faf1` in digimodes/urad950 with its MIT licence and copyright notice kept in digimodes/urad950/LICENSE and THIRD-PARTY-LICENSES.md.

RadMod is a source of ideas and evidence only (modulation and computer-control plans, the context-aware Modulation menu, bench-testing guidance, the SSB and AM transmit findings in TODO.md); no RadMod code, images, text or stock bytes are used. The RadMod project README is at https://github.com/punk-kaos/Radmod, with no published licence identifier in the repository.

Hamlib (`rigctl` model `1020`, Yaesu FT-817), https://hamlib.github.io/, https://github.com/Hamlib/Hamlib, is a GNU LGPL-2.1-or-later library with GNU GPL-2.0-or-later CLI tools. It was used as a host and container test tool and protocol behaviour reference only; no Hamlib code is copied or linked into Lodestone. The Companion desktop CAT bridge implements the Hamlib default protocol for NET rigctl (model 2) on TCP port 4532.

## 3. Measured memory

The table below copies, for every Status row in docs/lodestone/PLAN.md that states RX or TX free bytes or a delta, the row name and the free bytes exactly as the plan states them. Rows that state only a delta or only a total are listed the same way, in the plan's own words. Rows with no measured free byte figure are not listed here.

| Status row | RX free (as stated) | TX free (as stated) |
|---|---|---|
| RAD950 (receive-only) | RX flash 871,060 / 984,473 B, RAM 74,324 / 77,824 B | TX flash 894,252 / 984,473 B, RAM 75,236 / 77,824 B (2,588 B free) |
| RX diagnostics (D6a) | RX flash 876,064 / 984,473 B, RAM 74,348 / 77,824 B (3,476 B free) | TX flash 899,432 / 984,473 B, RAM 75,244 / 77,824 B (2,580 B free) |
| Theme and display extras | RX flash 877,696 / 984,473 B (+1,632 B), RAM 74,348 / 77,824 B (3,476 B free) | TX flash 901,068 / 984,473 B (+1,636 B), RAM 75,244 / 77,824 B (2,580 B free) |
| Channel packs (US) | 3,124 B free RX RAM | 2,228 B free TX RAM |
| M2 Tracking | RX flash 892,068 B / RAM 74,804 B (3,020 B free, +104 B) | TX flash 914,904 B / RAM 75,700 B (2,124 B free, +104 B) |
| RAM prototype, rank 3 (shared audio DMA buffer) | RX flash 926,824 / 984,473 B, RAM 73,144 / 77,824 B (4,680 B free) | TX flash 950,972 / 984,473 B, RAM 74,072 / 77,824 B (3,752 B free) |
| AX.25 connected-mode core (M5 Packet, protocol layer) | RX flash 926,824 / 984,473 B, RAM 73,144 / 77,824 B (4,680 B free) | TX flash 950,972 / 984,473 B, RAM 74,072 / 77,824 B (3,752 B free) |
| ARISS APRS preset and SSTV PD120 | RX flash 930,920 / 984,473 B, RAM 73,152 / 77,824 B (4,672 B free) | TX flash 954,980 / 984,473 B, RAM 74,080 / 77,824 B (3,744 B free) |
| S-meter peak hold (0 7 3 5) | RX flash 931,344 / 984,473 B, RAM 73,160 / 77,824 B (4,664 B free) | TX flash 955,456 / 984,473 B, RAM 74,088 / 77,824 B (3,736 B free; +8 B RX and TX vs 88a60b4) |
| Live View keys (firmware + companion) | RX flash 912,984 / 984,473 B, RAM 73,616 / 77,824 B (4,208 B free) | TX flash 936,480 / 984,473 B, RAM 74,536 / 77,824 B (3,288 B free) |
| K1 Live View keypad (Companion) | RX flash 931,344 / 984,473 B, RAM 73,160 / 77,824 B (4,664 B free) | TX flash 955,456 / 984,473 B, RAM 74,088 / 77,824 B (3,736 B free; +0 B RX and TX vs a1ce8b5, companion-only change) |
| Net control (Companion, M12 part) | RX flash 931,344 / 984,473 B, RAM 73,160 / 77,824 B (4,664 B free) | TX flash 955,456 / 984,473 B, RAM 74,088 / 77,824 B (3,736 B free; +0 B RX and TX vs 6b24bf8, companion-only change) |
| CHIRP CSV convert (tools) | RX flash 931,344 / 984,473 B, RAM 73,160 / 77,824 B (4,664 B free) | TX flash 955,456 / 984,473 B, RAM 74,088 / 77,824 B (3,736 B free; +0 B RX and TX vs 816c36a, tools-only change) |
| Radiosonde receive (RS41) | RX flash 934,224 / 984,473 B, RAM 73,192 / 77,824 B (4,632 B free; +32 B vs 7260f9e) | TX flash 958,656 / 984,473 B, RAM 74,120 / 77,824 B (3,704 B free; +32 B vs 7260f9e) |
| Contact log (Companion, M11 part) | RX flash 931,332 / 984,473 B, RAM 73,160 / 77,824 B (4,664 B free) | TX flash 955,448 / 984,473 B, RAM 74,088 / 77,824 B (3,736 B free; +0 B RX and TX vs 6485442, companion-only change) |
| Compressed and Mic-E APRS positions | RX flash 914,708 / 984,473 B, RAM 73,616 / 77,824 B (4,208 B free) | TX flash 938,200 / 984,473 B, RAM 74,536 / 77,824 B (3,288 B free) |
| Flash safety (recovery bundle, stock version check, pinned reader) | RX flash 914,708 / 984,473 B, RAM 73,616 / 77,824 B (4,208 B free) | TX flash 938,200 / 984,473 B, RAM 74,536 / 77,824 B (3,288 B free) |
| Nearby repeaters (M2 to M4) | RX flash 925,476 / 984,473 B, RAM 73,648 / 77,824 B (4,176 B free) | TX flash 949,536 / 984,473 B, RAM 74,568 / 77,824 B (3,256 B free) |
| M3 APRS beacon schedule readout | RX flash 939,112 / 984,473 B, RAM 72,168 / 77,824 B (5,656 B free; 0 B vs master) | TX flash 963,560 / 984,473 B, RAM 73,096 / 77,824 B (4,728 B free; 0 B vs master) |
| APRS car radar (companion and firmware) | RX flash 937,552 / 984,473 B, RAM 73,192 / 77,824 B (4,632 B free; +0 B vs a6dacd7) | TX flash 961,992 / 984,473 B, RAM 74,120 / 77,824 B (3,704 B free; +0 B vs a6dacd7) |
| RAM rings (GPS 512 B, terminal 512 B) | RX flash 937,564 / 984,473 B, RAM 72,168 / 77,824 B (5,656 B free; +1,024 B vs 4ba3dc9) | TX flash 962,004 / 984,473 B, RAM 73,096 / 77,824 B (4,728 B free; +1,024 B vs 4ba3dc9) |
| Mock BBS (M5 Packet, host tests) | RX flash 937,564 / 984,473 B, RAM 72,168 / 77,824 B (5,656 B free; 0 B vs fe4b1df) | TX flash 962,004 / 984,473 B, RAM 73,096 / 77,824 B (4,728 B free; 0 B vs fe4b1df) |
| RAM prototypes, rank 1 and 2 (Link buffer, packed Members) | 4,208 B free | 3,288 B free |
| Full APRS digipeater | RX static free 3,312 B | TX static free 2,392 B (+24 B net) |
| Connected-mode AX.25 session hardening (M5 Packet slice 1, protocol layer) | 5,656 B free (0 B vs master) | 4,728 B free (0 B vs master) |
| M13 band activity heatmap | RX flash 940,164 / 984,473 B, RAM 72,168 / 77,824 B (5,656 B free; 0 B vs master) | TX flash 964,540 / 984,473 B, RAM 73,096 / 77,824 B (4,728 B free; 0 B vs master) |
| Release image check (tools) | RX flash 937,552 / 984,473 B (RAM 4,632 B free) | TX flash 961,992 / 984,473 B (RAM 3,704 B free) |

For any milestone above that does not state a free byte figure in the plan, the figure is not measured in the plan and is out of scope for this table.

## 4. Verification tiers

The plan uses three kinds of state, and this handoff does not promote any item between them.

**done (simulated)** means the work was built and tested in the simulator and in containers only. No radio was used. The plan states this for every such row, in the words "Never run on a radio".

**merged** means the branch was integrated into master. Most "done (simulated)" rows are also "merged". The exceptions are noted in the plan itself:

- RAM prototype, rank 3 (shared audio DMA buffer) is "done (simulated), landed with bench check open".
- Full APRS digipeater is "done (simulated), merged; Full TX inhibited in regular builds".
- SSTV watch is "done (simulated), merged, hardware unverified".

**hardware verified** is not used for any row in the plan at the time of writing. The plan's own definition is at the top of its Status table: "Simulated" means built and tested in the simulator and in containers only; nothing is verified on a radio until the owner tries it.

The rows in each state, copied from the Status table:

- **done** (no simulator qualifier): M0 Base; Release tooling.
- **done, merged** (no simulator qualifier): Experimental transmit safety documentation; Release checks (source, firmware budget, release assets, README credits); Release folder (tools); Release image check (tools).
- **done (simulated)**: Backup, stock SSB patch, guided install.
- **done (simulated), merged**: M1 Slots, rename, Spark-inspired screens; M1b Receive meter, Quick Panel and Oldtimer; Lodestone Companion (M7); KISS TNC fixes; Modulation menu (VFO slot editor, HF modulation picker); RAD950 (receive-only); Report a problem (companion); RX diagnostics (D6a); Theme and display extras; Channel packs (US); M2 Tracking; Station map (companion); Desktop CAT and KISS bridge (Companion); Satellite Doppler M1 (companion); Satellite Doppler M2-M4 (firmware); FT8 and FT4 receive (Companion); Ferrite 0.9.9 and 0.9.10 safety and TX fixes; RAM prototypes, rank 1 and 2 (Link buffer, packed Members); AX.25 connected-mode core (M5 Packet, protocol layer); ARISS APRS preset and SSTV PD120; S-meter peak hold (0 7 3 5); Live View keys (firmware + companion); K1 Live View keypad (Companion); Net control (Companion, M12 part); CHIRP CSV convert (tools); Radiosonde receive (RS41); Contact log (Companion, M11 part); Compressed and Mic-E APRS positions; Flash safety (recovery bundle, stock version check, pinned reader); Nearby repeaters (M2 to M4); M3 APRS beacon schedule readout; APRS car radar (companion and firmware); RAM rings (GPS 512 B, terminal 512 B); Nearby airport frequencies (companion); Mock BBS (M5 Packet, host tests); Connected-mode AX.25 REJ/RR fix (M5 Packet, protocol layer); Connected-mode AX.25 session hardening (M5 Packet slice 1, protocol layer); M13 band activity heatmap; Install walkthrough (tools); Desktop bridge lifecycle test.
- **done (simulated), landed with bench check open**: RAM prototype, rank 3 (shared audio DMA buffer).
- **done (simulated), merged, hardware unverified**: SSTV watch.
- **done (simulated), merged; Full TX inhibited in regular builds**: Full APRS digipeater.
- **planned**: M3 APRS (rest); M4 SSTV; M5 Packet; M6 Winlink; M8 Voice (hardware gate); M9 Data; M11 Everyday; M12 Emergency; M13 Exploration (rest).
- **local practice in progress**: M14 CW.

## 5. Manual hardware acceptance procedure

Nothing in this section has been run on a radio by Lodestone. Each item below is still open until the owner runs it on a physical RT-950 Pro. The procedure links the bench material that already exists rather than inventing new checks.

**Flashing, backup and recovery.** Follow docs/lodestone/FLASHING.md for the physical install steps, and docs/lodestone/BACKUP.md for building the verified recovery folder and returning to stock. Docs/lodestone/BACKUP.md states plainly, in its "What is untested" section, that no real cable, radio or chip has been used to validate the backup and restore. Serial timing, USB re-enumeration, the bootloader's behaviour after a physical power cut and recovery from an interrupted SPI migration all require hardware testing. The memory export and upload have not been run on a radio; they are tested against fakes only.

**Shared audio DMA buffer (rank 3).** docs/lodestone/AUDIO-DMA-BENCH.md is the open bench script for the shared `AUDIO_BUF`. Run it on a bench build into a dummy load: rapid capture and playback cycling, mid-TX SSTV stop into immediate RX capture, and wedge observability on the System screen and the `decode` and `audio_dma` readback lines, with the pass criteria in that document. Bench readback is still pending.

**RAM rings (GPS and terminal).** The plan's bench checks for the RAM rings are still to do on a radio: a GPS fix with no growth of the overrun count or the ring drop count over 10 minutes, and long `help` and `readback` dumps with the terminal output drop count unchanged. The 800 ms HF-mode redraw is a known overrun case.

**CHIRP conversion.** Open bench checks from the plan: import a real CHIRP export; confirm receive-only channels stay receive-only on the radio; confirm the backup before overwrite.

**Contact log (Companion).** Open bench checks from the plan: APRS Fill and Save through the dialog, and the ADIF share sheet on a handset.

**RAD950 timing.** TODO.md and the README give the bench calibration procedure (measure the `$GNRMC` start latency against a 1PPS/UTC reference, or sweep the bounded offset grid against a known UTC-aligned test signal, apply the derived offset, and confirm at least 3 consecutive known-timed windows decode). Until it is done, hardware RX stays in the labelled uncalibrated mode.

**KISS on the real radio.** TODO.md records KISS send and receive, APRSdroid over BLE, and the malformed-KISS rule as closed on simulator and app-test evidence only. The reopen condition is a dummy-load session (radio, programming cable, BLE phone) or any field report of KISS misbehaving.

**K1 Live View keypad (Companion): hardware H1 and handset check.** PLAN.md states "Open bench checks" for the physical keypad interaction and Companion response, including the Live View screen identity and the remote key confirmation. The reopen condition is a real-device test of the Live View keypad integration.

**Follow the rule elsewhere.** Where the plan states "Open bench checks" or "Bench checks still to do on a radio" for a row, that row stays open in this section until the check is run. The general rule from the plan holds for every item above: nothing is verified on a radio until the owner tries it, and nothing here should be treated as hardware proof.

## 6. Open items

Copied from TODO.md. Items held on purpose. Nothing here is planned work until its reopen condition is met.

**RAD950 RX timing calibration on real hardware.** Uncalibrated USART3 NMEA-start anchoring is enabled on hardware; bench measurement is pending. Hardware wiring (ATGM336H over USART3 only, no 1PPS pin, no RTC) bounds GPS sentence jitter, but any constant receiver NMEA emission delay shifts uncalibrated slot alignment (`offset_ms = 0`, displayed as `UNCAL`) and may make off-air decodes unreliable. The persisted per-radio calibration (-2000..=+2000 ms, default 0), the bounded Link protocol (`0x67` `RAD950_CAL`) and the 12-entry telemetry ring buffer are implemented, tested in core and simulator, and receive-only. Reopen condition: run the bench calibration procedure in README.md (measure the `$GNRMC` start latency against a 1PPS/UTC reference, or sweep `offset_try` across the bounded 500 ms grid against a known UTC-aligned 10s RAD950 signal until a window records DECODED; apply `offset_new = clamp(offset_try - decode_dt_ms, -2000, +2000)`; confirm at least 3 consecutive known-timed windows decode with residual `|decode_dt_ms| <= 40 ms`).

**SSB (USB/LSB) on the VHF/UHF BK4829 path.** Status: NO-GO on current evidence (2026-11-30). The recovered RadMod receive overlay is DSB-like, with no opposite-sideband rejection; no matched two-sideband capture shows selectivity; published conducted transmit results from another build show feasibility, not parity; the GE S10 branch is untested on hardware, and regulatory compliance is not established. HF SSB stays on the SI4732 path, unchanged. Reopen condition: independently reproducible receive sideband rejection on the exact RT-950 Pro revision, and a separately verified conducted transmit path (dummy load first, never on air without the owner).

**AM transmit (experimental) on the BK4829 path.** Held together with SSB (decided 2026-11-30). It shares the unverified BK4829 modulation evidence, and no conducted transmit evidence exists for the exact Pro revision. Reopen condition: together with the SSB item, once verified conducted-transmit evidence exists on the exact Pro revision. Simulator first, dummy load next, never on air without the owner.

**KISS TX/RX on the real radio (unverified).** Closed on simulator and app-test evidence only (decided 2026-12-01). Reopen condition: a decision to run the dummy-load session, or any field report of KISS misbehaving.

**Ferrite #338 TX-49.2 chip-owner rewrite (deferred).** Deferred (decided 2026-12-02). Upstream commit ab5d099b14a595961b8ddc098653944d389861c5 (merge of pull request 338) touches 63 files (+4,990/-274). The pull request says not to merge until the change is checked on black hardware, and it overlaps rad950.patch. Reopen condition: upstream confirms the black-hardware checks, and RAD950 has landed.

**Full APRS digipeater: RF-off latency bench check.** Digipeater merged with Full transmit inhibited in regular builds (2026-12-05). Requirement r8: every Full transmit must reach confirmed RF-off within 8,000 ms end to end. Host tests and the stack analyzer only model software state; they give no worst-case latency for the hardware writes or physical RF-off. Reopen condition: the owner measures, into a dummy load with a second receiver or spectrum analyzer, the time from the cutoff request to RF-off on an evaluation build (`digi-eval` feature) across release, cancel, preempt and timeout, and it stays under 8,000 ms. Then enable Full in regular builds and re-run the RAM gates.

**Shared audio DMA buffer (rank 3): hardware bench check.** Landed with bench check open (decided 2026-12-06). Host tests verify arbiter exclusivity and recovery, while real AT32F403A silicon timing cannot be verified in simulation. Reopen condition: the owner runs the bench procedure in docs/lodestone/AUDIO-DMA-BENCH.md on a bench build into a dummy load and confirms no fault row and clean AFSK decodes, or investigates any observed fault before a hardware release.

**Connected-mode AX.25: duplicate at V(R)-1 is re-acknowledged, not rejected.** Deliberate deviation (2026-12-08). `Session::accept_i` answers an I-frame one behind V(R) with RR, or RNR when busy, every time it arrives. A strict reading of AX.25 v2.2, section 6, subsection 4, paragraph 4, item 1, would send REJ once per sequence error instead. Reopen condition: an interoperability test against a real TNC or Dire Wolf that shows trouble from the RR answer.

**Connected-mode AX.25: N2 poll timeouts and a received DM end the link instead of resetting it.** Deliberate deviation (2026-12-08), card lode-m5-connected slice 1. AX.25 v2.2 6.4.11 says that after N2 unanswered polls the station starts a link reset, and 6.5 says a DM "requests" a reset. `uaprs::conn::Session` keeps ending the link with `Reason::Timeout` after N2 unanswered polls in the information-transfer state, and with `Reason::Refused` on a DM. A peer that ignores N2 polls would ignore a SABM too, so a reset only doubles the wait before the terminal says the peer is gone, and a DM from a peer that has lost the link (a restarted BBS) would otherwise start a new, empty session behind the user's back. Bad N(R), FRMR, an unexpected UA and a SABM while connected do reset the link (slice 1 of lode-m5-connected). Reopen condition: an interoperability test (Dire Wolf, LinBPQ) in which a real peer needs the reset to recover, or the owner asking for the strict 6.4.11 behaviour.
