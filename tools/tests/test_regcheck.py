#!/usr/bin/env python3
"""APRS-56.7 (ferrite#566): host tests for tools/regcheck.py: `python3 -m unittest discover -s tools/tests`.

APRS stopped decoding after hours on some radios (0.9.11 and 0.9.12): registers changed by tasks at different
priorities (ADC1's CTRL2, the APB clock enables) with a plain read-modify-write, which a preempting change could
undo. These feed the check made-up firmware sources: a plain `modify` of one fails it, `modify_shared` passes, and
the tree as it is passes.
"""
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
CHECK = os.path.join(HERE, "regcheck.py")


def run(src, name="audio.rs"):
    with tempfile.TemporaryDirectory() as root:
        d = os.path.join(root, "firmware/src/hal")
        os.makedirs(d)
        with open(os.path.join(d, name), "w") as f:
            f.write(src)
        r = subprocess.run([sys.executable, CHECK, root], capture_output=True, text=True)
        return r.returncode, r.stdout


class RegCheck(unittest.TestCase):
    def test_plain_modify_of_a_shared_register_fails(self):
        for reg in ["ADC_CTRL2", "CRM_APB1EN", "CRM_APB2EN", "DAC_CTRL", "u.en_reg"]:
            code, out = run(f"pub fn capture_start() {{\n    modify({reg}, 0, 1);\n}}\n")
            self.assertEqual(code, 1, reg)
            self.assertIn("audio.rs:2", out)

    def test_other_ways_to_write_the_same_change_fail(self):
        for what, body in {
            "a call over several lines": "modify(\n        CRM_APB1EN,\n        0,\n        1,\n    );",
            "a comment inside the call": "modify( // the clock\n        CRM_APB1EN, 0, 1);",
            "a path before the register": "modify(super::regs::ADC_CTRL2, 0, 1);",
            "a path before modify": "super::modify(DAC_CTRL, 0, 1);",
            "another port's enable register": "modify(HW[id].en_reg, 0, 1);",
            "wr of rd": "wr(CRM_APB1EN, rd(CRM_APB1EN) | 1);",
            "wr of rd with paths": "wr(regs::CRM_APB1EN,\n        rd(regs::CRM_APB1EN) | 1);",
            "rd, then wr": "let v = rd(DAC_CTRL);\n    let w = v | 1;\n    wr(DAC_CTRL, w);",
            "a whole write": "wr(DAC_CTRL, 0);",
            "a whole write with a path": "super::wr(regs::CRM_APB1EN, 1);",
            "a whole write outside init": "wr(ADC_CTRL2, 1);",
            "a const for the register": "const R: u32 = CRM_APB2EN;\n    modify(R, 0, 1);",
            "a let for the register": "let r = regs::ADC_CTRL2;\n    modify(r, 0, 1);",
            "a use as": "use super::regs::DAC_CTRL as OUT;\n    modify(OUT, 0, 1);",
            "a pointer to the register": "let p = DAC_CTRL as *mut u32;",
        }.items():
            with self.subTest(what):
                code, out = run(f"fn ok() {{\n    super::modify_shared(DAC_CTRL, 0, 1);\n}}\nfn a() {{\n    {body}\n}}\n")
                self.assertEqual(code, 1, what)
                self.assertRegex(out, r"audio\.rs:[5-9]:")

    def test_the_first_write_of_adc_init_once_passes(self):
        # It sets the whole register before anything else uses it; the read after it only waits.
        src = "fn a() {\n    super::modify_shared(DAC_CTRL, 0, 1);\n    rd(ADC_CTRL2);\n}\n"
        src += "fn init_once() {\n    wr(ADC_CTRL2, 1);\n    while rd(ADC_CTRL2) & 2 != 0 {}\n    if rd(CRM_APB1EN) & 1 != 0 {}\n}\n"
        self.assertEqual(run(src, "adc.rs")[0], 0)

    def test_only_the_first_write_of_adc_init_once_passes(self):
        first = "wr(ADC_CTRL2, 1);"
        for what, (name, body) in {
            "a second write": ("adc.rs", f"fn init_once() {{\n    {first}\n    {first}\n}}\n"),
            "a write after a change": ("adc.rs", f"fn init_once() {{\n    super::modify_shared(ADC_CTRL2, 0, 1);\n    {first}\n}}\n"),
            "another file": ("audio.rs", f"fn init_once() {{\n\n    {first}\n}}\n"),
            "code after the function": ("adc.rs", f"fn init_once() {{}}\nstatic S: () = {{\n    {first}\n}};\n"),
        }.items():
            with self.subTest(what):
                code, out = run(body + "fn ok() {\n    super::modify_shared(DAC_CTRL, 0, 1);\n}\n", name)
                self.assertEqual(code, 1, what)
                self.assertIn(f"{name}:3", out)

    def test_nothing_to_check_fails(self):
        code, out = run("fn modify_shared(a: u32) {}\nfn a() {}\n")
        self.assertEqual(code, 1)
        self.assertIn("0 changes", out)
        with tempfile.TemporaryDirectory() as root:
            r = subprocess.run([sys.executable, CHECK, root], capture_output=True, text=True)
        self.assertEqual(r.returncode, 1)
        self.assertIn("firmware/src", r.stdout)

    def test_modify_shared_and_other_registers_pass(self):
        src = "fn a() {\n    super::modify_shared(ADC_CTRL2, 0, 1);\n    modify(ADC_STS, 1, 0);\n    modify(c + CH_CTRL, 0, 1);\n}\n"
        self.assertEqual(run(src)[0], 0)

    def test_a_comment_is_not_code(self):
        src = "// modify(ADC_CTRL2, 0, 1) was the bug\n/* modify(ADC_CTRL2, 0, 1) */\nfn a() {\n    modify_shared(ADC_CTRL2, 0, 1);\n}\n"
        self.assertEqual(run(src)[0], 0)

    def test_the_tree_passes(self):
        r = subprocess.run([sys.executable, CHECK], capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stdout)

    def test_a_finding_stops_the_image_build(self):
        # mkbtf.sh runs under `set -e`: the bare command stops it, anything after it (`|| echo`) would not.
        with open(os.path.join(HERE, "mkbtf.sh")) as f:
            lines = [line.strip() for line in f]
        self.assertIn("set -e", lines)
        self.assertIn("python3 tools/regcheck.py", lines)


if __name__ == "__main__":
    unittest.main()
