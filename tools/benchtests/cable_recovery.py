"""Manual cable recovery checks mirrored in Companion. No device commands."""

SUITE = "cable-recovery"
TESTS = [
    ("R01", "a spare radio and cable", "Factory loader starts over USB without the application", "record the failure on the bench card"),
    ("R02", "a spare radio and cable", "Save a full backup from the same radio", "record the failure on the bench card"),
    ("R03", "a spare radio and cable", "Verify stock provenance and calibration", "record the failure on the bench card"),
    ("R04", "a spare radio and cable", "Reopen and verify the saved bundle after reconnecting", "record the failure on the bench card"),
    ("R05", "a spare radio and cable", "Check available phone storage", "record the failure on the bench card"),
    ("R06", "a spare radio and cable", "Verify the wired restore plan without writing", "record the failure on the bench card"),
    ("R07", "a spare radio and cable", "Restore the matching stock image on a spare radio", "record the failure on the bench card"),
    ("R08", "a spare radio and cable", "Enter the loader after an application failure", "record the failure on the bench card"),
    ("R09", "a spare radio and cable", "Retry an interrupted application transfer on a spare radio", "record the failure on the bench card"),
    ("R10", "a spare radio and cable", "Compare settings and calibration after restore", "record the failure on the bench card"),
    ("R11", "a spare radio and cable", "Check the shared report for private data", "record the failure on the bench card"),
]


def plan(cfg, a):
    for tid, need, what, _ in TESTS:
        print(f"{tid}: {what} ({need})")


def run(cfg, a):
    if a.record:
        raise SystemExit("Record manual cable checks in Companion under More > Bench tests.")
    for tid, need, what, _ in TESTS:
        print(f"{tid} SKIP: {what} requires {need}")
    return {}, None, None


def tests_of(extras, add):
    """Manual checks never contribute automated results."""


def selftest(cfg, args, check, tmp):
    ids = [row[0] for row in TESTS]
    check(SUITE, ids == [f"R{i:02}" for i in range(1, 12)], str(ids))
