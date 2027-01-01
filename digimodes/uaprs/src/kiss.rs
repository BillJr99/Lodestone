//! KISS (Chepponis and Karn, 1987): AX.25 frames between a TNC and a host over a serial line. Each frame is
//! `FEND, command, data, FEND`, with FEND and FESC in the data escaped. Command 0x00 (port 0) carries a frame.

pub const FEND: u8 = 0xC0;
pub const FESC: u8 = 0xDB;
pub const TFEND: u8 = 0xDC;
pub const TFESC: u8 = 0xDD;

/// Data frame on port `port` (0 to 15): the KISS bytes, one at a time through `out`.
pub fn encode(port: u8, frame: &[u8], mut out: impl FnMut(u8)) {
    out(FEND);
    // ferrite#937: the type byte is escaped too, so port 12's FEND cannot end the frame early.
    for b in core::iter::once((port & 15) << 4).chain(frame.iter().copied()) {
        match b {
            FEND => {
                out(FESC);
                out(TFEND);
            }
            FESC => {
                out(FESC);
                out(TFESC);
            }
            b => out(b),
        }
    }
    out(FEND);
}

/// A received KISS frame: port, command (0 = data; 1 to 6 are TNC settings such as TXDELAY) and its bytes.
#[derive(Debug, PartialEq, Eq)]
pub struct Received<'a> {
    pub port: u8,
    pub command: u8,
    pub data: &'a [u8],
}

/// Serial bytes in, frames out. `N` bytes of buffer for the type byte and the frame: the default, 330, holds the
/// type byte and the longest AX.25 frame without FCS (328: 10 addresses, control, PID, 256 bytes of information).
pub struct Decoder<const N: usize = 330> {
    buf: [u8; N],
    len: u16,
    in_frame: bool,
    escape: bool,
    overflow: bool,
}

impl<const N: usize> Default for Decoder<N> {
    fn default() -> Self {
        Self::new()
    }
}

impl<const N: usize> Decoder<N> {
    pub const fn new() -> Self {
        const { assert!(N <= u16::MAX as usize, "buffer up to 65535 bytes") };
        Decoder { buf: [0; N], len: 0, in_frame: false, escape: false, overflow: false }
    }

    /// Feed one byte. Returns a frame when one ends; frames that overflowed the buffer are dropped.
    pub fn push(&mut self, b: u8) -> Option<Received<'_>> {
        if b == FEND {
            // A frame cut off in the middle of an escape is dropped.
            let done = self.in_frame && self.len > 0 && !self.overflow && !self.escape;
            let len = self.len as usize;
            self.in_frame = true;
            self.len = 0;
            self.escape = false;
            self.overflow = false;
            if done {
                // The first byte is the type: port in the high nibble, command in the low.
                return Some(Received { port: self.buf[0] >> 4, command: self.buf[0] & 15, data: &self.buf[1..len] });
            }
            return None;
        }
        if !self.in_frame {
            return None;
        }
        let b = if self.escape {
            self.escape = false;
            match b {
                TFEND => FEND,
                TFESC => FESC,
                // The spec: any other byte after FESC "is an error; no action is taken and frame assembly
                // continues". The byte is dropped.
                _ => return None,
            }
        } else if b == FESC {
            self.escape = true;
            return None;
        } else {
            b
        };
        if self.len as usize == N {
            self.overflow = true;
        } else {
            self.buf[self.len as usize] = b;
            self.len += 1;
        }
        None
    }
}

/// The TNC settings a host can send (KISS commands 1 to 5), in KISS's units.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Params {
    /// Keying delay before data, 10 ms units (command 1). Default 50 (500 ms).
    pub tx_delay: u8,
    /// Persistence P (command 2): transmit in a free slot with probability (P + 1) / 256. Default 63 (0.25).
    pub persistence: u8,
    /// Slot time, 10 ms units (command 3). Default 10 (100 ms).
    pub slot_time: u8,
    /// Time to keep transmitting after the data, 10 ms units (command 4, obsolete but sent by some hosts).
    pub tx_tail: u8,
    /// Command 5, kept as sent. [`Access`] never acts on it: a half-duplex radio always listens before it
    /// transmits.
    pub full_duplex: bool,
}

