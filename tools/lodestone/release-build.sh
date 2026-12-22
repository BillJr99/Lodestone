#!/usr/bin/env bash
# Build a Lodestone release: the firmware images, the Android app (Lodestone Companion) and the install tools. Runs anywhere
# the pinned toolchain can be set up: inside the tools/lodestone/Dockerfile.build container (the usual way, offline on your
# own build host) or on a GitHub runner (the on-demand workflow). Writes dist/lodestone-<version>/ with every asset listed in
# SHA256SUMS, and BUILD-INFO.txt.
#
# usage: tools/lodestone/release-build.sh [--skip-tests] [--with-companion | --no-companion]
#   --skip-tests      build without running `just test` and `just lint` (and the app's tests) first
#   --with-companion  build the app too, signed if the owner's key is mounted, otherwise unsigned with a warning
#   --no-companion    leave the app out
#   (neither)         the app is built when the signing key is present: /signing (the container's read-only mount),
#                     LODESTONE_SIGNING_DIR (default ~/Documents/lodestone-signing) or keystore/ at the repository root
#
# What goes into dist/lodestone-<version>/:
#   lodestone-<version>-{rx,tx}.{btf,ffw}   the firmware images (unsigned: see below)
#   LodestoneCompanion-<version>.apk        the phone app (-unsigned.apk when built without the key)
#   COMPANION-BUILD.txt                     the app's versionName and versionCode, and whether it is signed
#   lodestone-install-tools-<version>.tar.gz the back-up-and-flash tools, with INSTALL.md (tools/lodestone/package-install-tools.sh)
#   lodestone-web-<version>.zip        the browser simulator and its wasm (tools/lodestone/package-web.sh)
#   SHA256SUMS, BUILD-INFO.txt, LICENSE.md, THIRD-PARTY-LICENSES.md
#
# The firmware images are UNSIGNED: Ferrite's official releases are signed by Ferrite's CI with Ferrite's key, which
# Lodestone does not have. Flash them with Ferrite's tools and the --dev-unsigned option, and only by the radio owner's choice.
set -euo pipefail
cd "$(dirname "$0")/../.."
skip_tests=0; companion=auto
for a in "$@"; do
    case "$a" in
        --skip-tests) skip_tests=1;;
        --with-companion) companion=yes;;
        --no-companion) companion=no;;
        -h|--help) sed -n '2,24p' "$0"; exit 0;;
        *) echo "release-build: unknown option $a" >&2; exit 2;;
    esac
done

version=$(tr -d ' \n' < LODESTONE_VERSION)
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "release-build: LODESTONE_VERSION is not X.Y.Z: '$version'" >&2; exit 2; }
git config --global --add safe.directory "$PWD" 2>/dev/null || true
out="dist/lodestone-$version"
# The image tools stamp the build with the commit. A source copy without .git (git archive, a container copy) must
# say which: FERRITE_COMMIT is the commit's first 7 hex characters and SOURCE_COMMIT all 40 (BUILD-INFO.txt, the
# install tools' READER-SOURCE-COMMIT.txt). With a .git both default from it.
if git rev-parse HEAD >/dev/null 2>&1; then
    SOURCE_COMMIT=${SOURCE_COMMIT:-$(git rev-parse HEAD)}
    FERRITE_COMMIT=${FERRITE_COMMIT:-${SOURCE_COMMIT:0:7}}
fi
[[ "${SOURCE_COMMIT:-}" =~ ^[0-9a-f]{40}$ ]] || { echo "release-build: SOURCE_COMMIT must be the 40 hex characters of the source commit (no .git here? set it)" >&2; exit 2; }
[[ "${FERRITE_COMMIT:-}" =~ ^[0-9a-f]{7}$ ]] || { echo "release-build: FERRITE_COMMIT must be the first 7 hex characters of the source commit" >&2; exit 2; }
[ "${SOURCE_COMMIT:0:7}" = "$FERRITE_COMMIT" ] || { echo "release-build: FERRITE_COMMIT $FERRITE_COMMIT is not the start of SOURCE_COMMIT $SOURCE_COMMIT" >&2; exit 2; }
export FERRITE_COMMIT SOURCE_COMMIT

