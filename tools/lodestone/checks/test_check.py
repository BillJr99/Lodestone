import hashlib
from pathlib import Path
import re
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zlib

import check

# Run from the repository root with this directory on the path, or from here:
#   python3 -I -m unittest discover -s tools/lodestone/checks
#   (cd tools/lodestone/checks && python3 -I test_check.py)


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def png(raw=b"\x00\x00"):
    header = struct.pack(">IIBBBBB", 1, 1, 8, 0, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")


class ChecksTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def put(self, name, data):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data.encode() if isinstance(data, str) else data)
        return path

    def test_key_names_are_rejected_without_opening_file(self):
        with patch.object(Path, "read_bytes", side_effect=AssertionError("opened suspected key")):
            self.assertEqual(check.hygiene(self.root, ["docs/keep.md", "sample.p12"]),
                             ["sample.p12: credential-like filename"])

    def test_content_patterns_and_documentation(self):
        self.put("code.txt", b"-----BEGIN " + b"PRIVATE KEY-----")
        self.put("docs/readme.md", "test-machine" + ".local\n/" + "home/reader\n" + chr(0x2014))
        self.assertEqual(check.hygiene(self.root, ["code.txt", "docs/readme.md"]), [
            "code.txt: credential pattern", "docs/readme.md: machine hostname",
            "docs/readme.md: literal home path", "docs/readme.md: em dash",
        ])

    def test_local_only_folders_are_ignored_and_fail_when_staged(self):
        repo = Path(check.__file__).resolve().parents[3]
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        self.put(".gitignore", (repo / ".gitignore").read_text(encoding="utf-8"))
        self.put("ok.txt", "")
        inside = ["local-scripts/get.sh", "local-signing/anything.txt"]
        for name in inside:
            self.put(name, "invented")
        git = ["git", "-C", str(self.root), "add"]
        subprocess.run(git + ["-A"], check=True)
        self.assertEqual(check.files(self.root)[0], [".gitignore", "ok.txt"])
        subprocess.run(git + ["-f", *inside], check=True)
        with patch.object(Path, "read_bytes", side_effect=AssertionError("opened a local-only file")):
            self.assertEqual(check.hygiene(self.root, check.files(self.root)[0]),
                             [f"{name}: local-only folder must not be tracked" for name in inside])

    def test_private_patterns_come_from_the_shared_git_folder(self):
        clone, linked = self.root / "clone", self.root / "linked"
        subprocess.run(["git", "init", "-q", str(clone)], check=True)
        self.assertEqual(check.private_patterns(clone)[0], [])
        self.assertIn("missing", check.private_patterns(clone)[1])
        subprocess.run(["git", "-C", str(clone), "-c", "user.name=t", "-c", "user.email=t@example.com",
                        "commit", "-q", "--allow-empty", "-m", "x"], check=True)
        subprocess.run(["git", "-C", str(clone), "worktree", "add", "-q", "--detach", str(linked)], check=True)
        self.put("clone/.git/info/leak-patterns.txt", "zebrabox\\d\n\n")
        self.put("linked/code.rs", "// built on Zebrabox7\n")
        self.put("linked/ok.md", "nothing here\n")
        private, note = check.private_patterns(linked)
        self.assertEqual(note, "1 private patterns used")
        self.assertEqual(check.hygiene(linked, ["code.rs", "ok.md"], private), ["code.rs: private pattern"])

    def test_invalid_private_pattern_is_not_printed(self):
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        self.put(".git/info/leak-patterns.txt", "zebrabox(\n")
        with self.assertRaises(ValueError) as caught:
            check.private_patterns(self.root)
        self.assertNotIn("zebrabox", str(caught.exception))

    def test_copied_tree_does_not_claim_git_index(self):
        self.put("target/output", "")
        self.put("src/readme.md", "")
        self.assertEqual(check.files(self.root), (["src/readme.md"], "copied source tree"))

    def test_unavailable_git_pointer_uses_copied_tree(self):
        self.put(".git", "gitdir: /unavailable/worktrees/build\n")
        self.put("src/content", "")
        self.assertEqual(check.files(self.root), (["src/content"], "copied source tree"))

    def test_publication_uses_verified_inventory(self):
        self.put("BUILD-INFO.txt", "test")
        self.manifest("BUILD-INFO.txt")
        command = [sys.executable, "-B", check.__file__, "publish-list", "--dist", str(self.root)]
        result = subprocess.run(command, capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.splitlines(), ["BUILD-INFO.txt", "SHA256SUMS"])
        self.put("extra", "")
        result = subprocess.run(command, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("does not exactly cover", result.stderr)
        self.assertEqual(result.stdout, "")

    def test_build_validates_inputs_before_moving_previous_output(self):
        script = (Path(check.__file__).resolve().parent.parent / "release-build.sh").read_text()
        save_previous = script.index('mv -- "$out" "$backup/"')
        self.assertLess(script.index('echo "Set LODESTONE_PREVIOUS_COMPANION_CODE'), save_previous)
        self.assertLess(script.index('checks/run-all.sh source'), save_previous)
        self.assertLess(script.index('unittest discover'), save_previous)
        self.assertNotIn('rm -rf "$out"', script)

    def test_trademark_and_disclaimer(self):
        self.put("LICENSE.md", "Required Notice: Copyright 2026 Alex Harvey (https://ferritefw.dev)\n")
        self.put("README.md", "An unofficial build based on Ferrite, not supported by Ferrite.")
        self.assertEqual(check.trademark(self.root, ["tools/promo/logo.svg", "FerriteMono.ttf"]), [])
        self.assertEqual(len(check.trademark(self.root, ["assets/logo/splash.png", "art/ferrite-wordmark.woff"])), 2)
        self.put("README.md", "An unofficial build.")
        self.put("LICENSE.md", "Required Notice removed")
        self.assertEqual(len(check.trademark(self.root, [])), 2)

    def test_readme_refs_credits_and_png(self):
        self.put("README.md", "See `tools/helper.py`, `just custom`, and `cargo custom`.\n"
                 "![Screen](screen.png)\n# Credits and licences\nFerrite and SPARK\n")
        self.put("justfile", "custom:\n    echo yes\n")
        self.put(".cargo/config.toml", '[alias]\ncustom = ["run"]\n')
        self.put("tools/helper.py", "")
        self.put("tools/lodestone/checks/credits.toml",
                 '[[source]]\nname = "ARRL band plan"\nurl = "https://www.arrl.org/band-plan"\n'
                 'accessed = "2026-12-03"\nedition = ""\nrow = "2 Meters"\n'
                 'use = "frequency data only, no text copied"\n')
        self.put("screen.png", png())
        names, _ = check.files(self.root)
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])
        self.put("screen.png", png()[:-1])
        self.put("justfile", "other:\n    echo yes\n")
        self.put(".cargo/config.toml", "[alias]\n")
        self.assertEqual(len(check.readme_integrity(self.root, names)[0]), 3)
        names.remove("tools/helper.py")
        self.assertEqual(len(check.readme_integrity(self.root, names)[0]), 4)
        self.assertFalse(check.valid_png(png(b"\x05\x00")))
        self.assertFalse(check.valid_png(png(b"\x00")))

    def test_vendored_credits_and_licenses(self):
        self.put("README.md", "# Credits and licences\nFerrite, SPARK, vendored `demo-crate` (MIT) https://example.com/demo\n")
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        self.put("THIRD-PARTY-LICENSES.md", "demo-crate 0.1.0\nCopyright (c) 2026 Demo Contributors\n")
        self.put("digimodes/demo/Cargo.toml",
                 '[package]\nname = "demo-crate"\nversion = "0.1.0"\nlicense = "MIT"\nrepository = "https://example.com/demo"\n')
        self.put("digimodes/demo/LICENSE", "MIT License\nCopyright (c) 2026 Demo Contributors\n")
        names, _ = check.files(self.root)
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])
        self.put("THIRD-PARTY-LICENSES.md", "empty\n")
        issues = check.readme_integrity(self.root, names)[0]
        self.assertTrue(any("THIRD-PARTY-LICENSES.md" in i for i in issues))
        names.remove("digimodes/demo/LICENSE")
        issues = check.readme_integrity(self.root, names)[0]
        self.assertTrue(any("missing LICENSE" in i for i in issues))

    def test_rad950_notice_is_required_while_the_companion_port_exists(self):
        self.put("README.md", "# Credits and licences\nFerrite, SPARK\n")
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        self.put("THIRD-PARTY-LICENSES.md", "empty\n")
        self.put("companion/app/src/main/java/dev/lodestone/companion/rad950/Rad950Dsp.kt", "// port\n")
        names, _ = check.files(self.root)
        issues = check.readme_integrity(self.root, names)[0]
        self.assertTrue(any("urad950" in i for i in issues))
        self.put("THIRD-PARTY-LICENSES.md",
                 "urad950 0.1.13\nCopyright (c) 2026 RAD950-Mode Contributors\n")
        issues = check.readme_integrity(self.root, names)[0]
        self.assertFalse(any("urad950" in i for i in issues))

    def test_firmware_thresholds_and_malformed_output(self):
        limits = {"flash_bytes": 100, "flash_percent": 95, "ram_bytes": 50, "reader_stack_bytes": 20}
        elf = Path("firmware")

        def read(text, data, bss):
            return lambda *args, **kwargs: (
                f"text data bss dec hex filename\n{text} {data} {bss} {text + data + bss} ff firmware\n"
            )

        self.assertTrue(check.firmware_budget(elf, limits, read(90, 5, 25))[1])
        self.assertIn("(0 B free)", check.firmware_budget(elf, limits, read(90, 5, 25))[0])
        self.assertFalse(check.firmware_budget(elf, limits, read(90, 5, 25), min_free=1)[1])
        self.assertTrue(check.firmware_budget(elf, limits, read(90, 5, 23), min_free=2)[1])
        self.assertFalse(check.firmware_budget(elf, limits, read(91, 5, 25))[1])
        self.assertFalse(check.firmware_budget(elf, limits, read(90, 5, 26))[1])
        with self.assertRaises(ValueError):
            check.firmware_budget(elf, limits, lambda *args, **kwargs: "wrong output")

    def size_report(self, flash=90, ram=27, stack=None):
        limits = {"flash_bytes": 100, "flash_percent": 95, "ram_bytes": 50, "reader_stack_bytes": 20}
        baseline = {"rx": {"flash": 89, "ram": 29, "stack": 16},
                    "tx": {"flash": 93, "ram": 26, "stack": 17}}
        with patch.object(check.tomllib, "loads", side_effect=[limits, baseline]), \
                patch.object(sys, "argv", ["check.py", "size", "--elf", "ferrite", "--min-free", "2"]
                             + (["--stack"] if stack is not None else [])), \
                patch.object(subprocess, "run") as run, patch("builtins.print") as output:
            margin = 23 - stack if stack is not None else 0
            reports = [f"text data bss dec hex filename\n{flash} 0 {ram} {flash + ram} ff ferrite\n",
                       f"TOTAL GUARDED (8B-aligned exc frames): {stack} B  (margin {margin} B vs 23 B)"]
            run.side_effect = [subprocess.CompletedProcess([], 0, report) for report in reports]
            status = check.main()
            return status, output.call_args.args[0]

    def test_size_report_gate_uses_both_baselines_for_unnamed_image(self):
        status, line = self.size_report()
        self.assertEqual(status, 0)
        self.assertIn("flash 90/95 B (5 B free)", line)
        self.assertIn("RAM 27/30 B (3 B free)", line)
        self.assertIn("stack reserve 20 B", line)
        self.assertIn("RX delta flash +1 B, RAM -2 B", line)
        self.assertIn("TX delta flash -3 B, RAM +1 B", line)

    def test_size_report_rejects_overflow_and_lost_headroom(self):
        for case in ({"flash": 96}, {"ram": 31}, {"ram": 29}):
            with self.subTest(case=case):
                status, line = self.size_report(**case)
                self.assertEqual(status, 1)
                self.assertIn("FAIL firmware budget", line)
                self.assertIn("RX delta", line)

    def test_gate_sizes_release_and_analyzes_matching_stack_build(self):
        gate = (check.HERE.parent / "gate.sh").read_text()
        function = gate[gate.index("build_and_size() {"):]
        function = function[:function.index("\n}") + 2]
        # Simulate cargo overwriting the same output path on every build.
        script = function + r"""
set -u
E=$PWD
elf=$E/ferrite
mode=base
status() { echo "$*"; }
cargo() {
    local profile=rx
    [[ "$*" == *"--features tx"* ]] && profile=tx
    if [[ "${RUSTFLAGS:-}" == *emit-stack-sizes* ]]; then
        [[ "$fail" == yes ]] && return 1
        profile=$profile-stack
    fi
    echo "$profile" > "$elf"
}
arm-none-eabi-size() { :; }
python3() {
    [[ "$1" == *slowcheck.py ]] && return 0
    local release=missing stack=missing
    while (( $# )); do
        case "$1" in
            --elf) release=$(cat "$2") ;;
            --stack-elf) stack=$(cat "$2") ;;
        esac
        shift
    done
    echo "$release $stack"
    [[ "$release" == "$image" && "$stack" == "$image-stack" ]]
}
for image in rx tx; do
    fail=no
    build_and_size "$image"
    fail=yes
    build_and_size "$image"
done
"""
        result = subprocess.run(["bash", "-c", script], cwd=self.root, text=True,
                                capture_output=True, check=True)
        for image in ("rx", "tx"):
            self.assertIn(f"size-{image} rc=0 ({image} {image}-stack)", result.stdout)
            self.assertIn(f"size-{image} rc=1", result.stdout)

    def test_budget_uses_separate_instrumented_elf(self):
        limits = {"flash_bytes": 100, "flash_percent": 95, "ram_bytes": 50, "reader_stack_bytes": 20}
        with patch.object(check.tomllib, "loads", side_effect=[limits, {"rx": {"flash": 90, "ram": 27, "stack": 18},
                                                                      "tx": {"flash": 90, "ram": 27, "stack": 18}}]), \
                patch.object(sys, "argv", ["check.py", "size", "--elf", "release", "--stack-elf", "instrumented"]), \
                patch.object(subprocess, "run") as run:
            run.side_effect = [
                subprocess.CompletedProcess([], 0, "text data bss dec hex filename\n90 0 27 117 ff release\n"),
                subprocess.CompletedProcess([], 0, "TOTAL GUARDED (8B-aligned exc frames): 18 B  (margin 5 B vs 23 B)"),
            ]
            self.assertEqual(check.main(), 0)
            self.assertEqual(run.call_args_list[0].args[0][-1], "release")
            self.assertEqual(run.call_args_list[1].args[0][-1], "instrumented")

    def test_size_report_guarded_stack(self):
        status, line = self.size_report(stack=18)
        self.assertEqual(status, 0)
        self.assertIn("stack 18/23 B (5 B free)", line)
        self.assertIn("RX delta flash +1 B, RAM -2 B, stack +2 B", line)
        self.assertIn("TX delta flash -3 B, RAM +1 B, stack +1 B", line)

    def test_size_report_stack_margin(self):
        self.assertEqual(self.size_report(stack=21)[0], 0)
        self.assertEqual(self.size_report(stack=22)[0], 1)
        self.assertEqual(self.size_report(stack=24)[0], 1)

    def test_real_flash_limit_is_the_marker_sector(self):
        import tomllib

        limits = tomllib.loads((Path(check.__file__).resolve().parent / "limits.toml").read_text())
        self.assertEqual(limits["flash_bytes"], 970_752)
        elf = Path("firmware")

        def read(text, data, bss):
            return lambda *args, **kwargs: (
                f"text data bss dec hex filename\n{text} {data} {bss} {text + data + bss} ff firmware\n"
            )

        self.assertTrue(check.firmware_budget(elf, limits, read(970_752, 0, 0))[1])
        self.assertFalse(check.firmware_budget(elf, limits, read(970_753, 0, 0))[1])

    def test_credits_toml_validation(self):
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        self.put("README.md", "# Credits and licences\nFerrite and SPARK.\n")
        self.put("crates/ferrite-app/src/packs.rs", "// packs\n")
        valid = (
            '[[source]]\nname = "ARRL band plan"\nurl = "https://www.arrl.org/band-plan"\n'
            'accessed = "2026-12-03"\nedition = ""\nrow = "2 Meters"\n'
            'use = "frequency data only, no text copied"\n'
        )
        self.put("tools/lodestone/checks/credits.toml", valid)
        names, _ = check.files(self.root)
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])

        # Missing accessed fails.
        self.put("tools/lodestone/checks/credits.toml", valid.replace('accessed = "2026-12-03"\n', ""))
        issues, _ = check.readme_integrity(self.root, names)
        self.assertTrue(any("accessed" in i for i in issues), issues)

        # Invalid accessed format fails.
        self.put("tools/lodestone/checks/credits.toml", valid.replace("2026-12-03", "2026-13-45"))
        issues, _ = check.readme_integrity(self.root, names)
        self.assertTrue(any("accessed" in i for i in issues), issues)

        # Missing file fails when packs.rs is present.
        names_no_toml = [n for n in names if n != "tools/lodestone/checks/credits.toml"]
        issues, _ = check.readme_integrity(self.root, names_no_toml)
        self.assertTrue(any("credits.toml" in i for i in issues), issues)

    def manifest(self, *names):
        self.put("SHA256SUMS", "".join(
            f"{hashlib.sha256((self.root / name).read_bytes()).hexdigest()}  {name}\n" for name in names
        ))

    # The test-only verifier seam: a fake callable standing in for signed_apk_info, never a
    # shipping fixture. It returns exactly what a test dictates, so each strict rule below is
    # exercised in isolation; the real SDK-tool path is covered by the missing-tool cases.
    PIN = "a" * 64
    VERSION = "9.9.9"
    APK = f"LodestoneCompanion-{VERSION}.apk"
    VERSION_CODE = "3"

    def fake_info(self, digest=None, package="dev.lodestone.companion", code=None, name=None):
        def info(apk):
            return (self.PIN if digest is None else digest,
                    package,
                    self.VERSION_CODE if code is None else code,
                    self.VERSION if name is None else name)
        return info

    def strict_tree(self, apk=None, metadata=None, extra=None, pin=None, version=None, code=None):
        # A fresh dist folder per call: verified_assets must see exactly the dist files, while
        # LODESTONE_VERSION, VERSION-CODE and the pin sit beside it in the tree (root). Previous
        # calls' dist files are removed so a second tree in one test cannot pollute the manifest.
        self.put("LODESTONE_VERSION", self.VERSION if version is None else version)
        self.put("companion/VERSION-CODE", self.VERSION_CODE if code is None else code)
        if pin is not False:
            self.put("companion/SIGNING-CERT-SHA256", self.PIN if pin is None else pin)
        self.dist = self.root / "dist"
        if self.dist.exists():
            for stale in self.dist.iterdir():
                stale.unlink()
        self.dist.mkdir(exist_ok=True)
        files = {self.APK: b"fake APK bytes"}
        if apk is not None:
            files = apk
        if metadata is not False:
            files = dict(files)
            files["COMPANION-BUILD.txt"] = (
                b"versionName=" + self.VERSION.encode() + b"\nversionCode=" + self.VERSION_CODE.encode() + b"\nsigned=yes\n"
                if metadata is None else metadata)
        if extra:
            files.update(extra)
        for name, data in files.items():
            (self.dist / name).write_bytes(data)
        (self.dist / "SHA256SUMS").write_text("".join(
            f"{hashlib.sha256(data).hexdigest()}  {name}\n" for name, data in sorted(files.items())
        ))
        return files

    def test_dist_requires_exact_checksums(self):
        self.put("firmware.btf", "image")
        self.manifest("firmware.btf")
        self.assertIn("no companion APK", check.release_assets(self.root, None))
        # Strict publish mode never accepts a firmware-only dist.
        with self.assertRaisesRegex(ValueError, "previous release's versionCode"):
            check.release_assets(self.root, None, strict=True)
        # A tree without LODESTONE_VERSION cannot even name the expected APK: still a refusal.
        with self.assertRaisesRegex(ValueError, "LODESTONE_VERSION is missing"):
            check.release_assets(self.root, "0", strict=True, root=self.root)
        self.put("unexpected.txt", "")
        with self.assertRaisesRegex(ValueError, "does not exactly cover"):
            check.release_assets(self.root, None)
        self.manifest("firmware.btf", "unexpected.txt")
        self.put("firmware.btf", "corrupt")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            check.release_assets(self.root, None)

    def test_report_touches_no_transmit(self):
        for name in check.REPORT_FILES:
            self.put(name, "fun readLog() { val n = 1 }\n")
        self.assertEqual(check.report_touches_no_transmit(self.root), [])
        self.put(check.REPORT_FILES[0], "val bad = 0x80\n")
        self.assertTrue(check.report_touches_no_transmit(self.root))

    def test_untested_warning_stays_in_readme_app_and_installer(self):
        root = Path(check.__file__).resolve().parents[3]
        ui = check.WARNING_UI
        names = ["README.md", ui + "Components.kt", ui + "Screens.kt", ui + "MoreScreens.kt",
                 "tools/lodestone/lodestone-install.py", *check.WARNING_SAME]
        texts = {name: (root / name).read_text(encoding="utf-8") for name in names}
        for name, text in texts.items():
            self.put(name, text)
        self.assertEqual(check.untested_warning(self.root), [])
        for name, text in texts.items():
            with self.subTest(name=name):
                weak = re.sub("do not use it on a real radio", "", text, flags=re.I).replace("(UNTESTED_WARNING", "(")
                self.assertNotEqual(weak, text)
                self.put(name, weak)
                self.assertTrue(check.untested_warning(self.root))
                self.put(name, text)

    def test_readme_says_leftover_free_text_can_survive(self):
        sentence = "Notes are scrubbed for obvious callsigns and coordinates. The scrub is best effort. Leftover free text can survive."
        self.put("README.md", "The scrub is best effort.\n")
        self.assertTrue(check.readme_leftover_free_text(self.root))
        self.put("README.md", sentence + "\n")
        self.assertEqual(check.readme_leftover_free_text(self.root), [])

    def test_companion_version_requires_a_previous_code(self):
        # The non-strict build-time check stays optional: a firmware-only dist passes, and an APK
        # passes on its build record alone.
        self.put("Companion.apk", "fake APK")
        self.put("COMPANION-BUILD.txt", "versionCode=123\n")
        self.manifest("Companion.apk", "COMPANION-BUILD.txt")
        self.assertIn("123 > 122", check.release_assets(self.root, "122"))
        for previous in ("123", "124", None, "bad"):
            with self.subTest(previous=previous), self.assertRaises(ValueError):
                check.release_assets(self.root, previous)

    def test_strict_mode_accepts_a_verified_signed_apk(self):
        self.strict_tree()
        evidence = check.release_assets(self.dist, "2", strict=True, root=self.root, signed_info=self.fake_info())
        self.assertIn("certificate pin verified", evidence)
        self.assertIn("versionCode 3 > 2", evidence)

    def test_strict_mode_rejects_unsigned_and_wrong_names(self):
        for files, why in (
            ({f"LodestoneCompanion-{self.VERSION}-unsigned.apk": b"fake"}, "unsigned name"),
            ({"Companion.apk": b"fake"}, "wrong name"),
            ({self.APK: b"fake", f"LodestoneCompanion-{self.VERSION}-unsigned.apk": b"fake2"}, "two APKs"),
            ({"firmware.btf": b"image"}, "no APK"),
        ):
            with self.subTest(why=why):
                self.strict_tree(apk=files)
                with self.assertRaisesRegex(ValueError, "exactly one signed companion APK"):
                    check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())

    def test_strict_mode_rejects_a_forged_build_record(self):
        self.strict_tree(metadata=b"versionName=9.9.9\nversionCode=123\nsigned=yes\n")
        with self.assertRaisesRegex(ValueError, "does not match the companion APK"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())
        self.strict_tree(metadata=b"versionName=9.9.9\nversionCode=3\nsigned=no\n")
        with self.assertRaisesRegex(ValueError, "signed=yes"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())

    def test_strict_mode_requires_matching_metadata(self):
        self.strict_tree(metadata=False)
        with self.assertRaisesRegex(ValueError, "expected checksummed COMPANION-BUILD.txt"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())
        self.strict_tree(metadata=b"versionName=9.9.8\nversionCode=3\nsigned=yes\n")
        with self.assertRaisesRegex(ValueError, "versionName does not match"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())
        self.strict_tree(metadata=b"versionName=9.9.9\nversionCode=3\nsigned=yes\nsigned=no\n")
        with self.assertRaisesRegex(ValueError, "signed=yes exactly once"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())

    def test_strict_mode_rejects_wrong_package_version_and_code(self):
        self.strict_tree()
        for kwargs, why in (
            ({"package": "dev.other.app"}, "package"),
            ({"name": "1.2.3"}, "versionName"),
            ({"code": "2"}, "VERSION-CODE"),
            ({"code": "x"}, "integer"),
        ):
            with self.subTest(why=why), self.assertRaises(ValueError):
                check.release_assets(self.dist, "0", strict=True, root=self.root,
                                     signed_info=self.fake_info(**kwargs))

    def test_strict_mode_rejects_a_wrong_certificate(self):
        self.strict_tree()
        with self.assertRaisesRegex(ValueError, "does not match companion/SIGNING-CERT-SHA256"):
            check.release_assets(self.dist, "0", strict=True, root=self.root,
                                 signed_info=self.fake_info(digest="b" * 64))

    def test_strict_mode_rejects_missing_or_malformed_pin(self):
        self.strict_tree(pin=False)
        with self.assertRaisesRegex(ValueError, "signing certificate pin is missing"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())
        self.strict_tree(pin="not-hex")
        with self.assertRaisesRegex(ValueError, "must be 64 hex digits"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())
        self.strict_tree(pin="  " + self.PIN.upper() + "\n")
        # Whitespace and case in the committed pin are normalised, never trusted as-is.
        check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=self.fake_info())

    def test_strict_mode_rejects_previous_code_not_lower(self):
        self.strict_tree()
        for previous in ("3", "4", "", None, "bad", "03"):
            with self.subTest(previous=previous), self.assertRaises(ValueError):
                check.release_assets(self.dist, previous, strict=True, root=self.root,
                                     signed_info=self.fake_info())

    def test_strict_mode_fails_closed_without_sdk_tools(self):
        self.strict_tree()
        with patch.dict("os.environ", {"ANDROID_HOME": ""}, clear=False):
            with self.assertRaisesRegex(ValueError, "ANDROID_HOME is not set"):
                check.release_assets(self.dist, "0", strict=True, root=self.root)
        with patch.dict("os.environ", {"ANDROID_HOME": str(self.root / "no-sdk")}, clear=False):
            with self.assertRaisesRegex(ValueError, "missing or not executable"):
                check.release_assets(self.dist, "0", strict=True, root=self.root)

    def test_strict_mode_never_falls_back_when_verifier_fails(self):
        # A signer failure (here: apksigner refuses) is a hard failure, not a fallback.
        self.strict_tree()
        def refused(apk):
            raise ValueError("apksigner verification failed for the companion APK")
        with self.assertRaisesRegex(ValueError, "apksigner verification failed"):
            check.release_assets(self.dist, "0", strict=True, root=self.root, signed_info=refused)

    def _seed_valid_rxdiag_tree(self):
        self.put("crates/ferrite-core/src/rxroute.rs", "// rxroute\n")
        self.put("crates/ferrite-core/src/msg.rs",
                 "pub struct SlotLive {\n    pub rssi: i16,\n}\npub struct LiveAll {\n    pub rx_asleep: bool,\n}\n")
        self.put("firmware/src/tasks/ui.rs",
                 "match select4(INPUT.receive(), live_rx.changed(), wait, ALERTS.ready_to_receive()).await {\n"
                 "    Either4::Second(l) if l.levels_only(&live) => live = l,\n    w => break w,\n}\n"
                 "let rx_route = ROUTE.load(Relaxed);\n")
        radio = "firmware/src/tasks/radio/"
        self.put(radio + "tick.rs",
                 "self.route.begin();\nself.route.sample(s, t, f);\nself.route.withdraw(i);\n"
                 "self.route.tone(s, r);\nself.route.noise(s, noise);\n"
                 "self.bcast_audio(now_ms() as u32, false, None);\n"
                 "self.bcast_audio(now, audio_chip.is_some(), audio.filter(|_| audio_chip.is_some()));\n")
        self.put(radio + "mod.rs",
                 "Either4::First(c) => {\n    r.route_begin();\n    r.cmd(c).await;\n}\n"
                 "let live = LIVE.sender();\nlive.send(r.live);\n"
                 "live.send_if_modified(|v| {\n    crate::chan::ROUTE.store(r.route.into_word(), Relaxed);\n"
                 "    *v = Some(r.live);\n    true\n});\n")
        self.put(radio + "scope.rs",
                 "self.bcast_audio(now_ms() as u32, false, None);\n"
                 "self.route.sample(s, t, f);\nself.speaker(false, Why::Off);\n"
                 "self.bcast_audio(now, heard, sc.home.filter(|_| heard));\n"
                 "self.bcast_audio(now, false, None);\n")
        self.put(radio + "crossband.rs",
                 "self.route.sample(ls, t, f);\nself.speaker(false, Why::Off);\n"
                 "self.speaker(false, Why::Off);\nself.speaker_amp(spk, Why::Xb);\nself.speaker(spk, Why::Xb);\n")
        self.put(radio + "cmd.rs", "self.route.withdraw(i);\nself.speaker(false, Why::Off);\n")
        self.put(radio + "tune.rs",
                 "fn speaker(&mut self, on: bool, why: Why) {}\n"
                 "fn amp_only(&mut self, on: bool) { SPEAKER_ON.store(on, Relaxed); }\n"
                 "self.speaker(self.si_heard && !self.muted, Why::Bcast);\nself.route.withdraw(i);\n")
        self.put(radio + "beep.rs",
                 "self.amp_only(true);\nself.amp_only(false);\n"
                 "self.amp_only(true);\nself.amp_only(false);\n"
                 "self.amp_only(true);\nself.amp_only(false);\n")
        self.put(radio + "sat.rs",
                 "self.speaker(false, Why::Off);\nself.speaker(false, Why::Off);\n"
                 "self.speaker_amp(hear, Why::Sat);\nself.speaker(hear, Why::Sat);\n"
                 "self.speaker(false, Why::Off);\n")
        self.put(radio + "bcast.rs",
                 "self.speaker((slot_heard || si_heard) && !self.muted, match x {\n"
                 "    (Some(s), _) => Why::Slot(s),\n    (None, true) => Why::Bcast,\n    (None, false) => Why::Off,\n});\n")
        self.put(radio + "counter.rs",
                 "self.speaker(false, Why::Off);\nself.speaker(false, Why::Off);\n")
        self.put(radio + "hf.rs",
                 "self.speaker(false, Why::Off);\n"
                 "self.speaker(ok.is_ok() && !self.muted, Why::Hf);\n"
                 "self.speaker(ok && !self.muted, Why::Hf);\n"
                 "self.speaker(!self.muted, Why::Hf);\n")
        self.put(radio + "tx.rs",
                 "self.speaker(false, Why::Off);\nself.speaker(sending && heard, Why::Tx);\n")

    def test_rxdiag_credit_required(self):
        self.put("crates/ferrite-app/src/screens/rxdiag.rs", "// rxdiag\n")
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        self.put("README.md", "# Credits and licences\nFerrite and SPARK.\n")
        names, _ = check.files(self.root)
        issues, _ = check.readme_integrity(self.root, names)
        self.assertTrue(any("RX diagnostics" in i or "SP3ARK" in i for i in issues), issues)
        self.put("README.md", "# Credits and licences\nFerrite, SPARK by SP3ARK (RX diagnostics).\n")
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])

    def test_rxdiag_allows_digipeat_key_to_validate_before_route_invalidation(self):
        self._seed_valid_rxdiag_tree()
        radio = "firmware/src/tasks/radio/"
        mod = (self.root / (radio + "mod.rs")).read_text()
        tx = (self.root / (radio + "tx.rs")).read_text()
        guarded = (
            "if !matches!(c, RadioCmd::DigiKey { .. } | RadioCmd::TxPlan { .. }) {\n"
            "    r.route_begin();\n}"
        )
        self.put(radio + "mod.rs", mod.replace("r.route_begin();", guarded))
        key_begin = "self.route_begin();\n"
        key = (
            "async fn digi_key(&mut self, id: u16) {\n"
            "let epoch = DIGI_TX_ROUTE.load(Acquire);\n"
            + key_begin
            + "self.digi_tx = Some((id, now));\nself.transmit(2, true, None).await;\n}\n"
        )
        self.put(radio + "tx.rs", tx + key)
        self.put("firmware/src/tasks/aprs.rs", "DIGI_TX_ROUTE.store(epoch, Release);\n")
        names, _ = check.files(self.root)
        self.assertEqual(check.rxdiag_firmware_checks(self.root, names)[0], [])
        nearby = guarded.replace(" })", " } | RadioCmd::NearbyCheck { .. } | RadioCmd::NearbyRelease(_))")
        self.put(radio + "mod.rs", mod.replace("r.route_begin();", nearby))
        self.assertEqual(check.rxdiag_firmware_checks(self.root, names)[0], [])
        retune = nearby.replace("NearbyRelease(_)", "Tune(_)")
        self.put(radio + "mod.rs", mod.replace("r.route_begin();", retune))
        issues, _ = check.rxdiag_firmware_checks(self.root, names)
        self.assertTrue(any("missing route_begin" in issue for issue in issues), issues)
        self.put(radio + "mod.rs", mod.replace("r.route_begin();", nearby))
        self.put("firmware/src/tasks/aprs.rs", "ROUTE.store(epoch, Release);\nROUTE.load(Acquire);\n")
        issues, _ = check.rxdiag_firmware_checks(self.root, names)
        self.assertTrue(any("unexpected ROUTE.store" in issue for issue in issues), issues)
        self.assertTrue(any("ROUTE must be read only" in issue for issue in issues), issues)
        self.put(radio + "tx.rs", tx + key.replace(key_begin, ""))
        issues, _ = check.rxdiag_firmware_checks(self.root, names)
        self.assertTrue(any("before transmit" in issue for issue in issues), issues)

    def test_rxdiag_firmware_checks_and_failing_fixtures(self):
        self._seed_valid_rxdiag_tree()
        names, _ = check.files(self.root)
        self.assertEqual(check.rxdiag_firmware_checks(self.root, names)[0], [])

        def fail_with(path, content, needle):
            old = (self.root / path).read_text(encoding="utf-8")
            self.put(path, content)
            n2, _ = check.files(self.root)
            issues, _ = check.rxdiag_firmware_checks(self.root, n2)
            self.assertTrue(any(needle in i for i in issues), f"{path}: expected {needle!r} in {issues}")
            self.put(path, old)

        # hf.rs storing ROUTE
        fail_with("firmware/src/tasks/radio/hf.rs",
                  (self.root / "firmware/src/tasks/radio/hf.rs").read_text() + "\nchan::ROUTE.store(w, Relaxed);\n",
                  "hf.rs")
        # mod.rs boot storing ROUTE
        mod_ok = (self.root / "firmware/src/tasks/radio/mod.rs").read_text()
        fail_with("firmware/src/tasks/radio/mod.rs",
                  mod_ok.replace("live.send(r.live);", "crate::chan::ROUTE.store(0, Relaxed);\nlive.send(r.live);"),
                  "ROUTE.store")
        # let snap in mod.rs
        fail_with("firmware/src/tasks/radio/mod.rs", "let snap = r.live;\n" + mod_ok, "let snap")
        # into_word on r.live
        fail_with("firmware/src/tasks/radio/mod.rs",
                  mod_ok.replace("r.route.into_word()", "r.live.into_word()"),
                  "into_word")
        # LiveAll gaining spk/valid/tone/noise
        for fld in ("spk: u8", "valid: u8", "tone: u8", "noise: u8"):
            fail_with("crates/ferrite-core/src/msg.rs",
                      f"pub struct SlotLive {{ pub rssi: i16 }}\npub struct LiveAll {{ pub {fld}, }}\n",
                      fld.split(":")[0])
        # Removing beep speaker without amp_only
        fail_with("firmware/src/tasks/radio/beep.rs",
                  "self.amp_only(true);\nself.amp_only(false);\n",
                  "amp_only calls")
        # Leaving AMP_EN[1].write in sat.rs or crossband.rs
        fail_with("firmware/src/tasks/radio/sat.rs",
                  (self.root / "firmware/src/tasks/radio/sat.rs").read_text() + "\nAMP_EN[1].write(hear);\n",
                  "AMP_EN[1].write")
        fail_with("firmware/src/tasks/radio/crossband.rs",
                  (self.root / "firmware/src/tasks/radio/crossband.rs").read_text() + "\nAMP_EN[1].write(spk);\n",
                  "AMP_EN[1].write")
        # Mentioning ROUTE in levels_only wait loop
        fail_with("firmware/src/tasks/ui.rs",
                  "match select4(INPUT.receive(), live_rx.changed(), wait, ALERTS.ready_to_receive()).await {\n"
                  "    Either4::Second(l) if l.levels_only(&live) && ROUTE.load(Relaxed) == 0 => live = l,\n    w => break w,\n}\n",
                  "levels_only")
        # Loading ROUTE outside ui.rs (e.g. ferrite-app)
        self.put("crates/ferrite-app/src/screens/rxdiag.rs", "let w = ROUTE.load(Relaxed);\n")
        n3, _ = check.files(self.root)
        issues, _ = check.rxdiag_firmware_checks(self.root, n3)
        self.assertTrue(any("ui.rs" in i for i in issues), issues)

        # bcast_audio heard parameter regression in scope.rs (B1 guard)
        fail_with("firmware/src/tasks/radio/scope.rs",
                  "self.bcast_audio(now_ms() as u32, false, None);\n"
                  "self.route.sample(s, t, f);\nself.speaker(false, Why::Off);\n"
                  "self.bcast_audio(now, sc.home.is_some() && heard, sc.home.filter(|_| heard));\n"
                  "self.bcast_audio(now, false, None);\n",
                  "bcast_audio heard mismatch")

        # Per-site speaker Why variant check catches wrong mapped variant (N2 guard)
        fail_with("firmware/src/tasks/radio/sat.rs",
                  "self.speaker(false, Why::Off);\nself.speaker(false, Why::Off);\n"
                  "self.speaker_amp(hear, Why::Hf);\nself.speaker(hear, Why::Hf);\n"
                  "self.speaker(false, Why::Off);\n",
                  "Why::Sat")

    def _basemap_source(self, binaries):
        lines = [
            "Natural Earth public domain 1:110m",
            check.NATURAL_EARTH_TERMS,
            "physical version 5.1.0 and cultural version 5.1.1",
            "UNVERIFIED",
        ]
        for name, digest in check.PINNED_INPUTS.items():
            lines.append(check.MAP_INPUT_URL + name)
            lines.append(f"Input SHA-256: {digest} {name}")
        for name, data in binaries.items():
            self.put(f"{check.BASEMAP_DIR}/{name}", data)
            lines.append(f"Binary SHA-256: {hashlib.sha256(data).hexdigest()} {name}")
        self.put(f"{check.BASEMAP_DIR}/SOURCE.txt", "\n".join(lines) + "\n")

    def test_map_asset_has_credit(self):
        blobs = {name: name.encode() for name in check.BASEMAP_BINS}
        self._basemap_source(blobs)
        self.assertEqual(check.map_asset_has_credit(self.root), [])
        self.put(f"{check.BASEMAP_DIR}/land.bin", b"changed")
        self.assertTrue(check.map_asset_has_credit(self.root))
        self.put(f"{check.BASEMAP_DIR}/land.bin", blobs["land.bin"])
        self.put(f"{check.FIXTURE_DIR}/ne_110m_land.geojson", b"not the pinned bytes")
        self.assertTrue(any("pin" in item for item in check.map_asset_has_credit(self.root)))

    def test_map_asset_within_budget(self):
        self._basemap_source({name: b"abc" for name in check.BASEMAP_BINS})
        self.assertEqual(check.map_asset_within_budget(self.root), [])
        self.put(f"{check.BASEMAP_DIR}/land.bin", b"x" * (check.MAP_BUDGET + 1))
        self.assertTrue(check.map_asset_within_budget(self.root))

    def test_map_input_hashes(self):
        self._basemap_source({name: b"abc" for name in check.BASEMAP_BINS})
        self.assertEqual(check.map_input_hashes(self.root), [])
        path = self.root / check.BASEMAP_DIR / "SOURCE.txt"
        path.write_text(path.read_text().replace(next(iter(check.PINNED_INPUTS.values())), "0" * 64))
        self.assertTrue(check.map_input_hashes(self.root))

    def test_no_tile_urls(self):
        self.put("companion/app/src/main/java/Clean.kt", "val ready = 1\n")
        self.assertEqual(check.no_tile_urls(self.root), [])
        self.put("companion/app/src/main/java/Bad.kt", "see tile.openstreetmap.org\n")
        self.assertTrue(check.no_tile_urls(self.root))
        self.put("companion/app/src/main/java/Bad.kt", "clean\n")
        self.put("companion/app/src/main/assets/grid.txt", "template {z}/{x}/{y}\n")
        self.assertTrue(check.no_tile_urls(self.root))

    def test_map_touches_no_transmit(self):
        for name in check.MAP_FILES:
            self.put(name, "fun draw() {}\n")
        self.assertEqual(check.map_touches_no_transmit(self.root), [])
        self.put(check.MAP_FILES[0], "val bad = 0x80\n")
        self.assertTrue(check.map_touches_no_transmit(self.root))

    def test_readme_credits_satellite_data(self):
        self.put("README.md", "# Credits and licences\nFerrite and SPARK\n")
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        names, _ = check.files(self.root)
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])
        self.put(check.SAT_CATALOG, "object SatCatalog\n")
        names, _ = check.files(self.root)
        issues = check.readme_integrity(self.root, names)[0]
        self.assertTrue(any("SatNOGS" in item for item in issues))
        self.put("README.md", "# Credits and licences\nFerrite and SPARK. CelesTrak. SatNOGS DB, CC BY-SA 4.0.\n")
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])

    def test_readme_credits_natural_earth(self):
        self.put("README.md", "# Credits and licences\nFerrite and SPARK\n")
        self.put("justfile", "")
        self.put(".cargo/config.toml", "[alias]\n")
        names, _ = check.files(self.root)
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])
        self.put(f"{check.BASEMAP_DIR}/SOURCE.txt", "Natural Earth\n")
        names, _ = check.files(self.root)
        issues = check.readme_integrity(self.root, names)[0]
        self.assertTrue(any("Natural Earth" in item for item in issues))
        self.put("README.md", "# Credits and licences\nFerrite and SPARK and Natural Earth\n")
        self.assertEqual(check.readme_integrity(self.root, names)[0], [])

    def test_kotlin_code_only_preserves_lines_and_code(self):
        text = """val keep = 1 // that's a comment
/* outer /* nested */ PTT */
val url = "https://example.com//path"
val raw = \"\"\"a "quoted" word
AudioTrack\"\"\"
val slash = '/'
val key = keep
"""
        code = check.kotlin_code_only(text)
        self.assertEqual(len(text), len(code))
        self.assertEqual(text.count("\n"), code.count("\n"))
        for clean in ("PTT", "AudioTrack", "example.c", "quoted", "comment"):
            self.assertNotIn(clean, code)
        self.assertIn("val key = keep", code)

    def test_ft8_receive_only_uses_code_dependencies(self):
        source = check.COMPANION_PACKAGE / "ft8/Decode.kt"
        benign = """
            // demodulator, PTT, AudioTrack and ft8_encode
            /** receive only, no transmit */
            val readout = "encoded codeword"
            val symbolSynthesis = 1
            val modulationIndex = 2
            val encodeSymbolIndex = 3
            fun render() { key(x) { } }
        """
        self.put(str(source), benign)
        self.assertEqual(check.ft8_receive_only(self.root), [])
        for addition in (
            "import dev.lodestone.companion.transport.RadioTransport",
            "import dev.lodestone.companion.transport.RadioTransport as T",
            "import dev.lodestone.companion.session.*",
            "dev . lodestone.companion.protocol.Opcodes",
            "import android.bluetooth.BluetoothGatt",
            "AudioTrack(0)",
            "val name = MODIFY_AUDIO_SETTINGS",
            "val PTT = 1",
            "ft8_encode()",
            'Class.forName("example")',
        ):
            with self.subTest(addition=addition):
                self.put(str(source), benign + addition)
                [problem] = check.ft8_receive_only(self.root)
                self.assertTrue(problem.startswith(str(source)))
        self.put(str(source), benign)
        reverse = check.COMPANION_PACKAGE / "transport/Example.kt"
        self.put(str(reverse), "import dev.lodestone.companion.ft8.Ft8Decoder")
        [problem] = check.ft8_receive_only(self.root)
        self.assertTrue(problem.startswith(str(reverse)))

    def test_ft8_manifest_boundary(self):
        manifest = "companion/app/src/main/AndroidManifest.xml"
        self.put(str(check.COMPANION_PACKAGE / "ft8/Decode.kt"), "val valid = true")
        for unexpected in ('<uses-permission a:name="android.permission.VIBRATE"/>', '<application><service/></application>'):
            with self.subTest(unexpected=unexpected):
                self.put(manifest, '<manifest xmlns:a="http://schemas.android.com/apk/res/android">' + unexpected + '</manifest>')
                [problem] = check.ft8_receive_only(self.root)
                self.assertTrue(problem.startswith(manifest))
        self.put(manifest, '<manifest xmlns:a="http://schemas.android.com/apk/res/android"><uses-permission a:name="android.permission.RECORD_AUDIO"/><uses-permission a:name="android.permission.ACCESS_COARSE_LOCATION"/><uses-permission a:name="android.permission.POST_NOTIFICATIONS"/></manifest>')
        self.assertEqual(check.ft8_receive_only(self.root), [])

    def test_ft8_credits_require_pins_and_headers(self):
        self.put("README.md", f"# Credits and licences\nft8_lib {check.FT8_PIN} MIT, kissfft BSD-3-Clause\n")
        self.put("THIRD-PARTY-LICENSES.md", check.FT8_MIT_COPYRIGHT + "\n" + check.FT8_BSD_COPYRIGHT)
        port = str(check.COMPANION_PACKAGE / "ft8/Decode.kt")
        self.put(port, f"// {check.FT8_MIT_COPYRIGHT}\n// SPDX-License-Identifier: MIT\n// Ported from ft8_lib at 9fec6ca.\n")
        self.assertEqual(check.ft8_credits(self.root), [])
        self.put(port, "package test")
        [problem] = check.ft8_credits(self.root)
        self.assertTrue(problem.startswith(port))

    def test_ft8_credits_check_the_test_tree_port(self):
        self.put("README.md", f"# Credits and licences\nft8_lib {check.FT8_PIN} MIT, kissfft BSD-3-Clause\n")
        self.put("THIRD-PARTY-LICENSES.md", check.FT8_MIT_COPYRIGHT + "\n" + check.FT8_BSD_COPYRIGHT)
        fixture = check.APP_TEST + "ft8/LdpcGeneratorFixture.kt"
        self.put(fixture, "package test\n")
        [problem] = check.ft8_credits(self.root)
        self.assertTrue(problem.startswith(fixture))

    def app_tree(self):
        repo = Path(check.__file__).resolve().parents[3]
        self.put("companion/LICENSE.md", (repo / "companion/LICENSE.md").read_text())
        self.put("NOTICE", (repo / "NOTICE").read_text())
        self.put("README.md", (repo / "README.md").read_text())
        self.put("THIRD-PARTY-LICENSES.md", (repo / "THIRD-PARTY-LICENSES.md").read_text())
        self.put(str(check.APP_MAIN + "ui/Own.kt"),
                 f"// {check.APP_MIT_COPYRIGHT}\n// SPDX-License-Identifier: MIT\npackage test\n")
        self.put(str(check.APP_MAIN + "protocol/VtScreen.kt"),
                 f"// SPDX-License-Identifier: {check.POLYFORM_SPDX}\n// Ported from Ferrite\npackage test\n")
        self.put(str(check.APP_MAIN + "rad950/Rad950Dsp.kt"),
                 f"// SPDX-License-Identifier: MIT\n// Copyright (c) 2018 Kārlis Goba\n// {check.URAD950_MIT_COPYRIGHT}\npackage test\n")
        self.put(str(check.APP_ORIGINS), "\n".join([
            "[[file]]",
            f'path = "{check.APP_MAIN}ui/Own.kt"',
            'verdict = "mit"',
            "",
            "[[file]]",
            f'path = "{check.APP_MAIN}protocol/VtScreen.kt"',
            'verdict = "polyform"',
            "",
            "[[file]]",
            f'path = "{check.APP_MAIN}rad950/Rad950Dsp.kt"',
            'verdict = "rad950"',
            "",
        ]))

    def test_app_licences_accept_matching_headers(self):
        self.app_tree()
        self.assertEqual(check.app_licences(self.root), [])

    def test_app_licences_reject_a_wrong_header(self):
        self.app_tree()
        own = str(check.APP_MAIN + "ui/Own.kt")
        self.put(own, f"// SPDX-License-Identifier: {check.POLYFORM_SPDX}\n// Ported from Ferrite\npackage test\n")
        problems = check.app_licences(self.root)
        self.assertTrue(problems and all(p.startswith(own) for p in problems), problems)

    def test_app_licences_require_the_exact_non_mit_list(self):
        self.app_tree()
        lic = self.root / "companion/LICENSE.md"
        body = lic.read_text().replace("- " + str(check.APP_MAIN + "ui/SatPointingView.kt") + "\n", "")
        lic.write_text(body)
        [problem] = check.app_licences(self.root)
        self.assertIn("exact list misses", problem)

    def test_app_licences_reject_an_extra_non_mit_path(self):
        self.app_tree()
        lic = self.root / "companion/LICENSE.md"
        body = lic.read_text().replace(
            "- " + str(check.APP_MAIN + "acars/AcarsDecoder.kt") + "\n",
            "- " + str(check.APP_MAIN + "acars/AcarsDecoder.kt") + "\n"
            "- " + str(check.APP_MAIN + "ui/Own.kt") + "\n",
        )
        lic.write_text(body)
        [problem] = check.app_licences(self.root)
        self.assertIn("unexpected", problem)

    def test_app_licences_reject_a_silent_upstream_port(self):
        self.app_tree()
        rel = str(check.APP_MAIN + "protocol/NewPort.kt")
        self.put(rel, f"// {check.APP_MIT_COPYRIGHT}\n// SPDX-License-Identifier: MIT\n"
                     "// Mirrors crates/ferrite-core/src/link.rs\npackage test\n")
        problems = check.app_licences(self.root)
        self.assertTrue(any("app-origins.toml row" in p for p in problems), problems)

    def test_app_licences_reject_a_table_row_that_disagrees(self):
        self.app_tree()
        table = self.root / check.APP_ORIGINS
        body = table.read_text().replace(
            f'path = "{check.APP_MAIN}protocol/VtScreen.kt"\nverdict = "polyform"',
            f'path = "{check.APP_MAIN}protocol/VtScreen.kt"\nverdict = "mit"',
        )
        table.write_text(body)
        problems = check.app_licences(self.root)
        self.assertTrue(any("says mit" in p for p in problems), problems)

    def test_app_licences_reject_origin_path_escape(self):
        with TemporaryDirectory() as parent:
            base = Path(parent)
            self.root = base / "case"
            self.root.mkdir()
            self.app_tree()
            outside = base / "outside-probe.kt"
            outside.write_text("// outside\n", encoding="utf-8")
            table = self.root / check.APP_ORIGINS
            for bad in ("../outside-probe.kt", str(outside), "..\\\\outside-probe.kt"):
                table.write_text(f'[[file]]\npath = "{bad}"\nverdict = "mit"\n', encoding="utf-8")
                problems = check.app_licences(self.root)
                self.assertTrue(
                    any("must be a relative path inside the repository" in p for p in problems),
                    (bad, problems),
                )

    def test_origin_path_escape_writes_nothing_in_the_shared_temp_parent(self):
        self.root = self.root / "case"
        probe = self.root.parent / "outside-probe.kt"
        self.test_app_licences_reject_origin_path_escape()
        self.assertFalse(probe.exists(), "the path-escape test wrote a file in the shared temp parent")

    def test_app_licences_reject_a_rad950_header_missing_the_upstream_copyright(self):
        self.app_tree()
        rel = str(check.APP_MAIN + "rad950/Rad950Dsp.kt")
        self.put(rel, "// SPDX-License-Identifier: MIT\n// Copyright (c) 2018 Kārlis Goba\npackage test\n")
        problems = check.app_licences(self.root)
        self.assertTrue(problems and all(p.startswith(rel) for p in problems), problems)

    def test_kotlin_code_only_scans_string_template_expressions(self):
        code = check.kotlin_code_only('val a = "${name ?: "b"} ${PTT}"\nval keep = 1\n')
        self.assertEqual(len('val a = "${name ?: "b"} ${PTT}"\nval keep = 1\n'), len(code))
        self.assertIn("name", code)
        self.assertIn("PTT", code)
        self.assertNotIn('"b"', code)
        self.assertIn("val keep = 1", code)
        self.assertNotIn("PTT", check.kotlin_code_only('val s = "PTT"\n'))
        self.assertIn("PTT", check.kotlin_code_only('val s = """${PTT}"""\n'))

    def test_ft8_receive_only_sees_through_string_templates(self):
        source = check.COMPANION_PACKAGE / "ft8/Decode.kt"
        self.put(str(source), 'val label = "${fallback ?: "text"} ${PTT}"\n')
        [problem] = check.ft8_receive_only(self.root)
        self.assertTrue(problem.startswith(str(source)))


