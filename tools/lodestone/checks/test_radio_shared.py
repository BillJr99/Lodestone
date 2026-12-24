import shutil
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

import radio_shared

# Run from the repository root with this directory on the path, or from here:
#   python3 -I -m unittest discover -s tools/lodestone/checks
#   (cd tools/lodestone/checks && python3 -I test_radio_shared.py)


def real_root():
    return Path(radio_shared.__file__).resolve().parent.parent.parent.parent


class RadioSharedTest(unittest.TestCase):
    def test_pinned_copy_matches(self):
        self.assertEqual(radio_shared.verify(), [])

    def test_one_changed_byte_fails(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copytree(real_root() / "third_party" / "radio-shared",
                             root / "third_party" / "radio-shared")
            target = root / "third_party" / "radio-shared" / "channels" / "channels.mjs"
            data = bytearray(target.read_bytes())
            data[0] ^= 1
            target.write_bytes(bytes(data))
            problems = radio_shared.verify(root)
            self.assertEqual(len(problems), 1)
            self.assertIn("channels/channels.mjs changed", problems[0])

    def test_missing_file_fails(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copytree(real_root() / "third_party" / "radio-shared",
                             root / "third_party" / "radio-shared")
            (root / "third_party" / "radio-shared" / "channels" / "FORMAT.md").unlink()
            problems = radio_shared.verify(root)
            self.assertEqual(len(problems), 1)
            self.assertIn("missing", problems[0])

    def test_extra_file_fails(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copytree(real_root() / "third_party" / "radio-shared",
                             root / "third_party" / "radio-shared")
            (root / "third_party" / "radio-shared" / "extra.txt").write_text("x")
            problems = radio_shared.verify(root)
            self.assertEqual(len(problems), 1)
            self.assertIn("not in SHA256SUMS", problems[0])


if __name__ == "__main__":
    unittest.main()
