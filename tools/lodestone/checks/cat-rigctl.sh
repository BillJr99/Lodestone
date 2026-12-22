#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "$0")/../../.." && pwd)
SIM_BIN="${FERRITE_SIM_BIN:-$ROOT/target/debug/ferrite-sim}"
RIGCTL_BIN="${RIGCTL_BIN:-rigctl}"
RIGCTL_LD_LIBRARY_PATH="${RIGCTL_LD_LIBRARY_PATH:-}"
PACKAGED_RIGCTL_BIN="${PACKAGED_RIGCTL_BIN:-}"
LOG_DIR="${CAT_LOG_DIR:-$ROOT/out/cat-rigctl}"
mkdir -p "$LOG_DIR"

for tool in "$RIGCTL_BIN" socat python3 dpkg-query timeout setsid; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "missing required tool: $tool" >&2
        exit 1
    }
done

if [ ! -x "$SIM_BIN" ]; then
    echo "missing executable ferrite-sim at $SIM_BIN" >&2
    exit 1
fi

run_rigctl() {
    local bin=$1
    shift
    if [ -n "$RIGCTL_LD_LIBRARY_PATH" ] && [ "$bin" = "$RIGCTL_BIN" ]; then
        LD_LIBRARY_PATH="$RIGCTL_LD_LIBRARY_PATH${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$bin" "$@"
    else
        "$bin" "$@"
    fi
}

PIDS=()
cleanup() {
    for pid in "${PIDS[@]:-}"; do
        kill -TERM -- "-$pid" 2>/dev/null || kill -TERM "$pid" 2>/dev/null || true
    done
    sleep 0.2
    for pid in "${PIDS[@]:-}"; do
        kill -KILL -- "-$pid" 2>/dev/null || kill -KILL "$pid" 2>/dev/null || true
    done
}
trap cleanup EXIT INT TERM

dpkg-query -W -f='${Package} ${Version}\n' libhamlib-utils socat > "$LOG_DIR/packages.txt"
run_rigctl "$RIGCTL_BIN" --version > "$LOG_DIR/rigctl-version.txt"
run_rigctl "$RIGCTL_BIN" -l | grep -E '^[[:space:]]*1020[[:space:]]' > "$LOG_DIR/rigctl-model-1020.txt"

if [ -n "$PACKAGED_RIGCTL_BIN" ]; then
    "$PACKAGED_RIGCTL_BIN" --version > "$LOG_DIR/packaged-rigctl-version.txt"
    "$PACKAGED_RIGCTL_BIN" -l | grep -E '^[[:space:]]*1020[[:space:]]' > "$LOG_DIR/packaged-rigctl-model-1020.txt"
fi

wait_for_pattern() {
    local file=$1 pattern=$2 limit=${3:-100}
    for _ in $(seq 1 "$limit"); do
        if grep -qE "$pattern" "$file" 2>/dev/null; then
            return 0
        fi
        sleep 0.1
    done
    echo "timed out waiting for pattern '$pattern' in $file" >&2
    cat "$file" >&2 || true
    return 1
}

wait_for_path() {
    local p=$1 limit=${2:-80}
    for _ in $(seq 1 "$limit"); do
        if [ -e "$p" ]; then
            return 0
        fi
        sleep 0.1
    done
    echo "timed out waiting for path $p" >&2
    return 1
}

run_full_rigctl() {
    local pty=$1 out=$2 trace=$3
    timeout 35 env \
        ${RIGCTL_LD_LIBRARY_PATH:+LD_LIBRARY_PATH="$RIGCTL_LD_LIBRARY_PATH${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"} \
        "$RIGCTL_BIN" -vvvvv -m 1020 -r "$pty" -s 9600 \
        f m F 145500000 f M FM 0 m v V VFOB v f V VFOB v V VFOA v f "l" STRENGTH t \
        >"$out" 2>"$trace"
}