impl Default for Params {
    fn default() -> Self {
        Params { tx_delay: 50, persistence: 63, slot_time: 10, tx_tail: 0, full_duplex: false }
    }
}

impl Received<'_> {
    /// For a single-port TNC: port 0's frames, and Return (0xFF). The spec: "In systems with only one HDLC
    /// port, it is by definition Port 0"; a frame for another port is ignored.
    pub fn for_single_port(&self) -> bool {
        self.port == 0 || (self.port == 15 && self.command == 15)
    }
}

/// What a received KISS frame asks for.
#[derive(Debug, PartialEq, Eq)]
pub enum Command<'a> {
    /// Transmit this AX.25 frame (without FCS).
    Data(&'a [u8]),
    /// A setting was changed in [`Params`].
    Set,
    /// Command 6, SetHardware: device-specific bytes.
    Hardware(&'a [u8]),
    /// 0xFF: leave KISS mode.
    Exit,
    /// Unknown command, or a setting without its value.
    Unknown,
}

impl Params {
    /// Applies a received frame: settings update `self`; data and the rest are returned to act on.
    pub fn apply<'a>(&mut self, r: &Received<'a>) -> Command<'a> {
        if r.port == 15 && r.command == 15 {
            return Command::Exit; // type byte 0xFF
        }
        let v = r.data.first().copied();
        match (r.command, v) {
            (0, _) => return Command::Data(r.data),
            (6, _) => return Command::Hardware(r.data),
            (1, Some(v)) => self.tx_delay = v,
            (2, Some(v)) => self.persistence = v,
            (3, Some(v)) => self.slot_time = v,
            (4, Some(v)) => self.tx_tail = v,
            (5, Some(v)) => self.full_duplex = v != 0,
            _ => return Command::Unknown,
        }
        Command::Set
    }

    /// TX delay and tail as HDLC flags at `baud` (for uafsk's `TxConfig` preamble and postamble); at least 1
    /// each, since a frame needs its flags.
    pub fn flags(&self, baud: u32) -> (u16, u16) {
        // 10 ms units x baud / 8 bits per flag / 100.
        let n = |t: u8| ((t as u32 * baud).div_ceil(800)).max(1) as u16;
        (n(self.tx_delay), n(self.tx_tail))
    }
}

/// Channel access by p-persistence, as KISS TNCs do it: while the channel is busy, wait; when it is clear, send
/// with probability (P + 1) / 256, otherwise wait a slot time and try again.
#[derive(Clone, Copy, Debug, Default)]
pub struct Access {
    /// When the next try may happen, milliseconds (wrapping clock).
    next: Option<u32>,
}

impl Access {
    /// Call while a frame is waiting: may it be sent now? `now_ms` is any wrapping millisecond clock, `busy`
    /// the channel (the demodulator's carrier detect and the squelch), `random` a fresh random byte each call.
    /// The host's full duplex (command 5) never skips the channel check: the radio is half duplex, and a frame
    /// from an app is never sent over someone else's.
    pub fn may_send(&mut self, p: &Params, now_ms: u32, busy: bool, random: u8) -> bool {
        if busy {
            self.next = None;
            return false;
        }
        if let Some(t) = self.next {
            if (now_ms.wrapping_sub(t) as i32) < 0 {
                return false; // still waiting out a slot
            }
        }
        if random <= p.persistence {
            self.next = None;
            true
        } else {
            self.next = Some(now_ms.wrapping_add(p.slot_time as u32 * 10));
            false
        }
    }
}

