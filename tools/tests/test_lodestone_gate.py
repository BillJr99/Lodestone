"""The landing gate (tools/lodestone/gate.sh), the release build's commit checks, slowcheck's allowlists and the
no-.git paths of sizelog.py and buildreport.py.

    python3 -m unittest discover -s tools/tests"""
import importlib.util
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SHA40 = "0123456789abcdef0123456789abcdef01234567"
SIZE_STEPS = "nextest venv build-rx size-rx slowcheck-rx build-tx size-tx slowcheck-tx check-source".split()
BASE_STEPS = SIZE_STEPS + "build-bringup build-tx-stack analyzer-sha tx-stack-analyzer tx-stack-gate".split()
FULL_STEPS = BASE_STEPS + ["just-test", "bench-term-golden", "just-lint", "companion-tests"] + "ci-bench-tests ci-doctests ci-clippy-bench ci-fw-clippy ci-fw-link ci-cable-recovery ci-no-fmt".split()


def load(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class DirectRunTest(unittest.TestCase):
    def test_script_exposes_documentation_checks(self):
        result = subprocess.run([sys.executable, __file__, "DocumentationCoverageTest"],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)


class GateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.work = self.tmp.name
        self.ev = os.path.join(self.work, "gate-evidence")
        os.makedirs(self.ev)
        self.status = os.path.join(self.ev, "status.txt")

    def tearDown(self):
        self.tmp.cleanup()

    def gate(self, *args, begin_only=False):
        env = dict(os.environ, GATE_WORK=self.work, GATE_EVIDENCE=self.ev)
        if begin_only:
            env["GATE_BEGIN_ONLY"] = "1"
        return subprocess.run(["bash", os.path.join(ROOT, "tools/lodestone/gate.sh"), *args],
                              capture_output=True, text=True, env=env)

    def seed(self, steps):
        with open(self.status, "w") as f:
            for s in steps:
                f.write(f"{s} rc=0\n")

    def test_stale_status_lines_do_not_count(self):  # H1
        self.seed(FULL_STEPS)
        with open(os.path.join(self.work, "merge-revision.txt"), "w") as f:
            f.write(SHA40 + "\n")
        self.assertEqual(self.gate("full", begin_only=True).returncode, 0)
        self.assertEqual(open(self.status).read(), "", "the start of a run empties status.txt")
        self.assertEqual(self.gate("--verdict", "full").returncode, 1)

    def test_required_steps_per_mode(self):  # H2
        for steps, passes in ((SIZE_STEPS, ["size"]), (BASE_STEPS, ["size", "base"]), (FULL_STEPS, ["size", "base", "full"])):
            self.seed(steps)
            for mode in ("size", "base", "full"):
                self.assertEqual(self.gate("--verdict", mode).returncode, 0 if mode in passes else 1, (len(steps), mode))

    def test_one_failed_step_fails_the_verdict(self):
        self.seed([s for s in SIZE_STEPS if s != "slowcheck-rx"])
        with open(self.status, "a") as f:
            f.write("slowcheck-rx rc=1 (slowcheck: FAILED)\n")
        r = self.gate("--verdict", "size")
        self.assertEqual(r.returncode, 1)
        self.assertIn("slowcheck-rx", r.stderr)

    def test_bringup_and_bench_golden_must_pass(self):
        for steps, mode, check in (
            (BASE_STEPS, "base", "build-bringup"),
            (FULL_STEPS, "full", "bench-term-golden"),
            (FULL_STEPS, "full", "companion-tests"),
        ):
            with self.subTest(mode=mode, check=check):
                self.seed([step for step in steps if step != check])
                with open(self.status, "a") as f:
                    f.write(f"{check} rc=1\n")
                result = self.gate("--verdict", mode)
                self.assertEqual(result.returncode, 1)
                self.assertIn(check, result.stderr)

    def steps(self, *args):
        r = self.gate("--steps", *args)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout.split()

    def test_parts_cover_full_exactly(self):
        full, fw, host = self.steps("full"), self.steps("full", "--part", "fw"), self.steps("full", "--part", "host")
        self.assertEqual(sorted(full), sorted(FULL_STEPS))
        self.assertEqual(self.steps("full", "--part", "all"), full)
        self.assertEqual(set(fw) | set(host), set(full), "the parts together must check every full step")
        self.assertEqual(set(fw) & set(host), {"nextest", "venv"}, "only the prep steps run in both parts")
        self.assertIn("companion-tests", fw)
        self.assertIn("just-test", host)
        self.assertIn("just-lint", fw)

    def test_part_verdicts(self):
        fw, host = self.steps("full", "--part", "fw"), self.steps("full", "--part", "host")
        for seeded, passes in ((fw, ["fw"]), (host, ["host"]), (FULL_STEPS, ["fw", "host", "all"])):
            self.seed(seeded)
            for part in ("fw", "host", "all"):
                self.assertEqual(self.gate("--verdict", "full", "--part", part).returncode,
                                 0 if part in passes else 1, (len(seeded), part))

    def test_part_needs_full_and_a_known_name(self):
        for args in (("size", "--part", "fw"), ("base", "--part", "host"), ("full", "--part", "lint"), ("full", "--part")):
            self.assertEqual(self.gate(*args).returncode, 2, args)
            self.assertEqual(self.gate("--verdict", *args).returncode, 2, args)

    def test_slices_cover_fw_exactly(self):
        fw = self.steps("full", "--part", "fw")
        images = self.steps("full", "--part", "fw", "--slice", "images")
        extras = self.steps("full", "--part", "fw", "--slice", "extras")
        companion = self.steps("full", "--part", "fw", "--slice", "companion")
        self.assertEqual(set(images) | set(extras) | set(companion), set(fw))
        self.assertEqual(set(images) & set(extras), {"nextest", "venv"})
        self.assertFalse(set(images) & set(companion))
        self.assertFalse(set(extras) & set(companion))
        self.assertEqual(self.steps("full", "--part", "fw", "--slice", "all"), fw)
        self.assertIn("companion-tests", companion)
        self.assertIn("ci-bench-tests", extras)
        self.assertIn("ci-fw-link", images)

    def test_slice_verdict_checks_only_its_steps(self):
        images = self.steps("full", "--part", "fw", "--slice", "images")
        self.seed(images)
        self.assertEqual(self.gate("--verdict", "full", "--part", "fw", "--slice", "images").returncode, 0)
        self.assertEqual(self.gate("--verdict", "full", "--part", "fw").returncode, 1)

    def test_slice_needs_full_fw(self):
        for args in (("full", "--slice", "images"), ("full", "--part", "host", "--slice", "extras"),
                     ("full", "--part", "fw", "--slice", "lint"), ("size", "--part", "fw", "--slice", "images")):
            self.assertEqual(self.gate("--steps", *args).returncode, 2, args)

    def _summary(self, root, rows):
        for slice_, lines in rows.items():
            d = os.path.join(root, "gate-evidence-fw-" + slice_)
            os.makedirs(d)
            with open(os.path.join(d, "status.txt"), "w") as f:
                f.write("\n".join(lines) + "\n")
        return subprocess.run([sys.executable, os.path.join(ROOT, "tools/lodestone/gate_summary.py"), root],
                              capture_output=True, text=True)

    def test_summary_accepts_the_three_slices(self):
        images = self.steps("full", "--part", "fw", "--slice", "images")
        extras = self.steps("full", "--part", "fw", "--slice", "extras")
        companion = self.steps("full", "--part", "fw", "--slice", "companion")
        def line(step):
            if step == "companion-tests":
                return "companion-tests rc=0 (== unit tests: 12 run, 0 failed, 0 errors, 0 skipped)"
            if step == "ci-bench-tests":
                return "ci-bench-tests rc=0 (40 passed)"
            if step == "ci-doctests":
                return "ci-doctests rc=0 (7 passed)"
            return step + " rc=0"
        with tempfile.TemporaryDirectory() as td:
            result = self._summary(td, {
                "images": [line(s) for s in images],
                "extras": [line(s) for s in extras],
                "companion": [line(s) for s in companion],
            })
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("TESTS companion=12 bench=40 doctests=7", result.stdout)
        self.assertIn("CHECKS ", result.stdout)

    def test_summary_allows_zero_rust_doctests(self):
        # Doc fences in this tree are ```text. cargo test --doc exits 0 with 0 passed.
        images = self.steps("full", "--part", "fw", "--slice", "images")
        extras = self.steps("full", "--part", "fw", "--slice", "extras")
        companion = self.steps("full", "--part", "fw", "--slice", "companion")

        def line(step):
            if step == "companion-tests":
                return "companion-tests rc=0 (== unit tests: 12 run, 0 failed, 0 errors, 0 skipped)"
            if step == "ci-bench-tests":
                return "ci-bench-tests rc=0 (40 passed)"
            if step == "ci-doctests":
                return "ci-doctests rc=0 (0 passed)"
            return step + " rc=0"

        with tempfile.TemporaryDirectory() as td:
            result = self._summary(td, {
                "images": [line(s) for s in images],
                "extras": [line(s) for s in extras],
                "companion": [line(s) for s in companion],
            })
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("TESTS companion=12 bench=40 doctests=0", result.stdout)
        bare = [line(s) for s in extras]
        bare[bare.index("ci-doctests rc=0 (0 passed)")] = "ci-doctests rc=0"
        with tempfile.TemporaryDirectory() as td:
            missing = self._summary(td, {
                "images": [line(s) for s in images],
                "extras": bare,
                "companion": [line(s) for s in companion],
            })
        self.assertEqual(missing.returncode, 1, missing.stdout)
        self.assertIn("ci-doctests: missing count", missing.stdout)

    def test_summary_fails_on_a_missing_slice_a_shared_step_or_zero_tests(self):
        images = self.steps("full", "--part", "fw", "--slice", "images")
        extras = self.steps("full", "--part", "fw", "--slice", "extras")
        companion = [s + " rc=0" for s in self.steps("full", "--part", "fw", "--slice", "companion")]
        companion[0] = "companion-tests rc=0 (== unit tests: 0 run, 0 failed, 0 errors, 0 skipped)"
        with tempfile.TemporaryDirectory() as td:
            missing = self._summary(td, {"images": [s + " rc=0" for s in images],
                                          "extras": [s + " rc=0" for s in extras]})
        self.assertEqual(missing.returncode, 1, missing.stdout)
        self.assertIn("slice companion uploaded no status.txt", missing.stdout)
        shared = [s + " rc=0" for s in extras] + ["build-rx rc=0"]
        with tempfile.TemporaryDirectory() as td:
            twice = self._summary(td, {
                "images": [s + " rc=0" for s in images],
                "extras": shared,
                "companion": ["companion-tests rc=0 (== unit tests: 3 run, 0 failed, 0 errors, 0 skipped)"],
            })
        self.assertEqual(twice.returncode, 1, twice.stdout)
        self.assertIn("build-rx passed in images and extras", twice.stdout)
        with tempfile.TemporaryDirectory() as td:
            zero = self._summary(td, {
                "images": [s + " rc=0" for s in images],
                "extras": [s + " rc=0" for s in extras],
                "companion": companion,
            })
        self.assertEqual(zero.returncode, 1, zero.stdout)
        self.assertIn("0 run", zero.stdout)

    def test_commit_must_be_known(self):  # M1
        for text in (None, "", "unknown\n", "0123456\n", SHA40.upper() + "\n"):
            p = os.path.join(self.work, "merge-revision.txt")
            if os.path.exists(p):
                os.remove(p)
            if text is not None:
                with open(p, "w") as f:
                    f.write(text)
            r = self.gate("size", begin_only=True)
            self.assertEqual(r.returncode, 2, text)
            self.assertIn("merge-revision.txt", r.stderr)

    def test_unknown_mode(self):
        self.assertEqual(self.gate("everything").returncode, 2)

    def test_bench_scan_runs_before_kotlin_caches_exist(self):
        script = Path(ROOT, "tools/lodestone/gate.sh").read_text()
        commands = [line.strip() for line in script.splitlines()]
        bench = next(i for i, line in enumerate(commands) if '>"$E/ci-bench-tests.log"' in line)
        self.assertLess(bench, commands.index("companion_tests"))

    def test_companion_failures_saved(self):
        # lode-gate-test-names: a fake results dir with one failure must produce
        # companion-failures.txt (class, method, first assertion line), copied
        # XMLs, and lines in companion.log; a clean run writes no failures file.
        with tempfile.TemporaryDirectory() as td:
            results = os.path.join(td, "companion/app/build/test-results/testDebugUnitTest")
            os.makedirs(results)
            failing = os.path.join(results, "TEST-dev.lodestone.companion.bridge.AppViewModelBridgeTest.xml")
            with open(failing, "w") as f:
                f.write('<?xml version="1.0" encoding="UTF-8"?>\n'
                        '<testsuite name="dev.lodestone.companion.bridge.AppViewModelBridgeTest" tests="1" failures="1" errors="0">\n'
                        '  <testcase name="modeChangeDropsAPartialCatRead" classname="dev.lodestone.companion.bridge.AppViewModelBridgeTest" time="0.1">\n'
                        '    <failure message="expected true" type="java.lang.AssertionError">java.lang.AssertionError: expected true\n'
                        '      at dev.lodestone.companion.bridge.AppViewModelBridgeTest.modeChangeDropsAPartialCatRead(AppViewModelBridgeTest.kt:42)\n'
                        '    </failure>\n'
                        '  </testcase>\n'
                        '</testsuite>\n')
            log = os.path.join(td, "companion.log")
            with open(log, "w") as f:
                f.write("518 tests completed, 1 failed\n")
            script = os.path.join(ROOT, "tools/lodestone/companion-failures.py")
            r = subprocess.run([sys.executable, script, "--results", results, "--log", log, "--evidence", td],
                                capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            failures = os.path.join(td, "companion-failures.txt")
            self.assertTrue(os.path.exists(failures))
            body = open(failures).read()
            self.assertIn("AppViewModelBridgeTest", body)
            self.assertIn("modeChangeDropsAPartialCatRead", body)
            self.assertIn("expected true", body)
            self.assertIn("modeChangeDropsAPartialCatRead", open(log).read())
            self.assertTrue(os.path.exists(os.path.join(td, "companion-test-results", "TEST-dev.lodestone.companion.bridge.AppViewModelBridgeTest.xml")))
            # Clean run: no failures file.
            clean = os.path.join(td, "clean")
            os.makedirs(clean)
            with open(os.path.join(clean, "TEST-ok.xml"), "w") as f:
                f.write('<testsuite name="ok" tests="1" failures="0" errors="0">\n</testsuite>\n')
            r2 = subprocess.run([sys.executable, script, "--results", clean, "--log", log, "--evidence", td],
                                 capture_output=True, text=True)
            self.assertEqual(r2.returncode, 0, r2.stderr)
            self.assertFalse(os.path.exists(failures))
            self.assertFalse(os.path.exists(os.path.join(td, "companion-test-results")))  # no stale XMLs

    def test_store_wait_keeps_the_outer_frames(self):
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")
        # The longer flash path reaches the same pause. A separate leaf never polls.
        calls = {"work": {"pause", "flash", "leaf"}, "flash": {"pause"},
                 "pause": {"poll"}, "poll": {"executor"}}
        frames = dict(work=8, flash=32, pause=16, poll=24, executor=16, leaf=128)

        def bound(store):
            return analyzer.thread_bound(calls, frames, "work", "pause", "poll",
                                         "executor", 40 + 24 + 16 + 200, store)

        # Ordinary task 280, store alone 176, nested task 336.
        self.assertEqual(bound(176), 336)
        self.assertEqual(bound(400), 400)
        for caller in ("work", "pause", "poll"):
            with self.subTest(caller=caller), self.assertRaises(RuntimeError):
                original = calls.pop(caller)
                try:
                    bound(176)
                finally:
                    calls[caller] = original

    def test_store_halfword_table_after_literal(self):
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")
        # PC for the branch is 12. ADDW puts the table at 16, after a literal.
        code = [(0, "cmp", "r2, #1"), (2, "bhi", "16"), (4, "addw", "r1, pc, #8"),
                (8, "tbh", "[r1, r2, lsl #1]"), (20, "bx", "lr"), (22, "bx", "lr")]

        def unsupported(table):
            result = analyzer.propagate_thumb_targets(0, 24, code, {}, lambda pc: pc,
                                                     bytes(16) + bytes(table))
            return result["unsupported_sites"]

        self.assertFalse(unsupported([4, 0, 5, 0]))
        self.assertTrue(unsupported([4, 0, 6, 0]))  # outside the function
        self.assertTrue(unsupported([4, 0]))  # truncated
        code[2] = (4, "addw", "r3, pc, #8")
        self.assertTrue(unsupported([4, 0, 5, 0]))  # wrong base register

    def test_store_halfword_table_guard_with_an_unrelated_branch_before_it(self):
        """TX image, ferrite::store::work: the guard's cmp sits behind an unrelated b.n.

        LLVM laid the jump table's own block out before an earlier case's tail branch, so
        walking back from the tbh meets `b.n` before the `cmp`/`bhi` pair. The guard is still
        a real one; the scan must not give up on it.
        """
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")
        # The function runs 0..48. cmp r2,#52 at 2, bhi to 44 (inside the function), then an
        # unrelated earlier-tail branch, then addw + tbh at 12.
        # The exact shape from the TX image (ferrite::store::work's job-kind table at
        # 0x080bba8e): an earlier case's tail branch first, then this table's own cmp/guard pair,
        # then a 4-byte addw immediately followed by the tbh, then a 2-byte nop in the delay slot,
        # then the table itself.
        code = [(0, "b.n", "40"), (2, "movs", "r0, #0"), (4, "ldr", "r2, [sp, #36]"),
                (6, "movs", "r0, #0"), (8, "cmp", "r2, #2"), (10, "bhi.w", "40"),
                (14, "addw", "r1, pc, #12"), (18, "tbh", "[r1, r2, lsl #1]"),
                (20, "nop", ""), (40, "bx", "lr")]
        # tbh at 18 -> table = (18 & ~3) + 12 = 28: the code aligns the tbh's own PC.
        image = bytearray(64)
        struct.pack_into("<HHH", image, 28, 9, 9, 9)   # halfword v branches to 18 + 4 + 2v = 40

        def unsupported():
            result = analyzer.propagate_thumb_targets(0, 48, code, {}, lambda pc: pc, bytes(image))
            return result["unsupported_sites"]

        self.assertFalse(unsupported(), "the guard and bound are still there")

        # Red guards: each of these must stay unsupported.
        def run(src, img=None):
            return analyzer.propagate_thumb_targets(0, 48, src, {}, lambda pc: pc,
                                                    bytes(img if img is not None else image))["unsupported_sites"]

        broken = list(code); broken[4] = (8, "movs", "r0, #1")     # the cmp is gone: no bound
        self.assertTrue(run(broken), "no cmp: unsupported")

        broken = list(code); broken[4] = (8, "cmp", "r3, #2")      # cmp on another register
        self.assertTrue(run(broken), "cmp on a different register: unsupported")

        broken = list(code); broken[4] = (8, "beq", "40")          # conditional, but not an out-of-range guard
        self.assertTrue(run(broken), "guard branch replaced by another conditional: unsupported")

        # A guard whose target stays inside the run is not an out-of-range guard at all.
        broken = list(code); broken[5] = (10, "beq", "40")
        self.assertTrue(run(broken), "a conditional that is not the out-of-range guard: unsupported")
        # And with the guard gone the [rB, rI] form has no fallback: it must stay unsupported.
        broken = list(code); broken[5] = (10, "b.n", "40")
        self.assertTrue(run(broken), "no guard and no fallback for the register form: unsupported")

        broken = list(code)
        broken.insert(7, (20, "nop", ""))            # a harmless instruction after the addw
        self.assertTrue(run(broken), "base register overwritten before the tbh: unsupported")

        broken = list(code)
        broken.insert(7, (20, "mov", "r2, r4"))   # index register written after the addw
        self.assertTrue(run(broken), "index register overwritten before the tbh: unsupported")

        # An entry outside the function stays unsupported.
        bad = bytearray(image)
        struct.pack_into("<HHH", bad, 28, 9, 9, 200)               # 18 + 4 + 2*200 = 422
        self.assertTrue(run(code, bad), "a table entry outside the function: unsupported")

        # A truncated table stays unsupported.
        self.assertTrue(run(code, bytearray(64)), "truncated table: unsupported")

    def test_decoded_instruction_inside_a_table_range_is_unsupported(self):
        """The cap is a decoded instruction: a table that runs over one cannot resolve."""
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")
        # Table at (18 & ~3) + 12 = 28; the next decoded instruction after it is at 30, so the pool
        # ends there and even one halfword does not fit.
        code = [(2, "ldr", "r2, [sp, #36]"), (4, "cmp", "r2, #2"), (6, "bhi.w", "40"),
                (10, "addw", "r1, pc, #12"), (14, "tbh", "[r1, r2, lsl #1]"), (30, "bx", "lr")]
        image = bytearray(64)
        struct.pack_into("<HHH", image, 28, 9, 9, 9)
        r = analyzer.propagate_thumb_targets(0, 48, code, {}, lambda pc: pc, bytes(image))
        self.assertTrue(r["unsupported_sites"], "table running into a decoded instruction: unsupported")

    def test_pc_form_without_guard_or_literal_matches_origin_master(self):
        """No guard and no literal above: origin/master refused it, and this version still must."""
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")
        # [pc, r0, lsl #1] takes table = pc + 4; the next decoded instruction right after is the
        # cap, so there is no room for entries at all.
        code = [(0, "tbh", "[pc, r0, lsl #1]"), (4, "bx", "lr")]
        image = bytearray(32)
        struct.pack_into("<HHH", image, 4, 9, 9, 9)
        r = analyzer.propagate_thumb_targets(0, 8, code, {}, lambda pc: pc, bytes(image))
        self.assertTrue(r["unsupported_sites"], "no guard, no literal, next instruction caps: unsupported")

    def test_tbb_tables_are_unaffected_by_the_register_form_fix(self):
        """A tbb table answers the same way as origin/master did, in both directions.

        The register-form fix only moves the cap for [rB, rI] tables; a [pc, r0] table's cap was
        `nxt_pc` before and is `after`, which is the same address whenever the next instruction
        is past the table.
        """
        analyzer = load(Path(ROOT) / "tools/lodestone/analyze_tx_stack.py", "analyzer")

        # No room: the next decoded instruction starts where the table would begin.
        code = [(0, "tbb", "[pc, r0]"), (4, "bx", "lr")]
        image = bytearray(32)
        struct.pack_into("<BBBB", image, 4, 1, 0, 0, 0)
        self.assertTrue(
            analyzer.propagate_thumb_targets(0, 8, code, {}, lambda pc: pc, bytes(image))["unsupported_sites"],
            "no room: unsupported, as origin/master")

        # The cap is the next decoded instruction even when a literal sits further on, so the
        # entry has no room and stays unsupported exactly as origin/master's nxt_pc did.
        code = [(0, "tbb", "[pc, r0]"), (8, "bx", "lr"), (64, "ldr", "r3, [pc, #0] @ (68)")]
        image = bytearray(96)
        struct.pack_into("<BBBB", image, 4, 2, 0, 0, 0)
        self.assertTrue(
            analyzer.propagate_thumb_targets(0, 12, code, {}, lambda pc: pc, bytes(image))["unsupported_sites"],
            "next instruction caps: unsupported, as origin/master")

    def test_analyzer_is_in_the_repo(self):  # M2
        import hashlib
        tools = Path(ROOT) / "tools/lodestone"
        h = hashlib.sha256((tools / "analyze_tx_stack.py").read_bytes()).hexdigest()
        self.assertEqual(h, "55f1d693f7489ad7d8f924adc44ba20b6853f580b38b8d9833d37ec4ba35c255")
        self.assertIn(h, (tools / "gate.sh").read_text())

    def test_public_bound_files_have_no_internal_tool_or_personal_names(self):  # H1
        files = (
            ".github/workflows/ci.yml",
            ".gitignore",
            "CHANGES-LODESTONE.md",
            "DEVELOPING.md",
            "README.md",
            "TODO.md",
            "docs/lodestone/AUDIO-DMA-BENCH.md",
            "docs/lodestone/HANDOFF.md",
            "docs/lodestone/PLAN.md",
            "firmware/src/tasks/gps.rs",
            "tools/lodestone/gate.sh",
            "tools/lodestone/m0-baseline.sh",
        )
        for rel in files:
            text = open(os.path.join(ROOT, rel)).read()
            self.assertNotRegex(text, r"bill-", rel)
            self.assertNotRegex(text, r"\bBill\b", rel)

    def test_gate_links_every_shipped_image(self):  # tx-bench once overflowed unseen: clippy does not link
        source = open(os.path.join(ROOT, "tools/lodestone/gate.sh")).read()
        start = source.index("ci-fw-link.log")
        block = source[source.rindex("for f in", 0, start):start]
        for feat in ("--features=tx", "--features=tx-bench", "--features=bench"):
            self.assertIn(feat, block)
        self.assertIn('cargo fw --locked "$f"', block)
        manifest = open(os.path.join(ROOT, "firmware/Cargo.toml")).read()
        self.assertRegex(manifest, r'tx-bench = \[[^\]]*"bench-core"')

    def test_gate_checks_the_cable_recovery_report_in_both_bench_images(self):
        read = lambda rel: open(os.path.join(ROOT, rel)).read()
        self.assertIn('bash tools/lodestone/test-cable-recovery-bench.sh', read("tools/lodestone/gate.sh"))
        script = read("tools/lodestone/test-cable-recovery-bench.sh")
        for build in ('"fw-bringup"', '"fw --features tx-bench"'):
            self.assertIn(build, script)
        # tx-bench and bring-up carry bench-core, not bench: the report must hang on the one both have.
        ui = read("firmware/src/tasks/ui.rs")
        gate = ui[:ui.index('"cable-recovery: flash_bytes=')].rindex("#[cfg(feature = ")
        self.assertTrue(ui[gate:].startswith('#[cfg(feature = "bench-core")]'))

    def test_drawing_profile_prints_only_where_it_is_built(self):
        ui = open(os.path.join(ROOT, "firmware/src/tasks/ui.rs")).read()
        gate = ui[:ui.index('"  prof /10ms:')].rindex("#[cfg(feature = ")
        self.assertTrue(ui[gate:].startswith('#[cfg(feature = "bench")]'))

    def test_ci_no_fmt_fails_when_llvm_nm_is_missing(self):  # M1
        source = open(os.path.join(ROOT, "tools/lodestone/gate.sh")).read()
        start = source.index("  cargo fw --locked >\"$E/ci-no-fmt-build.log\" 2>&1 && {")
        end = source.index("  status \"ci-no-fmt rc=$?\"", start)
        block = source[start:end]
        with tempfile.TemporaryDirectory() as t:
            bin_ = os.path.join(t, "bin")
            os.makedirs(bin_)
            cargo = os.path.join(bin_, "cargo")
            with open(cargo, "w") as f:
                f.write("#!/usr/bin/env bash\nexit 0\n")
            os.chmod(cargo, 0o755)
            rustc = os.path.join(bin_, "rustc")
            with open(rustc, "w") as f:
                f.write("#!/usr/bin/env bash\n"
                        "if [ \"$1\" = \"--print\" ]; then echo " + os.path.join(t, "sysroot") + "\n"
                        "else echo host\nfi\n")
            os.chmod(rustc, 0o755)
            elf = os.path.join(t, "ferrite")
            open(elf, "w").write("")
            ev = os.path.join(t, "ev")
            os.makedirs(ev)
            env = dict(os.environ, PATH=bin_ + os.pathsep + os.environ["PATH"], elf=elf, E=ev)
            r = subprocess.run(["bash", "-c", block], capture_output=True, text=True, env=env)
            self.assertNotEqual(r.returncode, 0, r.stdout + r.stderr)


class ReleaseBuildCommitTest(unittest.TestCase):
    def run_rb(self, **env):
        with tempfile.TemporaryDirectory() as t:  # a copy without .git
            os.makedirs(os.path.join(t, "tools/lodestone"))
            shutil.copy(os.path.join(ROOT, "tools/lodestone/release-build.sh"), os.path.join(t, "tools/lodestone"))
            with open(os.path.join(t, "LODESTONE_VERSION"), "w") as f:
                f.write("9.9.9\n")
            e = {k: v for k, v in os.environ.items() if k not in ("FERRITE_COMMIT", "SOURCE_COMMIT")}
            e.update(env, GIT_CEILING_DIRECTORIES=os.path.dirname(t))
            return subprocess.run(["bash", os.path.join(t, "tools/lodestone/release-build.sh"), "--no-companion"],
                                  capture_output=True, text=True, env=e, cwd=t)

    def test_no_git_needs_both_commits(self):  # M4
        for env in ({}, {"FERRITE_COMMIT": "0123456"}, {"SOURCE_COMMIT": SHA40},
                    {"FERRITE_COMMIT": "unknown", "SOURCE_COMMIT": SHA40},
                    {"FERRITE_COMMIT": "0123456", "SOURCE_COMMIT": "0123456"},
                    {"FERRITE_COMMIT": "0123456", "SOURCE_COMMIT": "f" * 40}):
            r = self.run_rb(**env)
            self.assertEqual(r.returncode, 2, env)
            self.assertIn("COMMIT", r.stderr)

    def test_good_commits_pass_the_check(self):
        r = self.run_rb(FERRITE_COMMIT="0123456", SOURCE_COMMIT=SHA40)
        self.assertNotIn("COMMIT", r.stderr)  # it goes on to the next step, which this copy cannot run


class SlowcheckEntriesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.sc = load(os.path.join(ROOT, "tools/slowcheck.py"), "slowcheck_under_test")

    def allowed(self, names, size):
        import re
        return any((z is None or z[0] <= size <= z[1]) and any(re.search(p, n) for n in names)
                   for p, z, _ in self.sc.SLOW_TABLES)

    def test_morse_is_allowed_by_name(self):
        self.assertTrue(self.allowed(["ferrite_core::cw::morse"], 208))
        self.assertFalse(self.allowed(["ferrite_core::cw::steps"], 208))

    def test_gf_tables_are_number_tables(self):
        for n in ("ufx25::gf::EXP", "ufx25::gf::LOG", "udsp::trig::SIN"):
            self.assertTrue(self.sc.NUMBER_TABLES.match(n), n)
        self.assertFalse(self.sc.NUMBER_TABLES.match("ufx25::gf::mul"))

    def test_per_sample_tables_stay_flagged(self):
        self.assertFalse(self.allowed(["<ferrite_core::decoders::BaseDecoder>::push_afsk"], 2050))


class NoGitTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        t = self.tmp.name
        os.makedirs(os.path.join(t, "tools"))
        os.makedirs(os.path.join(t, "target"))
        for f in ("sizelog.py", "buildreport.py"):
            shutil.copy(os.path.join(ROOT, "tools", f), os.path.join(t, "tools", f))
        for name, data in (("Cargo.toml", b'[package]\nversion = "1.2.3"\n'), ("target/ferrite.bin", b"Unofficial build"),
                           ("target/ferrite.btf", b"btf")):
            with open(os.path.join(t, name), "wb") as f:
                f.write(data)
        self.old = dict(os.environ)
        os.environ["FERRITE_COMMIT"] = "0123456"
        os.environ["GIT_CEILING_DIRECTORIES"] = os.path.dirname(t)
        sys.path.insert(0, os.path.join(t, "tools"))

    def tearDown(self):
        sys.path.pop(0)
        for m in ("buildreport", "sizelog"):
            sys.modules.pop(m, None)
        os.environ.clear()
        os.environ.update(self.old)
        self.tmp.cleanup()

    def test_buildreport_dirty_is_unknown(self):  # M5
        br = load(os.path.join(self.tmp.name, "tools/buildreport.py"), "buildreport")
        real = br.run
        br.run = lambda *a, **k: real("echo", "rustc test") if a[0] == "rustc" else real(*a, **k)
        info = br.build_info("rx")
        self.assertEqual(info["commit"], "0123456")
        self.assertIsNone(info["dirty"])

    def test_sizelog_records_nothing(self):
        sl = load(os.path.join(self.tmp.name, "tools/sizelog.py"), "sizelog")
        sl.elf_sizes = lambda: dict(image=1000, fast=500, slow=500)
        sys.argv = ["sizelog.py", "ferrite"]
        sl.main()
        self.assertFalse(os.path.exists(sl.HISTORY))


class DocumentationCoverageTest(unittest.TestCase):
    """The gate's prose must match what the gate and the workflows actually run.

    The sentence about `ci.yml` drifted once already: it claimed `gate.sh full` covered every
    `ci.yml` check, then claimed the opposite. What is true is narrower and mechanical:
    `gate.sh full` calls `just test` and `just lint` with no arguments, and those two recipes
    run the driver-crate feature tests and the default-feature `cargo clippy --all-targets`,
    which is what `ci.yml` runs directly. This test reads the three files rather than the
    sentence, so a change to either side fails here instead of in a review.
    """

    def test_gate_test_and_lint_recipes_cover_the_driver_suite_and_default_clippy(self):
        justfile = Path(ROOT, "justfile").read_text(encoding="utf-8")
        gate = Path(ROOT, "tools/lodestone/gate.sh").read_text(encoding="utf-8")
        ci = Path(ROOT, ".github/workflows/ci.yml").read_text(encoding="utf-8")

        # `just test` with no arguments must run the driver crates with all features.
        test_recipe = justfile.split("test *args:")[1].split("\n\n")[0]
        self.assertIn("if [ $# -eq 0 ]", test_recipe, "the driver suite must be the no-argument path")
        self.assertIn("--all-features", test_recipe, "the driver suite must use --all-features")
        for crate in ("uradio-bus", "bk4829", "si4732", "st7789", "w25q", "keypad", "nmea"):
            self.assertIn(crate, test_recipe, f"the driver suite must cover {crate}")

        # `just lint` must run the default-feature all-targets clippy.
        lint_recipe = justfile.split("lint:")[1].split("\n\n")[0]
        self.assertIn("cargo clippy -q --all-targets -- -D warnings", lint_recipe)

        # The gate must call both recipes with no arguments, so the delegation is real.
        self.assertRegex(gate, r"(?m)^[ \t]*just test[ \t]+>")
        self.assertRegex(gate, r"(?m)^[ \t]*just lint[ \t]+>")

        # And ci.yml must be what the delegation stands in for.
        self.assertIn("--all-features", ci)
        self.assertIn("cargo clippy --all-targets -- -D warnings", ci)

    def test_developing_does_not_claim_a_duplicate_or_a_gap(self):
        text = Path(ROOT, "DEVELOPING.md").read_text(encoding="utf-8")
        sentence = next(l for l in text.splitlines() if "gate.sh full" in l and "ci.yml" in l)
        # The sentence must name the delegation, not a bare claim in either direction: a bare
        # "covers every check" reads as "re-runs ci.yml's steps" and a bare "ci.yml alone runs the
        # driver suite" reads as "the gate misses it", and both were written here.
        self.assertIn("just test", sentence, "the gate's coverage of ci.yml must be explained by the recipes it calls")
        self.assertIn("just lint", sentence)
        self.assertNotIn("ci.yml alone runs the driver-crate feature tests", sentence,
                         "just test runs them too, through the gate")
        self.assertNotIn("covers every check in `ci.yml` and nothing else", sentence)

    def test_gate_workflow_runs_only_when_the_repository_is_public(self):
        """Check the landing gate's public-only jobs and push branches."""
        check = load(os.path.join(ROOT, "tools/ci/check_workflow_triggers.py"), "triggers")
        gate = check.yaml.safe_load((check.WORKFLOWS / "gate.yml").read_text(encoding="utf-8"))
        self.assertTrue(check.public_only(gate), "guard every job in gate.yml")
        self.assertEqual(gate["jobs"]["gate-fw"]["name"], "gate-fw")
        self.assertEqual(gate["jobs"]["gate-host"]["name"], "gate-host")
        self.assertIn("!cancelled()", str(gate["jobs"]["gate-fw"]["if"]))
        triggers = gate.get("on", gate.get(True))
        self.assertEqual(set(triggers), {"push", "workflow_dispatch"})
        self.assertCountEqual(triggers["push"]["branches"], ["lodestone/**", "train/**"])

    def test_gate_failure_grep_keeps_kotlin_error_lines(self):
        """The failure summary must still match the Kotlin compiler's `e: ` lines."""
        check = load(os.path.join(ROOT, "tools/ci/check_workflow_triggers.py"), "triggers")
        doc = check.yaml.safe_load((check.WORKFLOWS / "gate.yml").read_text(encoding="utf-8"))
        runs = [s["run"] for job in doc["jobs"].values() for s in job.get("steps", []) if isinstance(s.get("run"), str)]
        self.assertTrue(any("^e: " in r for r in runs), "the failure grep must keep the Kotlin compiler's ^e: lines")

    def test_gate_cache_is_readable_by_the_runner_before_save(self):
        """Docker writes the mounted caches as root. tar then exits 2
        (Permission denied) and the next run stays cold."""
        gate = load(os.path.join(ROOT, "tools/ci/check_workflow_triggers.py"), "triggers")
        doc = gate.yaml.safe_load((gate.WORKFLOWS / "gate.yml").read_text(encoding="utf-8"))
        cargo = 'sudo chown -R "$USER:$USER" "$HOME/.cargo/registry" "$HOME/.cargo/git"'
        companion = 'sudo chown -R "$USER:$USER" "$HOME/.cache/lodestone-companion"'

        def runs(job):
            return [s for s in job["steps"] if isinstance(s.get("run"), str)]

        host = runs(doc["jobs"]["gate-host"])
        docker_at = next(i for i, s in enumerate(host) if "docker run" in s["run"])
        chown_at = next(i for i, s in enumerate(host) if cargo in s["run"])
        self.assertGreater(chown_at, docker_at)
        self.assertEqual(host[chown_at].get("if"), "always()")

        fw = runs(doc["jobs"]["gate-fw-slice"])
        docker_at = next(i for i, s in enumerate(fw) if "docker run" in s["run"])
        chown_at = next(i for i, s in enumerate(fw) if cargo in s["run"] and companion in s["run"])
        self.assertGreater(chown_at, docker_at)
        self.assertEqual(fw[chown_at].get("if"), "always()")


if __name__ == "__main__":
    unittest.main()
