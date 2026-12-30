//! AX.25 connected mode per public AX.25 v2.2 link-layer behavior, implemented from scratch.
//! Frames omit the FCS. The caller owns the clock, wire buffers, and transport.

use crate::ax25::{Address, MAX_DIGIS};

/// A modulo-8 control field. Unknown controls retain their code without the poll/final bit.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ctrl {
    I { ns: u8, nr: u8 },
    Rr { nr: u8 },
    Rnr { nr: u8 },
    Rej { nr: u8 },
    Sabm,
    Ua,
    Disc,
    Dm,
    Frmr,
    Ui,
    Other(u8),
}

impl Ctrl {
    fn from_byte(byte: u8) -> Self {
        let nr = byte >> 5;
        if byte & 1 == 0 {
            return Self::I { ns: (byte >> 1) & 7, nr };
        }
        match byte & !0x10 {
            0x2f => Self::Sabm,
            0x63 => Self::Ua,
            0x43 => Self::Disc,
            0x0f => Self::Dm,
            0x87 => Self::Frmr,
            0x03 => Self::Ui,
            c if c & 0x1f == 0x01 => Self::Rr { nr },
            c if c & 0x1f == 0x05 => Self::Rnr { nr },
            c if c & 0x1f == 0x09 => Self::Rej { nr },
            c => Self::Other(c),
        }
    }

    fn byte(self) -> Option<u8> {
        Some(match self {
            Self::I { ns, nr } if ns < 8 && nr < 8 => (nr << 5) | (ns << 1),
            Self::Rr { nr } if nr < 8 => (nr << 5) | 1,
            Self::Rnr { nr } if nr < 8 => (nr << 5) | 5,
            Self::Rej { nr } if nr < 8 => (nr << 5) | 9,
            Self::Sabm => 0x2f,
            Self::Ua => 0x63,
            Self::Disc => 0x43,
            Self::Dm => 0x0f,
            Self::Frmr => 0x87,
            Self::Ui => 3,
            Self::Other(c) if matches!(Self::from_byte(c), Self::Other(_)) => c & !0x10,
            _ => return None,
        })
    }

    fn has_pid(self) -> bool {
        matches!(self, Self::I { .. } | Self::Ui)
    }
}

/// The endpoint address bits distinguish a poll command from a final response.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CommandResponse {
    Command,
    Response,
    Legacy { bit: bool },
}

/// A frame borrowing its information field and carrying a bounded address path.
#[derive(Clone, Copy, Debug)]
pub struct RawFrame<'a> {
    pub dest: Address,
    pub src: Address,
    pub cr: CommandResponse,
    pub ctrl: Ctrl,
    pub poll_final: bool,
    pub pid: Option<u8>,
    pub info: &'a [u8],
    digis: [Address; MAX_DIGIS],
    ndigis: u8,
}

impl<'a> RawFrame<'a> {
    pub fn new(dest: Address, src: Address, ctrl: Ctrl, cr: CommandResponse) -> Self {
        Self {
            dest,
            src,
            cr,
            ctrl,
            poll_final: false,
            pid: ctrl.has_pid().then_some(0xf0),
            info: &[],
            digis: [src; MAX_DIGIS],
            ndigis: 0,
        }
    }

    pub fn digis(&self) -> &[Address] {
        &self.digis[..usize::from(self.ndigis)]
    }

    pub fn set_digis(&mut self, path: &[Address]) -> Option<()> {
        self.digis.get_mut(..path.len())?.copy_from_slice(path);
        self.ndigis = path.len() as u8;
        Some(())
    }

    pub fn parse(bytes: &'a [u8]) -> Option<Self> {
        let (mut dest, dest_last) = Address::from_field(bytes)?;
        let (mut src, mut last) = Address::from_field(bytes.get(7..)?)?;
        if dest_last {
            return None;
        }
        let cr = match (dest.repeated, src.repeated) {
            (true, false) => CommandResponse::Command,
            (false, true) => CommandResponse::Response,
            (bit, _) => CommandResponse::Legacy { bit },
        };
        dest.repeated = false;
        src.repeated = false;
        let mut frame = Self::new(dest, src, Ctrl::Ui, cr);
        let mut rest = &bytes[14..];
        while !last {
            let slot = frame.digis.get_mut(usize::from(frame.ndigis))?;
            (*slot, last) = Address::from_field(rest)?;
            frame.ndigis += 1;
            rest = &rest[7..];
        }
        let (&control, rest) = rest.split_first()?;
        frame.ctrl = Ctrl::from_byte(control);
        frame.poll_final = control & 0x10 != 0;
        (frame.pid, frame.info) = if frame.ctrl.has_pid() {
            let (&pid, info) = rest.split_first()?;
            (Some(pid), info)
        } else {
            (None, rest)
        };
        Some(frame)
    }

    /// Encode into the caller's buffer, returning the written length.
    pub fn write(&self, out: &mut [u8]) -> Option<usize> {
        let ctrl = self.ctrl.byte()?;
        if self.ctrl.has_pid() != self.pid.is_some() {
            return None;
        }
        let start = 15 + self.digis().len() * 7 + usize::from(self.pid.is_some());
        let count = start.checked_add(self.info.len())?;
        let out = out.get_mut(..count)?;
        let (d, s) = match self.cr {
            CommandResponse::Command => (true, false),
            CommandResponse::Response => (false, true),
            CommandResponse::Legacy { bit } => (bit, bit),
        };
        let mut dest = self.dest;
        let mut src = self.src;
        dest.repeated = d;
        src.repeated = s;
        out[..7].copy_from_slice(&dest.to_field(false));
        out[7..14].copy_from_slice(&src.to_field(self.ndigis == 0));
        let mut i = 14;
        for (j, digi) in self.digis().iter().enumerate() {
            out[i..i + 7].copy_from_slice(&digi.to_field(j + 1 == self.digis().len()));
            i += 7;
        }
        out[i] = ctrl | (u8::from(self.poll_final) << 4);
        if let Some(pid) = self.pid {
            out[i + 1] = pid;
        }
        out[start..].copy_from_slice(self.info);
        Some(count)
    }
}

pub const MAX_RETRIES: u8 = 6;
/// Digipeaters a session can route through. AX.25 v2.2 3.12.4: Layer 2 repeating is kept to two hops.
pub const MAX_PATH: usize = 2;

