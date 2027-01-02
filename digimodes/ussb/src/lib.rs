//! # ussb
//!
//! Single sideband transmit for microcontrollers: `no_std`, no allocation, f32 (a Cortex-M4F's FPU).
//!
//! - [`dsp`]: a Polar EER modulator. A 15-tap Hilbert FIR turns the microphone PCM into an analytic
//!   signal, the envelope goes to `DAC2` as `env_q8` and the instantaneous frequency to `REG_40` as
//!   `df_hz`. An optional CESSB stage compresses the complex envelope before it is clipped.
//! - [`df`]: the 6 kHz circular phase limiter and the `REG_40` sigma-delta step that follow.
//! - [`pa`]: the envelope to the PA bias (`DAC2`), with a replaceable inverse Class-C table.
//!
//! Ported from Ferrite `digimodes/uft8/src/js8_psk.rs` (commit
//! `6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`), by Alex Harvey, PolyForm Noncommercial
//! License 1.0.0. See `README.md` in this folder and THIRD-PARTY-LICENSES.md.

#![no_std]

#[cfg(test)]
extern crate std;

pub mod cal;
pub mod cost;
pub mod df;
pub mod dsp;
pub mod pa;

pub use cal::{table as cal_table, Refusal as CalRefusal, POINTS as CAL_POINTS};
pub use dsp::{MicFrontEnd, Modulator};
pub use pa::PaBias;
