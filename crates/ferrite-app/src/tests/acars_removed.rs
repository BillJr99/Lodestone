//! Slice 24: the radio drops the ACARS decoder, its screen, its menu entry and its tables.
//!
//! The menu test fails while the entry exists (before the removal) and passes once it is gone. The
//! sizemap JSON check lives in `tools/tests/test_lode_slim_24.py`, which runs `tools/sizemap.py` on the
//! release ELF and looks for any `acars` symbol.

use crate::screens::nav::{ALL, MENU0};
use std::vec::Vec;

#[test]
fn acars_menu_entry_is_gone() {
    let labels: Vec<crate::text::Text> = ALL.iter().map(|d| crate::text::load(d.info().0)).collect();
    assert!(!labels.iter().any(|t| t.as_str() == "ACARS"), "the ACARS entry is still in the menu");
    let menu0: Vec<crate::text::Text> = MENU0.iter().map(|(_, d)| crate::text::load(d.info().0)).collect();
    assert!(!menu0.iter().any(|t| t.as_str() == "ACARS"), "a MENU 0 path still opens ACARS");
    let core = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../ferrite-core/src/lib.rs");
    let lib = std::fs::read_to_string(core).expect("ferrite-core's lib.rs");
    for m in ["pub mod acars;", "pub mod acarsrx;", "pub mod airlines;"] {
        assert!(!lib.contains(m), "ferrite-core still declares `{m}`");
    }
}
