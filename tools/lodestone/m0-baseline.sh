#!/usr/bin/env bash
# Lodestone M0 baseline, run inside the Dockerfile.m0 container with the repo copied to /work.
# Uses Ferrite's own recipes; writes every log to /work/target/m0/ (comes back from the build container).
set -uo pipefail
cd /work
out=target/m0; mkdir -p "$out"
step() { local name=$1; shift; echo "== $name: $*"; if "$@" > "$out/$name.log" 2>&1; then echo "   ok"; echo "$name ok" >> "$out/summary.txt"; else echo "   FAILED (see $out/$name.log)"; tail -n 15 "$out/$name.log"; echo "$name FAILED" >> "$out/summary.txt"; fi; }
: > "$out/summary.txt"
step setup   just setup
step doctor  just doctor
step test    just test
step lint    just lint
step fw      cargo fw
step size    bash -c 'f=target/thumbv7em-none-eabihf/release/ferrite; ls -l $f; arm-none-eabi-size -A $f; arm-none-eabi-size $f'
step sim     cargo sim
step image   just image tx
ls target/sim 2>/dev/null | head -50 > "$out/sim-screens.txt"
ls -l target/*.btf target/*.ffw 2>/dev/null > "$out/images.txt"
echo "== summary"; cat "$out/summary.txt"
