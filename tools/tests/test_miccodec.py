"""tools/miccodec.py: the register, audio-floor, burst and rtl_power parsing helpers.

    python3 -m unittest discover -s tools/tests -p 'test_miccodec.py'"""
import contextlib
import io
import os
import sys
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import miccodec  # noqa: E402


class FakeRadio:
    """A duck-typed ferrite_link Radio: queued cmd() replies and the lines it was given."""

    def __init__(self, replies=()):
        self.replies = list(replies)
        self.lines = []

    def cmd(self, line):
        self.lines.append(line)
        if not self.replies:
            raise AssertionError(f"unexpected cmd {line!r}")
        reply = self.replies.pop(0)
        if isinstance(reply, Exception):
            raise reply
        return reply


def af_line(swing, hz, rails=0, mean=0):
    return f"min {mean}, max {mean + swing}, mean {mean}\n{hz} Hz if steady\n{rails} at a rail"


class Reg(unittest.TestCase):
    def test_read_command_and_value(self):
        r = FakeRadio(["bk 0 30 = 0x0306"])
        self.assertEqual(miccodec.reg(r, 0, 0x30), 0x0306)
        self.assertEqual(r.lines, ["bk 0 30"])

    def test_write_reads_back(self):
        r = FakeRadio(["bk 1 7d reads back 0x00AB"])
        self.assertEqual(miccodec.reg(r, 1, 0x7D, 0xAB), 0xAB)
        self.assertEqual(r.lines, ["bk 1 7d ab"])

    def test_zero_value_is_sent(self):
        r = FakeRadio(["bk 0 30 0 reads back 0x0000"])
        self.assertEqual(miccodec.reg(r, 0, 0x30, 0), 0)
        self.assertEqual(r.lines, ["bk 0 30 0"])

    def test_no_value_exits(self):
        r = FakeRadio(["bk 0 30"])
        with self.assertRaises(SystemExit):
            miccodec.reg(r, 0, 0x30)


class Af(unittest.TestCase):
    def test_parses_min_max_mean_hz_and_rails(self):
        r = FakeRadio(["min 12, max 345, mean 67\n1234 Hz if steady\n5 at a rail"])
        self.assertEqual(miccodec.af(r), dict(swing=333, mean=67, hz=1234, rails=5))
        self.assertEqual(r.lines, ["af"])

    def test_swing_is_max_minus_min(self):
        r = FakeRadio(["min 0, max 10, mean 5\n100 Hz if\n0 at a rail"])
        self.assertEqual(miccodec.af(r)["swing"], 10)


class Bursts(unittest.TestCase):
    def test_medians_and_rail_sum(self):
        r = FakeRadio([af_line(10, 100), af_line(20, 200), af_line(30, 300), af_line(40, 400)])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            sw, hz = miccodec.bursts(r, "codec on")
        self.assertEqual(sw, 25)
        self.assertEqual(hz, 250)
        self.assertIn("codec on", buf.getvalue())
        self.assertEqual(len(r.lines), 4)

    def test_n_is_honoured_and_rails_are_summed(self):
        r = FakeRadio([af_line(10, 100, rails=2), af_line(20, 200)])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            self.assertEqual(miccodec.bursts(r, "x", n=2), (15, 150))
        self.assertEqual(len(r.lines), 2)
        self.assertIn("2 at a rail", buf.getvalue())


class Sweep(unittest.TestCase):
    @staticmethod
    def _fake_run(stdout, recorded):
        def run(cmd, **kwargs):
            recorded.append((cmd, kwargs))
            return types.SimpleNamespace(stdout=stdout)
        return run

    def test_parses_rtl_power_bins(self):
        out = (
            "2026-12-14, 12:00:00, 136000000, 174000000, 25000, 10, -40.5, -41.0, -42.0\n"
            "short line\n"
            "2026-12-14, 12:00:03, 136000000, 174000000, 25000, 10, -30.0, -31.0\n"
        )
        recorded = []
        with mock.patch.object(miccodec.subprocess, "run", self._fake_run(out, recorded)):
            bins = miccodec.sweep("host", "136M:174M:25k", "20")
        self.assertEqual(
            bins,
            [(136000000.0, -40.5), (136025000.0, -41.0), (136050000.0, -42.0),
             (136000000.0, -30.0), (136025000.0, -31.0)],
        )
        self.assertEqual(
            recorded,
            [(["ssh", "host", "rtl_power -f 136M:174M:25k -g 20 -i 3 -1 - 2>/dev/null"],
              {"capture_output": True, "text": True, "timeout": 120})],
        )

    def test_no_bins_exits(self):
        recorded = []
        with mock.patch.object(miccodec.subprocess, "run", self._fake_run("garbage\n", recorded)):
            with self.assertRaises(SystemExit):
                miccodec.sweep("host", "136M:174M:25k", "20")


if __name__ == "__main__":
    unittest.main()
