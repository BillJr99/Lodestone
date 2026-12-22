"""A fake RT-950 Pro running the reader image, for backup.py's tests: no radio, no serial port.

It speaks the reader's console and its fdump/fdumpz/mdump as crates/ferrite-core/src/reader.rs and
reader/src/main.rs do (the lines, word for word as that file's tests check them; the frames; the CRC-32; the
rate switch), over an object with the pyserial calls backup.py uses (write, read, in_waiting, baudrate, flush,
reset_input_buffer). Bytes sent at one rate and read at another arrive as garbage, as on a real cable.

Faults to test with: `corrupt` (frame numbers sent once with a flipped data byte: a CRC mismatch on the cable),
`short` (frame numbers sent once cut short), `flashcrc_wrong` (the radio's flashcrc disagrees), `end_crc_wrong`
(the end frame's CRC disagrees), `mcu_flaky` (the second read of the MCU flash differs), `mdump_short` (a mdump
that stops early, once), `not_reader` (some other firmware's help).

The SPI and MCU contents are synthetic (a pattern, erased areas, fake calibration): never a real radio's.
"""
import zlib

ACK, NAK, CAN = 0x06, 0x15, 0x18
BLOCK, ZCHUNK, HDR = 4096, 16384, 10
VERSION = "v0.9.8"
HELP = (b"sys | flash | flashcrc   (SPI flash, read only)\r\n"
        b"fdump <addr> <len> [baud]   (SPI flash, read only, binary: fw/tools/flashdump.py --fast)\r\n"
        b"fdumpz <addr> <len> [baud]  (as fdump, 8 KB chunks coded: erased, run-length or raw)\r\n"
        b"mdump <addr> <len>          (MCU flash, read only)\r\n"
        b"reader | reboot | off\r\n")


def crc32(data, crc=0):
    return zlib.crc32(data, crc) & 0xFFFFFFFF


def hexs(v, digits):
    return f"{v:0{digits}X}"


def synthetic_spi(size=4 << 20):
    """4 MB as a used radio might look: a header, fake calibration at 0xF000, a patterned area, the rest erased."""
    b = bytearray(b"\xFF" * size)
    b[0:4] = b"FRRT"
    for i in range(0xF000, 0x10000):
        b[i] = (i * 7 + 3) & 0xFF
    for i in range(0x10000, 0x18000):
        b[i] = (i * 2654435761 >> 11) & 0xFF
    return b


def synthetic_mcu(kb=1024, tiles=True):
    """1 MB of MCU flash: a fake bootloader, a fake reader image at 0x08003000, a stock-like tail, menu tiles
    at 0x08080000 (runs of one pixel, as stock's) and the UV85 marker at 0x080F0000."""
    b = bytearray(b"\xFF" * (kb * 1024))
    for i in range(0, 0x3000):
        b[i] = (i * 13) & 0xFF
    for i in range(0x3000, 0x20000):
        b[i] = (i * 31 + 5) & 0xFF
    if tiles:
        off = 0x80000
        for t in range(24 * 58 * 58):
            px = 0x0841 if t % 7 else 0xF800
            b[off + 2 * t] = px & 0xFF
            b[off + 2 * t + 1] = px >> 8
    b[0xF0000:0xF0004] = b"UV85"
    return b


