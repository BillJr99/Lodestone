"""tools/mkwords.py pure helpers: plain, ok, keyseq, scowl_levels, ranked, letters, bucket, pack,
first_rate. They pin the existing builder; no network, no writes into assets/words/.

    python3 -m unittest discover -s tools/tests -p 'test_mkwords.py'"""
import os
import struct
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import mkwords  # noqa: E402


class PlainOkKeys(unittest.TestCase):
    def test_plain_strips_comments_and_blanks(self):
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write("# comment\n  hello  \n\n\tworld\t\n   # another\n")
            path = f.name
        try:
            self.assertEqual(mkwords.plain(path), ["hello", "world"])
        finally:
            os.unlink(path)

    def test_ok_letters_only_up_to_15(self):
        for w in ("a", "hello", "abcdefghijklmno"):
            self.assertTrue(mkwords.ok(w), w)
        for w in ("", "ab7", "don't", "ABC", "abcdefghijklmnop", "a-b"):
            self.assertFalse(mkwords.ok(w), w)

    def test_keyseq_t9(self):
        self.assertEqual(mkwords.keyseq("cat"), "228")
        self.assertEqual(mkwords.keyseq("a"), "2")
        self.assertEqual(mkwords.keyseq("z"), "9")
        self.assertEqual(mkwords.keyseq("'"), "1")
        self.assertEqual(mkwords.keyseq("don't"), "36618")


class ScowlLevels(unittest.TestCase):
    def test_levels_forms_and_minimum(self):
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write("# comment\n\n1: foo\n1 2: bar: baz, qux\n3: foo\n1: qux <tag> (variant)\n")
            path = f.name
        try:
            lev = mkwords.scowl_levels(path)
        finally:
            os.unlink(path)
        self.assertEqual(lev["foo"], 1)    # the minimum of 1 and 3
        self.assertEqual(lev["bar"], 1)
        self.assertEqual(lev["baz"], 1)
        self.assertEqual(lev["qux"], 1)    # the variant and the tag line
        self.assertNotIn("comment", lev)
        self.assertNotIn("variant", lev)


class Ranked(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.words = self.dir.name
        with open(os.path.join(self.words, "core.txt"), "w") as f:
            f.write("hello\nWORLD\n")
        with open(os.path.join(self.words, "ham.txt"), "w") as f:
            f.write("cq\n")
        with open(os.path.join(self.words, "aprs_counts.txt"), "w") as f:
            f.write("radio\t5\nuptime\t9\nsingle\t1\n")
        with open(os.path.join(self.words, "abbrev.txt"), "w") as f:
            f.write("see you later\tcyl\n")
        with open(os.path.join(self.words, "quick.txt"), "w") as f:
            f.write("73\n")
        self.scowl = os.path.join(self.words, "scowl.txt")
        with open(self.scowl, "w") as f:
            f.write("1: hello\n1: radio\n50: single\n35: common\n36: rare\n50: ordinary\n")
        self._patch = mock.patch.object(mkwords, "WORDS", self.words)
        self._patch.start()
        self.addCleanup(self._patch.stop)

    def test_core_then_ham_then_counted_english(self):
        order, core, caps = mkwords.ranked(self.scowl, big=False, min_count=2)
        self.assertEqual(order, ["hello", "world", "cq", "radio"])
        self.assertEqual(core, ["hello", "WORLD"])
        self.assertTrue(caps["world"])
        self.assertFalse(caps["hello"])
        self.assertNotIn("uptime", order)   # banner word: no SCOWL level
        self.assertNotIn("single", order)   # below --min-count
        self.assertNotIn("common", order)   # the --big band only
        self.assertNotIn("rare", order)     # level 36 is outside the band

    def test_big_adds_the_common_band(self):
        order, core, caps = mkwords.ranked(self.scowl, big=True, min_count=2)
        self.assertEqual(order, ["hello", "world", "cq", "radio", "common"])
        self.assertNotIn("rare", order)
        self.assertNotIn("ordinary", order)

    def test_min_count_one_includes_the_single_sighting(self):
        order, core, caps = mkwords.ranked(self.scowl, big=False, min_count=1)
        self.assertIn("single", order)
        self.assertNotIn("uptime", order)


class LettersBucket(unittest.TestCase):
    def test_letters_5_bits_left_aligned(self):
        self.assertEqual(mkwords.letters(""), b"")
        self.assertEqual(mkwords.letters("a"), b"\x08")
        self.assertEqual(mkwords.letters("z"), b"\xd0")
        self.assertEqual(mkwords.letters("ab"), b"\x08\x80")
        self.assertEqual(mkwords.letters("cat"), b"\x18\x68")

    def test_bucket_two_letters_and_one_letter(self):
        self.assertEqual(mkwords.bucket("22"), 0)
        self.assertEqual(mkwords.bucket("23"), 1)
        self.assertEqual(mkwords.bucket("99"), 63)
        self.assertEqual(mkwords.bucket("2"), 64)
        self.assertEqual(mkwords.bucket("5"), 67)
        self.assertEqual(mkwords.bucket("9"), 71)


class PackFirstRate(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.words = self.dir.name
        with open(os.path.join(self.words, "abbrev.txt"), "w") as f:
            f.write("see you later\tcyl\n")
        with open(os.path.join(self.words, "quick.txt"), "w") as f:
            f.write("73\n")
        self._patch = mock.patch.object(mkwords, "WORDS", self.words)
        self._patch.start()
        self.addCleanup(self._patch.stop)

    def test_pack_header_table_and_sections(self):
        blob, r7 = mkwords.pack(["hello", "world"], {"world": True})
        self.assertEqual(blob[:4], b"FT9D")
        version, reserved, n, short_off, quick_off = struct.unpack("<BBHII", blob[4:16])
        self.assertEqual(version, 2)
        self.assertEqual(reserved, 0)
        self.assertEqual(n, 2)
        self.assertEqual(r7, {"hello": 127, "world": 1})
        table = struct.unpack("<" + "IH" * 72, blob[16:16 + 72 * 6])
        counts = table[1::2]
        self.assertEqual(sum(counts), 2)
        self.assertEqual(counts[mkwords.bucket(mkwords.keyseq("hello"))], 1)
        self.assertEqual(counts[mkwords.bucket(mkwords.keyseq("world"))], 1)
        self.assertIn(b"see you later\x00CYL\x00", blob)
        self.assertIn(b"\x0173\x00", blob)
        self.assertGreater(short_off, 16 + 72 * 6)
        self.assertGreater(quick_off, short_off)
        self.assertEqual(len(blob), quick_off + 4)   # quick count byte + "73\0"

    def test_first_rate_counts_clashes_and_skips_non_words(self):
        order = ["cat", "bat", "dog"]
        r8 = {"cat": 127, "bat": 60, "dog": 127}
        first, total, clash = mkwords.first_rate(["cat", "bat", "dog", "c7"], order, r8)
        self.assertEqual(total, 3)                  # "c7" is not a word
        self.assertEqual(first, 2)                  # cat and dog lead their keys
        self.assertEqual(clash, [("bat", "cat")])

    def test_first_rate_empty(self):
        self.assertEqual(mkwords.first_rate([], ["cat"], {"cat": 127}), (0, 0, []))


if __name__ == "__main__":
    unittest.main()
