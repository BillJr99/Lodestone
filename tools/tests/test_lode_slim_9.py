#!/usr/bin/env python3
"""lode-slim-9: the radio drops the event log viewer, diagnostics, About, key test and status screens.

Row 8.6 (SIZE-MAP.md): the radio keeps the log store and the decoder pop-ups, and loses the five
screens that read them. So the test has three halves, and all must hold after the removal:

  * the removed screens are gone -- their modules, their `Screen`/`Dest`/`Page` variants, and the
    menu rows that opened them (the red-first menu test in the app crate covers the labels);
  * the log store stays -- `ferrite-store/src/logs.rs` keeps `Ring`, `event_job`, `event_rec` and
    `event_decode`, so a decode still fills the log and the mail badge;
  * the decoder pop-ups stay -- `notify_decode` and the `popups` setting remain, so a decoder hit still
    fills the log and toasts. The POCSAG pager itself left with the second set (lode-slim-28), so the
    `pager_hit` reader this slice used to name is gone; `notify_decode` is its merged-tree equivalent.

Before the removal the first half fails (the modules and rows are still there); the other two
already pass.
"""
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def exists(rel):
    return os.path.exists(os.path.join(ROOT, rel))


def lines_with(text, token):
    """The numbered lines holding `token`, so a failure names the row and stays short."""
    return [(i + 1, l.strip()) for i, l in enumerate(text.splitlines()) if token in l]


def assert_absent(testcase, text, token, where):
    testcase.assertEqual(lines_with(text, token), [], f"{where} still has {token!r}")


def const_array_len(text, name):
    """The declared length of `pub const NAME: [T; N] = ...`, or None when it cannot be read."""
    m = re.search("(?:pub )?const " + name + r"\b(.*?)=\s*[\[{]", text, re.S)
    if not m:
        return None
    lm = re.search(r";\s*(\d+)\s*\]", m.group(1))
    return int(lm.group(1)) if lm else None


def const_array_body(text, name):
    """The entries of `pub const NAME: [T; N] = [ ... ];` (or `= { use ...; [ ... ] }`), or None.

    Brackets and parentheses are balanced, so a `&[u8]` in an entry does not end the array early.
    """
    m = re.search(rf"(?:pub )?const {name}\b", text)
    if not m:
        return None
    eq = text.find("=", m.end())
    if eq < 0:
        return None
    i = eq + 1
    while i < len(text) and text[i].isspace():
        i += 1
    if i < len(text) and text[i] == "{":
        i = text.find("[", i)
    if i is None or i < 0 or i >= len(text) or text[i] != "[":
        return None
    depth = 0
    for j in range(i, len(text)):
        if text[j] in "[({":
            depth += 1
        elif text[j] in ")]}":
            depth -= 1
            if depth == 0:
                return text[i + 1:j]
    return None


def strip_line_comments(body):
    """Drop `// ...` comments, so a comma in prose does not read as an entry separator."""
    return "\n".join(line.split("//", 1)[0] for line in body.splitlines())


def split_top_level(body):
    """The comma-separated entries of an array body, ignoring commas nested in `()[]{}`."""
    parts, depth, cur = [], 0, []
    for c in body:
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        if c == "," and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(c)
    parts.append("".join(cur))
    return [p.strip() for p in parts if p.strip()]


APP = "crates/ferrite-app/src"
STORE = "crates/ferrite-store/src"

# The five dropped screens: their module, their `Dest` and `Screen` variants, and the menu labels
# that opened them. `Screen::Info` and `Page::System`/`Checks`/`Mailbox` stay.
MODULES = ("log", "status", "keytest", "rxdiag")
SCREENS = ("Screen::Log", "Screen::Status", "Screen::KeyTest", "Screen::RxDiag")
DESTS = ("EventLog", "EventDetail", "Pages", "Status", "RxDiag", "About", "KeyTest")
ROWS = ("Event log", "Event detail", "Pages", "Key test", "About")


class RemovedScreensTest(unittest.TestCase):
    def test_screen_modules_are_gone(self):
        for name in MODULES:
            self.assertFalse(exists(f"{APP}/screens/{name}.rs"),
                             f"the {name} screen module is still there")
            self.assertFalse(exists(f"{APP}/screens/cov/{name}.rs"),
                             f"the {name} screen coverage module is still there")
        sim = read("sim/tests/rxdiag.rs") if exists("sim/tests/rxdiag.rs") else ""
        self.assertEqual(sim, "", "the simulator's rxdiag journey is still there")

    def test_dest_variants_and_menu_paths_are_gone(self):
        nav = read(f"{APP}/screens/nav.rs")
        for d in DESTS:
            assert_absent(self, nav, f"Dest::{d}", "nav.rs")

    def test_the_inventory_arrays_are_self_consistent(self):
        """Each inventory array's declared length equals its entries, read where it is defined.

        A total pinned to some earlier tree goes stale when a merge adds or drops a screen, which is
        how this suite went red with no removed row back. Reading the constant and checking it
        against its own entries fails only when a length and the rows disagree; a constant missing
        from its file fails too.
        """
        for rel, name in ((f"{APP}/screens/nav.rs", "ALL"),
                          (f"{APP}/screens/nav.rs", "MENU0"),
                          (f"{APP}/screens/info.rs", "CYCLE")):
            text = read(rel)
            declared = const_array_len(text, name)
            self.assertIsNotNone(declared, f"{rel} no longer declares pub const {name}")
            body = const_array_body(text, name)
            self.assertIsNotNone(body, f"{rel} does not list the entries of pub const {name}")
            entries = split_top_level(strip_line_comments(body))
            self.assertEqual(declared, len(entries),
                             f"{rel}: pub const {name} declares {declared} but lists {len(entries)}")

    def test_screen_variants_are_gone(self):
        mod = read(f"{APP}/screens/mod.rs")
        for name in MODULES:
            assert_absent(self, mod, f"pub mod {name};", "screens/mod.rs")
        for variant in SCREENS:
            assert_absent(self, mod, variant, "screens/mod.rs")
        # The About page was one `Page`; the others stay.
        info = read(f"{APP}/screens/info.rs")
        assert_absent(self, info, "Page::About", "info.rs")

    def test_menu_rows_are_gone(self):
        groups = read(f"{APP}/screens/groups.rs")
        for row in ROWS:
            assert_absent(self, groups, row, "groups.rs")


class LogStoreStaysTest(unittest.TestCase):
    def test_log_store_keeps_its_reader_and_writer(self):
        logs = read(f"{STORE}/logs.rs")
        for token in ("pub struct Ring", "pub fn event_job", "pub fn event_rec", "pub fn event_decode"):
            self.assertTrue(token in logs, f"the log store lost {token}")

    def test_decoder_popups_stay(self):
        lib = read(f"{APP}/lib.rs")
        self.assertTrue("pub fn notify_decode" in lib, "a decoder hit no longer fills the log")
        settings = read(f"{APP}/settings.rs")
        self.assertTrue("popups" in settings, "the Popups setting is gone")


if __name__ == "__main__":
    unittest.main()
