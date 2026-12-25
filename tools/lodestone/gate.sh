#!/usr/bin/env bash
# Lodestone landing gate, run inside the build container at /work (tools/lodestone/Dockerfile.build image).
# usage: gate.sh base|size|full [--part fw|host|all] [--slice images|extras|companion|all]
#        gate.sh --verdict base|size|full [--part fw|host|all] [--slice ...]   (only the pass/fail check over $E/status.txt)
#        gate.sh --steps base|size|full [--part fw|host|all] [--slice ...]     (print the steps that must pass)
#   base : RX+TX release builds, check.py size --min-free 2048 --stack-elf PATH, slowcheck on both images, TX stack analyzer, bring-up build
#   size : RX+TX release builds, the size gate and slowcheck only
#   full : base plus host tests, the bench terminal golden, clippy, the Android companion app unit tests, and every step the old hosted ci.yml ran
#          (the bench feature tests, doc tests, bench and tx-feature clippy, and the no-core::fmt image check).
#          The hosted workflow is manual only now, so this gate is the check a PR must pass.
#          (status line "companion-tests rc=N (== unit tests: T run, F failed, E errors, S skipped)")
#   --part (full only) splits full in two so two containers can run it at once; the default, all, is the whole of full.
#     fw   : the image builds and checks, the TX stack gate, the bring-up build, just lint, the companion app tests
#     host : the host tests (just test) and the bench terminal golden
#     Both parts run the prep steps. Together they check exactly the steps of full: full passes only when both pass.
#   --slice (full --part fw only) splits that part in three; the default, all, runs the whole part in one container.
#     images    : firmware builds and checks, TX stack gate, bring-up, fw clippy, fw link, cable recovery, no core::fmt
#     extras    : just lint, bench-feature tests, doc tests, bench clippy
#     companion : the companion app unit tests
#     images and extras run prep. The three slices together are exactly --part fw. A slice verdict checks only its steps.
#     Zero tests is a failure for just-test, ci-bench-tests and companion-tests. ci-doctests still runs
#     and records its count. Doc fences in this tree are ```text, so cargo test --doc can exit 0 with 0 passed.
# Heavy build state lives in /tmp so the /work copy-back stays small.
# Needs /work/merge-revision.txt (the commit under test, first line, 40 hex characters): it stamps the build ID.
# GATE_WORK and GATE_EVIDENCE move /work and its gate-evidence folder (the tests do).
set -uo pipefail
W=${GATE_WORK:-/work}
E=${GATE_EVIDENCE:-$W/gate-evidence}

# The steps that must have printed "<step> rc=0" in THIS run, by mode: size stops after the image checks, base adds
# the TX stack analyzer and bring-up build, full adds the host tests, bench terminal golden, lint, and the companion app tests.
required_steps() { # $1: mode, $2: part, $3: slice (all if omitted)
  local s="nextest venv" slice="${3:-all}" step k out=""
  if [ "$2" != host ]; then
    s="$s build-rx size-rx slowcheck-rx build-tx size-tx slowcheck-tx check-source"
    [ "$1" = size ] || s="$s build-tx-stack analyzer-sha tx-stack-analyzer tx-stack-gate build-bringup"
    [ "$1" = full ] && s="$s just-lint companion-tests ci-bench-tests ci-doctests ci-clippy-bench ci-fw-clippy ci-fw-link ci-cable-recovery ci-no-fmt"
  fi
  [ "$1" = full ] && [ "$2" != fw ] && s="$s just-test bench-term-golden"
  if [ "$slice" = all ]; then
    echo "$s"
    return
  fi
  local keep=""
  case "$slice" in
    images) keep="nextest venv build-rx size-rx slowcheck-rx build-tx size-tx slowcheck-tx check-source build-tx-stack analyzer-sha tx-stack-analyzer tx-stack-gate build-bringup ci-fw-clippy ci-fw-link ci-cable-recovery ci-no-fmt";;
    extras) keep="nextest venv just-lint ci-bench-tests ci-doctests ci-clippy-bench";;
    companion) keep="companion-tests";;
  esac
  for step in $s; do
    for k in $keep; do
      [ "$step" = "$k" ] && out="$out $step"
    done
  done
  echo "$out"
}
verdict() { # $1: mode, $2: part, $3: slice; status.txt holds only this run's lines (it is truncated at the start)
  local step rc=0
  for step in $(required_steps "$1" "$2" "${3:-all}"); do
    grep -Eq "^$step rc=0( |$)" "$E/status.txt" 2>/dev/null || { echo "gate: $step did not pass (no '$step rc=0' line)" >&2; rc=1; }
  done
  return $rc
}
usage() { echo "usage: gate.sh [--verdict|--steps] base|size|full [--part fw|host|all] [--slice images|extras|companion|all]" >&2; exit 2; }
action=run
case "${1:-}" in --verdict|--steps) action=${1#--}; shift;; esac
mode=${1:-}
case "$mode" in base|size|full) ;; *) usage;; esac
shift
part=all
slice=all
while [ $# -gt 0 ]; do
  case "$1" in
    --part) [ $# -ge 2 ] || usage; part=$2; shift 2;;
    --slice) [ $# -ge 2 ] || usage; slice=$2; shift 2;;
    *) usage;;
  esac
