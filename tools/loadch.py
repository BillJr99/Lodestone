"""Load a channel file (`zone`/`ch` terminal lines, as `dump` writes them) into a radio over the link, one line
at a time. Each line goes through the terminal's own `ch`/`zone` commands (TERM rules): validated as an edit on the
radio would be, then saved by the store; nothing is written to flash directly.

    .venv/bin/python tools/loadch.py PORT FILE [--dry]        # PORT: the cable, ble:ID, a radio's name or auto

Stops at the first line the radio refuses. Lists channels and zones already on the radio that the file doesn't
set (they are left as they are; delete them on the radio if unwanted). --dry checks the file and lists only (it still reads the radio's `dump`; with PORT `-` it opens no port).

`--dry` with PORT `-` checks every line against the grammar of the terminal's `load` (crates/ferrite-app/src/term/cmd.rs
`line_run` with loading=true): the command must be set, zone, preset, ch or home, with the arguments that command needs,
and the line must fit the terminal's 255-byte line buffer. It does NOT ask a radio whether it would accept the values
(frequency limits, zone room, transmit rules): only the radio's own refusal at upload time can tell.

How a reply is judged (fail closed). Over the link a refusal comes back as status `invalid` (ferrite_link raises
RadioError), and an accepted line comes back as the terminal's own words: `Channel N saved`, `Zone N saved|unchanged`,
`Preset N saved|unchanged`, `Home channel: N`, `No home channel`, or `0 <path> <name>: <value>` for `set`. Anything
else, including an empty reply, a known refusal phrase or a reply that does not fit the line sent, counts as refused."""
import argparse, os, re, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

LINE_MAX = 255                                  # the terminal's line buffer (cmd.rs LINE_MAX)
KINDS = ("set", "zone", "preset", "ch", "home")
KIND_OK = {                                     # what the terminal answers when it applied a line of that kind
    "ch": re.compile(r"^Channel \d+ (saved|deleted)( \(no name\))?$"),
    "zone": re.compile(r"^Zone \d+ (saved|unchanged)$"),
    "preset": re.compile(r"^Preset \d+ (saved|unchanged)$"),
    "home": re.compile(r"^(Home channel: \d+|No home channel)$"),
    "set": re.compile(r"^0(?: \d+)+ [^:\n]+: .*$"),
}
REFUSAL = re.compile(r"invalid|can't|no such|refus|not changed|doesn't exist|not in this build|text pack|full or busy",
                     re.I)


def lines(path):
    with open(path) as f:
        for l in f:
            l = l.strip()
            if l and not l.startswith("#"):
                yield l


def check_lines(path):
    """Problems with the file against the grammar of the terminal's `load` (empty list: every line is well formed)."""
    try:
        with open(path, encoding="utf-8") as f:
            raw = f.read().replace("\r", "").split("\n")
    except (OSError, UnicodeDecodeError) as e:
        return [f"{path}: {e}"]
    errs, n = [], 0
    for no, l in enumerate(raw, 1):
        l = l.strip()
        if not l or l.startswith("#") or l == "end":
            continue
        n += 1
        words = l.split()
        if len(l.encode("utf-8")) > LINE_MAX:
            errs.append(f"line {no}: longer than the terminal's {LINE_MAX}-byte line")
        elif any(ord(c) < 32 or ord(c) == 127 for c in l):
            errs.append(f"line {no}: control characters: {l[:40]!r}")
        elif words[0] not in KINDS:
            errs.append(f"line {no}: `{words[0]}` is not a load command (set, zone, preset, ch, home): {l[:40]}")
        elif words[0] == "home":
            if len(words) != 2 or not (words[1] == "none" or words[1].isdigit() and int(words[1]) >= 1):
                errs.append(f"line {no}: home takes one channel number, or none: {l[:40]}")
        elif len(words) < 2:
            errs.append(f"line {no}: `{words[0]}` needs arguments: {l[:40]}")
        elif words[0] in ("zone", "preset", "ch") and not (words[1].isdigit() and int(words[1]) >= 1):
            errs.append(f"line {no}: `{words[0]}` starts with a number from 1: {l[:40]}")
        elif words[0] in ("zone", "preset", "ch") and len(words) < 3:
            errs.append(f"line {no}: `{words[0]} {words[1]}` needs something to set: {l[:40]}")
    if not n and not errs:
        errs.append(f"{path} holds no command lines")
    return errs


def judge(line, reply):
    """None when `reply` is a clear acceptance of `line`, else why it counts as refused (fail closed)."""
    out = (reply or "").strip()
    if not out:
        return "the radio sent no reply, which is not an acceptance"
    kind = line.split()[0]
    if REFUSAL.search(out):
        return f"the radio's reply reads as a refusal: {out}"
    ok = KIND_OK.get(kind)
    if ok is None or not ok.match(out.splitlines()[0].strip()) or len(out.splitlines()) != 1:
        return f"the radio's reply is not the terminal's acceptance of a `{kind}` line: {out[:80]}"
    return None


class Refused(Exception):
    """The radio refused (or did not clearly accept) line `no` of the file."""

    def __init__(self, no, line, why):
        self.no, self.line, self.why = no, line, why
        super().__init__(f"line {no} refused: {line}\n  -> {why}")


def send(radio, want, progress=lambda i, n: None):
    """Sends each line through `radio.cmd`, stopping at the first one not clearly accepted. Returns lines applied."""
    for i, l in enumerate(want, 1):
        try:
            out = radio.cmd(l)
        except Exception as e:  # noqa: BLE001 (RadioError status invalid is the terminal's refusal; others, a lost link)
            raise Refused(i, l, f"{type(e).__name__}: {e}") from e
        why = judge(l, out)
        if why:
            raise Refused(i, l, why)
        progress(i, len(want))
    return len(want)


def main(argv=None, radio_factory=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("port")
    ap.add_argument("file")
    ap.add_argument("--dry", action="store_true")
    a = ap.parse_args(argv)
    errs = check_lines(a.file)
    if errs:
        sys.exit("file refused (nothing was sent):\n  " + "\n  ".join(errs))
    want = list(lines(a.file))
    if a.port == "-" and a.dry:                      # offline: checks the file only, no port is opened
        print(f"dry: {len(want)} lines are well formed (grammar only; the radio was not asked, no radio contacted)")
        return
    if radio_factory is None:
        import ferrite_link as fl
        radio_factory = fl.Radio
    nums = {(m.group(1), int(m.group(2))) for l in want if (m := re.match(r"(ch|zone) (\d+) ", l))}
    r = radio_factory(a.port)
    print(f"radio: build {r.build}")
    have = [l for l in r.cmd("dump").splitlines() if re.match(r"(ch|zone) \d+ ", l)]
    extra = [l for l in have if (lambda m: (m.group(1), int(m.group(2))))(re.match(r"(ch|zone) (\d+) ", l)) not in nums]
    if extra:
        print(f"on the radio and not in the file ({len(extra)}), left as they are:")
        for l in extra:
            print("   ", l)
    if a.dry:
        print(f"dry: {len(want)} lines would be sent")
        return
    try:
        send(r, want, lambda i, n: print(f"\r{i}/{n}", end="", flush=True))
    except Refused as e:
        sys.exit(f"\n{e}")
    print(f"\nloaded {len(want)} lines")


if __name__ == "__main__":
    main()
