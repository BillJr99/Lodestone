"""tools/ssbpatch.py on a synthetic file of fake 0x15/0x16 records, and flash-with-stock-patch.sh's dry run.
Never a real stock file; never a radio (the script runs without --yes, so tools/flash.py only does --dry-run).

    python3 -m unittest discover -s tools/lodestone/tests"""
import hashlib
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import synthetic  # noqa: E402

sys.path.insert(0, synthetic.TOOLS)
import btf  # noqa: E402
import ssbpatch  # noqa: E402

SCRIPT = os.path.join(os.path.dirname(HERE), "flash-with-stock-patch.sh")


class SsbExtraction(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-ssb-test-")

    def test_finds_the_fake_records_in_a_keyed_btf(self):
        p = os.path.join(self.tmp, "STOCK.BTF")
        rec = synthetic.stock_btf(p)
        patch = ssbpatch.extract(p)
        self.assertEqual(patch, rec)
        self.assertEqual(len(patch) // ssbpatch.REC, 600)
        self.assertNotEqual(hashlib.sha256(patch).hexdigest(), ssbpatch.KNOWN_SHA256)

    def test_a_short_run_is_not_a_patch(self):
        p = os.path.join(self.tmp, "SHORT.BTF")
        synthetic.stock_btf(p, records=100)
        self.assertIsNone(ssbpatch.extract(p))

    def test_bundle_header(self):
        rec = synthetic.fake_ssb_records()
        img, at = ssbpatch.bundle(synthetic.image(), rec)
        self.assertEqual(at % 1024, 0)
        self.assertEqual(img[at:at + 8], b"FERRSSB1")
        self.assertEqual(img[at + 64:], rec)


class DryRunScript(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-flash-test-")
        self.image = os.path.join(self.tmp, "lodestone-test.btf")
        with open(self.image, "wb") as f:
            f.write(btf.pack(synthetic.image()))
        self.stock = os.path.join(self.tmp, "STOCK.BTF")
        synthetic.stock_btf(self.stock)
        self.dir = synthetic.backup_folder(os.path.join(self.tmp, "backup"), self.stock)

    def run_script(self, *args):
        return subprocess.run(["bash", SCRIPT, *args], capture_output=True, text=True, timeout=120)

    def test_dry_run_by_default(self):
        r = self.run_script(self.image, self.dir, self.stock)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        out = r.stdout
        self.assertIn("matches the manifest", out)
        self.assertIn("600 records", out)
        self.assertIn("NOT the known patch", out)
        for opt in ("--backup", "--ssb-from", "--dev-unsigned"):
            self.assertIn(opt, out)
        self.assertIn("SSB patch from", out)                  # flash.py --dry-run bundled it
        self.assertIn("nothing was flashed", out)
        self.assertNotIn("== 5. flashing", out)

    def test_refuses_a_backup_that_does_not_match_its_manifest(self):
        with open(os.path.join(self.dir, "marker.bin"), "wb") as f:
            f.write(b"BJ90" + b"\xFF" * 12)
        r = self.run_script(self.image, self.dir, self.stock)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("DOES NOT MATCH", r.stdout)

    def test_refuses_without_a_patch(self):
        short = os.path.join(self.tmp, "SHORT.BTF")
        synthetic.stock_btf(short, records=100)
        no_patch = synthetic.backup_folder(os.path.join(self.tmp, "no-patch"), short)
        r = self.run_script(self.image, no_patch, short)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("no SSB patch found", r.stderr)

    def test_refuses_an_incomplete_backup(self):
        os.rename(os.path.join(self.dir, "icons.bin"), os.path.join(self.tmp, "icons.moved"))
        r = self.run_script(self.image, self.dir, self.stock)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("no icons.bin", r.stderr)


if __name__ == "__main__":
    unittest.main()
