#!/usr/bin/env python3
"""THIRD-PARTY-LICENSES.md: the notices for what other people wrote included in the firmware image or Companion.

    python3 tools/thirdparty.py           # writes THIRD-PARTY-LICENSES.md at the repo root
    python3 tools/thirdparty.py --check   # exit 1 if the file is stale (CI, before a release)

What counts: the crates the firmware links for its target (cargo metadata, thumbv7em-none-eabihf, normal
dependencies of `ferrite`), less proc-macro crates and what only they pull in (they run at build time and leave
nothing in the image), less our own workspace crates; the Rust standard library's core and compiler_builtins; and the fonts drawn into the image (fonts/OFL-*.txt).
Crates offered under several licences are taken under MIT where it is one of them. Each crate's own licence
file is quoted (its copyright line matters); a crate that ships none gets the standard text with its authors.
Standard library only.
"""
import json, os, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "THIRD-PARTY-LICENSES.md")
TARGET = "thumbv7em-none-eabihf"
FONTS = [  # (name, use, licence file): fonts rasterised into the image (tools/fontgen.py, tools/mkassets.py)
    ("JetBrains Mono", "the interface text; Ferrite Mono Tight, the digits, is derived from it", "fonts/OFL-JetBrainsMono.txt"),
]
MIT_TEXT = """Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""

# Crates no longer linked into the firmware image, but the Companion still derives from them,
# so their notices stay (README, RAD-950).  name, version, licence, taken under, notice text.
HAND_KEPT = [
    ("urad950", "0.1.13", "MIT", "MIT",
     "MIT License\n\nCopyright (c) 2026 RAD950-Mode Contributors\n\nPermission is hereby granted, free of charge, to any person obtaining a copy\nof this software and associated documentation files (the \"Software\"), to deal\nin the Software without restriction, including without limitation the rights\nto use, copy, modify, merge, publish, distribute, sublicense, and/or sell\ncopies of the Software, and to permit persons to whom the Software is\nfurnished to do so, subject to the following conditions:\n\nThe above copyright notice and this permission notice shall be included in all\ncopies or substantial portions of the Software.\n\nTHE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR\nIMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,\nFITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE\nAUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER\nLIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,\nOUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE\nSOFTWARE."),
]


def crates():
    m = json.loads(subprocess.run(
        ["cargo", "metadata", "--format-version", "1", "--filter-platform", TARGET,
         "--manifest-path", os.path.join(ROOT, "firmware/Cargo.toml")],
        check=True, capture_output=True, text=True).stdout)
    pk = {p["id"]: p for p in m["packages"]}
    nodes = {n["id"]: n for n in m["resolve"]["nodes"]}
    root = next(p["id"] for p in m["packages"] if p["name"] == "ferrite" and p["source"] is None)
    seen, stack = set(), [root]
    while stack:
        i = stack.pop()
        if i in seen:
            continue
        if any("proc-macro" in t["kind"] for t in pk[i]["targets"]):
            continue  # build time only: nothing of it is linked
        seen.add(i)
        for d in nodes[i]["deps"]:
            if any(k["kind"] is None for k in d["dep_kinds"]):
                stack.append(d["pkg"])
    return sorted(
        (pk[i] for i in seen
         if pk[i]["source"] is not None or pk[i]["license"] != "PolyForm-Noncommercial-1.0.0"),
        key=lambda p: (p["name"], p["version"]),
    )


def chosen(expr):
    """The licence we take a crate under: MIT where offered, else the expression as given."""
    words = expr.replace("/", " OR ").replace("(", " ").replace(")", " ").split()
    if "MIT" in words and " AND " not in expr:
        return "MIT"
    return expr


def licence_text(p, lic):
    d = os.path.dirname(p["manifest_path"])
    names = sorted(os.listdir(d))
    pick = [n for n in names if n.upper().startswith(("LICENSE-MIT", "LICENCE-MIT"))] if lic == "MIT" else []
    # The Apache file is only passed over when the crate is taken under MIT (the MIT file or the
    # standard MIT text is used then); a crate taken under Apache must quote its own Apache file.
    pick = pick or [n for n in names if n.upper().startswith(("LICENSE", "LICENCE", "COPYING", "UNLICENSE"))
                    and (lic != "MIT" or "APACHE" not in n.upper())]
    if pick:
        return "\n\n".join(open(os.path.join(d, n), encoding="utf-8", errors="replace").read().strip() for n in pick)
    if lic == "MIT":
        return "MIT License\n\nCopyright (c) " + ", ".join(p["authors"] or ["the " + p["name"] + " authors"]) + "\n\n" + MIT_TEXT
    raise SystemExit(f"{p['name']} {p['version']}: no licence file and not MIT ({lic}): add it by hand")


# The Companion app's own-code section, emitted near the top of the generated file.
COMPANION_APP_SECTION = """## Lodestone Companion app

