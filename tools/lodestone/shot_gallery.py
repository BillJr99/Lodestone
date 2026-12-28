#!/usr/bin/env python3
"""Generate docs/lodestone/SCREENSHOTS.md from the pictures on disk.

One section per folder, a three-column table of thumbnails with a caption under each, so the
manual has a single gallery and the README can keep only its first row and one picture per
feature. Captions come from the file names; the alt text is the caption.
"""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
SHOTS = ROOT / "docs/lodestone/screenshots"
OUT = ROOT / "docs/lodestone/SCREENSHOTS.md"

SECTIONS = [
    ("sim", "Simulator screens, current master"),
    ("companion", "Lodestone Companion, phone, light and dark"),
    ("m1", "Milestone M1, slot roles and the power dial"),
    ("m1b", "Milestone M1b, receive tabs and favourites"),
    ("m2", "Milestone M2, B Tracking and the spectrum"),
    ("theme-extras", "Theme extras"),
    ("baseline", "Unchanged Ferrite base, for comparison"),
]

ACRONYMS = {"aprs": "APRS", "gps": "GPS", "hf": "HF", "sstv": "SSTV", "cw": "CW", "rtty": "RTTY",
            "wefax": "WEFAX", "fm": "FM", "am": "AM", "usb": "USB", "lsb": "LSB", "vfo": "VFO",
            "kiss": "KISS", "tx": "TX", "rx": "RX", "bcr": "BCR", "ui": "UI", "m1": "M1", "m2": "M2"}
# Files that are not a screen and so are not gallery entries: chips-stable is a strip of four chip
# states (sim/src/main.rs, HOME-4), not one screen.
HIDE = {"chips-stable"}
# Filenames whose words are not a plain caption.
NAMES = {
    "000-home": "Home, the first screen",
    "home": "Home, receiving",
    "radio": "The radio, front panel and screen",
    "boot": "Boot screen",
    "boot-failed": "Boot screen, a failed check",
    "boot-owner": "Boot screen with an owner card",
    "aprsmode-card": "APRS card",
    "aprskiss-card": "APRS card in KISS mode",
    "aprskiss-card-big": "APRS card in KISS mode, large",
    "qpage-aprs": "Quick settings, APRS",
    "link-status": "Link status",
    "setup-1-welcome": "Setup wizard, welcome",
    "setup-2-callsign": "Setup wizard, callsign",
    "setup-3-region": "Setup wizard, region",
    "setup-8-summary": "Setup wizard, summary",
    "group-5": "Settings group 5, APRS",
    "group-9": "Settings group 9, system",
    "menu-top": "The full menu, MENU 0",
    "menu-quick": "Quick settings",
    "shortcut-map": "The shortcut map",
    "sat-pass-before": "A satellite pass about to rise",
    "sat-passes": "The satellite pass list",
    "gps-satellites": "GPS sky view",
    "hf-loading": "HF mode loading the patch",
    "modulation-hf-20mhz-exp": "HF modulation, 20 MHz experiment",
    "theme-extras-home-custom-cyan": "Custom cyan theme",
    "theme-extras-home-custom-yellow": "Custom yellow theme",
    "theme-extras-home-green-lcd": "Green LCD theme",
    "m2-hits-dark": "B Tracking hits, dark",
    "m2-spectrum-dark": "B Spectrum and waterfall, dark",
    "m2-candidate-dark": "Repeater preview, dark",
    "m2-scratch-dark": "Scratch memories, dark",
    "m2-tone-green-lcd": "Tone capture, Green LCD",
}


def caption(stem: str) -> str:
    if stem in NAMES:
        return NAMES[stem]
    words = []
    for word in stem.replace("_", " ").split("-"):
        words.append(ACRONYMS.get(word, word.capitalize()))
    text = " ".join(words)
    return text[0].upper() + text[1:] if text else stem


def main() -> int:
    total = 0
    parts = [
        "# Lodestone screenshots",
        "",
        "Every picture here is drawn by the repository's own simulator or by the Companion's",
        "screenshot test: none is a photograph, and none is edited by hand. The data is synthetic;",
        "callsigns and coordinates are invented. To redraw them, run",
        "`tools/lodestone/screenshots.sh` and review the result.",
        "",
    ]
    for folder, title in SECTIONS:
        directory = SHOTS / folder
        if not directory.is_dir():
            continue
        pictures = sorted(p for p in directory.glob("*.png") if p.stem not in HIDE)
        if not pictures:
            continue
        total += len(pictures)
        parts.append(f"## {title}")
        parts.append("")
        parts.append(f"`docs/lodestone/screenshots/{folder}/`, {len(pictures)} pictures.")
        parts.append("")
        # One table per section: the separator comes once, right under the first row. Later
        # picture and caption rows join the same table, and every row is padded to three cells.
        for start in range(0, len(pictures), 3):
            row = pictures[start:start + 3]
            cells = []
            for picture in row:
                rel = picture.relative_to(SHOTS.parent).as_posix()
                cap = caption(picture.stem)
                cells.append(f"![{cap}]({rel})")
            cells += [""] * (3 - len(cells))
            parts.append("| " + " | ".join(cells) + " |")
            if start == 0:
                parts.append("| " + " | ".join("---" for _ in range(3)) + " |")
            caps = [f"*{caption(p.stem)}*" for p in row] + [""] * (3 - len(row))
            parts.append("| " + " | ".join(caps) + " |")
        parts.append("")
    parts.append(f"{total} pictures in total.")
    parts.append("")
    OUT.write_text("\n".join(parts), encoding="utf-8")
    print(f"wrote {OUT} ({total} pictures)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
