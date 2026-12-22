#!/usr/bin/env bash
# Lodestone M1 build and test run, inside the Dockerfile.build container with the repo copied to /work.
#   bash tools/lodestone/m1-run.sh [bless]
# bless: first re-bless the golden files (FERRITE_BLESS=1) so deliberate screen and text changes show as diffs.
# Logs, the blessed golden files, sizes and the simulator's screens go to /work/out/ (they come back via the
# build host's copy); target/ is moved out of /work at the end so the build cache does not come back.
set -uo pipefail
cd /work
out=out; rm -rf "$out"; mkdir -p "$out"
failed=0
step() { local name=$1; shift; echo "== $name: $*"; if "$@" > "$out/$name.log" 2>&1; then echo "   ok"; echo "$name ok" >> "$out/summary.txt"; else echo "   FAILED (see $out/$name.log)"; tail -n 25 "$out/$name.log"; echo "$name FAILED" >> "$out/summary.txt"; failed=1; fi; }
: > "$out/summary.txt"
step checks-source bash tools/lodestone/checks/run-all.sh source
step checks-tests python3 -B -m unittest discover -s tools/lodestone/checks
step setup just setup
if [ "${1:-}" = bless ]; then
    touch /tmp/before-bless; sleep 1
    step bless env FERRITE_BLESS=1 UPDATE_GOLDEN=1 cargo nextest run --no-fail-fast
    mkdir -p "$out/blessed"
    find . \( -path ./target -o -path ./out -o -path ./.dockrun-out -o -path ./.venv \) -prune -o -type f -newer /tmp/before-bless -print \
        | while read -r f; do mkdir -p "$out/blessed/$(dirname "$f")"; cp "$f" "$out/blessed/$f"; done
fi
step test just test
grep -E "Summary|tests run" target/just/test.log > "$out/test-summary.txt" 2>/dev/null
grep -E "FAIL \[|panicked" target/just/test.log | head -100 > "$out/test-failures.txt" 2>/dev/null
step lint just lint
step fw cargo fw
step size bash -c 'f=target/thumbv7em-none-eabihf/release/ferrite; arm-none-eabi-size -A $f; arm-none-eabi-size $f'
step checks-size bash tools/lodestone/checks/run-all.sh size --elf target/thumbv7em-none-eabihf/release/ferrite
step sim cargo sim
mkdir -p "$out/sim"; cp target/sim/*.png "$out/sim/" 2>/dev/null
mv target /tmp/target-moved 2>/dev/null
echo "== summary"; cat "$out/summary.txt"
exit "$failed"