class KeypadCodesTests(unittest.TestCase):
    def test_keypad_gate_runs_in_isolated_mode(self):
        command = [sys.executable, "-I", "-B", check.__file__, "source"]
        result = subprocess.run(command, capture_output=True, text=True, check=True)
        self.assertIn("PASS Live View keypad codes | 22 ordinary names match firmware", result.stdout)

    def test_ordinary_key_table_and_negative_cases(self):
        from keycodes import APP_TABLE, verify

        root = Path(__file__).resolve().parents[3]
        mapping = (root / "crates/ferrite-core/src/keys.rs").read_text()
        names = (root / "crates/ferrite-app/src/uistate.rs").read_text()
        table = (root / APP_TABLE).read_text()
        self.assertEqual(verify(mapping, names, table), [])
        for code in ["22", "24", "25", "26", "0x80"]:
            with self.subTest(code=code):
                self.assertTrue(verify(mapping, names, table.replace('21 to "HASH"', f'{code} to "HASH"')))
        self.assertTrue(verify(mapping.replace("m[6] = Some(Key::Menu);", "m[6] = None;"), names, table))
        self.assertTrue(verify(mapping, names, table.replace('6 to "MENU"', '6 to "SLOT"')))
        self.assertTrue(verify(mapping, names, table.replace("listOf(6, 3, 9, 2)", "listOf(24, 3, 9, 2)")))
