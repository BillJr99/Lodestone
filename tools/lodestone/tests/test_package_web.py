#!/usr/bin/env python3
"""release-build.sh's web bundle: tools/lodestone/package-web.sh.

The script zips the browser simulator and its wasm under one folder so the
release carries the web app next to the APK and the firmware.  The test passes a
few bytes as the wasm so it never runs cargo.
"""

import os
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE.parent / "package-web.sh"
RELEASE = HERE.parent / "release.sh"
BUILD = HERE.parent / "release-build.sh"


def run(*args, cwd=None):
    return subprocess.run(
        ["bash", str(SCRIPT), *args],
        cwd=cwd,
        text=True,
        capture_output=True,
    )


class PackageWebTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.out = root / "out"
        self.out.mkdir()
        self.stage = root / "stage"
        self.stage.mkdir()
        (self.stage / "sim-web").mkdir()
        (self.stage / "target/wasm32-unknown-unknown/wasm").mkdir(parents=True)
        self.index = self.stage / "sim-web/index.html"
        self.index.write_text("<!doctype html>ferrite sim web\n")
        self.wasm = self.stage / "target/wasm32-unknown-unknown/wasm/ferrite_sim_web.wasm"
        self.wasm.write_bytes(b"\0asm web simulator fixture\n")
        (self.stage / "LICENSE.md").write_text("license text\n")
        (self.stage / "THIRD-PARTY-LICENSES.md").write_text("third party licenses\n")

    def tearDown(self):
        self.tmp.cleanup()

    def names(self, path, root=None):
        """Entries under lodestone-web-9.9.9/ as {name: bytes}."""
        with zipfile.ZipFile(path) as zf:
            prefix = "lodestone-web-9.9.9/"
            out = {}
            for name in zf.namelist():
                if not name.startswith(prefix):
                    continue
                relative = name[len(prefix):]
                if relative:
                    out[relative] = zf.read(name)
            return out

    def test_explicit_wasm_reused(self):
        target = self.stage / "explicit.wasm"
        target.write_bytes(b"\0asm explicit\n")
        result = run("9.9.9", str(self.out), str(target), cwd=self.stage)
        self.assertEqual(result.returncode, 0, result.stderr)
        entries = self.names(self.out / "lodestone-web-9.9.9.zip")
        self.assertEqual(
            set(entries),
            {"index.html", "ferrite_sim_web.wasm", "LICENSE.md", "THIRD-PARTY-LICENSES.md", "README.txt"},
        )
        self.assertEqual(entries["ferrite_sim_web.wasm"], b"\0asm explicit\n")
        self.assertEqual(entries["index.html"], self.index.read_bytes())

    def test_zips_the_built_web_app(self):
        stub = self.stage / "bin"
        stub.mkdir()
        cargo = stub / "cargo"
        cargo.write_text(
            "#!/bin/sh\n"
            'echo simweb >> "$STAGE"/cargo-calls\n'
            'cp "$STAGE/built.wasm" "$STAGE/target/wasm32-unknown-unknown/wasm/ferrite_sim_web.wasm"\n'
        )
        cargo.chmod(0o755)
        (self.stage / "built.wasm").write_bytes(self.wasm.read_bytes())
        env = dict(os.environ, STAGE=str(self.stage), PATH=f"{stub}:{os.environ['PATH']}")
        result = subprocess.run(
            ["bash", str(SCRIPT), "9.9.9", str(self.out)],
            cwd=self.stage, text=True, capture_output=True, env=env,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("simweb", (self.stage / "cargo-calls").read_text())
        entries = self.names(self.out / "lodestone-web-9.9.9.zip")
        self.assertEqual(
            set(entries),
            {"index.html", "ferrite_sim_web.wasm", "LICENSE.md", "THIRD-PARTY-LICENSES.md", "README.txt"},
        )
        self.assertEqual(entries["ferrite_sim_web.wasm"], self.wasm.read_bytes())
        self.assertEqual(entries["index.html"], self.index.read_bytes())
        self.assertEqual(entries["LICENSE.md"], (self.stage / "LICENSE.md").read_bytes())
        self.assertEqual(
            entries["THIRD-PARTY-LICENSES.md"], (self.stage / "THIRD-PARTY-LICENSES.md").read_bytes()
        )
        self.assertIn("http.server", entries["README.txt"].decode())

    def test_missing_wasm_fails(self):
        result = run("9.9.9", str(self.out), str(self.stage / "absent.wasm"), cwd=self.stage)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing", (result.stderr + result.stdout).lower())

    def test_missing_wasm_is_not_silent(self):
        run("9.9.9", str(self.out), str(self.stage / "absent.wasm"), cwd=self.stage)
        self.assertFalse((self.out / "lodestone-web-9.9.9.zip").exists())


    def test_without_a_third_argument_it_builds_with_cargo_simweb(self):
        """The built path always runs cargo simweb, so a stale wasm cannot be zipped."""
        stub = self.stage / "bin"
        stub.mkdir()
        cargo = stub / "cargo"
        cargo.write_text(
            "#!/bin/sh\n"
            'echo simweb >> "$STAGE"/cargo-calls\n'
            'cp "$STAGE/stub.wasm" "$STAGE/target/wasm32-unknown-unknown/wasm/ferrite_sim_web.wasm"\n'
        )
        cargo.chmod(0o755)
        (self.stage / "stub.wasm").write_bytes(b"\0asm from cargo\n")
        # A stale wasm is already in place: the built path must still run cargo so the
        # release never carries an old build.
        self.wasm.write_bytes(b"\0asm stale\n")
        env = dict(os.environ, STAGE=str(self.stage), PATH=f"{stub}:{os.environ['PATH']}")
        result = subprocess.run(
            ["bash", str(SCRIPT), "9.9.9", str(self.out)],
            cwd=self.stage, text=True, capture_output=True, env=env,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("simweb", (self.stage / "cargo-calls").read_text())
        entries = self.names(self.out / "lodestone-web-9.9.9.zip")
        self.assertEqual(entries["ferrite_sim_web.wasm"], b"\0asm from cargo\n")

    def test_missing_index_html_fails(self):
        self.index.unlink()
        result = run("9.9.9", str(self.out), str(self.wasm), cwd=self.stage)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("sim-web/index.html", result.stderr)

    def test_missing_license_fails(self):
        (self.stage / "LICENSE.md").unlink()
        result = run("9.9.9", str(self.out), str(self.wasm), cwd=self.stage)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("LICENSE.md", result.stderr)

    def test_missing_third_party_licenses_fails(self):
        (self.stage / "THIRD-PARTY-LICENSES.md").unlink()
        result = run("9.9.9", str(self.out), str(self.wasm), cwd=self.stage)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("THIRD-PARTY-LICENSES.md", result.stderr)

    def test_release_build_calls_package_web(self):
        text = BUILD.read_text()
        self.assertIn("package-web.sh", text)
        self.assertIn("lodestone-web-", text)

    def test_release_names_the_web_asset(self):
        text = RELEASE.read_text()
        self.assertIn('case "$f" in', text)
        self.assertIn('lodestone-web-"$v".zip)', text)


if __name__ == "__main__":
    unittest.main()
