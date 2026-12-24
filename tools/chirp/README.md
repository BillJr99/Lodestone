# Lodestone memory-file drivers

`lodestone_rt950.py` is a file-only CHIRP driver for a Lodestone RT-950 memory
file: the `ch`, `zone`, `set`, `preset` and `home` lines that `dump` writes and
`tools/loadch.py` uploads. Opening a file and saving it without an edit writes
the same bytes. Editing one channel replaces only that `ch` line; every comment,
blank line, `set`, `preset`, `home` line and unknown `ch` field survives.

## Loading it in CHIRP

CHIRP loads drivers from its `drivers` package, so for a checkout use `chirpc`
with the local tree, or copy the module into a CHIRP development install:

```
$ python -m chirp.chirpc --help          # command line interface
```

The pinned test suite (below) opens a file through `directory.get_radio_by_image`
against CHIRP commit `d8e3d7d6e83b22c2d65c4712ac49f4bc0b1ad094`.

## Fields and limits

- Name, receive frequency, simplex/offset/split transmit, receive-only, CTCSS
  and DCS in both directions, FM/NFM/AM and the other modes the file has,
  power, scan skip/priority and zone (bank).
- The converter's US amateur rules are reused: receive and transmit must lie in
  the same band, HF channels below 64 MHz stay simplex, a transmit outside
  64-1000 MHz is refused, and CW-only sub-bands stay closed to FM.
- Unknown fields on a line (step, squelch, busy lockout, reverse, APRS, hidden,
  imported, position, and any future field) are kept byte for byte when another
  field is edited. A new channel uses the radio's defaults.

## Limits

This slice has no cable: `sync_in` and `sync_out` raise "not supported yet".
WaveX 1.7 records, receive lists and talk-group names are not part of a memory
file. A file that is not a Lodestone dump (or has a newer dump version, or ends
without `end`) is refused with a clear message.

## Tests

`tests/test_lodestone_rt950.py` runs under the pinned CHIRP in a container:

```
docker run --rm -v "$PWD":/w:ro -w /w python:3.12 bash -c \
  'pip install -q git+https://github.com/kk7ds/chirp@d8e3d7d6e83b22c2d65c4712ac49f4bc0b1ad094 && \
   python -m unittest discover -s tools/chirp/tests'
```

No radio, port or network access at run time beyond installing CHIRP.

## Licence note

The module is MIT, like the rest of this repository's tools. It imports CHIRP
(GPL-3.0-or-later) at run time as a separate tool; no CHIRP, Ferrite or RADTEL
code is copied. The format facts come from this repository's `src/chans.h`,
`crates/ferrite-app/src/chan.rs`, `term/cmd.rs` and `loadch.py`.
