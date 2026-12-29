//! Host-only packet engine (M5 slice 2, PLAN.md section 3.1): owns a `uaprs` connected-mode
//! [`Session`], a fixed scrollback ring and a line builder, so the APRS task can later move bytes
//! only (heard frame in, engine frame out). No heap beyond fixed caps; no TX path of its own.

use uaprs::ax25::Address;
use uaprs::conn::Session;
#[cfg(target_os = "none")]
use core::cell::UnsafeCell;
#[cfg(target_os = "none")]
use core::mem::MaybeUninit;
#[cfg(target_os = "none")]
use core::sync::atomic::{AtomicBool, Ordering};

/// Wire scratch for one serialized frame (2 addresses + 2 digis + control/PID + 64 B info).
pub const WIRE_MAX: usize = 128;
/// Line builder cap: one typed line at a time.
pub const LINE_MAX: usize = 128;
/// Scrollback: one byte ring, oldest bytes overwritten when full. Fixed, never grows. The screen's pane fits five
/// lines and one more of slack, so the copy the App holds is the lines it can draw and the whole session history
/// stays in the engine's own ring.
pub const SCROLL_BYTES: usize = 5 * LINE_MAX + LINE_MAX;
/// The packet terminal's shortcut lines are up to this long (PLAN 2.1.4), and its five remembered targets are
/// 10 bytes each; the store keeps both in the APRS record, not the settings record.
pub const SHORTCUT_LEN: usize = 16;
pub const TARGET_LEN: usize = 10;

/// What the engine last heard or did, for the future screen/adapter to poll.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EngineState {
    Disconnected,
    Dialing,
    Connected,
    Releasing,
}

/// A uaprs Session plus the text buffers the Packet screen will show.
pub struct Engine {
    session: Session,
    /// The peer the session was opened to, kept for the screen's header (the session's own copy is private).
    theirs: Address,
    scroll: [u8; SCROLL_BYTES],
    scroll_len: usize,
    scroll_head: usize,
    line: [u8; LINE_MAX],
    line_len: usize,
    now_ms: u32,
    outbound: [u8; WIRE_MAX],
    outbound_len: usize,
    /// Only this exact offer can consume the radio task's single pending confirmation.
    pub(crate) handed_off: bool,
    connected: bool,
    /// Transcript lines dropped past the ring's cap, for the screen's counter.
    dropped: u32,
}

/// Append bytes to the scrollback ring, overwriting the oldest when full.
fn push_scroll(scroll: &mut [u8; SCROLL_BYTES], len: &mut usize, head: &mut usize, data: &[u8]) -> u32 {
    let mut dropped = 0;
    // Count the lines lost, not the bytes: the ring holds whole bytes, and the screen says "N dropped" for
    // lines the user can no longer read.
    let mut lost = data.len();
    for &b in data {
        scroll[*head] = b;
        *head = (*head + 1) % SCROLL_BYTES;
        if *len < SCROLL_BYTES {
            *len += 1;
            lost -= usize::from(lost > 0);
        }
    }
    if lost > 0 {
        let ends = data.iter().filter(|&&c| c == b'\n' || c == b'\r').count();
        dropped += ends.max(1) as u32;
    }
    dropped
}

/// Drain pending Session events into the ring and outbound buffer. Returns
/// the next frame length written into `outbound`, or None. A frame that does
/// not fit `outbound` is dropped and draining continues (M1).
fn drain(
    session: &mut Session,
    scroll: &mut [u8; SCROLL_BYTES],
    scroll_len: &mut usize,
    scroll_head: &mut usize,
    connected: &mut bool,
    outbound: &mut [u8],
    dropped: &mut u32,
) -> Option<usize> {
    // The first frame the session offers is written to `outbound` and returned; events before it (received
    // data, link notices) are handled on the way, so a frame waiting to be keyed never stops the session's
    // received side from draining.
    loop {
        match session.poll() {
            Some(uaprs::conn::Event::SendBytes(f)) => match f.write(outbound) {
                Some(len) => return Some(len),
                None => continue,
            },
            Some(uaprs::conn::Event::Data(data)) => {
                *dropped += push_scroll(scroll, scroll_len, scroll_head, data);
            }
            Some(uaprs::conn::Event::Connected) => {
                *connected = true;
            }
            Some(uaprs::conn::Event::Reset { .. }) => {
                *connected = true;
            }
            Some(uaprs::conn::Event::Disconnected(_)) => {
                *connected = false;
            }
            None => return None,
        }
    }
}

