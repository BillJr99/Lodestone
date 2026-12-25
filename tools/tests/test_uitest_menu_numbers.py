#!/usr/bin/env python3
"""The screen tests' menu numbers follow the firmware's menu table (lode-uitest-menu-numbers).

lode-slim-9 renumbered group 4 and group 9 (System Advanced 0 9 9 x is now 0 9 8 x, the
Shortcuts row 0 9 1 3 is now 0 9 1 2). The settings walk reads its paths from the live `dump`,
but UNSAFE, ACTS and owner_set's allowed list name paths by hand, so a renumber leaves them
pointing at the wrong setting (or nowhere). This test reads those three sets from the uitest
sources and checks every path against the menu table source (crates/ferrite-app/src/screens/
groups.rs): the path must exist there, and its entry must be the setting the list means (the
expected name sits beside each path below, so a renumber that keeps a path valid but moves its
meaning still fails here).

Before the renumber fix this fails (0 9 9 has no sub-table any more); after it, it passes.
"""
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
GROUPS = os.path.join(ROOT, "crates/ferrite-app/src/screens/groups.rs")
CORE = os.path.join(ROOT, "tools/uitests/core.py")
SETTINGS = os.path.join(ROOT, "tools/uitests/settings.py")


def read(rel):
    with open(rel if os.path.isabs(rel) else os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def entry_names(block):
    """Extract each packed row's name before its first separator."""
    block = re.sub(r'\|",\s*common!\("([^"|]+)"\),\s*"\|', r'|\1|', block)
    return re.findall(r'"([^"|\n]+)\|[^"\n]*",\s*txtc!', block)


def menu_table(text):
    """Read the nine groups and their submenus with the optional rows present."""
    for macro in ("capture_row", "log_row"):
        row = re.search(r"macro_rules! " + macro + r"\s*\{.*?concat!\((.*?)\) \};", text, re.S)
        if not row:
            raise AssertionError(f"cannot find {macro} in groups.rs")
        text = text.replace(macro + "!()", row.group(1))
    groups, subs = {}, {}
    for m in re.finditer(r"const G(\d): Items = Items\(concat!\((.*?)\)\);", text, re.S):
        groups[m.group(1)] = entry_names(m.group(2))
    for m in re.finditer(r"\(\((\d+), (\d+)\), Items\(concat!\((.*?)\)\)\),", text, re.S):
        subs[(m.group(1), m.group(2))] = entry_names(m.group(3))
    return groups, subs


def resolve(groups, subs, path):
    """The table entry a "0 g i [r]" path names, or None when the table has no such path.

    A third number names a row of the item's sub-table, so it resolves only when
    that sub-table exists: "0 4 2 2" is None now that the pager sub (4, 2) is gone,
    even though its "0 4" prefix still parses as the DTMF decode item.
    """
    p = path.split()
    if len(p) < 2 or p[0] != "0" or not all(x.isdigit() for x in p[1:]):
        return None
    g = p[1]
    if g not in groups:
        return None
    if len(p) == 2:
        return None  # a bare group is not a setting path
    i = int(p[2])
    if not 1 <= i <= len(groups[g]):
        return None
    if len(p) == 3:
        return groups[g][i - 1]
    rows = subs.get((g, p[2]))
    if rows is None:
        return None
    r = int(p[3])
    if not 1 <= r <= len(rows):
        return None
    return rows[r - 1]


def paths_in_set(text, name):
    """The "0 ..." strings of a NAME = {...} set, even across lines."""
    m = re.search(name + r"\s*=\s*\{(.*?)\}", text, re.S)
    assert m, f"{name} set not found"
    return set(re.findall(r'"(0 [0-9 ]+)"', m.group(1)))


def live_paths(directory):
    """Every "0 ..." literal passed to t.set/t.get anywhere under directory.

    The settings walk reads its paths from the live `dump`, but these calls name
    paths by hand, so each must still exist in the table (a third number needs
    its sub-table, see resolve).
    """
    out = set()
    for root, _, files in os.walk(directory):
        for fn in sorted(files):
            if not fn.endswith(".py"):
                continue
            with open(os.path.join(root, fn), encoding="utf-8") as f:
                out.update(re.findall(r't\.(?:set|get)\("(0 [0-9 ]+)"', f.read()))
    return out


# The setting each listed path must name (firmware Entry names, groups.rs).
EXPECTED = {
    "UNSAFE": {
        "0 5 3": "APRS mode",
        "0 8 2 1": "VOX",
        "0 5 6 1": "Mode",
        "0 5 6 2": "After voice TX",
        "0 5 7 1": "Digipeat",
        "0 8 6 2": "CW ID",
        "0 9 2 3": "Cable port",
        "0 5 8": "KISS port",
        "0 9 8 5": "Cable log",
        "0 9 8 3": "Terminal colour",
        "0 7 8": "Auto power off",
        "0 9 2 1": "Bluetooth",
        "0 9 3 1": "PIN lock",
        "0 9 3 2": "Channel-only mode",
    },
    "ACTS": {
        "0 7 7 2": "Low Power Mode",
    },
    "TYPED": {
        "0 5 4": "Frequency",
        "0 5 5 3": "Comment",
        "0 5 7 2": "Aliases",
        "0 5 9 1": "Path",
        "0 5 9 2": "Custom path",
    },
    "allowed": {
        "0 9 2 1": "Bluetooth",
        "0 9 3 1": "PIN lock",
        "0 9 3 3": "Change PIN",
        "0 9 8 5": "Cable log",
    },
}


class UitestMenuNumbersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.groups, cls.subs = menu_table(read(GROUPS))
        assert cls.groups and cls.subs, "no menu table parsed from groups.rs"

    def test_inline_and_shared_defaults_keep_row_order(self):
        rows = (
            '"First|5 s|", txtc!("Short"), '
            '"Second|", common!("Off"), "|", txtc!("Switch"), '
            '"Third||", txtc!("Submenu")'
        )
        self.assertEqual(entry_names(rows), ["First", "Second", "Third"])

    def test_packed_tables_include_the_optional_rows(self):
        self.assertEqual(len(self.groups), 9)
        # lode-ferrite-s6 adds 0 8 3's Radio mic and Speaker mic (VOX-15.4): 23 sub-lists
        self.assertEqual(len(self.subs), 23)
        self.assertEqual(self.groups["4"][0], "SSTV capture")
        self.assertEqual(self.subs["9", "8"][-1], "Cable log")

    def check_set(self, listed, want, where):
        self.assertEqual(listed, set(want),
                         f"{where}: the listed paths changed without their expected names: "
                         f"extra={sorted(listed - set(want))} missing={sorted(set(want) - listed)}")
        for path in sorted(listed):
            got = resolve(self.groups, self.subs, path)
            self.assertIsNotNone(got, f"{where}: {path} is not in the menu table")
            self.assertEqual(got, want[path],
                             f"{where}: {path} is {got!r}, not the {want[path]!r} it means")

    def test_unsafe_paths_name_their_settings(self):
        self.check_set(paths_in_set(read(CORE), "UNSAFE"), EXPECTED["UNSAFE"], "UNSAFE")

    def test_acts_paths_name_their_settings(self):
        self.check_set(paths_in_set(read(SETTINGS), "ACTS"), EXPECTED["ACTS"], "ACTS")

    def test_typed_paths_name_their_settings(self):
        self.check_set(paths_in_set(read(SETTINGS), "TYPED"), EXPECTED["TYPED"], "TYPED")

    def test_live_set_get_paths_exist_in_the_table(self):
        missing = sorted(p for p in live_paths(os.path.join(ROOT, "tools/uitests"))
                         if resolve(self.groups, self.subs, p) is None)
        self.assertEqual(missing, [], f"t.set/t.get paths with no table entry: {missing}")

    def test_owner_set_paths_name_their_settings(self):
        self.check_set(paths_in_set(read(CORE), "allowed"), EXPECTED["allowed"], "allowed")


if __name__ == "__main__":
    unittest.main()