verify_full_output() {
    local label=$1 out=$2 trace=$3
    python3 - "$label" "$out" "$trace" <<'PY'
import re, sys

label, out_path, trace_path = sys.argv[1:]
raw_lines = [
    line.strip()
    for line in open(out_path, encoding="utf-8")
    if line.strip() and not line.strip().startswith("Opened rig model")
]
trace = open(trace_path, encoding="utf-8", errors="replace").read()

vals = []
for line in raw_lines:
    if ":" in line:
        vals.append(line.split(":", 1)[1].strip())
    else:
        vals.append(line)

# Expected CLI values in order:
# 0: initial A freq = 146520000
# 1: initial mode = FM
# 2: initial passband (e.g. 9000 / 15000)
# 3: updated A freq after F 145500000 = 145500000
# 4: updated mode after M FM 0 = FM
# 5: updated passband
# 6: initial v = VFOA
# 7: v after V VFOB = VFOB
# 8: f on VFOB = 446000000
# 9: v after second V VFOB = VFOB
# 10: v after V VFOA = VFOA
# 11: f on VFOA = 145500000
# 12: l STRENGTH = signed integer
# 13: t = 0
if len(vals) != 14:
    raise SystemExit(f"{label}: expected 14 output values, got {len(vals)}: {vals} (raw: {raw_lines})")

assert vals[0] == "146520000", f"{label}: initial A freq {vals[0]}"
assert vals[1] == "FM", f"{label}: initial mode {vals[1]}"
assert vals[3] == "145500000", f"{label}: updated A freq {vals[3]}"
assert vals[4] == "FM", f"{label}: updated mode {vals[4]}"
assert vals[6] == "VFOA", f"{label}: initial vfo {vals[6]}"
assert vals[7] == "VFOB", f"{label}: switched vfo {vals[7]}"
assert vals[8] == "446000000", f"{label}: VFOB freq {vals[8]}"
assert vals[9] == "VFOB", f"{label}: idempotent second VFOB {vals[9]}"
assert vals[10] == "VFOA", f"{label}: switched back vfo {vals[10]}"
assert vals[11] == "145500000", f"{label}: VFOA preserved freq {vals[11]}"
int(vals[12])
assert vals[13] == "0", f"{label}: expected idle PTT 0, got {vals[13]}"
assert re.search(r"00\s+55\s+00\s+00\s+bb", trace, re.I), f"{label}: expected Hamlib 00 55 00 00 BB frame in trace"
assert len(re.findall(r"00\s+00\s+00\s+00\s+03", trace, re.I)) >= 4, f"{label}: expected fresh 03 readbacks on wire"
print(f"PASS rigctl {label}: {vals}")
PY
}

# 1. Cable PTY pass with socat hex trace
rm -f "$LOG_DIR/sim-cable.log" "$LOG_DIR/cable-tap.pty" "$LOG_DIR/cable-bytes.log"
setsid "$SIM_BIN" --term-headless 60 --test-cat cable --test-vfo-a 146520000 --test-vfo-b 446000000 > "$LOG_DIR/sim-cable.log" 2>&1 < /dev/null &
SIM_CABLE_PID=$!
PIDS+=("$SIM_CABLE_PID")
wait_for_pattern "$LOG_DIR/sim-cable.log" "^CAT_READY port=cable "
SIM_PTY=$(awk '/^CAT_READY port=cable /{for(i=1;i<=NF;i++) if($i~/^pty=/){sub(/^pty=/,"",$i); print $i; exit}}' "$LOG_DIR/sim-cable.log")
test -n "$SIM_PTY"

setsid socat -x "PTY,link=$LOG_DIR/cable-tap.pty,raw,echo=0" "OPEN:$SIM_PTY,raw,echo=0" > /dev/null 2> "$LOG_DIR/cable-bytes.log" < /dev/null &
SOCAT_CABLE_PID=$!
PIDS+=("$SOCAT_CABLE_PID")
wait_for_path "$LOG_DIR/cable-tap.pty"

run_full_rigctl "$LOG_DIR/cable-tap.pty" "$LOG_DIR/cable-rigctl.out" "$LOG_DIR/cable-rigctl.trace"
verify_full_output cable "$LOG_DIR/cable-rigctl.out" "$LOG_DIR/cable-rigctl.trace"

kill -TERM -- "-$SOCAT_CABLE_PID" 2>/dev/null || true
kill -TERM -- "-$SIM_CABLE_PID" 2>/dev/null || true
sleep 0.2

# 2. Bluetooth TCP bridged to PTY pass
BT_PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
rm -f "$LOG_DIR/sim-bt.log" "$LOG_DIR/bt-tap.pty" "$LOG_DIR/bt-bytes.log"
setsid "$SIM_BIN" --term-headless 60 --bt-tcp "$BT_PORT" --test-cat bt --test-vfo-a 146520000 --test-vfo-b 446000000 > "$LOG_DIR/sim-bt.log" 2>&1 < /dev/null &
SIM_BT_PID=$!
PIDS+=("$SIM_BT_PID")
wait_for_pattern "$LOG_DIR/sim-bt.log" "^CAT_READY port=bt "

