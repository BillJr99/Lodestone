#!/usr/bin/env bash
# Pack everything an owner needs to back up the radio and flash a release from ONE archive, with no checkout:
#   dist/lodestone-<version>/lodestone-install-tools-<version>.tar.gz
#
# usage: tools/lodestone/package-install-tools.sh VERSION OUTDIR
#
# The archive unpacks to lodestone-install-tools-<version>/ with the same tools/ layout as the repository, because the
# install script finds Ferrite's flash tools relative to itself:
#   tools/lodestone/lodestone-install.py   the guided install (backup, stock SSB patch, install, with --local FOLDER)
#   tools/lodestone/backup.py, flash-with-stock-patch.sh, and any stock-patch helper that exists at build time
#   tools/flash.py btf.py ffw.py ssbpatch.py and every Python file in tools/ they import (found by reading imports)
#   tools/requirements.txt, LICENSE.md (with its Required Notice), TRADEMARKS.md, THIRD-PARTY-LICENSES.md, BACKUP.md
#   INSTALL.md   how to run it from the unpacked archive against this release's files
# Anything wanted but missing is listed in the build output and in MISSING.txt inside the archive, never silently skipped.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=${1:?usage: package-install-tools.sh VERSION OUTDIR}
out=${2:?usage: package-install-tools.sh VERSION OUTDIR}
mkdir -p "$out"; out=$(cd "$out" && pwd)
name="lodestone-install-tools-$version"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
root="$stage/$name"
mkdir -p "$root/tools/lodestone"
{ git rev-parse HEAD 2>/dev/null || echo "${SOURCE_COMMIT:?no .git here: set SOURCE_COMMIT to the source commit}"; } >"$root/READER-SOURCE-COMMIT.txt"
missing=()

want() {   # want PATH: copy it (keeping its path) or note it missing
    if [ -e "$1" ]; then mkdir -p "$root/$(dirname "$1")"; cp -p "$1" "$root/$1"; else missing+=("$1"); fi
}

for f in tools/lodestone/lodestone-install.py tools/lodestone/walkthrough.py tools/lodestone/restorable_backup.py tools/lodestone/backup.py tools/lodestone/memexport.py tools/loadch.py tools/lodestone/flash-with-stock-patch.sh \
         tools/flash.py tools/btf.py tools/ffw.py tools/ssbpatch.py tools/requirements.txt tools/lodestone/checks/limits.toml minisign.pub \
         LICENSE.md TRADEMARKS.md THIRD-PARTY-LICENSES.md; do want "$f"; done
# A stock-to-btf helper or other stock-patch helper, whatever the other lane named it.
for f in tools/lodestone/*stock*; do [ -e "$f" ] && want "$f"; done
[ -e docs/lodestone/BACKUP.md ] && want docs/lodestone/BACKUP.md
if ! ls tools/lodestone/*stock* >/dev/null 2>&1; then missing+=("tools/lodestone/*stock* (a stock-to-btf helper)"); fi

# Local Python modules the copied tools import (tools/NAME.py), found by reading them, repeated until nothing new.
python3 - "$root" <<'PY'
import os, re, sys
root = sys.argv[1]
have = set()
changed = True
pat = re.compile(r'^\s*(?:from\s+([A-Za-z_][A-Za-z0-9_]*)\s+import|import\s+([A-Za-z_][A-Za-z0-9_,\s]*))', re.M)
while changed:
    changed = False
    for d, _, files in os.walk(os.path.join(root, "tools")):
        for f in files:
            if not f.endswith(".py"):
                continue
            src = open(os.path.join(d, f), encoding="utf-8", errors="replace").read()
            for m in pat.finditer(src):
                mods = [m.group(1)] if m.group(1) else [x.strip().split(" ")[0] for x in m.group(2).split(",")]
                for mod in mods:
                    cand = os.path.join("tools", mod + ".py")
                    if mod and os.path.exists(cand) and not os.path.exists(os.path.join(root, cand)):
                        os.makedirs(os.path.dirname(os.path.join(root, cand)), exist_ok=True)
                        open(os.path.join(root, cand), "wb").write(open(cand, "rb").read())
                        os.chmod(os.path.join(root, cand), os.stat(cand).st_mode)
                        changed = True
PY

cat > "$root/INSTALL.md" <<INSTALL
# Lodestone $version: install tools

This archive holds the host tools to back up your radio and flash this release. It sits
next to the release's files: the firmware images (\`lodestone-$version-rx.btf/.ffw\`, \`-tx\`), the phone app
(\`LodestoneCompanion-$version.apk\`) and \`SHA256SUMS\`.

Lodestone is an unofficial build based on Ferrite for the Radtel RT-950 Pro. It is not supported by the Ferrite project.
Flashing replaces your radio's firmware: only do it on your own radio, and only after a backup.

## What you need
- The original official RT-950 Pro stock BTF matching the radio, and a backup reader built from this checkout
  (see docs/lodestone/BACKUP.md). An existing verified recovery folder is enough for a Lodestone update.
- Python 3.11 or later (\`python3 --version\`) and the programming cable. Then, once: \`python3 -m pip install -r tools/requirements.txt\`.
- The release files in one folder (download them from the release page, or unpack them there), checked against SHA256SUMS:
  \`sha256sum -c SHA256SUMS\` run inside that folder.

## Run it
    tar xzf lodestone-install-tools-$version.tar.gz
    cd lodestone-install-tools-$version
    python3 tools/lodestone/lodestone-install.py --local /path/to/the/release/folder --stock-btf /path/to/STOCK.BTF --reader /path/to/ferrite-reader.btf

\`--local\` takes the folder that holds the release files, so the images are used directly, with no download. The script
asks before every step (every question defaults to No): it backs up the radio first and stops without a verified backup,
finds the SSB patch in your stock firmware, checks the image against SHA256SUMS, shows the exact flash command, runs a
dry run, and flashes only when you type FLASH. \`python3 tools/lodestone/lodestone-install.py --help\` shows the options.
It also reports the phone app's file; copy \`LodestoneCompanion-$version.apk\` to your phone and open it
(see the README's deployment manual for the phone side).

## Licences
\`LICENSE.md\` (with its Required Notice), \`TRADEMARKS.md\` and \`THIRD-PARTY-LICENSES.md\` apply to everything here.
INSTALL
if [ ${#missing[@]} -gt 0 ]; then
    { echo "Not found when this archive was built:"; printf '  %s\n' "${missing[@]}"; } > "$root/MISSING.txt"
    echo "package-install-tools: NOT FOUND at build time:" >&2; printf '  %s\n' "${missing[@]}" >&2
fi
# A repeatable archive: sorted names, one fixed timestamp, no owner.
tar --sort=name --mtime='2026-01-01 00:00:00' --owner=0 --group=0 --numeric-owner -C "$stage" -czf "$out/$name.tar.gz" "$name"
echo "== $out/$name.tar.gz ($(wc -c < "$out/$name.tar.gz") bytes, $(tar tzf "$out/$name.tar.gz" | wc -l) entries)"