/// The radio's one engine, as a `&'static mut` out of the App's RAM (the ceiling is 2.3 KB and the engine is about
/// 2 KB), like `cw` and `tracking`.
///
/// `cortex_m::singleton!` answers `Some` only once per boot, so a second session after BACK would be refused until
/// a reset. The engine therefore lives in one static slot and is *reinitialised* for each session:
/// [`PACKET_SLOT`] is the App's "a session is open" flag (`true` while free), and [`engine_free`] puts the slot
/// back for the next session. The UI task is the only writer, and it drops the `&'static mut` before freeing.
#[cfg(target_os = "none")]
pub static PACKET_SLOT: AtomicBool = AtomicBool::new(true);

// A static must be `Sync`. The slot is [`PACKET_SLOT`]: only the App's `&'static mut` reaches this storage, and
// the UI task, which holds that reference, is the only writer (the `singleton!` the firmware uses for `cw` and
// `tracking` is the same promise in the macro's own wrapper).
#[cfg(target_os = "none")]
struct PacketEngineSlot(UnsafeCell<MaybeUninit<Engine>>);
#[cfg(target_os = "none")]
unsafe impl Sync for PacketEngineSlot {}

/// The engine's storage: written by [`singleton`], read through the `&'static mut` the App holds.
#[cfg(target_os = "none")]
static PACKET_ENGINE: PacketEngineSlot = PacketEngineSlot(UnsafeCell::new(MaybeUninit::uninit()));

#[cfg(target_os = "none")]
pub fn singleton(ours: Address, theirs: Address) -> Option<&'static mut Engine> {
    if !PACKET_SLOT.swap(false, Ordering::Relaxed) {
        return None; // a session is open: refuse rather than replace it under the screen
    }
    // SAFETY: PACKET_SLOT says the App holds no engine now, so no other reference to this storage is live; the
    // write happens-before the reference this returns is published to the App.
    let at = unsafe { (*PACKET_ENGINE.0.get()).as_mut_ptr() };
    unsafe { at.write(Engine::new(ours, theirs)) };
    // SAFETY: `at` is the address of the static storage, which outlives the boot.
    Some(unsafe { &mut *at })
}

/// The radio's engine slot is free again: the session was released and the App dropped its engine. The next
/// session reinitialises the same storage.
#[cfg(target_os = "none")]
pub fn engine_free() {
    PACKET_SLOT.store(true, Ordering::Relaxed);
}

impl Engine {
    pub fn new(ours: Address, theirs: Address) -> Self {
        Self {
            theirs,
            session: Session::new(ours, theirs),
            scroll: [0; SCROLL_BYTES],
            scroll_len: 0,
            scroll_head: 0,
            line: [0; LINE_MAX],
            line_len: 0,
            now_ms: 0,
            outbound: [0; WIRE_MAX],
            outbound_len: 0,
            handed_off: false,
            connected: false,
            dropped: 0,
        }
    }

    /// How many SABM or poll attempts have gone unanswered (the screen shows `try n/6`). The session's own
    /// `tries_left` counts down from N2, so the tries so far are `MAX_RETRIES - tries_left`.
    /// The session's peer, as `CALL-SSID` (the screen's header and the App's state both need it).
    pub fn peer(&self) -> Address {
        self.theirs
    }

    pub fn tries(&self) -> u8 {
        uaprs::conn::MAX_RETRIES.saturating_sub(self.session.tries_left)
    }

