"""Host regression tests for Ferrite v0.9.13 s12 flash-dedup invariants (236b60cd, 2988835c, e2db5c58)."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class S12FlashDedupTest(unittest.TestCase):
    def test_banded_drawing_uses_thunk_draw_without_dyn_vtable(self) -> None:
        thunk = ROOT / "crates/ferrite-ui/src/thunk.rs"
        self.assertTrue(thunk.is_file(), "crates/ferrite-ui/src/thunk.rs missing")
        thunk_src = thunk.read_text(encoding="utf-8")
        self.assertIn("struct Draw<'a>", thunk_src)
        canvas_src = (ROOT / "crates/ferrite-ui/src/canvas.rs").read_text(encoding="utf-8")
        self.assertIn("use crate::thunk::Draw;", canvas_src)
        for fn_name in ("region", "band_out", "over", "band_over"):
            m = re.search(rf"fn {fn_name}\([^)]*\)", canvas_src)
            self.assertIsNotNone(m, f"fn {fn_name} not found in canvas.rs")
            self.assertIn("Draw", m.group(0), f"{fn_name} must take Draw, got {m.group(0)}")
            self.assertNotIn("dyn FnMut", m.group(0), f"{fn_name} must not take dyn FnMut")

    def test_screen_partial_eq_is_cfg_test_only(self) -> None:
        mod_src = (ROOT / "crates/ferrite-app/src/screens/mod.rs").read_text(encoding="utf-8")
        m = re.search(r"(#\[[^\n]+\]\n)+pub enum Screen \{", mod_src)
        self.assertIsNotNone(m, "pub enum Screen not found")
        attrs = m.group(0)
        self.assertIn("#[cfg_attr(test, derive(PartialEq, Eq))]", attrs)
        self.assertNotIn("#[derive(Clone, Copy, Debug, PartialEq", attrs)
        self.assertNotIn("Hash", attrs)

    def test_cursor_and_list_cue_take_dyn_fn_filter(self) -> None:
        lists_src = (ROOT / "crates/ferrite-app/src/screens/lists.rs").read_text(encoding="utf-8")
        self.assertNotIn("keep: &impl Fn(u16) -> bool", lists_src)
        self.assertGreaterEqual(lists_src.count("keep: &dyn Fn(u16) -> bool"), 7)


if __name__ == "__main__":
    unittest.main()
