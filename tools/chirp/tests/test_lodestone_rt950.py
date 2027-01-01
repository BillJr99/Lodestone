# SPDX-License-Identifier: GPL-3.0-or-later
"""The Lodestone RT-950 memory-file driver against the pinned CHIRP API."""

import os
import sys
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))
sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))

from chirp import chirp_common, directory, errors  # noqa: E402
import lodestone_rt950 as drv  # noqa: E402
import loadch  # noqa: E402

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

    PROBE = """# Ferrite dump v1, firmware test
zone 1 "Home base" scan=on
ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1
ch 2 "My Repeater" 146.94000 offset=-0.60000 mode=FM tone=D023N power=high zone=1
ch 3 "Tower" 118.30000 offset=simplex mode=AM tone=off power=low rxonly
end
"""

    def probe_radio(self):
        path = os.path.join(self.tmp.name, "probe.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(self.PROBE)
        return drv.LodestoneRT950Radio(path), path

    def saved(self, r):
        out = os.path.join(self.tmp.name, "saved.txt")
        r.save(out)
        self.assertEqual([], loadch.check_lines(out))
        with open(out, encoding="utf-8") as f:
            return f.read()

    def test_a_name_edit_keeps_other_channel_lines_raw(self):
        r, _ = self.probe_radio()
        m = r.get_memory(0)
        m.name = "X"
        r.set_memory(m)
        text = self.saved(r)
        other = [l for l in text.splitlines() if l.startswith("ch 2 ")][0]
        self.assertEqual('ch 2 "My Repeater" 146.94000 offset=-0.60000 '
                         'mode=FM tone=D023N power=high zone=1', other)
        edited = [l for l in text.splitlines() if l.startswith("ch 1 ")][0]
        self.assertIn('"X"', edited)

    def test_a_new_channel_is_not_written_twice(self):
        r, _ = self.probe_radio()
        m = chirp_common.Memory(9)
        m.freq = 147_000_000
        m.mode = "FM"
        m.name = "New one"
        r.set_memory(m)
        text = self.saved(r)
        lines = [l for l in text.splitlines() if l.startswith("ch 10 ")]
        self.assertEqual(1, len(lines))
        self.assertTrue(lines[0].startswith('ch 10 "New one" '))
        self.assertEqual(147_000_000, r.get_memory(9).freq)

    def test_an_erased_channel_line_is_dropped(self):
        r, _ = self.probe_radio()
        r.erase_memory(1)
        text = self.saved(r)
        self.assertFalse(any(l.startswith("ch 2 ") for l in text.splitlines()))
        self.assertTrue(any(l.startswith("ch 3 ") for l in text.splitlines()))

    def test_dcs_codes_round_trip_as_decimal_digits(self):
        r, _ = self.probe_radio()
        m = r.get_memory(1)
        self.assertEqual(23, m.dtcs)
        m.dtcs = 23
        m.tmode = "DTCS"
        r.set_memory(m)
        line = [l for l in self.saved(r).splitlines() if l.startswith("ch 2 ")][0]
        self.assertIn("tone=D023N", line)
        self.assertIn("power=high", line)

    def test_every_dtcs_code_both_polarities_round_trips(self):
        for code in chirp_common.ALL_DTCS_CODES:
            for pol in ("NN", "RR"):
                r, _ = self.probe_radio()
                m = r.get_memory(1)
                m.dtcs = code
                m.tmode = "DTCS"
                m.dtcs_polarity = pol
                r.set_memory(m)
                text = self.saved(r)
                path = os.path.join(self.tmp.name, "dtcs.txt")
                with open(path, "w", encoding="utf-8") as f:
                    f.write(text)
                back = drv.LodestoneRT950Radio(path)
                self.assertEqual(code, back.get_memory(1).dtcs)
                self.assertEqual(pol, back.get_memory(1).dtcs_polarity)

    def test_get_features_validates_every_fixture_memory(self):
        r, _ = self.probe_radio()
        features = r.get_features()
        chirp_common._ = lambda text: text  # the pinned CHIRP CLI has no gettext install
        for number in range(3):
            self.assertEqual([], features.validate_memory(r.get_memory(number)))

    def test_a_receive_only_airband_channel_can_be_edited(self):
        r, _ = self.probe_radio()
        m = r.get_memory(2)
        m.name = "TWR"
        r.set_memory(m)
        line = [l for l in self.saved(r).splitlines() if l.startswith("ch 3 ")][0]
        self.assertIn('"TWR"', line)
        self.assertIn("rxonly", line)

    def test_off_flag_words_mean_off(self):
        # term/cmd.rs field(): a bare flag is on, `flag=off` (or `no`) is off. The driver
        # must not read `rxonly=off` as receive-only, or a rename writes `rxonly` back on.
        text = self.PROBE.replace(
            'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1',
            'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low rxonly=off zone=1')
        path = os.path.join(self.tmp.name, "off.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        r = drv.LodestoneRT950Radio(path)
        m = r.get_memory(0)
        self.assertNotEqual("off", m.duplex)
        m.name = "TWR"
        r.set_memory(m)
        line = [l for l in self.saved(r).splitlines() if l.startswith("ch 1 ")][0]
        self.assertNotIn("rxonly", line)

    def test_skip_and_priority_flag_words(self):
        # A bare flag is on; `skip=on`/`priority=on` are on and `=off` is off; the last one wins.
        def skip_of(line):
            text = self.PROBE.replace(
                'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1',
                line)
            path = os.path.join(self.tmp.name, "skip.txt")
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            return drv.LodestoneRT950Radio(path).get_memory(0).skip

        base = 'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low'
        self.assertEqual("S", skip_of(base + " skip=on zone=1"))
        self.assertEqual("P", skip_of(base + " priority=on zone=1"))
        self.assertEqual("", skip_of(base + " skip=off zone=1"))
        self.assertEqual("", skip_of(base + " priority=off zone=1"))
        self.assertEqual("P", skip_of(base + " skip priority"))
        self.assertEqual("S", skip_of(base + " priority skip"))

    def test_flag_words_mean_on_unless_off_or_no(self):
        # cmd.rs on_off(): a bare flag is on; a value is off only for `off` or `no`.
        def rx_only_of(word):
            text = self.PROBE.replace(
                'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1',
                'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low rxonly=%s zone=1' % word)
            path = os.path.join(self.tmp.name, "word.txt")
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            return drv.LodestoneRT950Radio(path).get_memory(0).duplex == "off"

        for word in ("on", "yes", "1", "true", "", "ON", "Yes"):
            self.assertTrue(rx_only_of(word), "rxonly=%s" % word)
        for word in ("off", "no", "OFF", "No"):
            self.assertFalse(rx_only_of(word), "rxonly=%s" % word)

    def test_a_later_flag_word_wins(self):
        def get(line):
            text = self.PROBE.replace(
                'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1', line)
            path = os.path.join(self.tmp.name, "later.txt")
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            return drv.LodestoneRT950Radio(path).get_memory(0)

        base = 'ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low'
        self.assertNotEqual("off", get(base + " rxonly rxonly=off zone=1").duplex)
        self.assertEqual("off", get(base + " rxonly=off rxonly zone=1").duplex)
        self.assertEqual("", get(base + " skip skip=off zone=1").skip)
        self.assertEqual("S", get(base + " skip=off skip zone=1").skip)
        # priority=off clears only a priority, so the earlier skip stands.
        self.assertEqual("S", get(base + " skip priority=off zone=1").skip)
        self.assertEqual("S", get(base + " priority=off skip zone=1").skip)

    def test_hf_modes_follow_the_radio_rules(self):
        # crates/ferrite-app/src/screens/hf.rs:398 channel_mode_ok: AM anywhere,
        # USB/LSB/CW below SSB_TOP (hf.rs:60), FM/NFM from CHIP1_FROM (hf.rs:56).
        # crates/ferrite-app/src/chfield.rs:114 check_edit makes every HF channel simplex.
        r, _ = self.probe_radio()
        m = chirp_common.Memory(9)
        m.freq = 7_200_000
        m.mode = "LSB"
        r.set_memory(m)
        self.assertIn("mode=LSB", self.saved(r))
        with self.assertRaises(errors.InvalidValueError):
            r.set_memory(self._memory_at(7_200_000, "FM"))
        with self.assertRaises(errors.InvalidValueError):
            r.set_memory(self._memory_at(50_000_000, "USB"))

    def test_the_six_meter_cw_only_subband_is_refused(self):
        # 50.0-50.1 MHz is CW-only: the radio refuses FM there, so the driver must too,
        # even though 50 MHz is below the 64 MHz HF boundary.
        r, _ = self.probe_radio()
        with self.assertRaises(errors.InvalidValueError):
            r.set_memory(self._memory_at(50_050_000, "FM"))
        with self.assertRaises(errors.InvalidValueError):
            r.set_memory(self._memory_at(50_050_000, "NFM"))
        # 50.1 MHz is past the CW-only part: FM is allowed there.
        r.set_memory(self._memory_at(50_100_000, "FM"))
        self.assertIn("50.10000", self.saved(r))

    def _memory_at(self, freq, mode):
        m = chirp_common.Memory(9)
        m.freq = freq
        m.mode = mode
        return m

    def test_blank_lines_do_not_break_the_file_and_line_numbers_are_real(self):
        text = self.PROBE.replace("zone 1", "\nzone 1")
        path = os.path.join(self.tmp.name, "blank.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        self.assertEqual("Calling", drv.LodestoneRT950Radio(path).get_memory(0).name)
        late = os.path.join(self.tmp.name, "late.txt")
        with open(late, "w", encoding="utf-8") as f:
            f.write(self.PROBE + "extra\n")
        with self.assertRaisesRegex(errors.RadioError, "line 6"):
            drv.LodestoneRT950Radio(late)

    def test_sync_lives_on_the_radio(self):
        r, _ = self.probe_radio()
        with self.assertRaisesRegex(errors.RadioError, "not supported yet"):
            r.sync_in()
        with self.assertRaisesRegex(errors.RadioError, "not supported yet"):
            r.sync_out()

    def test_a_transmit_tone_alone_reads_as_tone(self):
        r, _ = self.probe_radio()
        m = r.get_memory(0)
        m.tmode = "Tone"
        m.rtone = 100.4
        r.set_memory(m)
        self.assertEqual("Tone", r.get_memory(0).tmode)

    def test_crlf_files_keep_their_line_ends_on_an_edit(self):
        path = os.path.join(self.tmp.name, "crlf.txt")
        with open(path, "wb") as f:
            f.write(AREA.replace("\n", "\r\n").encode())
        r = drv.LodestoneRT950Radio(path)
        m = r.get_memory(0)
        m.name = "Renamed"
        r.set_memory(m)
        out = os.path.join(self.tmp.name, "out.txt")
        r.save(out)
        raw = open(out, "rb").read()
        self.assertIn(b"\r\n", raw)
        self.assertNotIn(b"\r\r", raw)

    TONES = """# Ferrite dump v1, firmware test
zone 1 "Home base" scan=on
zone 2 "Away" scan=on
ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1
ch 2 "My Repeater" 146.94000 offset=-0.60000 mode=FM txtone=off rxtone=100.0 power=high zone=1
ch 3 "Tx dcs" 146.94000 offset=-0.60000 mode=FM txtone=D023N rxtone=off power=high zone=1
ch 4 "Rx dcs" 146.94000 offset=-0.60000 mode=FM txtone=off rxtone=D023N power=high zone=1
end
"""

    def tones_radio(self):
        path = os.path.join(self.tmp.name, "tones.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(self.TONES)
        return drv.LodestoneRT950Radio(path)

    def channel_line(self, text, number):
        return [l for l in text.splitlines() if l.startswith("ch %d " % number)][0]

    def test_single_sided_tones_survive_a_rename(self):
        cases = {
            2: ("txtone=off", "rxtone=100.0"),
            3: ("txtone=D023N", "rxtone=off"),
            4: ("txtone=off", "rxtone=D023N"),
        }
        for number, words in cases.items():
            r = self.tones_radio()
            m = r.get_memory(number - 1)
            m.name = "X"
            r.set_memory(m)
            line = self.channel_line(self.saved(r), number)
            for word in words:
                self.assertIn(word, line)
            self.assertFalse(any(t.startswith("tone=") for t in line.split()))

    def test_a_new_channel_edited_again_is_saved_once(self):
        r = self.tones_radio()
        m = chirp_common.Memory(9)
        m.freq = 147_000_000
        m.mode = "FM"
        m.name = "New"
        r.set_memory(m)
        m = r.get_memory(9)
        m.name = "Second"
        r.set_memory(m)
        lines = [l for l in self.saved(r).splitlines() if l.startswith("ch 10 ")]
        self.assertEqual(1, len(lines))
        self.assertIn('"Second"', lines[0])

    def test_an_erased_number_used_again_writes_one_line(self):
        r = self.tones_radio()
        r.erase_memory(1)
        m = chirp_common.Memory(1)
        m.freq = 147_000_000
        m.mode = "FM"
        m.name = "Back"
        r.set_memory(m)
        lines = [l for l in self.saved(r).splitlines() if l.startswith("ch 2 ")]
        self.assertEqual(1, len(lines))
        self.assertIn('"Back"', lines[0])

    def test_moving_a_zone_changes_only_the_zone_word(self):
        r = self.tones_radio()
        model = r.get_bank_model()
        banks = model.get_mappings()
        model.remove_memory_from_mapping(r.get_memory(1), banks[0])
        model.add_memory_to_mapping(r.get_memory(1), banks[1])
        text = self.saved(r)
        line = self.channel_line(text, 2)
        self.assertIn("zone=2", line)
        self.assertNotIn("zone=1", line)
        self.assertIn('"My Repeater"', line)
        self.assertIn("rxtone=100.0", line)

    def test_a_new_channel_can_be_put_in_a_zone(self):
        r = self.tones_radio()
        m = chirp_common.Memory(9)
        m.freq = 147_000_000
        m.mode = "FM"
        m.name = "New"
        r.set_memory(m)
        model = r.get_bank_model()
        model.add_memory_to_mapping(r.get_memory(9), model.get_mappings()[1])
        line = self.channel_line(self.saved(r), 10)
        self.assertIn("zone=2", line)

    def test_an_unchanged_memory_keeps_every_modelled_word(self):
        wanted = {
            1: ("offset=simplex", "mode=NFM", "tone=off", "power=low", "zone=1"),
            2: ("offset=-0.60000", "mode=FM", "txtone=off", "rxtone=100.0",
                "power=high", "zone=1"),
            3: ("offset=-0.60000", "mode=FM", "txtone=D023N", "rxtone=off",
                "power=high", "zone=1"),
            4: ("offset=-0.60000", "mode=FM", "txtone=off", "rxtone=D023N",
                "power=high", "zone=1"),
        }
        for number, words in wanted.items():
            r = self.tones_radio()
            m = r.get_memory(number - 1)
            r.set_memory(m)
            line = self.channel_line(self.saved(r), number)
            for word in words:
                self.assertIn(word, line)

    def test_a_zone_word_inside_a_quoted_name_is_not_changed(self):
        path = os.path.join(self.tmp.name, "named.txt")
        text = self.TONES.replace('ch 2 "My Repeater"', 'ch 2 "Net zone=1"')
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        r = drv.LodestoneRT950Radio(path)
        model = r.get_bank_model()
        banks = model.get_mappings()
        model.remove_memory_from_mapping(r.get_memory(1), banks[0])
        model.add_memory_to_mapping(r.get_memory(1), banks[1])
        line = self.channel_line(self.saved(r), 2)
        self.assertIn('"Net zone=1"', line)
        self.assertTrue(line.endswith("zone=2"))

    def test_erase_save_put_back_survives_further_saves(self):
        r = self.tones_radio()
        m = r.get_memory(1)
        r.erase_memory(1)
        first = self.saved(r)
        self.assertFalse(any(l.startswith("ch 2 ") for l in first.splitlines()))
        r.set_memory(m)
        second = self.saved(r)
        self.assertEqual(1, len([l for l in second.splitlines() if l.startswith("ch 2 ")]))
        m2 = r.get_memory(1)
        r.set_memory(m2)
        third = self.saved(r)
        self.assertEqual(1, len([l for l in third.splitlines() if l.startswith("ch 2 ")]))

    def test_dtcs_without_an_explicit_code_keeps_chirps_default(self):
        r = self.tones_radio()
        m = r.get_memory(0)
        m.tmode = "DTCS"
        r.set_memory(m)
        self.assertIn("tone=D023N", self.saved(r))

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
