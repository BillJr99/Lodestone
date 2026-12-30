# ussb: SSB transmit for microcontrollers

`no_std`, no allocation, f32. Three parts ported from Ferrite's `js8_psk.rs`.

- `dsp`: a Polar EER modulator. A 15-tap Hilbert FIR turns 6 kHz microphone PCM into an
  analytic signal; the envelope is `env_q8` for `DAC2`, and the instantaneous frequency is
  `df_hz` for `REG_40`. An optional CESSB stage compresses the complex envelope before it is
  clipped.
- `df`: the 6 kHz circular phase limiter and the `REG_40` sigma-delta step.
- `pa` maps the envelope to a simulated bias using Alex Harvey's inverse curve.
  Tests cover interpolation, a replacement table and a configurable gate.

The firmware does not use this path. The companion host tests in
`crates/ferrite-core/src/ssbtx.rs` check how the radio would start and stop.

## Credit and licence

Ported from Ferrite, `digimodes/uft8/src/js8_psk.rs`, commit
`6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`, by **Alex Harvey**. Ferrite is under the
**PolyForm Noncommercial License 1.0.0**, whose Required Notice is
`Copyright 2026 Alex Harvey (https://ferritefw.dev)` (see LICENSE.md in the repository
root). The Hilbert taps, the CESSB LPF, the `atan2` and `sqrt` approximations and the
`PolarOla128` envelope compressor are his; this folder keeps the port under the same
licence and records it in THIRD-PARTY-LICENSES.md and UPSTREAM.md.

## Tests

```
cargo test -p ussb
```

The tests run at 6 kHz, the rate the radio uses.
