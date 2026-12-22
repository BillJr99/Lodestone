#!/usr/bin/env bash
# Zip the browser simulator and its wasm under one folder for the release.
#
# Usage: package-web.sh VERSION OUTDIR [WASM]
#
# With no WASM, `cargo simweb` builds it at
# target/wasm32-unknown-unknown/wasm/ferrite_sim_web.wasm.  The zip unpacks to
# lodestone-web-VERSION/ holding index.html, ferrite_sim_web.wasm (the name
# index.html fetches by its relative path), LICENSE.md,
# THIRD-PARTY-LICENSES.md and a short README.txt.  It is the simulator in the
# browser; it never talks to a radio.
set -euo pipefail

if [ "$#" -lt 2 ] || [ "$#" -gt 3 ]; then
  echo "usage: package-web.sh VERSION OUTDIR [WASM]" >&2
  exit 2
fi

v="$1"
outdir="$2"
given_wasm="${3:-}"

root="$(pwd)"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

if [ -n "$given_wasm" ]; then
  if [ ! -f "$given_wasm" ]; then
    echo "package-web.sh: missing WASM input '$given_wasm'" >&2
    exit 2
  fi
  wasm="$given_wasm"
else
  wasm=target/wasm32-unknown-unknown/wasm/ferrite_sim_web.wasm
  echo "package-web.sh: building the web simulator with cargo simweb" >&2
  cargo simweb
fi

if [ ! -f "$wasm" ]; then
  echo "package-web.sh: missing WASM input '$wasm' (cargo simweb did not produce it)" >&2
  exit 2
fi
if [ ! -f sim-web/index.html ]; then
  echo "package-web.sh: missing input sim-web/index.html" >&2
  exit 2
fi
if [ ! -f LICENSE.md ]; then
  echo "package-web.sh: missing input LICENSE.md" >&2
  exit 2
fi
if [ ! -f THIRD-PARTY-LICENSES.md ]; then
  echo "package-web.sh: missing input THIRD-PARTY-LICENSES.md" >&2
  exit 2
fi

if [ -n "$given_wasm" ]; then
  given_wasm="$(cd -P "$(dirname "$given_wasm")" && pwd -P)/$(basename "$given_wasm")"
fi
mkdir -p "$stage/lodestone-web-$v"
cp sim-web/index.html "$stage/lodestone-web-$v/index.html"
cp "$wasm" "$stage/lodestone-web-$v/ferrite_sim_web.wasm"
cp LICENSE.md "$stage/lodestone-web-$v/LICENSE.md"
cp THIRD-PARTY-LICENSES.md "$stage/lodestone-web-$v/THIRD-PARTY-LICENSES.md"
cat >"$stage/lodestone-web-$v/README.txt" <<EOF
Lodestone browser simulator $v

This is the Lodestone simulator in the browser: the same session, queue, log and
sked decoding as the companion app, with no link to a radio and no transmit
path.  It talks only to the page itself.

Open it from a local web server (the wasm must be fetched over HTTP):

    cd lodestone-web-$v
    python3 -m http.server 8000
    # then open http://127.0.0.1:8000/index.html

Index.html fetches ferrite_sim_web.wasm by its relative name, so serve the
folder rather than opening index.html from the file system.
EOF

mkdir -p "$outdir"
rm -f "$outdir/lodestone-web-$v.zip"
python3 -m zipfile -c "$outdir/lodestone-web-$v.zip" "$stage/lodestone-web-$v"
echo "package-web.sh: $outdir/lodestone-web-$v.zip"
