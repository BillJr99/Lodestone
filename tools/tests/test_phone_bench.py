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

    def test_timeout_check_marks_transmit_in_the_index(self):
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        rows = [line for line in manual.splitlines() if line.startswith("| B32 |")]
        self.assertEqual(rows, ["| B32 | Transmit timeout at 300 s | yes |"])

    def test_timeout_check_includes_the_dummy_load_warning(self):
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        section = manual.split("## Transmit timeout at 300 s", 1)[1].split("\n## ", 1)[0]
        self.assertRegex(section, r"\bB32\b.*keys? the transmitter.*dummy load")

    def test_docs_table_and_kt_checks_agree(self):
        source = (ROOT / "companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt").read_text()
        cards = re.findall(r'BenchCheck\("(B\d+)", "([^"]+)", (true|false)', source)
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        rows = re.findall(r'^\| (B\d+) \| (.+?) \| (yes|no) \|', manual, re.M)
        self.assertEqual([(k, t, tx == "true") for k, t, tx in cards],
                         [(k, t, tx == "yes") for k, t, tx in rows])

    def test_si4732_id_matches_the_checklist_and_release_notes(self):
        source = ROOT / "companion/app/src/main/java/dev/lodestone/companion/data/BenchChecks.kt"
        cards = re.findall(r'BenchCheck\("(B\d+)", "([^"]+)"', source.read_text())
        title = "SI4732 heard-frequency error against WWV"
        self.assertEqual([key for key, name in cards if name == title], ["B33"])
        self.assertEqual([name for key, name in cards if key == "B33"], [title])
        manual = (ROOT / "docs/lodestone/BENCH-TESTS.md").read_text()
        self.assertEqual(manual.count("| B33 |"), 1)
        self.assertIn(f"| B33 | {title} | no |", manual)
        self.assertRegex(manual, rf"## {title}\s+Verifies B33\.")
        changes = (ROOT / "CHANGES-LODESTONE.md").read_text()
        self.assertRegex(changes, r"heard-frequency.*bench check B33\b")
