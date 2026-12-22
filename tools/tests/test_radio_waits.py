#!/usr/bin/env python3
"""DEC-7.2, APRS-56.7, HF-19: what the Radio and DSP tasks do while they wait, read from the firmware's source:
`python3 -m unittest discover -s tools/tests`.

The tasks run only on a radio, so these check how they are written; the model in
crates/ferrite-core/tests/same_sound.rs shows what a wait that reads nothing costs a SAME header.
"""
import os
import re
import unittest

TASKS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../firmware/src/tasks")


def source(name):
    """The file without its comments."""
    with open(os.path.join(TASKS, name), encoding="utf-8") as f:
        return re.sub(r"//[^\n]*", "", f.read())


def body(src, fn):
    """One function's body, braces matched."""
    at = src.index("{", re.search(rf"\bfn {fn}\b", src).start())
    depth = 0
    for i in range(at, len(src)):
        depth += {"{": 1, "}": -1}.get(src[i], 0)
        if depth == 0:
            return src[at : i + 1]
    raise AssertionError(f"{fn}: no end")


class DeadCapture(unittest.TestCase):
    """APRS-56.7 (ferrite#566): a capture that stops giving halves is started again."""

    def setUp(self):
        self.src = source("dsp.rs")
        self.task = body(self.src, "task")

    def test_a_running_capture_is_waited_on_for_a_bounded_time(self):
        m = re.search(r"pub const CAPTURE_DEAD_MS: u64 = (\d+);", self.src)
        self.assertIsNotNone(m, "the DSP task waits for a capture half for ever")
        # a half comes every 8 ms: well over a late one, well under a packet (about 300 ms and up)
        self.assertTrue(40 <= int(m.group(1)) <= 200, m.group(0))
        self.assertRegex(self.task, r"select\(audio::ADC_HALF\.wait\(\), embassy_time::Timer::after_millis\(CAPTURE_DEAD_MS\)\)")

    def test_a_dead_capture_is_stopped_started_and_counted(self):
        at = self.task.find("Either4::Second(None) =>")
        self.assertNotEqual(at, -1, "no arm for a capture with no samples")
        arm = self.task[at : self.task.index("Either4::Second(Some(", at)]
        steps = [arm.find(s) for s in ("audio::capture_stop()", "audio::capture_start()", "CAPTURE_RESTARTS.fetch_add(1")]
        self.assertNotIn(-1, steps)
        self.assertEqual(steps, sorted(steps))


class DecodersTurn(unittest.TestCase):
    """DEC-7.2: a wait in the Radio task lets SAME and DTMF read their chips."""

    def test_a_sound_waits_through_the_decoders_turns(self):
        src = source("radio/beep.rs")
        for fn in ("beep", "chime", "boot_sound"):
            # `Timer::at` is the boot sound's: at power-on, before any header could be on its way
            whole = re.findall(r"Timer::after\w*\([^;]*;", body(src, fn))
            self.assertEqual(whole, [], f"{fn}: the Radio task reads no decoder in these waits")
        self.assertIn("self.decoders_turn(", body(src, "sound_wait"))

    def test_the_tick_and_a_sound_share_one_turn(self):
        self.assertTrue("self.decoders_turn(now, Some(sq))" in body(source("radio/tick.rs"), "tick"), "the tick has its own")
        turn = body(source("radio/beep.rs"), "decoders_turn")
        for call in ("self.same_tick(now)", "self.dtmf_tick(now, &sq)"):
            self.assertIn(call, turn)

    def test_a_sound_arms_no_decoder_the_tick_does_not_run(self):
        # crossband, tone search, the scope, HF and satellite mode tune the chips for themselves; their tick returns
        # ahead of the decoders, so a key beep there must not set a modem up on their chip
        tick = body(source("radio/tick.rs"), "tick")
        self.assertLess(tick.find("let decoders_at = self.decoders_at.take()"), tick.index("return"))
        self.assertNotEqual(tick.find("self.decoders_at = decoders_at"), -1)
        self.assertRegex(body(source("radio/beep.rs"), "sound_wait"), r"if self\.decoders_at\.is_some\(\)")

    def test_a_battery_save_sleep_is_no_gap(self):
        # both chips asleep (300 ms on, 500 off by default): the first turn after it measured the sleep as a gap
        src = body(source("radio/tune.rs"), "apply")
        asleep = src[src.index("if self.tuned.iter().all(Option::is_none)"):src.index("Action::Wake")]
        self.assertIn("self.decoders_at = None;", asleep)
        tick = body(source("radio/tick.rs"), "tick")
        self.assertLess(tick.index("self.decoders_turn("), tick.rindex("self.save.tick("), "slept after the turn")

    def test_the_broadcast_crystal_wait_is_through_the_turns(self):
        # ferrite#583: the SI4732's 500 ms crystal wait, awaited whole, is twice what the BK4829's FIFO holds of SAME
        src = body(source("radio/mod.rs"), "broadcast")
        self.assertEqual(re.findall(r"Timer::after_millis\(\d{3,}\)", src), [])
        self.assertIn("self.sound_wait(500_000).await", src)


class PatchLoad(unittest.TestCase):
    """HF-19 (ferrite#548): the SSB patch leaves the UI and the link a third of the time."""

    def test_the_ui_gets_its_share_of_the_load(self):
        src = source("radio/hf.rs")
        load = body(src, "ssb_patch")
        busy = re.search(r"const PATCH_BUSY_MS: u64 = (\d+);", src)
        self.assertIsNotNone(busy, "the turn comes by records sent, 1 ms after each 32, whatever they took")
        turn = re.search(r">= PATCH_BUSY_MS \{\s*Timer::after_millis\((\d+)\)\.await;\s*busy_from = now_ms\(\);", load)
        self.assertIsNotNone(turn)
        busy, turn = int(busy.group(1)), int(turn.group(1))
        self.assertGreaterEqual(turn / (busy + turn), 0.3)
        self.assertLessEqual(busy, 10, "the longest the screen and the cable stand still")


if __name__ == "__main__":
    unittest.main()
