"""package-install-tools.sh: the archive unpacks, holds what the install needs, and lodestone-install.py --help runs from it.

Fake release files stand in for the images (no firmware build is needed). Run: python3 -m unittest tools/lodestone/tests/test_package.py
"""
import hashlib
import os
import subprocess
import sys
import tarfile
import tempfile
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
VERSION = "9.9.9"


class PackageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.out = os.path.join(cls.tmp.name, "dist", f"lodestone-{VERSION}")
        os.makedirs(cls.out)
        for name in (f"lodestone-{VERSION}-rx.ffw", f"lodestone-{VERSION}-rx.btf", f"LodestoneCompanion-{VERSION}.apk"):
            with open(os.path.join(cls.out, name), "wb") as f:
                f.write(b"fake " + name.encode())
        r = subprocess.run(["bash", os.path.join(REPO, "tools/lodestone/package-install-tools.sh"), VERSION, cls.out],
                           cwd=REPO, capture_output=True, text=True)
        cls.run_result = r
        cls.tar = os.path.join(cls.out, f"lodestone-install-tools-{VERSION}.tar.gz")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_script_succeeds_and_makes_the_archive(self):
        self.assertEqual(self.run_result.returncode, 0, self.run_result.stderr)
        self.assertTrue(os.path.getsize(self.tar) > 1000)

    def test_archive_holds_the_install_tools_and_the_host_tools_they_call(self):
        with tarfile.open(self.tar) as t:
            names = set(t.getnames())
        root = f"lodestone-install-tools-{VERSION}/"
        for need in ("INSTALL.md", "LICENSE.md", "TRADEMARKS.md", "tools/lodestone/lodestone-install.py", "tools/lodestone/walkthrough.py", "tools/lodestone/backup.py", "tools/lodestone/memexport.py", "tools/loadch.py",
                     "tools/lodestone/flash-with-stock-patch.sh", "tools/flash.py", "tools/btf.py", "tools/ffw.py", "tools/ssbpatch.py",
                     "tools/requirements.txt", "tools/lodestone/checks/limits.toml", "minisign.pub"):
            self.assertIn(root + need, names, need)
        # nothing secret or heavy rides along
        self.assertFalse([n for n in names if n.endswith((".jks", ".keystore", ".bin", ".btf", ".ffw", ".apk"))])

    def test_the_archive_is_repeatable(self):
        again = os.path.join(self.tmp.name, "again")
        os.makedirs(again)
        subprocess.run(["bash", os.path.join(REPO, "tools/lodestone/package-install-tools.sh"), VERSION, again], cwd=REPO, check=True, capture_output=True)
        h = lambda p: hashlib.sha256(open(p, "rb").read()).hexdigest()
        self.assertEqual(h(self.tar), h(os.path.join(again, os.path.basename(self.tar))))

    def test_help_runs_from_the_unpacked_archive_and_install_notes_name_local(self):
        dest = os.path.join(self.tmp.name, "unpacked")
        os.makedirs(dest)
        with tarfile.open(self.tar) as t:
            t.extractall(dest)
        root = os.path.join(dest, f"lodestone-install-tools-{VERSION}")
        r = subprocess.run([sys.executable, os.path.join(root, "tools/lodestone/lodestone-install.py"), "--help"], cwd=root, capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("--local", r.stdout)
        notes = open(os.path.join(root, "INSTALL.md")).read()
        self.assertIn("--local", notes); self.assertIn(f"LodestoneCompanion-{VERSION}.apk", notes)
        # the tools import only each other: a bare python can load them
        r = subprocess.run([sys.executable, "-c", "import sys; sys.path.insert(0, 'tools'); import btf, ffw"], cwd=root, capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)


if __name__ == "__main__":
    unittest.main()
