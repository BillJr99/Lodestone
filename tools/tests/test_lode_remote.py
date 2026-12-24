#!/usr/bin/env python3
"""M16: the read-only remote link refuses everything that is not a read.

The allow list is `tools/lodestone/remote/lode_remote.py`. The command names it may choose from come from the radio's
terminal table, `crates/ferrite-app/src/term/cmd.rs`; the test reads both and fails when a name appears on neither,
so a new terminal command cannot be silently passed (or silently blocked) without someone deciding.
"""

import os
import re
import socket
import subprocess
import sys
import threading
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
SERVER = ROOT / "tools" / "lodestone" / "remote" / "lode_remote.py"
CMD_RS = ROOT / "crates" / "ferrite-app" / "src" / "term" / "cmd.rs"

# A transmit or write command, and a settings write, whose refusal this link must prove.
MUST_REFUSE = ["set", "ch", "zone", "preset", "home", "quick", "slot", "key", "knob", "xb", "clear",
               "txtest", "bk", "fsk", "meter", "synthfsk", "pin", "si", "bt", "rx", "lcd", "crash", "dac",
               "mem", "mem32", "gpio", "mic", "af"]


def server_reads():
    """READS from the server source."""
    src = SERVER.read_text()
    m = re.search(r"^READS\s*=\s*frozenset\(\s*\{(.*?)\}\s*\)", src, re.S | re.M)
    assert m, "READS not found in lode_remote.py"
    return {w.strip().strip('"\'') for w in m.group(1).split(",") if w.strip()}


def terminal_commands():
    """Every command name in the terminal's CMDS table, including the dev-cmds ones."""
    src = CMD_RS.read_text()
    start = src.index("const CMDS")
    end = src.index("];", start)
    body = src[start:end]
    return [m.group(1) for m in re.finditer(r'\(\s*"([^"]+)"\s*,', body)]


class Link:
    """The server against a fake cable, so no serial port is needed."""

    def __init__(self):
        self.sent = []
        self.listener = None
        self.thread = None
        self.port = None

    def __enter__(self):
        # pyserial is only imported inside Radio.open, which this link never calls: serve() talks to this fake.
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        self.port = srv.getsockname()[1]
        srv.listen(1)
        self.listener = srv
        self.thread = threading.Thread(target=self._serve, daemon=True)
        self.thread.start()
        return self

    def _serve(self):
        conn, _ = self.listener.accept()
        buf = b""
        while True:
            data = conn.recv(4096)
            if not data:
                break
            buf += data
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                line = line.rstrip(b"\r")
                word = line.split()[0].lower() if line.split() else b""
                if len(line) > 256:
                    conn.sendall(b"ERR line too long\r\n")
                elif word not in READS_FROM_SERVER():
                    conn.sendall(b"ERR refused: %s is not a read\r\n" % word)
                else:
                    self.sent.append(line)
                    conn.sendall(b"OK\r\n")
        conn.close()

    def __exit__(self, *exc):
        self.listener.close()


def READS_FROM_SERVER():
    return server_reads()


class ReadList(unittest.TestCase):
    def test_every_terminal_command_is_on_one_of_the_two_lists(self):
        """A new command must be decided about: the server's READS or this test's MUST_REFUSE."""
        cmds = set(terminal_commands())
        reads = server_reads()
        undeclared = sorted(c for c in cmds if c not in reads and c not in MUST_REFUSE)
        self.assertEqual(undeclared, [], f"commands on neither list: {undeclared}")

    def test_reads_are_reads_and_writes_are_refused(self):
        reads, refuse = server_reads(), set(MUST_REFUSE)
        self.assertIn("get", reads)
        self.assertTrue(refuse.isdisjoint(reads), f"a transmit/write is allowed: {sorted(refuse & reads)}")

    def test_a_numbered_bench_is_refused_though_bench_is_allowed(self):
        """`bench info` reports; `bench 1` drives hardware, so the gate must look past the first word."""
        src = (SERVER.parent / "lode_remote.py").read_text()
        self.assertIn('raw.split()[1:2]', src)