setsid socat -x "PTY,link=$LOG_DIR/bt-tap.pty,raw,echo=0" "TCP:127.0.0.1:$BT_PORT,nodelay" > /dev/null 2> "$LOG_DIR/bt-bytes.log" < /dev/null &
SOCAT_BT_PID=$!
PIDS+=("$SOCAT_BT_PID")
wait_for_path "$LOG_DIR/bt-tap.pty"

run_full_rigctl "$LOG_DIR/bt-tap.pty" "$LOG_DIR/bt-rigctl.out" "$LOG_DIR/bt-rigctl.trace"
verify_full_output bt "$LOG_DIR/bt-rigctl.out" "$LOG_DIR/bt-rigctl.trace"

kill -TERM -- "-$SOCAT_BT_PID" 2>/dev/null || true
kill -TERM -- "-$SIM_BT_PID" 2>/dev/null || true
sleep 0.2

# 3. Optional packaged rigctl comparator (documents 4.5.5 00 54 vs 00 55 VFO probe divergence)
if [ -n "$PACKAGED_RIGCTL_BIN" ]; then
    rm -f "$LOG_DIR/sim-pkg.log" "$LOG_DIR/pkg-tap.pty" "$LOG_DIR/pkg-bytes.log"
    setsid "$SIM_BIN" --term-headless 60 --test-cat cable --test-vfo-a 146520000 --test-vfo-b 446000000 > "$LOG_DIR/sim-pkg.log" 2>&1 < /dev/null &
    SIM_PKG_PID=$!
    PIDS+=("$SIM_PKG_PID")
    wait_for_pattern "$LOG_DIR/sim-pkg.log" "^CAT_READY port=cable "
    PKG_SIM_PTY=$(awk '/^CAT_READY port=cable /{for(i=1;i<=NF;i++) if($i~/^pty=/){sub(/^pty=/,"",$i); print $i; exit}}' "$LOG_DIR/sim-pkg.log")

    setsid socat -x "PTY,link=$LOG_DIR/pkg-tap.pty,raw,echo=0" "OPEN:$PKG_SIM_PTY,raw,echo=0" > /dev/null 2> "$LOG_DIR/pkg-bytes.log" < /dev/null &
    SOCAT_PKG_PID=$!
    PIDS+=("$SOCAT_PKG_PID")
    wait_for_path "$LOG_DIR/pkg-tap.pty"

    timeout 35 "$PACKAGED_RIGCTL_BIN" -vvvvv -m 1020 -r "$LOG_DIR/pkg-tap.pty" -s 9600 \
        f m F 145500000 f M FM 0 m "l" STRENGTH t \
        >"$LOG_DIR/packaged-455-rigctl.out" 2>"$LOG_DIR/packaged-455-rigctl.trace"

    python3 - "$LOG_DIR/packaged-455-rigctl.out" "$LOG_DIR/packaged-455-rigctl.trace" <<'PY'
import re, sys
out_path, trace_path = sys.argv[1:]
vals = [
    line.strip()
    for line in open(out_path, encoding="utf-8")
    if line.strip() and not line.strip().startswith("Opened rig model")
]
trace = open(trace_path, encoding="utf-8", errors="replace").read()
assert len(vals) == 8, f"packaged 4.5.5 expected 8 lines, got {len(vals)}: {vals}"
assert vals[0] == "146520000" and vals[1] == "FM" and vals[3] == "145500000" and vals[4] == "FM" and vals[7] == "0", vals
int(vals[6])
assert re.search(r"00\s+54\s+00\s+00\s+bb", trace, re.I), "expected 4.5.5 00 54 00 00 bb divergence in trace"
print(f"PASS packaged rigctl (f/m/F/M/STRENGTH/t) + documented 00 54 BB divergence: {vals}")
PY

    kill -TERM -- "-$SOCAT_PKG_PID" 2>/dev/null || true
    kill -TERM -- "-$SIM_PKG_PID" 2>/dev/null || true
    sleep 0.2
fi