done
case "$part" in fw|host|all) ;; *) usage;; esac
case "$slice" in images|extras|companion|all) ;; *) usage;; esac
[ "$mode" = full ] || [ "$part" = all ] || { echo "gate.sh: --part fw|host needs full" >&2; exit 2; }
[ "$slice" = all ] || { [ "$mode" = full ] && [ "$part" = fw ]; } || { echo "gate.sh: --slice needs full --part fw" >&2; exit 2; }
[ "$action" = steps ] && { required_steps "$mode" "$part" "$slice"; exit 0; }
[ "$action" = verdict ] && { verdict "$mode" "$part" "$slice"; exit $?; }

cd "$W"
export PATH="/root/.cargo/bin:$PATH"
export CARGO_TERM_COLOR=never
export CARGO_TARGET_DIR=/tmp/gate-target
export PYTHONDONTWRITEBYTECODE=1
mkdir -p "$E"
: >"$E/status.txt" # a stale "rc=0" line from an earlier run in this copy must never count
rev=$(head -1 "$W/merge-revision.txt" 2>/dev/null)
[[ "$rev" =~ ^[0-9a-f]{40}$ ]] || { echo "gate: $W/merge-revision.txt must hold the commit under test (40 hex characters) on its first line" >&2; exit 2; }
cp "$W/merge-revision.txt" "$E/"
export FERRITE_COMMIT="${rev:0:7}"
[ "${GATE_BEGIN_ONLY:-}" = 1 ] && exit 0 # the tests stop here: the checks above ran, no build starts
export CARGO_BUILD_JOBS=2 CARGO_INCREMENTAL=0 CARGO_PROFILE_TEST_DEBUG=0
export NEXTEST_TEST_THREADS=2
{
  echo "mode=$mode part=$part slice=$slice date=$(date -u +%Y-%m-%dT%H:%M:%SZ) host_tree=dockrun-copy-no-git"
  sha256sum crates/ferrite-core/src/linkz.rs crates/ferrite-store/src/members.rs \
    crates/ferrite-checks/tests/rules.rs tools/linkz.py
} > "$E/state.txt"
status() { echo "$*" | tee -a "$E/status.txt"; }
# Sum "N passed" from cargo's per-crate "test result:" lines. Empty or unreadable is 0.
count_passed() {
  local s
  s=$(grep -hE '^test result:' "$1" 2>/dev/null | grep -oE '[0-9]+ passed' | awk '{n+=$1} END {print n+0}' || true)
  echo "${s:-0}"
}
# A green command that ran no tests is still a failure. The count is printed on the status line.
finish_counted() { # $1 step, $2 command rc, $3 count, $4 unit word (passed|run)
  local rc=$2
  [ "$rc" -eq 0 ] && [ "$3" -eq 0 ] && rc=1
  status "$1 rc=$rc (${3} ${4})"
}

if [ "$slice" != companion ]; then
  status "== prep start $(date -u +%H:%M:%S) =="
  rustup show active-toolchain >"$E/setup.log" 2>&1
  rustup component add llvm-tools >>"$E/setup.log" 2>&1
  curl -fLsS --retry 3 https://get.nexte.st/0.9.151/linux | tar zxf - -C /root/.cargo/bin >>"$E/setup.log" 2>&1
  cargo nextest --version >>"$E/setup.log" 2>&1; status "nextest rc=$?"
  python3 -m venv /tmp/venv >>"$E/setup.log" 2>&1
  /tmp/venv/bin/pip install -q --disable-pip-version-check -r tools/requirements.txt >>"$E/setup.log" 2>&1
  status "venv rc=$?"
  export PATH="/tmp/venv/bin:$PATH"
  status "== prep done $(date -u +%H:%M:%S) =="
