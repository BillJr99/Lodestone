# Packet terminal regression tests

Run `cargo test --manifest-path tools/lodestone/packet-direct/Cargo.toml` from the repository root.
The test crate uses the local ferrite-app dependency and Python 3. It simulates the radio and
does not start the firmware or send any packets. A simulated key-up confirms a frame only
for the session that offered it.

The tests require the idle-transmitter guard in `aprs.rs` and the confirmation drain outside
the session check in `ui.rs`. Without the drain, the stale-session test fails when a second
session offers its first frame.

## What is extracted

From `aprs.rs`:

- `Aprs::packet_keyed` and `Aprs::packet_take`, verbatim.
- The `random` helper, verbatim.
- The `Clearing`, `Keying` and `Playing` match arms of `Aprs::poll`, verbatim, driven through a thin
  `drive` wrapper that supplies their locals.

From `ui.rs`:

- The whole M5 slice 3 packet block between its comment and the following `if house`, verbatim,
  driven through `ui_packet_turn`. This includes draining the latch while the terminal is closed.

The tests use `ClearWait`, `Clear`, `Sending` and `CLEAR_WAIT_MS` from `ferrite_app::aprs_live`.

## Stub contract

The `App` stand-in mirrors the engine's ownership rule: `packet_take` copies the offered frame but
leaves it offered until `packet_taken`, just as `Engine::outbound` stays until `Engine::take_frame`.
`packet_open` is whether an engine exists. A stale latch can cause a later drain to call `packet_taken` on the new engine and clear its frame.

The radio task handles one frame at a time. The engine marks only the frame that it handed
to the task. Both replacement tests reuse identical bytes to check that a new session
cannot inherit a waiting transmission or a late confirmation.

## Tests

- `waiting_then_keyed_tells_the_engine`: a busy channel delays transmission. After key-up,
  the UI clears the confirmed frame and keeps the same engine open.
- `give_up_then_a_fresh_session_takes_its_frame`: GiveUp sets `packet_keyed`; the engine advances.
- `a_refused_key_up_releases_the_offer_for_a_fresh_frame` checks that a new frame can follow a refusal.
- `a_persistent_refusal_does_not_loop_on_the_same_offer` checks for one log entry in 2,000 turns.
- `a_blocked_or_timed_out_key_up_releases_the_offer` checks both remaining key-up failure paths.
- `a_take_does_not_clobber_a_frame_in_flight`: a playing frame survives.
- `a_take_waits_for_a_busy_app`: `app.tx_busy` refuses.
- `ui_closed_session_stale_latch_does_not_eat_the_next_session`: session A keys up, closes, the
  transmitter returns to idle, then session B opens. The old confirmation must leave the
  new session's frame available until its own key-up.

Cargo regenerates the test module when generate.py, aprs.rs or ui.rs changes.
