"""tools/thirdparty.py pure helpers, offline: chosen(), licence_text(), render() with a patched crates().

    python3 -m unittest discover -s tools/tests -p 'test_thirdparty.py'

No cargo and no network: licence_text() runs against temporary crate folders and render() against a
patched crates() list, so the repository's own dependency set is never read.
"""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import thirdparty as tp  # noqa: E402


def pkg(name, version, license, manifest_path, authors=None):
    """One cargo package as licence_text()/render() read it."""
    return {"name": name, "version": version, "license": license,
            "manifest_path": manifest_path, "authors": authors or []}


class Chosen(unittest.TestCase):
    def test_mit_alone(self):
        self.assertEqual(tp.chosen("MIT"), "MIT")

    def test_mit_picked_when_offered_with_apache(self):
        self.assertEqual(tp.chosen("MIT OR Apache-2.0"), "MIT")
        self.assertEqual(tp.chosen("MIT/Apache-2.0"), "MIT")
        self.assertEqual(tp.chosen("(MIT OR Apache-2.0)"), "MIT")

    def test_an_and_expression_is_left_as_written(self):
        self.assertEqual(tp.chosen("MIT AND Apache-2.0"), "MIT AND Apache-2.0")

    def test_a_non_mit_expression_is_left_as_written(self):
        self.assertEqual(tp.chosen("Apache-2.0"), "Apache-2.0")
        self.assertEqual(tp.chosen("PolyForm-Noncommercial-1.0.0"), "PolyForm-Noncommercial-1.0.0")


class LicenceText(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = self.tmp.name
        self.manifest = os.path.join(self.dir, "Cargo.toml")

    def write(self, name, text):
        path = os.path.join(self.dir, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        return path

    def test_an_mit_crate_quotes_its_own_mit_file(self):
        self.write("LICENSE-MIT", "MIT FILE TEXT")
        text = tp.licence_text(pkg("tiny", "1.0.0", "MIT", self.manifest), "MIT")
        self.assertEqual(text, "MIT FILE TEXT")

    def test_an_mit_crate_quotes_a_plain_licence_file(self):
        self.write("LICENSE", "PLAIN LICENCE TEXT")
        text = tp.licence_text(pkg("tiny", "1.0.0", "MIT", self.manifest), "MIT")
        self.assertEqual(text, "PLAIN LICENCE TEXT")

    def test_an_mit_crate_without_a_file_gets_the_standard_text_with_its_authors(self):
        text = tp.licence_text(pkg("tiny", "1.0.0", "MIT", self.manifest, authors=["Alice", "Bob"]), "MIT")
        self.assertTrue(text.startswith("MIT License\n\nCopyright (c) Alice, Bob\n\n"))
        self.assertIn(tp.MIT_TEXT, text)

    def test_an_mit_crate_without_a_file_or_authors_names_the_crate(self):
        text = tp.licence_text(pkg("tiny", "1.0.0", "MIT", self.manifest), "MIT")
        self.assertIn("Copyright (c) the tiny authors", text)

    def test_a_non_mit_crate_quotes_its_own_apache_file(self):
        self.write("LICENSE-APACHE", "APACHE TEXT")
        text = tp.licence_text(pkg("tiny", "1.0.0", "Apache-2.0", self.manifest), "Apache-2.0")
        self.assertEqual(text, "APACHE TEXT")

    def test_a_non_mit_crate_quotes_a_plain_licence_file(self):
        self.write("LICENSE", "BSD TEXT")
        text = tp.licence_text(pkg("tiny", "1.0.0", "BSD-3-Clause", self.manifest), "BSD-3-Clause")
        self.assertEqual(text, "BSD TEXT")

    def test_a_non_mit_crate_without_a_file_is_refused(self):
        with self.assertRaises(SystemExit):
            tp.licence_text(pkg("tiny", "1.0.0", "Apache-2.0", self.manifest), "Apache-2.0")


class Render(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = self.tmp.name
        self.manifest = os.path.join(self.dir, "Cargo.toml")
        with open(os.path.join(self.dir, "LICENSE-MIT"), "w", encoding="utf-8") as f:
            f.write("TINY MIT TEXT")

    def test_render_lists_the_crate_and_quotes_its_licence(self):
        p = pkg("tiny", "1.0.0", "MIT", self.manifest)
        with mock.patch.object(tp, "crates", lambda: [p]):
            out = tp.render()
        self.assertIn("| tiny | 1.0.0 | MIT | MIT |", out)
        self.assertIn("### tiny 1.0.0", out)
        self.assertIn("TINY MIT TEXT", out)

    def test_render_takes_a_dual_licence_crate_under_mit(self):
        p = pkg("both", "2.0.0", "MIT OR Apache-2.0", self.manifest)
        with mock.patch.object(tp, "crates", lambda: [p]):
            out = tp.render()
        self.assertIn("| both | 2.0.0 | MIT OR Apache-2.0 | MIT |", out)

    def test_render_always_lists_the_standard_library_and_the_fonts(self):
        with mock.patch.object(tp, "crates", lambda: []):
            out = tp.render()
        self.assertIn("| Rust standard library (core, compiler_builtins) | the toolchain's | MIT OR Apache-2.0 | MIT |", out)
        self.assertIn("JetBrains Mono", out)
        self.assertIn("## Licence texts", out)

    def test_render_carries_the_companion_app_section(self):
        with mock.patch.object(tp, "crates", lambda: []):
            out = tp.render()
        self.assertIn(tp.COMPANION_APP_SECTION.strip(), out)

    def test_the_committed_file_carries_the_same_companion_app_section(self):
        with open(os.path.join(tp.ROOT, "THIRD-PARTY-LICENSES.md"), encoding="utf-8") as f:
            committed = f.read()
        self.assertIn(tp.COMPANION_APP_SECTION.strip(), committed)


if __name__ == "__main__":
    unittest.main()
