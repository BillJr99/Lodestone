"""tools/aprs_corpus.py pure helpers, offline: human(), mostly_words(), english()/lexicon(), count().

    python3 -m unittest discover -s tools/tests

No network and no radio: the count test runs over a temporary log and a temporary word directory,
so the repository's assets/words is never written.
"""
import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import aprs_corpus as aprs  # noqa: E402


def packet(src, dest, text, tocall="APRS"):
    """One APRS-IS message packet, in the capture log's tab-separated form."""
    return f"{src}>{tocall}::{dest:<9}:{text}"


class Human(unittest.TestCase):
    def test_bot_destination_rejected(self):
        self.assertFalse(aprs.human("N1CALL", "APRS", "NWS", "hello there friend"))
        self.assertFalse(aprs.human("N1CALL", "APRS", "WXBOT", "hello there friend"))

    def test_to_self_rejected(self):
        self.assertFalse(aprs.human("N1CALL-1", "APRS", "N1CALL", "hello there friend"))

    def test_machine_text_rejected(self):
        for text in ("ack", "rej", "https://example.invalid/x", "T#123", "?WX"):
            self.assertFalse(aprs.human("N1CALL", "APRS", "APRS", text), text)

    def test_numbers_only_rejected(self):
        self.assertFalse(aprs.human("N1CALL", "APRS", "APRS", "12345 67890"))

    def test_plain_words_accepted(self):
        self.assertTrue(aprs.human("N1CALL", "APRS", "APRS", "hello there friend"))


class MostlyWords(unittest.TestCase):
    def test_letters_outnumber_digits(self):
        self.assertTrue(aprs.mostly_words("hello there friend"))
        self.assertFalse(aprs.mostly_words("12345"))
        self.assertFalse(aprs.mostly_words("a1b2c3d4"))


class English(unittest.TestCase):
    def test_lexicon_reads_a_temp_scowl_file(self):
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write("80: hello\n80: zzzzq\n")
            path = f.name
        try:
            lex = aprs.lexicon(path)
            self.assertIn("hello", lex)
            self.assertIn("zzzzq", lex)
            self.assertNotIn("80", lex)
        finally:
            os.unlink(path)

    def test_english_uses_the_lexicon(self):
        lex = {"hello", "there", "friend"}
        self.assertTrue(aprs.english("hello there friend", lex))
        self.assertFalse(aprs.english("zzzzq vvvvv", lex))
        self.assertFalse(aprs.english("", lex))


class Count(unittest.TestCase):
    def test_count_output_has_no_callsigns_or_message_text(self):
        with tempfile.TemporaryDirectory() as d:
            words = os.path.join(d, "words")
            os.makedirs(words)
            for name in ("core.txt", "ham.txt"):
                shutil.copy(os.path.join(aprs.WORDS, name), os.path.join(words, name))
            log = os.path.join(d, "msgs.log")
            with open(log, "w", encoding="latin1") as f:
                f.write("1\t" + packet("N1CALL", "APRS", "hello there friend") + "\n")
                f.write("2\t" + packet("N1CALL", "NWS", "hello there friend") + "\n")
                f.write("3\t" + packet("N1CALL-1", "N1CALL", "hello there friend") + "\n")
                f.write("4\t" + packet("N1CALL", "APRS", "ack") + "\n")
                f.write("5\t" + packet("N1CALL", "APRS", "12345") + "\n")
            saved = aprs.WORDS
            aprs.WORDS = words
            try:
                aprs.count([log], None, 0)
                with open(os.path.join(words, "aprs_counts.txt"), encoding="utf-8") as f:
                    out = f.read()
            finally:
                aprs.WORDS = saved
        self.assertIn("hello", out)
        self.assertNotIn("N1CALL", out)
        self.assertNotIn("hello there friend", out)


if __name__ == "__main__":
    unittest.main()
