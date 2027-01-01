"""Unit tests for tools/lodestone/chirp-convert.py: a CHIRP CSV export to a Lodestone memory file.

Fixtures are synthetic channels on public simplex and repeater frequencies, written from CHIRP's
documented generic CSV column layout (one radio-flavored lowercase variant); no real codeplug.

    python3 -m unittest discover -s tools/lodestone/tests"""
import importlib.util
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
sys.path.insert(0, os.path.dirname(os.path.dirname(HERE)))  # tools/, for loadch
import loadch  # noqa: E402

spec = importlib.util.spec_from_file_location("chirp_convert", os.path.join(os.path.dirname(HERE), "chirp-convert.py"))
cc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cc)

FIXTURES = os.path.join(HERE, "fixtures")

GENERIC_LINES = [
    'ch 1 "Simplex Test" 146.52000 offset=simplex mode=FM tone=off',
    'ch 2 "Two Meter Rptr" 146.88000 offset=-0.60000 mode=FM tone=88.5',
    'ch 3 "UHF Repeater" 446.50000 offset=-5.00000 mode=NFM txtone=123.0 rxtone=off',
    'ch 4 "Split DCS" 434.50000 offset=split tx=433.00000 mode=FM txtone=D023N rxtone=D023I',
    'ch 5 "Cross T2D" 146.61000 offset=-0.60000 mode=FM txtone=100.0 rxtone=D023N',
    'ch 6 "Skip Flag" 446.00000 offset=simplex mode=FM tone=off skip',
]

LOWERCASE_LINES = [
    'ch 1 "Lower Case" 145.23000 offset=-0.60000 mode=FM tone=74.2',
    'ch 2 "tiny name" 446.00000 offset=simplex mode=FM tone=off',
]

# CHIRP's real output form: every column filled (defaults 88.5 / 023 / NN / Tone->Tone / 50W),
# six-decimal frequencies and offsets. Rows 1-12 convert, 13-19 are skipped with reasons.
REAL_DEFAULT_LINES = [
    'ch 1 "Default Fill" 146.52000 offset=simplex mode=FM tone=off',
    'ch 2 "RX Only" 146.94000 offset=simplex mode=FM tone=off rxonly',
    'ch 3 "Two Meter Rptr" 146.88000 offset=-0.60000 mode=FM tone=88.5',
    'ch 4 "Cross R Tone" 146.61000 offset=-0.60000 mode=FM txtone=off rxtone=100.0',
    'ch 5 "Cross R DCS" 146.64000 offset=-0.60000 mode=FM txtone=off rxtone=D047N',
    'ch 6 "Cross T DCS" 146.67000 offset=-0.60000 mode=FM txtone=D054N rxtone=off',
    'ch 7 "Cross T Tone" 146.70000 offset=-0.60000 mode=FM txtone=110.9 rxtone=off',
    'ch 8 "Cross D2T" 146.73000 offset=-0.60000 mode=FM txtone=D067N rxtone=123.0',
    'ch 9 "DCS Same" 446.00000 offset=simplex mode=FM txtone=D067N rxtone=D067I',
    'ch 10 "Priority" 146.76000 offset=simplex mode=FM tone=off priority',
    'ch 11 "Short DCS" 446.02500 offset=simplex mode=FM tone=D023N',
    'ch 12 "n code" 446.05000 offset=simplex mode=FM tone=off',
]


def read_fixture(name):
    with open(os.path.join(FIXTURES, name), encoding="utf-8") as f:
        return f.read()


def ch_lines(text):
    return [l for l in text.splitlines() if l and not l.startswith("#")]