fi

elf="$CARGO_TARGET_DIR/thumbv7em-none-eabihf/release/ferrite"

build_and_size() { # $1: rx|tx
  local f=()
  [[ "$1" == tx ]] && f=(--features tx)
  status "== build $1 start $(date -u +%H:%M:%S) =="
  cargo fw --locked "${f[@]}" >"$E/build-$1.log" 2>&1
  status "build-$1 rc=$?"
  if [ -f "$elf" ]; then
    cp "$elf" "$E/$1.elf" || { status "size-$1 rc=1 (release copy failed)"; return; }
    arm-none-eabi-size --format=berkeley "$elf" >"$E/size-$1.raw" 2>&1
    arm-none-eabi-size -A "$elf" >"$E/sections-$1.txt"
    # The fast-flash audit that tools/mkbtf.sh runs for every image: a hot table or function that landed in the slow
    # flash fails the release build, so it must fail the landing too (Dec 7, 2026: urad950's unnamed sine table did).
    python3 tools/slowcheck.py "$elf" >"$E/slowcheck-$1.log" 2>&1
    status "slowcheck-$1 rc=$? ($(tail -1 "$E/slowcheck-$1.log"))"

    status "== $1 stack build start $(date -u +%H:%M:%S) =="
    # Same flags as the pinned release build (the RUSTFLAGS env overrides the config's
    # target rustflags) plus -Z emit-stack-sizes, as the RAM plan's run-ram-map.sh does.
    RUSTFLAGS="-C link-arg=-Tlink.x -C target-cpu=cortex-m4 -Zlocation-detail=none -Zunstable-options -Cpanic=immediate-abort -C link-arg=--icf=all -C llvm-args=-enable-machine-outliner=never -C llvm-args=-disable-machine-licm -Zmir-opt-level=1 -Z emit-stack-sizes" \
      cargo fw --locked "${f[@]}" >"$E/build-$1-stack.log" 2>&1
    local rc=$?
    status "build-$1-stack rc=$rc"
    if (( rc != 0 )) || ! cp "$elf" "$E/$1-stack.elf"; then
      status "size-$1 rc=1 (stack build unavailable)"
      return
    fi
    python3 tools/lodestone/checks/check.py size --elf "$E/$1.elf" --min-free 2048 \
      --stack-elf "$E/$1-stack.elf" >"$E/size-$1.log" 2>&1
    status "size-$1 rc=$? ($(<"$E/size-$1.log"))"
  else
    status "size-$1 SKIPPED: no elf"
  fi
}

# The Android companion unit tests (companion-inner.sh test: JDK 17 from the image, SDK and Gradle fetched into /tmp).
# Maven Central answers 429 to the Robolectric android-all jars, so Gradle and Robolectric use Google's mirror
# (tools/ci/companion-mirror.gradle for Gradle, ROBOLECTRIC_REPO for the jars). The Codec 2 JNI tests load a host-built
# libcodec2 (no cmake in the image, so gcc builds it) when the app carries its native sources.
companion_tests() {
  local cpp=companion/app/src/main/cpp c2=/tmp/c2 jh d=codec2 rc
  export COMPANION_CACHE="${COMPANION_CACHE:-/tmp/companion-cache}" ROBOLECTRIC_REPO=https://maven-central.storage-download.googleapis.com/maven2
  mkdir -p "$COMPANION_CACHE/gradle/init.d"
  cp tools/ci/companion-mirror.gradle "$COMPANION_CACHE/gradle/init.d/mirror.gradle"
  (
    set -e
    if [ -f "$cpp/CMakeLists.txt" ]; then
      cd "$cpp"; mkdir -p "$c2"
      jh=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
      gcc -shared -fPIC -O2 -ffunction-sections -fdata-sections -Wl,--gc-sections -DCODEC2_MODE_EN_DEFAULT=0 -DCODEC2_MODE_3200_EN=1 \
        -I$d -Wl,--version-script=codec2.map \
        $d/{codec2,codec2_fft,dump,interp,kiss_fft,kiss_fftr,lpc,lsp,mbest,nlp,pack,phase,postfilter,quantise,sine,codebook,codebookd,codebookjmv,codebookge}.c \
        -lm -o "$c2/libcodec2.so"
      gcc -shared -fPIC -O2 -I$d -I"$jh/include" -I"$jh/include/linux" codec2_jni.c -L"$c2" -lcodec2 -lm "-Wl,-rpath,\$ORIGIN" -o "$c2/libcodec2_jni.so"
      cd "$W"
      export LODESTONE_CODEC2_NATIVE_DIR="$c2"
    fi
    bash tools/lodestone/companion-inner.sh test
  ) >"$E/companion.log" 2>&1
  rc=$?
  # lode-gate-test-names: the gradle summary loses the failing test name; save
  # it (class, method, first assertion) plus the small XMLs into evidence.
  if [ "$rc" != 0 ]; then
    python3 tools/lodestone/companion-failures.py \
      --results companion/app/build/test-results/testDebugUnitTest \
      --log "$E/companion.log" --evidence "$E" 2>>"$E/companion.log" || true
  fi
  line=$(grep -h '== unit tests' "$E/companion.log" | tail -1 || true)
  n=$(echo "$line" | grep -oE '[0-9]+ run' | awk '{print $1}' || true)
  # No count, or zero tests, is a failed step even when Gradle itself exits 0.
  if [ "$rc" -eq 0 ] && { [ -z "${n:-}" ] || [ "$n" -eq 0 ]; }; then rc=1; fi
  status "companion-tests rc=$rc (${line:-no unit-test count})"
}

