#!/usr/bin/env python3
"""Export a radio's memory (channels, zones, presets, user settings) to a text file tools/loadch.py reads back.

    python3 tools/lodestone/memexport.py export PORT OUT.txt     # reads the radio's `dump` over the link
    python3 tools/lodestone/memexport.py check FILE              # validates a file offline, no port

Only a radio that is running Lodestone (or Ferrite) answers the link terminal: stock firmware and the backup reader
do not, and this refuses to guess. It sends one read-only command (`dump`) and writes nothing to the radio.
The file holds the `set`, `zone`, `preset`, `ch` and `home` lines the terminal's `dump` writes (the lines `load`
takes), plus its `#` comments; OUT.txt.sha256 (sha256sum format) is written next to it.
"""
import hashlib
import os
import re
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

KINDS = ("set", "zone", "preset", "ch", "home")
LINE = re.compile(r"^(?:#.*|(?:%s)(?:\s.*)?)$" % "|".join(KINDS))


# Exit codes of `export`, one per cause, so the installer can say the right thing (2 is any other reason).
RC_OTHER, RC_NO_PYSERIAL, RC_PIN, RC_NO_TERMINAL, RC_TIMEOUT, RC_NO_PORT = 2, 3, 4, 5, 6, 7


class MemoryUnavailable(Exception):
    """The radio's memory cannot be read this way (the reason is the message; `code` is the exit status)."""

    def __init__(self, msg, code=RC_OTHER):
        super().__init__(msg)
        self.code = code


def classify(e, port, stage="open"):
    """The MemoryUnavailable for an exception raised while opening the link (`stage` open: a radio that never answers
    HELLO is stock firmware or the reader) or while reading `dump` (the link was up: a real timeout)."""
    name = type(e).__name__
    if isinstance(e, ImportError):
        return MemoryUnavailable("pyserial is not installed on this computer: run `pip install pyserial`, then try "
                                 f"again ({e})", RC_NO_PYSERIAL)
    if name == "RadioError" and getattr(e, "status", None) == 5:
        return MemoryUnavailable(f"the radio on {port} is PIN-locked (Bluetooth PIN): this tool has no PIN option, so "
                                 "it cannot export its memory; turn the lock off on the radio, or use --memory FILE",
                                 RC_PIN)
    if stage == "dump" and (isinstance(e, TimeoutError) or name in ("timeout", "ReadTimeout")):
        return MemoryUnavailable(f"timed out waiting for the radio's dump on {port}: check the cable and that the radio is "
                                 "on, then try again", RC_TIMEOUT)
    if name == "ProtocolError":
        return MemoryUnavailable(f"{e}", RC_OTHER)
    if name == "PortError" or (isinstance(e, OSError) and not isinstance(e, TimeoutError)):
        return MemoryUnavailable(f"could not open {port} ({name}: {e}): is the cable plugged in, and is another "
                                 "program using it?", RC_NO_PORT)
    return MemoryUnavailable(f"no Lodestone terminal answered on {port} ({name}: {e}): the radio is probably running "
                             "stock firmware or the backup reader (they have no terminal to read memory from); if it "
                             "should be running Lodestone, check the cable and that the radio is on",
                             RC_NO_TERMINAL)


def filter_dump(text):
    """The dump's lines worth keeping: comments and the five kinds `load` takes. Returns (lines, dropped)."""
    keep, dropped = [], []
    for raw in text.replace("\r", "").split("\n"):
        line = raw.strip()
        if not line:
            continue
        (keep if LINE.match(line) else dropped).append(line)
    return keep, dropped


def validate(path):
    """Problems with a memory file (empty list: every line is a comment or a known kind, and there is content)."""
    try:
        with open(path) as f:
            text = f.read()
    except OSError as e:
        return [f"{path}: {e}"]
    keep, dropped = filter_dump(text)
    errs = [f"line not understood by load: {l[:60]}" for l in dropped]
    if not [l for l in keep if not l.startswith("#")]:
        errs.append(f"{path} holds no channel, zone or setting lines")
    return errs