class Convert(unittest.TestCase):
    def check_file(self, text):
        """Every emitted memory file passes loadch's offline grammar check."""
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write(text)
            path = f.name
        self.addCleanup(os.unlink, path)
        self.assertEqual(loadch.check_lines(path), [], path)

    def test_generic_fixture_converts_to_exact_ch_lines(self):
        out, report = cc.convert(read_fixture("chirp-generic.csv"), source_name="chirp-generic.csv")
        self.assertEqual(ch_lines(out), GENERIC_LINES)
        self.assertEqual(out.splitlines()[0],
                         "# Lodestone memory file converted from a CHIRP CSV export by"
                         " tools/lodestone/chirp-convert.py")
        self.assertTrue(out.splitlines()[1].startswith("# Source: chirp-generic.csv."))
        self.assertEqual(report[-1], "6 channel(s) converted from channel 1, 5 row(s) skipped")
        self.assertEqual(len([r for r in report if "skipped (" in r]), 5)
        self.check_file(out)

    def test_lowercase_variant_without_trailing_columns(self):
        out, report = cc.convert(read_fixture("chirp-lowercase.csv"))
        self.assertEqual(ch_lines(out), LOWERCASE_LINES)
        self.assertEqual(report[-1], "2 channel(s) converted from channel 1, 0 row(s) skipped")
        self.check_file(out)

    def test_quoted_header_names_convert(self):
        header = ('"Location","Name","Frequency","Duplex","Offset","Tone","rToneFreq","cToneFreq",'
                  '"DtcsCode","DtcsPolarity","RxDtcsCode","CrossMode","Mode","TStep","Skip","Power","Comment"')
        csv = header + '\n"0","Quoted Header","146.52000","","","","127.3","","","","","","FM","5.0","",""\n'
        out, report = cc.convert(csv)
        self.assertEqual(ch_lines(out), ['ch 1 "Quoted Header" 146.52000 offset=simplex mode=FM tone=off'])
        self.check_file(out)

    def test_real_chirp_default_filled_fixture(self):
        """CHIRP fills every column with defaults; Duplex off must never become a transmit-enabled row."""
        out, report = cc.convert(read_fixture("chirp-real-defaults.csv"), source_name="chirp-real-defaults.csv")
        self.assertEqual(ch_lines(out), REAL_DEFAULT_LINES)
        self.assertIn("12 channel(s) converted from channel 1, 7 row(s) skipped", report)
        reasons = "; ".join(report)
        for why in ("HF channels must be simplex",          # the 6 m repeater
                    "outside 64-1000 MHz",                   # the 23 cm repeater
                    "FM below 18 MHz",                       # 40 m FM
                    "outside the same US amateur band",      # 60 m (no FM band)
                    "CW-only sub-band",                      # 144.0-144.1 MHz
                    "Tone mode 'TSQL-R' not understood",
                    "Duplex + without a usable Offset"):
            self.assertIn(why, reasons, why)
        self.assertIn("name altered ('Ünïcode名' -> 'n code')", "; ".join(report))  # L2: nothing changed silently
        self.assertEqual(len([r for r in report if "skipped (" in r]), 7)
        self.check_file(out)

    def test_each_skip_reason_once(self):
        header = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," \
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment"
        rows = [
            "0,OK Simplex,446.00000,,,,,127.3,,,,,FM,5.0,,,",
            "1,Airband RX,123.45000,,,,,127.3,,,,,FM,5.0,,,",                       # out of band (RX)
            "2,Cross Band,145.50000,split,435.00000,,,,,NN,,DTCS->DTCS,FM,5.0,,,",  # cross-band pair
            "3,Too Wide,146.55000,,,,,,,,,,WFM,200.0,,,",                           # a wide FM mode
            "4,Digital,446.10000,,,,,,,,,,DV,5.0,,,",                               # a digital mode
            "5,Odd Digits,146.520001,,,,,,,,,,FM,5.0,,,",                           # not exact to 10 Hz
            "6,Loud Tone,446.00000,,,Tone,300.0,,,,,,FM,5.0,,,",                    # CTCSS 300.0 Hz
            "7,Octal Eight,446.00000,,,DTCS,,,088,NN,,DTCS->DTCS,FM,5.0,,,",            # a digit 8 in a DCS code
            "8,Odd Tone Word,446.00000,,,TSQLX,,,,,,,FM,5.0,,,",                    # an unknown Tone word
            ",No Location,146.52000,,,,,127.3,,,,,FM,5.0,,,",                       # no Location content
            "9,No Frequency,,,,,,,,,,,,,,,",                                        # empty Frequency
        ]
        out, report = cc.convert(header + "\n" + "\n".join(rows) + "\n")
        self.assertEqual(ch_lines(out), ['ch 1 "OK Simplex" 446.00000 offset=simplex mode=FM tone=off'])
        reasons = "; ".join(report)
        for why in ("outside the same US amateur band", "is not FM or NFM", "not exact to 10 Hz",
                    "CTCSS tone missing or unsupported", "not three octal digits",
                    "Tone mode 'TSQLX' not understood", "no Location", "Frequency missing"):
            self.assertIn(why, reasons, why)
        self.assertEqual(len([r for r in report if "skipped (" in r]), 10)
        self.check_file(out)

    def test_name_truncated_to_sixteen_printable_bytes_and_quoted(self):
        header = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," \
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment"
        csv = header + "\n" + '1,A"b\\cd efghijklmnopq,146.52000,,,,,127.3,,,,,FM,5.0,,,\n'
        out, _ = cc.convert(csv)
        self.assertEqual(ch_lines(out)[0],
                         'ch 1 "A\\"b\\\\cd efghijklm" 146.52000 offset=simplex mode=FM tone=off')
        self.check_file(out)

    def test_start_numbers_and_the_four_thousand_limit(self):
        header = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," \
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment"
        two = header + "\n" + "1,A,146.52000,,,,,127.3,,,,,FM,5.0,,,\n" \
                             "2,B,446.00000,,,,,127.3,,,,,FM,5.0,,,\n"
        out, report = cc.convert(two, start=3999)
        self.assertTrue(ch_lines(out)[0].startswith("ch 3999 "))
        self.assertEqual(report[-1], "2 channel(s) converted from channel 3999, 0 row(s) skipped")
        with self.assertRaises(cc.ConvertError):
            cc.convert(two, start=4000)
        with self.assertRaises(cc.ConvertError):
            cc.convert(two, start=0)

    def test_unusable_files_are_refused_whole(self):
        with self.assertRaises(cc.ConvertError) as no_column:
            cc.convert(read_fixture("chirp-generic.csv").replace("Frequency", "Frequencia"))
        self.assertIn("no Frequency column", str(no_column.exception))
        with self.assertRaises(cc.ConvertError) as no_loc:
            cc.convert("Name,Frequency\nA,146.52000\n")
        self.assertIn("no Location column", str(no_loc.exception))
        with self.assertRaises(cc.ConvertError) as dup:
            cc.convert("Location,Frequency,Frequency\n1,146.52000,146.52000\n")
        self.assertIn("duplicate column", str(dup.exception))
        with self.assertRaises(cc.ConvertError):
            cc.convert("")

    def test_huge_field_and_non_utf8_files_are_reported_not_tracebacks(self):
        header = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," \
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment"
        with self.assertRaises(cc.ConvertError) as huge:
            cc.convert(header + "\n1,\"" + "x" * 200_000 + "\",146.52000\n")
        self.assertIn("could not be parsed", str(huge.exception))
        with tempfile.NamedTemporaryFile("wb", suffix=".csv", delete=False) as f:
            f.write(header.encode() + "\n1,Ünïcode,146.52000\n".encode("cp1252"))
            path = f.name
        self.addCleanup(os.unlink, path)
        with self.assertRaises(cc.ConvertError) as notutf8:
            cc.convert_file(path, path + ".out")
        self.assertIn("not UTF-8", str(notutf8.exception))
        self.assertFalse(os.path.exists(path + ".out"))

    def test_frequencies_stay_integer_tenth_hz(self):
        self.assertEqual(cc.freq10("146.52000"), 14_652_000)
        self.assertEqual(cc.freq10("146.520000"), 14_652_000)       # trailing zeros are exact
        self.assertIsNone(cc.freq10("146.520001"))                  # nothing is rounded
        self.assertIsNone(cc.freq10("abc"))
        self.assertIsNone(cc.freq10(""))
        self.assertEqual(cc.mhz5(14_652_000), "146.52000")

    def test_the_six_meter_cw_only_subband_is_refused(self):
        """50.0-50.1 MHz is CW-only, so FM and NFM there must be skipped, not written."""
        header = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," \
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment"
        rows = [
            "1,Six Lower,50.00000,,,,,127.3,,,,,FM,5.0,,,",
            "2,Six Middle,50.05000,,,,,127.3,,,,,NFM,5.0,,,",
            "3,Six Upper,50.10000,,,,,127.3,,,,,FM,5.0,,,",
            "4,Six Past,50.20000,,,,,127.3,,,,,FM,5.0,,,",
        ]
        out, report = cc.convert(header + "\n" + "\n".join(rows) + "\n")
        # 50.0 and 50.05 are inside the CW-only sub-band; 50.1 and 50.2 are past it.
        self.assertEqual(ch_lines(out), ['ch 1 "Six Upper" 50.10000 offset=simplex mode=FM tone=off',
                                         'ch 2 "Six Past" 50.20000 offset=simplex mode=FM tone=off'])
        reasons = "; ".join(report)
        self.assertIn("line 2: skipped (transmit frequency in a CW-only sub-band", reasons)
        self.assertIn("line 3: skipped (transmit frequency in a CW-only sub-band", reasons)
        self.assertNotIn("line 4: skipped", reasons)
        self.assertNotIn("line 5: skipped", reasons)
        self.check_file(out)


if __name__ == "__main__":
    unittest.main()
