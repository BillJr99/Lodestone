#!/usr/bin/env bash
# Flash a Lodestone image with your backup and the SI4732 SSB patch from your own stock firmware.
#
#   tools/lodestone/flash-with-stock-patch.sh IMAGE BACKUP_DIR STOCK [--port PORT] [--yes]
#
#   IMAGE       the Lodestone image: lodestone-X.Y.Z-rx.ffw or -tx.ffw (or a .btf)
#   BACKUP_DIR  the folder tools/lodestone/backup.py wrote (flash.bin, marker.bin, icons.bin, manifest.json)
#   STOCK       your stock firmware: Radtel's original .BTF saved in the verified backup
#   --port P    the programming cable (a device, auto, or a radio's name); default auto
#   --yes       really flash, after the dry run passes. Without it nothing is sent to the radio.
#
# What it does:
#   1. checks the backup folder has flash.bin, marker.bin and icons.bin (and their SHA-256 match manifest.json);
#   2. runs tools/ssbpatch.py on STOCK: the patch's size, record count and SHA-256, and whether it is the known
#      patch (stock V0.18-V0.29); nothing is written, and the patch never leaves your machine;
#   3. prints the exact tools/flash.py command, with --backup, --ssb-from and --dev-unsigned;
#   4. runs it with --dry-run (checks only, no radio), always;
#   5. with --yes only, runs it for real.
# The stock firmware is never copied into this repository, and neither is the backup.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
py=python3
[ -x "$repo/.venv/bin/python" ] && py="$repo/.venv/bin/python"

usage() { sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }
die() { echo "flash-with-stock-patch: $*" >&2; exit 1; }

port=auto yes=0 args=()
while [ $# -gt 0 ]; do
    case "$1" in
        --yes) yes=1 ;;
        --port) [ $# -ge 2 ] || usage; port=$2; shift ;;
        --port=*) port=${1#--port=} ;;
        -h|--help) usage ;;
        -*) die "unknown option $1" ;;
        *) args+=("$1") ;;
    esac
    shift
done
[ ${#args[@]} -eq 3 ] || usage
image=${args[0]} dir=${args[1]} stock=${args[2]}

[ -f "$image" ] || die "no image at $image"
[ -d "$dir" ] || die "no backup folder at $dir (make one with tools/lodestone/backup.py)"
[ -f "$stock" ] || die "no stock firmware at $stock (Radtel's .BTF for the RT-950 Pro)"
for f in flash.bin marker.bin icons.bin; do
    [ -f "$dir/$f" ] || die "the backup folder has no $f: not a complete backup from tools/lodestone/backup.py"
done
case "$(cd "$dir" && pwd)/" in "$repo"/*) die "the backup folder is inside this repository: keep backups outside it" ;; esac

echo "== 1. the backup: $dir"
if [ -f "$dir/manifest.json" ]; then
    "$py" - "$dir" <<'EOF' || exit 1
import hashlib, json, os, sys
d = sys.argv[1]
m = json.load(open(os.path.join(d, "manifest.json")))
bad = 0
for name in ("flash.bin", "marker.bin", "icons.bin"):
    want = m.get("files", {}).get(name, {}).get("sha256")
    got = hashlib.sha256(open(os.path.join(d, name), "rb").read()).hexdigest()
    ok = want == got
    bad += not ok
    print(f"   {name:11s} sha256 {got[:16]}...  {'matches the manifest' if ok else 'DOES NOT MATCH the manifest'}")
for w in m.get("warnings", []):
    print(f"   warning: {w}")
sys.exit(1 if bad else 0)
EOF
else
    die "no manifest.json: create a verified backup with tools/lodestone/backup.py"
fi

cmp -s "$stock" "$dir/stock-original.BTF" || die "the stock BTF differs from the verified backup"
echo "== 2. the SSB patch in $stock"
known=$(cd "$repo/tools" && "$py" -c 'import ssbpatch; print(ssbpatch.KNOWN_SHA256)')
found=$("$py" "$repo/tools/ssbpatch.py" "$stock" /dev/null) || die "no SSB patch found in $stock: is it the RT-950 Pro stock firmware?"
records=$(printf '%s\n' "$found" | sed -n 's/.*, \([0-9]*\) records in.*/\1/p')
sha=$(printf '%s\n' "$found" | sed -n 's/.*sha256 \([0-9a-f]*\).*/\1/p')
size=$(printf '%s\n' "$found" | sed -n 's/^[^:]*: \([0-9]*\) bytes.*/\1/p')
echo "   $size bytes, $records records, sha256 $sha"
if [ "$sha" = "$known" ]; then
    echo "   the known patch (stock V0.18-V0.29): matches"
else
    echo "   NOT the known patch (sha256 $known expected): Lodestone will ask before using it"
fi

opts=(--backup "$dir/flash.bin" --ssb-from "$stock" --dev-unsigned)
q() { printf '%q ' "$@"; }
echo "== 3. the flash command"
echo "   $(q "$py" "$repo/tools/flash.py" "$port" "$image" "${opts[@]}")"

echo "== 4. dry run (checks only, nothing is sent to the radio)"
"$py" "$repo/tools/flash.py" --dry-run - "$image" "${opts[@]}" || die "the dry run refused: nothing was flashed"

if [ "$yes" != 1 ]; then
    echo "== dry run passed; nothing was flashed. Run again with --yes (and --port PORT) to flash."
    exit 0
fi
echo "== 5. flashing (--yes)"
exec "$py" "$repo/tools/flash.py" "$port" "$image" "${opts[@]}"
