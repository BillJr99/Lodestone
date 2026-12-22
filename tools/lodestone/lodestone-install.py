#!/usr/bin/env python3
"""Lodestone's guided install: back up the radio's memory and firmware, find the SSB patch in your stock firmware,
get Lodestone, flash it, then upload your memory.

    python3 tools/lodestone/lodestone-install.py                    # the latest release from GitHub
    python3 tools/lodestone/lodestone-install.py --local dist       # a dist/lodestone-X.Y.Z/ folder you built
    python3 tools/lodestone/lodestone-install.py --reader target/ferrite-reader.btf --backups ../radio-backups
    python3 tools/lodestone/lodestone-install.py --memory my-channels.txt   # upload this file after the flash
    python3 tools/lodestone/lodestone-install.py --chirp my-chirp.csv       # convert a CHIRP CSV export, then upload it
    python3 tools/lodestone/lodestone-install.py --dry-run          # walk through it, opening no port
    python3 tools/lodestone/lodestone-install.py --walkthrough-only # print the physical walkthrough only

Interactive, one step at a time. Every step says what it will do and asks first, and every question defaults to No:
pressing Enter skips the step. The radio is only ever flashed after a dry run passes and you type the word FLASH, and memory is only uploaded
after a dry run of the file and you type the word UPLOAD.

  1. Export the memory (channels, zones, presets, settings; tools/lodestone/memexport.py) when Lodestone or Ferrite
     is already running on the radio. Stock firmware and the backup reader have no link terminal, so nothing
     can be exported from them: the full SPI backup in step 2 still holds stock's memories, but no tool here
     converts them into a file Lodestone loads. The export is saved into the backup folder with a SHA-256.
  2. Back up the radio (tools/lodestone/backup.py) into a new dated folder outside this repository, after loading
     the read-only reader image if you ask for that; or point to a backup folder you already have. Either way
     the backup is checked against its manifest, and without a verified backup the installer stops.
  3. Find the SI4732 SSB patch in your stock firmware (.BTF from Radtel): tools/ssbpatch.py shows what it found.
  4. Get Lodestone: the newest GitHub release of this repository (gh release download, SHA256SUMS checked), or
     with --local a folder built by tools/lodestone/release-build.sh. You choose the rx or tx image.
  5. Show the exact tools/flash.py command, run it with --dry-run, and flash only when you type FLASH.
  6. After the radio restarts into Lodestone, upload the memory with tools/loadch.py: its offline check, then its
     dry run against the radio, then the real upload only when you type UPLOAD. You can skip it.

It never picks a serial port by itself: it lists the cables it sees and asks.
"""
import argparse
import datetime
import glob
import hashlib
import importlib.util
import os
import re
import shlex
import subprocess
import sys
import shutil
import traceback

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import memexport as memfile  # noqa: E402
import restorable_backup  # noqa: E402
import loadch  # noqa: E402  (its check_lines is the offline grammar check; importing it opens no port)
import walkthrough  # noqa: E402  (the physical walkthrough: what you do at the radio, step by step)

_chirp_convert = None


def chirp_convert():
    """tools/lodestone/chirp-convert.py (its name has a dash) loaded once, as the module chirp_convert."""
    global _chirp_convert
    if _chirp_convert is None:
        spec = importlib.util.spec_from_file_location("chirp_convert", os.path.join(HERE, "chirp-convert.py"))
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
        _chirp_convert = m
    return _chirp_convert

TOOLS = os.path.dirname(HERE)
REPO = os.path.dirname(TOOLS)
RELEASE_REPO = "BillJr99/Lodestone"
CONFIRM = "FLASH"
UPLOAD = "UPLOAD"
STEPS = 6


def memory_problems(path):
    """Everything wrong with a memory file before it may be uploaded (empty list: usable): readable, only load lines,
    well formed for the terminal's load, and its SHA-256 sidecar matching when there is one."""
    errs = memfile.validate(path)
    if not errs:
        errs = loadch.check_lines(path)
    if os.path.exists(path + ".sha256") and not memfile.verify_sidecar(path):
        errs.append("its SHA-256 sidecar does not match the file")
    return errs


