#!/usr/bin/env python3
"""Extract the real packet functions from firmware/src/tasks/aprs.rs and the UI packet block
from firmware/src/tasks/ui.rs, unchanged, into a test module.

This is deliberately not a copy of the logic. The generated file is rebuilt on every compile from
the production sources: the markers below stop the build if they no longer contain exactly the
patched guard shape, and every brace-matched block is lifted verbatim. Only the surrounding types
and glue are written here.

Usage: generate.py <output.rs>
"""
from pathlib import Path
import sys

REPO = Path(__file__).resolve().parents[3]
SOURCE = REPO / "firmware" / "src" / "tasks" / "aprs.rs"
SOURCE_UI = REPO / "firmware" / "src" / "tasks" / "ui.rs"


def block(text: str, start: int, arm: bool) -> str:
    """The `{ ... }` block beginning at or after `start`, braces matched, literals and comments skipped."""
    if arm:
        arrow = text.index("=>", start)
        i = text.index("{", arrow + 2)
    else:
        i = text.index("{", start)
    depth = 0
    while i < len(text):
        c = text[i]
        if c == '"':
            i += 1
            while i < len(text):
                if text[i] == "\\":
                    i += 2
                    continue
                if text[i] == '"':
                    break
                i += 1
        elif c == "'":
            if text.startswith("'\\", i):
                i += 4            # '\x'
            elif i + 2 < len(text) and text[i + 2] == "'":
                i += 3             # 'x'
            else:
                i += 1             # a lifetime
        elif text.startswith("//", i):
            j = text.find("\n", i)
            i = len(text) if j < 0 else j
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            i = len(text) if j < 0 else j + 2
        elif c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return text[start : i + 1]
        i += 1
    raise SystemExit(f"unbalanced block from offset {start} in {SOURCE}")


def extract(text: str, anchor: str, what: str) -> str:
    if text.count(anchor) != 1:
        raise SystemExit(
            f"{SOURCE}: expected exactly one {what!r}, found {text.count(anchor)}. "
            "Check the packet guard and extraction markers."
        )
    return block(text, text.index(anchor), "=>" in anchor)


def extract_ui(text: str) -> str:
    """The M5 slice 3 packet block from ui.rs, verbatim, up to the `if house` that follows it."""
    start_anchor = "            // M5 slice 3: the packet terminal's session."
    end_anchor = "            if house {"
    if text.count(start_anchor) != 1 or text.count(end_anchor) < 1:
        raise SystemExit(f"{SOURCE_UI}: M5 slice 3 packet block anchors not found")
    start = text.index(start_anchor)
    end = text.index(end_anchor, start)
    return text[start:end].rstrip() + "\n"


