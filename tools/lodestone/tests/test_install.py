"""lodestone-install.py driven by scripted answers, with fake commands: no radio, no GitHub, nothing flashed.
Checks the order of the steps and that nothing flashes unless FLASH is typed.

    python3 -m unittest discover -s tools/lodestone/tests"""
import argparse
import datetime
import hashlib
import importlib.util
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import synthetic  # noqa: E402

spec = importlib.util.spec_from_file_location("lodestone_install", os.path.join(os.path.dirname(HERE),
                                                                                 "lodestone-install.py"))
inst = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inst)

import memexport as memory  # noqa: E402

NOW = datetime.datetime(2026, 11, 29, 12, 0, 0)
MEMORY_TEXT = "# Ferrite dump v1, firmware 0.9\nset audio.volume 12\nzone 1 Local\nch 1 146.520 name=Simplex\n"
SSB_OUT = f"{os.devnull}: 4800 bytes, 600 records in 6 block(s), at 0x08007000, sha256 {'ab' * 32}\n"


class Fake:
    """The commands the installer runs, recorded; backup.py's makes a synthetic verified folder."""

    def __init__(self, gh_ok=True, dry_ok=True, tmp=None, mem_ok=True, loadch_rc=0, mem_rc=2):
        self.calls, self.gh_ok, self.dry_ok, self.tmp = [], gh_ok, dry_ok, tmp
        self.mem_ok, self.loadch_rc, self.mem_rc = mem_ok, loadch_rc, mem_rc

    def run(self, cmd, capture=False):
        self.calls.append(cmd)
        name = os.path.basename(cmd[1]) if len(cmd) > 1 else cmd[0]
        if name == "backup.py":
            synthetic.backup_folder(cmd[3], cmd[cmd.index("--stock-btf") + 1],
                                    cmd[cmd.index("--reader-btf") + 1])
            return 0, ""
        if name == "ssbpatch.py":
            return 0, SSB_OUT
        if cmd[0] == "gh" and cmd[2] == "view":
            return (0, "v0.1.0\n") if self.gh_ok else (1, "")
        if cmd[0] == "gh" and cmd[2] == "download":
            dest = cmd[cmd.index("--dir") + 1]
            release(dest)
            return 0, ""
        if name == "flash.py":
            return (0, "") if "--dry-run" in cmd or self.dry_ok else (1, "")
        if name == "memexport.py":
            if self.mem_ok:
                with open(cmd[4], "w") as f:
                    f.write(MEMORY_TEXT)
                memory.write_sidecar(cmd[4])
                return 0, ""
            return self.mem_rc, ""
        if name == "loadch.py":
            if "--dry" in cmd:
                return self.loadch_rc, "dry: 3 lines would be sent\n"
            return self.loadch_rc, "\nloaded 3 lines\n"
        raise AssertionError(f"unexpected command {cmd}")

    def kinds(self):
        out = []
        for c in self.calls:
            name = os.path.basename(c[1]) if len(c) > 1 else c[0]
            if name == "flash.py":
                target = "reader" if "--stock-btf" in c else "lodestone"
                out.append(f"{'dry' if '--dry-run' in c else 'FLASH'}-{target}")
            elif name == "loadch.py":
                out.append("loadch-dry-offline" if c[2] == "-" else "loadch-dry" if "--dry" in c else "LOADCH")
            elif c[0] == "gh":
                out.append(f"gh-{c[2]}")
            else:
                out.append(name)
        return out


def release(dest, bad=False):
    os.makedirs(dest, exist_ok=True)
    sums = []
    for kind in ("rx", "tx"):
        n = f"lodestone-0.1.0-{kind}.ffw"
        data = f"synthetic {kind}".encode()
        with open(os.path.join(dest, n), "wb") as f:
            f.write(data)
        sums.append(f"{hashlib.sha256(b'other' if bad else data).hexdigest()}  {n}")
    with open(os.path.join(dest, "SHA256SUMS"), "w") as f:
        f.write("\n".join(sums) + "\n")


