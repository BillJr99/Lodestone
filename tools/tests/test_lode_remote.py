#!/usr/bin/env python3
"""M16: the read-only remote link refuses everything that is not a read, whole forms and addresses included.

The allow list is `tools/lodestone/remote/lode_remote.py`. The command names it chooses from come from the radio's
terminal table, `crates/ferrite-app/src/term/cmd.rs`; this test reads both and fails when a name appears in none of
the allowed forms and no refusal covers it, so a new terminal command cannot be silently passed (or silently
blocked) without someone deciding. Every refusal is driven through the real `serve()`, against a socketpair.
"""

import importlib.util
import os
import re
import socket
import sys
import threading
import time
import unittest

HERE = Path = __file__
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SERVER = os.path.join(ROOT, "tools", "lodestone", "remote", "lode_remote.py")
CMD_RS = os.path.join(ROOT, "crates", "ferrite-app", "src", "term", "cmd.rs")


def load_server():
    spec = importlib.util.spec_from_file_location("lode_remote", SERVER)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def server_reads():
    """READS from the server source."""
    with open(SERVER) as fh:
        src = fh.read()
    m = re.search(r"^READS\s*=\s*frozenset\(\s*\{(.*?)\}\s*\)", src, re.S | re.M)
    assert m, "READS not found"
    return {w.strip().strip('"\'') for w in m.group(1).split(",") if w.strip()}


def terminal_commands():
    """Every command name in the terminal's CMDS table, including the dev-cmds ones."""
    with open(CMD_RS) as fh:
        src = fh.read()
    start = src.index("const CMDS")
    end = src.index("];", start)
    body = src[start:end]
    return [m.group(1) for m in re.finditer(r'\(\s*"([^"]+)"\s*,', body)]


def refuse_forms():
    """Argument forms the server must refuse even though their first word is an allowed command."""
    return ["sat del 1", "sat add", "SAT DEL 1", "sat  del 1", "gps standby 60", "gps nmea off", "gps query", "gps nmea on",
            "load", "bench 1", "ui xyz", "help me", "? now"]


def write_commands():
    """Whole commands from the table that write or act."""
    return ["set", "ch", "zone", "preset", "home", "quick", "slot", "key", "knob", "xb", "clear",
            "txtest", "bk", "fsk", "meter", "synthfsk", "pin", "si", "bt", "rx", "lcd", "crash", "dac",
            "mem", "mem32", "gpio", "mic", "af"]


class FakeRadio:
    def __init__(self):
        self.sent = []

    def ask(self, line):
        self.sent.append(line)
        return b"answer\r\n"


def drive(mod, payload, radio=None):
    """Serve one client over a socketpair: what the client got back, and what reached the cable."""
    radio = radio or FakeRadio()
    cli, srv = socket.socketpair()

    def run():
        mod.serve(srv, radio)

    threading.Thread(target=run, daemon=True).start()
    cli.sendall(payload)
    cli.settimeout(2.0)
    answered = []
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
        got = b"".join(answered)
        if payload.count(b"\n") <= got.count(b"\r\n"):
            break                       # one answer line per command sent
    time.sleep(0.05)
    cli.close()
    sent = list(getattr(radio, "sent", []))       # a radio that raises before recording still counts as not sent
    return b"".join(answered), sent


