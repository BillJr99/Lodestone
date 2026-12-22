"""The guided walkthrough (back up memory and firmware, flash, upload memory) against fakes: no radio, no port, no
GitHub. Fake commands record what would run; a fake link object stands in for tools/ferrite_link.Radio.

    python3 -m unittest discover -s tools/lodestone/tests"""
import os
import sys
import tempfile
import shutil
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
sys.path.insert(0, os.path.dirname(os.path.dirname(HERE)))
import memexport  # noqa: E402
import synthetic  # noqa: E402
import test_install as ti  # noqa: E402
import loadch  # noqa: E402

DUMP = ("# Ferrite dump v1, firmware 0.9\r\nset audio.volume 12\r\nzone 1 Local\r\nch 1 146.520 name=Simplex\r\n"
        "ch 2 162.550 name=WX\r\nhome 1\r\nsome status noise the terminal printed\r\n")


class FakeRadio:
    """What memexport asks of ferrite_link.Radio: cmd() and close(). Records everything it is asked."""
    sent = []

    def __init__(self, port):
        FakeRadio.sent.append(("open", port))

    def cmd(self, line):
        FakeRadio.sent.append(("cmd", line))
        return DUMP

    def close(self):
        FakeRadio.sent.append(("close",))


def stock_radio(port):
    raise TimeoutError("no HELLO answer")


