//! Production-coupled packet regressions.
//!
//! `build.rs` runs `generate.py`, which reads the real `firmware/src/tasks/aprs.rs` and
//! `firmware/src/tasks/ui.rs` and extracts the packet functions and UI packet block unchanged into
//! `$OUT_DIR/packet_real.rs`. Nothing in this crate reimplements them: if production changes, the
//! extraction markers stop matching and the build fails, or the tests exercise the new text. See
//! `README.md`.

#[allow(dead_code, unused_variables, unused_imports, unused_mut)]
pub mod real {
    include!(concat!(env!("OUT_DIR"), "/packet_real.rs"));
}
