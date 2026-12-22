#!/usr/bin/env python3
"""lode-slim-13: the radio drops the satellite pass list and the pointing page.

Row 4.3 (SIZE-MAP.md): the radio keeps Doppler tuning and auto-track, which live
on the pass page and in `crates/ferrite-app/src/sat.rs`. So the screen-list test
has two halves, and both must hold after the removal:

  * the removed rows are gone -- the list page and the pointing page, the
    functions and the readback rows that drew them, and the list's filter;
  * Doppler still tunes -- the pass page, the corrected() math, the sat_retune
    loop and auto-track's open pass all stay (the host tests in
    crates/ferrite-app/src/tests/sat.rs exercise them).

The menu row stays, now opening the pass page of the next or armed pass: it is
the only way to arm an alarm, which auto-track needs. Its description no longer
promises a pointing view.

Before the removal the first half fails (the list and pointing code is still
there); the second half already passes.
"""
import os
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def lines_with(text, token):
    """The numbered lines holding `token`, so a failure names the row and stays short."""
    return [(i + 1, l.strip()) for i, l in enumerate(text.splitlines()) if token in l]


def assert_absent(testcase, text, token, where):
    testcase.assertEqual(lines_with(text, token), [], f"{where} still has {token!r}")


APP = "crates/ferrite-app/src"
SAT = f"{APP}/screens/sat.rs"
ENGINE = f"{APP}/sat.rs"

# The list page and the pointing page, and the helpers that only they used.
LIST_TOKENS = (
    "const LIST",
    "const POINT",
    "const ALL",
    "fn list(",
    "fn point(",
    "fn big_angle(",
    "fn shown(",
    "fn sel_row(",
    "fn nth(",
    "fn shown_list(",
    "fn row_text(",
    "fn predict_progress(",
    "const ROWS",
)
# The readback's list rows, and the menu row's pointing promise.
READBACK_TOKENS = ("shown_list", "row_text")


class RemovedScreensTest(unittest.TestCase):
    def test_the_list_and_pointing_pages_are_gone(self):
        sat = read(SAT)
        for token in LIST_TOKENS:
            assert_absent(self, sat, token, "screens/sat.rs")

    def test_the_readback_no_longer_draws_the_list(self):
        ui = read(f"{APP}/uistate.rs")
        for token in READBACK_TOKENS:
            assert_absent(self, ui, token, "uistate.rs")

    def test_the_menu_row_no_longer_promises_pointing(self):
        groups = read(f"{APP}/screens/groups.rs")
        row = [line for line in groups.splitlines() if '"Satellites|' in line]
        self.assertEqual(len(row), 1, f"the Satellites menu row is gone or duplicated: {row}")
        self.assertNotIn("pointing", row[0], f"the row still promises a pointing view: {row[0]}")


class DopplerStaysTest(unittest.TestCase):
    def test_the_pass_page_and_its_drawing_stay(self):
        sat = read(SAT)
        for token in ("fn pass_page(", "fn keyed_page(", "fn plot(", "fn picker(", "OPT_ROWS", "fn opt_value("):
            self.assertTrue(token in sat, f"the satellite screen lost {token}")

    def test_the_doppler_engine_stays(self):
        engine = read(ENGINE)
        for token in ("pub fn corrected", "fn sat_retune", "SatRx", "fn sat_auto_tick", "fn sat_auto_enabled", "fn sat_ptt"):
            self.assertTrue(token in engine, f"the Doppler and auto-track engine lost {token}")


if __name__ == "__main__":
    unittest.main()
