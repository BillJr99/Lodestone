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
# Then every PNG is optimised with oxipng 9.1.0 when that exact version is on PATH; otherwise it is left
# as drawn, so no optimiser version can change the checked-in pixels. docs/lodestone/SCREENSHOTS.md is
# regenerated from the folder. Run
# tools/lodestone/checks/screenshots.py to confirm every picture is linked and under the size cap.
set -euo pipefail
cd "$(dirname "$0")/../.."
repo=$PWD
which="${1:-all}"
sim_dir="docs/lodestone/screenshots/sim"
comp_dir="docs/lodestone/screenshots/companion"
build_image="tools/lodestone/Dockerfile.build"
# The newest bill-dockrun result folder for this checkout.
last_run() { find .dockrun-out -mindepth 1 -maxdepth 1 -type d -print 2>/dev/null | sort | tail -1; }

need() { command -v "$1" >/dev/null || { echo "screenshots: $1 is needed" >&2; exit 1; }; }

draw_sim() {
  mkdir -p "$sim_dir"
  echo "== simulator screens"
  if command -v bill-dockrun >/dev/null 2>&1; then
    bill-dockrun --copy "$repo" --dockerfile "$build_image" -- \
      bash -c 'cd /work && cargo sim --scale 1'
    run=$(last_run)
    [ -n "$run" ] || { echo "screenshots: no .dockrun-out run directory" >&2; exit 1; }
    cp -f "$run"/target/sim/*.png "$sim_dir/"
    mkdir -p "$repo/target/sim"
    cp -f "$run"/target/sim/shots.tsv "$repo/target/sim/shots.tsv"
  else
    cargo sim --scale 1
    cp -f target/sim/*.png "$sim_dir/"
  fi
}

draw_companion() {
  mkdir -p "$comp_dir"
  echo "== companion screens"
  if command -v bill-dockrun >/dev/null 2>&1; then
    dockrun_env=(--env ROBOLECTRIC_REPO=https://maven-central.storage-download.googleapis.com/maven2/)
    bill-dockrun --copy "$repo" --dockerfile "$build_image" "${dockrun_env[@]}" -- \
      bash -c 'cd /work && LODESTONE_SCREENSHOT_DIR="$PWD/docs/lodestone/screenshots/companion" tools/lodestone/companion-inner.sh test'
    run=$(last_run)
    [ -n "$run" ] || { echo "screenshots: no .dockrun-out run directory" >&2; exit 1; }
    if [ -d "$run/docs/lodestone/screenshots/companion" ]; then
      cp -f "$run"/docs/lodestone/screenshots/companion/*.png "$comp_dir/"
    fi
  else
    LODESTONE_SCREENSHOT_DIR="$repo/$comp_dir" tools/lodestone/companion-inner.sh test
  fi
}

optimise() {
  echo "== optimise"
  # Only oxipng 9.1.0: a newer release could change the pixels. Without it the pictures stay as drawn.
  if command -v oxipng >/dev/null 2>&1 && [ "$(oxipng --version 2>/dev/null | awk '{print $2}')" = "${OXIPNG_VERSION:-9.1.0}" ]; then
    find docs/lodestone/screenshots -name '*.png' -print0 | xargs -0 -r oxipng -o 4 --strip safe -q
  elif command -v bill-dockrun >/dev/null 2>&1; then
    # The host has no oxipng: run the pinned release in a throwaway container on minipc.
    bill-dockrun --copy "$repo" --image rust:1.82 -- bash -c '
      set -e; cd /tmp
      curl -fsSL -o o.tgz https://github.com/oxipng/oxipng/releases/download/v9.1.0/oxipng-9.1.0-x86_64-unknown-linux-musl.tar.gz
      tar xzf o.tgz
      bin=$(find /tmp -name oxipng -type f | head -1)
      find /work/docs/lodestone/screenshots -name "*.png" -print0 | xargs -0 -r "$bin" -o 4 --strip safe -q
    '
    run=$(last_run)
    [ -n "$run" ] || { echo "screenshots: no .dockrun-out run directory" >&2; exit 1; }
    cp -a "$run"/docs/lodestone/screenshots/. docs/lodestone/screenshots/
  else
    echo "oxipng ${OXIPNG_VERSION:-9.1.0} not found; leaving the PNGs as drawn" >&2
  fi
}

case "$which" in
  all) draw_sim; draw_companion;;
  sim) draw_sim;;
  companion) draw_companion;;
  *) echo "usage: tools/lodestone/screenshots.sh [all|sim|companion]" >&2; exit 2;;
esac

optimise
python3 -I tools/lodestone/shot_gallery.py
python3 -I tools/lodestone/checks/shot_titles.py
python3 -I tools/lodestone/checks/screenshots.py
echo "done: docs/lodestone/screenshots"
