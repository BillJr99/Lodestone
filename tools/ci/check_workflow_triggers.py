#!/usr/bin/env python3
"""Lodestone workflows spend no private Actions minutes.

Asserts every workflow under .github/workflows is triggered by workflow_dispatch,
and by nothing else (not just a denylist) except `push` in a workflow whose every
job is skipped while the repository is private (its `if:` holds
`!github.event.repository.private`, as gate.yml does). Actions minutes are free
for public repositories. Run from the repository root:
python3 tools/ci/check_workflow_triggers.py
"""
import pathlib
import sys

import yaml

PUBLIC_ONLY = "${{ !github.event.repository.private }}"
ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"


def fail(message):
    print(f"check_workflow_triggers: {message}", file=sys.stderr)
    return 1


def public_only(workflow):
    """Every job of the workflow is skipped while the repository is private.

    A summary job may also say ``!cancelled()`` so it still runs, and records a
    failure, after a part fails. ``success()`` is the default and would skip that
    summary, which a tool that reads the job name would not see as a fail.
    """
    jobs = workflow.get("jobs")
    allowed = {
        "".join(PUBLIC_ONLY.split()),
        "".join("${{ !cancelled() && !github.event.repository.private }}".split()),
    }
    return isinstance(jobs, dict) and bool(jobs) and all(
        isinstance(job, dict) and "".join(str(job.get("if", "")).split()) in allowed for job in jobs.values()
    )


def main():
    paths = sorted(WORKFLOWS.glob("*.yml")) + sorted(WORKFLOWS.glob("*.yaml"))
    if not paths:
        return fail(f"no workflows under {WORKFLOWS}")
    for path in paths:
        try:
            with open(path, encoding="utf-8") as handle:
                workflow = yaml.safe_load(handle)
        except (OSError, yaml.YAMLError) as exc:
            return fail(f"could not read {path.name}: {exc}")
        if not isinstance(workflow, dict):
            return fail(f"{path.name} did not parse to a YAML mapping")
        triggers = workflow.get("on")
        if triggers is None:
            triggers = workflow.get(True)
        if isinstance(triggers, str):
            triggers = [triggers]
        if not isinstance(triggers, (list, dict)):
            return fail(f"{path.name} declares no valid triggers")
        if "workflow_dispatch" not in triggers:
            return fail(f"{path.name} has no workflow_dispatch trigger")
        allowed = {"workflow_dispatch", "push"} if public_only(workflow) else {"workflow_dispatch"}
        extra = [trigger for trigger in triggers if trigger not in allowed]
        if extra:
            return fail(
                f"{path.name} has trigger(s) besides workflow_dispatch: {', '.join(map(str, extra))}"
                " (push only in a workflow whose every job is skipped while the repository is private)"
            )
    print(f"check_workflow_triggers: {len(paths)} workflow(s) run by hand or only while the repository is public")
    return 0


if __name__ == "__main__":
    sys.exit(main())
