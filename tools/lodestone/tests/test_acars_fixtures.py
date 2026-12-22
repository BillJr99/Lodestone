"""The shared ACARS audio fixtures exist, regenerate byte for byte, and carry the frames they name.

    python3 -m unittest discover -s tools/lodestone/tests -p 'test_acars_fixtures.py'

The Companion decoder reads these WAVs, so a fixture that stops matching `gen_fixtures.py` fails
here before the decoder sees it.
"""
import os
import re
import struct
import subprocess
import sys
import tempfile
import unittest
import wave

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
HERE = os.path.join(ROOT, "tools", "lodestone", "tests", "acars")
GEN = os.path.join(HERE, "gen_fixtures.py")
NAMES = ("acars_downlink", "acars_uplink", "acars_longest")


def read_wav(path):
    with wave.open(path) as w:
        assert w.getnchannels() == 1 and w.getsampwidth() == 2, path
        return w.getframerate(), struct.unpack(f"<{w.getnframes()}h", w.readframes(w.getnframes()))


class Fixtures(unittest.TestCase):
    def test_every_named_fixture_exists_at_24k(self):
        for name in NAMES:
            rate, _ = read_wav(os.path.join(HERE, f"{name}.wav"))
            self.assertEqual(rate, 24_000, name)

    def test_the_wavs_regenerate_byte_for_byte(self):
        with tempfile.TemporaryDirectory() as out:
            subprocess.run([sys.executable, "-B", GEN, out], check=True, capture_output=True, text=True)
            for name in NAMES:
                with open(os.path.join(HERE, f"{name}.wav"), "rb") as f:
                    committed = f.read()
                with open(os.path.join(out, f"{name}.wav"), "rb") as f:
                    fresh = f.read()
                self.assertEqual(committed, fresh, f"{name}.wav is stale: run gen_fixtures.py")

    def test_the_downlink_carries_its_fields(self):
        sys.path.insert(0, HERE)
        import gen_fixtures as g
        frame = g.encode(g.FRAMES[0][1])
        plain = bytes(c & 0x7F for c in frame)                # parity is bit 7 on every character
        self.assertEqual(plain[:1], b"2")                     # the mode
        self.assertEqual(plain[1:8], b".C-FTJO")              # the registration, dot-padded
        self.assertEqual(plain[9:11], b"H1")                  # the label
        self.assertEqual(plain[11:12], b"1")                  # the block ID
        self.assertEqual(plain[12:13], bytes([g.STX]))        # text follows
        self.assertEqual(plain[13:17], b"M01A")               # a downlink's message number
        self.assertEqual(plain[17:23], b"AC0123")             # and flight
        self.assertEqual(plain[-1], g.DEL)
        self.assertTrue(all(bin(c).count("1") % 2 == 1 for c in frame[:-3]), "odd parity")
        self.assertEqual(g.crc16(frame[:-3]), frame[-3] | frame[-2] << 8)

    def test_no_em_dash_and_no_secrets(self):
        with open(GEN, encoding="utf-8") as handle:
            text = handle.read()
        self.assertNotIn(chr(0x2014), text)
        self.assertIsNone(re.search(r"[\w.]+@[\w.]+", text))


if __name__ == "__main__":
    unittest.main()
