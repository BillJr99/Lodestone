#!/usr/bin/env bash
# Build the two bench images a radio can be given (tools/mkbtf.sh bringup and tx-bench) within the linker's limits and
# check that the cable recovery report is in each of them.
set -euo pipefail
elf="${CARGO_TARGET_DIR:-target}/thumbv7em-none-eabihf/release/ferrite"
for build in "fw-bringup" "fw --features tx-bench"; do
    # shellcheck disable=SC2086 # the features are words of their own
    cargo $build --locked
    for field in 'cable-recovery: flash_bytes=' ' layout_fits=' ' recovery=usb'; do
        grep -aFq "$field" "$elf" || { echo "Missing bench field in cargo $build: $field" >&2; exit 1; }
    done
done
