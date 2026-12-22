#!/usr/bin/env python3
"""Back up a whole RT-950 Pro over the programming cable, through the read-only reader image.

    python3 tools/lodestone/backup.py --steps                      # the whole procedure, touches nothing
    python3 tools/lodestone/backup.py PORT ../radio-backups/2026-11-29-myradio
    python3 tools/lodestone/backup.py PORT OUT --raw               # fdump at 500000 instead of fdumpz at 230400
    python3 tools/lodestone/backup.py PORT OUT --spi-twice         # also read the SPI flash a second time

PORT is the cable's device, `auto` or a radio's name from radios.toml (as tools/flash.py takes it). The radio must
be running the reader image (tools/mkbtf.sh reader, then tools/flash.py PORT target/ferrite-reader.btf --stock-btf STOCK.BTF --stock-version VERSION): this script
checks for the reader's help text and refuses to talk to anything else.

OUT is a new folder outside this repository. It must not exist; the backup is written into OUT.partial and renamed
to OUT once the raw capture passes its checks. Pass --stock-btf and --reader-btf to also prepare a
verified stock recovery bundle:

    flash.bin       the whole SPI flash chip (2, 4 or 8 MB): calibration, settings, the bootloader's fonts and update
                    area. The file tools/flash.py --backup takes.
    marker.bin      16 bytes at 0x080F0000, stock's marker sector (BACKUP-12): stock recovery input.
    icons.bin       161,472 bytes at 0x08080000, stock's 24 menu tiles (BACKUP-12.3): stock recovery input.
    stock-mcu.bin   the MCU's whole main flash as found (0x08000000 up, as big as the chip reports): the bootloader,
                    the reader image itself where stock's application started, what is left of stock after the
                    reader's end, the icons and the marker. It is NOT a working stock firmware (docs/lodestone/BACKUP.md).
    calibration.bin a copy of flash.bin's calibration sector (0x00F000-0x00FFFF), for checking at a glance.
    manifest.json   sizes, SHA-256, every CRC check, the radio's IDs from `sys` and `flash`, and the time.

Every read is verified: the SPI flash by the frames' CRC-32, the end frame's CRC-32 of the whole range, and the
radio's own `flashcrc` over the whole chip; the MCU flash by each line's byte sum and by reading it twice. Any
mismatch stops the backup with a non-zero exit and leaves OUT.partial for inspection.

The reader has no write, erase or program command at all (reader/src/flash.rs, crates/ferrite-core/src/reader.rs);
this script also refuses to send anything but the read commands below (READ_ONLY_COMMANDS) and, during a dump,
anything but the sync word, ACK, NAK and CAN.
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import sys
import time
import traceback
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.dirname(HERE)
REPO = os.path.dirname(TOOLS)
sys.path.insert(0, TOOLS)
import btf  # noqa: E402
import flash  # noqa: E402  (check_backup: the flasher's own test of a backup)

# ---- the protocol (crates/ferrite-core/src/reader.rs, byte for byte) ----

BLOCK = 4096
HDR = 10
ACK, NAK, CAN = 0x06, 0x15, 0x18
TYPE_BLOCK, TYPE_END, TYPE_ZBLOCK = ord("B"), ord("E"), ord("Z")
ZCHUNK = 16384
ZBUF = ZCHUNK + 1
Z_RAW, Z_ERASED, Z_DEFLATE = 0, 1, 4
SYNC, SYNC_OK = b"FDS1", b"FDOK"
CONSOLE_BAUD = 115_200
FDUMP_BAUD = 500_000
FDUMPZ_BAUD = 230_400
SYNC_MS = 3000
ACK_MS = 2000
TRIES = 10
RESULT_PAUSE_MS = 500
READER_MARK = b"fdump <addr> <len>"     # Ferrite Console tells the reader from other images by this
MCU_FLASH = 0x0800_0000
MARKER_ADDR, MARKER_LEN = btf.MARKER_ADDR, btf.MARKER_LEN
ICONS_ADDR, ICONS_LEN = btf.ICONS_ADDR, btf.ICONS_LEN
MDUMP_LINE = 32
CAL, CAL_LEN = flash.CAL, flash.SECTOR
PROMPT = b"\r\n> "

# The only console commands this script sends. The reader has nothing else that reads; it has no command that
# writes at all. `reboot`, `off` and `tune` are left out too: the owner restarts the radio by hand.
READ_ONLY_COMMANDS = frozenset({"", "help", "sys", "flash", "flashcrc", "fdump", "fdumpz", "mdump", "reader"})
# The only bytes sent while a dump runs.
DUMP_BYTES = frozenset({SYNC, bytes([ACK]), bytes([NAK]), bytes([CAN])})
FORBIDDEN_WORDS = ("write", "erase", "program", "prog", "wr", "unlock", "restore", "format", "reboot", "off", "tune")
assert not READ_ONLY_COMMANDS & set(FORBIDDEN_WORDS), "a write, erase or program command in the allowed set"


class ReadOnlyViolation(Exception):
    """Something tried to send a command that is not a read: a bug, never sent."""


class BackupError(Exception):
    """A read failed or two reads disagree: the backup is not complete."""


def crc32(data, crc=0):
    """The reader's CRC-32: zlib's, continued from `crc` (reader.rs `crc32`)."""
    return zlib.crc32(data, crc) & 0xFFFFFFFF


def header(kind, addr, length):
    return bytes([ord("F"), ord("D"), kind, 0]) + addr.to_bytes(4, "little") + length.to_bytes(2, "little")


def frame_crc(hdr, data):
    return crc32(data, crc32(hdr)).to_bytes(4, "little")


def end_payload(start, length, data_crc, resends):
    return b"".join(v.to_bytes(4, "little") for v in (start, length, data_crc, resends))


# ---- the reader's answer lines ----

SYS_RE = re.compile(r"Ferrite reader (\S+)  clock (\d+) MHz  mcu idcode ([0-9A-F]{8})  flash (\d+) KB  uid ([0-9A-F]{24})")
FLASH_RE = re.compile(r"flash id ([0-9A-F]{6}) \(([^,]*), (\d+) KB\) status ([0-9A-F]{2}) uid ([0-9A-F]{16})  "
                      r"cal sector sum ([0-9A-F]{8})( \(blank\))?")
FLASHCRC_RE = re.compile(r"flash crc32 ([0-9A-F]{8}) over (\d+) KB")
FLASHCRC_NO_RE = re.compile(r"flash crc: size unknown[^\r\n]*")
READY_RE = re.compile(r"fdump ([0-9A-F]{6,8}) ([0-9A-F]+) (\d+) ready, clock (\d+) MHz")
FDUMP_REFUSED_RE = re.compile(r"fdump: [^\r\n]*")
END_RE = re.compile(r"fdump end crc32 ([0-9A-F]{8}), (\d+) bytes in (\d+) blocks, (\d+) resends, (\d+) ms")
STOPPED_RE = re.compile(r"fdump stopped at ([0-9A-F]+): ([^;\r\n]*)")
MDUMP_RE = re.compile(r"^([0-9A-F]{6,8}):((?:[0-9A-F]{2})+)\*([0-9A-F]{2})$")
MDUMP_REFUSED_RE = re.compile(r"mdump: 0x08000000-0x[0-9A-F]{8} only")


def parse_sys(text):
    m = SYS_RE.search(text)
    if not m:
        raise BackupError(f"no `sys` line from the reader in {text!r}")
    return {"reader_version": m[1], "clock_mhz": int(m[2]), "mcu_idcode": m[3], "mcu_flash_kb": int(m[4]),
            "mcu_uid": m[5], "line": m.group(0)}


def parse_flash(text):
    m = FLASH_RE.search(text)
    if not m:
        raise BackupError(f"no `flash` line from the reader in {text!r}")
    return {"jedec": m[1], "vendor": m[2], "size_kb": int(m[3]), "status": m[4], "uid": m[5],
            "cal_sum": int(m[6], 16), "cal_blank": bool(m[7]), "line": m.group(0)}


def parse_mdump(text, addr, length):
    """`mdump`'s lines as bytes, each line's address and byte sum checked, the whole range there once, in order."""
    if MDUMP_REFUSED_RE.search(text):
        raise BackupError(f"the reader refused mdump {addr:#x} {length}: {MDUMP_REFUSED_RE.search(text).group(0)}")
    out = bytearray()
    ended = False
    for raw in text.replace("\r", "").split("\n"):
        line = raw.strip()
        if line == "dump: end":
            ended = True
            break
        m = MDUMP_RE.match(line)
        if not m:
            continue
        at, data, total = int(m[1], 16), bytes.fromhex(m[2]), int(m[3], 16)
        if sum(data) & 0xFF != total:
            raise BackupError(f"mdump line at {at:#010x}: byte sum {sum(data) & 0xFF:02X}, the radio says {total:02X}")
        if at != addr + len(out):
            raise BackupError(f"mdump line at {at:#010x}, expected {addr + len(out):#010x} (a lost or repeated line)")
        if len(data) > MDUMP_LINE:
            raise BackupError(f"mdump line at {at:#010x} has {len(data)} bytes (32 at most)")
        out += data
    if not ended:
        raise BackupError(f"mdump {addr:#x} {length}: no `dump: end` (a short read: {len(out)} of {length} bytes)")
    if len(out) != length:
        raise BackupError(f"mdump {addr:#x} {length}: {len(out)} bytes came (a short read)")
    return bytes(out)


# ---- the cable ----

class Timing:
    """How long to wait. The defaults suit a real cable; the tests make them short."""
    def __init__(self, scale=1.0):
        self.prompt = 10.0 * scale          # an ordinary command's answer
        self.byte_gap = 0.5 * scale         # inside a frame: longer silence and the frame is short
        self.frame = 15.0 * scale           # no frame at all for this long: the dump is lost
        self.quiet = 0.05 * scale           # silence before a NAK, so the radio's resend starts clean
        self.flashcrc = 300.0 * scale       # the radio's own CRC of the whole chip (about 50 s for 4 MB)
        self.mdump_per_kb = 0.25 * scale    # mdump's hex at 115200: about 0.2 s per KB
        self.after_end = 3.0 * scale        # the result line after a dump (the radio waits 0.5 s first)
        self.sync_every = 0.05              # FDS1 repeated this often until FDOK


class Reader:
    """The host side of the reader's console and its fdump/fdumpz/mdump (Ferrite Console's part)."""

    def __init__(self, port, timing=None, log=print):
        self.port = port
        self.t = timing or Timing()
        self.log = log
        self.buf = bytearray()
        self.dumping = False

    # -- the guard: nothing but reads goes out --

    def _write(self, b):
        b = bytes(b)
        if self.dumping:
            if b not in DUMP_BYTES:
                raise ReadOnlyViolation(f"refusing to send {b!r} during a dump (only FDS1, ACK, NAK, CAN)")
        else:
            line = b.rstrip(b"\r\n").decode("ascii", "replace")
            words = line.split()
            cmd = words[0].lower() if words else ""
            if cmd not in READ_ONLY_COMMANDS or not b.endswith(b"\r") or b"\r" in b[:-1] or b"\n" in b:
                raise ReadOnlyViolation(f"refusing to send {b!r}: not one of the reader's read commands")
        self.port.write(b)

    # -- receiving --

    def _fill(self, timeout):
        """Whatever arrives within `timeout` into the buffer; True when something came."""
        end = time.monotonic() + timeout
        while True:
            n = getattr(self.port, "in_waiting", 0) or 1
            chunk = self.port.read(n)
            if chunk:
                self.buf += chunk
                return True
            if time.monotonic() >= end:
                return False

    def _take(self, n, gap):
        """Exactly n bytes from the buffer and the cable, or None when the cable goes quiet for `gap` (a short read)."""
        while len(self.buf) < n:
            if not self._fill(gap):
                return None
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def _until(self, marker, timeout):
        """Text up to and including `marker`; what follows stays in the buffer."""
        end = time.monotonic() + timeout
        seen = 0                                        # searched already (a long mdump answer grows to 160 KB)
        while True:
            i = self.buf.find(marker, seen)
            seen = max(0, len(self.buf) - len(marker) + 1)
            if i >= 0:
                out = bytes(self.buf[:i + len(marker)])
                del self.buf[:i + len(marker)]
                return out.decode("ascii", "replace")
            left = end - time.monotonic()
            if left <= 0:
                raise BackupError(f"no {marker!r} from the radio within {timeout:.0f} s "
                                  f"(got {bytes(self.buf[-200:])!r})")
            self._fill(min(left, 0.2))

    def _drain(self):
        """Drops everything until the cable has been quiet for a moment."""
        while self._fill(self.t.quiet):
            pass
        self.buf.clear()

    def command(self, line, timeout=None):
        """One console command: sent, echoed, answered, ending at the prompt. Returns the answer without the echo."""
        self._write(line.encode("ascii") + b"\r")
        text = self._until(PROMPT, timeout or self.t.prompt)
        text = text[: -len(PROMPT)] if text.endswith(PROMPT.decode()) else text
        first, _, rest = text.partition("\r\n")
        return rest if first.strip().endswith(line.strip()) else text

    def wait_line(self, pattern, timeout, refusal=None):
        """A line matching `pattern` (it may come after the prompt, as `flashcrc`'s does)."""
        end = time.monotonic() + timeout
        while True:
            text = self.buf.decode("ascii", "replace")
            m = pattern.search(text)
            if m and "\n" in text[m.end():]:
                del self.buf[: len(text[: m.end()].encode("ascii", "replace"))]
                return m
            if refusal is not None:
                r = refusal.search(text)
                if r:
                    raise BackupError(f"the reader says: {r.group(0)}")
            left = end - time.monotonic()
            if left <= 0:
                raise BackupError(f"no answer matching {pattern.pattern!r} within {timeout:.0f} s")
            self._fill(min(left, 0.2))

    # -- the console commands --

    def hello(self):
        """Checks this is the reader image (its help text); the prompt first, from a fresh line."""
        self.port.baudrate = CONSOLE_BAUD
        self._drain()
        self._write(b"\r")
        try:
            self._until(b"> ", self.t.prompt)
        except BackupError:
            raise BackupError("no prompt on the cable: is the radio on and running the reader image "
                              "(tools/flash.py PORT target/ferrite-reader.btf --stock-btf STOCK.BTF --stock-version VERSION)?")
        self._drain()
        text = self.command("help")
        if READER_MARK.decode() not in text:
            raise BackupError("the radio answered, but not as the reader image (no \"fdump <addr> <len>\" in its "
                              "help): load the reader first; this script never talks to other firmware")
        return text

    def sys(self):
        return parse_sys(self.command("sys"))

    def flash_info(self):
        return parse_flash(self.command("flash"))

    def flashcrc(self):
        text = self.command("flashcrc")
        if FLASHCRC_NO_RE.search(text):
            raise BackupError(f"the reader says: {FLASHCRC_NO_RE.search(text).group(0)}")
        m = self.wait_line(FLASHCRC_RE, self.t.flashcrc, refusal=FLASHCRC_NO_RE)
        self._until(b"\r\n", self.t.prompt)
        return int(m[1], 16), int(m[2]) * 1024

    def mdump(self, addr, length):
        timeout = self.t.prompt + self.t.mdump_per_kb * (length / 1024)
        return parse_mdump(self.command(f"mdump 0x{addr:08X} {length}", timeout), addr, length)

    # -- fdump / fdumpz --

    def _frame(self, max_len):
        """The next frame: (type, addr, payload) once its CRC checks, or a string saying why it is no good."""
        end = time.monotonic() + self.t.frame
        while True:                                     # find "FD", dropping noise before it
            i = self.buf.find(b"FD")
            if i >= 0:
                del self.buf[:i]
                break
            if len(self.buf) > 1:
                del self.buf[:-1]
            if time.monotonic() >= end:
                return "no frame (the radio went quiet)"
            self._fill(0.2)
        hdr = self._take(HDR, self.t.byte_gap)
        if hdr is None:
            return "short read: the header stopped"
        kind, n = hdr[2], int.from_bytes(hdr[8:10], "little")
        if hdr[3] != 0 or kind not in (TYPE_BLOCK, TYPE_ZBLOCK, TYPE_END) or n > max_len or (kind == TYPE_END and n != 16):
            return f"a garbled header {hdr.hex()}"
        rest = self._take(n + 4, self.t.byte_gap)
        if rest is None:
            return f"short read: a {n}-byte frame stopped early"
        payload, crc = rest[:n], rest[n:]
        if frame_crc(hdr, payload) != crc:
            return "CRC mismatch on a frame"
        return kind, int.from_bytes(hdr[4:8], "little"), payload

    def dump(self, addr, length, z=True, baud=None):
        """The SPI flash's addr..addr+length through fdumpz (z) or fdump. Returns (data, result) once the frames,
        the end frame's CRC-32 and the radio's own result line all agree; raises BackupError otherwise."""
        baud = baud or (FDUMPZ_BAUD if z else FDUMP_BAUD)
        cmd = "fdumpz" if z else "fdump"
        self._write(f"{cmd} 0x{addr:X} 0x{length:X} {baud}\r".encode())
        m = self.wait_line(READY_RE, self.t.prompt, refusal=FDUMP_REFUSED_RE)
        if int(m[1], 16) != addr or int(m[2], 16) != length or int(m[3]) != baud:
            raise BackupError(f"the radio is ready for {m.group(0)!r}, not what was asked")
        # The radio switches rate right after the line: so does the host, then FDS1 until FDOK (3 s at most).
        self.dumping = True
        try:
            if hasattr(self.port, "flush"):
                self.port.flush()
            self.port.baudrate = baud
            self.buf.clear()
            if hasattr(self.port, "reset_input_buffer"):
                self.port.reset_input_buffer()
            t0 = time.monotonic()
            while True:
                if not any(self.buf.endswith(SYNC_OK[:k]) for k in (1, 2, 3)):   # not while FDOK is arriving
                    self._write(SYNC)
                self._fill(self.t.sync_every)
                i = self.buf.find(SYNC_OK)
                if i >= 0:
                    del self.buf[:i + len(SYNC_OK)]
                    break
                if time.monotonic() - t0 > SYNC_MS / 1000:
                    raise BackupError("no FDOK from the radio within 3 s of the sync")
            data, ended, bad, resends, frames = bytearray(), None, 0, 0, 0
            host_crc = 0
            max_len = ZBUF if z else BLOCK
            while ended is None:
                f = self._frame(max(max_len, 16))
                if isinstance(f, str):
                    bad += 1
                    resends += 1
                    self.log(f"  frame {frames}: {f}; asking for it again (NAK)")
                    if bad > 2 * TRIES:
                        self._write(bytes([CAN]))
                        raise BackupError(f"giving up at {addr + len(data):#08x}: {f}, {bad} times in a row")
                    self._drain()
                    self._write(bytes([NAK]))
                    continue
                bad = 0
                kind, at, payload = f
                if kind == TYPE_END:
                    start, n, crc, radio_resends = (int.from_bytes(payload[i:i + 4], "little") for i in (0, 4, 8, 12))
                    self._write(bytes([ACK]))
                    ended = (start, n, crc, radio_resends)
                    break
                want = addr + len(data)
                if at < want:                           # a second copy of a frame already taken (console#90)
                    self._write(bytes([ACK]))
                    continue
                if at != want:
                    self._write(bytes([CAN]))
                    raise BackupError(f"frame for {at:#08x} while {want:#08x} was next (out of order)")
                remaining = length - len(data)
                if kind == TYPE_BLOCK:
                    chunk = payload
                    expect = min(BLOCK, remaining)
                else:
                    mode, body = payload[0], payload[1:]
                    expect = min(ZCHUNK, remaining)
                    if mode == Z_RAW:
                        chunk = body
                    elif mode == Z_ERASED:
                        chunk = b"\xFF" * expect
                    elif mode == Z_DEFLATE:
                        try:
                            chunk = zlib.decompress(body, -15)
                        except zlib.error as e:
                            self._write(bytes([CAN]))
                            raise BackupError(f"chunk at {at:#08x} does not inflate: {e}")
                    else:
                        self._write(bytes([CAN]))
                        raise BackupError(f"chunk at {at:#08x} has unknown mode {mode}")
                if len(chunk) != expect:
                    self._write(bytes([CAN]))
                    raise BackupError(f"frame at {at:#08x} holds {len(chunk)} bytes, {expect} expected (a short read)")
                data += chunk
                host_crc = crc32(chunk, host_crc)
                frames += 1
                self._write(bytes([ACK]))
                if frames % 16 == 0 or len(data) == length:
                    self.log(f"  {cmd}: {len(data) * 100 // length:3d}%  {len(data)} of {length} bytes")
        finally:
            if hasattr(self.port, "flush"):
                self.port.flush()
            self.port.baudrate = CONSOLE_BAUD
            self.dumping = False
        self.buf.clear()
        start, n, end_crc, radio_resends = ended
        result = self.wait_line(END_RE, self.t.after_end + RESULT_PAUSE_MS / 1000, refusal=STOPPED_RE)
        try:
            self._until(b"> ", self.t.prompt)
        except BackupError:
            pass                                        # the stats line and the prompt are only for show
        line_crc, line_len = int(result[1], 16), int(result[2])
        problems = []
        if (start, n) != (addr, length):
            problems.append(f"the end frame covers {start:#x}+{n:#x}, not {addr:#x}+{length:#x}")
        if len(data) != length:
            problems.append(f"{len(data)} bytes came, {length} asked (a short read)")
        if end_crc != host_crc:
            problems.append(f"CRC mismatch: the radio's end frame says {end_crc:08X}, the data read is {host_crc:08X}")
        if line_crc != host_crc or line_len != length:
            problems.append(f"CRC mismatch: the radio's result line says {line_crc:08X} over {line_len} bytes, "
                            f"the data read is {host_crc:08X} over {len(data)}")
        if problems:
            raise BackupError("; ".join(problems))
        return bytes(data), {"command": f"{cmd} 0x{addr:X} 0x{length:X} {baud}", "crc32": f"{host_crc:08X}",
                             "end_frame_crc32": f"{end_crc:08X}", "result_line": result.group(0),
                             "host_resends": resends, "radio_resends": radio_resends}


# ---- the backup ----

def sha256(b):
    return hashlib.sha256(b).hexdigest()


def inside_repo(path):
    p, r = os.path.realpath(path), os.path.realpath(REPO)
    return os.path.commonpath([p, r]) == r


def steps_text(out="OUT"):
    return f"""The whole backup, step by step (docs/lodestone/BACKUP.md has the detail):

 1. Download the official stock firmware (.BTF) for the RT-950 Pro from Radtel and keep it with your backups.
    Use the original stock revision. The reader cannot capture the pages it overwrites, so the restore image
    uses those pages from the supplied BTF and compares untouched stock bytes against the later dump.
    Record the stock software version from the radio's About page before loading the reader.
 2. Build the reader image: tools/mkbtf.sh reader (in Docker: tools/lodestone/Dockerfile.build). It is read only.
 3. Check it, then load it through the stock bootloader:
        python3 tools/flash.py --dry-run - target/ferrite-reader.btf --stock-btf STOCK.BTF
        python3 tools/flash.py PORT target/ferrite-reader.btf --stock-btf STOCK.BTF --stock-version VERSION
    The radio restarts into the reader ("Backing up your radio" once the backup starts).
 4. Run this script with a new folder outside the repository:
        python3 tools/lodestone/backup.py PORT {out} --stock-btf STOCK.BTF --reader-btf target/ferrite-reader.btf
    It reads the SPI flash (fdumpz at 230400, or --raw), checks it with the radio's flashcrc, reads the MCU flash
    twice with mdump, and writes flash.bin, marker.bin, icons.bin, stock-mcu.bin, calibration.bin, manifest.json.
 5. Copy the folder somewhere safe and private (it holds the factory calibration), at least two copies, never
    into a git repository.
 6. Then either flash Lodestone with the backup
        tools/lodestone/flash-with-stock-patch.sh IMAGE.ffw {out} STOCK.BTF          (a dry run; --yes to flash)
    or go back to stock
        python3 tools/flash.py PORT {out}/stock-restore.BTF --backup {out}/flash.bin
    Until one of these is flashed, the radio runs the reader, not its stock firmware.
"""


def run_backup(port, out, raw=False, spi_twice=False, timing=None, log=print):
    """The backup into `out` (must not exist). 0 when complete and verified; raises BackupError otherwise."""
    out = os.path.abspath(out)
    partial = out + ".partial"
    for p in (out, partial):
        if os.path.lexists(p):
            raise BackupError(f"{p} already exists: a backup never overwrites anything; give a new folder")
    if inside_repo(out):
        raise BackupError(f"{out} is inside this repository: radio backups never go into git; give a folder outside it")
    r = Reader(port, timing, log)
    log("1/6 checking the radio runs the reader image")
    r.hello()
    r.command("reader")                                     # the backup screen, as Console shows it
    sysinfo = r.sys()
    finfo = r.flash_info()
    log(f"    {sysinfo['line']}")
    log(f"    {finfo['line']}")
    size = finfo["size_kb"] * 1024
    if size not in (2 << 20, 4 << 20, 8 << 20):
        raise BackupError(f"the SPI flash reports {finfo['size_kb']} KB: not a 2, 4 or 8 MB chip this backup knows")
    mcu_kb = min(sysinfo["mcu_flash_kb"], 1024)
    if mcu_kb * 1024 < MARKER_ADDR + MARKER_LEN - MCU_FLASH:
        raise BackupError(f"the MCU reports {sysinfo['mcu_flash_kb']} KB of flash: too small to hold the marker sector")
    os.makedirs(partial)

    log(f"2/6 reading the whole SPI flash ({size >> 20} MB) with {'fdump' if raw else 'fdumpz'}")
    spi, dump1 = r.dump(0, size, z=not raw)
    dumps = [dump1]
    if spi_twice:
        log("    reading it a second time (--spi-twice)")
        spi2, dump2 = r.dump(0, size, z=not raw)
        dumps.append(dump2)
        if spi2 != spi:
            raise BackupError("the two SPI flash reads differ")
    log("3/6 the radio's own CRC-32 of the whole chip (flashcrc)")
    radio_crc, crc_bytes = r.flashcrc()
    host_crc = crc32(spi)
    if crc_bytes != size or radio_crc != host_crc:
        raise BackupError(f"CRC mismatch: flashcrc says {radio_crc:08X} over {crc_bytes} bytes, flash.bin is "
                          f"{host_crc:08X} over {size}")
    cal = spi[CAL:CAL + CAL_LEN]
    if sum(cal) != finfo["cal_sum"]:
        raise BackupError(f"calibration sector sum {sum(cal):08X} differs from the radio's {finfo['cal_sum']:08X}")

    log(f"4/6 reading the MCU flash twice ({mcu_kb} KB with mdump, about {max(1, mcu_kb // 5)} s per pass)")
    mcu = bytearray()
    step = 0x10000
    for at in range(MCU_FLASH, MCU_FLASH + mcu_kb * 1024, step):
        n = min(step, MCU_FLASH + mcu_kb * 1024 - at)
        a = b = None
        for attempt in range(3):                            # a garbled line is the cable; two good reads must agree
            try:
                a = r.mdump(at, n) if a is None else a
                b = r.mdump(at, n)
                break
            except BackupError as e:
                log(f"    mdump {at:#010x}: {e}; reading it again")
                r._drain()
                if attempt == 2:
                    raise
        if a != b:
            raise BackupError(f"the MCU flash at {at:#010x}-{at + n - 1:#010x} read differently twice")
        mcu += a
        log(f"    {at:#010x}-{at + n - 1:#010x} read twice, the same")
    mcu = bytes(mcu)
    log("5/6 the marker sector, read on its own (mdump 0x080F0000 16) and twice")
    marker = r.mdump(MARKER_ADDR, MARKER_LEN)
    if r.mdump(MARKER_ADDR, MARKER_LEN) != marker or mcu[MARKER_ADDR - MCU_FLASH:][:MARKER_LEN] != marker:
        raise BackupError("the marker sector read differently")
    icons = mcu[ICONS_ADDR - MCU_FLASH:ICONS_ADDR - MCU_FLASH + ICONS_LEN]

    log("6/6 writing and checking the files")
    files = {"flash.bin": spi, "marker.bin": marker, "icons.bin": icons, "stock-mcu.bin": mcu, "calibration.bin": cal}
    for name, data in files.items():
        with open(os.path.join(partial, name), "wb") as f:
            f.write(data)
    for name, data in files.items():                        # read back what was written
        with open(os.path.join(partial, name), "rb") as f:
            if f.read() != data:
                raise BackupError(f"{name} reads back differently from what was written")
    berrs, _ = flash.check_backup(os.path.join(partial, "flash.bin"))
    icons_ok = btf.icons_plausible(icons)
    warnings = list(berrs)
    if not icons_ok:
        warnings.append("icons.bin does not look like stock's menu tiles (erased, or a Ferrite image was already "
                        "on this radio): a return to stock will have blank tiles unless you have an earlier icons.bin")
    if btf.marker_word(marker) is None:
        warnings.append(f"marker sector: {btf.marker_describe(marker)}")
    manifest = {
        "format": "lodestone-backup",
        "version": 1,
        "created_utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "tool": "tools/lodestone/backup.py",
        "radio": {"sys": sysinfo, "spi_flash": finfo},
        "files": {name: {"bytes": len(data), "sha256": sha256(data), "crc32": f"{crc32(data):08X}"}
                  for name, data in files.items()},
        "ranges": {"flash.bin": f"SPI 0x000000-0x{size - 1:06X}",
                   "calibration.bin": f"SPI 0x{CAL:06X}-0x{CAL + CAL_LEN - 1:06X} (a copy from flash.bin)",
                   "stock-mcu.bin": f"MCU 0x{MCU_FLASH:08X}-0x{MCU_FLASH + len(mcu) - 1:08X}",
                   "icons.bin": f"MCU 0x{ICONS_ADDR:08X}-0x{ICONS_ADDR + ICONS_LEN - 1:08X}",
                   "marker.bin": f"MCU 0x{MARKER_ADDR:08X}-0x{MARKER_ADDR + MARKER_LEN - 1:08X}"},
        "checks": {
            "spi_dumps": dumps,
            "spi_flashcrc": {"radio": f"{radio_crc:08X}", "file": f"{host_crc:08X}", "match": True},
            "spi_cal_sum": {"radio": f"{finfo['cal_sum']:08X}", "file": f"{sum(cal):08X}", "match": True},
            "mcu_read_twice": True,
            "marker_read_twice": True,
            "marker": btf.marker_describe(marker),
            "icons_plausible": icons_ok,
            "flash_py_check_backup": berrs or "ok",
        },
        "notes": [
            "stock-mcu.bin is the MCU flash with the reader image loaded: the reader sits where the stock "
            "application started, so this is not a working stock firmware. Keep Radtel's stock .BTF for that.",
        ],
        "warnings": warnings,
    }
    with open(os.path.join(partial, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)
        f.write("\n")
    os.rename(partial, out)
    log("")
    log(f"Raw backup complete and verified: {out}")
    for name, data in files.items():
        log(f"  {name:16s} {len(data):>9d} bytes  sha256 {sha256(data)}")
    for w in warnings:
        log(f"  warning: {w}")
    log("")
    return manifest


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("port", nargs="?", help="the programming cable: a device, auto, or a radio's name")
    ap.add_argument("out", nargs="?", help="a new folder outside this repository")
    ap.add_argument("--steps", action="store_true", help="print the whole procedure and stop (touches nothing)")
    ap.add_argument("--raw", action="store_true", help="fdump at 500000 baud instead of fdumpz at 230400")
    ap.add_argument("--stock-btf", help="official original stock update to include in a recovery bundle")
    ap.add_argument("--reader-btf", help="the exact backup reader BTF loaded on the radio")
    ap.add_argument("--spi-twice", action="store_true", help="read the SPI flash twice and compare (slower)")
    a = ap.parse_args(argv)
    if a.steps:
        print(steps_text(a.out or "OUT"))
        return 0
    if not a.port or not a.out:
        ap.error("PORT and OUT are needed (or --steps)")
    if bool(a.stock_btf) != bool(a.reader_btf):
        ap.error("--stock-btf and --reader-btf must be supplied together")
    if a.stock_btf:
        import restorable_backup
        try:
            restorable_backup.validate_pair(a.stock_btf, a.reader_btf)
        except (OSError, restorable_backup.BackupError) as e:
            print(f"backup.py: stock or reader preflight failed: {e}", file=sys.stderr)
            return 1
    print(steps_text(a.out))
    try:
        import serial
    except ImportError:
        print("backup.py: main: needs pyserial: pip install pyserial (or just setup)", file=sys.stderr)
        return 2
    try:
        import ferrite_link
        port = ferrite_link.resolve_port(a.port, cable_only=True)
    except Exception as e:  # noqa: BLE001
        print(f"backup.py: main: resolving the port: {type(e).__name__}: {e}", file=sys.stderr)
        traceback.print_exc()
        return 2
    try:
        with serial.Serial(port, CONSOLE_BAUD, timeout=0.02) as p:
            run_backup(p, a.out, raw=a.raw, spi_twice=a.spi_twice)
        if a.stock_btf:
            try:
                path = restorable_backup.create_backup(a.out, a.stock_btf, a.reader_btf)
            except (OSError, restorable_backup.BackupError) as e:
                print(f"backup.py: raw dump kept in {a.out}, but the recovery bundle is incomplete: {e}",
                      file=sys.stderr)
                return 1
            print(f"Verified stock recovery image: {path}")
            print("Keep two private copies of the entire backup folder.")
        else:
            print("Raw diagnostic backup only. Use --stock-btf and --reader-btf for a restorable backup.")
        return 0
    except (BackupError, ReadOnlyViolation) as e:
        print(f"backup.py: run_backup: {type(e).__name__}: {e}", file=sys.stderr)
        traceback.print_exc()
        print(f"backup.py: the backup is NOT complete; anything read so far is in {os.path.abspath(a.out)}.partial",
              file=sys.stderr)
        return 1
    except Exception as e:  # noqa: BLE001
        print(f"backup.py: main: {type(e).__name__}: {e}", file=sys.stderr)
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main())
