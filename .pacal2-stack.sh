#!/usr/bin/env bash
set -o pipefail
export RUSTFLAGS="-C link-arg=-Tlink.x -C target-cpu=cortex-m4 -Zlocation-detail=none -Zunstable-options -Cpanic=immediate-abort -C link-arg=--icf=all -C llvm-args=-enable-machine-outliner=never -C llvm-args=-disable-machine-licm -Zmir-opt-level=1 -Z emit-stack-sizes"
echo "=== build tx stack ==="
cargo fw --locked --features tx > /tmp/stackbuild.log 2>&1 || { tail -40 /tmp/stackbuild.log; exit 1; }
ELF=target/thumbv7em-none-eabihf/release/ferrite
cp "$ELF" /tmp/tx-stack.elf
echo "=== analyzer ==="
python3 tools/lodestone/analyze_tx_stack.py /tmp/tx-stack.elf 2>&1 | tail -60
echo "=== done ==="
