# Shared Audio DMA Buffer: Open Hardware Bench Check

This bench script is the hardware check left open when the shared audio DMA buffer landed (`lodestone/ram-rank3`, rank 3 of the RAM savings plan; decided 2026-12-06, tracked in TODO.md). `AUDIO_BUF` is shared exclusively between ADC1 capture (DMA1 CH1) and DAC1 playback (DMA2 CH3). Host tests verify arbiter exclusivity and the `stop_dma` recovery and wedge state transitions, but only real AT32F403A silicon can confirm DMA circular-disable timing, channel reset recovery, and peripheral ordering under rapid transitions.

## Prerequisites

- Bench firmware build (`--features tx,bench`) flashed to the test radio on a dummy load.
- Bench host tool connected over serial link for `decode` readback inspection and `txtest` / `SSTV_STOP` triggers.
- Open **Info -> System** on the radio UI before starting and confirm the standard 7-row healthy layout is shown with no **Audio DMA** fault row (the **Audio DMA** row is hidden when healthy and appears only on a stop failure or wedge). Before the first capture runs on an idle radio, the `audio_dma` readback line may be absent because it is emitted only once capture diagnostics are nonzero or a fault occurs; if present before capture starts, confirm it reports `dma_fails=0 dma_recovered=0 dma_wedged=0`.

## Bench Procedure

1. **Rapid capture -> playback -> capture cycling:**
   - Open an active APRS/AFSK receive squelch so capture runs on DMA1 CH1 (`captures` counter advancing on readback `decode` line), and confirm the `audio_dma` readback line now appears and reports `dma_fails=0 dma_recovered=0 dma_wedged=0`.
   - Trigger rapid AFSK transmit bursts (`txtest afsk` or back-to-back short APRS beacons, 20+ cycles with short 50-150 ms RX gaps) so `capture_stop` -> `Playback::reserve`/`start` -> `play_stop` -> `capture_start` cycles repeatedly.
   - Include cycles while the MCU clock speed governor restarts capture mid-buffer (CPU speed switches between 24 MHz and full speed).

2. **Mid-TX SSTV stop (`SSTV_STOP`) into immediate RX capture:**
   - Start an SSTV test or transmission so `Playback` owns `AUDIO_BUF` on DMA2 CH3.
   - Issue `SSTV_STOP` mid-transmission while DAC halves are actively playing.
   - Immediately open RX squelch (AFSK or decoder capture) and confirm RX capture starts cleanly on the next pass without dropping into a wedged state or corrupting decoded audio.
   - Repeat 10+ times.

3. **Wedge and observability verification:**
   - After cycling completes, inspect both:
     - **System screen (`Info -> System`):** healthy units keep the standard 7-row System layout; on any DMA stop failure (`dma_fails > 0` or `dma_wedged=1`), an `Audio DMA` row appears showing `Recovered N` (channel-only safe reset had to intervene on AT32 silicon and must be investigated before hardware release) or `Wedged (N)` (hard bench failure).
     - **Readback (`decode` and `audio_dma` lines):** confirm `capturing` stays active when RX squelch is open, `captures` keeps incrementing, `late` (`ADC_LATE`) is not frozen when overrun is induced or compared against normal RX decode load, the `audio_dma` line reads `dma_fails=0 dma_recovered=0 dma_wedged=0`, and TX `Playback::reserve` succeeds on demand (no silent TX timeout).
   - Confirm display backlight PWM dithering on DMA2 CH1 remains steady throughout TX cycles (verifying channel-only reset and `DMA2_USERS` refcounting never reset sibling DMA2 channels).

## Pass Criteria

- Zero unexpected timeouts or unkey via `PLAY_WAIT_MS` during 20+ capture/playback cycles and 10+ mid-TX `SSTV_STOP` transitions.
- No `Audio DMA` fault row on `Info -> System`, and `audio_dma` readback stays `dma_fails=0 dma_recovered=0 dma_wedged=0` across all cycles.
- RX AFSK decode frames succeed cleanly immediately after playback stops and after `SSTV_STOP`.
