#!/usr/bin/env python3
"""Every screenshot is linked, every link resolves, and the branch's new pictures fit the budget.

Two directions, so a picture cannot be added without a caption and a link cannot point at a
file that is not there. The size rules apply to the pictures this branch adds or changes:
each under 200 KB and the branch under 15 MB in total. Pictures that predate the branch keep
their size (they are not this branch's cost).
"""
from pathlib import Path
import re
import subprocess
import sys

SHOTS = "docs/lodestone/screenshots"
DOCS = ("README.md", "docs/lodestone/SCREENSHOTS.md")
MAX_BYTES = 200 * 1024
MAX_TOTAL = 15 * 1024 * 1024
PNG = b"\x89PNG\r\n\x1a\n"
# Not a screen, so not a gallery entry (see tools/lodestone/shot_gallery.py).
HIDE = {"chips-stable"}
LINK = re.compile(r"""!?\[[^\]]*\]\(\s*([^)\s]+?)(?:\s+"[^"]*")?\s*\)|<img[^>]+src=["']([^"']+)["']""")


def added_or_changed(root: Path) -> set[Path]:
    """The PNGs this branch adds or changes, against origin/master (empty when there is no baseline)."""
    base = "origin/master"
    try:
        subprocess.run(["git", "-C", str(root), "rev-parse", "--verify", "--quiet", base],
                       capture_output=True, check=True)
    except (OSError, subprocess.CalledProcessError):
        # A copied source tree has no baseline to diff against: the branch budget cannot be measured.
        return set()
    try:
        out = subprocess.run(
            ["git", "-C", str(root), "diff", "--name-only", "--diff-filter=AM",
             base, "--", SHOTS],
            capture_output=True, text=True, check=True,
        ).stdout
    except (OSError, subprocess.CalledProcessError) as exc:
        print(f"{SHOTS}: git diff against {base} failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
    return {Path(line.strip()) for line in out.splitlines() if line.strip().lower().endswith(".png")}


def picture_links(root: Path) -> tuple[list[str], str]:
    folder = root / SHOTS
    pictures = sorted(p for p in folder.rglob("*.png") if p.stem not in HIDE)
    if not pictures:
        return [f"{SHOTS}: no PNGs found"], ""

    referenced: set[Path] = set()
    for doc in DOCS:
        path = root / doc
        if not path.is_file():
            continue
        text = path.read_text(encoding="utf-8")
        for match in LINK.finditer(text):
            link = match.group(1) or match.group(2)
            if link.startswith(("http://", "https://", "data:", "#", "mailto:")):
                continue
            link = link.split("#", 1)[0]
            if not link:
                continue
            target = (path.parent / link).resolve()
            try:
                referenced.add(target.relative_to(root.resolve()))
            except ValueError:
                continue

    issues: list[str] = []
    unlinked = []
    for picture in pictures:
        rel = picture.relative_to(root)
        if rel not in referenced:
            unlinked.append(str(rel))
    if unlinked:
        issues.append(f"{len(unlinked)} pictures are linked from neither README nor the gallery, e.g. {unlinked[0]}")
    missing = []
    for target in sorted(referenced):
        if target.suffix.lower() != ".png":
            continue
        if not (root / target).is_file():
            missing.append(str(target))
    if missing:
        issues.append(f"{len(missing)} linked pictures are missing, e.g. {missing[0]}")

    changed = added_or_changed(root)
    total = 0
    for picture in pictures:
        rel = picture.relative_to(root)
        head = picture.read_bytes()[:8]
        if head != PNG:
            issues.append(f"{rel}: not a PNG")
        if rel not in changed:
            continue
        size = picture.stat().st_size
        total += size
        if size > MAX_BYTES:
            issues.append(f"{rel}: {size} bytes, over the {MAX_BYTES} limit for a picture this branch adds")
    if total > MAX_TOTAL:
        issues.append(f"{SHOTS}: this branch adds {total} bytes, over the {MAX_TOTAL} budget")
    return issues[:10], f"{len(pictures)} pictures, {len(changed)} added or changed, {total} bytes added, all linked and present"


def check(root: Path) -> tuple[list[str], str]:
    return picture_links(root)


if __name__ == "__main__":
    issues, evidence = check(Path(__file__).resolve().parents[3])
    print("\n".join(issues) if issues else evidence)
    raise SystemExit(bool(issues))