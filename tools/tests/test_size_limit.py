"""Exercise release packaging and cable preflight without opening a port."""
import os
from pathlib import Path
import re
import runpy
import struct
import subprocess
import sys
import tempfile
import unittest
from types import SimpleNamespace

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import btf
import ffw


def image(size):
    data = bytearray(size)
    struct.pack_into("<II", data, 0, btf.SRAM_END, btf.APP_BASE + 0x201)
    for offset in (btf.MODEL_OFF, btf.MODEL_OFF_BOOT):
        data[offset:offset + len(btf.MODEL_TAG)] = btf.MODEL_TAG
    return bytes(data)


class FirmwareSizeLimitTest(unittest.TestCase):
    def run_tool(self, tool, *args):
        return subprocess.run([sys.executable, "-B", TOOLS / tool, *args], capture_output=True, text=True)

    def assert_oversize(self, result):
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn("970,752", result.stderr)

    def test_raw_pack_and_dry_run_reject_one_byte_over_ceiling(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "radio.bin"
            packed = source.with_suffix(".btf")
            source.write_bytes(image(970_753))
            self.assert_oversize(self.run_tool("btf.py", "pack", source, packed))
            self.assertFalse(packed.exists())
            self.assert_oversize(self.run_tool("flash.py", "--dry-run", "-", source))

    def test_ffw_pack_and_check_reject_legacy_oversize_btf(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            source = directory / "legacy.btf"
            destination = source.with_suffix(".ffw")
            plain = image(960 * 1024)
            # A legacy zero-key BTF, independent of the current packer's validation.
            encoded = plain[:btf.KEY_OFF] + bytes(btf.BLOCK) + plain[btf.KEY_OFF:]
            source.write_bytes(encoded)
            self.assert_oversize(self.run_tool("ffw.py", "pack", destination, "--btf", source,
                                               "--kind", "rx", "--build", "test", "--version", "0.1.0"))
            self.assertFalse(destination.exists())
            manifest = ffw.make_manifest(encoded, [], "rx", "test", "0.1.0")
            manifest["files"][0]["max"] = len(encoded)
            ffw.write(str(destination), manifest, {"firmware.btf": encoded})
            self.assert_oversize(self.run_tool("ffw.py", "check", destination, "--dev-unsigned"))
            self.assert_oversize(self.run_tool("flash.py", "--dry-run", "--dev-unsigned", "-", destination))

            installer = runpy.run_path(str(TOOLS / "lodestone/lodestone-install.py"))

            def run_dry(command):
                self.assertIn("--dry-run", command)
                result = subprocess.run(command, capture_output=True, text=True)
                self.assert_oversize(result)
                return result.returncode, result.stdout

            def port_must_not_be_selected():
                self.fail("installer tried to select a cable before refusing the image")

            wizard = installer["Installer"](SimpleNamespace(dry_run=False), run=run_dry,
                                              ports=port_must_not_be_selected, say=lambda _: None)
            wizard.backup = str(directory)
            wizard.image = str(destination)
            with self.assertRaisesRegex(installer["Stop"], "nothing was flashed"):
                wizard.step_flash()

    def test_raw_pack_accepts_the_exact_ceiling(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "radio.bin"
            packed = source.with_suffix(".btf")
            source.write_bytes(image(970_752))
            result = self.run_tool("btf.py", "pack", source, packed)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(970_752, len(btf.unpack(packed.read_bytes())[0]))

    def test_limit_is_the_marker_sector(self):
        # The ceiling is exactly the stock marker sector: APP_BASE + APP_MAX == MARKER_ADDR.
        self.assertEqual(btf.APP_MAX, 970_752)
        self.assertEqual(btf.APP_BASE + btf.APP_MAX, btf.MARKER_ADDR)

    def test_check_image_at_the_ceiling_passes_and_one_byte_over_fails(self):
        self.assertEqual(btf.check_image(image(970_752)), [])
        errs = btf.check_image(image(970_753))
        self.assertEqual(len(errs), 1)
        self.assertIn("970,752", errs[0])

    def test_flash_dry_run_accepts_the_exact_ceiling(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "radio.bin"
            source.write_bytes(image(970_752))
            result = self.run_tool("flash.py", "--dry-run", "-", source)
            self.assertEqual(0, result.returncode, result.stderr)

    def test_ffw_limit_is_the_app_limit_plus_one_block(self):
        self.assertEqual(ffw.BTF_MAX, btf.APP_MAX + btf.BLOCK)

    def test_ffw_bundle_accepts_the_exact_ceiling(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            source = directory / "radio.btf"
            source.write_bytes(btf.pack(image(970_752)))
            destination = source.with_suffix(".ffw")
            result = self.run_tool("ffw.py", "pack", destination, "--btf", source,
                                   "--kind", "rx", "--build", "test", "--version", "0.1.0")
            self.assertEqual(0, result.returncode, result.stderr)

    def test_ffw_bundle_refuses_one_byte_over_the_ceiling(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            source = directory / "radio.btf"
            plain = image(970_753)
            source.write_bytes(plain[:btf.KEY_OFF] + bytes(btf.BLOCK) + plain[btf.KEY_OFF:])
            destination = source.with_suffix(".ffw")
            result = self.run_tool("ffw.py", "pack", destination, "--btf", source,
                                   "--kind", "rx", "--build", "test", "--version", "0.1.0")
            self.assert_oversize(result)


class CheckScriptTests(unittest.TestCase):
    """The checks/ unit tests must be runnable, and the gate must run them.

    tools/lodestone/checks/test_check.py does `import check`, so it needs its own directory on
    sys.path; run from the repository root it fails with ModuleNotFoundError and the gate never
    runs it at all (just test discovers tools/tests, and run-all.sh runs check.py, not the tests).
    """

    ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    CHECKS = os.path.join(ROOT, "tools", "lodestone", "checks")

    def _run(self, args):
        env = dict(os.environ, SIZE_LIMIT_CHILD="1")
        return subprocess.run(
            [sys.executable, "-I", *args], cwd=self.ROOT, env=env,
            capture_output=True, text=True, timeout=600,
        )

    def test_the_checks_unit_tests_are_runnable_from_the_repository_root(self):
        """A documented invocation that works: the checks directory on PYTHONPATH."""
        result = self._run(["-c", "import sys, unittest; sys.path.insert(0, "
                                   "'tools/lodestone/checks'); import test_check; "
                                   "unittest.TextTestRunner(verbosity=0).run("
                                   "unittest.defaultTestLoader.loadTestsFromModule(test_check))"])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("FAILED", result.stderr)

    def test_the_gate_runs_the_checks_unit_tests(self):
        """The gate's just-test step must discover tools/lodestone/checks, not only tools/tests."""
        justfile = os.path.join(self.ROOT, "justfile")
        with open(justfile, encoding="utf-8") as handle:
            text = handle.read()
        self.assertIn("tools/lodestone/checks", text,
                      "just test must discover the checks unit tests")

    def test_running_this_file_as_a_script_runs_every_test_in_it(self):
        """`python3 tools/tests/test_size_limit.py` must run CheckScriptTests too.

        unittest.main() has to come after every class in the file: a __main__ block above a
        class executes before that class exists, so the script form silently runs a smaller
        suite than `unittest discover` does. That is how this file's own new class was skipped.
        """
        # The child process runs this same test; mark the environment so it stops there.
        if os.environ.get("SIZE_LIMIT_CHILD"):
            self.skipTest("child run of the same test")
        result = self._run(["tools/tests/test_size_limit.py"])
        self.assertEqual(result.returncode, 0, result.stderr)
        discovered = self._run(["-m", "unittest", "discover", "-q", "-s", "tools/tests",
                                "-p", "test_size_limit.py"])
        self.assertEqual(discovered.returncode, 0, discovered.stderr)
        script_ran = int(re.search(r"^Ran (\d+) tests", result.stderr, re.M).group(1))
        discovered_ran = int(re.search(r"^Ran (\d+) tests", discovered.stderr, re.M).group(1))
        self.assertEqual(script_ran, discovered_ran,
                         f"the script form ran {script_ran} tests but discovery runs "
                         f"{discovered_ran}; a class sits above unittest.main()")
        self.assertGreaterEqual(script_ran, 2,
                                "the script form must run every class in the file")


if __name__ == "__main__":
    unittest.main()