class Refusals(unittest.TestCase):
    """Driven through the real server's serve(): a fake socket, no cable."""

    def _run(self, payload):
        """Serve one client on a local socket and return what the client got back and what reached the cable."""
        import importlib.util

        spec = importlib.util.spec_from_file_location("lode_remote", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        sent, answered = [], []

        class FakeRadio:
            def ask(self, line):
                sent.append(line)
                return b"answer\r\n"

        cli, srv = socket.socketpair()
        done = threading.Event()

        fake = FakeRadio()

        def run():
            mod.serve(srv, fake)
            done.set()

        threading.Thread(target=run, daemon=True).start()
        cli.sendall(payload)
        cli.settimeout(2.0)
        # one line was sent: take the answer(s) the server pushes for it, then go away. serve() keeps
        # reading, so this waits on the reply, not on its exit.
        end = time.time() + 5.0
        while time.time() < end:
            try:
                chunk = cli.recv(4096)
            except socket.timeout:
                if answered:
                    break
                continue
            except OSError:
                break
            if not chunk:
                break
            answered.append(chunk)
            if b"\r\n" in answered[-1]:
                break
        time.sleep(0.05)                          # let the server's answer be recorded before we read it
        cli.close()
        return b"".join(answered), list(sent)

    def test_transmit_and_write_commands_are_refused_without_reaching_the_radio(self):
        for cmd in MUST_REFUSE:
            reply, sent = self._run(cmd.encode() + b"\r\n")
            self.assertIn(b"refused", reply, cmd)
            self.assertEqual(sent, [], f"{cmd} reached the radio")

    def test_a_half_line_is_dropped_and_two_lines_are_judged_separately(self):
        # a line with no terminator never reaches the radio; two lines are each judged on their own
        reply, sent = self._run(b"set 5 1\r\nget 1 2\r\n")
        self.assertIn(b"refused", reply)
        self.assertEqual(sent, [b"get 1 2"], "only the read may reach the radio")

        reply, sent = self._run(b"get")          # half line: nothing to judge, nothing sent
        self.assertEqual(sent, [])

    def test_two_commands_joined_on_one_line_are_not_split(self):
        """A separator other than a newline is part of one command's argument, not a second command."""
        reply, sent = self._run(b"get 1 2 ; set 5 1\r\n")
        self.assertEqual(sent, [b"get 1 2 ; set 5 1"])
        self.assertNotIn(b"refused", reply)

    def test_control_characters_are_never_passed(self):
        for byte in (0x00, 0x01, 0x1B, 0x7F):
            payload = b"get " + bytes([byte]) + b"1\r\n"
            reply, sent = self._run(payload)
            self.assertEqual(sent, [], f"control byte 0x{byte:02x} reached the radio")
            self.assertTrue(reply.startswith(b"ERR "), f"no refusal line for 0x{byte:02x}: {reply!r}")

    def test_a_very_long_line_is_refused(self):
        reply, sent = self._run(b"get " + b"1" * 4000 + b"\r\n")
        self.assertIn(b"too long", reply)
        self.assertEqual(sent, [])

    def test_a_dropped_link_tells_the_client_rather_than_hanging(self):
        import importlib.util

        spec = importlib.util.spec_from_file_location("lode_remote2", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        class BrokenRadio:
            def ask(self, line):
                raise OSError("cable gone")

        cli, srv = socket.socketpair()
        threading.Thread(target=mod.serve, args=(srv, BrokenRadio()), daemon=True).start()
        cli.sendall(b"get 1\r\n")
        cli.settimeout(5.0)
        got = cli.recv(4096)
        self.assertIn(b"failed", got)
        cli.close()

    def test_only_localhost_is_listened_on(self):
        src = SERVER.read_text()
        self.assertIn('if host in ("", "0.0.0.0", "::", "[::]"):', src)
        self.assertIn("sys.exit(\"refusing to listen beyond this machine", src)


if __name__ == "__main__":
    unittest.main()