class Install(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-install-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)      # a folder this test made itself
        self.reader = os.path.join(self.tmp, "ferrite-reader.btf")
        with open(self.reader, "wb") as f:
            f.write(synthetic.btf.pack(synthetic.image(synthetic.restorable_backup.READER_MARK, size=0x2000)))
        synthetic.restorable_backup.record_reader_build(self.reader)
        self.stock = os.path.join(self.tmp, "STOCK.BTF")
        synthetic.stock_btf(self.stock)
        self.said = []

    def go(self, answers, fake=None, local=None, memory=None, chirp=None, chirp_start=1, dry_run=False,
           mem_answer=("n",)):
        """`mem_answer` is the answer to step 1's question (skipped for --memory, --chirp or --dry-run)."""
        answers = (list(mem_answer) if not (memory or chirp or dry_run) else []) + list(answers)
        fake = fake or Fake(tmp=self.tmp)
        self.backups = tempfile.mkdtemp(dir=self.tmp, prefix="backups-")
        args = argparse.Namespace(local=local, reader=self.reader, backups=self.backups, stock_btf=self.stock,
                                  downloads=os.path.join(self.tmp, "downloads"), memory=memory, chirp=chirp,
                                  chirp_start=chirp_start,
                                  dry_run=dry_run)
        it = iter(answers)
        asked = []

        def ask(q):
            asked.append(q)
            return next(it)

        i = inst.Installer(args, ask=ask, run=fake.run, ports=lambda: ["/dev/ttyUSB0", "/dev/ttyUSB1"],
                           say=self.said.append, now=lambda: NOW, pause=lambda q: "")  # auto-Enter at the walkthrough pauses
        rc = i.main()
        self.assertRaises(StopIteration, next, it)          # every scripted answer was asked for
        return rc, fake, asked, i

    def full(self, last):
        return ["y", "0.29", "2", "y", "FLASH", "y", "y", "tx", last]

    def test_everything_in_order_and_flashed_on_FLASH(self):
        rc, fake, asked, i = self.go(self.full("FLASH"))
        self.assertEqual(rc, 0)
        self.assertEqual(fake.kinds(), ["dry-reader", "FLASH-reader", "backup.py", "ssbpatch.py", "gh-view",
                                        "gh-download", "dry-lodestone", "FLASH-lodestone"])
        real = fake.calls[-1]
        self.assertEqual(real[2], "/dev/ttyUSB1")
        self.assertTrue(real[3].endswith("lodestone-0.1.0-tx.ffw"))
        backup = os.path.join(self.backups, "2026-11-29-120000")
        self.assertEqual(real[real.index("--backup") + 1], os.path.join(backup, "flash.bin"))
        self.assertEqual(real[real.index("--ssb-from") + 1], self.stock)
        self.assertIn("--dev-unsigned", real)
        self.assertEqual(fake.calls[-2][2:4], ["--dry-run", "-"])
        self.assertEqual(fake.calls[-2][5:], real[4:])
        self.assertIn("[y/N]", asked[0])
        self.assertIn("Back up this radio (SPI flash, stock firmware, marker, icons, calibration) now?", asked[1])

    def test_nothing_flashes_without_FLASH(self):
        for last in ("", "flash", "yes", "y", "FLASH!", " FLASHX"):
            rc, fake, _, _ = self.go(self.full(last))
            self.assertEqual(rc, 1, last)
            self.assertNotIn("FLASH-lodestone", fake.kinds(), last)
            self.assertEqual(fake.kinds()[-1], "dry-lodestone", last)

    def test_the_reader_is_not_loaded_without_FLASH(self):
        rc, fake, _, _ = self.go(["y", "0.29", "1", "y", "ok"])
        self.assertEqual(rc, 1)
        self.assertEqual(fake.kinds(), ["dry-reader"])

    def test_incorrect_or_unconfirmed_stock_version_stops_before_port(self):
        for observed in ("", "0.28"):
            with self.subTest(observed=observed):
                rc, fake, asked, _ = self.go(["y", observed])
                self.assertEqual(rc, 1)
                self.assertEqual(fake.calls, [])
                self.assertTrue(any("Stock BTF software version: 0.29" in line for line in self.said))
                self.assertFalse(any("Which port" in question for question in asked))

    def test_no_backup_no_flashing(self):
        rc, fake, _, _ = self.go(["", ""])                  # Enter at the backup question, and no folder
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertTrue(any("never flashes without a verified backup" in s for s in self.said))

    def test_an_unverified_existing_backup_is_refused(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        with open(os.path.join(d, "flash.bin"), "ab") as f:
            f.write(b"\x00")
        rc, fake, _, _ = self.go(["n", d])
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])

    def test_an_existing_backup_and_a_local_build(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        dist = os.path.join(self.tmp, "dist")
        release(os.path.join(dist, "lodestone-0.1.0"))
        rc, fake, _, _ = self.go(["n", d, "n", "y", "", "1", "FLASH"], local=dist)
        self.assertEqual(rc, 0)
        self.assertEqual(fake.kinds(), ["dry-lodestone", "FLASH-lodestone"])
        self.assertTrue(fake.calls[-1][3].endswith("lodestone-0.1.0-rx.ffw"))
        self.assertNotIn("--ssb-from", fake.calls[-1])

    def test_a_bad_checksum_stops_before_flashing(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        dist = os.path.join(self.tmp, "dist")
        release(os.path.join(dist, "lodestone-0.1.0"), bad=True)
        rc, fake, _, _ = self.go(["n", d, "n", "y", "rx"], local=dist)
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertTrue(any("SHA256SUMS" in s for s in self.said))

    def test_no_release_offers_local(self):
        d = synthetic.backup_folder(os.path.join(self.tmp, "old"))
        rc, fake, _, _ = self.go(["n", d, "n", "y", "rx"], fake=Fake(gh_ok=False))
        self.assertEqual(rc, 1)
        self.assertEqual(fake.kinds(), ["gh-view"])
        self.assertTrue(any("--local" in s for s in self.said))

    def test_a_port_is_never_assumed(self):
        rc, fake, asked, _ = self.go(["y", "0.29", ""])            # yes to the backup, Enter at the port question
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertIn("Which port", asked[3])

    # --chirp: convert a CHIRP CSV export first, then the exact existing step 6 flow.

    CHIRP_CSV = ("Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,"
                 "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment\n"
                 "1,Simplex Test,146.52000,,,,,127.3,,,,,FM,5.0,,,Local simplex\n"
                 "2,Marine,156.80000,,,,,,,,,,FM,5.0,,,Out of band\n")

    def write_chirp(self):
        src = os.path.join(self.tmp, "my-chirp.csv")
        with open(src, "w") as f:
            f.write(self.CHIRP_CSV)
        return src

    def test_chirp_converts_then_uploads_like_memory(self):
        src = self.write_chirp()
        # step 1 now offers the export first (the restorable copy), so the answers lead with it
        rc, fake, asked, i = self.go(["y", "2", "y", "0.29", "y", "FLASH", "y", "y", "tx", "FLASH",
                                      "y", "", "UPLOAD"], chirp=src)
        self.assertEqual(rc, 0)
        out = os.path.join(self.tmp, "chirp-memory.txt")
        self.assertTrue(os.path.isfile(out))
        self.assertTrue(os.path.isfile(out + ".sha256"))
        self.assertIn('ch 1 "Simplex Test" 146.52000 offset=simplex mode=FM tone=off',
                      open(out).read())
        self.assertTrue(any("1 channel(s) converted from channel 1, 1 row(s) skipped" in s for s in self.said))
        self.assertTrue(any("skipped (receive or transmit frequency outside the same US amateur band)" in s
                            for s in self.said))
        self.assertEqual(fake.kinds(), ["memexport.py", "dry-reader", "FLASH-reader", "backup.py", "ssbpatch.py",
                                        "gh-view", "gh-download", "dry-lodestone", "FLASH-lodestone",
                                        "loadch-dry-offline", "loadch-dry", "LOADCH"])
        self.assertEqual(fake.calls[-1][3], out)            # the converted file is what loadch uploads
        self.assertEqual(i.memory, out)
        backup_memory = os.path.join(i.backup, "memory.txt")   # the restorable copy of the old channels
        self.assertTrue(os.path.isfile(backup_memory))
        self.assertTrue(os.path.isfile(backup_memory + ".sha256"))
        self.assertEqual(backup_memory, i.exported)
        self.assertTrue(any("writes channels 1 to 1" in s and "replaces" in s for s in self.said))
        self.assertTrue(any("--chirp-start N" in s for s in self.said))
        self.assertTrue(any("restorable copy" in s for s in self.said))

    def test_chirp_start_places_the_list_and_the_warning_says_so(self):
        src = self.write_chirp()
        rc, fake, _, i = self.go(["n"] + self.full("FLASH") + ["y", "", "UPLOAD"], chirp=src, chirp_start=5)
        self.assertEqual(rc, 0)
        self.assertEqual(i.memory, os.path.join(self.tmp, "chirp-memory.txt"))
        self.assertIn("ch 5 ", open(i.memory).read())
        self.assertTrue(any("writes channels 5 to 5" in s for s in self.said))
        self.assertFalse(any("restorable copy" in s for s in self.said))   # export declined: no copy line
        self.assertNotIn("memexport.py", fake.kinds())

    def test_chirp_with_an_altered_name_still_runs(self):
        # convert() appends "name altered" notes to its report; the installer must not depend on the
        # summary line being last (49aa972 crashed with AttributeError on any altered name)
        src = os.path.join(self.tmp, "uni.csv")
        with open(src, "w", encoding="utf-8") as f:
            f.write("Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,"
                    "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment\n"
                    "1,Ünïcode名,146.52000,,,,,127.3,,,,,FM,5.0,,,\n")
        rc, fake, _, i = self.go(["n"] + self.full("FLASH") + ["y", "", "UPLOAD"], chirp=src)
        self.assertEqual(rc, 0)
        out = os.path.join(self.tmp, "chirp-memory.txt")
        self.assertEqual(i.memory, out)
        self.assertEqual(i.chirp_first, 1)
        self.assertEqual(i.chirp_last, 1)
        self.assertIn('ch 1 "n code" 146.52000 offset=simplex mode=FM tone=off', open(out).read())
        self.assertTrue(any("name altered" in s for s in self.said))
        self.assertEqual(fake.calls[-1][3], out)

    def test_chirp_upload_still_requires_typing_UPLOAD(self):
        src = self.write_chirp()
        rc, fake, _, _ = self.go(["n"] + self.full("FLASH") + ["y", "", "upload"], chirp=src)  # not the word
        self.assertEqual(rc, 0)
        self.assertNotIn("LOADCH", fake.kinds())
        self.assertIn("loadch-dry-offline", fake.kinds())            # the checks ran, the upload did not

    def test_chirp_conversion_failure_stops_before_anything(self):
        src = os.path.join(self.tmp, "bad.csv")
        with open(src, "w") as f:
            f.write("Name,Comment\nNothing,here\n")                  # no Frequency column
        rc, fake, _, _ = self.go([], chirp=src)                      # stops at step 1: no questions asked
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])                     # step 1 stopped: nothing backed up or flashed
        self.assertTrue(any("could not be converted" in s and "no Frequency column" in s for s in self.said))
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "chirp-memory.txt")))

    def test_chirp_conflicts_with_memory(self):
        src = self.write_chirp()
        rc, fake, _, _ = self.go([], memory=os.path.join(self.tmp, "m.txt"), chirp=src)
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertTrue(any("--memory and --chirp" in s for s in self.said))

    def test_chirp_refuses_an_existing_converted_file_and_the_repo(self):
        src = self.write_chirp()
        out = os.path.join(self.tmp, "chirp-memory.txt")
        with open(out, "w") as f:
            f.write("earlier run\n")
        rc, fake, _, _ = self.go([], chirp=src)
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertTrue(any("already exists" in s for s in self.said))
        self.assertEqual(open(out).read(), "earlier run\n")          # nothing was overwritten
        # and it never writes into the repository checkout
        rc, fake, _, _ = self.go([], chirp="README.md")
        self.assertEqual(rc, 1)
        self.assertEqual(fake.calls, [])
        self.assertTrue(any("this repository" in s for s in self.said))

    def test_chirp_dry_run_says_the_converted_file_was_written(self):
        src = self.write_chirp()
        verified = synthetic.backup_folder(os.path.join(self.tmp, "bk"), self.stock, self.reader)
        rc, fake, _, _ = self.go([verified, "n", "n"], chirp=src, dry_run=True)
        self.assertTrue(any("--dry-run --chirp" in s and "was written" in s for s in self.said))
        self.assertTrue(os.path.isfile(os.path.join(self.tmp, "chirp-memory.txt")))
        self.assertNotIn("LOADCH", fake.kinds())


if __name__ == "__main__":
    unittest.main()
