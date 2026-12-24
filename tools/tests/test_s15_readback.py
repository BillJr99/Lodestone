"""Host regression tests for Ferrite v0.9.13 s15 readback helpers (dea21281, 074ce04a, 0d8be35c, 01641f72)."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
UISTATE = ROOT / "crates/ferrite-app/src/uistate.rs"


class S15ReadbackHelpersTest(unittest.TestCase):
    def test_desc_ln_is_out_of_line(self) -> None:
        src = UISTATE.read_text(encoding="utf-8")
        self.assertRegex(src, r"#\[inline\(never\)\]\s+fn ln\(&mut self\) -> Option<&mut Line>")

    def test_kns_helper_defined_and_used(self) -> None:
        src = UISTATE.read_text(encoding="utf-8")
        self.assertIn("pub(crate) fn kns(l: &mut Line, keys: Resident, vals: &[u32])", src)
        self.assertGreaterEqual(src.count("kns(l, "), 10)

    def test_kw_helper_defined_and_used(self) -> None:
        src = UISTATE.read_text(encoding="utf-8")
        self.assertIn("pub(crate) fn kw(l: &mut Line, head: &str, words: Resident, i: usize)", src)
        self.assertIn("off scope strip tone counter fm hf xb sat", src)
        self.assertGreaterEqual(src.count("kw(l, "), 5)

    def test_sq_helper_defined_and_used(self) -> None:
        src = UISTATE.read_text(encoding="utf-8")
        self.assertIn("pub(crate) fn sq(l: &mut Line, s: &[u8])", src)
        self.assertGreaterEqual(src.count("sq(l, "), 10)

    def test_enum_word_tables_have_const_asserts(self) -> None:
        src = UISTATE.read_text(encoding="utf-8")
        self.assertIn("assert!(Mode::Sat as usize == 8)", src)
        self.assertIn(
            "assert!(ferrite_core::msg::GpsState::Off as usize == 0"
            " && ferrite_core::msg::GpsState::Searching as usize == 1"
            " && ferrite_core::msg::GpsState::Fix as usize == 2)",
            src,
        )
        self.assertRegex(
            src,
            r'/// \[`ferrite_core::msg::GpsState`\]\'s names, in its order\.\nconst GPS_WORDS: Resident = txtr!\("off searching fix"\);',
        )
        self.assertIn("assert!(CalState::CrcMismatch as usize == 4 && CalFault::Unchecked as usize == 6)", src)


if __name__ == "__main__":
    unittest.main()
