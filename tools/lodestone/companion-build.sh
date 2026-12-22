#!/usr/bin/env bash
# Build the Lodestone Companion app, offline on your own build host (no CI minutes), in a throwaway JDK 17 container.
#
# usage: tools/lodestone/companion-build.sh [--dist DIR] [--skip-tests] [--require-key]
#   --dist DIR      where the APK goes (default dist/lodestone-<LODESTONE_VERSION>/ in the repository)
#   --skip-tests    build without the unit tests and the screenshot render
#   --require-key   fail instead of producing an unsigned APK when the signing key is missing
#
# What it does: runs the unit tests (which also re-render docs/lodestone/screenshots/companion/), then assembleRelease.
#   * Signed when the key folder is there: LODESTONE_SIGNING_DIR (default ~/Documents/lodestone-signing on this host)
#     holding lodestone-companion.jks and signing.properties, mounted READ-ONLY into the container. The key is never
#     made here (tools/lodestone/signing-setup.sh is the owner's step), and the build refuses to sign with a key whose
#     certificate differs from companion/SIGNING-CERT-SHA256 when that file exists.
#   * Unsigned otherwise, with a loud warning: that APK will not install over a signed one.
#   * Output: <dist>/LodestoneCompanion-<version>.apk (or -unsigned.apk), COMPANION-BUILD.txt, and the APK's SHA-256
#     line appended to <dist>/SHA256SUMS.
#   * versionName is LODESTONE_VERSION; versionCode is companion/VERSION-CODE (release.sh bump raises both). The build
#     fails when versionCode is not higher than the last released APK's: the newest release on GitHub (its
#     COMPANION-BUILD.txt, when gh can read it) and every other dist/lodestone-*/ folder here.
#     COMPANION_SKIP_RELEASE_CHECK=1 skips the GitHub lookup.
# With no docker on the machine (inside tools/lodestone/Dockerfile.build, or a CI runner) it runs the same steps directly.
set -euo pipefail
cd "$(dirname "$0")/../.."
repo=$PWD
dist=""; tests=1; require=0
while [ $# -gt 0 ]; do
    case "$1" in
        --dist) dist="$2"; shift 2;;
        --skip-tests) tests=0; shift;;
        --require-key) require=1; shift;;
        -h|--help) sed -n '2,24p' "$0"; exit 0;;
        *) echo "companion-build: unknown option $1" >&2; exit 2;;
    esac
done

version=$(tr -d ' \n' < LODESTONE_VERSION)
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "companion-build: LODESTONE_VERSION is not X.Y.Z: '$version'" >&2; exit 2; }
code=$(tr -d ' \n' < companion/VERSION-CODE)
[[ "$code" =~ ^[0-9]+$ ]] || { echo "companion-build: companion/VERSION-CODE is not a number" >&2; exit 2; }
[ -n "$dist" ] || dist="dist/lodestone-$version"
mkdir -p "$dist"
dist=$(cd "$dist" && pwd)

# versionCode must go up with every release, or Android refuses to install it over the last one.
last=0; from=""
for f in dist/lodestone-*/COMPANION-BUILD.txt; do
    [ -f "$f" ] || continue
    [ "$(cd "$(dirname "$f")" && pwd)" = "$dist" ] && continue
    c=$(sed -n 's/^versionCode=//p' "$f" | head -1)
    if [[ "$c" =~ ^[0-9]+$ ]] && [ "$c" -gt "$last" ]; then last=$c; from="$f"; fi
done
if [ "${COMPANION_SKIP_RELEASE_CHECK:-0}" != 1 ] && command -v gh >/dev/null 2>&1; then
    tmp=$(mktemp -d)
    if timeout 30 gh release download --repo "${LODESTONE_GH_REPO:-BillJr99/Lodestone}" --pattern COMPANION-BUILD.txt --dir "$tmp" >/dev/null 2>&1; then
        c=$(sed -n 's/^versionCode=//p' "$tmp/COMPANION-BUILD.txt" | head -1)
        if [[ "$c" =~ ^[0-9]+$ ]] && [ "$c" -gt "$last" ]; then last=$c; from="the latest GitHub release"; fi
    fi
    rm -rf "$tmp"
fi
if [ "$code" -le "$last" ]; then
    echo "companion-build: versionCode $code (companion/VERSION-CODE) is not higher than the last released build's $last ($from)." >&2
    echo "  Android would refuse to install this build over that one. Run tools/lodestone/release.sh bump, which raises it." >&2
    exit 3
