"""Keep the phone's RTTY result tied to the same bench procedure."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class RttyBenchTest(unittest.TestCase):
    def test_rtty_id_matches_the_checklist_and_release_notes(self):
        source = ROOT / "companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt"
        cards = re.findall(r'BenchCheck\("(B\d+)", "([^"]+)"', source.read_text())
        title = "RTTY receive on a known 45.45 baud signal"
        self.assertEqual([key for key, name in cards if name == title], ["B30"])
        self.assertEqual([name for key, name in cards if key == "B30"], [title])
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        self.assertEqual(manual.count("| B30 |"), 1)
        self.assertIn(f"| B30 | {title} | no |", manual)
        self.assertRegex(manual, r"## RTTY receive on a known signal\s+Verifies B30\.")
        changes = (ROOT / "CHANGES-LODESTONE.md").read_text()
        self.assertRegex(changes, r"(?s)RTTY receive.*[Bb]ench check B30\b")
