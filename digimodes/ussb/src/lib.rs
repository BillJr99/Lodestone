//! # ussb
//!
//! Single sideband transmit for microcontrollers: `no_std`, no allocation, f32 (a Cortex-M4F's FPU).
//!
//! - [`dsp`]: a Polar EER modulator. A 15-tap Hilbert FIR turns the microphone PCM into an analytic
//!   signal, the envelope goes to `DAC2` as `env_q8` and the instantaneous frequency to `REG_40` as
//!   `df_hz`. An optional CESSB stage compresses the complex envelope before it is clipped.
//! - [`df`]: the 6 kHz circular phase limiter and the `REG_40` sigma-delta step that follow.

#![no_std]

pub mod df;
pub mod dsp;

pub use dsp::{MicFrontEnd, Modulator};
