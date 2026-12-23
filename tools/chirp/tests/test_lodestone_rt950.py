# SPDX-License-Identifier: GPL-3.0-or-later
"""The Lodestone RT-950 memory-file driver against the pinned CHIRP API."""

import os
import sys
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))

from chirp import chirp_common, directory, errors  # noqa: E402
import lodestone_rt950 as drv  # noqa: E402

AREA = """# Ferrite dump v1, firmware test
# Zones (a channel's zone=N is one of these)
zone 1 "Home" scan=on shown=on distance=off resume=radio dwell=radio
ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 step=12.5kHz busy=on hidden
end
"""


class RT950Test(unittest.TestCase):
    def setUp(self):
        import tempfile
        self.tmp = tempfile.TemporaryDirectory()
        self.src = os.path.join(self.tmp.name, "mem.txt")
        with open(self.src, "w", encoding="utf-8") as f:
            f.write(AREA)

    def tearDown(self):
        self.tmp.cleanup()

    def radio(self, path=None):
        found = directory.get_radio_by_image(path or self.src)
        self.assertIsInstance(found, drv.LodestoneRT950Radio)
        return found

    def test_detected_and_round_trips_without_an_edit(self):
        r = self.radio()
        m = r.get_memory(0)
        self.assertEqual(m.name, "Calling")
        self.assertEqual(m.freq, 146_520_000)
        self.assertEqual(m.mode, "NFM")
        self.assertEqual(m.duplex, "")
        self.assertEqual(m.power, chirp_common.PowerLevel("Low"))
        self.assertTrue(any("step=12.5kHz" in l for l in r._lines))
        out = os.path.join(self.tmp.name, "again.txt")
        r.save(out)
        self.assertEqual(open(out, "rb").read(), AREA.encode())

    def test_a_name_edit_keeps_every_unmodelled_token(self):
        r = self.radio()
        m = r.get_memory(0)
        m.name = "Renamed"
        r.set_memory(m)
        out = os.path.join(self.tmp.name, "edited.txt")
        r.save(out)
        text = open(out, encoding="utf-8").read()
        line = [l for l in text.splitlines() if l.startswith("ch 1 ")][0]
        for token in ("step=12.5kHz", "busy=on", "hidden", "zone=1",
                      "power=low", "mode=NFM", "offset=simplex"):
            self.assertIn(token, line)
        again = drv.LodestoneRT950Radio(out)
        self.assertEqual(again.get_memory(0).name, "Renamed")

    def test_bank_zones_are_the_file_zones(self):
        r = self.radio()
        model = r.get_bank_model()
        self.assertTrue(model.get_mappings())
        mem = r.get_memory(0)
        self.assertEqual(r._zone_of[0], 0)
        model.add_memory_to_mapping(mem, model.get_mappings()[0])
        self.assertEqual(r._zone_of[0], 0)

    def test_am_is_supported_and_out_of_band_transmit_refused(self):
        r = self.radio()
        m = r.get_memory(0)
        m.mode = "AM"
        r.set_memory(m)
        m = r.get_memory(0)
        m.duplex = "+"
        m.offset = 500_000_000
        with self.assertRaises(errors.InvalidValueError):
            r.set_memory(m)

    def test_out_of_range_channels_are_refused(self):
        r = self.radio()
        m = chirp_common.Memory(4000)
        m.freq = 146_520_000
        with self.assertRaises(errors.InvalidMemoryLocation):
            r.set_memory(m)
        with self.assertRaises(errors.InvalidMemoryLocation):
            r.erase_memory(4000)

    def test_not_a_lodestone_file_is_refused(self):
        bad = os.path.join(self.tmp.name, "bad.txt")
        with open(bad, "w", encoding="utf-8") as f:
            f.write("hello\n")
        with self.assertRaises(errors.RadioError):
            drv.LodestoneRT950Radio(bad)

    def test_cut_short_and_newer_version_are_refused(self):
        short = os.path.join(self.tmp.name, "short.txt")
        with open(short, "w", encoding="utf-8") as f:
            f.write("# Ferrite dump v1, firmware test\nch 1 \"X\" 146.52000\n")
        with self.assertRaises(errors.RadioError):
            drv.LodestoneRT950Radio(short)
        newer = os.path.join(self.tmp.name, "new.txt")
        with open(newer, "w", encoding="utf-8") as f:
            f.write(AREA.replace("dump v1", "dump v2"))
        with self.assertRaises(errors.RadioError):
            drv.LodestoneRT950Radio(newer)


if __name__ == "__main__":
    unittest.main()