def _temp_beside(path, data):
    """Writes `data` to a new temp file in `path`'s folder, flushed to disk. Returns the temp's path."""
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(os.path.abspath(path)), prefix=".memexport-", suffix=".tmp")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
    except BaseException:
        os.unlink(tmp)
        raise
    return tmp


def _sync_dir(path):
    try:
        fd = os.open(os.path.dirname(os.path.abspath(path)), os.O_RDONLY)
    except OSError:
        return
    try:
        os.fsync(fd)
    except OSError:
        pass
    finally:
        os.close(fd)


def write_atomic(path, data, overwrite=True):
    """`data` into `path` through a temp file in the same folder (flushed, then renamed): a reader sees the old file or
    the whole new one, never a part. With overwrite=False an existing `path` is never replaced (FileExistsError)."""
    tmp = _temp_beside(path, data)
    try:
        if overwrite:
            os.replace(tmp, path)
        else:
            try:
                os.link(tmp, path)              # fails with FileExistsError when `path` exists: no check-then-open
            except FileExistsError:
                raise
            except OSError:                     # a filesystem without hard links: reserve the name exclusively
                os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644))
                os.replace(tmp, path)
                tmp = None
    finally:
        if tmp and os.path.exists(tmp):
            os.unlink(tmp)
    _sync_dir(path)


def write_sidecar(path):
    """OUT.sha256 beside `path`, in sha256sum format, written atomically. Returns the hex digest."""
    with open(path, "rb") as f:
        h = hashlib.sha256(f.read()).hexdigest()
    write_atomic(path + ".sha256", f"{h}  {os.path.basename(path)}\n".encode())
    return h


def verify_sidecar(path):
    try:
        with open(path + ".sha256") as f:
            want = f.read().split()[0]
        with open(path, "rb") as f:
            return hashlib.sha256(f.read()).hexdigest() == want
    except (OSError, IndexError):
        return False


def export(port, out, radio_factory=None):
    """Reads `dump` from the radio on `port` into `out` (a new file, never overwritten). Returns the lines written."""
    if os.path.exists(out):                     # an early, friendly refusal; the write itself is exclusive too
        raise MemoryUnavailable(f"{out} already exists: it is never overwritten")
    try:
        if radio_factory is None:
            import ferrite_link as fl
            radio_factory = fl.Radio
        radio = radio_factory(port)
    except Exception as e:  # noqa: BLE001 (every cause maps to its own message in classify)
        raise classify(e, port) from e
    try:
        text = radio.cmd("dump")
    except Exception as e:  # noqa: BLE001
        raise classify(e, port, "dump") from e
    finally:
        close = getattr(radio, "close", None)
        if close:
            close()
    keep, _ = filter_dump(text)
    if not [l for l in keep if not l.startswith("#")]:
        raise MemoryUnavailable("the radio's dump held no channel, zone or setting lines: nothing saved")
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    try:
        write_atomic(out, ("\n".join(keep) + "\n").encode(), overwrite=False)
    except FileExistsError:
        raise MemoryUnavailable(f"{out} already exists: it is never overwritten") from None
    write_sidecar(out)
    return len(keep)


def main(argv=None):
    a = list(sys.argv[1:] if argv is None else argv)
    try:
        if len(a) == 3 and a[0] == "export":
            n = export(a[1], a[2])
            print(f"memory: {n} lines saved to {a[2]} (SHA-256 in {a[2]}.sha256)")
            return 0
        if len(a) == 2 and a[0] == "check":
            errs = validate(a[1])
            for e in errs:
                print(e)
            print("memory file ok" if not errs else "memory file refused")
            return 1 if errs else 0
    except MemoryUnavailable as e:
        print(f"memory: {e}", file=sys.stderr)
        return e.code
    print(__doc__, file=sys.stderr)
    return 64


if __name__ == "__main__":
    sys.exit(main())