The Companion app's own Kotlin, XML, Gradle and script files are MIT, Copyright (c) 2026 William
Mongan ([companion/LICENSE.md](companion/LICENSE.md)). These parts of it are not MIT:

- PolyForm Noncommercial License 1.0.0, ported from Ferrite: `acars/AcarsDecoder.kt`,
  `pocsag/PocsagDecoder.kt`, `protocol/SatPointing.kt`, `sat/Look.kt`, `sat/Sgp4.kt`,
  `sat/SatWire.kt`, `protocol/VtScreen.kt`, `session/Ax25Session.kt`,
  `protocol/SettingsRecords.kt`, `protocol/SettingsKeep.kt`, `transport/MockRadio.kt`,
  `sonde/RadiosondeDecoder.kt`, `protocol/SettingsWizard.kt`, `session/RadioSession.kt`,
  `ui/SatPointingView.kt` (all under `companion/app/src/main/java/dev/lodestone/companion/`),
  and `companion/app/src/test/java/dev/lodestone/companion/protocol/SettingsWizardLinkTest.kt`.
  Ferrite's Required Notice stays in LICENSE.md at the repository root.
- urad950 v0.1.13 (MIT): `rad950/Rad950Decoder.kt`, `Rad950Dsp.kt`, `Rad950Frame.kt`,
  `Rad950Ldpc.kt` (same directory); the files also name Copyright (c) 2018 Kārlis Goba.
- ft8_lib pin `9fec6ca` (MIT, Copyright (c) 2018 Kārlis Goba) and, for `Fft.kt`, kissfft
  (BSD-3-Clause, Copyright (c) 2003-2010 Mark Borgerding): the ten `ft8/` port files and
  `ft8/LdpcGeneratorFixture.kt` (test).
- Bundled data: Natural Earth basemap (public domain), OurAirports extract (public domain),
  CelesTrak and SatNOGS DB test fixtures (SatNOGS DB is CC BY-SA 4.0), ft8_lib sample audio
  (MIT). See the SOURCE files beside each asset and the tables below.
"""

# Ported-code notices that are not crate licences, emitted between the fonts and the licence texts.
PORTED_CODE_SECTION = """## Ported code

- Ferrite `digimodes/uft8/src/js8_psk.rs`, commit `6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`, by Alex Harvey: the 15-tap Hilbert FIR taps, the CESSB+ LPF and compressor, the `atan2` and `sqrt` approximations, and the Polar EER modulator (`digimodes/ussb/src/dsp.rs`). PolyForm Noncommercial License 1.0.0, the same licence as Ferrite itself; the Required Notice is kept in LICENSE.md and UPSTREAM.md.
"""


def render():
    out = ["# Third-party licences", "",
           "Ferrite's firmware image includes the work of others, listed here with their licences. Ferrite itself is",
           "under the PolyForm Noncommercial licence (LICENSE.md). Generated by `tools/thirdparty.py`; don't edit.", ""]
    out += COMPANION_APP_SECTION.splitlines()
    out += ["", "## Rust crates", "", "| Crate | Version | Licence | Taken under |", "|---|---|---|---|"]
    cs = [(p["name"], p["version"], p["license"], chosen(p["license"]),
           licence_text(p, chosen(p["license"]))) for p in crates()]
    cs += HAND_KEPT
    cs.sort(key=lambda e: (e[0], e[1]))
    for name, version, lic, taken, _ in cs:
        out.append(f"| {name} | {version} | {lic} | {taken} |")
    out.append("| Rust standard library (core, compiler_builtins) | the toolchain's | MIT OR Apache-2.0 | MIT |")
    out += ["", "## Fonts", ""]
    for name, use, _ in FONTS:
        out.append(f"- {name} (SIL Open Font License 1.1): {use}.")
    out += [""] + PORTED_CODE_SECTION.splitlines()
    out += ["", "## Licence texts", ""]
    for name, version, _, _, text in cs:
        out += [f"### {name} {version}", "", "```", text, "```", ""]
    out += ["### Rust standard library (core, compiler_builtins)", "", "```",
            "MIT License\n\nCopyright (c) The Rust Project Developers\n\n" + MIT_TEXT, "```", ""]
    for name, _, f in FONTS:
        out += [f"### {name}", "", "```", open(os.path.join(ROOT, f), encoding="utf-8").read().strip(), "```", ""]
    companion = os.path.join(ROOT, "docs/lodestone/ft8/COMPANION-LICENSES.md")
    with open(companion, encoding="utf-8") as notices:
        out += ["", notices.read().rstrip(), ""]
    return "\n".join(out)


if __name__ == "__main__":
    text = render()
    if "--check" in sys.argv:
        old = open(OUT, encoding="utf-8").read() if os.path.exists(OUT) else ""
        if old != text:
            sys.exit("THIRD-PARTY-LICENSES.md is stale: run python3 tools/thirdparty.py")
        print("THIRD-PARTY-LICENSES.md: current")
    else:
        open(OUT, "w", encoding="utf-8").write(text)
        print(f"wrote {OUT}")
