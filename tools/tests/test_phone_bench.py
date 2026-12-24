"""Keep the phone's saved FM result tied to the same bench procedure."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class PhoneBenchTest(unittest.TestCase):
    def test_fm_id_matches_the_checklist_and_release_notes(self):
        source = ROOT / "companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt"
        cards = re.findall(r'BenchCheck\("(B\d+)", "([^"]+)"', source.read_text())
        title = "FM broadcast settings from the phone"
        self.assertEqual([key for key, name in cards if name == title], ["B31"])
        self.assertEqual([name for key, name in cards if key == "B31"], [title])
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        self.assertEqual(manual.count("| B31 |"), 1)
        self.assertIn(f"| B31 | {title} | no |", manual)
        self.assertRegex(manual, rf"## {title}\s+Verifies B31\.")
        changes = (ROOT / "CHANGES-LODESTONE.md").read_text()
        self.assertRegex(changes, r"FM broadcast settings.*bench check B31\b")

    def test_si4732_id_matches_the_checklist_and_release_notes(self):
        source = ROOT / "companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt"
        cards = re.findall(r'BenchCheck\("(B\d+)", "([^"]+)"', source.read_text())
        title = "SI4732 heard-frequency error against WWV"
        self.assertEqual([key for key, name in cards if name == title], ["B32"])
        self.assertEqual([name for key, name in cards if key == "B32"], [title])
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        self.assertEqual(manual.count("| B32 |"), 1)
        self.assertIn(f"| B32 | {title} | no |", manual)
        self.assertRegex(manual, rf"## {title}\s+Verifies B32\.")
        changes = (ROOT / "CHANGES-LODESTONE.md").read_text()
        self.assertRegex(changes, r"heard-frequency.*bench check B32\b")
