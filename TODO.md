# TODO

## Future consideration

Items held on purpose. Nothing here is planned work until its reopen condition is met.

### RAD950 RX timing calibration on real hardware

Status: uncalibrated USART3 NMEA-start anchoring enabled on hardware (decided 2026-12-02, option B); bench measurement pending.

Why it is deferred:

- Hardware wiring (`ATGM336H` over USART3 only, no 1PPS pin, no RTC) bounds GPS sentence jitter across consecutive `$GNRMC` fixes, but any constant receiver NMEA emission delay shifts uncalibrated slot alignment (`offset_ms = 0`, displayed as `UNCAL`) and may make off-air decodes unreliable.
- Persisted per-radio calibration (`-2000..=+2000 ms`, default `0`), bounded Link protocol (`0x67` `RAD950_CAL`), and the 12-entry telemetry ring buffer (`Rad950Attempt` in `Rad950Live`) are implemented, tested in core and simulator, and receive-only (`RX ONLY`, never keys TX).
- Measurement requires a physical RT-950 Pro with SI4732 SSB patch, live GPS fix, and either an independent 1PPS/UTC reference or a known UTC-aligned RAD950 test transmission.

What would reopen it: run the bench calibration procedure in [README.md](README.md#other-tools): (1) either measure `$GNRMC` start latency `L = t_rmc_start - t_true_utc_second` on USART3 RX (`PB11`) directly against a 1PPS/UTC reference, OR sweep `offset_try` across the bounded 500 ms grid `[0, +500, -500, +1000, -1000, +1500, -1500, +2000, -2000]` ms in `MENU 0 3 9` against a known UTC-aligned 10s RAD950 signal until a window records `result = DECODED` (recording `NO_DECODE` / `decode_dt_ms = n/a` whenever no frame acquires; stop and check RF/UTC alignment if all 9 grid points fail), (2) read `decode_dt_ms`, `phase_err_ms`, `anchor_utc_s`, and `result` in Companion **More -> RAD950 Calibration** (or `RAD950_CAL` `TELEMETRY`), (3) apply `offset_new = clamp(offset_try - decode_dt_ms, -2000, +2000)` via **Apply suggested** / `RAD950_CAL` `SET`, and (4) confirm at least 3 consecutive known-timed windows decode with residual `|decode_dt_ms| <= 40 ms` before retiring or narrowing the `UNCAL` label.

### SSB (USB/LSB) on the VHF/UHF BK4829 path

Status: NO-GO on current evidence (2026-11-30).

Why it is deferred:

- The recovered RadMod receive overlay is DSB-like, with no opposite-sideband rejection.
- Later experimental receive code selects a detector, but no matched two-sideband capture shows selectivity.
- Published conducted transmit results from another build show feasibility, not parity with what Lodestone would need.
- The GE S10 branch is untested on hardware, and regulatory compliance is not established.
- HF SSB stays on the SI4732 path (Ferrite's tools/ssbpatch.py), unchanged.

What would reopen it: independently reproducible receive sideband rejection on the exact RT-950 Pro revision, and a separately verified conducted transmit path (dummy load first, never on air without the owner).

### AM transmit (experimental) on the BK4829 path

Status: held together with SSB (decided 2026-11-30).

Why it is deferred: it shares the unverified BK4829 modulation evidence above, and no conducted transmit evidence exists for the exact Pro revision.

What would reopen it: reopen it together with the SSB item once verified conducted-transmit evidence exists on the exact Pro revision. Simulator first, dummy load next, never on air without the owner.

RadMod is credited in the README as a source of ideas and evidence only; no RadMod code is used.

### KISS TX/RX on the real radio (unverified)

Status: closed on simulator and app-test evidence only (decided 2026-12-01).

Why it is deferred: KISS send and receive, APRSdroid over BLE, and the rule that malformed KISS or a programming session never keys the transmitter have passed every simulator and app test, but none of it has run on a real RT-950 Pro.

What would reopen it: the owner choosing to run the dummy-load session (radio, programming cable, BLE phone) with the checklist in the packet research notes, or any field report of KISS misbehaving. Dummy load first, never on air without the owner.

### Ferrite #338 TX-49.2 chip-owner rewrite (deferred)

Status: deferred (decided 2026-12-02).

Why it is deferred:

- Upstream commit ab5d099b14a595961b8ddc098653944d389861c5 (merge of pull request 338) touches 63 files (+4,990/-274).
- The pull request says not to merge until the change is checked on black hardware.
- It overlaps rad950.patch in firmware/src/tasks/radio/*.

What would reopen it: upstream confirms the black-hardware checks, and RAD950 has landed. Credit Ferrite if the change is ported.

### Full APRS digipeater: RF-off latency bench check

Status: digipeater merged with Full transmit inhibited in regular builds (2026-12-05).

Why it is deferred:

- Requirement r8: every Full transmit must reach confirmed RF-off within 8,000 ms end to end, through normal release, cancellation, preemption and timeout. The Radio task requests cutoff at 7,500 ms and waits for the `transmit_cut` hardware command sequence, but host tests and the stack analyzer only model software state; they give no worst-case latency for the hardware writes or physical RF-off.
- Agents work under a no-RF, no-flashing scope, so the measurement can only be done by the owner on the bench.

Reopen condition: the owner measures, into a dummy load with a second receiver or spectrum analyzer, the time from the cutoff request to RF-off on an evaluation build (`digi-eval` feature) across release, cancel, preempt and timeout, and it stays under 8,000 ms. Then enable Full in regular builds and re-run the RAM gates (noncompact Full evaluation is 36 B short on aligned stack margin; the compact build passes).

### Shared audio DMA buffer (rank 3): hardware bench check

Status: landed with bench check open (decided 2026-12-06). Branch: lodestone/ram-rank3.

Why it is deferred:

- `AUDIO_BUF` (1,536 B) is shared exclusively between ADC1 capture (DMA1 CH1) and DAC1 playback (DMA2 CH3) behind `DmaArbiter`, the RAII `Playback` lease, and a bounded cycle-counter `stop_dma` wait with channel-only safe reset recovery. Host tests verify arbiter exclusivity, cycle-counter wraparound, recovery, wedge fail-safe, unowned capture-stop accounting, and UI/readback reporting, while real AT32F403A silicon timing for circular DMA disable, channel reset recovery, peripheral ordering, and DMA2 sibling-channel isolation (backlight PWM on DMA2 CH1) cannot be verified in simulation.
- Agents work under a no-RF, no-flashing scope, so the bench check can only be run by the owner on a physical RT-950 Pro into a dummy load.

Reopen condition: the owner runs the bench procedure in [docs/lodestone/AUDIO-DMA-BENCH.md](docs/lodestone/AUDIO-DMA-BENCH.md) on a `--features tx,bench` build into a dummy load (20+ rapid capture/playback cycles including CPU speed-governor restarts, 10+ mid-TX `SSTV_STOP` transitions into RX capture, backlight PWM stability check), confirms no `Audio DMA` fault row appears on **Info -> System** and `audio_dma` readback stays `dma_fails=0 dma_recovered=0 dma_wedged=0` with clean AFSK decodes, or investigates any observed `Recovered N` / `Wedged (N)` fault before a hardware release.

### Connected-mode AX.25: duplicate at V(R)-1 is re-acknowledged, not rejected

Status: deliberate deviation (2026-12-08).

Why it is deferred: `Session::accept_i` in `digimodes/uaprs/src/conn.rs` answers an I-frame one behind V(R) (a repeat of the last accepted frame) with RR, or RNR when busy, every time it arrives. A strict reading of AX.25 v2.2 6.4.4.1 would send REJ once per sequence error instead. The re-ack recovers a lost RR and has no effect on the link, and a REJ with N(R) = V(R) would only trigger a harmless resend, so the lenient answer is kept. An unpolled duplicate also sends an unsolicited RR each time, with no rate limit.

What would reopen it: an interoperability test against a real TNC or Dire Wolf that shows trouble from the RR answer (extra traffic, a stalled peer, or a peer that expects REJ).

### Connected-mode AX.25: N2 poll timeouts and a received DM end the link instead of resetting it

Status: deliberate deviation (2026-12-08).

Why it is deferred: AX.25 v2.2 6.4.11 says that after N2 unanswered polls the station starts a link reset, and 6.5 says a DM "requests" a reset. `uaprs::conn::Session` keeps ending the link with `Reason::Timeout` after N2 unanswered polls in the information-transfer state, and with `Reason::Refused` on a DM. A peer that ignores N2 polls would ignore a SABM too, so a reset only doubles the wait before the terminal says the peer is gone, and a DM from a peer that has lost the link (a restarted BBS) would otherwise start a new, empty session behind the user's back. Bad N(R), FRMR, an unexpected UA and a SABM while connected do reset the link (slice 1 of lode-m5-connected).

What would reopen it: an interoperability test (Dire Wolf, LinBPQ) in which a real peer needs the reset to recover, or the owner asking for the strict 6.4.11 behaviour.

### APRS message threads on hardware

Status: host verification complete at `3928141` (2026-12-09 build-host gate, 2,987 of 2,987 host tests); merged to master. Hardware verification is open.

The host tests cover grouping by callsign-SSID, unread markers and message deletion within a thread. The simulator checks the APRS Messages screen against its reference image.

Reopen condition: hardware validation is authorized. Check the group order, unread marker and thread navigation on the physical display, then confirm that deleting a message in one thread leaves other threads intact.
