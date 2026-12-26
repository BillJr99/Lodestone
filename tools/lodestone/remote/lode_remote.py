#!/usr/bin/env python3
"""Read a radio over a localhost socket: every line is one terminal command, and only read forms pass.

The satellite gateway's scheduler and a phone app can reach a radio plugged into this computer without being on the
same USB bus. The server is a hop, not an endpoint with an opinion: it opens the cable, listens on loopback only,
and passes a line to the radio when that exact command form is on READS. Anything else is refused here and never
reaches the port, so a transmit or a settings write cannot come through even by accident. A command the radio gains
later is refused until someone adds its form below.

    python3 lode_remote.py --port /dev/ttyUSB0 --listen 127.0.0.1:8765

Then bring the connection with ssh -L 8765:127.0.0.1:8765 HOST (or a VPN). There is no port open beyond the machine
and no crypto of our own: see docs/lodestone/REMOTE.md.

Standard library plus pyserial for the cable, which the project already declares (`docs/lodestone/m0/REFERENCES.md`,
`tools/term.py`, `tools/ferrite_link.py`) and installs in `.venv`.
"""

import argparse
import ipaddress
import os
import socket
import struct
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
import ferrite_link  # noqa: E402

BAUD = 115_200
LINE_MAX = 256          # a terminal line is far shorter; refuse anything longer
BUF_MAX = LINE_MAX + 2  # bytes held before a newline arrives; close past this
ANSWER_WAIT = 3.0       # seconds to collect the answer after a read
DRAIN_TOTAL = 8.0       # cap on one answer: a radio that talks all the time still finishes
DRAIN_IDLE = 0.05

# The command forms this link may pass, spelled out rather than by first word. Each comes from
# crates/ferrite-app/src/term/cmd.rs; tools/tests/test_lode_remote.py reads that table and fails when a command name
# appears in none of these forms and no refusal covers it.
#
# Not one of them writes:
#   help, ?            the command list
#   dump               memory windows
#   bench              the radio readback (takes no argument)
#   sat                lists the satellites (`sat add` pastes a TLE, `sat del N` deletes: both refused)
#   gps                the last GGA (`gps query|nmea|standby` send to the module on a bench build: refused)
#   ui                 ui, ui keys, ui status, ui radio (every other word is refused by the radio itself)
#   get ...            value(app, dev, path): reads a setting or page and answers. It calls no setter, sends
#                      nothing to the radio, and its "not the default" note is computed from what was read.
# Everything else in the table writes or acts, and `load` (Done::Load) opens the settings upload.
READS = frozenset(
    {
        "help", "?", "dump", "bench", "sat", "gps",
        "ui", "ui keys", "ui status", "ui radio",
    }
)

REFUSED = b"ERR refused: %s is not a read\r\n"
UNKNOWN = b"ERR unknown command\r\n"
TOO_LONG = b"ERR line too long\r\n"


def allowed(line):
    """The line's command form, lowercased, when it is exactly one READS entry; None when it is not."""
    text = line.strip().lower()
    if not text:
        return None
    if text == "get" or text.startswith("get "):
        return text                      # a read path, at any depth and with none
    return text if text in READS else None


def read_word(text):
    return text.split(None, 1)[0] if text else ""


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

    def _drain(self, first_wait, total_cap, idle_gap=DRAIN_IDLE):
        """Collect until the radio goes quiet, but never for longer than *total_cap* seconds or more than 1 MiB."""
        end, out, cap_end = time.time() + total_cap, b"", time.time() + first_wait
        while True:
            left = min(end, cap_end) - time.time()
            if left <= 0:
                break
            self.ser.timeout = max(0.01, min(left, 0.1))
            chunk = self.ser.read(4096)
            if chunk:
                out += chunk
                cap_end = time.time() + idle_gap      # keep going only while bytes still arrive
                if len(out) > 1 << 20:
                    break
        return out

    def ask(self, line):
        """Send one line and read what the radio answers until it settles."""
        with self.lock:
            self._drain(DRAIN_IDLE, ANSWER_WAIT)
            self.ser.write(line + b"\r")
            return self._drain(ANSWER_WAIT, DRAIN_TOTAL)


def judge(conn, raw):
    """Answer for one complete line, without touching the radio unless the form is a read."""
    if len(raw) > LINE_MAX:
        conn.sendall(TOO_LONG)
        return None
    # the whole line must be printable ASCII: a control character or high byte means it is not a terminal command,
    # whatever its first word looks like.
    if any(not (0x20 <= b < 0x7F) for b in raw):
        conn.sendall(UNKNOWN)
        return None
    form = allowed(raw.decode("ascii"))
    if form is None:
        conn.sendall(REFUSED % read_word(raw.lower()))
        return None
    return raw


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
            if b"\n" not in buf and len(buf) > BUF_MAX:
                # a client that never sends a newline would grow the buffer without end
                try:
                    conn.sendall(TOO_LONG)
                except OSError:
                    pass
                return
            while True:
                at = buf.find(b"\n")
                if at < 0:
                    break
                raw, buf = buf[:at], buf[at + 1:]
                if raw.endswith(b"\r"):
                    raw = raw[:-1]
                line = judge(conn, raw)
                if line is None:
                    continue
                try:
                    conn.sendall(radio.ask(line))
                except Exception as exc:                       # a dropped cable is a clear refusal, not a hang
                    conn.sendall(b"ERR radio link failed: %s\r\n" % str(exc).encode())
    except OSError:
        return
    finally:
        # Closing here would drop anything still in the kernel buffer that the client has not read, so linger
        # briefly and let the peer drain before the socket goes away.
        try:
            conn.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 2))
        except OSError:
            pass
        try:
            conn.close()
        except Exception:
            pass


def resolve_listen(spec):
    """HOST:PORT, accepted only when HOST resolves to a loopback address."""
    host, sep, port_s = spec.rpartition(":")
    if not sep or not host:
        raise ValueError(f"--listen needs HOST:PORT, got {spec!r}")
    if host.startswith("[") and host.endswith("]"):
        host = host[1:-1]
    infos = socket.getaddrinfo(host, port_s, type=socket.SOCK_STREAM)
    addrs = [ipaddress.ip_address(info[4][0]) for info in infos]
    if not addrs or not all(a.is_loopback for a in addrs):
        raise ValueError(f"refusing to listen beyond this machine: {host} resolves to {addrs}")
    return host, int(port_s), infos[0][0]


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--port", default=None, help="the cable: a device, or a radio's name (radios.toml)")
    ap.add_argument("--baud", type=int, default=BAUD)
    ap.add_argument("--listen", default="127.0.0.1:8765", metavar="HOST:PORT",
                    help="the local address to bind (default 127.0.0.1:8765; only loopback is accepted)")
    args = ap.parse_args(argv)

    try:
        host, port, family = resolve_listen(args.listen)
    except (ValueError, socket.gaierror) as exc:
        sys.exit(str(exc))

    try:
        radio = Radio(args.port, args.baud)
    except Exception as exc:
        sys.exit(f"could not open the cable: {exc}")

    srv = socket.socket(family, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port))
    srv.listen(2)
    print(f"lode-remote: {args.port or 'auto'} -> {args.listen}; reads only: {' '.join(sorted(READS))} and get ...",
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
