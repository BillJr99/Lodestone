#!/usr/bin/env python3
"""Ferrite v0.9.13 fold-in, slice s9: the Radio task's cable-log formatting is compiled out of user builds.

`python3 -m unittest discover -s tools/tests`

The Radio task logs a tag and a number on the cable (TERM-28). `cable-log` is on in the bench and
bring-up images only (firmware/Cargo.toml); a user build's `bringup::line` drops every line. Upstream
Ferrite 0b87d4ff (ferrite#470) makes the Radio task's hand-built formatter a `cable-log` item and
leaves the call sites an inline no-op shim, so a user build stops building the line just to throw it
away.

These read the source (the firmware crate builds only for the target), as the other Radio-task source
checks do. The first fails while the formatter is unconditional, i.e. before the port.
"""
import os
import re
import unittest

TASKS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../firmware/src/tasks")


def source(name):
    """The file without its comments."""
    with open(os.path.join(TASKS, name), encoding="utf-8") as f:
        return re.sub(r"//[^\n]*", "", f.read())


def item(src, name):
    """A top-level `fn name`'s item, braces matched."""
    m = re.search(rf"(?m)^fn {name}\b", src)
    assert m, f"{name}: no item"
    at = src.index("{", m.start())
    depth = 0
    for i in range(at, len(src)):
        depth += {"{": 1, "}": -1}.get(src[i], 0)
        if depth == 0:
            return src[m.start() : i + 1]
    raise AssertionError(f"{name}: no end")


def attrs(src, name):
    """The `#[...]` lines directly above `fn name`."""
    m = re.search(rf"(?m)^fn {name}\b", src)
    assert m, f"{name}: no item"
    out = []
    for line in reversed(src[: m.start()].splitlines()):
        s = line.strip()
        if s.startswith("#["):
            out.append(s)
        elif s.startswith("//") or not s:
            continue
        else:
            break
    return out


class RadioLogGate(unittest.TestCase):
    """The Radio task's log formatting is behind the cable-log guard; the call sites keep an inline shim."""

    def setUp(self):
        self.src = source("radio/mod.rs")

    def test_the_shim_is_an_inline_no_op_without_cable_log(self):
        shim = item(self.src, "log")
        self.assertIn("#[inline(always)]", attrs(self.src, "log"), "the shim must be inline")
        self.assertIn('cfg!(feature = "cable-log")', shim, "the shim must gate the formatter")
        self.assertIn("log_line(", shim, "the shim must call the formatter")

    def test_the_formatter_is_a_separate_out_of_line_item(self):
        fmt = item(self.src, "log_line")
        self.assertIn("#[inline(never)]", attrs(self.src, "log_line"), "the formatter must stay out of line")
        self.assertIn("b'0' +", fmt, "the decimal formatter must live in log_line")
        self.assertLess(self.src.index("fn log("), self.src.index("fn log_line("), "the formatter follows the shim")

    def test_the_formatter_is_reached_only_through_the_shim(self):
        # The definition and the one call in the shim; no other item builds the line.
        self.assertEqual(2, len(re.findall(r"\blog_line\(", self.src)), "log_line is defined once and called once")


if __name__ == "__main__":
    unittest.main()
