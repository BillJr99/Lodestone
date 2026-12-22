#!/usr/bin/env python3
"""Check the Companion keypad's ordinary key names against the firmware."""
from pathlib import Path
import re


APP_TABLE = "companion/app/src/main/java/dev/lodestone/companion/ui/Keypad.kt"
ORDINARY = set(range(22))


def verify(mapping: str, labels: str, keypad: str) -> list[str]:
    key_map = mapping.split("pub const MAP:", 1)[-1].split("\n};", 1)[0]
    assignments = {
        int(code): re.fullmatch(r"Some\(Key::(.+)\)", value.strip())
        for code, value in re.findall(r"(?m)^\s*m\[(\d+)\]\s*=\s*([^;]+);", key_map)
    }
    if missing := sorted(code for code in ORDINARY if not assignments.get(code)):
        return [f"keys::MAP lacks Some for ordinary codes {missing}"]

    names = labels.split("pub fn key_name(", 1)[-1].split("\n}", 1)[0]
    named = dict(re.findall(r'Some\(Key::([^)]+(?:\([^)]+\))?)\)\s*=>\s*"([^"]*)"', names))
    digits = re.search(r"const DIGITS:[^=]+=\s*\[([^\]]*)\]", names)
    digit_names = re.findall(r'"([^"]*)"', digits[1]) if digits else []
    if len(digit_names) != 10 or "Some(Key::Digit(d)) => DIGITS[d as usize % 10]" not in names:
        return ["key_name digit cases could not be checked"]

    table = re.search(r"val names: Map<Int, String>\s*\=\s*mapOf\((.*?)\)", keypad, re.S)
    row = re.compile(r'(0[xX][0-9a-fA-F]+|\d+)\s+to\s+"([^"]+)"')
    if not table:
        return ["Keypad.names map not found"]
    entries = [part.strip() for part in table[1].split(",") if part.strip()]
    parsed = [row.fullmatch(part) for part in entries]
    if any(match is None for match in parsed):
        return ["Keypad.names entries must be literal code and name pairs"]
    app = {int(match[1], 16 if match[1].lower().startswith("0x") else 10): match[2] for match in parsed}
    if set(app) != ORDINARY or len(entries) != len(ORDINARY):
        return ["Keypad.names must list exactly the unique ordinary codes 0 through 21"]

    layout = re.search(r"(?ms)^ *val rows\s*=\s*listOf\((.*?)^ *\)", keypad)
    if not layout:
        return ["Keypad rows not found"]
    row_literal = r"listOf\(\s*(\d+(?:\s*,\s*\d+)*)\s*\)"
    if re.sub(row_literal, "", layout[1]).strip(" ,\t\n"):
        return ["Keypad rows must contain literal key codes"]
    displayed = [int(code.strip()) for row_codes in re.findall(row_literal, layout[1]) for code in row_codes.split(",")]
    if set(displayed) != set(app) or len(displayed) != len(app):
        return ["Keypad rows must display each ordinary named key exactly once"]

    for code in sorted(ORDINARY):
        key = assignments[code][1]
        if digit := re.fullmatch(r"Digit\((\d)\)", key):
            expected = digit_names[int(digit[1])]
        elif key.startswith("Side("):
            expected = named.get("Side(1)" if key == "Side(1)" else "Side(_)")
        else:
            expected = named.get(key)
        if expected != app[code]:
            return [f"Keypad.names disagrees with key_name for ordinary code {code}"]
    return []


def check(root: Path) -> tuple[list[str], str]:
    sources = [
        root / "crates/ferrite-core/src/keys.rs",
        root / "crates/ferrite-app/src/uistate.rs",
        root / APP_TABLE,
    ]
    return verify(*(p.read_text(encoding="utf-8") for p in sources)), "22 ordinary names match firmware"


if __name__ == "__main__":
    issues, evidence = check(Path(__file__).resolve().parents[3])
    print("\n".join(issues) if issues else evidence)
    raise SystemExit(bool(issues))