key_present() {
    local d
    for d in "${LODESTONE_SIGNING_MOUNT:-/signing}" "${LODESTONE_SIGNING_DIR:-$HOME/Documents/lodestone-signing}" keystore; do
        if [ -f "$d/lodestone-companion.jks" ] && [ -f "$d/signing.properties" ]; then return 0; fi
    done
    return 1
}
if [ "${LODESTONE_REQUIRE_SIGNED:-}" = 1 ]; then
    # Fail closed: the tag pipeline sets this, so a missing key stops the build instead of
    # producing an unsigned APK or leaving the app out.
    key_present || { echo "release-build: LODESTONE_REQUIRE_SIGNED=1 but no signing key found; refusing to build unsigned" >&2; exit 2; }
    companion=yes
fi
if [ "$companion" = auto ]; then
    if key_present; then companion=yes; else companion=no; echo "release-build: no signing key found: the phone app is left out (use --with-companion for an unsigned one)"; fi
fi

if [ "$companion" = yes ] && [[ ! "${LODESTONE_PREVIOUS_COMPANION_CODE:-}" =~ ^(0|[1-9][0-9]*)$ ]]; then
    echo "Set LODESTONE_PREVIOUS_COMPANION_CODE from the last published companion release (0 for the first)." >&2
    exit 2
fi

bash tools/lodestone/checks/run-all.sh source
python3 -B -m unittest discover -s tools/lodestone/checks
if [[ -e "$out" || -L "$out" ]]; then
    backup=$(mktemp -d "dist/.previous-$version.XXXXXXXX")
    mv -- "$out" "$backup/"
    echo "release-build: saved previous output in $backup/"
fi
mkdir -p "$out"

echo "== Lodestone $version: setup"
just setup
if [ "$skip_tests" = 0 ]; then
    echo "== tests and lint"
    just test
    just lint
fi

for kind in receive tx; do
    echo "== image $kind"
    just image "$kind"
    bash tools/lodestone/checks/run-all.sh size --elf target/thumbv7em-none-eabihf/release/ferrite
    src=target/ferrite$([ "$kind" = receive ] || echo "-$kind")
    tag=$([ "$kind" = receive ] && echo rx || echo "$kind")
    cp "$src.btf" "$out/lodestone-$version-$tag.btf"
    cp "$src.ffw" "$out/lodestone-$version-$tag.ffw"
done

if [ "$companion" = yes ]; then
    echo "== Lodestone Companion"
    args=(--dist "$out")
    if [ "$skip_tests" = 1 ]; then args+=(--skip-tests); fi
    if [ "${LODESTONE_REQUIRE_SIGNED:-}" = 1 ]; then args+=(--require-key); fi
    bash tools/lodestone/companion-build.sh "${args[@]}"
fi

base=$(sed -n 's/^version = "\(.*\)"/\1/p' Cargo.toml | head -1)
{
    echo "Lodestone $version"
    echo "Source commit: $SOURCE_COMMIT"
    echo "Built from Ferrite $base (unofficial build; not supported by the Ferrite project)"
    echo "Toolchain: $(rustc --version 2>/dev/null || echo unknown)"
    echo "Built: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "Images are unsigned. Flash only with the radio owner's explicit decision, after a backup."
    if [ "$companion" = yes ]; then echo "Phone app: $(grep -h '^signed=' "$out/COMPANION-BUILD.txt" | sed 's/signed=yes/signed/; s/signed=no/UNSIGNED/')"; fi
} > "$out/BUILD-INFO.txt"
cp THIRD-PARTY-LICENSES.md LICENSE.md "$out/"

echo "== install tools"
bash tools/lodestone/package-install-tools.sh "$version" "$out"

echo "== web app"
bash tools/lodestone/package-web.sh "$version" "$out"

# Every asset goes into SHA256SUMS (the app's lines were added by companion-build.sh; they are kept, not recomputed).
(cd "$out" && { grep -h -e ' LodestoneCompanion-' -e ' COMPANION-BUILD.txt$' SHA256SUMS 2>/dev/null || true; } > .companion-sums
    rm -f SHA256SUMS
    sha256sum lodestone-* BUILD-INFO.txt LICENSE.md THIRD-PARTY-LICENSES.md > SHA256SUMS
    if [ -s .companion-sums ]; then cat .companion-sums >> SHA256SUMS; fi
    rm -f .companion-sums
    sort -k2 -o SHA256SUMS SHA256SUMS)
bash tools/lodestone/checks/run-all.sh release --dist "$out" --previous-code "${LODESTONE_PREVIOUS_COMPANION_CODE:-}"
echo "== done: $out"
ls -l "$out"
