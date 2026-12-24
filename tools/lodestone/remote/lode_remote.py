#!/usr/bin/env python3
"""Read a radio over a localhost socket: every line is one terminal command, and only reads pass.

The satellite gateway's scheduler and a phone app can reach a radio plugged into this computer without being on the
same USB bus. The server is a hop, not an endpoint with an opinion: it opens the cable, listens on 127.0.0.1 only,
and passes a line to the radio when that command is on READS. Anything else is refused here and never reaches the
port, so a transmit or a settings write cannot come through even by accident. A command the radio gains later is
refused until someone adds it below.

    python3 lode_remote.py --port /dev/ttyUSB0 --listen 127.0.0.1:8765

Then bring the connection with ssh -L 8765:127.0.0.1:8765 HOST (or a VPN). There is no port open beyond the machine
and no crypto of our own: see docs/lodestone/REMOTE.md.

Standard library only. Needs pyserial for the cable (.venv).
"""

import argparse
import os
import re
import socket
import struct
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
import ferrite_link  # noqa: E402

BAUD = 115_200
LINE_MAX = 256          # a terminal line is far shorter; refuse anything longer
ANSWER_WAIT = 3.0       # seconds to collect the answer after a read
IDLE_WAIT = 0.05

# The commands this link may pass. Every name comes from crates/ferrite-app/src/term/cmd.rs (TERM-12); the test
# tools/tests/test_lode_remote.py reads that table and fails when a name appears on neither list.
#
# `bench` is here because `bench info` reports. Only that form passes: `serve` refuses `bench N`, which drives
# hardware (and `txtest`, a numbered bench, transmits). A future slice that ever passes a write reopens this list.
READS = frozenset(
    {
        "help", "?", "get", "ui", "bench", "dump", "gps", "load", "sat",
    }
)
REFUSED = b"ERR refused: %s is not a read\r\n"
UNKNOWN = b"ERR unknown command\r\n"
TOO_LONG = b"ERR line too long\r\n"
BUSY = b"ERR radio busy\r\n"


def split(line):
    """The first word of a line, lowercased, or None when it has no printable ASCII word."""
    parts = line.split(None, 1)
    if not parts:
        return None
    word = parts[0]
    if not word or any(not (0x20 < b < 0x7F) for b in word):
        return None                       # a control character or high byte: never a command
    return word.lower().decode("ascii")


class Radio:
    """One cable, held by the accept loop: lines go out, their answer comes back."""

    def __init__(self, spec=None, baud=BAUD):
        self.ser = None
        self.spec = spec
        self.baud = baud
        self.lock = threading.Lock()
        self.open()

    def open(self):
        import serial

        port = ferrite_link.resolve_port(self.spec, cable_only=True)
        self.ser = serial.Serial(port, self.baud, timeout=0.1)

    def close(self):
        if self.ser is not None:
            try:
                self.ser.close()
            except Exception:
                pass

    def _drain(self, seconds):
        end, out = time.time() + seconds, b""
        while True:
            left = end - time.time()
            if left <= 0:
                break
            self.ser.timeout = min(left, 0.1)
            chunk = self.ser.read(4096)
            if chunk:
                out += chunk
                end = time.time() + IDLE_WAIT     # keep going while bytes still arrive
        return out

    def ask(self, line):
        """Send one line and read what the radio answers until it settles."""
        with self.lock:
            self._drain(IDLE_WAIT)
            self.ser.write(line + b"\r")
            return self._drain(ANSWER_WAIT)


def serve(conn, radio):
    """One client: lines until it closes, each one judged before anything is sent."""
    buf = b""
    conn.settimeout(None)
    try:
        while True:
            try:
                data = conn.recv(4096)
            except (BrokenPipeError, ConnectionResetError):
                break
            if not data:
                break                       # the client is done; judge whatever whole lines arrived
            buf += data
            while True:
                at = buf.find(b"\n")
                if at < 0:
                    break
                raw, buf = buf[:at], buf[at + 1:]
                if raw.endswith(b"\r"):
                    raw = raw[:-1]
                # the whole line must be printable ASCII: a control character or high byte anywhere means it
                # is not a terminal command, whatever its first word looks like.
                if any(not (0x20 <= b < 0x7F) for b in raw):
                    conn.sendall(UNKNOWN)
                    continue
                if len(raw) > LINE_MAX:
                    conn.sendall(TOO_LONG)
                    continue
                word = split(raw)
                if word is None:
                    conn.sendall(UNKNOWN)
                    continue
                if word not in READS:
                    conn.sendall(REFUSED % word.encode())
                    continue
                if word == "bench" and raw.split()[1:2] not in ([], [b"info"]):
                    # the numbered benches drive hardware; only the list form passes
                    conn.sendall(REFUSED % word.encode())
                    continue
                try:
                    conn.sendall(radio.ask(raw))
                except Exception as exc:                       # a dropped cable is a clear refusal, not a hang
                    conn.sendall(b"ERR radio link failed: %s\r\n" % str(exc).encode())
    except OSError:
        return
    finally:
        # Closing here would drop anything still in the kernel buffer that the client has not read, so
        # linger briefly and let the peer drain before the socket goes away.
        try:
            conn.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 2))
        except OSError:
            pass
        try:
            conn.close()
        except Exception:
            pass


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--port", default=None, help="the cable: a device, or a radio's name (radios.toml)")
    ap.add_argument("--baud", type=int, default=BAUD)
    ap.add_argument("--listen", default="127.0.0.1:8765", metavar="HOST:PORT",
                    help="the local address to bind (default 127.0.0.1:8765; never 0.0.0.0)")
    args = ap.parse_args(argv)

    host, _, port_s = args.listen.rpartition(":")
    if not host:
        sys.exit("--listen needs HOST:PORT")
    if host in ("", "0.0.0.0", "::", "[::]"):
        sys.exit("refusing to listen beyond this machine: use 127.0.0.1 (bring it by ssh -L or a VPN)")

    try:
        radio = Radio(args.port, args.baud)
    except Exception as exc:
        sys.exit(f"could not open the cable: {exc}")

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, int(port_s)))
    srv.listen(2)
    print(f"lode-remote: {args.port or 'auto'} -> {args.listen}; reads only: {' '.join(sorted(READS))}",
          flush=True)
    try:
        while True:
            conn, _ = srv.accept()
            threading.Thread(target=serve, args=(conn, radio), daemon=True).start()
    except KeyboardInterrupt:
        pass
    finally:
        srv.close()
        radio.close()


if __name__ == "__main__":
    main()