    /// The state as the screen and the store read it.
    pub fn state(&self) -> EngineState {
        match self.session.state() {
            uaprs::conn::State::Disconnected => EngineState::Disconnected,
            uaprs::conn::State::AwaitingConnection => EngineState::Dialing,
            uaprs::conn::State::Connected => EngineState::Connected,
            uaprs::conn::State::AwaitingRelease => EngineState::Releasing,
        }
    }

    pub fn is_connected(&self) -> bool {
        self.connected
    }

    /// Start connecting (SABM on the next poll). No-op unless disconnected.
    pub fn connect(&mut self, now_ms: u32) {
        self.now_ms = now_ms;
        self.session.connect(now_ms);
    }

    /// Release the link (DISC on the wire): the peer stops calling and the session ends. The App keeps the engine
    /// until the session reaches [`EngineState::Disconnected`], so the DISC is not lost with it, then drops it
    /// ([`App::packet_tick`](crate::packet_ui::App::packet_tick)) and the next session can open.
    pub fn disconnect(&mut self, now_ms: u32) {
        self.now_ms = now_ms;
        self.session.disconnect(now_ms);
    }

    /// Queue one line for sending. Returns false when disconnected, busy, or too long.
    /// On success the line builder is cleared, so further typing starts a fresh line.
    pub fn send_line(&mut self, bytes: &[u8]) -> bool {
        if bytes.len() > LINE_MAX {
            return false;
        }
        match self.session.send(bytes, self.now_ms) {
            Ok(()) => {
                self.line_len = 0;
                true
            }
            Err(_) => false,
        }
    }

    /// Feed one heard frame (without FCS) into the session.
    pub fn on_heard(&mut self, frame: &[u8], now_ms: u32) {
        self.now_ms = now_ms;
        self.session.feed(frame, now_ms);
    }

    /// Drive timers and serialise the next outbound frame, if any.
    ///
    /// The session is drained every turn, including while a frame waits for the radio task
    /// ([`Self::take_frame`]), so received data still reaches the scrollback and the session's own acks still
    /// queue: a held frame never freezes the link. `outbound` holds one frame, so a frame the session offers
    /// later replaces one the caller has not taken yet; the caller takes the frame once, hands it to the radio
    /// task, and only the task's answer (`Self::take_frame`) frees the slot for the next.
    pub fn poll(&mut self, now_ms: u32) -> Option<usize> {
        self.now_ms = now_ms;
        self.session.tick(now_ms);
        let len = drain(
            &mut self.session,
            &mut self.scroll,
            &mut self.scroll_len,
            &mut self.scroll_head,
            &mut self.connected,
            &mut self.outbound,
            &mut self.dropped,
        );
        // A new frame replaces the offered one; with none, the offered frame stays on the wire until
        // [`Self::take_frame`], so a frame never disappears while it waits for the radio task.
        if let Some(len) = len {
            self.outbound_len = len;
            self.handed_off = false;
        }
        Some(self.outbound_len).filter(|&n| n > 0)
    }

    /// The frame on the wire, until the radio task takes it.
    pub fn outbound(&self) -> &[u8] {
        &self.outbound[..self.outbound_len]
    }

    /// The radio task took or dropped the offered frame: the engine builds the next one.
    pub fn take_frame(&mut self) {
        self.outbound_len = 0;
        self.handed_off = false;
    }

    /// The line being built (typing appends here; a successful send clears it).
    pub fn line(&self) -> &[u8] {
        &self.line[..self.line_len]
    }

    /// Append typed bytes to the line builder (capped at LINE_MAX).
    pub fn type_bytes(&mut self, bytes: &[u8]) {
        let room = LINE_MAX - self.line_len;
        let take = bytes.len().min(room);
        self.line[self.line_len..self.line_len + take].copy_from_slice(&bytes[..take]);
        self.line_len += take;
    }

    pub fn clear_line(&mut self) {
        self.line_len = 0;
    }

    /// Transcript bytes dropped past the ring's cap since the session opened.
    pub fn dropped_lines(&self) -> u32 {
        self.dropped
    }

    pub fn scroll_len(&self) -> usize {
        self.scroll_len
    }