run_images=0; run_extras=0; run_companion=0
[ "$slice" = all ] || [ "$slice" = images ] && run_images=1
[ "$slice" = all ] || [ "$slice" = extras ] && run_extras=1
[ "$slice" = all ] || [ "$slice" = companion ] && run_companion=1

if [[ "$part" != host && "$run_images" = 1 ]]; then
build_and_size rx
build_and_size tx
python3 -I tools/lodestone/checks/check.py source >"$E/source.log" 2>&1
status "check-source rc=$?"
fi

if [[ "$mode" != size && "$part" != host && "$run_images" = 1 ]]; then
  # Canonical 6-counter analyzer (tools/lodestone/analyze_tx_stack.py, sha256 addbd0b8...295d12); audit file kept for base-vs-head diff.
  an=tools/lodestone/analyze_tx_stack.py
  [ -f "$an" ] || echo "gate: $an is missing from the copy" >&2
  echo "addbd0b8e27c1bad86c58b5025811bc3cad1b968f3c8c4049172e20050295d12  $an" | sha256sum -c - >"$E/analyzer-sha.txt" 2>&1
  status "analyzer-sha rc=$?"
  python3 "$an" --audit-file "$E/tx-stack-audit.txt" "$E/tx-stack.elf" >"$E/tx-stack.txt" 2>&1
  status "tx-stack-analyzer rc=$?"
  bad=0
  for c in MISSING_UNBOUNDED REACH_UNRESOLVED_DYN UNJUSTIFIED_CYCLES UNCONVERGED_DATAFLOW UNSUPPORTED_INDIRECT DIRECT_EDGES_PRUNED_BY_CANVAS_SCOPE; do
    v=$(grep -m1 -oE "^ *$c=[0-9]+" "$E/tx-stack.txt" | tr -d " " | cut -d= -f2)
    echo "counter $c=${v:-MISSING}" >>"$E/counters.txt"
    [ "${v:-x}" = 0 ] || bad=1
  done
  m=$(grep -oE "8B-aligned exc frames\):[ ]+[0-9]+ B  \(margin [0-9]+" "$E/tx-stack.txt" | grep -oE "[0-9]+$")
  echo "aligned_margin=${m:-MISSING}" >>"$E/counters.txt"
  [ "${m:-0}" -ge 2048 ] || bad=1
  status "tx-stack-gate rc=$bad (counters+margin>=2048; see counters.txt)"
  status "== bring-up build start $(date -u +%H:%M:%S) =="
  cargo fw-bringup --locked >"$E/build-bringup.log" 2>&1
  bringup_rc=$?
  status "build-bringup rc=$bringup_rc"
  if [[ "$bringup_rc" = 0 ]]; then
    arm-none-eabi-size -A "$elf" >"$E/sections-bringup.txt"
  fi
fi

