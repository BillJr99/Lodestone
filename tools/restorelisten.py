#!/usr/bin/env python3
"""Asks the restore to stock for checksums while the radio sends receive audio, and counts the answers that are lost
or wrong. A bench build only (`tx-bench`): no other build sends audio all the time.

    python3 tools/restorelisten.py PORT

It keys nothing, and erases and writes nothing: of the restore's requests it sends only START and CRC, which read.
The radio stops for the restore ("Back to stock"); switch it off and on afterwards. The steps are in
docs/lodestone/BENCH-TESTS.md, "Restore answers while the PC listens"."""
import os
import struct
import sys
import time

import ferrite_link as fl

STOCK_RESTORE, START, CRC = 0x60, b"\x00", b"\x03"
RAW_12K = b"\x02"  # sent whatever the squelch
ASKS = 20_000
MAX_SILENT = 10  # requests in a row without an answer (2 s each) before the run stops
MIN_AUDIO = 1000  # fewer audio frames than this in between prove nothing


def run(link, asks=ASKS):
    """(good answers, lost or wrong ones, audio frames heard in between). Exits with FAIL if the radio falls silent."""
    link.hello()
    if getattr(link.p, "ser", None):  # the raw stream needs 230400; the simulator's TCP has no rate
        link.ok(fl.BAUD, struct.pack("<I", 230_400))
        time.sleep(0.05)
        link.p.baud(230_400)
        link.hello()
    link.ok(fl.AUDIO, RAW_12K)
    try:
        link.ok(STOCK_RESTORE, START)
    except TimeoutError:
        sys.exit("FAIL: no answer to the restore's START")
    link.raw.clear()
    good = bad = heard = silent = 0
    first = None
    for _ in range(asks):
        try:
            status, rest = link.ask(STOCK_RESTORE, CRC + struct.pack("<II", 0, 16))
            if first is None and status == 0:
                first = rest
            ok, silent = status == 0 and rest == first, 0
        except TimeoutError:
            ok, silent = False, silent + 1
        good, bad = good + ok, bad + (not ok)
        heard += len(link.raw)
        link.raw.clear()
        if silent == MAX_SILENT:
            sys.exit(f"FAIL: no answer to {MAX_SILENT} requests in a row, after {good} good answers; the radio has stopped answering")
    return good, bad, heard


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    os.environ["FERRITE_LZ"] = "0"  # the restore reads plain frames only
    good, bad, heard = run(fl.Link(fl.Port(sys.argv[1])))
    print(f"{good} good answers, {bad} lost or wrong, {heard} audio frames in between")
    if bad:
        sys.exit("FAIL")
    if heard <= MIN_AUDIO:
        sys.exit("NO RESULT: too little audio came in between; is this a tx-bench build?")
    print("PASS")


if __name__ == "__main__":
    main()