/// The longest AX.25 frame a KISS data frame may carry, without the FCS: 10 addresses, control, PID and 256
/// bytes of information.
pub const FRAME_MAX: usize = 328;
/// The shortest: two addresses and a control byte.
pub const FRAME_MIN: usize = 15;
/// Frames the transmit queue holds. A frame is about 340 bytes of RAM, so the queue is 2.7 KB.
pub const TX_DEPTH: usize = 8;
/// A frame waiting to go out, with the host's TXDELAY and TXTAIL as they were when it was queued.
#[derive(Clone, Copy)]
pub struct TxFrame {
    pub len: u16,
    pub tx_delay: u8,
    pub tx_tail: u8,
    pub b: [u8; FRAME_MAX],
}

impl TxFrame {
    pub fn bytes(&self) -> &[u8] {
        &self.b[..self.len as usize]
    }
}

/// Frames the TNC dropped since the last report, by reason.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Drops {
    /// The queue was full when the frame arrived.
    pub full: u16,
    /// The channel stayed busy for the whole wait.
    pub busy: u16,
    /// The radio refused to key up (or never keyed).
    pub refused: u16,
    /// A data frame under 15 bytes.
    pub short: u16,
}

impl Drops {
    pub fn total(&self) -> u32 {
        self.full as u32 + self.busy as u32 + self.refused as u32 + self.short as u32
    }
}

/// The KISS TNC's host side: bytes in, settings, a bounded FIFO of frames to transmit, Return, and drop counts.
/// Half duplex: a frame goes out one at a time, when the caller finds the channel clear.
pub struct Tnc<const N: usize = TX_DEPTH> {
    dec: Decoder<{ FRAME_MAX + 1 }>,
    pub params: Params,
    q: [TxFrame; N],
    head: u8,
    len: u8,
    /// When the frame at the head began waiting for a clear channel (its wait is counted from here, not from
    /// when it was queued behind others).
    head_since: u32,
    exit: bool,
    pending: Drops,
    totals: Drops,
    last_report: u32,
}

impl<const N: usize> Tnc<N> {
    pub fn new(params: Params) -> Self {
        const { assert!(N > 0 && N < 256) };
        let blank = TxFrame { len: 0, tx_delay: 0, tx_tail: 0, b: [0; FRAME_MAX] };
        Tnc { dec: Decoder::new(), params, q: [blank; N], head: 0, len: 0, head_since: 0, exit: false, pending: Drops::default(), totals: Drops::default(), last_report: 0 }
    }

    /// A byte from the host. A data frame is queued (or counted as dropped when the queue is full or it is too
    /// short); settings update [`Params`]; Return (0xFF) is held for [`Tnc::take_exit`].
    pub fn byte_in(&mut self, b: u8, now_ms: u32) {
        let Some(r) = self.dec.push(b) else { return };
        if !r.for_single_port() {
            return;
        }
        match self.params.apply(&r) {
            Command::Data(d) => {
                if d.len() < FRAME_MIN {
                    self.drop_one(|x| &mut x.short);
                } else if self.len as usize == N {
                    self.drop_one(|x| &mut x.full);
                } else {
                    let mut f = TxFrame { len: d.len() as u16, tx_delay: self.params.tx_delay, tx_tail: self.params.tx_tail, b: [0; FRAME_MAX] };
                    f.b[..d.len()].copy_from_slice(d);
                    if self.len == 0 {
                        self.head_since = now_ms;
                    }
                    let at = (self.head as usize + self.len as usize) % N;
                    self.q[at] = f;
                    self.len += 1;
                }
            }
            Command::Exit => {
                self.exit = true;
                self.clear();
            }
            _ => {}
        }
    }

    fn drop_one(&mut self, f: impl Fn(&mut Drops) -> &mut u16) {
        for d in [&mut self.pending, &mut self.totals] {
            let c = f(d);
            *c = c.saturating_add(1);
        }
    }

