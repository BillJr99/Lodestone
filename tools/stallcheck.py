#!/usr/bin/env python3
"""DEC-7.2 (ferrite#583): every wait in the Radio task's code stays inside the chip decoders' margin, or is named here.

Ported from upstream Ferrite `tools/stallcheck.py` (commit 6c6bf290, Alex Harvey), with this tree's list and a
stricter reading of it. The Radio task reads the BK4829's modem (SAME's FSK FIFO: 8 words, 245 ms; upstream's pager:
about 46 ms at 2400 baud) and its DTMF detector on its tick; a wait that holds the task longer loses words and
digits. The alert screen's beeps (560 ms, awaited whole) cut the next SAME header.

This looks at every wait in firmware/src/tasks/radio/ and its subfolders: `Timer::`, `Ticker::`, `with_timeout`,
`with_deadline`, `block_for`, `asm::delay`, `delay_ms`, `delay_us`, `delay_ns`. A function's waits pass by themselves
when each is a plain number, none is in a loop, and together they are at most BUDGET_MS. Any other function is in
ALLOWED with how many waits it has, the longest plain number among them and the reason; a change of either number
fails, so a wait added there is seen too. A new long wait stops the build (tools/mkbtf.sh) until someone has thought
about the decoders. `sound_wait` is the way to wait longer: it reads the decoders every few ms.

Not covered: a busy loop on the clock (`while now_ms() < t {}`); a wait in a macro's own body or in a helper outside
the folder (the drivers' own polls, `ferrite_radio`'s sequencer); how often a named function is called, or with what
length; waits in several functions that run one after the other. ALLOWED's reasons are for a person to check.

  python3 tools/stallcheck.py [TREE]   # "stallcheck: ok ..." or the waits to look at, exit 1 (TREE: another checkout)
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else pathlib.Path(__file__).resolve().parent.parent
DIR = ROOT / "firmware/src/tasks/radio"
BUDGET_MS = 40

# (file, function): (its waits, the longest plain number among them in ms, why the decoders can stand it or what is lost)
ALLOWED = {
    ("mod.rs", "task"): (2, 0, "the main loop's own wait for its next tick (or a command): the tick is what reads the decoders"),
    ("mod.rs", "si_probe"): (3, 10, "the SI4732's boot check, once, before the first tick; 5 ms polls, at most 500 ms"),
    ("mod.rs", "broadcast"): (1, 10, "the SI4732's tune, polled: tens of ms; a chip that does not answer holds "
                                     "the task 500 ms, and SAME words are lost then."),
    ("mod.rs", "si_start"): (3, 10, "the SI4732's power-up: a 10 ms reset pulse and 5 ms ready polls, tens of ms; "
                                  "the crystal's 500 ms is sound_wait's"),
    ("hf.rs", "part_read_wait"): (1, 1, "HF mode: no slot has a chip, so no decoder runs"),
    ("hf.rs", "si_ssb_for"): (4, 10, "HF mode: no slot has a chip, so no decoder runs"),
    ("hf.rs", "ssb_patch"): (1, 3, "HF mode: no slot has a chip, so no decoder runs (the UI's turn in the patch load)"),
    ("beep.rs", "sound_wait"): (1, 0, "a sound's wait: slices of same_rx::SOUND_READ_MS, the decoders' turn after each (DEC-7.2)"),
    ("beep.rs", "boot_sound"): (2, 0, "a known stall, once, at power-on, at most about 1.5 s: a header on the air just then is "
                                      "lost (BOOT-18)"),
    ("hw.rs", "wait_ms"): (1, 0, "the path sequencer's fixed steps; the longest, UNKEY_WAIT_MS (100), follows a transmission "
                                 "and is inside SAME's 245 ms"),
    ("hw.rs", "wait_us"): (1, 0, "the sequencers' microsecond waits: the 50 us pre-key gap and the unkey wait "
                                 "(UNKEY_WAIT_MS, 100), both keyed, after a transmission (the decoders don't receive while keyed)"),
    ("shadow.rs", "delay_us"): (1, 0, "the three-wire bus's own bit timing, microseconds"),
    ("tune.rs", "tune_chip"): (1, 0, "PWR-21's settle after waking a chip, a few ms (Settle::wake_ms)"),
    ("tx.rs", "tail_elim"): (1, 0, "keyed: the tail tone before the unkey (the decoders don't receive while keyed)"),
    ("tx.rs", "play_keyed"): (2, 0, "keyed: tones while transmitting (the decoders don't receive while keyed)"),
    ("tx.rs", "tx_warn"): (2, 0, "keyed: TX-30.6's warning beep, about 0.2 s (the decoders don't receive while keyed)"),
    ("tx.rs", "digi_unkey"): (1, 1, "just unkeyed: 1 ms polls for the modem's end, which stop at 20 ms"),
}

# Comments, text and character literals, blanked before the search (the line breaks stay, for the line numbers).
NOT_CODE = re.compile(r'//[^\n]*|/\*.*?\*/|b?r(#*)".*?"\1|"(?:\\.|[^"\\])*"|\'(?:\\[^\n]+?|[^\\\'\n])\'', re.S)
WAIT = re.compile(r"\bTimer\s*::\s*(after_millis|after_micros|after_secs|after|at)\s*\(|\bTicker\s*::\s*\w+\s*\(|\basm\s*::\s*delay\s*\("
                  r"|(?<!fn )\b(delay_ms|delay_us|delay_ns|block_for|with_timeout|with_deadline)\s*\(")
NUMBER = re.compile(r"\s*([0-9][0-9_]*)\s*,?\s*\)")
TO_MS = {"after_millis": 1, "delay_ms": 1, "after_micros": 1e-3, "delay_us": 1e-3, "delay_ns": 1e-6, "after_secs": 1000}
ALIAS = re.compile(r"\b(?:Timer|Ticker|block_for|with_timeout|with_deadline|delay_[mun]s)\s+as\s+\w+")
FN = re.compile(r"\bfn\s+(\w+)")
LOOP = re.compile(r"\b(?:loop|while|for)\b(?!\s*<)")


def blocks(code):
    """For each position where a block opens or closes, the blocks around what follows: (position, [kind, ...]), a kind
    being a function's name, the loop mark or None."""
    stack, depth, head = [], 0, 0
    for m in re.finditer(r"[{}()\[\];]", code):
        c, i = m.group(), m.start()
        if c in "([":
            depth += 1
        elif c in ")]":
            depth -= 1
        elif c == "{":
            text = code[head:i]
            fn = FN.search(text)
            loop = LOOP.search(text) and not re.search(r"\bimpl\b", text)
            stack.append((fn.group(1) if fn else LOOP if loop else None, depth))
            depth, head = 0, i + 1
            yield i, [k for k, _ in stack]
        elif c == "}" and stack:
            depth, head = stack.pop()[1], i + 1
            yield i, [k for k, _ in stack]
        elif c == ";" and depth == 0:
            head = i + 1


