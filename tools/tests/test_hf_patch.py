#!/usr/bin/env python3
"""HF-19 (Ferrite f39addb9, 3b3a3295): the Radio task goes by the SI4732 driver's `patched`, not by its mode.

The firmware crate has no host tests, so this reads `firmware/src/tasks/radio/hf.rs`; the driver's own rules, and a
model of the entry, are in `drivers/si4732/tests/receiver.rs`.
"""
import os
import re
import unittest
from pathlib import Path

HF = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../firmware/src/tasks/radio/hf.rs")


def body(name):
    with open(HF) as f:
        src = f.read()
    at = re.search(r"fn %s\b" % name, src).start()
    end = src.index("\n    }\n", at)
    return re.sub(r"//[^\n]*", "", src[at:end])


class HfPatch(unittest.TestCase):
    def test_a_sideband_loads_unless_the_patch_is_in(self):
        src = body("si_ssb_for")
        self.assertIn("if !self.si.patched() {", src)
        self.assertNotIn("self.si.mode() != Some(SiMode::Ssb)", src)

    def test_only_a_whole_patch_is_marked(self):
        self.assertRegex(body("si_ssb_for"), r"self\.ssb_patch\(freq\)\.await\?;\s*self\.si\.patch_done\(\);")

    def test_a_chip_that_refuses_the_power_down_is_still_reset(self):
        # the reset pin follows at once, so an error here must not end the entry before it
        src = body("si_ssb_for")
        self.assertNotIn("self.si.power_down(d)?", src)
        self.assertLess(src.index("self.si.power_down(d)"), src.index("SI_RST.write(false)"))

    def test_a_failed_tune_is_not_taken_for_the_last_one(self):
        self.assertRegex(body("si_ssb_for"), r"self\.ssb_at = None;\s*self\.si\.tune_start\(")

    def test_a_sideband_that_did_not_start_is_reported(self):
        self.assertIn("HF_SSB_FAILED", body("hf_poll"))

    def test_a_failure_after_the_patch_clears_it_and_powers_the_chip_down(self):
        src = body("si_ssb")
        self.assertIn("self.si_ssb_for(freq, mode).await", src)
        self.assertIn("self.ssb_at = None;", src)
        self.assertLess(src.index("self.ssb_at = None;"), src.index("super::si_reset(&mut self.si);"))

    def test_reset_skips_power_down_when_already_off_but_always_restores_pins(self):
        src = Path(HF).with_name("mod.rs").read_text().split("fn si_reset(", 1)[1].split("\n}", 1)[0]
        self.assertEqual(src.count("si.power_down("), 1)
        self.assertRegex(src, r"if si\.mode\(\)\.is_some\(\) \{\s*si\.power_down\(d\)\s*\} else \{\s*Ok\(\(\)\)\s*\};"
                              r"\s*SI_RST\.write\(false\);\s*SI_IN\[0\]\.write\(true\);\s*SI_IN\[1\]\.write\(false\);")

    def test_a_failed_load_waits_for_an_empty_queue_before_it_tries_again(self):
        self.assertIn("ssb_load_failed: bool", Path(HF).with_name("mod.rs").read_text())
        src = body("hf")
        self.assertRegex(src, r"if self\.ssb_load_failed && !crate::chan::RADIO\.is_empty\(\) \{")
        self.assertIn("load waits", src)

    def test_the_bench_steps_cover_a_reset_in_use(self):
        doc = (Path(__file__).parent.parent.parent / "docs/lodestone/BENCH-TESTS.md").read_text()
        self.assertIn("reset line low", doc)
        self.assertIn("across 28 kHz twice", doc)

    def test_broadcast_bench_checks_hf_am_on_the_si4732(self):
        doc = (Path(__file__).parents[2] / "docs/lodestone/BENCH-TESTS.md").read_text()
        section = doc.split("Verifies BCR-6.1", 1)[1].split("\n## ", 1)[0]
        step = next(line for line in section.splitlines() if "HF" in line and "AM" in line)
        tune = re.search(r"\btune (?:it )?to (\d+(?:\.\d+)?) MHz\b", step)
        self.assertIsNotNone(tune, step)
        cutoff = re.search(r"let si = freq < mhz\((\d+)\)", body("hf"))
        self.assertLess(float(tune[1]), int(cutoff[1]), step)

    def test_si4732_recovery_has_a_separate_manual_check_id(self):
        doc = (Path(__file__).parents[2] / "docs/lodestone/BENCH-TESTS.md").read_text()
        section = doc.split("## HF mode change and SI4732 recovery", 1)[1].split("\n## ", 1)[0]
        self.assertIn("HF-SI4732-01", section)
        self.assertNotRegex(section, r"\bB[0-9]+\b")

    def test_upstream_credit_names_the_author_and_the_real_license(self):
        root = Path(__file__).parent.parent.parent
        text = (root / "UPSTREAM.md").read_text() + (root / "CHANGES-LODESTONE.md").read_text()
        for token in ("f39addb9", "3b3a3295", "Alex Harvey"):
            self.assertIn(token, text)
        self.assertNotIn("by VE7GPL", text)


if __name__ == "__main__":
    unittest.main()
