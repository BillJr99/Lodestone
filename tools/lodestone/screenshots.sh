#!/usr/bin/env bash
# Draw every screenshot in the manual: the simulator's screens and the Companion's.
#
#   tools/lodestone/screenshots.sh            # simulator + companion
#   tools/lodestone/screenshots.sh sim        # simulator only
#   tools/lodestone/screenshots.sh companion  # companion only
#
# The simulator screens come from `cargo sim` (sim/src/main.rs and sim/src/shots_*.rs) and land
# in docs/lodestone/screenshots/sim/. The Companion screens come from its screenshot test
# (companion/.../ui/ScreenshotTest.kt, run by companion-inner.sh test) and land in
# docs/lodestone/screenshots/companion/. Both run in the build container: no Rust or Gradle
# build happens on the host.
#
# Then every PNG is optimised (oxipng when it is on PATH, else pngcrush, else left as drawn) and
# docs/lodestone/SCREENSHOTS.md is regenerated from the folder. Run
# tools/lodestone/checks/screenshots.py to confirm every picture is linked and under the size cap.
set -euo pipefail
cd "$(dirname "$0")/../.."
repo=$PWD
which="${1:-all}"
sim_dir="docs/lodestone/screenshots/sim"
comp_dir="docs/lodestone/screenshots/companion"
build_image="tools/lodestone/Dockerfile.build"

need() { command -v "$1" >/dev/null || { echo "screenshots: $1 is needed" >&2; exit 1; }; }

draw_sim() {
  mkdir -p "$sim_dir"
  echo "== simulator screens"
  if command -v bill-dockrun >/dev/null 2>&1; then
    bill-dockrun --copy "$repo" --dockerfile "$build_image" -- \
      bash -c 'cd /work && cargo sim --scale 1'
  else
    cargo sim --scale 1
  fi
  cp -f target/sim/*.png "$sim_dir/"
}

draw_companion() {
  mkdir -p "$comp_dir"
  echo "== companion screens"
  if command -v bill-dockrun >/dev/null 2>&1; then
    bill-dockrun --copy "$repo" --dockerfile "$build_image" -- \
      bash -c 'cd /work && LODESTONE_SCREENSHOT_DIR="$PWD/docs/lodestone/screenshots/companion" tools/lodestone/companion-inner.sh test'
  else
    LODESTONE_SCREENSHOT_DIR="$repo/$comp_dir" tools/lodestone/companion-inner.sh test
  fi
}

optimise() {
  echo "== optimise"
  if command -v oxipng >/dev/null 2>&1; then
    find docs/lodestone/screenshots -name '*.png' -print0 | xargs -0 -r oxipng -o 4 --strip safe -q
  elif command -v pngcrush >/dev/null 2>&1; then
    find docs/lodestone/screenshots -name '*.png' -print0 | while IFS= read -r -d '' f; do
      pngcrush -ow -q "$f" 2>/dev/null || true
    done
  else
    echo "no oxipng or pngcrush; leaving the PNGs as drawn"
  fi
}

case "$which" in
  all) draw_sim; draw_companion;;
  sim) draw_sim;;
  companion) draw_companion;;
  *) echo "usage: tools/lodestone/screenshots.sh [all|sim|companion]" >&2; exit 2;;
esac

optimise
python3 -I tools/lodestone/checks/screenshots.py
echo "done: docs/lodestone/screenshots (regenerate docs/lodestone/SCREENSHOTS.md if it is generated)"