fi

sign="${LODESTONE_SIGNING_DIR:-$HOME/Documents/lodestone-signing}"
# Inside the release container the owner's folder is mounted read-only at /signing.
if [ -f /signing/lodestone-companion.jks ]; then sign=/signing; fi
have_key=0
if [ -f "$sign/lodestone-companion.jks" ] && [ -f "$sign/signing.properties" ]; then have_key=1; fi
# CI writes the key into keystore/ at the repository root instead.
if [ "$have_key" = 0 ] && [ -f keystore/lodestone-companion.jks ] && [ -f keystore/signing.properties ]; then have_key=1; fi
if [ "$have_key" = 0 ]; then
    echo "companion-build: WARNING: no signing key in $sign (lodestone-companion.jks, signing.properties)." >&2
    echo "  The APK will be UNSIGNED and will not install over a signed build. The owner makes the key once: tools/lodestone/signing-setup.sh" >&2
    if [ "$require" = 1 ]; then echo "companion-build: --require-key: stopping" >&2; exit 4; fi
fi

steps=(); if [ "$tests" = 1 ]; then steps+=(test); fi; steps+=(build)
rel="${dist#"$repo"/}"
if command -v docker >/dev/null 2>&1; then
    cache="${COMPANION_CACHE:-$HOME/.cache/lodestone-companion}"
    mkdir -p "$cache"
    # The local Maven folder persists in the cache too: Robolectric downloads its large Android runtime jar there, and a
    # throwaway container would otherwise fetch it again on every run (Maven Central rate-limits big jars).
    mkdir -p "$cache/m2"
    mounts=(-v "$repo":/work -v "$cache":/cache -v "$cache/m2":/root/.m2)
    if [ -f "$sign/lodestone-companion.jks" ]; then mounts+=(-v "$sign":/signing:ro); fi
    # Optional read-only dependency cache (Gradle's GRADLE_RO_DEP_CACHE): a Gradle "caches" folder from another
    # Android build on this host, so large artifacts are not downloaded again (Maven Central rate-limits big jars).
    ro=()
    if [ -n "${COMPANION_RO_DEP_CACHE:-}" ] && [ -d "$COMPANION_RO_DEP_CACHE/modules-2" ]; then
        mounts+=(-v "$COMPANION_RO_DEP_CACHE":/rocache:ro); ro=(-e GRADLE_RO_DEP_CACHE=/rocache)
    fi
    name="lodestone-companion-build-$$"
    set +e
    docker run --rm --name "$name" --label lodestone.companion=1 "${mounts[@]}" "${ro[@]}" -w /work \
        -e COMPANION_CACHE=/cache -e COMPANION_OUT="/work/$rel" -e LODESTONE_VERSION="$version" \
        -e HOST_UID="$(id -u)" -e HOST_GID="$(id -g)" \
        eclipse-temurin:17-jdk bash -c 'bash tools/lodestone/companion-inner.sh "$@"; rc=$?; chown -R "$HOST_UID:$HOST_GID" /work/companion /work/dist /work/docs/lodestone/screenshots /cache 2>/dev/null; exit $rc' _ "${steps[@]}"
    rc=$?
    set -e
    if [ "$rc" != 0 ]; then exit "$rc"; fi
else
    COMPANION_OUT="$dist" LODESTONE_SIGNING_MOUNT="$sign" "$repo/tools/lodestone/companion-inner.sh" "${steps[@]}"
fi

apk=$(ls "$dist/LodestoneCompanion-$version.apk" "$dist/LodestoneCompanion-$version-unsigned.apk" 2>/dev/null | head -1 || true)
[ -n "$apk" ] || { echo "companion-build: no APK was produced" >&2; exit 5; }
# The APK's line goes into SHA256SUMS (replacing an older one for the same files), with COMPANION-BUILD.txt's.
touch "$dist/SHA256SUMS"
grep -v -e ' LodestoneCompanion-' -e ' COMPANION-BUILD.txt$' "$dist/SHA256SUMS" > "$dist/SHA256SUMS.new" || true
(cd "$dist" && sha256sum "$(basename "$apk")" COMPANION-BUILD.txt) >> "$dist/SHA256SUMS.new"
mv "$dist/SHA256SUMS.new" "$dist/SHA256SUMS"
echo "== companion: $apk"
grep -e "LodestoneCompanion-" "$dist/SHA256SUMS"
case "$apk" in *-unsigned.apk) echo "== NOTE: this APK is UNSIGNED.";; esac