class FakeReader:
    def __init__(self, spi=None, mcu=None, mcu_kb=1024, jedec=0xEF4016, corrupt=(), short=(), flashcrc_wrong=False,
                 end_crc_wrong=False, mcu_flaky=False, mdump_short=False, not_reader=False):
        self.spi = bytes(spi if spi is not None else synthetic_spi())
        self.mcu = bytes(mcu if mcu is not None else synthetic_mcu(mcu_kb))
        self.mcu_kb, self.jedec = mcu_kb, jedec
        self.corrupt, self.short = set(corrupt), set(short)
        self.flashcrc_wrong, self.end_crc_wrong = flashcrc_wrong, end_crc_wrong
        self.mcu_flaky, self.mdump_short, self.not_reader = mcu_flaky, mdump_short, not_reader
        self.baudrate = 115200          # the host's side of the cable (backup.py sets it)
        self.radio_baud = 115200
        self.timeout = 0
        self.out = []                   # (rate it was sent at, bytes) not yet read
        self.line = bytearray()
        self.state = "console"
        self.sent = []                  # every console line the host sent (for the tests' read-only checks)
        self.host_bytes = bytearray()   # everything the host wrote
        self.mdumps = {}
        self.frames_sent = 0
        self.after = []                 # lines the radio sends after the prompt (flashcrc's result)

    # -- the cable, host side --

    @property
    def in_waiting(self):
        return sum(len(b) for _, b in self.out)

    def read(self, n=1):
        got = bytearray()
        while self.out and len(got) < n:
            rate, b = self.out[0]
            take = b[: n - len(got)]
            if rate != self.baudrate:   # the wrong rate: noise, never FD or a prompt
                take = bytes(0x00 for _ in take)
            got += take
            if len(take) == len(b):
                self.out.pop(0)
            else:
                self.out[0] = (rate, b[len(take):])
        return bytes(got)

    def flush(self):
        pass

    def reset_input_buffer(self):
        self.out.clear()

    def write(self, b):
        self.host_bytes += b
        if self.baudrate != self.radio_baud:
            return len(b)               # garbage at the radio's rate: ignored
        for c in b:
            self.feed(c)
        return len(b)

    # -- the radio --

    def put(self, b):
        if isinstance(b, str):
            b = b.encode()
        self.out.append((self.radio_baud, bytes(b)))

    def feed(self, c):
        if self.state == "console":
            if c == 0x0A and not self.line:
                return
            if c in (0x0D, 0x0A):
                self.put(b"\r\n")
                line = self.line.decode()
                self.line = bytearray()
                self.sent.append(line)
                self.run(line)
                if self.state == "console":
                    self.put(b"> ")
                    for later in self.after:
                        self.put(later)
                    self.after = []
            elif 0x20 <= c <= 0x7E and len(self.line) < 63:
                self.line.append(c)
                self.put(bytes([c]))
        elif self.state == "sync":
            self.syncbuf = (self.syncbuf + bytes([c]))[-4:]
            if self.syncbuf == b"FDS1":
                self.put(b"FDOK")
                self.state = "frames"
                self.send_next()
        elif self.state == "frames":
            if c == ACK:
                self.acked()
            elif c == NAK:
                self.send_current(again=True)
            elif c == CAN:
                self.finish(f"\r\nfdump stopped at {hexs(self.addr + self.done, 6)}: cancelled by the host; "
                            f"back to 115200 baud\r\n")

    def run(self, line):
        w = line.split()
        if not w:
            return
        cmd, args = w[0], w[1:]
        num = lambda s: int(s, 16) if s.lower().startswith("0x") else int(s)  # noqa: E731
        if cmd in ("help", "?"):
            self.put(b"stock firmware here\r\n" if self.not_reader else HELP)
        elif cmd == "sys":
            self.put(f"Ferrite reader {VERSION}  clock 120 MHz  mcu idcode 70050344  flash {self.mcu_kb} KB  "
                     f"uid 3F2A91C07D44012389ABCDEF\r\n")
        elif cmd == "flash":
            cal = self.spi[0xF000:0x10000]
            blank = all(x == 0xFF for x in cal)
            self.put(f"flash id {hexs(self.jedec, 6)} (Winbond, {len(self.spi) // 1024} KB) status 00 uid "
                     f"A0010203040506FF  cal sector sum {hexs(sum(cal), 8)}{' (blank)' if blank else ''}\r\n")
        elif cmd == "flashcrc":
            # The radio answers the prompt first and the result later, from its loop (reader/src/main.rs).
            c = crc32(self.spi) ^ (1 if self.flashcrc_wrong else 0)
            self.after.append(f"flash crc32 {hexs(c, 8)} over {len(self.spi) // 1024} KB, 52 s (read + CRC 1024 KB/s)\r\n")
        elif cmd == "reader":
            self.put(b"reader screen on\r\n")
        elif cmd == "mdump" and len(args) == 2:
            addr, n = num(args[0]), num(args[1])
            end = 0x08000000 + min(self.mcu_kb, 1024) * 1024
            if addr < 0x08000000 or addr >= end or n > end - addr:
                self.put(f"mdump: 0x08000000-0x{end - 1:08X} only\r\n")
                return
            data = bytearray(self.mcu[addr - 0x08000000:addr - 0x08000000 + n])
            k = self.mdumps.get((addr, n), 0)
            self.mdumps[(addr, n)] = k + 1
            if self.mcu_flaky and k == 1 and n > 16:
                data[n // 2] ^= 0x40
            stop = n // 2 if self.mdump_short and k == 0 else n
            self.mdump_short = self.mdump_short and k != 0
            for at in range(0, stop, 32):
                piece = data[at:at + 32]
                self.put(f"{hexs(addr + at, 6)}:{piece.hex().upper()}*{hexs(sum(piece) & 0xFF, 2)}\r\n")
            if stop == n:
                self.put(b"dump: end\r\n")
        elif cmd in ("fdump", "fdumpz") and len(args) >= 2:
            addr, n = num(args[0]), num(args[1])
            baud = num(args[2]) if len(args) > 2 else (230400 if cmd == "fdumpz" else 500000)
            chip = len(self.spi)
            if addr >= chip or n == 0 or n > chip - addr:
                self.put(f"fdump: range {hexs(addr, 6)}+{n:X} outside the {chip // 1024} KB chip\r\n")
                return
            self.put(f"fdump {hexs(addr, 6)} {n:X} {baud} ready, clock 120 MHz\r\n")
            self.radio_baud = baud
            self.state, self.syncbuf = "sync", b""
            self.addr, self.len, self.done, self.z = addr, n, 0, cmd == "fdumpz"
            self.resends, self.crc, self.blocks, self.frame = 0, 0, 0, None
        else:
            self.put(b"?  (help)\r\n")

    # -- fdump's frames (reader.rs `dump` and `fdumpz_run`) --

    def build(self):
        if self.done >= self.len:
            c = self.crc ^ (1 if self.end_crc_wrong else 0)
            payload = b"".join(v.to_bytes(4, "little") for v in (self.addr, self.len, c, self.resends))
            kind, at, size = b"E", self.addr, 16
        else:
            size = min(ZCHUNK if self.z else BLOCK, self.len - self.done)
            at = self.addr + self.done
            chunk = self.spi[at:at + size]
            if not self.z:
                kind, payload = b"B", chunk
            elif all(x == 0xFF for x in chunk):
                kind, payload = b"Z", b"\x01"
            else:
                co = zlib.compressobj(9, zlib.DEFLATED, -15)
                d = co.compress(chunk) + co.flush()
                kind, payload = b"Z", (b"\x04" + d) if len(d) < len(chunk) - 1 else (b"\x00" + chunk)
            self.data_len = size
        hdr = b"FD" + kind + b"\x00" + at.to_bytes(4, "little") + len(payload).to_bytes(2, "little")
        return hdr + payload + crc32(payload, crc32(hdr)).to_bytes(4, "little")

    def send_next(self):
        self.frame = self.build()
        self.send_current()

    def send_current(self, again=False):
        if again:
            self.resends += 1
        k = self.frames_sent
        self.frames_sent += 1
        f = bytearray(self.frame)
        if k in self.corrupt:
            f[HDR] ^= 0x01
        if k in self.short:
            f = f[: len(f) // 2]
        self.put(bytes(f))

    def acked(self):
        if self.frame[2:3] == b"E":
            self.finish(f"\r\nfdump end crc32 {hexs(self.crc, 8)}, {self.len} bytes in {self.blocks} blocks, "
                        f"{self.resends} resends, 12 ms\r\n")
            return
        chunk = self.spi[self.addr + self.done:self.addr + self.done + self.data_len]
        self.crc = crc32(chunk, self.crc)
        self.done += self.data_len
        self.blocks += 1
        self.send_next()

    def finish(self, line):
        self.radio_baud = 115200
        self.state = "console"
        self.put(line)
        self.put(b"uart rx 100 framing 0 overrun 0 ring dropped 0\r\n> ")