    pub fn queued(&self) -> usize {
        self.len as usize
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    /// The frame to send next.
    pub fn front(&self) -> Option<&TxFrame> {
        (self.len > 0).then(|| &self.q[self.head as usize])
    }

    /// Takes the frame at the head; the next one's wait starts at `now_ms`.
    pub fn pop(&mut self, now_ms: u32) -> Option<TxFrame> {
        let f = *self.front()?;
        self.head = ((self.head as usize + 1) % N) as u8;
        self.len -= 1;
        self.head_since = now_ms;
        Some(f)
    }

    /// Has the head frame waited `limit_ms` for a clear channel?
    pub fn head_expired(&self, now_ms: u32, limit_ms: u32) -> bool {
        self.len > 0 && now_ms.wrapping_sub(self.head_since) >= limit_ms
    }

    /// The head frame waited out the channel: dropped and counted.
    pub fn drop_busy(&mut self, now_ms: u32) {
        if self.pop(now_ms).is_some() {
            self.drop_one(|x| &mut x.busy);
        }
    }

    /// A frame taken for sending was refused by the radio (or never keyed).
    pub fn note_refused(&mut self) {
        self.drop_one(|x| &mut x.refused);
    }

    /// Empties the queue (KISS turned off or Return received). Not counted as drops.
    pub fn clear(&mut self) {
        self.head = 0;
        self.len = 0;
    }

    /// True once after a Return (0xFF) frame.
    pub fn take_exit(&mut self) -> bool {
        core::mem::take(&mut self.exit)
    }

    /// The drops since the last report, when there are any and `min_gap_ms` has passed since the last one, with
    /// the totals since power-on: for one log line, however fast a host sends.
    pub fn take_report(&mut self, now_ms: u32, min_gap_ms: u32) -> Option<(Drops, Drops)> {
        if self.pending.total() == 0 || now_ms.wrapping_sub(self.last_report) < min_gap_ms {
            return None;
        }
        self.last_report = now_ms;
        Some((core::mem::take(&mut self.pending), self.totals))
    }

    /// Drops since power-on.
    pub fn totals(&self) -> Drops {
        self.totals
    }
}

#[cfg(test)]
mod tnc_tests {
    use super::*;
    extern crate std;

    /// A KISS data frame for port 0 of `n` bytes, each `fill`.
    fn data(n: usize, fill: u8) -> std::vec::Vec<u8> {
        let mut v = std::vec::Vec::new();
        encode(0, &std::vec![fill; n], |b| v.push(b));
        v
    }

    fn feed(t: &mut Tnc, bytes: &[u8], now: u32) {
        for &b in bytes {
            t.byte_in(b, now);
        }
    }

    fn tnc() -> Tnc {
        Tnc::new(Params::default())
    }

    #[test]
    fn back_to_back_frames_are_all_queued_in_order() {
        let mut t = tnc();
        for i in 0..TX_DEPTH as u8 {
            feed(&mut t, &data(20 + i as usize, i + 1), 0);
        }
        assert_eq!(t.queued(), TX_DEPTH);
        for i in 0..TX_DEPTH as u8 {
            let f = t.pop(0).unwrap();
            assert_eq!((f.len, f.b[0]), (20 + i as u16, i + 1));
        }
        assert!(t.pop(0).is_none());
        assert_eq!(t.totals(), Drops::default());
    }

    #[test]
    fn a_full_queue_is_counted_not_silent() {
        let mut t = tnc();
        for _ in 0..TX_DEPTH + 3 {
            feed(&mut t, &data(20, 7), 0);
        }
        assert_eq!(t.queued(), TX_DEPTH);
        assert_eq!(t.totals().full, 3);
        let (now, tot) = t.take_report(10_000, 5_000).unwrap();
        assert_eq!((now.full, tot.full), (3, 3));
        assert!(t.take_report(20_000, 5_000).is_none(), "reported once");
    }

    #[test]
    fn the_queue_wraps_around() {
        let mut t = tnc();
        for round in 0..3u8 {
            for i in 0..TX_DEPTH as u8 {
                feed(&mut t, &data(16, round * 10 + i), 0);
            }
            for i in 0..TX_DEPTH as u8 {
                assert_eq!(t.pop(0).unwrap().b[0], round * 10 + i);
            }
        }
    }

