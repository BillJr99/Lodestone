#!/usr/bin/env bash
set -uo pipefail
cd /work
cache=/tmp/companion-cache
export ANDROID_HOME="$cache/sdk" GRADLE_USER_HOME="$cache/gradle"
export ROBOLECTRIC_REPO=https://maven-central.storage-download.googleapis.com/maven2
mkdir -p "$cache/gradle/init.d"
cp tools/ci/companion-mirror.gradle "$cache/gradle/init.d/mirror.gradle"
rm -rf /tmp/eibi-build; mkdir -p /tmp/eibi-build
tar -c --exclude=build --exclude=.gradle --exclude=.kotlin -C companion . | tar -x -C /tmp/eibi-build
cd /tmp/eibi-build
echo "sdk.dir=$ANDROID_HOME" > local.properties
g="$cache/gradle-8.9/bin/gradle"
[ -x "$g" ] || { echo "no gradle"; exit 3; }
"$g" --no-daemon --console=plain testDebugUnitTest \
  --tests '*.EibiTest' --tests '*.EibiRepositoryTest' --tests '*.EibiScreenTest' --tests '*.ScreenshotTest' \
  > /tmp/pc2.log 2>&1
echo "rc=$?"
grep -E "^e: |FAILED|failed|tests completed" /tmp/pc2.log | head -40
python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
for p in sorted(glob.glob("/tmp/eibi-build/app/build/test-results/testDebugUnitTest/*.xml")):
    r = ET.parse(p).getroot()
    print("XML", p.split("/")[-1], "tests", r.get("tests"), "fail", r.get("failures"), "err", r.get("errors"))
    for tc in r.iter("testcase"):
        for f in list(tc.iter("failure")) + list(tc.iter("error")):
            print("FAIL", tc.get("classname"), tc.get("name"), "|", (f.get("message") or "")[:160].replace("\n"," "))
PY