class Walk(ti.Install):
    """Reuses test_install's harness (go, full, ...); only the new tests below are collected as its own."""

    def dist(self):
        d = os.path.join(self.tmp, "dist")
        ti.release(os.path.join(d, "lodestone-0.1.0"))
        return d

    def walk(self, answers, **kw):
        kw.setdefault("mem_answer", ("y",))
        return self.go(answers, local=self.dist(), **kw)

    # Port 2, back up (load reader, FLASH), no SSB, install rx, FLASH, restarted+upload y, UPLOAD
    FULL = ["2", "y", "0.29", "y", "FLASH", "n", "y", "rx", "FLASH", "y", "", "UPLOAD"]   # "" keeps the port after the flash

    def test_full_order_and_the_memory_travels_with_the_backup(self):
        rc, fake, asked, i = self.walk(self.FULL)
        self.assertEqual(rc, 0)
        self.assertEqual(fake.kinds(), ["memexport.py", "dry-reader", "FLASH-reader", "backup.py", "dry-lodestone",
                                        "FLASH-lodestone", "loadch-dry-offline", "loadch-dry", "LOADCH"])
        backup = os.path.join(self.backups, "2026-11-29-120000")
        mem = os.path.join(backup, "memory.txt")
        self.assertEqual(i.memory, mem)
        self.assertTrue(memexport.verify_sidecar(mem))
        self.assertEqual(fake.calls[-1][2:], ["/dev/ttyUSB1", mem])         # port, then the saved file
        self.assertTrue(any("loaded 3 lines" in s for s in self.said))       # the report of lines applied

    def test_no_flash_without_a_verified_backup(self):
        class Bad(ti.Fake):
            def run(self, cmd, capture=False):
                if os.path.basename(cmd[1]) == "backup.py":
                    self.calls.append(cmd)
                    return 1, ""
                return super().run(cmd, capture)
        rc, fake, _, _ = self.walk(["2", "y", "0.29", "y", "FLASH"], fake=Bad(tmp=self.tmp))
        self.assertEqual(rc, 1)
        self.assertNotIn("FLASH-lodestone", fake.kinds())
        self.assertFalse([k for k in fake.kinds() if k.startswith(("dry-lodestone", "loadch", "LOADCH"))])

    def test_no_upload_without_a_successful_flash(self):
        class FlashFails(ti.Fake):
            def run(self, cmd, capture=False):
                if os.path.basename(cmd[1]) == "flash.py" and "--dry-run" not in cmd and cmd[3].endswith(".ffw"):
                    self.calls.append(cmd)
                    return 1, ""
                return super().run(cmd, capture)
        for answers, fake in ((self.FULL[:-4] + [""], None),                 # FLASH not typed
                              (self.FULL[:-3], FlashFails(tmp=self.tmp))):  # the real flash fails
            rc, fake, _, _ = self.walk(answers, fake=fake)
            self.assertEqual(rc, 1)
            self.assertFalse([k for k in fake.kinds() if k.startswith(("loadch", "LOADCH"))], fake.kinds())

    def test_no_upload_without_the_users_confirmation(self):
        for tail, expect in (([""], []), (["n"], []), (["y", "", "upload"], ["loadch-dry-offline", "loadch-dry"]),
                             (["y", "", "y"], ["loadch-dry-offline", "loadch-dry"]), (["y", "", ""], ["loadch-dry-offline", "loadch-dry"])):
            rc, fake, _, _ = self.walk(self.FULL[:-3] + tail)
            kinds = [k for k in fake.kinds() if k.startswith(("loadch", "LOADCH"))]
            self.assertEqual(kinds, expect, tail)
            self.assertNotIn("LOADCH", fake.kinds())

    def test_a_refused_dry_run_never_uploads(self):
        rc, fake, _, _ = self.walk(self.FULL[:-1], fake=ti.Fake(tmp=self.tmp, loadch_rc=1))
        self.assertEqual(fake.kinds()[-1], "loadch-dry-offline")
        self.assertNotIn("LOADCH", fake.kinds())

    def test_memory_export_round_trips_through_loadch(self):
        out = os.path.join(self.tmp, "m", "memory.txt")
        FakeRadio.sent = []
        n = memexport.export("PORT", out, radio_factory=FakeRadio)
        self.assertEqual(n, 6)
        self.assertEqual(FakeRadio.sent, [("open", "PORT"), ("cmd", "dump"), ("close",)])   # one read-only command
        self.assertEqual(list(loadch.lines(out)),
                         ["set audio.volume 12", "zone 1 Local", "ch 1 146.520 name=Simplex", "ch 2 162.550 name=WX",
                          "home 1"])
        self.assertEqual(memexport.validate(out), [])
        self.assertTrue(memexport.verify_sidecar(out))
        with open(out, "a") as f:
            f.write("ch 3 1 name=tampered\n")
        self.assertFalse(memexport.verify_sidecar(out))
        with self.assertRaises(memexport.MemoryUnavailable):                 # never overwrites
            memexport.export("PORT", out, radio_factory=FakeRadio)

    def test_stock_firmware_gives_a_plain_refusal_and_no_file(self):
        out = os.path.join(self.tmp, "none.txt")
        with self.assertRaises(memexport.MemoryUnavailable) as cm:
            memexport.export("PORT", out, radio_factory=stock_radio)
        self.assertIn("stock firmware", str(cm.exception))
        self.assertFalse(os.path.exists(out))

    def test_a_failed_export_goes_on_and_says_why(self):
        rc, fake, _, i = self.walk(["2", "n", ""], fake=ti.Fake(tmp=self.tmp, mem_ok=False))
        self.assertIsNone(i.memory)
        self.assertTrue(any("holds stock's memories" in s or "holds its memories" in s or "still holds" in s
                            for s in self.said))

    def test_declining_the_export_explains_the_limit(self):
        rc, fake, _, i = self.go(["n", ""])
        self.assertNotIn("memexport.py", fake.kinds())
        self.assertTrue(any("no tool that turns them" in s for s in self.said))

    def test_every_confirm_defaults_to_no(self):
        asked = []
        rc, fake, asked, _ = self.walk(self.FULL)
        self.assertGreaterEqual(len([q for q in asked if "[y/N]" in q]), 4)
        for q in asked:
            self.assertTrue("[y/N]" in q or "FLASH" in q or "UPLOAD" in q or "port" in q or "Which image" in q
                            or ("Type the stock software version" in q and "Enter to stop" in q), q)
        # Enter at every yes/no question and at both typed confirmations stops without doing anything
        rc, fake, _, _ = self.go(["", "", ""], mem_answer=())
        self.assertEqual(fake.calls, [])
        rc, fake, _, _ = self.walk(["2", "y", "0.29", "y", "", ])            # Enter at the reader's FLASH
        self.assertEqual(fake.kinds(), ["memexport.py", "dry-reader"])

    def test_dry_run_touches_no_port(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        mem = os.path.join(self.tmp, "mine.txt")
        with open(mem, "w") as f:
            f.write(ti.MEMORY_TEXT)
        fake = ti.Fake(tmp=self.tmp)
        self.backups = None
        rc, fake, asked, i = self.go([d, "n", "y", "rx"], fake=fake, local=self.dist(), memory=mem, dry_run=True)
        self.assertEqual(rc, 0)
        self.assertIsNone(i.port)
        for c in fake.calls:
            name = os.path.basename(c[1])
            self.assertIn(name, ("flash.py", "loadch.py"))
            self.assertEqual(c[2] if name == "loadch.py" else c[3], "-" if name == "loadch.py" else c[3])
            if name == "flash.py":
                self.assertEqual(c[2:4], ["--dry-run", "-"])
            else:
                self.assertEqual(c[2], "-")
        self.assertEqual(fake.kinds(), ["dry-lodestone", "loadch-dry-offline"])

    def test_memory_option_uploads_the_chosen_file_and_refuses_a_bad_one(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        mem = os.path.join(self.tmp, "mine.txt")
        with open(mem, "w") as f:
            f.write(ti.MEMORY_TEXT)
        rc, fake, _, _ = self.go(["n", d, "n", "y", "rx", "2", "FLASH", "y", "", "UPLOAD"], local=self.dist(), memory=mem)
        self.assertEqual(rc, 0)
        self.assertEqual(fake.calls[-1][-1], mem)
        bad = os.path.join(self.tmp, "bad.txt")
        with open(bad, "w") as f:
            f.write("rm -rf /\n")
        rc, fake, _, _ = self.go([], local=self.dist(), memory=bad)
        self.assertEqual((rc, fake.calls), (1, []))

    # ---- fix round 1 (review.md F1, F4, F6, F7) ----

    def memfile(self, text, name="mine.txt", sidecar=False):
        path = os.path.join(self.tmp, name)
        with open(path, "w") as f:
            f.write(text)
        if sidecar:
            memexport.write_sidecar(path)
        return path

    def test_f1_a_bad_memory_file_stops_before_anything_is_touched(self):
        good = ti.MEMORY_TEXT
        cases = {"missing": os.path.join(self.tmp, "nope.txt"),
                 "not a load line": self.memfile("rm -rf /\n", "a.txt"),
                 "empty": self.memfile("# only a comment\n", "b.txt"),
                 "ill formed for load": self.memfile("home sideways\n", "c.txt"),
                 "ch without arguments": self.memfile("ch\n", "d.txt")}
        mismatch = self.memfile(good, "e.txt", sidecar=True)
        with open(mismatch, "a") as f:
            f.write("ch 9 1 name=changed\n")
        cases["sidecar mismatch"] = mismatch
        for label, path in cases.items():
            for dry in (False, True):
                with self.subTest(label, dry=dry):
                    self.said.clear()
                    rc, fake, asked, i = self.go([], local=self.dist(), memory=path, dry_run=dry)
                    self.assertEqual(rc, 1)
                    self.assertEqual(fake.calls, [])             # no command at all: no flash, no backup, no export
                    self.assertEqual(asked, [])                  # not even a port question
                    self.assertIsNone(i.port)
                    self.assertTrue(any("Stopped:" in s and "not usable" in s for s in self.said), self.said)

    def test_f1_a_good_memory_file_passes_the_early_check(self):
        path = self.memfile(ti.MEMORY_TEXT, sidecar=True)
        rc, fake, _, i = self.go(["n"], local=self.dist(), memory=path, dry_run=True, mem_answer=())
        self.assertEqual(i.memory, path)

    def failing_export(self, rc):
        return self.walk(["2", "n", ""], fake=ti.Fake(tmp=self.tmp, mem_ok=False, mem_rc=rc))

    def test_f4_each_export_failure_has_its_own_message(self):
        want = {memexport.RC_NO_PYSERIAL: "pip install pyserial", memexport.RC_PIN: "PIN-locked",
                memexport.RC_NO_TERMINAL: "stock firmware", memexport.RC_TIMEOUT: "timeout",
                memexport.RC_NO_PORT: "could not be opened", memexport.RC_OTHER: "reason is printed above"}
        seen = set()
        for rc, text in want.items():
            self.said.clear()
            self.failing_export(rc)
            line = [s for s in self.said if text in s]
            self.assertTrue(line, (rc, self.said))
            seen.add(line[0])
            other = [t for r, t in want.items() if r != rc and t not in text]
            for o in other:      # and only its own message
                self.assertFalse([s for s in self.said if o in s and "Going on" not in s and "firmware" not in o],
                                 (rc, o))
        self.assertEqual(len(seen), len(want))

    def test_f6_region_and_callsign_note_is_given_after_the_flash_and_the_export(self):
        rc, fake, _, i = self.walk(self.FULL)
        notes = [s for s in self.said if "Region" in s and "Callsign" in s]
        self.assertGreaterEqual(len(notes), 2)                    # after the export, and after the flash
        self.assertTrue(all("set" in n and "again" in n for n in notes))
        flashed = [k for k, s in enumerate(self.said) if s.startswith("Flashed.")][0]
        self.assertTrue(any("Region" in s for s in self.said[flashed:flashed + 3]))

    def test_f7_the_port_is_kept_by_default_after_the_flash(self):
        rc, fake, asked, i = self.walk(self.FULL)
        self.assertEqual(rc, 0)
        q = [a for a in asked if a.startswith("Keep /dev/ttyUSB1")]
        self.assertEqual(len(q), 1)
        self.assertEqual(fake.calls[-1][2], "/dev/ttyUSB1")
        self.assertEqual(len([a for a in asked if "Which port" in a]), 1)      # the list was not shown again

    def test_f7_choosing_again_lists_the_ports_and_uses_the_new_one(self):
        answers = self.FULL[:-2] + ["c", "1", "UPLOAD"]
        rc, fake, asked, i = self.walk(answers)
        self.assertEqual(rc, 0)
        self.assertEqual(len([a for a in asked if "Which port" in a]), 2)
        self.assertEqual([c[2] for c in fake.calls if os.path.basename(c[1]) == "loadch.py"], ["-", "/dev/ttyUSB0",
                                                                                              "/dev/ttyUSB0"])
        self.assertTrue(any("1. /dev/ttyUSB0" in s for s in self.said))


class Tmp(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-fix1-")
        self.addCleanup(shutil.rmtree, self.tmp, True)       # a folder this test made itself

    def path(self, name):
        return os.path.join(self.tmp, name)

    def names(self):
        return sorted(os.listdir(self.tmp))


class AtomicExport(Tmp):
    """F2: the export lands whole or not at all, and never over an existing file."""

    def test_an_interrupted_write_leaves_no_file_under_the_final_name(self):
        out = self.path("memory.txt")
        with mock.patch.object(memexport.os, "fsync", side_effect=OSError("disk gone")):
            with self.assertRaises(OSError):
                memexport.export("P", out, radio_factory=FakeRadio)
        self.assertEqual(self.names(), [])                    # no final file, no sidecar, no stray temp file

    def test_a_failing_sidecar_leaves_a_whole_export_and_no_temp_file(self):
        out = self.path("memory.txt")
        real = memexport.write_atomic

        def boom(path, data, overwrite=True):
            if path.endswith(".sha256"):
                raise OSError("no space")
            return real(path, data, overwrite)
        with mock.patch.object(memexport, "write_atomic", boom):
            with self.assertRaises(OSError):
                memexport.export("P", out, radio_factory=FakeRadio)
        self.assertEqual(self.names(), ["memory.txt"])        # whole file, but no sidecar: the installer refuses it
        self.assertFalse(memexport.verify_sidecar(out))
        self.assertEqual(memexport.validate(out), [])

    def test_the_file_appearing_after_the_check_is_never_overwritten(self):
        out = self.path("memory.txt")

        class Racer(FakeRadio):
            def cmd(self, line):
                with open(out, "w") as f:                     # someone creates it after export() looked
                    f.write("precious\n")
                return DUMP
        with self.assertRaises(memexport.MemoryUnavailable) as cm:
            memexport.export("P", out, radio_factory=Racer)
        self.assertIn("already exists", str(cm.exception))
        with open(out) as f:
            self.assertEqual(f.read(), "precious\n")
        self.assertEqual(self.names(), ["memory.txt"])        # the temp file is gone too

    def test_the_new_file_is_written_through_a_temp_in_its_folder_and_flushed(self):
        out = self.path("memory.txt")
        synced, links = [], []
        real_fsync, real_link = os.fsync, os.link
        with mock.patch.object(memexport.os, "fsync", lambda fd: (synced.append(fd), real_fsync(fd))[1]), \
                mock.patch.object(memexport.os, "link", lambda a, b: (links.append((a, b)), real_link(a, b))[1]):
            memexport.export("P", out, radio_factory=FakeRadio)
        self.assertGreaterEqual(len(synced), 3)               # the file, the sidecar, the folder
        self.assertEqual(len(links), 1)
        self.assertEqual(os.path.dirname(links[0][0]), self.tmp)      # temp in the same folder
        self.assertEqual(links[0][1], out)
        self.assertEqual(self.names(), ["memory.txt", "memory.txt.sha256"])
        self.assertTrue(memexport.verify_sidecar(out))

    def test_without_hard_links_the_name_is_still_taken_exclusively(self):
        out = self.path("memory.txt")
        with mock.patch.object(memexport.os, "link", side_effect=OSError("no links here")):
            memexport.export("P", out, radio_factory=FakeRadio)
            with open(out, "w"):
                pass
            with self.assertRaises(FileExistsError):
                memexport.write_atomic(out, b"x", overwrite=False)
        self.assertEqual([n for n in self.names() if n.endswith(".tmp")], [])


class ExportFailures(Tmp):
    """F4: the reason is the cause."""

    def reason(self, factory):
        with self.assertRaises(memexport.MemoryUnavailable) as cm:
            memexport.export("PORT", self.path("m.txt"), radio_factory=factory)
        self.assertFalse(os.path.exists(self.path("m.txt")))
        return cm.exception

    def test_pyserial_missing(self):
        def f(port):
            raise ModuleNotFoundError("No module named 'serial'")
        e = self.reason(f)
        self.assertEqual(e.code, memexport.RC_NO_PYSERIAL)
        self.assertIn("pip install pyserial", str(e))
        self.assertNotIn("stock", str(e))

    def test_a_pin_lock(self):
        class RadioError(Exception):
            status = 5
        def f(port):
            raise RadioError(5)
        e = self.reason(f)
        self.assertEqual(e.code, memexport.RC_PIN)
        self.assertIn("PIN", str(e))
        self.assertNotIn("stock", str(e))

    def test_no_terminal_means_probably_stock(self):
        for exc in (TimeoutError("no HELLO answer"), ValueError("garbage")):
            def f(port, exc=exc):
                raise exc
            e = self.reason(f)
            self.assertEqual(e.code, memexport.RC_NO_TERMINAL)
            self.assertIn("stock firmware", str(e))

    def test_a_timeout_while_reading_the_dump(self):
        class Slow(FakeRadio):
            def cmd(self, line):
                raise TimeoutError("no frame")
        e = self.reason(Slow)
        self.assertEqual(e.code, memexport.RC_TIMEOUT)
        self.assertIn("timed out", str(e))
        self.assertNotIn("stock", str(e))

    def test_a_port_that_cannot_be_opened(self):
        def f(port):
            raise PermissionError(13, "Permission denied")
        e = self.reason(f)
        self.assertEqual(e.code, memexport.RC_NO_PORT)

    def test_main_exits_with_the_code_and_prints_the_reason(self):
        import io
        err = io.StringIO()
        with mock.patch.object(memexport, "export", side_effect=memexport.MemoryUnavailable("why", memexport.RC_PIN)), \
                mock.patch.object(sys, "stderr", err):
            self.assertEqual(memexport.main(["export", "P", self.path("x.txt")]), memexport.RC_PIN)
        self.assertIn("memory: why", err.getvalue())
        codes = [memexport.RC_OTHER, memexport.RC_NO_PYSERIAL, memexport.RC_PIN, memexport.RC_NO_TERMINAL,
                 memexport.RC_TIMEOUT, memexport.RC_NO_PORT]
        self.assertEqual(len(set(codes)), len(codes))


class Reply:
    """A fake link: answers each terminal line with what `answers` says (an exception is raised, as RadioError is)."""

    def __init__(self, answers):
        self.answers, self.sent = answers, []

    def cmd(self, line):
        self.sent.append(line)
        a = self.answers(line) if callable(self.answers) else self.answers[len(self.sent) - 1]
        if isinstance(a, Exception):
            raise a
        return a


GOOD = {"ch 1 146.520 name=Simplex": "Channel 1 saved", "ch 2 1 name=x": "Channel 2 saved (no name)",
        "zone 1 Local": "Zone 1 saved", "zone 2 Local": "Zone 2 unchanged", "preset 3 x": "Preset 3 saved",
        "home 1": "Home channel: 1", "home none": "No home channel",
        "set audio.volume 12": "0 7 7 1 Volume: 12 (not the default)\n"}


class LoadchGrammar(Tmp):
    """F3: a line counts as loaded only on the terminal's clear acceptance; everything else is a refusal."""

    def test_every_documented_acceptance_is_accepted(self):
        for line, reply in GOOD.items():
            self.assertIsNone(loadch.judge(line, reply), (line, reply))

    def test_refusals_and_anything_unclear_fail_closed(self):
        bad = [("ch 1 1", ""), ("ch 1 1", "   \n"),                                      # silence
               ("ch 1 1", "ch 1: rx: outside the radio's range"),                       # a refusal worded differently
               ("ch 1 1", "Channel 1 refused"), ("ch 1 1", "Channel 1 saved\nbut warning"),
               ("ch 1 1", "ch 1: no such channel"), ("ch 1 1", "Zone 1 saved"),       # another kind's acceptance
               ("zone 1 x", "zone 1: its name in quotes"), ("zone 1 x", "the radio is full or busy; try again"),
               ("home 5", "home: channel 5 doesn't exist"), ("home 5", "Home channel"),
               ("set a 1", "a: not changed"), ("set a 1", "load can't be in a load"),
               ("set a 1", "Line commands: not in this build."),
               ("ch 1 1", "refused (the text pack is missing: install this version's update file again)"),
               ("ch 1 1", "something entirely new"), ("set a 1", "ok")]
        for line, reply in bad:
            self.assertIsNotNone(loadch.judge(line, reply), (line, reply))

    def test_send_stops_at_the_first_line_not_clearly_accepted(self):
        lines = list(GOOD)
        replies = [GOOD[l] for l in lines]
        replies[2] = "zone 1: it said something we do not know"
        r = Reply(replies)
        with self.assertRaises(loadch.Refused) as cm:
            loadch.send(r, lines)
        self.assertEqual((cm.exception.no, cm.exception.line), (3, lines[2]))
        self.assertEqual(r.sent, lines[:3])                                       # nothing after the refusal

    def test_a_link_status_refusal_or_a_lost_link_is_a_refusal(self):
        class RadioError(Exception):
            pass
        for exc in (RadioError("invalid"), TimeoutError("lost"), OSError("cable pulled")):
            r = Reply([exc])
            with self.assertRaises(loadch.Refused) as cm:
                loadch.send(r, ["ch 1 146.520 name=x"])
            self.assertEqual(cm.exception.no, 1)

    def test_all_good_lines_load(self):
        lines = list(GOOD)
        self.assertEqual(loadch.send(Reply(lambda l: GOOD[l]), lines), len(lines))

    def test_main_reports_the_first_refusal_and_exit_status(self):
        f = self.path("f.txt")
        with open(f, "w") as fh:
            fh.write("ch 1 146.520 name=A\nch 2 146.940 name=B\n")

        class R:
            build = "test"
            def __init__(self, port):
                self.sent = []
            def cmd(self, line):
                if line == "dump":
                    return ""
                return "Channel 1 saved" if line.startswith("ch 1") else "ch 2: not understood"
        with self.assertRaises(SystemExit) as cm:
            loadch.main(["PORT", f], radio_factory=R)
        self.assertIn("line 2 refused", str(cm.exception))


class LoadchOfflineCheck(Tmp):
    """F5: `loadch.py - FILE --dry` validates the line grammar and says what it checked."""

    def check(self, text):
        f = self.path("f.txt")
        with open(f, "w") as fh:
            fh.write(text)
        return loadch.check_lines(f)

    def test_a_well_formed_file_passes(self):
        self.assertEqual(self.check(ti.MEMORY_TEXT + "home 1\npreset 2 x\nhome none\n"), [])

    def test_ill_formed_lines_are_each_reported_with_their_number(self):
        errs = self.check("# c\nzone 1 Local\nsat 1 2\nch x 1\nzone 2\nhome\nhome 0\nset\nch 4\n" + "ch 5 " + "9" * 300 + "\n")
        for n in (3, 4, 5, 6, 7, 8, 9, 10):
            self.assertTrue([e for e in errs if e.startswith(f"line {n}:")], (n, errs))
        self.assertFalse([e for e in errs if e.startswith("line 2:")])

    def test_empty_and_control_characters_are_refused(self):
        self.assertTrue(self.check("# nothing\n\n"))
        self.assertTrue(self.check("ch 1 1\x07\n"))

    def test_the_offline_dry_run_exits_nonzero_on_a_bad_file_and_opens_no_port(self):
        import io
        f = self.path("f.txt")
        with open(f, "w") as fh:
            fh.write("reboot now\n")
        with mock.patch.object(sys, "stdout", io.StringIO()) as out:
            with self.assertRaises(SystemExit) as cm:
                loadch.main(["-", f, "--dry"], radio_factory=lambda p: self.fail("a port was opened"))
        self.assertIn("not a load command", str(cm.exception))
        fg = self.path("g.txt")
        with open(fg, "w") as fh:
            fh.write(ti.MEMORY_TEXT)
        with mock.patch.object(sys, "stdout", io.StringIO()) as out:
            loadch.main(["-", fg, "--dry"], radio_factory=lambda p: self.fail("a port was opened"))
        self.assertIn("well formed", out.getvalue())
        self.assertIn("grammar only", out.getvalue())


class Docs(unittest.TestCase):
    """F5 and F6: the docs say what the checks cover, and that Region and Callsign are not carried."""
    ROOT = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))

    def text(self, *p):
        with open(os.path.join(self.ROOT, *p)) as f:
            return f.read()

    def test_docs(self):
        for doc in (self.text("docs", "lodestone", "BACKUP.md"), self.text("README.md")):
            self.assertNotIn("checks the file on its own", doc)
            self.assertIn("Region", doc)
            self.assertIn("Callsign", doc)
        b = self.text("docs", "lodestone", "BACKUP.md")
        self.assertIn("grammar", b)
        self.assertIn("does not ask the radio", b)
        self.assertIn("PIN", b)


# keep unittest from re-running test_install's tests under this class
for _n in [n for n in dir(ti.Install) if n.startswith("test_")]:
    setattr(Walk, _n, None)

if __name__ == "__main__":
    unittest.main()