/// Suggested T1 (FRACK) for a path with `digis` repeaters, from the plan's 1200 baud numbers: 3,000 ms direct,
/// else 4,000 ms plus 2,000 ms per repeater (v2.2 6.7.1.1: T1 is adjusted for the number of repeaters).
pub const fn t1_ms(digis: usize) -> u32 {
    if digis == 0 { 3_000 } else { 4_000 + 2_000 * digis as u32 }
}
pub const BUFFER_BYTES: usize = 256;
const FRAME_BYTES: usize = 64;
const WINDOW: u8 = 4;
const CONTROL_SLOTS: usize = 4;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Disconnected,
    AwaitingConnection,
    Connected,
    AwaitingRelease,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reason {
    LocalRelease,
    PeerRelease,
    Refused,
    ProtocolError,
    Timeout,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SendError {
    Busy,
    TooLong,
    Disconnected,
}

/// Serialize a SendBytes frame into the caller's wire buffer using RawFrame::write.
#[derive(Debug)]
pub enum Event<'a> {
    Connected,
    /// The link was reset (v2.2 6.5) and is still up: counters and the send buffer are back to zero.
    /// `lost` is true when bytes handed to `send` were not acknowledged and are gone, so resend them.
    Reset { lost: bool },
    Data(&'a [u8]),
    Disconnected(Reason),
    SendBytes(RawFrame<'a>),
}

#[derive(Clone, Copy)]
struct Control {
    ctrl: Ctrl,
    cr: CommandResponse,
    pf: bool,
}

#[derive(Clone, Copy)]
enum Notice {
    Connected,
    Reset(bool),
    Disconnected(Reason),
}

/// One caller-driven modulo-8 session. Drain poll() after feeding or ticking so pending
/// control responses and data are handed to the transport in order.
pub struct Session {
    ours: Address,
    theirs: Address,
    state: State,
    tx: [u8; BUFFER_BYTES],
    rx: [u8; BUFFER_BYTES],
    tx_len: u16,
    rx_len: u16,
    tx_base: u8,
    tx_sent: u8,
    tx_acked: u8,
    retry_next: u8,
    retry_end: u8,
    vr: u8,
    controls: [Option<Control>; CONTROL_SLOTS],
    notice: Option<Notice>,
    path: [Address; MAX_PATH],
    npath: u8,
    /// A reset is under way or just arrived: whether send data was lost.
    reset: Option<bool>,
    sent_rnr: bool,
    ack_pending: bool,
    rej_sent: bool,
    /// A DISC has actually been transmitted and its UA is awaited. A UA in AwaitingRelease
    /// before any DISC left (a delayed reply to an earlier SABM, v2.2 6.3.5) is discarded.
    disc_awaited: bool,
    pub local_busy: bool,
    pub peer_busy: bool,
    pub timeout_ms: u32,
    pub tries_left: u8,
    pub deadline_ms: Option<u32>,
}

impl Session {
    pub fn new(ours: Address, theirs: Address) -> Self {
        Self {
            path: [theirs; MAX_PATH], npath: 0, reset: None,
            ours, theirs, state: State::Disconnected,
            tx: [0; BUFFER_BYTES], rx: [0; BUFFER_BYTES],
            tx_len: 0, rx_len: 0, tx_base: 0, tx_sent: 0, tx_acked: 0,
            retry_next: 0, retry_end: 0, vr: 0, controls: [None; CONTROL_SLOTS],
            notice: None, sent_rnr: false, ack_pending: false, rej_sent: false,
            disc_awaited: false,
            local_busy: false, peer_busy: false, timeout_ms: 3_000,
            tries_left: MAX_RETRIES, deadline_ms: None,
        }
    }

    /// A session whose frames go through `path` (at most [`MAX_PATH`] repeaters, nearest first). The H bits are
    /// cleared (v2.2 3.12.4) and T1 is set by [`t1_ms`]. `None` if the path is too long.
    pub fn new_with_path(ours: Address, theirs: Address, path: &[Address]) -> Option<Self> {
        let mut s = Self::new(ours, theirs);
        s.set_path(path.iter().copied())?;
        s.timeout_ms = t1_ms(path.len());
        Some(s)
    }

    fn set_path(&mut self, path: impl ExactSizeIterator<Item = Address>) -> Option<()> {
        if path.len() > MAX_PATH {
            return None;
        }
        self.npath = path.len() as u8;
        for (slot, mut digi) in self.path.iter_mut().zip(path) {
            digi.repeated = false;
            *slot = digi;
        }
        Some(())
    }

    /// v2.2 3.12.5: replies use the route the peer's frame took, reversed. `false` if it is longer than MAX_PATH.
    fn learn_path(&mut self, f: &RawFrame) -> bool {
        let old = self.npath;
        if self.set_path(f.digis().iter().rev().copied()).is_none() {
            return false;
        }
        if self.npath != old {
            self.timeout_ms = t1_ms(usize::from(self.npath));
        }
        true
    }

    /// The remote station selected when the session was opened.
    pub fn peer(&self) -> Address {
        self.theirs
    }

    pub fn state(&self) -> State {
        self.state
    }

    fn reset_link(&mut self) {
        self.tx_len = 0;
        self.rx_len = 0;
        self.tx_base = 0;
        self.tx_sent = 0;
        self.tx_acked = 0;
        self.retry_next = 0;
        self.retry_end = 0;
        self.vr = 0;
        self.local_busy = false;
        self.peer_busy = false;
        self.sent_rnr = false;
        self.ack_pending = false;
        self.rej_sent = false;
        self.disc_awaited = false;
        self.deadline_ms = None;
        self.controls.fill(None);
    }

    /// Zero the link variables as a reset does (v2.2 6.5) but keep received bytes the caller has not taken yet.
    fn restart_link(&mut self) {
        let (busy, len) = (self.local_busy, self.rx_len);
        self.reset_link();
        (self.local_busy, self.rx_len) = (busy, len);
    }

    /// v2.2 6.5: leave the information-transfer state through a SABM exchange, keeping the connection.
    fn start_reset(&mut self, now_ms: u32) {
        self.reset = Some(self.tx_len != 0);
        self.restart_link();
        self.state = State::AwaitingConnection;
        self.queue(Ctrl::Sabm, CommandResponse::Command, true);
        self.arm(now_ms, true);
    }

    fn established(&mut self) {
        self.restart_link();
        self.state = State::Connected;
        self.notice = Some(self.reset.take().map_or(Notice::Connected, Notice::Reset));
    }

    fn end(&mut self, reason: Reason) {
        self.reset = None;
        self.reset_link();
        self.state = State::Disconnected;
        self.notice = Some(Notice::Disconnected(reason));
    }

    fn arm(&mut self, now_ms: u32, refill: bool) {
        if refill {
            self.tries_left = MAX_RETRIES;
        }
        self.deadline_ms = Some(now_ms.wrapping_add(self.timeout_ms));
    }

    fn queue(&mut self, ctrl: Ctrl, cr: CommandResponse, pf: bool) {
        let control = Control { ctrl, cr, pf };
        if let Some(slot) = self.controls.iter_mut().find(|slot| slot.is_none()) {
            *slot = Some(control);
        } else {
            // A caller that overfills the control queue cannot preserve wire order.
            self.end(Reason::ProtocolError);
            self.controls[0] = Some(Control { ctrl: Ctrl::Dm, cr: CommandResponse::Response, pf });
        }
    }

    fn respond(&mut self, ctrl: Ctrl, final_bit: bool) {
        self.queue(ctrl, CommandResponse::Response, final_bit);
    }

    fn status(&mut self, cr: CommandResponse, pf: bool) {
        let ctrl = if self.local_busy {
            self.sent_rnr = true;
            Ctrl::Rnr { nr: self.vr }
        } else {
            Ctrl::Rr { nr: self.vr }
        };
        self.ack_pending = false;
        self.queue(ctrl, cr, pf);
    }

    pub fn connect(&mut self, now_ms: u32) {
        if self.state == State::Disconnected {
            self.reset_link();
            self.notice = None;
            self.state = State::AwaitingConnection;
            self.queue(Ctrl::Sabm, CommandResponse::Command, true);
            self.arm(now_ms, true);
        }
    }

    pub fn disconnect(&mut self, now_ms: u32) {
        // Cancel from Connected, while dialing (AwaitingConnection after connect), or during a
        // self-started reset: drop any pending SABM/UA controls so no reset can complete, clear the
        // reset notice, and release. DISC is retransmitted by T1 while AwaitingRelease.
        if matches!(self.state, State::Connected | State::AwaitingConnection) {
            self.reset = None;
            self.controls.fill(None);
            self.state = State::AwaitingRelease;
            // No DISC is on the wire yet: only one that poll() actually transmits counts,
            // so a delayed UA for an earlier SABM cannot be taken as the release answer.
            self.disc_awaited = false;
            self.queue(Ctrl::Disc, CommandResponse::Command, true);
            self.arm(now_ms, true);
        }
    }

    pub fn send(&mut self, data: &[u8], now_ms: u32) -> Result<(), SendError> {
        if self.state != State::Connected {
            return Err(SendError::Disconnected);
        }
        if data.len() > BUFFER_BYTES {
            return Err(SendError::TooLong);
        }
        if self.tx_len != 0 {
            return Err(SendError::Busy);
        }
        if !data.is_empty() {
            self.tx[..data.len()].copy_from_slice(data);
            self.tx_len = data.len() as u16;
            self.arm(now_ms, true);
        }
        Ok(())
    }

    fn acknowledge(&mut self, nr: u8, now_ms: u32) -> bool {
        let va = (self.tx_base + self.tx_acked) & 7;
        let advance = nr.wrapping_sub(va) & 7;
        if advance > self.tx_sent - self.tx_acked {
            return false;
        }
        if advance != 0 {
            self.tx_acked += advance;
            self.retry_next = self.retry_next.max(self.tx_acked);
            if usize::from(self.tx_acked) * FRAME_BYTES >= usize::from(self.tx_len) {
                self.tx_base = nr;
                self.tx_len = 0;
                self.tx_acked = 0;
                self.tx_sent = 0;
                self.retry_next = 0;
                self.retry_end = 0;
                self.deadline_ms = None;
            } else {
                self.arm(now_ms, true);
            }
        }
        true
    }

    fn accept_i(&mut self, ns: u8, bytes: &[u8], poll: bool, now_ms: u32) {
        match ns.wrapping_sub(self.vr) & 7 {
            0 if !self.local_busy => {
                self.vr = (self.vr + 1) & 7;
                self.rej_sent = false;
                self.rx[..bytes.len()].copy_from_slice(bytes);
                self.rx_len = bytes.len() as u16;
                if self.deadline_ms.is_some() {
                    self.arm(now_ms, true);
                }
                // AX.25 v2.2 6.4.2.1: the frame was taken while not busy, so a poll is answered RR.
                // The buffer it now fills makes only a later frame see the busy condition (RNR).
                if poll {
                    self.status(CommandResponse::Response, true);
                } else {
                    self.ack_pending = true;
                }
                self.local_busy = !bytes.is_empty();
            }
            // V(R)-1 (diff 7) is re-acked, not rejected: a deliberate deviation, see TODO.md (duplicate at V(R)-1).
            0 | 7 => self.status(CommandResponse::Response, poll),
            // 6.4.4.1: any other N(S) is discarded, ahead (a gap) or behind (a stale duplicate); REJ is sent
            // once per sequence error and the poll bit is still answered. It never resets the link.
            _ if self.local_busy => self.status(CommandResponse::Response, poll),
            _ if !self.rej_sent => {
                self.rej_sent = true;
                self.respond(Ctrl::Rej { nr: self.vr }, poll);
            }
            _ if poll => self.status(CommandResponse::Response, true),
            _ => {}
        }
    }

    pub fn feed(&mut self, bytes: &[u8], now_ms: u32) {
        let Some(f) = RawFrame::parse(bytes) else { return };
        if !self.ours.same(&f.dest) || !self.theirs.same(&f.src) {
            return;
        }
        // v2.2 3.12.4: a frame whose repeaters have not all set H is still on its way to them, not for us.
        if f.digis().iter().any(|d| !d.repeated) {
            return;
        }
        let command = f.cr == CommandResponse::Command;
        let poll = command && f.poll_final;
        if command && (self.state == State::Disconnected || f.ctrl == Ctrl::Sabm) && !self.learn_path(&f) {
            return;
        }
        if f.ctrl == Ctrl::Other(0x6f) && command && f.info.is_empty() {
            self.respond(Ctrl::Dm, poll);
            return;
        }
        match f.ctrl {
            Ctrl::Sabm if command && f.info.is_empty() => match self.state {
                State::Disconnected | State::AwaitingConnection => {
                    self.established();
                    self.respond(Ctrl::Ua, poll);
                }
                // 6.3.3 and 6.5: a SABM in the information-transfer state resets the link; the answer is UA.
                State::Connected => {
                    self.reset = Some(self.tx_len != 0);
                    self.established();
                    self.respond(Ctrl::Ua, poll);
                }
                State::AwaitingRelease => self.respond(Ctrl::Dm, poll),
            },
            Ctrl::Ua if !command && f.info.is_empty() => match self.state {
                State::AwaitingConnection if f.poll_final => self.established(),
                // A UA releases only when it answers a DISC that actually left. A UA that
                // arrives before any DISC was transmitted is a stray reply to an earlier
                // SABM and is discarded (v2.2 6.3.5), so the release keeps going.
                State::AwaitingRelease if f.poll_final && self.disc_awaited => {
                    self.end(Reason::LocalRelease)
                }
                // 6.5: an unexpected UA starts a reset (SDL error C).
                State::Connected => self.start_reset(now_ms),
                _ => {}
            },
            Ctrl::Disc if command && f.info.is_empty() => {
                if self.state == State::Disconnected {
                    self.respond(Ctrl::Dm, poll);
                } else {
                    self.end(Reason::PeerRelease);
                    self.respond(Ctrl::Ua, poll);
                }
            }
            Ctrl::Dm if !command && f.info.is_empty() && self.state != State::Disconnected => {
                self.end(Reason::Refused);
            }
            // 6.5: a FRMR (an older peer's error report) starts a reset. 4.3.3.9: this version never sends one.
            Ctrl::Frmr if !command && self.state == State::Connected => self.start_reset(now_ms),
            Ctrl::I { ns, nr } if self.state == State::Connected && command && f.info.len() <= BUFFER_BYTES => {
                if self.acknowledge(nr, now_ms) {
                    self.accept_i(ns, f.info, poll, now_ms);
                } else {
                    // 6.4.11 and SDL error J: an N(R) outside V(A)..V(S) is an unrecoverable sequence error; reset.
                    self.start_reset(now_ms);
                }
            }
            Ctrl::Rr { nr } | Ctrl::Rnr { nr } | Ctrl::Rej { nr }
                if self.state == State::Connected && f.info.is_empty() =>
            {
                if !self.acknowledge(nr, now_ms) {
                    self.start_reset(now_ms);
                    return;
                }
                let was_busy = self.peer_busy;
                if matches!(f.ctrl, Ctrl::Rnr { .. }) {
                    self.peer_busy = true;
                } else if matches!(f.ctrl, Ctrl::Rr { .. }) {
                    self.peer_busy = false;
                }
                let reject = matches!(f.ctrl, Ctrl::Rej { .. });
                if !self.peer_busy && (reject || was_busy) {
                    self.retry_next = self.tx_acked;
                    self.retry_end = self.tx_sent;
                }
                if reject && self.tx_len != 0 {
                    self.arm(now_ms, false);
                }
                if poll {
                    self.status(CommandResponse::Response, true);
                }
            }
            _ => {}
        }
    }

    pub fn tick(&mut self, now_ms: u32) {
        if !self.deadline_ms.is_some_and(|d| (now_ms.wrapping_sub(d) as i32) >= 0) {
            return;
        }
        if self.tries_left == 0 {
            self.end(Reason::Timeout);
            return;
        }
        self.tries_left -= 1;
        self.arm(now_ms, false);
        match self.state {
            State::AwaitingConnection => self.queue(Ctrl::Sabm, CommandResponse::Command, true),
            State::AwaitingRelease => self.queue(Ctrl::Disc, CommandResponse::Command, true),
            State::Connected if self.peer_busy => self.status(CommandResponse::Command, true),
            State::Connected if self.tx_acked < self.tx_sent => {
                self.retry_next = self.tx_acked;
                self.retry_end = self.tx_acked + 1;
            }
            _ => {}
        }
    }

    pub fn poll(&mut self) -> Option<Event<'_>> {
        if let Some(c) = self.controls[0].take() {
            self.controls.rotate_left(1);
            if c.ctrl == Ctrl::Disc {
                // The release DISC is now on the wire: the next UA F=1 answers it.
                self.disc_awaited = true;
            }
            let mut f = RawFrame::new(self.theirs, self.ours, c.ctrl, c.cr);
            f.poll_final = c.pf;
            let _ = f.set_digis(&self.path[..usize::from(self.npath)]);
            return Some(Event::SendBytes(f));
        }
        // A reset is reported after the bytes received before it, so the caller reads them in order.
        let held = self.local_busy && matches!(self.notice, Some(Notice::Reset(_)));
        if let Some(notice) = if held { None } else { self.notice.take() } {
            return Some(match notice {
                Notice::Connected => Event::Connected,
                Notice::Reset(lost) => Event::Reset { lost },
                Notice::Disconnected(reason) => Event::Disconnected(reason),
            });
        }
        if self.local_busy {
            self.local_busy = false;
            let len = core::mem::take(&mut self.rx_len);
            if self.state == State::Connected && (self.sent_rnr || self.ack_pending) {
                self.status(CommandResponse::Response, false);
                self.sent_rnr = false;
            }
            return Some(Event::Data(&self.rx[..usize::from(len)]));
        }
        if self.state != State::Connected {
            return None;
        }
        if self.ack_pending {
            // An empty frame has nothing to drain, but still needs a link acknowledgment.
            self.status(CommandResponse::Response, false);
            return self.poll();
        }
        if self.peer_busy {
            return None;
        }
        let retry = self.retry_next < self.retry_end;
        let index = if retry {
            let i = self.retry_next;
            self.retry_next += 1;
            i
        } else if self.tx_sent - self.tx_acked < WINDOW
            && usize::from(self.tx_sent) * FRAME_BYTES < usize::from(self.tx_len)
        {
            let i = self.tx_sent;
            self.tx_sent += 1;
            i
        } else {
            return None;
        };
        let ns = (self.tx_base + index) & 7;
        let start = usize::from(index) * FRAME_BYTES;
        let end = (start + FRAME_BYTES).min(usize::from(self.tx_len));
        let mut f = RawFrame::new(self.theirs, self.ours, Ctrl::I { ns, nr: self.vr }, CommandResponse::Command);
        let _ = f.set_digis(&self.path[..usize::from(self.npath)]);
        f.info = &self.tx[start..end];
        f.poll_final = retry;
        Some(Event::SendBytes(f))
    }
}

#[cfg(test)]
mod tests {
    extern crate std;
    use super::*;
    use CommandResponse::{Command, Response};

    fn addr(text: &[u8]) -> Address {
        Address::from_text(text).unwrap()
    }

    fn pair() -> (Session, Session) {
        let a = addr(b"N0CALL-1");
        let b = addr(b"K1ABC-2");
        (Session::new(a, b), Session::new(b, a))
    }

    fn next_wire(s: &mut Session) -> ([u8; 128], usize) {
        let Some(Event::SendBytes(f)) = s.poll() else { panic!("wire event expected") };
        let mut buf = [0; 128];
        let len = f.write(&mut buf).unwrap();
        (buf, len)
    }

    fn wire(s: &mut Session, ctrl: Ctrl, cr: CommandResponse, pf: bool) {
        let (buf, len) = next_wire(s);
        let f = RawFrame::parse(&buf[..len]).unwrap();
        assert_eq!((f.ctrl, f.cr, f.poll_final), (ctrl, cr, pf));
    }

    fn deliver(a: &mut Session, b: &mut Session, time: u32) {
        let (buf, len) = next_wire(a);
        b.feed(&buf[..len], time);
    }

    fn inject(s: &mut Session, ctrl: Ctrl, cr: CommandResponse, pf: bool, info: &[u8], time: u32) {
        let mut f = RawFrame::new(s.ours, s.theirs, ctrl, cr);
        f.poll_final = pf;
        f.info = info;
        let mut buf = [0; BUFFER_BYTES + 16];
        let len = f.write(&mut buf).unwrap();
        s.feed(&buf[..len], time);
    }

    fn connect(a: &mut Session, b: &mut Session, time: u32) {
        a.connect(time);
        assert!(a.deadline_ms.is_some());
        deliver(a, b, time);
        deliver(b, a, time);
        assert!(matches!(a.poll(), Some(Event::Connected)));
        assert!(matches!(b.poll(), Some(Event::Connected)));
        assert_eq!((a.deadline_ms, b.deadline_ms), (None, None));
    }

    #[test]
    fn conn_codec_wire_fixtures() {
        let fixtures = [
            (Ctrl::Sabm, Command, true, 0x3f), (Ctrl::Ua, Response, true, 0x73),
            (Ctrl::Disc, Command, true, 0x53), (Ctrl::Dm, Response, true, 0x1f),
            (Ctrl::Ui, Command, false, 0x03), (Ctrl::Frmr, Response, false, 0x87),
            (Ctrl::Other(0x6f), Command, true, 0x7f),
            (Ctrl::I { ns: 3, nr: 5 }, Command, true, 0xb6),
            (Ctrl::Rr { nr: 5 }, Response, false, 0xa1),
            (Ctrl::Rnr { nr: 5 }, Response, true, 0xb5),
            (Ctrl::Rej { nr: 5 }, Response, false, 0xa9),
        ];
        for (ctrl, cr, pf, byte) in fixtures {
            let mut expected = [0x96, 0x62, 0x82, 0x84, 0x86, 0x40, 0x64,
                0x9c, 0x60, 0x86, 0x82, 0x98, 0x98, 0x63, byte, 0xf0, 0x41];
            match cr {
                Command => expected[6] |= 0x80,
                Response => expected[13] |= 0x80,
                _ => unreachable!(),
            }
            let len = if ctrl.has_pid() { 17 } else { 15 };
            let mut frame = RawFrame::new(addr(b"K1ABC-2"), addr(b"N0CALL-1"), ctrl, cr);
            frame.poll_final = pf;
            if ctrl.has_pid() {
                frame.info = b"A";
            }
            let mut out = [0; 17];
            assert_eq!(frame.write(&mut out), Some(len));
            assert_eq!(&out[..len], &expected[..len]);
            let parsed = RawFrame::parse(&expected[..len]).unwrap();
            assert_eq!((parsed.dest, parsed.src), (frame.dest, frame.src));
            assert_eq!((parsed.ctrl, parsed.cr, parsed.poll_final), (ctrl, cr, pf));
            assert_eq!((parsed.pid, parsed.info), (frame.pid, frame.info));
        }

        let mut f = RawFrame::new(addr(b"K1ABC-2"), addr(b"N0CALL-1"), Ctrl::Ui, Command);
        let digi = addr(b"WIDE2-1*");
        assert!(f.set_digis(&[digi; 9]).is_none());
        f.set_digis(&[digi; 8]).unwrap();
        let mut out = [0; 80];
        let len = f.write(&mut out).unwrap();
        assert_eq!(RawFrame::parse(&out[..len]).unwrap().digis(), &[digi; 8]);
        out[69] &= !1;
        out[70..77].copy_from_slice(&digi.to_field(true));
        out[77..79].copy_from_slice(&[0x03, 0xf0]);
        assert!(RawFrame::parse(&out[..79]).is_none());
        assert!(RawFrame::parse(&out[..2]).is_none());
        assert!(RawFrame::parse(&out[..14]).is_none());
        assert!(f.write(&mut out[..10]).is_none());
    }

    #[test]
    fn conn_connect_release_refuse_and_filter() {
        for reverse in [false, true] {
            let (mut a, mut b) = pair();
            let (a, b) = if reverse { (&mut b, &mut a) } else { (&mut a, &mut b) };
            assert_eq!(a.send(b"down", 0), Err(SendError::Disconnected));
            connect(a, b, 0);
            assert_eq!(a.send(&[0; BUFFER_BYTES + 1], 0), Err(SendError::TooLong));
            inject(a, Ctrl::Ui, Command, true, b"APRS", 0);
            a.feed(&[0; 2], 0);
            let mut alien = RawFrame::new(addr(b"W0XYZ"), b.ours, Ctrl::Disc, Command);
            alien.poll_final = true;
            let mut out = [0; 15];
            alien.write(&mut out).unwrap();
            a.feed(&out, 0);
            assert_eq!(a.state(), State::Connected);
            assert!(a.poll().is_none());
            a.disconnect(1);
            deliver(a, b, 1);
            deliver(b, a, 1);
            assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::LocalRelease))));
            assert!(matches!(b.poll(), Some(Event::Disconnected(Reason::PeerRelease))));
            assert_eq!((a.deadline_ms, b.deadline_ms), (None, None));
        }

        let (mut a, _) = pair();
        a.connect(0);
        wire(&mut a, Ctrl::Sabm, Command, true);
        inject(&mut a, Ctrl::Dm, Response, true, &[], 1);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::Refused))));
        inject(&mut a, Ctrl::Other(0x6f), Command, true, &[], 2);
        wire(&mut a, Ctrl::Dm, Response, true);
    }

    #[test]
    fn conn_four_frame_window_and_both_directions() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        let payload: [u8; BUFFER_BYTES] = core::array::from_fn(|i| i as u8);
        a.send(&payload, 1).unwrap();
        for i in 0..4 {
            assert_eq!(a.send(b"busy", 1), Err(SendError::Busy));
            deliver(&mut a, &mut b, 1);
            let Some(Event::Data(data)) = b.poll() else { panic!("data expected") };
            assert_eq!(data, &payload[i * 64..(i + 1) * 64]);
            deliver(&mut b, &mut a, 1);
        }
        assert!(a.deadline_ms.is_none());
        b.send(b"reverse", 2).unwrap();
        deliver(&mut b, &mut a, 2);
        assert!(matches!(a.poll(), Some(Event::Data(b"reverse"))));
        deliver(&mut a, &mut b, 2);
        assert!(b.deadline_ms.is_none());
        // Cross the sequence-number wrap by sending four more frames.
        a.send(&payload, 3).unwrap();
        for _ in 0..4 {
            deliver(&mut a, &mut b, 3);
            assert!(matches!(b.poll(), Some(Event::Data(_))));
            deliver(&mut b, &mut a, 3);
        }
        assert_eq!(a.tx_base, 0);
        assert!(a.deadline_ms.is_none());
    }

    #[test]
    fn conn_lost_frame_reject_and_duplicate_then_resume() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        a.send(&[42; 65], 1).unwrap();
        wire(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, false);
        let (buf, len) = next_wire(&mut a);
        b.feed(&buf[..len], 1);
        deliver(&mut b, &mut a, 1);
        b.feed(&buf[..len], 1);
        assert!(b.poll().is_none());
        inject(&mut b, Ctrl::I { ns: 1, nr: 0 }, Command, true, b"x", 1);
        wire(&mut b, Ctrl::Rr { nr: 0 }, Response, true);
        assert_eq!(a.tries_left, MAX_RETRIES);
        let (retry, count) = next_wire(&mut a);
        assert!(RawFrame::parse(&retry[..count]).unwrap().poll_final);
        b.feed(&retry[..count], 2);
        deliver(&mut b, &mut a, 2); // RR F=1 acknowledging retried frame 0 (6.4.2.1)
        assert!(matches!(b.poll(), Some(Event::Data(data)) if data == [42; 64]));
        assert!(b.poll().is_none(), "the poll was already answered; draining sends no second ack");
        deliver(&mut a, &mut b, 2); // retried frame 1
        deliver(&mut b, &mut a, 2);
        assert!(matches!(b.poll(), Some(Event::Data([42]))));
        assert!(a.deadline_ms.is_none());
        // Older than the last accepted frame (N(S) 0, V(R) 2): discarded with one REJ, link kept (6.4.4.1).
        b.feed(&retry[..count], 2);
        wire(&mut b, Ctrl::Rej { nr: 2 }, Response, true);
        b.feed(&retry[..count], 2);
        wire(&mut b, Ctrl::Rr { nr: 2 }, Response, true);
        assert!(b.poll().is_none());
        assert_eq!((b.state(), b.vr), (State::Connected, 2));
    }

    #[test]
    fn conn_poll_precedence_empty_and_invalid_frames() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        inject(&mut a, Ctrl::Rnr { nr: 0 }, Response, false, &[], 0);
        assert!(a.peer_busy);
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, true, b"gap", 1);
        wire(&mut a, Ctrl::Rej { nr: 0 }, Response, true);
        assert!(a.peer_busy);
        inject(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, true, b"", 1);
        wire(&mut a, Ctrl::Rr { nr: 1 }, Response, true);
        assert!(!a.local_busy);
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, true, b"x", 1);
        wire(&mut a, Ctrl::Rr { nr: 2 }, Response, true);
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, false, b"x", 1);
        wire(&mut a, Ctrl::Rnr { nr: 2 }, Response, false);
        assert!(matches!(a.poll(), Some(Event::Data(b"x"))));
        wire(&mut a, Ctrl::Rr { nr: 2 }, Response, false);
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, false, b"x", 1);
        wire(&mut a, Ctrl::Rr { nr: 2 }, Response, false);
        assert!(a.poll().is_none());
        inject(&mut a, Ctrl::I { ns: 7, nr: 0 }, Command, true, b"x", 1);
        wire(&mut a, Ctrl::Rej { nr: 2 }, Response, true);
        assert_eq!(a.state(), State::Connected);

        b.send(b"unacked", 2).unwrap();
        wire(&mut b, Ctrl::I { ns: 0, nr: 0 }, Command, false);
        // N(R) 4 acknowledges frames never sent: a link reset (6.5), not a disconnect.
        inject(&mut b, Ctrl::Rr { nr: 4 }, Response, false, &[], 2);
        wire(&mut b, Ctrl::Sabm, Command, true);
        assert_eq!(b.state(), State::AwaitingConnection);
        assert!(b.poll().is_none());
    }

    /// Feed `count` in-sequence frames and drain each, leaving V(R) = count.
    fn advance_vr(s: &mut Session, count: u8) {
        for ns in 0..count {
            inject(s, Ctrl::I { ns, nr: 0 }, Command, false, b"d", 1);
            assert!(matches!(s.poll(), Some(Event::Data(b"d"))));
            wire(s, Ctrl::Rr { nr: ns + 1 }, Response, false);
        }
    }

    #[test]
    fn conn_stale_duplicate_is_discarded_with_one_rej() {
        // AX.25 v2.2 6.4.4.1: an I-frame whose N(S) is not V(R) is discarded; REJ once per sequence error.
        for stale in 0..3u8 {
            let (mut a, mut b) = pair();
            connect(&mut a, &mut b, 0);
            advance_vr(&mut a, 4);
            inject(&mut a, Ctrl::I { ns: stale, nr: 0 }, Command, true, b"old", 2);
            wire(&mut a, Ctrl::Rej { nr: 4 }, Response, true);
            for ns in 0..3u8 {
                inject(&mut a, Ctrl::I { ns, nr: 0 }, Command, false, b"old", 2);
                assert!(a.poll().is_none(), "no second REJ, nothing delivered");
            }
            inject(&mut a, Ctrl::I { ns: (stale + 1) % 3, nr: 0 }, Command, true, b"old", 2);
            wire(&mut a, Ctrl::Rr { nr: 4 }, Response, true);
            assert!(a.poll().is_none());
            assert_eq!((a.state(), a.vr), (State::Connected, 4));
        }
    }

    #[test]
    fn conn_accepted_polled_frame_is_answered_rr_and_busy_is_rnr() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        // 6.4.2.1: accepted while not busy, so the poll is answered RR F=1, and draining adds nothing.
        inject(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, true, b"a", 1);
        wire(&mut a, Ctrl::Rr { nr: 1 }, Response, true);
        assert!(matches!(a.poll(), Some(Event::Data(b"a"))));
        assert!(a.poll().is_none());
        // 6.4.2.2 / 6.4.10: a frame that arrives while the last one is still undrained meets a real busy
        // condition: it is ignored and answered RNR; draining clears busy with RR N(R) = V(R).
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, true, b"b", 1);
        wire(&mut a, Ctrl::Rr { nr: 2 }, Response, true);
        inject(&mut a, Ctrl::I { ns: 2, nr: 0 }, Command, true, b"c", 1);
        wire(&mut a, Ctrl::Rnr { nr: 2 }, Response, true);
        assert!(matches!(a.poll(), Some(Event::Data(b"b"))));
        wire(&mut a, Ctrl::Rr { nr: 2 }, Response, false);
        assert!(a.poll().is_none());
        assert_eq!(a.vr, 2);
    }

    #[test]
    fn conn_in_sequence_frame_clears_the_rej_condition() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        inject(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, false, b"x", 1);
        wire(&mut a, Ctrl::Rej { nr: 0 }, Response, false);
        inject(&mut a, Ctrl::I { ns: 2, nr: 0 }, Command, false, b"x", 1);
        assert!(a.poll().is_none(), "the REJ condition is still set");
        inject(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, false, b"a", 1);
        assert!(matches!(a.poll(), Some(Event::Data(b"a"))));
        wire(&mut a, Ctrl::Rr { nr: 1 }, Response, false);
        inject(&mut a, Ctrl::I { ns: 2, nr: 0 }, Command, false, b"x", 1);
        wire(&mut a, Ctrl::Rej { nr: 1 }, Response, false);
        assert_eq!((a.state(), a.vr), (State::Connected, 1));
    }

    #[test]
    fn conn_sender_stops_at_four_outstanding_and_resumes_on_rr() {
        // One send holds at most four frames, so the staging buffer is what keeps k at four.
        assert_eq!(BUFFER_BYTES.div_ceil(FRAME_BYTES), usize::from(WINDOW));
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        a.send(&[7; BUFFER_BYTES], 1).unwrap();
        for ns in 0..4 {
            wire(&mut a, Ctrl::I { ns, nr: 0 }, Command, false);
        }
        assert!(a.poll().is_none(), "four outstanding: the sender stops");
        assert_eq!(a.send(b"z", 1), Err(SendError::Busy));
        inject(&mut a, Ctrl::Rr { nr: 2 }, Response, false, &[], 1);
        assert!(a.poll().is_none(), "a partial ack resends nothing");
        assert_eq!(a.send(b"z", 1), Err(SendError::Busy));
        inject(&mut a, Ctrl::Rr { nr: 4 }, Response, false, &[], 1);
        assert!(a.deadline_ms.is_none());
        a.send(b"z", 1).unwrap();
        wire(&mut a, Ctrl::I { ns: 4, nr: 0 }, Command, false);
    }

    #[test]
    fn conn_busy_drain_and_inquiry_poll() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        a.send(&[37; 65], 1).unwrap();
        deliver(&mut a, &mut b, 1);
        deliver(&mut a, &mut b, 1);
        deliver(&mut b, &mut a, 1);
        assert!(a.peer_busy);
        a.tick(3_001);
        deliver(&mut a, &mut b, 3_001); // RR command poll
        deliver(&mut b, &mut a, 3_001); // RNR final, not another poll
        assert!(a.peer_busy && a.poll().is_none());
        inject(&mut a, Ctrl::Rr { nr: 1 }, Command, true, &[], 3_001);
        wire(&mut a, Ctrl::Rr { nr: 0 }, Response, true);
        inject(&mut a, Ctrl::Rnr { nr: 1 }, Response, false, &[], 3_001);
        assert!(matches!(b.poll(), Some(Event::Data(data)) if data == [37; 64]));
        deliver(&mut b, &mut a, 3_001);
        assert!(!a.peer_busy);
        deliver(&mut a, &mut b, 3_001); // polled resend of frame 1
        deliver(&mut b, &mut a, 3_001); // RR F=1: accepted while not busy (6.4.2.1)
        assert!(matches!(b.poll(), Some(Event::Data([37]))));
        assert!(b.poll().is_none(), "no second ack after the drain");
        assert!(a.deadline_ms.is_none() && a.poll().is_none());

        a.send(b"staged", 4_000).unwrap();
        inject(&mut a, Ctrl::Rnr { nr: 2 }, Response, true, &[], 4_000);
        assert!(a.poll().is_none());
        for n in 1..=u32::from(MAX_RETRIES) {
            a.tick(4_000 + n * 3_000);
            wire(&mut a, Ctrl::Rr { nr: 0 }, Command, true);
        }
        a.tick(4_000 + (u32::from(MAX_RETRIES) + 1) * 3_000);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::Timeout))));
    }

    #[test]
    fn conn_timer_retry_and_millisecond_wrap() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, u32::MAX - 500);
        a.send(b"first", u32::MAX - 499).unwrap();
        deliver(&mut a, &mut b, u32::MAX - 499);
        assert!(matches!(b.poll(), Some(Event::Data(b"first"))));
        wire(&mut b, Ctrl::Rr { nr: 1 }, Response, false); // drop ACK
        a.tick(2_499);
        assert!(a.poll().is_none());
        a.tick(2_500);
        deliver(&mut a, &mut b, 2_500);
        deliver(&mut b, &mut a, 2_500);
        assert!(a.deadline_ms.is_none() && b.poll().is_none());

        b.disconnect(2_501);
        deliver(&mut b, &mut a, 2_501);
        deliver(&mut a, &mut b, 2_501);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::PeerRelease))));
        assert!(matches!(b.poll(), Some(Event::Disconnected(Reason::LocalRelease))));

        a.connect(0);
        wire(&mut a, Ctrl::Sabm, Command, true);
        for n in 1..=MAX_RETRIES {
            a.tick(u32::from(n) * 3_000);
            wire(&mut a, Ctrl::Sabm, Command, true);
            assert_eq!(a.tries_left, MAX_RETRIES - n);
        }
        a.tick(u32::from(MAX_RETRIES + 1) * 3_000);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::Timeout))));
        assert!(a.poll().is_none());
        assert!(a.deadline_ms.is_none());
    }

    /// Set the H bit on every repeater, as the digipeaters do when they retransmit (3.12.4).
    fn repeated(bytes: &[u8]) -> std::vec::Vec<u8> {
        let mut out = bytes.to_vec();
        for j in 0..RawFrame::parse(bytes).unwrap().digis().len() {
            out[14 + 7 * j + 6] |= 0x80;
        }
        out
    }

    fn via(s: &mut Session) -> std::vec::Vec<std::string::String> {
        let (buf, len) = next_wire(s);
        let f = RawFrame::parse(&buf[..len]).unwrap();
        f.digis().iter().map(|d| std::format!("{d:?}")).collect()
    }

    #[test]
    fn conn_path_is_capped_at_two_and_clears_h_bits() {
        let (a, b) = (addr(b"N0CALL-1"), addr(b"K1ABC-2"));
        let digis = [addr(b"WIDE1-1*"), addr(b"WIDE2-1"), addr(b"WIDE2-2")];
        assert!(Session::new_with_path(a, b, &digis).is_none(), "3.12.4: two repeaters at most");
        let mut s = Session::new_with_path(a, b, &digis[..2]).unwrap();
        assert_eq!(s.timeout_ms, t1_ms(2));
        assert_eq!(t1_ms(0), 3_000);
        assert_eq!(t1_ms(1), 6_000);
        assert_eq!(t1_ms(2), 8_000);
        s.connect(0);
        assert_eq!(via(&mut s), ["WIDE1-1", "WIDE2-1"], "outgoing frames carry the path with H = 0");
        assert_eq!(Session::new_with_path(a, b, &[]).unwrap().timeout_ms, 3_000);
    }

    #[test]
    fn conn_frames_follow_the_path_and_replies_use_it_reversed() {
        let (a, b) = (addr(b"N0CALL-1"), addr(b"K1ABC-2"));
        let path = [addr(b"WIDE1-1"), addr(b"WIDE2-1")];
        let mut ours = Session::new_with_path(a, b, &path).unwrap();
        let mut theirs = Session::new(b, a);
        ours.connect(0);
        let (sabm, len) = next_wire(&mut ours);
        // 3.12.4: the peer hears the frame before the repeaters have set H, or after only the first.
        theirs.feed(&sabm[..len], 0);
        assert_eq!((theirs.state(), theirs.poll().is_none()), (State::Disconnected, true));
        let mut half = sabm[..len].to_vec();
        half[14 + 6] |= 0x80;
        theirs.feed(&half, 0);
        assert_eq!((theirs.state(), theirs.poll().is_none()), (State::Disconnected, true));
        theirs.feed(&repeated(&sabm[..len]), 0);
        assert_eq!(theirs.state(), State::Connected);
        assert_eq!(theirs.timeout_ms, t1_ms(2), "T1 follows the learned route");
        // 3.12.5: it answers along the route the SABM took, reversed, with H = 0.
        let (ua, len) = next_wire(&mut theirs);
        let f = RawFrame::parse(&ua[..len]).unwrap();
        assert_eq!((f.ctrl, f.cr), (Ctrl::Ua, Response));
        assert_eq!(std::format!("{:?}", f.digis()), "[WIDE2-1, WIDE1-1]");
        ours.feed(&ua[..len], 0);
        assert_eq!(ours.state(), State::AwaitingConnection, "unrepeated UA is not for us yet");
        ours.feed(&repeated(&ua[..len]), 0);
        assert!(matches!(ours.poll(), Some(Event::Connected)));
        assert!(matches!(theirs.poll(), Some(Event::Connected)));
        // Data frames and acknowledgments take the same routes.
        ours.send(b"hi", 1).unwrap();
        let (iframe, n) = next_wire(&mut ours);
        let f = RawFrame::parse(&iframe[..n]).unwrap();
        assert_eq!((f.ctrl, std::format!("{:?}", f.digis())), (Ctrl::I { ns: 0, nr: 0 }, "[WIDE1-1, WIDE2-1]".into()));
        theirs.feed(&repeated(&iframe[..n]), 1);
        assert!(matches!(theirs.poll(), Some(Event::Data(b"hi"))));
        assert_eq!(via(&mut theirs), ["WIDE2-1", "WIDE1-1"]);
    }

    #[test]
    fn conn_path_longer_than_two_is_ignored_and_direct_frames_still_work() {
        let (a, b) = (addr(b"N0CALL-1"), addr(b"K1ABC-2"));
        let mut s = Session::new(a, b);
        let mut f = RawFrame::new(a, b, Ctrl::Sabm, Command);
        f.poll_final = true;
        f.set_digis(&[addr(b"A1*"), addr(b"A2*"), addr(b"A3*")]).unwrap();
        let mut buf = [0; 64];
        let n = f.write(&mut buf).unwrap();
        s.feed(&buf[..n], 0);
        assert_eq!(s.state(), State::Disconnected);
        assert!(s.poll().is_none(), "a route longer than the cap is not answered");
        f.set_digis(&[addr(b"A1*")]).unwrap();
        let n = f.write(&mut buf).unwrap();
        s.feed(&buf[..n], 0);
        assert_eq!(s.state(), State::Connected);
        assert_eq!(via(&mut s), ["A1"]);
    }

    /// An I-frame and two outstanding sends, so a reset has data to lose.
    fn with_two_outstanding() -> (Session, Session) {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        a.send(&[9; 65], 1).unwrap();
        wire(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, false);
        wire(&mut a, Ctrl::I { ns: 1, nr: 0 }, Command, false);
        (a, b)
    }

    /// 6.5 and 6.4.11: after a reset both ends are at zero, so a fresh send starts at N(S) 0 with N(R) 0.
    fn assert_fresh_link(s: &mut Session) {
        assert_eq!((s.state(), s.vr, s.tx_base, s.tx_sent, s.tx_acked, s.tx_len), (State::Connected, 0, 0, 0, 0, 0));
        assert!(!s.peer_busy && !s.local_busy && s.deadline_ms.is_none());
        s.send(b"again", 9).unwrap();
        wire(s, Ctrl::I { ns: 0, nr: 0 }, Command, false);
    }

    #[test]
    fn conn_bad_nr_resets_the_link_for_every_frame_type() {
        // Outstanding frames 0 and 1: V(A) 0, V(S) 2, so an N(R) of 5 acknowledges frames never sent (SDL error J).
        let frames = [
            (Ctrl::I { ns: 0, nr: 5 }, Command),
            (Ctrl::Rr { nr: 5 }, Response),
            (Ctrl::Rnr { nr: 5 }, Response),
            (Ctrl::Rej { nr: 5 }, Response),
        ];
        for (ctrl, cr) in frames {
            let (mut a, _) = with_two_outstanding();
            inject(&mut a, ctrl, cr, true, b"", 2);
            wire(&mut a, Ctrl::Sabm, Command, true);
            assert_eq!(a.state(), State::AwaitingConnection, "{ctrl:?}");
            assert!(a.poll().is_none(), "no Disconnected, no DM: the link is not ended");
            assert!(a.deadline_ms.is_some(), "T1 runs for the SABM");
            assert_eq!(a.send(b"x", 2), Err(SendError::Disconnected));
            inject(&mut a, Ctrl::Ua, Response, true, &[], 3);
            assert!(matches!(a.poll(), Some(Event::Reset { lost: true })), "{ctrl:?}: the 65 B were not acknowledged");
            assert!(a.poll().is_none());
            assert_fresh_link(&mut a);
        }
        // Nothing outstanding: still a reset, but nothing was lost.
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        inject(&mut a, Ctrl::Rr { nr: 3 }, Response, false, &[], 1);
        wire(&mut a, Ctrl::Sabm, Command, true);
        inject(&mut a, Ctrl::Ua, Response, true, &[], 1);
        assert!(matches!(a.poll(), Some(Event::Reset { lost: false })));
        assert_fresh_link(&mut a);
    }

    #[test]
    fn conn_reset_exchange_between_two_sessions_keeps_the_link() {
        let (mut a, mut b) = with_two_outstanding();
        inject(&mut a, Ctrl::Rr { nr: 6 }, Response, false, &[], 2);
        deliver(&mut a, &mut b, 2); // SABM P=1 reaches a peer that still thinks the link is up
        deliver(&mut b, &mut a, 2); // UA F=1
        assert!(matches!(b.poll(), Some(Event::Reset { lost: false })));
        assert!(matches!(a.poll(), Some(Event::Reset { lost: true })));
        assert_eq!((a.state(), b.state()), (State::Connected, State::Connected));
        assert_eq!((a.deadline_ms, b.deadline_ms), (None, None));
        a.send(b"after", 3).unwrap();
        deliver(&mut a, &mut b, 3);
        assert!(matches!(b.poll(), Some(Event::Data(b"after"))));
        deliver(&mut b, &mut a, 3);
        assert!(a.deadline_ms.is_none());
        b.send(b"back", 4).unwrap();
        deliver(&mut b, &mut a, 4);
        assert!(matches!(a.poll(), Some(Event::Data(b"back"))));
    }

    #[test]
    fn conn_sabm_while_connected_resets_and_answers_ua() {
        // 6.3.3 and 6.5: the receiver sends UA, zeroes V(S) and V(R), and the link stays up.
        let (mut a, _) = with_two_outstanding();
        advance_vr(&mut a, 3);
        inject(&mut a, Ctrl::Sabm, Command, true, &[], 2);
        wire(&mut a, Ctrl::Ua, Response, true);
        assert!(matches!(a.poll(), Some(Event::Reset { lost: true })));
        assert!(a.poll().is_none());
        assert_fresh_link(&mut a);
        // A link with nothing outstanding reports no loss, and a poll bit of 0 is answered with F = 0.
        let (mut c, mut d) = pair();
        connect(&mut c, &mut d, 0);
        inject(&mut c, Ctrl::Sabm, Command, false, &[], 2);
        wire(&mut c, Ctrl::Ua, Response, false);
        assert!(matches!(c.poll(), Some(Event::Reset { lost: false })));
    }

    #[test]
    fn conn_frmr_and_unexpected_ua_reset_the_link() {
        // 6.5: "unexpected UA response frame, or ... a FRMR frame from a TNC using an older version".
        for ctrl in [Ctrl::Frmr, Ctrl::Ua] {
            let (mut a, _) = with_two_outstanding();
            inject(&mut a, ctrl, Response, true, &[], 2);
            wire(&mut a, Ctrl::Sabm, Command, true);
            assert_eq!(a.state(), State::AwaitingConnection);
            inject(&mut a, Ctrl::Ua, Response, true, &[], 3);
            assert!(matches!(a.poll(), Some(Event::Reset { lost: true })), "{ctrl:?}");
            assert_fresh_link(&mut a);
        }
        // A FRMR command or a UA on a link that is not connected changes nothing.
        let (mut a, _) = pair();
        inject(&mut a, Ctrl::Ua, Response, true, &[], 0);
        inject(&mut a, Ctrl::Frmr, Response, false, &[], 0);
        assert_eq!(a.state(), State::Disconnected);
        assert!(a.poll().is_none());
    }

    #[test]
    fn conn_reset_retries_sabm_then_ends_and_dm_refuses() {
        // 6.5: T1 expiry retransmits the SABM, N2 expiries end the link, and a DM ends it at once.
        let (mut a, _) = with_two_outstanding();
        inject(&mut a, Ctrl::Rr { nr: 5 }, Response, false, &[], 2);
        wire(&mut a, Ctrl::Sabm, Command, true);
        for n in 1..=MAX_RETRIES {
            a.tick(2 + u32::from(n) * 3_000);
            wire(&mut a, Ctrl::Sabm, Command, true);
        }
        a.tick(2 + u32::from(MAX_RETRIES + 1) * 3_000);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::Timeout))));
        assert!(a.poll().is_none());

        let (mut a, _) = with_two_outstanding();
        inject(&mut a, Ctrl::Rr { nr: 5 }, Response, false, &[], 2);
        wire(&mut a, Ctrl::Sabm, Command, true);
        inject(&mut a, Ctrl::Dm, Response, true, &[], 3);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::Refused))));
        // After an ended reset a new connect reports Connected, not Reset.
        a.connect(10);
        wire(&mut a, Ctrl::Sabm, Command, true);
        inject(&mut a, Ctrl::Ua, Response, true, &[], 11);
        assert!(matches!(a.poll(), Some(Event::Connected)));
    }

    #[test]
    fn conn_frames_during_a_reset_are_discarded() {
        // 6.3.1 and 6.5: while the SABM is outstanding, everything but SABM, DISC, UA and DM is dropped.
        let (mut a, _) = with_two_outstanding();
        inject(&mut a, Ctrl::Rr { nr: 5 }, Response, false, &[], 2);
        wire(&mut a, Ctrl::Sabm, Command, true);
        inject(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, true, b"stale", 2);
        inject(&mut a, Ctrl::Rr { nr: 2 }, Response, true, &[], 2);
        inject(&mut a, Ctrl::Rej { nr: 0 }, Response, true, &[], 2);
        assert!(a.poll().is_none());
        assert_eq!(a.state(), State::AwaitingConnection);
        // Two resets at once (collision, 6.3.6.2): the same SABM from the peer is answered UA and both sides end up connected.
        inject(&mut a, Ctrl::Sabm, Command, true, &[], 3);
        wire(&mut a, Ctrl::Ua, Response, true);
        assert!(matches!(a.poll(), Some(Event::Reset { lost: true })));
        assert_fresh_link(&mut a);
    }

    #[test]
    fn conn_bytes_received_before_a_reset_are_delivered_before_the_reset_event() {
        let (mut a, mut b) = pair();
        connect(&mut a, &mut b, 0);
        inject(&mut a, Ctrl::I { ns: 0, nr: 0 }, Command, false, b"before", 1);
        inject(&mut a, Ctrl::Sabm, Command, true, &[], 1);
        wire(&mut a, Ctrl::Ua, Response, true);
        assert!(matches!(a.poll(), Some(Event::Data(b"before"))));
        assert!(matches!(a.poll(), Some(Event::Reset { lost: false })));
        assert!(a.poll().is_none());
        assert_fresh_link(&mut a);
    }

    #[test]
    fn cancel_while_dialing_stops_retries() {
        // Dialing (AwaitingConnection after connect): cancel sends DISC, drops the pending SABM retries,
        // and T1 ticks afterwards cannot emit further SABMs.
        let (mut a, _) = pair();
        a.connect(0);
        wire(&mut a, Ctrl::Sabm, Command, true);
        assert_eq!(a.state(), State::AwaitingConnection);
        a.disconnect(1);
        assert_eq!(a.state(), State::AwaitingRelease);
        wire(&mut a, Ctrl::Disc, Command, true);
        // T1 expiry in AwaitingRelease retransmits DISC, never SABM.
        for n in 1..=2u32 {
            a.tick(1 + n * 3_000);
            wire(&mut a, Ctrl::Disc, Command, true);
        }
        // A UA answer ends it as a local release.
        inject(&mut a, Ctrl::Ua, Response, true, &[], 7_000);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::LocalRelease))));
    }

    #[test]
    fn cancel_during_self_started_reset_sends_disc() {
        // A self-started reset (bad N(R) while Connected) sits in AwaitingConnection with a SABM
        // outstanding: cancel sends DISC instead of completing the reset, and no Reset event appears.
        let (mut a, _) = with_two_outstanding();
        inject(&mut a, Ctrl::Rr { nr: 5 }, Response, false, &[], 2);
        wire(&mut a, Ctrl::Sabm, Command, true);
        assert_eq!(a.state(), State::AwaitingConnection);
        a.disconnect(3);
        assert_eq!(a.state(), State::AwaitingRelease);
        wire(&mut a, Ctrl::Disc, Command, true);
        // The UA for the abandoned reset must not resurrect the link or report a Reset.
        inject(&mut a, Ctrl::Ua, Response, true, &[], 4);
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::LocalRelease))));
        assert!(a.poll().is_none(), "no Reset event after cancelling a reset");
    }

    #[test]
    fn cancel_crossed_ua_still_releases() {
        // A SABM has left and the peer accepts it, but its UA is delayed. Cancel queues a DISC, and
        // the delayed UA arrives before poll() has sent the DISC. The two UA replies carry no
        // sequence identifier, so a UA can only acknowledge a DISC that was actually transmitted
        // (v2.2 6.3.5): this one is discarded, the queued DISC still goes out, and both peers end
        // disconnected.
        let (mut a, mut b) = pair();
        a.connect(0);
        let (sabm, len) = next_wire(&mut a);
        b.feed(&sabm[..len], 0);
        // Cancel while the peer's UA is still in flight; the DISC is queued, not yet polled.
        a.disconnect(1);
        assert_eq!(a.state(), State::AwaitingRelease);
        let (ua, len) = next_wire(&mut b);
        a.feed(&ua[..len], 1);
        assert_eq!(a.state(), State::AwaitingRelease, "a UA for a DISC that was never sent cannot release");
        // The DISC still goes out; the peer releases and its UA F=1 now ends our release.
        let (disc, len) = next_wire(&mut a);
        let f = RawFrame::parse(&disc[..len]).unwrap();
        assert_eq!((f.ctrl, f.cr, f.poll_final), (Ctrl::Disc, Command, true));
        b.feed(&disc[..len], 2);
        assert_eq!(b.state(), State::Disconnected);
        let (ua, len) = next_wire(&mut b);
        assert_eq!(RawFrame::parse(&ua[..len]).unwrap().ctrl, Ctrl::Ua);
        a.feed(&ua[..len], 3);
        assert!(matches!(b.poll(), Some(Event::Disconnected(Reason::PeerRelease))));
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::LocalRelease))));
        assert_eq!(a.state(), State::Disconnected);
    }

    #[test]
    fn ua_after_a_transmitted_disc_releases_even_when_it_was_the_sabms() {
        // The first DISC is dropped on the way out, and the peer's delayed SABM UA arrives after it.
        // The two UA replies carry no sequence identifier, so once a DISC P=1 has been transmitted a
        // UA F=1 cannot be attributed and is taken as the release answer (v2.2 6.3.5). A peer that
        // never saw the DISC recovers by itself: our side is Disconnected, its frames go unanswered,
        // and its own T1/N2 expiry ends its link.
        let (mut a, mut b) = pair();
        a.connect(0);
        let (sabm, len) = next_wire(&mut a);
        b.feed(&sabm[..len], 0);
        let (ua, len) = next_wire(&mut b);
        a.disconnect(1);
        wire(&mut a, Ctrl::Disc, Command, true); // DISC sent, but dropped: never fed to b
        a.feed(&ua[..len], 2);                   // the delayed SABM UA arrives now
        assert!(matches!(a.poll(), Some(Event::Disconnected(Reason::LocalRelease))));
    }

    #[test]
    fn conn_session_size() {
        let size = core::mem::size_of::<Session>();
        // Pinned so growth is visible: 584 B before the digipeater path (2 x 9 B) and the reset flag.
        assert_eq!(size, 604, "session size: {size}");
        std::println!("AX25_SESSION_BYTES={size}");
    }
}