REGION_NOTE = ("Region and Callsign are not in the dump, so the upload cannot restore them: after the flash, set "
               "Region (0 9 4) and Callsign (0 8 6) on the radio again.")

EXPORT_FAILURES = {
    memfile.RC_NO_PYSERIAL: "pyserial is not installed (pip install pyserial), so no port can be opened.",
    memfile.RC_PIN: "The radio is PIN-locked: memexport and loadch have no PIN option, so they cannot export or load "
                    "on it. Turn the lock off on the radio, or use --memory FILE.",
    memfile.RC_NO_TERMINAL: "No Lodestone terminal answered: the radio is probably running stock firmware or the "
                            "reader (or the cable or radio is off).",
    memfile.RC_TIMEOUT: "The radio stopped answering while its memory was being read (a timeout): check the cable and "
                        "try again.",
    memfile.RC_NO_PORT: "The port could not be opened (not plugged in, or another program holds it).",
}


def python():
    venv = os.path.join(REPO, ".venv", "bin", "python")
    return venv if os.path.exists(venv) else sys.executable


def inside_repo(path):
    p, r = os.path.realpath(path), os.path.realpath(REPO)
    return os.path.commonpath([p, r]) == r


def verify_backup(d):
    """Check the same original-firmware recovery bundle the flasher requires."""
    if inside_repo(d):
        return [f"{d} is inside this repository: backups are kept outside it"]
    return restorable_backup.verify_backup(d)


def check_sums(folder, names):
    """Problems checking `names` in `folder` against its SHA256SUMS (sha256sum format)."""
    p = os.path.join(folder, "SHA256SUMS")
    if not os.path.isfile(p):
        return [f"no SHA256SUMS in {folder}"]
    sums = {}
    with open(p) as f:
        for line in f:
            parts = line.split()
            if len(parts) == 2:
                sums[parts[1].lstrip("*")] = parts[0].lower()
    errs = []
    for n in names:
        fp = os.path.join(folder, n)
        if n not in sums:
            errs.append(f"{n} is not listed in SHA256SUMS")
        elif not os.path.isfile(fp):
            errs.append(f"{n} is missing")
        else:
            with open(fp, "rb") as f:
                if hashlib.sha256(f.read()).hexdigest() != sums[n]:
                    errs.append(f"{n} does not match SHA256SUMS (a damaged or tampered download)")
    return errs


def candidate_ports():
    """Serial ports that might be the programming cable (never opened here)."""
    found = []
    try:
        from serial.tools import list_ports
        found = [p.device for p in list_ports.comports()]
    except Exception:  # noqa: BLE001  (pyserial missing: fall back to the usual names)
        for pat in ("/dev/ttyUSB*", "/dev/ttyACM*", "/dev/cu.usbserial*", "/dev/cu.wchusbserial*"):
            found += glob.glob(pat)
    return sorted(set(found))


def real_run(cmd, capture=False):
    """Runs a command; (exit status, its output when captured)."""
    try:
        r = subprocess.run(cmd, capture_output=capture, text=True)
    except OSError as e:
        print(f"lodestone-install: real_run: {type(e).__name__}: {e}", file=sys.stderr)
        traceback.print_exc()
        return 127, ""
    if capture and r.stderr:
        print(r.stderr, end="", file=sys.stderr)
    return r.returncode, (r.stdout or "") if capture else ""


UNTESTED_WARNING = (
    "UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. "
    "If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, "
    "injury, license violations or legal trouble. Transmit only with a license for the band.")


class Stop(Exception):
    """The installer stops here (the reason is printed)."""


