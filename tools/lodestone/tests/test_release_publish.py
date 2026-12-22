"""release.sh publish: stages the version's .ffw files into release/, commits, tags, and calls gh.

Runs in a throwaway git repository with a stub `gh` on PATH and a local bare origin: no network, no real
GitHub, no push to the real remote. Run from the repository root:
python3 -m unittest tools/lodestone/tests/test_release_publish.py
"""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
VERSION = "9.9.9"
RX = f"lodestone-{VERSION}-rx.ffw"
TX = f"lodestone-{VERSION}-tx.ffw"
APK = f"LodestoneCompanion-{VERSION}.apk"
PIN = "ab" * 32
CODE = "7"


def git(repo, *args, check=True):
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=check)


class PreviousCodeTest(unittest.TestCase):
    def test_tag_needs_an_explicit_previous_code(self):
        workflow = (Path(REPO) / ".github/workflows/lodestone-release.yml").read_text()
        script = workflow.split("id: prevcode", 1)[1].split("run: |\n", 1)[1].split("\n      - ", 1)[0]
        for value in ("", "bad", "-1", "01", "2\ncode=0", "0", "4"):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                (root / "companion").mkdir()
                (root / "companion/VERSION-CODE").write_text("7\n")
                output = root / "output"
                output.touch()
                result = subprocess.run(["bash", "-e", "-c", script], cwd=root, capture_output=True,
                                        env={"GITHUB_REF": "refs/tags/v9.9.9", "GITHUB_OUTPUT": str(output),
                                             "PREVIOUS_COMPANION_CODE": value})
                if value in ("0", "4"):
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(output.read_text(), f"code={value}\n")
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(output.read_text(), "")


