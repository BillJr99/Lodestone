"""The physical walkthrough in the installer: steps print in order, pauses wait for Enter ('q' stops safely),
--walkthrough-only prints everything and touches nothing, --dry-run prints without pausing, and the cable
check lists the ports (never opens one). Run: python3 -m unittest discover -s tools/lodestone/tests
"""
import argparse
import contextlib
import io
import os
import tempfile
import unittest
from unittest import mock

import test_install as ti

inst = ti.inst
import walkthrough  # noqa: E402  (tools/lodestone is on sys.path once test_install is imported)

NOW = ti.NOW

# Port 2, back up (load reader, FLASH), no SSB, install rx, FLASH, restarted+upload y, "", UPLOAD
FULL = ["2", "y", "0.29", "y", "FLASH", "n", "y", "rx", "FLASH", "y", "", "UPLOAD"]


def dist():
    d = os.path.join(tempfile.mkdtemp(prefix="flashwalk-dist-"), "lodestone-0.1.0")
    ti.release(d)
    return d


class FlashWalk(unittest.TestCase):
    """The installer driven by scripted answers and scripted walkthrough pauses (two separate streams)."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-flashwalk-test-")
        self.addCleanup(ti.shutil.rmtree, self.tmp, True)
        self.reader = os.path.join(self.tmp, "ferrite-reader.btf")
        with open(self.reader, "wb") as f:
            f.write(ti.synthetic.btf.pack(ti.synthetic.image(ti.synthetic.restorable_backup.READER_MARK, size=0x2000)))
        ti.synthetic.restorable_backup.record_reader_build(self.reader)
        self.stock = os.path.join(self.tmp, "STOCK.BTF")
        ti.synthetic.stock_btf(self.stock)
        self.said = []

    def run_install(self, answers, pauses=(), ports=("/dev/ttyUSB0", "/dev/ttyUSB1"), dry_run=False,
                    local=None, memory=None, mem_answer=("n",), strict=True):
        answers = (list(mem_answer) if not (memory or dry_run) else []) + list(answers)
        fake = ti.Fake(tmp=self.tmp)
        self.backups = tempfile.mkdtemp(dir=self.tmp, prefix="backups-")
        args = argparse.Namespace(local=local, reader=self.reader, backups=self.backups, stock_btf=self.stock,
                                  downloads=os.path.join(self.tmp, "downloads"), memory=memory, chirp=None,
                                  chirp_start=1, dry_run=dry_run)
        it = iter(answers)
        asked = []
        pit = iter(pauses)
        paused = []

        def ask(q):
            asked.append(q)
            return next(it)

        def pause(q):
            paused.append(q)
            try:
                return next(pit)
            except StopIteration:
                return ""          # Enter (go on) once the scripted pauses run out

        i = inst.Installer(args, ask=ask, run=fake.run, ports=lambda: list(ports),
                           say=self.said.append, now=lambda: NOW, pause=pause)
        rc = i.main()
        if strict:
            self.assertRaises(StopIteration, next, it)  # every scripted answer was asked for
        return rc, fake, asked, paused, i

    def full(self, pauses=()):
        return self.run_install(FULL, pauses=pauses, local=dist(), mem_answer=("y",))

    def test_the_steps_print_in_order_in_a_full_run(self):
        rc, fake, asked, paused, i = self.full()
        self.assertEqual(rc, 0)
        titles = [s for s in self.said if s.startswith("Radio step ")]
        self.assertEqual([t.split(":")[0] for t in titles],
                         [f"Radio step {n + 1} of 9" for n in range(8)])   # recover only prints on a late stop
        for n in range(8):
            self.assertIn(f"Radio step {n + 1} of 9: {walkthrough.STEPS[n][1]}", titles)

    def test_each_step_prints_once_and_before_its_command(self):
        rc, fake, asked, paused, i = self.full()
        self.assertEqual(rc, 0)
        for n in range(8):                                 # recover only prints on a late Stop
            self.assertEqual(len([s for s in self.said if s == walkthrough.title(n)]), 1, n)
        flash = [k for k, s in enumerate(self.said) if s == walkthrough.title(5)][0]
        flashed = [k for k, s in enumerate(self.said) if s.startswith("Flashed.")][0]
        self.assertTrue("FLASH-lodestone" in fake.kinds() and flash < flashed)  # the step precedes the real flash

    def test_pauses_come_from_their_own_stream_and_ask_no_scripted_answer(self):
        rc, fake, asked, paused, i = self.full()
        self.assertEqual(rc, 0)
        self.assertEqual(len(paused), 8)                   # charge, cable, port, reader, backup, flash, after, upload
        self.assertEqual([q for q in paused if "Press Enter" not in q], [])
        self.assertNotIn("Press Enter to go on, or q to stop here: ", asked)

    def test_the_cable_step_lists_the_ports_seen(self):
        rc, fake, asked, paused, i = self.full()
        listed = [s for s in self.said if s.startswith("  Serial ports seen now: ")]
        self.assertTrue(listed)
        self.assertIn("/dev/ttyUSB0", listed[0])
        for c in fake.calls:                               # listing never opened anything
            self.assertNotEqual(c[1] if len(c) > 1 else c[0], "open")

    def test_no_ports_shows_guidance_and_rechecks_until_q(self):
        rc, fake, asked, paused, i = self.run_install(FULL, pauses=["", "", "q"], ports=(), local=dist(), mem_answer=("y",), strict=False)
        self.assertEqual(rc, 1)
        self.assertTrue(any("Stopped: stopped at 'Plug in the programming cable'" in x for x in self.said))
        self.assertEqual(len([s for s in self.said if "No serial ports are visible yet" in s]), 1)
        self.assertEqual(len([q for q in paused if "check again" in q]), 1)
        self.assertEqual(fake.kinds(), [])                 # nothing ran

    def test_q_at_the_first_pause_stops_before_anything(self):
        rc, fake, asked, paused, i = self.run_install(FULL, pauses=["q"], local=dist(), mem_answer=("y",), strict=False)
        self.assertEqual(rc, 1)
        self.assertTrue(any("Stopped: stopped at 'Charge the radio and know its power switch'" in x for x in self.said))
        self.assertEqual(fake.kinds(), [])
        self.assertNotIn(walkthrough.title(8), self.said)  # no recovery section on an early stop

    def test_q_at_the_flash_step_stops_without_flashing(self):
        rc, fake, asked, paused, i = self.run_install(FULL, pauses=["", "", "", "", "", "q"], local=dist(), mem_answer=("y",), strict=False)  # charge..backup, then q at flash
        self.assertEqual(rc, 1)
        self.assertTrue(any("Stopped: stopped at 'The flash itself: no keys needed'" in x for x in self.said))
        self.assertNotIn("FLASH-lodestone", fake.kinds())
        self.assertIn(walkthrough.title(8), self.said)     # the recovery section is printed after a late stop

    def test_dry_run_prints_the_steps_without_pausing_or_checking(self):
        d = ti.synthetic.backup_folder(os.path.join(self.tmp, "old"))
        mem = os.path.join(self.tmp, "mine.txt")
        with open(mem, "w") as f:
            f.write(ti.MEMORY_TEXT)
        rc, fake, asked, paused, i = self.run_install([d, "n", "y", "rx"], dry_run=True, local=dist(), memory=mem)
        self.assertEqual(rc, 0)
        self.assertEqual(paused, [])
        for n in (0, 1, 5, 7):                 # charge, cable, flash, upload (the steps a dry run reaches)
            self.assertIn(walkthrough.title(n), self.said)
        self.assertGreaterEqual(len([s for s in self.said
                                     if "(dry run: no port is opened and nothing is checked.)" in s]), 4)

    def test_walkthrough_only_prints_everything_and_touches_nothing(self):
        out = io.StringIO()
        with mock.patch.object(inst, "candidate_ports", side_effect=AssertionError("ports were listed")), \
             mock.patch.object(inst, "real_run", side_effect=AssertionError("something ran")), \
             contextlib.redirect_stdout(out):
            rc = inst.main(["--walkthrough-only"])
        self.assertEqual(rc, 0)
        text = out.getvalue()
        for n in range(9):
            self.assertIn(f"Radio step {n + 1} of 9: {walkthrough.STEPS[n][1]}", text)
        self.assertIn("Nothing was run, no port was opened", text)
        self.assertIn("Not confirmed: check on the bench", text)


if __name__ == "__main__":
    unittest.main()
