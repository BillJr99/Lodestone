"""Exercise the same suite hooks as bench.py without a radio."""
import contextlib
import io
from pathlib import Path
import sys
import unittest
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import benchtests  # noqa: E402


class ManualRecovery(unittest.TestCase):
    def test_cli_hooks(self):
        suite = benchtests.load("cable-recovery")
        args = SimpleNamespace(record=False)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            suite.plan({}, args)
        self.assertEqual([line[:3] for line in output.getvalue().splitlines()],
                         [f"R{i:02}" for i in range(1, 12)])
        with contextlib.redirect_stdout(io.StringIO()) as skip:
            self.assertEqual(suite.run({}, args), ({}, None, None))
        self.assertEqual(skip.getvalue().count("SKIP"), 11)
        self.assertEqual(suite.SUITE, "cable-recovery")
        suite.tests_of({}, lambda *args: self.fail("manual evidence fabricated"))
        suite.selftest({}, args, lambda name, ok, detail: self.assertTrue(ok), None)
        with self.assertRaises(SystemExit):
            suite.run({}, SimpleNamespace(record=True))