class ReleasePublishTest(unittest.TestCase):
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
        os.makedirs(os.path.join(self.repo, "companion"))
        for name, text in (("SIGNING-CERT-SHA256", PIN + "\n"), ("VERSION-CODE", CODE + "\n")):
            with open(os.path.join(self.repo, "companion", name), "w") as f:
                f.write(text)
        git(self.repo, "init", "-q", "-b", "main")
        git(self.repo, "config", "user.name", "Test")
        git(self.repo, "config", "user.email", "test@example.invalid")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "fake repo")
        origin = os.path.join(self.tmp.name, "origin.git")
        subprocess.run(["git", "init", "-q", "--bare", origin], check=True)
        git(self.repo, "remote", "add", "origin", origin)
        # Stub gh: record its arguments, succeed.
        self.bin = os.path.join(self.tmp.name, "bin")
        os.makedirs(self.bin)
        self.gh_log = os.path.join(self.tmp.name, "gh.log")
        with open(os.path.join(self.bin, "gh"), "w") as f:
            f.write('#!/bin/sh\nprintf "%s\\n" "$*" >> "$GH_LOG"\n')
        os.chmod(os.path.join(self.bin, "gh"), 0o755)
        self.env = dict(os.environ)
        self.env["PATH"] = self.bin + os.pathsep + self.env["PATH"]
        self.env["GH_LOG"] = self.gh_log
        # Fake SDK tools: the real check.py runs them, so release.sh's strict preflight is exercised end to end.
        self.sdk = os.path.join(self.tmp.name, "sdk")
        tools = os.path.join(self.sdk, "build-tools", "34.0.0")
        os.makedirs(tools)
        for tool, canned in (("apksigner", "certs.txt"), ("aapt", "badging.txt")):
            path = os.path.join(tools, tool)
            with open(path, "w") as f:
                f.write(f'#!/bin/sh\ncat "$(dirname "$0")/{canned}"\n')
            os.chmod(path, 0o755)
        self.set_apk_facts()
        self.env["ANDROID_HOME"] = self.sdk
        self.env["LODESTONE_PREVIOUS_COMPANION_CODE"] = "0"

    def set_apk_facts(self, digest=PIN, package="dev.lodestone.companion", code=CODE, name=VERSION):
        tools = os.path.join(self.sdk, "build-tools", "34.0.0")
        with open(os.path.join(tools, "certs.txt"), "w") as f:
            f.write(f"Signer #1 certificate SHA-256 digest: {digest}\n")
        with open(os.path.join(tools, "badging.txt"), "w") as f:
            f.write(f"package: name='{package}' versionCode='{code}' versionName='{name}'\n")

    def tearDown(self):
        self.tmp.cleanup()

    def make_dist(self, extra=None, apk=APK, metadata=None):
        dist = os.path.join(self.repo, "dist", f"lodestone-{VERSION}")
        os.makedirs(dist)
        files = {RX: b"fake rx firmware", TX: b"fake tx firmware", "BUILD-INFO.txt": b"fake build info\n"}
        if apk:
            files[apk] = b"fake signed apk"
            files["COMPANION-BUILD.txt"] = (metadata or f"versionName={VERSION}\nversionCode={CODE}\nsigned=yes\n").encode()
        if extra:
            files.update(extra)
        for name, data in files.items():
            with open(os.path.join(dist, name), "wb") as f:
                f.write(data)
        with open(os.path.join(dist, "SHA256SUMS"), "w") as f:
            for name in sorted(files):
                f.write(f"{hashlib.sha256(files[name]).hexdigest()}  {name}\n")
        return dist

    def publish(self, *extra):
        return subprocess.run(["bash", "tools/lodestone/release.sh", "publish", f"dist/lodestone-{VERSION}", *extra],
                              cwd=self.repo, env=self.env, capture_output=True, text=True)

    def gh_args(self):
        return open(self.gh_log).read() if os.path.exists(self.gh_log) else ""

    def commit_release_file(self, name, data):
        path = os.path.join(self.repo, "release", name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data)
        git(self.repo, "add", path)
        git(self.repo, "commit", "-q", "-m", f"release {name}")

    def tag_exists(self):
        return git(self.repo, "rev-parse", "-q", "--verify", f"refs/tags/v{VERSION}", check=False).returncode == 0

    def test_publish_stages_ffw_and_checksums_commits_tags_and_marks_prerelease(self):
        dist = self.make_dist()
        r = self.publish()
        self.assertEqual(r.returncode, 0, r.stderr)
        for name in (RX, TX):
            staged = open(os.path.join(self.repo, "release", name), "rb").read()
            self.assertEqual(staged, open(os.path.join(dist, name), "rb").read())
        sums = open(os.path.join(self.repo, "release", f"SHA256SUMS-{VERSION}")).read()
        self.assertEqual(len(sums.splitlines()), 2)
        for name in (RX, TX):
            self.assertIn(name, sums)
        self.assertNotIn("BUILD-INFO", sums)
        tracked = git(self.repo, "ls-files", "release").stdout.split()
        self.assertEqual(sorted(tracked), sorted([f"release/{RX}", f"release/{TX}", f"release/SHA256SUMS-{VERSION}"]))
        self.assertTrue(self.tag_exists())
        self.assertIn(f"release/{RX}", git(self.repo, "show", "--name-only", "--format=", f"v{VERSION}").stdout)
        pushed = subprocess.run(["git", "-C", self.repo, "ls-remote", "origin", f"v{VERSION}"],
                                capture_output=True, text=True)
        self.assertIn(f"v{VERSION}", pushed.stdout)
        args = self.gh_args()
        self.assertIn("--prerelease", args)
        self.assertIn(RX, args)
        self.assertIn(TX, args)

    def test_final_drops_the_prerelease_flag(self):
        self.make_dist()
        r = self.publish("--final")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertNotIn("--prerelease", self.gh_args())

    def test_refuses_a_release_file_with_different_bytes(self):
        self.make_dist()
        self.commit_release_file(RX, b"different bytes")
        r = self.publish()
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("different bytes", r.stderr)
        self.assertFalse(self.tag_exists())
        self.assertEqual(self.gh_args(), "")

    def test_refuses_a_foreign_ffw_name(self):
        self.make_dist(extra={"stock.ffw": b"stock firmware"})
        r = self.publish()
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("stock.ffw", r.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.repo, "release", "stock.ffw")))
        self.assertFalse(self.tag_exists())
        self.assertEqual(self.gh_args(), "")

    def test_from_tag_reaches_gh_and_creates_no_second_tag(self):
        self.make_dist()
        git(self.repo, "tag", "-a", f"v{VERSION}", "-m", "Lodestone 9.9.9")
        before_count = git(self.repo, "rev-list", "--count", "HEAD").stdout.strip()
        before_tag = git(self.repo, "rev-list", "-n", "1", f"v{VERSION}").stdout.strip()
        r = self.publish("--from-tag")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("release create", self.gh_args())
        self.assertIn(f"v{VERSION}", self.gh_args())
        self.assertEqual(git(self.repo, "rev-list", "--count", "HEAD").stdout.strip(), before_count)
        self.assertEqual(git(self.repo, "rev-list", "-n", "1", f"v{VERSION}").stdout.strip(), before_tag)
        self.assertFalse(os.path.exists(os.path.join(self.repo, "release", RX)))

    def test_from_tag_unsigned_dist_still_refuses_and_never_calls_gh(self):
        self.make_dist(extra={f"LodestoneCompanion-{VERSION}-unsigned.apk": b"unsigned apk",
                              "COMPANION-BUILD.txt": b"signed=no\n"})
        git(self.repo, "tag", "-a", f"v{VERSION}", "-m", "Lodestone 9.9.9")
        r = self.publish("--from-tag")
        self.assertNotEqual(0, r.returncode)
        self.assertIn("unsigned", r.stderr.lower())
        self.assertEqual(self.gh_args(), "")

    def test_existing_tag_without_from_tag_still_refused(self):
        self.make_dist()
        git(self.repo, "tag", "-a", f"v{VERSION}", "-m", "Lodestone 9.9.9")
        r = self.publish()
        self.assertEqual(3, r.returncode, r.stderr)
        self.assertEqual(self.gh_args(), "")

    def test_require_signed_without_key_fails_closed(self):
        # Copy release-build.sh into the fake repo and run it with no signing key anywhere.
        shutil.copy(os.path.join(REPO, "tools/lodestone/release-build.sh"),
                    os.path.join(self.repo, "tools/lodestone/release-build.sh"))
        empty = os.path.join(self.tmp.name, "no-key")
        os.makedirs(empty)
        env = dict(self.env)
        env["LODESTONE_REQUIRE_SIGNED"] = "1"
        env["LODESTONE_SIGNING_DIR"] = empty
        env["LODESTONE_SIGNING_MOUNT"] = empty
        r = subprocess.run(["bash", "tools/lodestone/release-build.sh", "--skip-tests"],
                           cwd=self.repo, env=env, capture_output=True, text=True)
        self.assertEqual(2, r.returncode, r.stdout + r.stderr)
        self.assertIn("LODESTONE_REQUIRE_SIGNED", r.stderr)

    def test_identical_release_files_are_kept_without_a_new_commit(self):
        dist = self.make_dist()
        for name in (RX, TX):
            self.commit_release_file(name, open(os.path.join(dist, name), "rb").read())
        sums = "".join(f"{hashlib.sha256(open(os.path.join(dist, name), 'rb').read()).hexdigest()}  {name}\n"
                       for name in (RX, TX))
        self.commit_release_file(f"SHA256SUMS-{VERSION}", sums.encode())
        before = git(self.repo, "rev-list", "--count", "HEAD").stdout.strip()
        r = self.publish()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(git(self.repo, "rev-list", "--count", "HEAD").stdout.strip(), before)

    def assert_rejected_before_publication(self, r, message):
        self.assertNotEqual(r.returncode, 0)
        self.assertIn(message, r.stdout + r.stderr)
        self.assertFalse(self.tag_exists())
        self.assertEqual(self.gh_args(), "")
        self.assertFalse(os.path.exists(os.path.join(self.repo, "release")))
        self.assertEqual(git(self.repo, "rev-list", "--count", "HEAD").stdout.strip(), "1")
        remote = subprocess.run(["git", "-C", self.repo, "ls-remote", "origin"], capture_output=True, text=True)
        self.assertEqual(remote.stdout, "")

    def test_strict_preflight_publishes_a_verified_signed_apk(self):
        self.make_dist()
        r = self.publish()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn(APK, self.gh_args())
        self.assertIn("COMPANION-BUILD.txt", self.gh_args())

    def test_strict_preflight_rejects_a_wrong_signer(self):
        self.make_dist()
        self.set_apk_facts(digest="cd" * 32)
        self.assert_rejected_before_publication(self.publish(), "does not match companion/SIGNING-CERT-SHA256")

    def test_strict_preflight_rejects_a_wrong_apk_version_code(self):
        self.make_dist()
        self.set_apk_facts(code="8")
        self.assert_rejected_before_publication(self.publish(), "does not match companion/VERSION-CODE")

    def test_strict_preflight_rejects_a_non_increasing_version_code(self):
        self.make_dist()
        self.env["LODESTONE_PREVIOUS_COMPANION_CODE"] = CODE
        self.assert_rejected_before_publication(self.publish(), "versionCode did not increase")

    def test_strict_preflight_requires_the_previous_version_code(self):
        self.make_dist()
        del self.env["LODESTONE_PREVIOUS_COMPANION_CODE"]
        self.assert_rejected_before_publication(self.publish(), "LODESTONE_PREVIOUS_COMPANION_CODE is not set")

    def test_strict_preflight_rejects_an_unsigned_apk(self):
        self.make_dist(apk=f"LodestoneCompanion-{VERSION}-unsigned.apk")
        self.assert_rejected_before_publication(self.publish(), "is an unsigned APK")

    def test_strict_preflight_rejects_a_missing_apk(self):
        self.make_dist(apk=None)
        self.assert_rejected_before_publication(self.publish(), f"expected exactly one signed companion APK named {APK}")

    def test_strict_preflight_rejects_unsigned_build_metadata(self):
        self.make_dist(metadata=f"versionName={VERSION}\nversionCode={CODE}\nsigned=no\n")
        self.assert_rejected_before_publication(self.publish(), "says signed=no")

    def test_strict_preflight_fails_closed_without_sdk_tools(self):
        self.make_dist()
        self.env["ANDROID_HOME"] = os.path.join(self.tmp.name, "no-sdk")
        self.assert_rejected_before_publication(self.publish(), "missing or not executable")


if __name__ == "__main__":
    unittest.main()
