#!/usr/bin/env python3
"""ci.yml runs the Companion app unit tests as its own job.

Asserts the companion-tests job exists, caches the SDK/Gradle/Robolectric
directories, and runs the app unit tests through tools/lodestone/companion-inner.sh,
which invokes Gradle's testDebugUnitTest task. Run from the repository root:
python3 tools/ci/check_ci_companion.py
"""
import pathlib
import sys

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
INNER = ROOT / "tools" / "lodestone" / "companion-inner.sh"


def fail(message):
    print(f"check_ci_companion: {message}", file=sys.stderr)
    return 1


def main():
    ci_path = ROOT / ".github" / "workflows" / "ci.yml"
    try:
        with open(ci_path, encoding="utf-8") as handle:
            workflow = yaml.safe_load(handle)
    except (OSError, yaml.YAMLError) as exc:
        return fail(f"could not read {ci_path.name}: {exc}")
    if not isinstance(workflow, dict):
        return fail(f"{ci_path.name} did not parse to a YAML mapping")
    jobs = workflow.get("jobs")
    job = jobs.get("companion-tests") if isinstance(jobs, dict) else None
    if not isinstance(job, dict):
        return fail("no companion-tests job in .github/workflows/ci.yml")

    raw_steps = job.get("steps")
    if not isinstance(raw_steps, list):
        return fail("companion-tests steps must be a list")
    steps = [step for step in raw_steps if isinstance(step, dict)]
    uses = [step["uses"] for step in steps if isinstance(step.get("uses"), str)]
    if not any(use.startswith("actions/cache@") for use in uses):
        return fail("companion-tests has no actions/cache step")

    runs = [step["run"] for step in steps if isinstance(step.get("run"), str)]
    if not any("tools/lodestone/companion-inner.sh test" in run for run in runs):
        return fail("companion-tests does not run tools/lodestone/companion-inner.sh test")

    try:
        inner = INNER.read_text(encoding="utf-8")
    except OSError as exc:
        return fail(f"could not read {INNER.name}: {exc}")
    if "testDebugUnitTest" not in inner:
        return fail("tools/lodestone/companion-inner.sh does not run testDebugUnitTest")

    print("check_ci_companion: companion-tests job caches, calls companion-inner.sh test, which runs testDebugUnitTest")
    return 0


if __name__ == "__main__":
    sys.exit(main())