class Forms(unittest.TestCase):
    def setUp(self):
        self.mod = load_server()

    def test_every_terminal_command_name_is_covered_by_a_read_form_or_a_refusal(self):
        """A command name must be either an allowed form or one this test proves is refused."""
        cmds = set(terminal_commands())
        allowed_words = server_reads() | {"get"}
        covered = allowed_words | set(write_commands()) | {f.split()[0] for f in refuse_forms()}
        undeclared = sorted(c for c in cmds if c not in covered)
        self.assertEqual(undeclared, [], f"command names on neither list: {undeclared}")

    def test_read_forms_pass_and_reach_the_radio(self):
        for form in ("help", "?", "dump", "bench", "sat", "gps", "ui", "ui keys", "ui status", "ui radio"):
            reply, sent = drive(self.mod, form.encode() + b"\r\n")
            self.assertEqual(sent, [form.encode()], form)
            self.assertIn(b"answer", reply, form)

    def test_get_with_any_arguments_passes(self):
        """`get` reads a setting or page; it has no form that writes, so every path passes."""
        for form in ("get", "get 0 5 1", "get 3 2", "get 0 5 1 1"):
            reply, sent = drive(self.mod, form.encode() + b"\r\n")
            self.assertEqual(sent, [form.encode()], form)
            self.assertIn(b"answer", reply, form)

    def test_write_forms_are_refused_without_reaching_the_radio(self):
        for cmd in write_commands():
            reply, sent = drive(self.mod, cmd.encode() + b"\r\n")
            self.assertIn(b"refused", reply, cmd)
            self.assertEqual(sent, [], f"{cmd} reached the radio")

    def test_argument_forms_that_write_are_refused(self):
        """`sat del N` deletes, `sat add` pastes, `load` opens the upload: the first word alone must not decide."""
        for form in refuse_forms():
            reply, sent = drive(self.mod, form.encode() + b"\r\n")
            self.assertIn(b"refused", reply, form)
            self.assertEqual(sent, [], f"{form!r} reached the radio")

    def test_case_and_extra_spaces_do_not_open_a_hole(self):
        for form in ("GET 0 5 1", "Get 0 5 1", "  get   0 5 1  ", "HELP", "Ui Keys"):
            reply, sent = drive(self.mod, form.encode() + b"\r\n")
            self.assertNotEqual(sent, [], form)
        for form in ("Load", "LOAD", "Sat Del 2", "SAT ADD"):
            reply, sent = drive(self.mod, form.encode() + b"\r\n")
            self.assertIn(b"refused", reply, form)
            self.assertEqual(sent, [], form)

    def test_control_characters_are_never_passed(self):
        for byte in (0x00, 0x01, 0x1B, 0x7F):
            payload = b"get " + bytes([byte]) + b"1\r\n"
            reply, sent = drive(self.mod, payload)
            self.assertEqual(sent, [], f"control byte 0x{byte:02x} reached the radio")
            self.assertTrue(reply.startswith(b"ERR "), f"no refusal line for 0x{byte:02x}: {reply!r}")

    def test_a_line_without_a_newline_is_closed_rather_than_buffered_forever(self):
        cli, srv = socket.socketpair()
        radio = FakeRadio()

        def run():
            self.mod.serve(srv, radio)

        threading.Thread(target=run, daemon=True).start()
        cli.sendall(b"a" * 400)               # no newline, far past the limit
        cli.settimeout(3.0)
        got = cli.recv(4096)
        self.assertIn(b"too long", got)
        self.assertEqual(radio.sent, [])
        cli.close()

    def test_two_lines_are_judged_separately(self):
        reply, sent = drive(self.mod, b"set 5 1\r\nget 1 2\r\n")
        self.assertIn(b"refused", reply)
        self.assertEqual(sent, [b"get 1 2"])

    def test_a_dropped_link_tells_the_client_rather_than_hanging(self):
        class BrokenRadio:
            def ask(self, line):
                raise OSError("cable gone")

        reply, _ = drive(self.mod, b"get 1\r\n", BrokenRadio())
        self.assertIn(b"failed", reply)


class Addresses(unittest.TestCase):
    """Only loopback may be listened on, by address or by name."""

    def setUp(self):
        self.mod = load_server()

    def test_loopback_spellings_resolve(self):
        for spec in ("127.0.0.1:8765", "::1:8765", "[::1]:8765"):
            host, port, family = self.mod.resolve_listen(spec)
            self.assertIn(host, ("127.0.0.1", "::1"), spec)

    def test_everything_else_is_refused_before_any_socket_exists(self):
        for spec in ("192.168.1.5:8765", "0.0.0.0:8765", "[::]:8765", "example.com:8765", "localhost.evil.test:8765"):
            with self.assertRaises((ValueError, socket.gaierror), msg=spec):
                self.mod.resolve_listen(spec)

    def test_main_exits_and_opens_no_socket_for_a_non_loopback_address(self):
        class ExplodingSocket:
            def __init__(self, *a, **k):
                raise AssertionError("main opened a socket for a refused address")

        old = self.mod.socket.socket
        self.mod.socket.socket = ExplodingSocket
        try:
            with self.assertRaises(SystemExit):
                self.mod.main(["--port", "/dev/null", "--listen", "192.168.1.5:8765"])
        finally:
            self.mod.socket.socket = old


if __name__ == "__main__":
    unittest.main()
