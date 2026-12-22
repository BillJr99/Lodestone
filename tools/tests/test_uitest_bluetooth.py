"""The Bluetooth hardware test (tools/uitests/bluetooth.py) must know the terminal's first screen in every build: the
strings it waits for are read here from the radio's own sources, so a new banner fails on the host, not on the bench."""
import os
import re
import sys
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from uitests import bluetooth  # noqa: E402


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


class TerminalOpenedTest(unittest.TestCase):
    def line_banner(self):
        src = read("crates/ferrite-app/src/term/line.rs")
        head = re.search(r'Lodestone terminal \(based on Ferrite ', src)[0]
        tail = re.search(r'"(\): type a command.*?)\\r\\n"', src)[1]
        return head + bluetooth.VERSION + tail

    def test_the_plain_command_line_is_taken(self):  # tx-bench and the release images
        self.assertTrue(bluetooth.terminal_opened(self.line_banner()))

    def test_the_pages_are_taken(self):  # bench, bring-up and the simulator
        self.assertIn('"Press Enter" " for the menu', read("crates/ferrite-app/src/term/pages.vt"))
        self.assertTrue(bluetooth.terminal_opened(f"Lodestone (Ferrite {bluetooth.VERSION}) bluetooth\n  Press Enter for the menu, ? for help"))

    def test_anything_else_is_not(self):
        for text in ("", "> ", f"Ferrite {bluetooth.VERSION}", "type a command and Enter", "bluetooth Press Enter for the menu",
                     f"Ferrite {bluetooth.VERSION} Press Enter for the menu"):
            self.assertFalse(bluetooth.terminal_opened(text), text)


if __name__ == "__main__":
    unittest.main()
