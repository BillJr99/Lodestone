#!/usr/bin/env bash
# Copyright (c) 2026 William Mongan
# SPDX-License-Identifier: MIT
# Run in the pinned GCC container documented in docs/lodestone/ft8/PROVENANCE.md.
set -euo pipefail
pin=9fec6ca39886edbf96f4f5e71edc76da5074e871
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:?Usage: build_goldens.sh OUTPUT_DIRECTORY [PINNED_REPOSITORY]}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
if [[ $# == 2 ]]; then
    upstream="$(cd "$2" && pwd)"
else
    upstream="$out/upstream"
    if [[ ! -d "$upstream/.git" ]]; then
        git clone --no-checkout https://github.com/kgoba/ft8_lib "$upstream"
    fi
    git -C "$upstream" checkout --detach "$pin"
fi
[[ "$(git -c "safe.directory=$upstream" -C "$upstream" rev-parse HEAD)" == "$pin" ]]
if ! command -v python3 >/dev/null; then
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends python3
fi
gcc --version > "$out/tool-versions.txt"
python3 --version >> "$out/tool-versions.txt"
make -C "$upstream" gen_ft8 decode_ft8
export LC_ALL=C
cd "$out"
mkdir -p full
shopt -s globstar nullglob
wavs=("$upstream"/test/wav/**/*.wav)
[[ ${#wavs[@]} == 69 ]]
capture() {
    local wav=$1
    shift
    "$upstream/decode_ft8" "$@" "$wav" | awk '/^[0-9]{6} / || ($1 ~ /^[0-9]+$/ && length($1)==6 && $5=="~")'
}
for wav in "${wavs[@]}"; do
    stem="${wav##*/}"
    stem="${stem%.wav}"
    cp "$wav" full/
    if [[ -f "${wav%.wav}.txt" ]]; then cp "${wav%.wav}.txt" full/; fi
    capture "full/$stem.wav" > "full/$stem.golden"
done
for stem in 191111_110115 191111_110130 191111_110145 test_01 test_02 test_03; do
    cp "full/$stem.wav" "full/$stem.txt" "full/$stem.golden" .
done
"$upstream/gen_ft8" 'CQ K1ABC FN42' full/ft4_a.raw.wav 1500 -ft4
"$upstream/gen_ft8" 'CQ K9ABC EN50' full/ft4_b.raw.wav 900 -ft4
python3 "$here/gen_fixtures.py" full/ft4_a.raw.wav full/ft4_b.raw.wav
for stem in ft4_a ft4_b; do
    capture "$stem.wav" -ft4 > "$stem.golden"
    [[ -s "$stem.golden" ]]
done
sha256sum ./*.wav ./*.golden ./191111_*.txt ./test_*.txt > SHA256SUMS
(
    cd full
    sha256sum -- ${wavs[@]##*/} ./*.golden ./*.txt > SHA256SUMS
)
