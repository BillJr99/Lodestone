#!/usr/bin/env bash
set -o pipefail
export RUSTFLAGS="-C link-arg=-Tlink.x -C target-cpu=cortex-m4 -Zlocation-detail=none -Zunstable-options -Cpanic=immediate-abort -C link-arg=--icf=all -C llvm-args=-enable-machine-outliner=never -C llvm-args=-disable-machine-licm -Zmir-opt-level=1 -Z emit-stack-sizes"
cargo fw --locked --features tx > /tmp/txbuild.log 2>&1 || { tail -40 /tmp/txbuild.log > txaudit.txt; exit 1; }
cp target/thumbv7em-none-eabihf/release/ferrite /tmp/tx-stack.elf
python3 tools/lodestone/analyze_tx_stack.py --audit-file txaudit.txt /tmp/tx-stack.elf > txanalyzer.txt 2>&1
echo "RC=$?" >> txanalyzer.txt
true