if [[ "$mode" == full && "$part" != fw ]]; then
  # The python suite measures the RX image, which the fw slices build in other containers: build it here first.
  status "== build rx for the host suite start $(date -u +%H:%M:%S) =="
  cargo fw --locked >"$E/build-rx-host.log" 2>&1
  status "build-rx-host rc=$?"
  status "== just test start $(date -u +%H:%M:%S) =="
  just test >"$E/test.log" 2>&1
  rc=$?
  n=$(grep -E '^ *Summary ' "$E/test.log" | grep -oE '[0-9]+ tests run' | awk '{s+=$1} END {print s+0}' || true)
  finish_counted just-test "$rc" "${n:-0}" "tests run"
  status "== bench terminal golden start $(date -u +%H:%M:%S) =="
  cargo test --locked -p ferrite-app --features bench command_answers_golden >"$E/bench-term-golden.log" 2>&1
  status "bench-term-golden rc=$?"
fi

if [[ "$mode" == full && "$part" != host && "$run_extras" = 1 ]]; then
  status "== just lint start $(date -u +%H:%M:%S) =="
  just lint >"$E/lint.log" 2>&1
  status "just-lint rc=$?"
  # The rest of what ci.yml ran (cargo test also runs doc tests; nextest does not).
  status "== ci extras start $(date -u +%H:%M:%S) =="
  cargo test --locked --features ferrite-app/bench,ferrite-radio/bench,ferrite-sim/bench >"$E/ci-bench-tests.log" 2>&1
  rc=$?
  finish_counted ci-bench-tests "$rc" "$(count_passed "$E/ci-bench-tests.log")" passed
  cargo test --locked --doc >"$E/ci-doctests.log" 2>&1
  rc=$?
  # 0 passed is a real result here (the doc fences are ```text). Cargo's own status is the verdict.
  status "ci-doctests rc=$rc ($(count_passed "$E/ci-doctests.log") passed)"
  cargo clippy --locked --all-targets --features ferrite-app/bench,ferrite-radio/bench,ferrite-sim/bench -- -D warnings >"$E/ci-clippy-bench.log" 2>&1
  status "ci-clippy-bench rc=$?"
fi

if [[ "$mode" == full && "$part" != host && "$run_images" = 1 ]]; then
  fwc=0
  for f in --features=tx --features=tx-bench --features=bench; do
    cargo fw-clippy --locked "$f" -- -D warnings >>"$E/ci-fw-clippy.log" 2>&1 || fwc=1
  done
  status "ci-fw-clippy rc=$fwc"
  # Every shipped feature combination must LINK, not only lint: tx-bench overflowed its flash budget unseen while
  # fw-clippy passed. Before the receive build below, so $elf is still the receive image.
  linkf=0
  for f in --features=tx --features=tx-bench --features=bench; do
    cargo fw --locked "$f" >>"$E/ci-fw-link.log" 2>&1 || linkf=1
  done
  status "ci-fw-link rc=$linkf"
  # The cable recovery report must be in both bench images a radio can be given: it once vanished unseen when the
  # feature it was gated on left tx-bench.
  bash tools/lodestone/test-cable-recovery-bench.sh >"$E/ci-cable-recovery.log" 2>&1
  status "ci-cable-recovery rc=$?"
  # The release image carries no core::fmt (ci.yml's size step). Build the receive image last so $elf is it.
  cargo fw --locked >"$E/ci-no-fmt-build.log" 2>&1 && {
    NM=$(rustc --print sysroot)/lib/rustlib/$(rustc -vV | sed -n 's/host: //p')/bin/llvm-nm
    if [ ! -x "$NM" ] || [ ! -f "$elf" ]; then
      echo "ci-no-fmt: llvm-nm or elf missing" >&2
      false
    else
      "$NM" "$elf" >"$E/ci-no-fmt-nm.txt" 2>&1 && ! grep -q 'core..fmt' "$E/ci-no-fmt-nm.txt"
    fi
  }
  status "ci-no-fmt rc=$?"
fi

if [[ "$mode" == full && "$part" != host && "$run_companion" = 1 ]]; then
  # Gradle stays last in a whole-part run. Its Kotlin caches can match the SSB patch size in the Rust scan.
  status "== companion app tests start $(date -u +%H:%M:%S) =="
  companion_tests
fi

status "== gate.sh done $(date -u +%H:%M:%S) =="

verdict "$mode" "$part" "$slice"