# 4. Standalone raw byte fixture covering all supported and rejected frames directly
rm -f "$LOG_DIR/sim-raw.log"
setsid "$SIM_BIN" --term-headless 30 --test-cat cable --test-vfo-a 146520000 --test-vfo-b 446000000 > "$LOG_DIR/sim-raw.log" 2>&1 < /dev/null &
SIM_RAW_PID=$!
PIDS+=("$SIM_RAW_PID")
wait_for_pattern "$LOG_DIR/sim-raw.log" "^CAT_READY port=cable "
RAW_PTY=$(awk '/^CAT_READY port=cable /{for(i=1;i<=NF;i++) if($i~/^pty=/){sub(/^pty=/,"",$i); print $i; exit}}' "$LOG_DIR/sim-raw.log")

python3 - "$RAW_PTY" "$LOG_DIR/raw-fixture.log" <<'PY'
import os, select, sys, termios, time

pty_path, log_path = sys.argv[1:]
fd = os.open(pty_path, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
attrs = termios.tcgetattr(fd)
# Raw 8N2 at 9600
attrs[0] &= ~(termios.IGNBRK | termios.BRKINT | termios.PARMRK | termios.ISTRIP | termios.INLCR | termios.IGNCR | termios.ICRNL | termios.IXON)
attrs[1] &= ~termios.OPOST
attrs[2] &= ~(termios.CSIZE | termios.PARENB)
attrs[2] |= termios.CS8 | termios.CSTOPB
attrs[3] &= ~(termios.ECHO | termios.ECHONL | termios.ICANON | termios.ISIG | termios.IEXTEN)
termios.tcsetattr(fd, termios.TCSANOW, attrs)

def xfer(tx_bytes, expected_len, idle_wait=0.25):
    os.write(fd, tx_bytes)
    buf = bytearray()
    deadline = time.monotonic() + (1.5 if expected_len > 0 else idle_wait)
    while len(buf) < expected_len or (expected_len == 0 and time.monotonic() < deadline):
        rem = deadline - time.monotonic()
        if rem <= 0:
            break
        r, _, _ = select.select([fd], [], [], min(rem, 0.05))
        if r:
            chunk = os.read(fd, 64)
            if chunk:
                buf.extend(chunk)
    return bytes(buf)

log = []
cases = [
    ("set_145_500_fm", bytes.fromhex("1455000001"), bytes.fromhex("00")),
    ("get_vfo_a",      bytes.fromhex("0000000003"), bytes.fromhex("1455000008")),
    ("synth_vfo_a",    bytes.fromhex("00550000BB"), bytes.fromhex("0000")),
    ("toggle_to_b",    bytes.fromhex("0000000081"), bytes.fromhex("00")),
    ("synth_vfo_b",    bytes.fromhex("00550000BB"), bytes.fromhex("0100")),
    ("get_vfo_b",      bytes.fromhex("0000000003"), bytes.fromhex("4460000008")),
    ("toggle_to_a",    bytes.fromhex("0000000081"), bytes.fromhex("00")),
    ("ptt_on_deny",    bytes.fromhex("0000000008"), b""),
    ("ptt_off_deny",   bytes.fromhex("0000000088"), b""),
    ("tx_idle_check",  bytes.fromhex("00000000F7"), bytes.fromhex("FF")),
    ("legacy_54_deny", bytes.fromhex("00540000BB"), b""),
    ("other_bb_deny",  bytes.fromhex("00560000BB"), b""),
    ("bad_bcd_nack",   bytes.fromhex("1A55000001"), bytes.fromhex("F0")),
    ("bad_mode_nack",  bytes.fromhex("0100000007"), bytes.fromhex("F0")),
    ("tx_still_idle",  bytes.fromhex("00000000F7"), bytes.fromhex("FF")),
]
for name, tx, want in cases:
    rx = xfer(tx, len(want))
    log.append(f"{name}: TX={tx.hex(' ')} RX={rx.hex(' ')} WANT={want.hex(' ')}")
    assert rx == want, f"{name}: got {rx.hex(' ')}, expected {want.hex(' ')}"

rx_stat = xfer(bytes.fromhex("00000000E7"), 1)
assert len(rx_stat) == 1
log.append(f"rx_status: TX=00 00 00 00 e7 RX={rx_stat.hex(' ')}")

os.close(fd)
with open(log_path, "w", encoding="utf-8") as f:
    f.write("\n".join(log) + "\n")
print(f"PASS raw fixture ({len(cases) + 1} frames)")
PY