    /// Copy scrollback bytes oldest-to-newest into `out`; returns bytes copied.
    pub fn scrollback(&self, out: &mut [u8]) -> usize {
        let n = self.scroll_len.min(out.len());
        let start = (self.scroll_head + SCROLL_BYTES - self.scroll_len) % SCROLL_BYTES;
        for i in 0..n {
            out[i] = self.scroll[(start + i) % SCROLL_BYTES];
        }
        n
    }

}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;
    use uaprs::conn::Event;

    fn addr(t: &[u8]) -> Address {
        Address::from_text(t).unwrap()
    }

    fn pair() -> (Engine, Session) {
        let a = addr(b"N0CALL-1");
        let b = addr(b"K1ABC-2");
        (Engine::new(a, b), Session::new(b, a))
    }

    /// Move frames both ways once. Peer Data events are appended to `got`.
    fn drive_step(eng: &mut Engine, peer: &mut Session, now: u32, got: &mut Vec<u8>) -> bool {
        let mut moved = false;
        if let Some(len) = eng.poll(now) {
            // The caller owns the frame once: read it, hand it over, and say it was keyed.
            let buf = eng.outbound().to_vec();
            eng.take_frame();
            peer.feed(&buf[..len], now);
            moved = true;
        }
        while let Some(ev) = peer.poll() {
            match ev {
                Event::SendBytes(f) => {
                    let mut buf = [0u8; WIRE_MAX];
                    let n = f.write(&mut buf).unwrap();
                    eng.on_heard(&buf[..n], now);
                    moved = true;
                }
                Event::Data(d) => got.extend_from_slice(d),
                Event::Connected | Event::Reset { .. } | Event::Disconnected(_) => {}
            }
        }
        moved
    }

    fn drive(eng: &mut Engine, peer: &mut Session, now: &mut u32, got: &mut Vec<u8>, rounds: usize) {
        for _ in 0..rounds {
            *now += 10;
            if !drive_step(eng, peer, *now, got) {
                break;
            }
        }
    }


    #[test]
    fn engine_connects_to_loopback_peer() {
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut sink: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut sink, 20);
        assert_eq!(eng.state(), EngineState::Connected);
        assert!(eng.is_connected());
        assert_eq!(peer.state(), uaprs::conn::State::Connected);
    }

    #[test]
    fn engine_sends_line_and_gets_ack() {
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut got: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut got, 20);
        assert!(eng.send_line(b"hello bbs"));
        for _ in 0..30 {
            now += 10;
            drive_step(&mut eng, &mut peer, now, &mut got);
        }
        assert_eq!(got, b"hello bbs");
        // Peer ack reached us: engine still connected, builder cleared by the send.
        assert_eq!(eng.state(), EngineState::Connected);
        assert_eq!(eng.line(), b"");
    }

    #[test]
    fn scrollback_wraps_at_cap() {
        let (mut eng, _peer) = pair();
        let chunk = [b'x'; 300];
        for _ in 0..5 {
            push_scroll(&mut eng.scroll, &mut eng.scroll_len, &mut eng.scroll_head, &chunk);
        }
        assert_eq!(eng.scroll_len(), SCROLL_BYTES);
        let mut out = [0u8; SCROLL_BYTES + 16];
        let n = eng.scrollback(&mut out);
        assert_eq!(n, SCROLL_BYTES);
        assert!(out[..n].iter().all(|&b| b == b'x'));
        // One more byte wraps the head; length stays capped.
        push_scroll(&mut eng.scroll, &mut eng.scroll_len, &mut eng.scroll_head, b"y");
        assert_eq!(eng.scroll_len(), SCROLL_BYTES);
        let n = eng.scrollback(&mut out);
        assert_eq!(n, SCROLL_BYTES);
        assert_eq!(out[n - 1], b'y');
    }
    #[test]
    fn engine_receives_peer_line_into_scrollback() {
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut sink: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut sink, 20);
        assert_eq!(peer.state(), uaprs::conn::State::Connected);
        assert!(peer.send(b"from peer", now).is_ok());
        for _ in 0..30 {
            now += 10;
            drive_step(&mut eng, &mut peer, now, &mut sink);
        }
        let mut out = [0u8; 64];
        let n = eng.scrollback(&mut out);
        assert_eq!(&out[..n], b"from peer");
    }

    #[test]
    fn send_then_type_starts_a_fresh_line() {
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut sink: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut sink, 20);
        assert!(eng.send_line(b"first"));
        eng.type_bytes(b"second");
        assert_eq!(eng.line(), b"second");
    }

    #[test]
    fn oversize_outbound_frame_does_not_stop_event_drain() {
        // M1 regression. Feed the engine two in-sequence I frames with no
        // drain between them: the first sets local_busy (rx holds "one",
        // ack_pending set); the second arrives while busy, matches the
        // `_ if self.local_busy` branch, and queues an RNR control. The
        // Session now holds [RNR control, Data]. Draining into a 4-byte
        // buffer fails the RNR write; the old `f.write(...)?` returned
        // from poll at once and abandoned the Data behind it. The fixed
        // drain drops the failed write and keeps going.
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut sink: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut sink, 20);
        assert_eq!(eng.state(), EngineState::Connected);
        let mut buf = [0u8; WIRE_MAX];
        assert!(peer.send(b"one", now).is_ok());
        let one = match peer.poll() {
            Some(Event::SendBytes(f)) => {
                let n = f.write(&mut buf).unwrap();
                buf[..n].to_vec()
            }
            other => panic!("expected peer I frame, got {other:?}"),
        };
        eng.on_heard(&one, now);
        // Second frame: craft it directly on the peer session after
        // acking is impossible without a drain, so drive the peer's own
        // retransmit path is not available. Instead feed a hand-built
        // in-sequence I frame (ns=1) from the peer address. It arrives
        // while the engine is busy, so the engine queues RNR.
        let mut f2 = uaprs::conn::RawFrame::new(
            addr(b"N0CALL-1"),
            addr(b"K1ABC-2"),
            uaprs::conn::Ctrl::I { ns: 1, nr: 0 },
            uaprs::conn::CommandResponse::Command,
        );
        f2.info = b"two";
        let n2 = f2.write(&mut buf).unwrap();
        eng.on_heard(&buf[..n2], now);
        let mut tiny = [0u8; 4];
        let first = drain(
            &mut eng.session,
            &mut eng.scroll,
            &mut eng.scroll_len,
            &mut eng.scroll_head,
            &mut eng.connected,
            &mut tiny,
            &mut eng.dropped,
        );
        assert!(first.is_none());
        let mut out = [0u8; 64];
        let n = eng.scrollback(&mut out);
        assert_eq!(&out[..n], b"one", "Data behind a failed frame write was abandoned");
    }

    /// The outbound frame is empty whenever `poll` reports nothing: a stale `outbound_len` would hand the caller
    /// a frame that was never built this turn.
    #[test]
    fn poll_with_no_frame_leaves_outbound_empty() {
        let (mut eng, mut peer) = pair();
        let mut now = 1000u32;
        eng.connect(now);
        let mut sink: Vec<u8> = Vec::new();
        drive(&mut eng, &mut peer, &mut now, &mut sink, 20);
        assert_eq!(eng.state(), EngineState::Connected);
        assert!(eng.send_line(b"hello"));
        // One frame out; the wire holds it until the caller takes it.
        assert_eq!(eng.poll(now).map(|n| n > 0), Some(true));
        assert!(!eng.outbound().is_empty(), "the frame is on the wire");
        eng.take_frame();
        // Drain the peer's events, then poll with nothing to send: the buffer must be empty.
        for _ in 0..40 {
            now += 10;
            let _ = eng.poll(now);
            let _ = peer.poll();
        }
        assert!(eng.poll(now).is_none() || eng.outbound().is_empty());
        // And directly: with the session idle, poll reports none and the wire is empty.
        while eng.poll(now).is_some() { now += 10; }
        assert!(eng.outbound().is_empty(), "stale outbound_len after a None poll");
    }

}
