"""tools.ci checks run under the repo's unittest discovery (`just test`).

Each check is a plain script with a main(); these wrappers call it and turn a
non-zero exit into a test failure, so `python3 -m unittest discover -s tools/tests`
covers them without the checks needing a test framework of their own.
"""
import contextlib
import io
import pathlib
import unittest
from unittest import mock

TOOLS = pathlib.Path(__file__).resolve().parent.parent
CHECKS = TOOLS / "ci"


def load_check(name):
    """Import a check script as a module without running its __main__ block."""
    import importlib.util

    spec = importlib.util.spec_from_file_location(name.removesuffix(".py"), CHECKS / name)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class CiChecksTest(unittest.TestCase):
    def setUp(self):
        self.repo = TOOLS.parent
        self._stdout = io.StringIO()
        self._stderr = io.StringIO()

    def run_main(self, name):
        module = load_check(name)
        with mock.patch.object(module, "ROOT", self.repo), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            return module.main()

    def test_ci_companion(self):
        self.assertEqual(self.run_main("check_ci_companion.py"), 0, self._stdout.getvalue() + self._stderr.getvalue())

    def test_ci_companion_rejects_a_missing_job(self):
        """The check must fail when the companion-tests job is absent, not only pass on this repo."""
        module = load_check("check_ci_companion.py")
        with tempfile_workflows(
            {".github/workflows/ci.yml": "name: ci\non:\n  workflow_dispatch:\njobs:\n  build:\n    steps: []\n"}
        ) as fake_root, mock.patch.object(module, "ROOT", fake_root), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("companion-tests", self._stderr.getvalue() + self._stdout.getvalue())

    def test_ci_companion_handles_missing_and_malformed_yaml(self):
        module = load_check("check_ci_companion.py")
        with tempfile_workflows({}) as empty_root, mock.patch.object(module, "ROOT", empty_root), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("ci.yml", self._stderr.getvalue() + self._stdout.getvalue())

        self._stdout, self._stderr = io.StringIO(), io.StringIO()
        with tempfile_workflows({".github/workflows/ci.yml": "jobs: [\n"}) as bad_root, \
                mock.patch.object(module, "ROOT", bad_root), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("ci.yml", self._stderr.getvalue() + self._stdout.getvalue())

    def test_ci_companion_handles_malformed_job_fields(self):
        """Malformed steps, uses, or run fields fail with a diagnostic, not a traceback."""
        module = load_check("check_ci_companion.py")
        cases = (
            "name: ci\non:\n  workflow_dispatch:\njobs:\n  companion-tests:\n    steps: null\n",
            "name: ci\non:\n  workflow_dispatch:\njobs:\n  companion-tests:\n    steps:\n      - uses: null\n",
            "name: ci\non:\n  workflow_dispatch:\njobs:\n  companion-tests:\n    steps:\n      - uses: actions/cache@v4\n      - run: null\n",
            "name: ci\non:\n  workflow_dispatch:\njobs:\n  companion-tests:\n    steps:\n      - uses: 123\n      - run: 456\n",
        )
        for text in cases:
            with self.subTest(text=text):
                stdout, stderr = io.StringIO(), io.StringIO()
                with tempfile_workflows({".github/workflows/ci.yml": text}) as bad_root, \
                        mock.patch.object(module, "ROOT", bad_root), \
                        contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                    code = module.main()
                self.assertNotEqual(code, 0)
                self.assertIn("check_ci_companion:", stderr.getvalue())

    def test_workflow_triggers(self):
        module = load_check("check_workflow_triggers.py")
        with mock.patch.object(module, "WORKFLOWS", self.repo / ".github" / "workflows"), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertEqual(code, 0, self._stdout.getvalue() + self._stderr.getvalue())

    def test_workflow_triggers_reject_an_extra_trigger(self):
        """The check must fail on any trigger besides workflow_dispatch, not a denylist."""
        module = load_check("check_workflow_triggers.py")
        with tempfile_workflows(
            {"pull_request_target.yml": "name: probe\non:\n  pull_request_target:\n  workflow_dispatch:\njobs: {}\n"}
        ) as workflows, mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("pull_request_target", self._stderr.getvalue() + self._stdout.getvalue())

    def test_workflow_triggers_allow_push_only_when_every_job_is_public_only(self):
        """push is allowed only when every job is skipped while the repository is private."""
        module = load_check("check_workflow_triggers.py")
        guarded = "if: ${{ !github.event.repository.private }}"
        ok = ("name: probe\non:\n  push:\n  workflow_dispatch:\njobs:\n"
              f"  a:\n    {guarded}\n    runs-on: x\n  b:\n    {guarded}\n    runs-on: x\n")
        with tempfile_workflows({"ok.yml": ok}) as workflows, mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            self.assertEqual(module.main(), 0, self._stderr.getvalue())
        unguarded = ok.replace(f"  b:\n    {guarded}\n", "  b:\n")
        with tempfile_workflows({"bad.yml": unguarded}) as workflows, mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            self.assertNotEqual(module.main(), 0)
        self.assertIn("push", self._stderr.getvalue())
        guarded_pr = ok.replace("  push:\n", "  pull_request:\n")
        with tempfile_workflows({"pr.yml": guarded_pr}) as workflows, mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            self.assertNotEqual(module.main(), 0)

    def test_workflow_triggers_rejects_a_guard_with_an_alternate_true_path(self):
        module = load_check("check_workflow_triggers.py")
        unsafe = ("name: probe\non:\n  push:\n  workflow_dispatch:\njobs:\n"
                  "  gate:\n    if: ${{ !github.event.repository.private || always() }}\n    runs-on: x\n")
        with tempfile_workflows({"unsafe.yml": unsafe}) as workflows, \
                mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("push", self._stderr.getvalue())

    def test_workflow_triggers_handles_malformed_yaml(self):
        module = load_check("check_workflow_triggers.py")
        with tempfile_workflows({"bad.yml": "on: [\n"}) as workflows, \
                mock.patch.object(module, "WORKFLOWS", workflows), \
                contextlib.redirect_stdout(self._stdout), contextlib.redirect_stderr(self._stderr):
            code = module.main()
        self.assertNotEqual(code, 0)
        self.assertIn("bad.yml", self._stderr.getvalue() + self._stdout.getvalue())

    def test_requirements_declares_pyyaml(self):
        reqs = (TOOLS / "requirements.txt").read_text(encoding="utf-8").lower()
        self.assertIn("pyyaml", reqs)

@contextlib.contextmanager
def tempfile_workflows(files):
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        folder = pathlib.Path(tmp)
        for name, text in files.items():
            target = folder / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
        yield folder


if __name__ == "__main__":
    unittest.main()