def waits_of(code):
    """[(position, function, in a loop, ms or None when it isn't a plain number)]"""
    out, opened, around = [], blocks(code), []
    nxt = next(opened, None)
    for m in WAIT.finditer(code):
        while nxt and nxt[0] < m.start():
            around, nxt = nxt[1], next(opened, None)
        at = max((i for i, k in enumerate(around) if isinstance(k, str)), default=-1)
        n = NUMBER.match(code, m.end())
        unit = TO_MS.get(m.group(1) or m.group(2))
        ms = int(n.group(1).replace("_", "")) * unit if n and unit else None
        out.append((m.start(), around[at] if at >= 0 else "(no function)", LOOP in around[at + 1:], ms))
    return out


def main():
    bad, seen, total = [], {}, 0
    for f in sorted(DIR.rglob("*.rs")):
        code = NOT_CODE.sub(lambda m: re.sub(r"[^\n]", " ", m.group()), f.read_text())
        name = f.relative_to(DIR).as_posix()
        for m in ALIAS.finditer(code):
            bad.append(f"  {f.relative_to(ROOT)}:{code.count(chr(10), 0, m.start()) + 1}: {m.group()}: a wait by another name isn't seen here")
        for at, fn, loop, ms in waits_of(code):
            seen.setdefault((name, fn), []).append((code.count("\n", 0, at) + 1, loop, ms))
            total += 1
    for (name, fn), waits in seen.items():
        count, longest = len(waits), max(ms or 0 for _, _, ms in waits)
        where = f"  {DIR.relative_to(ROOT)}/{name}:{waits[0][0]} in {fn}()"
        if (name, fn) in ALLOWED:
            if ALLOWED[name, fn][:2] != (count, longest):
                bad.append(f"{where}: {count} waits, the longest number {longest:g} ms; its entry says {ALLOWED[name, fn][0]} and {ALLOWED[name, fn][1]:g} ms")
            continue
        why = ["a length that isn't a plain number"] if any(ms is None for _, _, ms in waits) else []
        why += ["in a loop"] if any(loop for _, loop, _ in waits) else []
        if sum(ms or 0 for _, _, ms in waits) > BUDGET_MS:
            why.append(f"{sum(ms or 0 for _, _, ms in waits):g} ms")
        if why:
            bad.append(f"{where}: {', '.join(why)}")
    bad += [f"  {name} {fn}(): its entry names waits, and it has none" for name, fn in ALLOWED if (name, fn) not in seen]
    if bad:
        print(f"stallcheck: waits in the Radio task that can keep the chip decoders over {BUDGET_MS} ms (DEC-7.2):")
        print("\n".join(bad))
        print("Make it a short wait, go through sound_wait (the decoders' turn), or correct ALLOWED, with the reason.")
        return 1
    print(f"stallcheck: ok ({total} waits in the Radio task, {len(ALLOWED)} functions named with their waits and a reason, "
          f"each other function at most {BUDGET_MS} ms)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
