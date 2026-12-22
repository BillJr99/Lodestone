"""release.sh publish must fail closed on an unsigned dist.

The dist carries an unsigned APK and COMPANION-BUILD.txt saying signed=no,
and the signing secret variables are unset. Publish must exit non-zero,
must not call gh, and must not create the release tag.

Run from the repository root:
python3 -m unittest tools/lodestone/tests/test_release_unsigned_failclosed.py
"""
import hashlib
import os
import shutil
import subprocess
import tempfile
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
VERSION = "9.9.9"


def git(repo, *args):
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=True)


class ReleaseUnsignedFailClosedTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = os.path.join(self.tmp.name, "repo")
        checks = os.path.join(self.repo, "tools", "lodestone", "checks")
        os.makedirs(checks)
        for src, dst in (("tools/lodestone/release.sh", os.path.join(self.repo, "tools/lodestone/release.sh")),
                         ("tools/lodestone/checks/check.py", os.path.join(checks, "check.py"))):
            shutil.copy(os.path.join(REPO, src), dst)
        with open(os.path.join(self.repo, "LODESTONE_VERSION"), "w") as f:
            f.write(VERSION + "\n")
        git(self.repo, "init", "-q", "-b", "main")
        git(self.repo, "config", "user.name", "Test")
        git(self.repo, "config", "user.email", "test@example.invalid")
        dist = os.path.join(self.repo, "dist", f"lodestone-{VERSION}")
        os.makedirs(dist)
        files = {
            f"lodestone-{VERSION}-rx.ffw": b"fake rx firmware",
            f"lodestone-{VERSION}-tx.ffw": b"fake tx firmware",
            "BUILD-INFO.txt": b"fake build info\n",
            f"LodestoneCompanion-{VERSION}-unsigned.apk": b"fake unsigned apk",
            "COMPANION-BUILD.txt": b"versionName=9.9.9\nsigned=no\n",
        }
        for name, data in files.items():
            with open(os.path.join(dist, name), "wb") as f:
                f.write(data)
        with open(os.path.join(dist, "SHA256SUMS"), "w") as f:
            for name in sorted(files):
                f.write(f"{hashlib.sha256(files[name]).hexdigest()}  {name}\n")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "fake repo")
        origin = os.path.join(self.tmp.name, "origin.git")
        subprocess.run(["git", "init", "-q", "--bare", origin], check=True)
        git(self.repo, "remote", "add", "origin", origin)
        self.bin = os.path.join(self.tmp.name, "bin")
        os.makedirs(self.bin)
        self.gh_log = os.path.join(self.tmp.name, "gh.log")
        with open(os.path.join(self.bin, "gh"), "w") as f:
            f.write('#!/bin/sh\nprintf "%s\\n" "$*" >> "$GH_LOG"\n')
        os.chmod(os.path.join(self.bin, "gh"), 0o755)
        self.env = dict(os.environ)
        self.env["PATH"] = self.bin + os.pathsep + self.env["PATH"]
        self.env["GH_LOG"] = self.gh_log
        self.env.pop("LODESTONE_KEYSTORE_B64", None)
        self.env.pop("LODESTONE_SIGNING_PROPERTIES", None)

    def tearDown(self):
        self.tmp.cleanup()

    def test_publish_refuses_unsigned_dist_without_signing_secrets(self):
        result = subprocess.run(
            ["bash", "tools/lodestone/release.sh", "publish", f"dist/lodestone-{VERSION}"],
            cwd=self.repo, env=self.env, capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("unsigned", (result.stdout + result.stderr).lower())
        self.assertFalse(os.path.exists(self.gh_log), "gh must not be called for an unsigned dist")
        tag = subprocess.run(["git", "-C", self.repo, "rev-parse", "-q", "--verify", f"refs/tags/v{VERSION}"],
                             capture_output=True, text=True)
        self.assertNotEqual(0, tag.returncode, "no release tag may be created for an unsigned dist")


if __name__ == "__main__":
    unittest.main()
