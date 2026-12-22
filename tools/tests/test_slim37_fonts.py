"""lode-slim-37: the UI_14 font is gone from the image. The font tables in
crates/ferrite-ui/src/assets.rs have no UI_14 entry, no draw path references
it, and the menu rows are measured with the UI_12 fallback."""
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


class Slim37FontsTest(unittest.TestCase):
    def test_no_ui14_font_tables(self):
        assets = read("crates/ferrite-ui/src/assets.rs")
        for name in ("UI_14_BITS", "UI_14_GLYPHS", "UI_14_CODES", "pub static UI_14:"):
            self.assertNotIn(name, assets, "UI_14 entry still in the font tables")

    def test_no_ui14_draw_references(self):
        hits = []
        for rel in (
            "crates/ferrite-ui/src/widgets.rs",
            "crates/ferrite-app/src/screens/cov/mod.rs",
        ):
            for n, line in enumerate(read(rel).splitlines(), 1):
                code = line.split("//", 1)[0]
                if "UI_14" in code:
                    hits.append(f"{rel}:{n}:{line.strip()}")
        self.assertEqual([], hits, "UI_14 still referenced:\n" + "\n".join(hits))

    def test_menu_rows_measured_at_fallback(self):
        cov = read("crates/ferrite-app/src/screens/cov/mod.rs")
        self.assertIn("UI_12", cov, "fit test does not use the fallback font")
        m = re.search(r"fn menu_rows_fit_at_14px\(\)", cov)
        self.assertIsNone(m, "fit test still names the removed size")


if __name__ == "__main__":
    unittest.main()
