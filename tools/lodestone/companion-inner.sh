#!/usr/bin/env bash
# Lodestone Companion: the build steps that run INSIDE a JDK 17 container (or a CI runner). Use companion-build.sh, which
# starts the container; this script is what it runs.
#
# usage: companion-inner.sh [compile] [test] [build]
#   compile  compile only (a quick check)
#   test     unit tests, the screenshot render (docs/lodestone/screenshots/companion/) included
#   build    assembleRelease, signed when the key folder is mounted, unsigned (and loudly so) otherwise
#
# Environment:
#   LODESTONE_SIGNING_MOUNT  the folder holding lodestone-companion.jks and signing.properties (default /signing), read only
#   COMPANION_CACHE          where the Android SDK and Gradle caches live (default ~/.cache/lodestone-companion)
#   COMPANION_OUT            where the APK goes (default dist/lodestone-<version> under the repository)
#   LODESTONE_VERSION        overrides the LODESTONE_VERSION file
set -euo pipefail
repo="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$repo"
tasks=("$@"); [ ${#tasks[@]} -gt 0 ] || tasks=(test build)

export DEBIAN_FRONTEND=noninteractive
if ! command -v unzip >/dev/null || ! command -v curl >/dev/null; then
  (apt-get update -qq && apt-get install -y -qq unzip curl >/dev/null) 2>/dev/null || true
fi
command -v curl >/dev/null || { echo "companion: curl is needed" >&2; exit 1; }
# unzip, or the JDK's own jar tool when the package archive cannot be reached (the files lose their execute bits: put back)
unzip_to() { # unzip_to ZIP DEST
  if command -v unzip >/dev/null; then unzip -q "$1" -d "$2"; else mkdir -p "$2"; (cd "$2" && jar xf "$1"); find "$2" -type f -path '*/bin/*' -exec chmod +x {} +; fi
}
cache="${COMPANION_CACHE:-$HOME/.cache/lodestone-companion}"
mkdir -p "$cache"
export ANDROID_HOME="$cache/sdk" GRADLE_USER_HOME="$cache/gradle"
# Maven Central rate-limits this host (429); the Google mirror holds the same artifacts. An init
# script points Gradle's dependency resolution at it, so a cold cache does not stall on the limit.
mkdir -p "$GRADLE_USER_HOME/init.d"
cat > "$GRADLE_USER_HOME/init.d/mirror.gradle" <<'E'
settingsEvaluated { settings ->
    settings.dependencyResolutionManagement.repositories {
        clear()
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
    }
}
E
if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  tmp=$(mktemp -d)
  curl -fsSL -o "$tmp/clt.zip" https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  unzip_to "$tmp/clt.zip" "$tmp/clt"
  mkdir -p "$ANDROID_HOME/cmdline-tools" && mv "$tmp/clt/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$tmp"
fi
sdkm="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
yes | "$sdkm" --licenses >/dev/null 2>&1 || true
"$sdkm" "platforms;android-34" "build-tools;34.0.0" "platform-tools" >/dev/null
gradle_bin="$cache/gradle-8.9/bin/gradle"
if [ ! -x "$gradle_bin" ]; then
  tmp=$(mktemp -d)
  curl -fsSL -o "$tmp/g.zip" https://services.gradle.org/distributions/gradle-8.9-bin.zip
  unzip_to "$tmp/g.zip" "$cache"
  rm -rf "$tmp"
fi

version="${LODESTONE_VERSION:-$(tr -d ' \n' < LODESTONE_VERSION)}"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "companion: version is not X.Y.Z: '$version'" >&2; exit 2; }
export LODESTONE_VERSION="$version"
code=$(tr -d ' \n' < companion/VERSION-CODE)
echo "== Lodestone Companion $version (build $code)"

# The signing key is used only from the mounted folder, never made here: a new key would make APKs that cannot install
# over the last one.
mount="${LODESTONE_SIGNING_MOUNT:-/signing}"
signed=0
unset LODESTONE_KEYSTORE_DIR || true
if [ -f "$mount/lodestone-companion.jks" ] && [ -f "$mount/signing.properties" ]; then
  export LODESTONE_KEYSTORE_DIR="$mount"; signed=1
elif [ -f keystore/lodestone-companion.jks ] && [ -f keystore/signing.properties ]; then
  signed=1   # CI wrote the key into keystore/ at the repository root
fi

cd companion
echo "sdk.dir=$ANDROID_HOME" > local.properties
g() { "$gradle_bin" --no-daemon --console=plain -q "$@"; }
for t in "${tasks[@]}"; do
  case "$t" in
    compile) g compileDebugKotlin compileDebugUnitTestKotlin;;
    test) g testDebugUnitTest
          # count the tests that ran, from Gradle's XML reports
          python3 - <<'PY' 2>/dev/null || true
import glob, xml.etree.ElementTree as ET
t = f = e = s = 0
for p in glob.glob("app/build/test-results/testDebugUnitTest/*.xml"):
    r = ET.parse(p).getroot()
    t += int(r.get("tests")); f += int(r.get("failures")); e += int(r.get("errors")); s += int(r.get("skipped"))
print(f"== unit tests: {t} run, {f} failed, {e} errors, {s} skipped")
PY
          ;;
    build)
      g assembleRelease
      out="${COMPANION_OUT:-$repo/dist/lodestone-$version}"
      mkdir -p "$out"
      if [ "$signed" = 1 ]; then
        apk="$out/LodestoneCompanion-$version.apk"
        cp app/build/outputs/apk/release/app-release.apk "$apk"
        certs=$("$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs "$out/LodestoneCompanion-$version.apk")
        echo "$certs" | sed -n 1,3p
        # Refuse a key that is not the project's: the public fingerprint, committed by the owner, is the reference.
        pin="$repo/companion/SIGNING-CERT-SHA256"
        if [ -s "$pin" ]; then
          got=$(echo "$certs" | sed -n 's/^Signer #1 certificate SHA-256 digest: *//p' | head -1 | tr 'A-F' 'a-f')
          want=$(tr -d ' \n' < "$pin" | tr 'A-F' 'a-f')
          if [ "$got" != "$want" ]; then rm -f "$out/LodestoneCompanion-$version.apk"; echo "companion: the APK is signed with a different key than companion/SIGNING-CERT-SHA256: refused" >&2; exit 6; fi
          echo "== signing certificate matches companion/SIGNING-CERT-SHA256"
        fi
        echo "== SIGNED: $out/LodestoneCompanion-$version.apk"
      else
        apk="$out/LodestoneCompanion-$version-unsigned.apk"
        cp app/build/outputs/apk/release/app-release-unsigned.apk "$apk"
        echo "== WARNING: UNSIGNED. No signing key was found, so $out/LodestoneCompanion-$version-unsigned.apk will not install over a signed build."
      fi
      badging=$("$ANDROID_HOME/build-tools/34.0.0/aapt" dump badging "$apk")
      apk_code=$(sed -n "s/^package: .* versionCode='\([0-9][0-9]*\)'.*/\1/p" <<< "$badging")
      if [ "$apk_code" != "$code" ]; then
        echo "companion: APK versionCode does not match companion/VERSION-CODE" >&2
        exit 7
      fi
      echo "versionName=$version" > "$out/COMPANION-BUILD.txt"
      echo "versionCode=$apk_code" >> "$out/COMPANION-BUILD.txt"
      echo "signed=$([ "$signed" = 1 ] && echo yes || echo no)" >> "$out/COMPANION-BUILD.txt"
      ;;
    *) echo "companion: unknown step $t" >&2; exit 2;;
  esac
done
