#!/usr/bin/env python3
"""DEC-7.2 (ferrite#583): host tests for tools/stallcheck.py: `python3 -m unittest discover -s tools/tests`.

Each test copies this tree's Radio task, puts one wait in it (or changes one) and runs the check on the copy, so the
tool's own list (ALLOWED) is what is tested. The tree as it is passes.
"""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
CHECK = os.path.join(HERE, "stallcheck.py")
RADIO = "firmware/src/tasks/radio"


def run(root=None):
    r = subprocess.run([sys.executable, CHECK] + ([root] if root else []), capture_output=True, text=True)
    return r.returncode, r.stdout


def edited(name, old, new):
    """stallcheck over a copy of the tree with the first `old` in the Radio task's `name` made `new`."""
    with tempfile.TemporaryDirectory() as root:
        shutil.copytree(os.path.join(HERE, "..", RADIO), os.path.join(root, RADIO))
        path = os.path.join(root, RADIO, name)
        with open(path) as f:
            src = f.read()
        assert old in src, f"{name} has no {old!r} any more"
        with open(path, "w") as f:
            f.write(src.replace(old, new, 1))
        return run(root)


def added(text, name="added.rs"):
    """stallcheck over a copy of the tree with one more file, `name`, holding `text`."""
    with tempfile.TemporaryDirectory() as root:
        shutil.copytree(os.path.join(HERE, "..", RADIO), os.path.join(root, RADIO))
        path = os.path.join(root, RADIO, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            f.write(text)
        return run(root)


class StallCheck(unittest.TestCase):
    def fails(self, result, *words):
        code, out = result
        self.assertEqual(code, 1, out)
        for w in words:
            self.assertIn(w, out)

    def passes(self, result):
        self.assertEqual(result[0], 0, result[1])

    def test_the_tree_passes(self):
        self.passes(run())

    def test_a_finding_stops_the_image_build(self):
        # mkbtf.sh runs under `set -e`: the bare command stops it, anything after it (`|| echo`) would not.
        with open(os.path.join(HERE, "mkbtf.sh")) as f:
            lines = [line.strip() for line in f]
        self.assertIn("set -e", lines)
        self.assertIn("python3 tools/stallcheck.py", lines)

    # a function that is not named

    def test_a_sound_awaited_whole_fails(self):
        self.fails(added("async fn notes(&mut self) { Timer::after_millis(ms as u64).await; }\n"), "notes()")

    def test_a_short_wait_passes_and_a_long_one_fails(self):
        self.passes(added("async fn f() { Timer::after_millis(10).await; }\n"))
        self.fails(added("async fn f() { Timer::after_millis(120).await; }\n"), "f()", "120 ms")

    def test_a_wrapped_call_is_seen(self):
        self.fails(added("async fn f() {\n    Timer\n        ::after_millis(\n            120,\n        )\n        .await;\n}\n"), "f()", "120 ms")

    # a named function: its entry covers the waits it was written for, no others

    def test_a_wait_added_to_a_named_function_fails(self):
        with open(os.path.join(HERE, "..", RADIO, "mod.rs")) as f:
            src = f.read()
        head = src[src.index("pub async fn task("):]
        head = head[:head.index("{\n") + 2]
        self.fails(edited("mod.rs", head, head + "    Timer::after_millis(5000).await;\n"), "task()")

    def test_a_longer_literal_in_a_named_function_fails(self):
        self.fails(edited("tx.rs", "Timer::after_millis(tonegen::TONE_LEAD_MS as u64)", "Timer::after_millis(5000)"), "play_keyed()", "5000 ms")

    def test_the_broadcast_wait_made_long_fails(self):
        self.fails(edited("mod.rs", "self.sound_wait(500_000).await;", "Timer::after_millis(5000).await;"), "broadcast()")

    def test_a_named_function_that_lost_a_wait_fails(self):
        self.fails(edited("tx.rs", "Timer::after_millis(tonegen::TAIL_MS as u64).await;", ""), "tail_elim()")

    # shapes a line by line look for the first literal missed

    def test_a_second_wait_on_a_line_is_judged(self):
        self.fails(added("async fn f() { Timer::after_millis(1).await; Timer::after_millis(500).await; }\n"), "501 ms")

    def test_waits_in_a_row_are_added_up(self):
        self.fails(added("async fn f() {\n" + "    Timer::after_millis(40).await;\n" * 3 + "}\n"), "120 ms")

    def test_a_short_wait_in_a_loop_fails(self):
        for head in ("for _ in 0..50", "while !ready()", "loop"):
            self.fails(added("async fn f(b: [u8; 4]) {\n    %s {\n        if x { Timer::after_millis(30).await; }\n    }\n}\n" % head), "f()", "loop")

    def test_a_renamed_timer_fails(self):
        self.fails(added("use embassy_time::{Instant, Timer as T};\nasync fn f() { T::after_millis(500).await; }\n"), "Timer as T")

    def test_a_subfolder_is_looked_at(self):
        self.fails(added("async fn f() { Timer::after_millis(500).await; }\n", "sub/deep.rs"), "sub/deep.rs", "500 ms")

    def test_the_other_ways_to_wait_are_seen(self):
        for wait in ("embassy_time::block_for(Duration::from_millis(500));", "cortex_m::asm::delay(48_000_000);", "d.delay_ns(n);", "d.delay_ms(500);",
                     "with_timeout(Duration::from_millis(500), x).await;", "with_deadline(at, x).await;", "Ticker::every(Duration::from_millis(500)).next().await;"):
            self.fails(added("async fn f() { %s }\n" % wait), "f()")

    def test_comments_and_text_are_not_code(self):
        self.passes(added('// Timer::after_millis(500)\n/* Timer::after_millis(500) */\nfn f() { log(b"Timer::after_millis(500) {"); }\nfn g<\'a>(c: &\'a u8) -> bool { *c == b\'{\' }\n'))
        self.fails(added('async fn f() { log("//"); Timer::after_millis(500).await; }\n'), "500 ms")

    def test_a_tree_with_no_radio_task_fails(self):
        with tempfile.TemporaryDirectory() as root:
            self.fails(run(root))
            os.makedirs(os.path.join(root, RADIO))
            self.fails(run(root))


if __name__ == "__main__":
    unittest.main()