class Installer:
    def __init__(self, args, ask=input, run=real_run, ports=candidate_ports, say=print, now=None, pause=None):
        self.a, self.ask_raw, self.run, self.ports, self.say = args, ask, run, ports, say
        self.now = now or datetime.datetime.now
        self.pause = pause  # None: the walkthrough waits for Enter on stdin; a callable answers instead (tests)
        self.port = None
        self.backup = None
        self.stock = None
        self.original = None
        self.image = None
        self.memory = None      # the memory file to upload after the flash (exported, from --memory, or converted)
        self.exported = None    # the step 1 export: the restorable copy of the channels the upload replaces
        self.chirp_first = self.chirp_last = 0  # the channel range the converted file writes (with --chirp)
        self.dry = bool(getattr(args, "dry_run", False))
        self.Stop = Stop                     # the walkthrough raises it to stop safely at a pause
        self.walk = walkthrough.Walker(self)

    # -- asking --

    def ask(self, q):
        try:
            return self.ask_raw(q).strip()
        except EOFError:
            return ""

    def yes(self, q):
        return self.ask(f"{q} [y/N] ").lower() in ("y", "yes")

    def lines(self, *lines):
        for line in lines:
            self.say(line)

    def plan(self, *lines):
        self.say("")
        for line in lines:
            self.say(line)

    def show(self, cmd):
        self.say("  $ " + " ".join(shlex.quote(c) for c in cmd))

    def pick_port(self):
        if self.port:
            return self.port
        self.walk.run("port")
        ports = self.ports()
        self.say("Serial ports seen now (the programming cable is usually a USB serial adapter):")
        for i, p in enumerate(ports, 1):
            self.say(f"  {i}. {p}")
        if not ports:
            self.say("  (none: plug the cable in, or type its device path)")
        ans = self.ask("Which port is the radio's programming cable? (number or path, Enter to stop) ")
        if not ans:
            raise Stop("no port chosen")
        if ans.isdigit() and 1 <= int(ans) <= len(ports):
            self.port = ports[int(ans) - 1]
        else:
            self.port = ans
        self.say(f"Using {self.port}")
        return self.port

    def confirm_port_after_flash(self):
        """The radio restarts after a flash and its cable may come back as another device: offer the port from before,
        defaulting to keeping it, or list the ports again and choose."""
        if not self.port:
            return self.pick_port()
        ans = self.ask(f"Keep {self.port} for the upload, or choose the port again? "
                       "[Enter keeps it; type c to list the ports again] ")
        if ans.lower() in ("", "k", "keep"):
            self.say(f"Using {self.port}")
            return self.port
        self.port = None
        return self.pick_port()

    def confirm_flash(self, what):
        ans = self.ask(f"Type {CONFIRM} to {what} now (anything else stops, nothing is sent): ")
        return ans == CONFIRM

    # -- the steps --

    def stage_path(self):
        parent = os.path.abspath(os.path.expanduser(self.a.backups))
        return os.path.join(parent, "memory-" + self.now().strftime("%Y-%m-%d-%H%M%S") + ".txt")

    def step_memory(self):
        self.plan(f"Step 1 of {STEPS}: export the radio's memory (channels, zones, presets, settings).",
                  "  This reads the radio's terminal `dump` over the link (tools/lodestone/memexport.py, read only) into a",
                  "  text file that tools/loadch.py loads back after the flash. It only works while Lodestone (or",
                  "  Ferrite) is running on the radio. It must come before step 2: the backup's reader image replaces",
                  "  the running firmware. Stock firmware and the reader have no link terminal, so they cannot export.")
        if self.a.memory and getattr(self.a, "chirp", None):
            raise Stop("--memory and --chirp are two ways to choose the uploaded memory: give one, not both. "
                       "Nothing was backed up, flashed or sent")
        if getattr(self.a, "chirp", None):
            src = os.path.abspath(os.path.expanduser(self.a.chirp))
            if not os.path.isfile(src):
                raise Stop(f"--chirp {self.a.chirp}: no such file. Nothing was backed up, flashed or sent")
            conv = chirp_convert()
            dest_dir = self.backup if self.backup and os.path.isdir(self.backup) else os.path.dirname(src) or "."
            if inside_repo(dest_dir):
                raise Stop(f"--chirp would write its converted memory into this repository ({dest_dir}). "
                           "Copy the CSV somewhere else first. Nothing was backed up, flashed or sent")
            dst = os.path.join(dest_dir, "chirp-memory.txt")
            if os.path.exists(dst):
                raise Stop(f"{dst} already exists: move or rename it first. Nothing was backed up, flashed or sent")
            converted = False
            try:
                try:
                    report = conv.convert_file(src, dst, start=self.a.chirp_start)
                except (conv.ConvertError, OSError, UnicodeDecodeError) as e:
                    raise Stop(f"--chirp {self.a.chirp} could not be converted ({e}). Nothing was backed up, "
                               "flashed or sent")
                converted = True
                for line in report:
                    self.say("  " + line)
                errs = memory_problems(dst)
                if errs:
                    raise Stop(f"the converted memory {dst} is not usable ({'; '.join(errs)}). Nothing was backed "
                               "up, flashed or sent")
                self.memory = dst
                m = re.search(r"(\d+) channel\(s\) converted from channel (\d+)", "\n".join(report))
                self.chirp_first, self.chirp_last = int(m.group(2)), int(m.group(2)) + int(m.group(1)) - 1
                self.say(f"  Converted to {dst}; it will be uploaded after the flash, and step 6 still asks you to "
                         "type UPLOAD.")
                if self.dry:
                    self.say(f"  (--dry-run --chirp: the converted file {dst} (+ .sha256) was written; no port was "
                             "opened.)")
                self.say("  " + REGION_NOTE)
            except BaseException:
                # this run wrote the converted file: take it back so a rerun starts clean
                if converted:
                    for f in (dst, dst + ".sha256"):
                        try:
                            os.unlink(f)
                        except OSError:
                            pass
                raise
            # fall through: with --chirp the step 1 export is still offered, so the channels the upload
            # replaces are kept as a restorable copy
        elif self.a.memory:
            self.memory = os.path.abspath(os.path.expanduser(self.a.memory))
            errs = memory_problems(self.memory)
            if errs:
                self.memory = None
                raise Stop(f"--memory {self.a.memory} is not usable ({'; '.join(errs)}). Nothing was backed up, "
                           "flashed or sent: fix or drop the file and run again")
            self.say(f"  --memory {self.memory}: checked, and it will be uploaded after the flash; nothing is exported.")
            self.say("  " + REGION_NOTE)
            return
        if self.dry:
            self.say("  (dry run: no port is opened, so nothing is exported.)")
            return
        if not self.yes("Is Lodestone or Ferrite running on the radio now, and export its memory?"):
            self.lines("  Not exporting. If the radio runs stock, the full SPI backup in step 2 holds its memories in",
                     "  stock's own format (flash.bin), but this repository has no tool that turns them into a file",
                     "  Lodestone loads: re-enter them, or use --memory FILE with a file you keep from elsewhere.")
            return
        port = self.pick_port()
        out = self.stage_path()
        cmd = [python(), os.path.join(HERE, "memexport.py"), "export", port, out]
        self.show(cmd)
        os.makedirs(os.path.dirname(out), exist_ok=True)
        rc = self.run(cmd)[0]
        if rc != 0:
            why = EXPORT_FAILURES.get(rc, "The memory could not be read (the reason is printed above).")
            self.lines("  " + why, "  Going on without a memory export; the SPI backup still holds stock's memories.")
            return
        errs = memory_problems(out)
        if errs:
            self.say("  The export did not verify: " + "; ".join(errs) + ". Going on without it.")
            return
        self.exported = out
        if not getattr(self.a, "chirp", None):
            self.memory = out
        self.say(f"  Memory exported to {out} (SHA-256 in {out}.sha256).")
        self.say("  " + REGION_NOTE)

    def attach_memory(self):
        """Moves the step 1 memory export into the verified backup folder, with its SHA-256 sidecar.

        With --chirp the upload keeps using the converted file; the export is the restorable copy of what
        the upload replaces."""
        m = self.exported
        if not m or self.a.memory or not self.backup \
                or not os.path.dirname(m) == os.path.dirname(self.stage_path()):
            return
        dest = os.path.join(self.backup, "memory.txt")
        if os.path.exists(dest) or inside_repo(self.backup):
            self.say(f"  The memory export stays at {m} (not copied into {self.backup}).")
            return
        shutil.move(m, dest)
        os.replace(m + ".sha256", dest + ".sha256")
        memfile.write_sidecar(dest)
        self.exported = dest
        if self.memory == m:
            self.memory = dest
        self.say(f"  Memory saved into the backup as {dest} (SHA-256 in memory.txt.sha256).")

    def step_backup(self):
        self.plan(f"Step 2 of {STEPS}: back up the radio's firmware.",
                  "  The radio's whole SPI flash (with its factory calibration), the MCU flash (the stock marker and",
                  "  menu icons) and a manifest go into a new dated folder outside this repository. The backup runs",
                  "  through the read-only reader image. Loading it overwrites the first stock application pages.",
                  "  Keep Radtel's official stock BTF for your exact radio and original revision before proceeding.")
        if not self.dry and self.yes("Back up this radio (SPI flash, stock firmware, marker, icons, calibration) now?"):
            self.do_backup()
        else:
            d = self.ask("Folder of an existing verified backup (Enter to stop; no flashing without a backup): ")
            if not d:
                raise Stop("no backup: the installer never flashes without a verified backup")
            d = os.path.abspath(os.path.expanduser(d))
            errs = verify_backup(d)
            if errs:
                raise Stop(f"{d} is not a verified backup:\n  " + "\n  ".join(errs))
            self.backup = d
        if self.original is None:
            self.original = os.path.join(self.backup, "stock-original.BTF")
        self.say(f"Verified backup and stock restore image: {self.backup}")
        self.attach_memory()

    def do_backup(self):
        original = getattr(self.a, "stock_btf", None) or self.ask("Official stock BTF for this radio (Enter to stop): ")
        if not original:
            raise Stop("keep your matching stock BTF before loading the reader")
        self.original = os.path.abspath(os.path.expanduser(original))
        reader = os.path.abspath(self.a.reader)
        try:
            version = restorable_backup.validate_pair(self.original, reader)
            self.say(f"  Stock BTF software version: {version}")
            observed = self.ask("Type the stock software version from your radio's About page (Enter to stop): ")
            restorable_backup.confirm_stock_version(version, observed)
        except (OSError, restorable_backup.BackupError) as e:
            raise Stop(f"stock or reader preflight failed: {e}") from e
        port = self.pick_port()
        self.walk.run("reader")
        self.plan("  The reader image must be running on the radio. If it is not yet, it is loaded through the stock",
                  f"  bootloader from {reader} (build it with tools/mkbtf.sh reader).")
        if self.yes("Load the reader image onto the radio now (skip if it is already running)?"):
            args = [reader, "--stock-btf", self.original, "--stock-version", observed]
            flasher = [python(), os.path.join(TOOLS, "flash.py")]
            dry = flasher + ["--dry-run", "-"] + args
            real = flasher + [port] + args
            self.say("  Checking it first (dry run, no radio):")
            self.show(dry)
            if self.run(dry)[0] != 0:
                raise Stop("the reader image failed its dry run")
            self.say("  Then this loads it (the stock firmware stops running until stock or Lodestone is flashed):")
            self.show(real)
            if not self.confirm_flash("load the reader image"):
                raise Stop("the reader was not loaded")
            if self.run(real)[0] != 0:
                raise Stop("loading the reader failed")
        parent = os.path.abspath(os.path.expanduser(self.a.backups))
        out = os.path.join(parent, self.now().strftime("%Y-%m-%d-%H%M%S"))
        if inside_repo(out):
            raise Stop(f"{out} is inside this repository: pass --backups with a folder outside it")
        cmd = [python(), os.path.join(HERE, "backup.py"), port, out, "--stock-btf", self.original,
               "--reader-btf", reader]
        self.say(f"  The backup goes into {out} (a new folder):")
        self.show(cmd)
        self.walk.run("backup")
        os.makedirs(parent, exist_ok=True)
        if self.run(cmd)[0] != 0:
            raise Stop("the backup failed or did not verify: nothing will be flashed")
        errs = verify_backup(out)
        if errs:
            raise Stop("the backup folder did not verify:\n  " + "\n  ".join(errs))
        self.backup = out

    def step_ssb(self):
        self.plan(f"Step 3 of {STEPS}: the SSB patch (optional; USB, LSB and CW on HF need it).",
                  "  tools/ssbpatch.py looks for the SI4732 patch in your own stock firmware file. It is bundled into",
                  "  the image on this computer when flashing; it is never copied anywhere else.",
                  "  The verified backup already holds the stock image used to recover those pages.")
        if not self.yes("Apply the SSB patch from your stock firmware?"):
            self.say("  Skipped: Lodestone runs without it (HF AM only).")
            return
        p = self.original
        cmd = [python(), os.path.join(TOOLS, "ssbpatch.py"), p, os.devnull]
        self.show(cmd)
        rc, out = self.run(cmd, capture=True)
        self.say("  " + (out.strip() or "(no output)"))
        if rc != 0:
            self.say("  No SSB patch found there: going on without it.")
            return
        sha = re.search(r"sha256 ([0-9a-f]{64})", out)
        sys.path.insert(0, TOOLS)
        import ssbpatch
        known = bool(sha) and sha[1] == ssbpatch.KNOWN_SHA256
        self.say("  The known patch (stock V0.18-V0.29)." if known else
                 "  Not the known patch: Lodestone will ask before using it.")
        self.stock = p

    def step_get(self):
        src = f"the folder {self.a.local}" if self.a.local else f"the newest GitHub release of {RELEASE_REPO}"
        self.plan(f"Step 4 of {STEPS}: get Lodestone.", f"  From {src}; the files are checked against SHA256SUMS.")
        if not self.yes("Install the latest Lodestone?"):
            raise Stop("not installing")
        kind = self.ask("Which image: rx (receive only) or tx (transmit build)? [rx] ").lower() or "rx"
        if kind not in ("rx", "tx"):
            raise Stop(f"{kind!r} is neither rx nor tx")
        folder = self.local_folder() if self.a.local else self.download()
        names = sorted(os.path.basename(p) for p in glob.glob(os.path.join(folder, f"lodestone-*-{kind}.ffw")))
        if not names:
            raise Stop(f"no lodestone-*-{kind}.ffw in {folder}")
        errs = check_sums(folder, names[-1:])
        if errs:
            raise Stop("the release files did not check:\n  " + "\n  ".join(errs))
        self.image = os.path.join(folder, names[-1])
        self.say(f"  {names[-1]}: SHA-256 matches SHA256SUMS")
        # The release also carries the Android app (Lodestone Companion); it installs on the phone, not the radio.
        apks = sorted(os.path.basename(p) for p in glob.glob(os.path.join(folder, "LodestoneCompanion-*.apk")))
        if apks:
            bad = check_sums(folder, apks[-1:])
            self.say(f"  The phone app is {os.path.join(folder, apks[-1])}" + (f", but it did not check: {bad[0]}" if bad else " (SHA-256 matches); copy it to your phone and open it."))

    def local_folder(self):
        d = os.path.abspath(self.a.local)
        if glob.glob(os.path.join(d, "lodestone-*.ffw")):
            return d
        found = sorted(glob.glob(os.path.join(d, "lodestone-*", "")))
        if not found:
            raise Stop(f"no dist/lodestone-<version>/ folder in {d}: build one with tools/lodestone/release-build.sh")
        return found[-1].rstrip(os.sep)

    def download(self):
        view = ["gh", "release", "view", "--repo", RELEASE_REPO, "--json", "tagName", "-q", ".tagName"]
        self.show(view)
        rc, out = self.run(view, capture=True)
        tag = out.strip()
        if rc != 0 or not tag:
            raise Stop(f"no release of {RELEASE_REPO} found (none published yet, or gh is not signed in). Build one "
                       "with tools/lodestone/release-build.sh and run again with --local dist")
        dest = os.path.join(os.path.abspath(os.path.expanduser(self.a.downloads)), tag)
        if inside_repo(dest):
            raise Stop(f"{dest} is inside this repository: pass --downloads with a folder outside it")
        cmd = ["gh", "release", "download", tag, "--repo", RELEASE_REPO, "--dir", dest, "--skip-existing",
               "--pattern", "lodestone-*", "--pattern", "LodestoneCompanion-*", "--pattern", "SHA256SUMS"]
        self.say(f"  Release {tag} into {dest}:")
        self.show(cmd)
        if self.run(cmd)[0] != 0:
            raise Stop("the download failed")
        return dest

    def step_flash(self):
        opts = ["--backup", os.path.join(self.backup, "flash.bin")]
        if self.stock:
            opts += ["--ssb-from", self.stock]
        opts.append("--dev-unsigned")
        flash = os.path.join(TOOLS, "flash.py")
        dry = [python(), flash, "--dry-run", "-", self.image] + opts
        self.plan(f"Step 5 of {STEPS}: flash.", "  First check the file without contacting the radio:")
        self.show(dry)
        if self.run(dry)[0] != 0:
            raise Stop("the dry run refused: nothing was flashed")
        self.say("  The dry run passed. Lodestone images replace the radio's firmware.")
        port = "-" if self.dry else self.pick_port()
        real = [python(), flash, port, self.image] + opts
        self.say("  This is the command that flashes the radio:")
        self.show(real)
        self.walk.run("flash")
        if self.dry:
            self.say("  (--dry-run: the radio was never contacted and nothing was flashed.)")
            return
        if not self.confirm_flash("flash Lodestone"):
            raise Stop("not flashed")
        if self.run(real)[0] != 0:
            raise Stop("flashing failed: see tools/flash.py's message above")
        self.say("Flashed. Keep the backup folder safe; docs/lodestone/BACKUP.md says how to go back to stock.")
        self.say("Note: " + REGION_NOTE)
        self.walk.run("after")

    def step_upload(self):
        """After a successful flash only (step_flash raises Stop otherwise): load the memory file over the link."""
        self.plan(f"Step 6 of {STEPS}: upload the memory.")
        self.walk.run("upload")
        if not self.memory:
            self.lines("  No memory file (none exported and no --memory FILE): nothing to upload. Later, with Lodestone",
                     "  running: python3 tools/loadch.py PORT FILE --dry, then without --dry.")
            return
        errs = memory_problems(self.memory)
        if errs:
            self.say("  The memory file is not usable: " + "; ".join(errs) + ". Skipping the upload.")
            return
        self.lines(f"  File: {self.memory}",
                 "  The radio restarts into Lodestone by itself after the flash. Wait until it shows Lodestone's home",
                 "  screen. Each line goes through the terminal's own ch/zone/set commands (validated as an edit on",
                 "  the radio would be); channels already on the radio that the file does not set are left alone.")
        if getattr(self.a, "chirp", None):
            extra = ["  --chirp-start N starts the converted list at channel N, e.g. after your existing channels."]
            if self.exported:
                extra.append("  The step 1 export kept above is the restorable copy of the channels that are there now.")
            self.lines(f"  This upload writes channels {self.chirp_first} to {self.chirp_last} and replaces whatever",
                       f"  the radio holds on those numbers now (the converted file sets ch {self.chirp_first}..).",
                       *extra)
        if self.dry:
            offline = [python(), os.path.join(TOOLS, "loadch.py"), "-", self.memory, "--dry"]
            self.say("  (--dry-run: only the file check, which opens no port.)")
            self.show(offline)
            rc, out = self.run(offline, capture=True)
            self.say("  " + (out.strip() or "(no output)"))
            return
        if not self.yes("Has the radio restarted into Lodestone and do you want to upload the memory?"):
            self.say("  Skipped. Later: python3 tools/loadch.py PORT FILE (add --dry first).")
            return
        loadch_py = os.path.join(TOOLS, "loadch.py")
        port = self.confirm_port_after_flash()
        offline = [python(), loadch_py, "-", self.memory, "--dry"]
        check = [python(), loadch_py, port, self.memory, "--dry"]
        real = [python(), loadch_py, port, self.memory]
        self.say("  First the file alone (no port):")
        self.show(offline)
        rc, out = self.run(offline, capture=True)
        self.say("  " + (out.strip() or "(no output)"))
        if rc != 0:
            self.say("  The file check failed: nothing was uploaded.")
            return
        self.say("  Then a dry run against the radio (reads its dump, sends nothing):")
        self.show(check)
        rc, out = self.run(check, capture=True)
        self.say("  " + (out.strip() or "(no output)"))
        if rc != 0:
            self.say("  The dry run failed (is Lodestone running on that port?): nothing was uploaded.")
            return
        self.say("  The real upload:")
        self.show(real)
        if self.ask(f"Type {UPLOAD} to upload the memory now (anything else stops, nothing is sent): ") != UPLOAD:
            self.say("  Not uploaded.")
            return
        rc, out = self.run(real, capture=True)
        self.say("  " + (out.strip() or "(no output)"))
        self.say("  Upload finished: see the line count above." if rc == 0 else
                 "  The upload stopped at the first refusal (shown above); lines before it were applied.")

    def main(self):
        self.say(__doc__.split("\n\n")[0])
        self.say(UNTESTED_WARNING)
        try:
            self.walk.run("charge")
            self.walk.run("cable")
            self.step_memory()
            self.step_backup()
            self.step_ssb()
            self.step_get()
            self.step_flash()
            self.step_upload()
            return 0
        except Stop as e:
            self.say(f"\nStopped: {e}")
            if self.walk.done & {"backup", "flash", "after"}:
                self.walk.show("recover")
            return 1


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--local", metavar="DIST", help="use dist/lodestone-<version>/ (release-build.sh) instead of GitHub")
    ap.add_argument("--stock-btf", metavar="STOCK.BTF", help="official original stock update for a new backup")
    ap.add_argument("--reader", default=os.path.join(REPO, "target", "ferrite-reader.btf"),
                    help="the reader image to load for the backup (tools/mkbtf.sh reader)")
    ap.add_argument("--backups", default="~/lodestone-backups", help="where the dated backup folder goes")
    ap.add_argument("--downloads", default="~/lodestone-downloads", help="where a downloaded release goes")
    ap.add_argument("--memory", metavar="FILE", help="a memory file (channels, zones, settings as `dump` writes them) "
                    "to upload after the flash, instead of exporting one from the radio")
    ap.add_argument("--chirp", metavar="FILE.csv", help="a CHIRP CSV export to convert into a Lodestone memory file "
                    "first (US amateur bands only; skipped rows are printed), then upload exactly like --memory")
    ap.add_argument("--chirp-start", type=int, default=1, metavar="N",
                    help="with --chirp: the first Lodestone channel the converted list writes (default 1); "
                         "set it after your existing channels, since the upload replaces what is there")
    ap.add_argument("--dry-run", action="store_true",
                    help="walk through the steps and run only the checks that open no port; flashes and uploads nothing")
    ap.add_argument("--walkthrough-only", action="store_true",
                    help="print the physical walkthrough (what to do at the radio, step by step, with the sources "
                         "in docs/lodestone/FLASHING.md) and stop: nothing is run, no port is opened")
    a = ap.parse_args(argv)
    if a.walkthrough_only:
        walkthrough.print_all()
        return 0
    try:
        return Installer(a).main()
    except KeyboardInterrupt:
        print("\nlodestone-install: stopped (Ctrl-C)")
        return 130
    except Exception as e:  # noqa: BLE001
        print(f"lodestone-install: main: {type(e).__name__}: {e}", file=sys.stderr)
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main())
