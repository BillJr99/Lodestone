"""tools/restorelisten.py, with a fake Link (no serial port).

    python3 -m unittest discover -s tools/tests -p 'test_restorelisten.py'"""
import io
import os
import sys
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import ferrite_link as fl  # noqa: E402
import restorelisten as rl  # noqa: E402


class FakeLink:
    """Answers as the radio does; `lose` and `garble`: the CRC requests (from 0) it loses or answers wrongly;
    `silent`: no answer to START."""

    def __init__(self, audio=1, lose=(), garble=(), ser=None, silent=False):
        self.p = mock.Mock(ser=ser)
        self.raw, self.sent, self.crcs = [], [], 0
        self.audio, self.lose, self.garble, self.silent = audio, lose, garble, silent

    def hello(self):
        self.sent.append((fl.HELLO, b""))

    def ok(self, ty, payload=b""):
        self.sent.append((ty, payload))
        if self.silent and ty == rl.STOCK_RESTORE:
            raise TimeoutError
        return b""

    def ask(self, ty, payload=b""):
        self.sent.append((ty, payload))
        n, self.crcs = self.crcs, self.crcs + 1
        self.raw += [b"audio"] * self.audio
        if n in self.lose:
            raise TimeoutError
        return 0, b"bad!" if n in self.garble else b"good"


class RestoreListen(unittest.TestCase):
    def test_counts_lost_and_wrong_answers(self):
        self.assertEqual(rl.run(FakeLink(audio=2), 10), (10, 0, 20))
        self.assertEqual(rl.run(FakeLink(lose=[0, 4], garble=[7]), 10), (7, 3, 10))

    def test_only_reads(self):
        link = FakeLink()
        rl.run(link, 5)
        self.assertEqual({t for t, _ in link.sent}, {fl.HELLO, fl.AUDIO, rl.STOCK_RESTORE})
        ops = {p[0] for t, p in link.sent if t == rl.STOCK_RESTORE}
        self.assertEqual(ops, {0, 3}, "START and CRC, never ERASE (1), PROGRAM (2) or FINISH (4)")

    def test_a_silent_radio_stops_the_run(self):
        link = FakeLink(lose=range(5, 100))
        with self.assertRaisesRegex(SystemExit, "FAIL: no answer to 10 requests in a row, after 5 good"):
            rl.run(link, 100)
        self.assertEqual(link.crcs, 15)
        apart = [n for n in range(100) if n % 10]  # nine lost, one answered, over and over
        self.assertEqual(rl.run(FakeLink(lose=apart), 100), (10, 90, 100))

    def test_a_lost_start_answer_fails(self):
        with self.assertRaisesRegex(SystemExit, "FAIL: no answer to the restore's START"):
            rl.run(FakeLink(silent=True), 5)

    def test_cable_goes_to_230400(self):
        link = FakeLink(ser=object())
        with mock.patch.object(rl.time, "sleep"):
            rl.run(link, 1)
        link.p.baud.assert_called_once_with(230_400)

    def main(self, result):
        out = io.StringIO()
        with mock.patch.object(sys, "argv", ["restorelisten.py", "PORT"]), mock.patch.object(rl, "run", return_value=result), \
                mock.patch.object(fl, "Port"), mock.patch.object(fl, "Link"), mock.patch.dict(os.environ), redirect_stdout(out):
            rl.main()
        return out.getvalue()

    def test_verdict(self):
        self.assertTrue(self.main((20000, 0, 1001)).endswith("PASS\n"))
        with self.assertRaisesRegex(SystemExit, "FAIL"):
            self.main((19999, 1, 5000))
        with self.assertRaisesRegex(SystemExit, "NO RESULT"):
            self.main((20000, 0, 1000))


if __name__ == "__main__":
    unittest.main()
