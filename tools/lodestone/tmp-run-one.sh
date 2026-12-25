#!/usr/bin/env bash
# Throwaway: run one Companion test class and print the JUnit failure message.
set -e
C=/root/.cache/lodestone-companion
export COMPANION_CACHE=$C ANDROID_HOME=$C/sdk GRADLE_USER_HOME=$C/gradle
export ROBOLECTRIC_REPO=https://maven-central.storage-download.googleapis.com/maven2/
G=$(ls "$C"/gradle-*/bin/gradle | sort -V | tail -1)
cd /work/companion
"$G" --no-daemon --console=plain --build-cache \
  --init-script /work/tools/ci/companion-mirror.gradle testDebugUnitTest \
  --tests "$PATTERN" 2>&1 | tail -20
echo '--- message ---'
python3 /work/tools/lodestone/show_failure.py
