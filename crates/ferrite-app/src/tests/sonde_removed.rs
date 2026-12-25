//! Slice 26: the radio drops the radiosonde decoder, its screen and its menu entry.
//!
//! The menu test fails while the entry exists (before the removal) and passes once it is gone. The
//! sizemap JSON check lives in `tools/tests/test_lode_slim_26.py`, which runs `tools/sizemap.py` on the
//! release ELF and looks for any `sonde` symbol.

use crate::screens::nav::{ALL, MENU0};
use std::vec::Vec;

#[test]
fn radiosonde_menu_entry_is_gone() {
    let labels: Vec<crate::text::Text> = ALL.iter().map(|d| crate::text::load(d.info().0)).collect();
    assert!(
        !labels.iter().any(|t| t.as_str() == "Radiosonde RX"),
        "the Radiosonde RX entry is still in the menu"
    );
    let menu0: Vec<crate::text::Text> = MENU0.iter().map(|(_, d)| crate::text::load(d.info().0)).collect();
    assert!(
        !menu0.iter().any(|t| t.as_str() == "Radiosonde RX"),
        "a MENU 0 path still opens Radiosonde RX"
    );
    let core = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../ferrite-core/src/lib.rs");
    let lib = std::fs::read_to_string(core).expect("ferrite-core's lib.rs");
    assert!(!lib.contains("pub mod sonde;"), "ferrite-core still declares the sonde module");
}