def main() -> None:
    out = Path(sys.argv[1])
    src = SOURCE.read_text()
    ui = extract_ui(SOURCE_UI.read_text())

    packet_keyed = extract(src, "    pub fn packet_keyed(&mut self) -> bool {", "packet_keyed")
    packet_take = extract(
        src,
        "    pub fn packet_take(&mut self, app: &mut App, store: &Store, live: &LiveAll, now_ms: u32) -> bool {",
        "packet_take",
    )
    clearing = extract(src, "            &Tx::Clearing { what } => {", "Clearing arm")
    keying = extract(src, "            &Tx::Keying { at_ms, what, refusals } => {", "Keying arm")
    playing = extract(src, "            Tx::Playing { at_ms } => {", "Playing arm")
    random_fn = extract(src, "    fn random(&mut self) -> u8 {", "random")

    lifted = "\n".join([packet_keyed, packet_take, clearing, keying, playing, random_fn])
    if "packet_held" in lifted:
        raise SystemExit(f"{SOURCE}: extracted text still mentions packet_held")
    if "self.packet_keyed || !matches!(self.tx, Tx::Idle) || app.tx_busy()" not in packet_take:
        raise SystemExit(f"{SOURCE}: packet_take is not the guarded form")
    if "self.packet_keyed = true" not in clearing:
        raise SystemExit(f"{SOURCE}: the Clearing arm no longer sets packet_keyed on GiveUp")
    if "self.packet_keyed = true" not in keying:
        raise SystemExit(f"{SOURCE}: the Keying arm no longer sets packet_keyed on a confirmed key-up")
    for marker in ["aprs.packet_take(", "app.packet_open()", "app.packet_taken()"]:
        if marker not in ui:
            raise SystemExit(f"{SOURCE_UI}: the packet block no longer contains {marker!r}")

    shim = r'''use core::mem;
use core::sync::atomic::{AtomicU32, Ordering};
pub use ferrite_app::aprs_live::{Clear, ClearWait, Sending, CLEAR_WAIT_MS};

pub const FRAME_MAX: usize = 328;
pub const SLOT_C: u8 = 2;
pub const KEY_WAIT_MS: u32 = 1_500;
pub const PLAY_WAIT_MS: u32 = 6_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Tx {
    Idle,
    Clearing { what: &'static str },
    Keying { at_ms: u32, what: &'static str, refusals: u8 },
    Playing { at_ms: u32 },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Frame {
    pub digi_id: u8,
    pub len: u16,
    pub txdelay_10ms: u8,
    pub txtail_10ms: u8,
    pub fx25: u8,
    pub level: u8,
    pub b: [u8; FRAME_MAX],
}

impl Default for Frame {
    fn default() -> Self {
        Self { digi_id:0, len:0, txdelay_10ms:0, txtail_10ms:0, fx25:0, level:1, b:[0; FRAME_MAX] }
    }
}
impl Extra {
    fn changed(&mut self) {}
    fn kiss_sent(&mut self) {}
}
// ---- types and glue the extracted firmware code calls; no behaviour under test ----
#[derive(Clone, Copy, Debug, Default)]
pub struct Slot {
    pub carrier: bool,
    pub freq: u64,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct TxLive {
    pub keyed: bool,
    pub slot: u8,
    pub refused: bool,
    pub refusals: u8,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct LiveAll {
    pub slots: [Slot; 8],
    pub tx: TxLive,
}

pub struct Buf<const N: usize> {
    b: [u8; N],
    len: usize,
}

impl<const N: usize> Buf<N> {
    pub fn new() -> Self {
        Buf { b: [0; N], len: 0 }
    }
    pub fn push(&mut self, bytes: &[u8]) {
        for &b in bytes {
            if self.len < N {
                self.b[self.len] = b;
                self.len += 1;
            }
        }
    }
    pub fn as_bytes(&self) -> &[u8] {
        &self.b[..self.len]
    }
}

pub struct Event;

pub fn log_event(_freq: u64, _name: &[u8], _text: &[u8]) -> Event {
    Event
}

pub struct Refusal;

pub struct Cfg {
    pub power: u8,
}

impl Cfg {
    pub fn txdelay_10ms(&self) -> u8 {
        30
    }
}

#[derive(Default)]
pub struct AprsExtra {
    pub sent: u32,
}

impl AprsExtra {
    pub fn beacon_sent(&mut self, _now_s: u32) {
        self.sent += 1;
    }
    pub fn changed(&mut self) {}
    pub fn kiss_sent(&mut self) {
        self.sent += 1;
    }
}

pub struct Extra {
    pub cfg: Cfg,
    pub aprs: AprsExtra,
}

impl Extra {
    pub fn cfg(&self) -> &Cfg {
        &self.cfg
    }
}

pub struct Store {
    pub extra: Extra,
    /// Counts `log` calls, so a test can see that a refusal is logged on every attempt.
    pub logs: core::cell::Cell<u32>,
}

impl Store {
    pub fn new(extra: Extra) -> Self {
        Store { extra, logs: core::cell::Cell::new(0) }
    }
    pub fn log(&self, _event: &Event) {
        self.logs.set(self.logs.get() + 1);
    }
}

pub struct KissStub;

impl KissStub {
    pub fn note_refused(&mut self) {}
}

pub struct AfskTx;

impl AfskTx {
    pub fn signal(&self, _frame: Frame) {}
}

pub struct AfskDone;

impl AfskDone {
    pub fn reset(&self) {}
    pub fn try_take(&self) -> Option<()> {
        None
    }
}

pub struct App {
    pub engine_open: bool,
    pub handed_off: bool,
    pub packet_frame: Option<([u8; 128], usize)>,
    pub busy: bool,
    pub key_ok: bool,
}

impl App {
    pub const ARISS_FREQ: u64 = 145_825_000;
    /// Mirrors the engine: `packet_take` copies the offered frame but leaves it offered until
    /// `packet_taken` (`Engine::take_frame`) clears it.
    pub fn packet_take(&mut self) -> Option<([u8; 128], usize)> {
        self.handed_off = self.packet_frame.is_some();
        self.packet_frame
    }
    pub fn packet_handed_off(&self) -> bool {
        self.engine_open && self.handed_off
    }
    pub fn packet_taken(&mut self) {
        self.handed_off = false;
        self.packet_frame = None;
    }
    pub fn packet_open(&self) -> bool {
        self.engine_open
    }
    pub fn tx_busy(&self) -> bool {
        self.busy
    }
    pub fn c_freq(&self) -> u64 {
        0
    }
    pub fn aprs_freq(&self) -> u64 {
        0
    }
}

pub mod transmit {
    use super::*;

    pub fn data_key(app: &mut App, _slot: u8, _power: u8, _what: &[u8]) -> bool {
        app.key_ok
    }
    pub fn data_unkey(_app: &mut App, _slot: u8) {}
    pub fn not_sent(_app: &mut App, _what: &[u8], _why: &[u8]) {}
    pub fn data_refused(live: &TxLive, at_key: u8) -> Option<Refusal> {
        if live.refused && live.refusals != at_key {
            Some(Refusal)
        } else {
            None
        }
    }
    pub fn short_resident(_refusal: Refusal) -> &'static str {
        "refused"
    }
}

pub static AFSK_TX: AfskTx = AfskTx;
pub static AFSK_DONE: AfskDone = AfskDone;

pub struct Aprs {
    pub tx: Tx,
    pub frame: Frame,
    pub packet_keyed: bool,
    pub clear: ClearWait,
    pub seed: u32,
    pub kiss: KissStub,
}

impl Aprs {
    pub fn fresh(seed: u32) -> Self {
        Aprs {
            tx: Tx::Idle,
            frame: Frame::default(),
            packet_keyed: false,
            clear: ClearWait::default(),
            seed,
            kiss: KissStub,
        }
    }

@@PACKET_KEYED@@

@@PACKET_TAKE@@

@@RANDOM@@

    /// The extracted Clearing/Keying/Playing arms, verbatim, driven as the firmware drives them.
    pub fn drive(&mut self, app: &mut App, store: &Store, live: &LiveAll, extra: &mut Extra, now_ms: u32, now_s: u32) {
        match &self.tx {
@@CLEARING@@
@@KEYING@@
@@PLAYING@@
            _ => {}
        }
    }
}

pub struct DecodeStub;

impl DecodeStub {
    pub fn poll(&mut self, _app: &mut App) {}
}

static NOW_MS: AtomicU32 = AtomicU32::new(0);

fn now_ms() -> u32 {
    NOW_MS.load(Ordering::Relaxed)
}

/// The real M5 slice 3 packet block from ui.rs, verbatim, with the locals it reads supplied here.
pub fn ui_packet_turn(aprs: &mut Aprs, mut app: &mut App, store: &Store, live: LiveAll, at: u32, house: bool) {
    let mut decode = DecodeStub;
    NOW_MS.store(at, Ordering::Relaxed);
@@UI_BLOCK@@
}
'''

    shim = (
        shim.replace("@@PACKET_KEYED@@", packet_keyed)
        .replace("@@PACKET_TAKE@@", packet_take)
        .replace("@@RANDOM@@", random_fn)
        .replace("@@CLEARING@@", clearing)
        .replace("@@KEYING@@", keying)
        .replace("@@PLAYING@@", playing)
        .replace("@@UI_BLOCK@@", ui)
    )
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(shim)


if __name__ == "__main__":
    main()