    #[test]
    fn reports_are_rate_limited() {
        let mut t = tnc();
        t.note_refused();
        assert!(t.take_report(6_000, 5_000).is_some());
        t.note_refused();
        assert!(t.take_report(7_000, 5_000).is_none(), "too soon");
        let (now, tot) = t.take_report(12_000, 5_000).unwrap();
        assert_eq!((now.refused, tot.refused), (1, 2));
    }

    #[test]
    fn txtail_is_kept_per_frame() {
        let mut t = tnc();
        feed(&mut t, &[FEND, 4, 20, FEND], 0); // TXTAIL 200 ms
        feed(&mut t, &data(20, 1), 0);
        feed(&mut t, &[FEND, 4, 0, FEND], 0); // TXTAIL 0
        feed(&mut t, &data(20, 2), 0);
        assert_eq!(t.pop(0).unwrap().tx_tail, 20);
        assert_eq!(t.pop(0).unwrap().tx_tail, 0);
    }

    #[test]
    fn return_leaves_kiss_and_drops_the_queue() {
        let mut t = tnc();
        feed(&mut t, &data(20, 1), 0);
        assert!(!t.take_exit());
        feed(&mut t, &[FEND, 0xFF, FEND], 0);
        assert!(t.take_exit());
        assert!(!t.take_exit(), "once");
        assert!(t.is_empty());
        assert_eq!(t.totals(), Drops::default(), "not a drop");
    }

    #[test]
    fn return_for_another_port_nibble_is_not_return() {
        let mut t = tnc();
        feed(&mut t, &[FEND, 0x1F, FEND], 0); // port 1, command 15
        assert!(!t.take_exit());
    }

    #[test]
    fn a_head_frame_waits_from_when_it_became_head() {
        let mut t = tnc();
        feed(&mut t, &data(20, 1), 1_000);
        feed(&mut t, &data(20, 2), 3_000);
        assert!(!t.head_expired(5_999, 5_000));
        assert!(t.head_expired(6_000, 5_000));
        t.pop(6_000);
        assert!(!t.head_expired(10_999, 5_000), "the second frame's wait started when it became head");
        t.drop_busy(11_000);
        assert_eq!(t.totals().busy, 1);
        assert!(t.is_empty());
        assert!(!t.head_expired(99_000, 5_000), "nothing waiting");
    }

    #[test]
    fn short_frames_and_other_ports_are_handled() {
        let mut t = tnc();
        feed(&mut t, &data(14, 1), 0);
        assert_eq!((t.queued(), t.totals().short), (0, 1));
        let mut other = std::vec::Vec::new();
        encode(3, &[1u8; 20], |b| other.push(b));
        feed(&mut t, &other, 0);
        assert_eq!(t.queued(), 0);
        feed(&mut t, &data(FRAME_MAX, 9), 0);
        assert_eq!(t.front().unwrap().len as usize, FRAME_MAX);
    }

    #[test]
    fn a_data_frame_over_frame_max_is_dropped_not_fatal() {
        // The decoder's buffer once held one byte more than FRAME_MAX, so a host could send a
        // 329-byte data frame and the queue's 328-byte store panicked. It is dropped instead.
        let mut t = tnc();
        feed(&mut t, &data(FRAME_MAX + 1, 9), 0);
        assert_eq!(t.queued(), 0);
        assert!(t.front().is_none());
    }

    #[test]
    fn txdelay_is_taken_when_queued() {
        let mut t = tnc();
        feed(&mut t, &[FEND, 1, 10, FEND], 0);
        feed(&mut t, &data(20, 1), 0);
        feed(&mut t, &[FEND, 1, 80, FEND], 0);
        feed(&mut t, &data(20, 2), 0);
        assert_eq!(t.pop(0).unwrap().tx_delay, 10);
        assert_eq!(t.pop(0).unwrap().tx_delay, 80);
    }
}
