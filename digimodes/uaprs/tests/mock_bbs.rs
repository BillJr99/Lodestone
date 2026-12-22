//! M5 Packet: mock BBS for host tests (connected-mode peer exists in ax25-connected-core tests).
//!
//! A mock BBS for the BBS terminal slice: a scripted packet BBS that answers line commands over the
//! existing AX.25 connected core. The tests here drive two `conn::Session`s across a wire loop, so
//! every command and reply crosses as real connected-mode frames (SABM/UA, I-frames with RR acks,
//! REJ, DISC/UA) exactly as the radio will send them. Each exchange is recorded as a transcript, and
//! every frame that crosses the wire is recorded too, so tests can check the frames themselves.
//!
//! The BBS behaves like a real one: it asks for a callsign on connect, ends every reply with a
//! prompt (`BBS> `), and queues its output, handing the session at most `BUFFER_BYTES` at a time and
//! only when the previous piece has been acknowledged. The wire can lose, reorder and swallow frames
//! on a script (no randomness), and `elapse` moves the clock and ticks both sessions, so retries,
//! REJ recovery and the retry limit are exercised.
//!
//! Scope: host tests only, no radio code and no hardware, so this costs 0 B of radio RAM and never
//! keys a transmitter. It is the test partner for the on-radio BBS terminal.
//!
//! Flows: login (connect, callsign, welcome), list (L), read (R n), send (S text), logout (B + DISC).

use uaprs::ax25::Address;
use uaprs::conn::{self as conn, BUFFER_BYTES, Ctrl, Event, RawFrame, SendError};

/// What the BBS prints when it wants a command.
const PROMPT: &str = "BBS> ";
/// What the BBS prints when it wants the user's callsign.
const LOGIN_PROMPT: &str = "Enter callsign: ";
/// The most rounds the wire may take to go quiet; more fails the test instead of truncating.
const SETTLE_CAP: usize = 400;

/// A transcript line: which side spoke (`"STN"` or `"BBS"`) and the text.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Line {
    pub from: &'static str,
    pub text: String,
}

/// One frame that was offered to the wire, and whether the wire lost it.
#[derive(Clone, Copy, Debug)]
struct Seen {
    from_bbs: bool,
    ctrl: Ctrl,
    poll_final: bool,
    info_len: usize,
    dropped: bool,
}

/// Set the H bit on every repeater of a frame, as the digipeaters do when they retransmit it (AX.25 v2.2 3.12.4).
fn repeated(bytes: &[u8]) -> Vec<u8> {
    let mut out = bytes.to_vec();
    for j in 0..RawFrame::parse(bytes).expect("a valid frame").digis().len() {
        out[14 + 7 * j + 6] |= 0x80;
    }
    out
}

/// The scripted wire. Indexes count from the moment the wire was created (a fresh `Wire::default()`
/// restarts them): `drop_i` and `swap_i` count I-frames the BBS sends, `drop_rr` counts RR frames
/// the station sends. `deaf_bbs` loses everything the station sends.
#[derive(Default)]
struct Wire {
    log: Vec<Seen>,
    drop_i: Vec<usize>,
    drop_rr: Vec<usize>,
    /// Swap this BBS I-frame with the next one when both leave in the same burst.
    swap_i: Option<usize>,
    deaf_bbs: bool,
    i_seen: usize,
    rr_seen: usize,
    /// The route of every frame offered, in step with `log` ("" when it has no repeaters).
    vias: Vec<String>,
    /// After this many BBS I-frames have been carried, hand the BBS a bad N(R), so it resets the link (AX.25 6.5).
    poison_bbs_after: Option<usize>,
    /// The same for the station.
    poison_station_after: Option<usize>,
    /// Lose this many UA frames the station sends.
    drop_ua: usize,
}

fn is_i(bytes: &[u8]) -> bool {
    RawFrame::parse(bytes).is_some_and(|f| matches!(f.ctrl, Ctrl::I { .. }))
}

impl Wire {
    /// Apply the scripted swap to one burst of BBS frames.
    fn reorder(&mut self, frames: &mut [Vec<u8>]) {
        let Some(k) = self.swap_i else { return };
        let at: Vec<usize> = frames.iter().enumerate().filter(|(_, f)| is_i(f)).map(|(n, _)| n).collect();
        if let Some(j) = k.checked_sub(self.i_seen) {
            if j + 1 < at.len() {
                frames.swap(at[j], at[j + 1]);
                self.swap_i = None;
            }
        }
    }

    /// Whether the wire loses this frame.
    fn judge(&mut self, from_station: bool, ctrl: Ctrl) -> bool {
        if from_station {
            if ctrl == Ctrl::Ua && self.drop_ua > 0 {
                self.drop_ua -= 1;
                return true;
            }
            let rr = matches!(ctrl, Ctrl::Rr { .. });
            let nth = self.rr_seen;
            if rr {
                self.rr_seen += 1;
            }
            self.deaf_bbs || (rr && self.drop_rr.contains(&nth))
        } else {
            let i = matches!(ctrl, Ctrl::I { .. });
            let nth = self.i_seen;
            if i {
                self.i_seen += 1;
            }
            i && self.drop_i.contains(&nth)
        }
    }
}

/// One end of the connected link: its session, the frames it wants sent, and how the link ended.
struct Peer {
    session: conn::Session,
    connected: bool,
    /// Serialized frames the session has produced and the wire has not carried yet.
    outbox: Vec<Vec<u8>>,
    /// How the link ended, once it has.
    ended: Option<conn::Reason>,
    /// Every link reset this side reported (AX.25 6.5), as the `lost` flag.
    resets: Vec<bool>,
}

impl Peer {
    fn new(ours: Address, theirs: Address) -> Self {
        Self::with(conn::Session::new(ours, theirs))
    }

    fn with(session: conn::Session) -> Self {
        Self { session, connected: false, outbox: Vec::new(), ended: None, resets: Vec::new() }
    }

    /// Take every event the session has: frames go to the outbox, state changes are noted, received
    /// data comes back in arrival order. Returns whether there was anything.
    fn pull(&mut self) -> (bool, Vec<Vec<u8>>) {
        let mut moved = false;
        let mut data = Vec::new();
        while let Some(event) = self.session.poll() {
            moved = true;
            match event {
                Event::SendBytes(f) => {
                    let mut buf = [0u8; BUFFER_BYTES + 64];
                    let len = f.write(&mut buf).expect("the frame fits the wire buffer");
                    self.outbox.push(buf[..len].to_vec());
                }
                Event::Connected => self.connected = true,
                Event::Reset { lost } => self.resets.push(lost),
                Event::Disconnected(why) => {
                    self.connected = false;
                    self.ended = Some(why);
                }
                Event::Data(d) => data.push(d.to_vec()),
            }
        }
        (moved, data)
    }
}

/// The mock BBS: a connected peer plus the messages it serves, the script that answers commands, and
/// the output it has queued for the session.
struct Bbs {
    peer: Peer,
    /// The station's address, the sender of messages it posts.
    station: Address,
    /// The stored messages, in listing order (1-based to the user).
    messages: Vec<(Address, Vec<u8>)>,
    /// Output waiting for the session to take it.
    out: Vec<u8>,
    /// The command line being received (commands end with a carriage return).
    line: Vec<u8>,
    logged_in: bool,
}

impl Bbs {
    fn new(ours: Address, station: Address) -> Self {
        Self {
            peer: Peer::new(ours, station),
            station,
            messages: Vec::new(),
            out: Vec::new(),
            line: Vec::new(),
            logged_in: false,
        }
    }

    /// Add a message (from `from`, body `text`); returns its 1-based number.
    fn post(&mut self, from: Address, text: &[u8]) -> usize {
        self.messages.push((from, text.to_vec()));
        self.messages.len()
    }

    /// Queue text for the station.
    fn say(&mut self, text: &[u8]) {
        self.out.extend_from_slice(text);
    }

    /// The link came up: banner and callsign prompt.
    fn on_connect(&mut self) {
        self.logged_in = false;
        self.line.clear();
        self.say(b"*** LODESTONE MOCK BBS\r\n");
        self.say(LOGIN_PROMPT.as_bytes());
    }

    /// The welcome after a good callsign.
    fn welcome(&self) -> String {
        format!("{} messages.  L=list  R n=read  S text=send  B=bye\r\n", self.messages.len())
    }

    /// Take received bytes; every carriage return ends a command line.
    fn receive(&mut self, chunk: &[u8]) {
        for &b in chunk {
            match b {
                b'\r' => {
                    let line = std::mem::take(&mut self.line);
                    self.answer(&line);
                }
                b'\n' => {}
                _ => self.line.push(b),
            }
        }
    }

    /// Answer one received command line by queueing the reply and the prompt.
    fn answer(&mut self, line: &[u8]) {
        let text = String::from_utf8_lossy(line).into_owned();
        let cmd = text.trim();
        if !self.logged_in {
            if Address::from_text(cmd.as_bytes()).is_some() {
                self.logged_in = true;
                let welcome = self.welcome();
                self.say(welcome.as_bytes());
                self.say(PROMPT.as_bytes());
            } else {
                self.say(b"Bad callsign\r\n");
                self.say(LOGIN_PROMPT.as_bytes());
            }
            return;
        }
        let mut prompt = true;
        let reply = match cmd {
            "L" | "l" => {
                let mut s = String::from("Messages:\r\n");
                for (n, (from, body)) in self.messages.iter().enumerate() {
                    let body = String::from_utf8_lossy(body);
                    let preview: String = body.chars().take(30).collect();
                    s.push_str(&format!(" {}. {}: {}\r\n", n + 1, from, preview));
                }
                s.push_str("End of list\r\n");
                s
            }
            "B" | "b" => {
                prompt = false;
                "73  Goodbye\r\n".to_string()
            }
            _ if cmd.len() >= 2 && cmd.as_bytes()[..2].eq_ignore_ascii_case(b"R ") => {
                let n: usize = cmd[2..].trim().parse().unwrap_or(0);
                match self.messages.get(n.wrapping_sub(1)) {
                    Some((from, body)) if n != 0 => {
                        let body = String::from_utf8_lossy(body);
                        format!("Message {} from {}\r\n{}\r\n", n, from, body)
                    }
                    _ => "No such message\r\n".to_string(),
                }
            }
            _ if cmd.len() >= 2 && cmd.as_bytes()[..2].eq_ignore_ascii_case(b"S ") => {
                let body = cmd.as_bytes()[2..].to_vec();
                let n = self.post(self.station, &body);
                format!("Stored as message {n}\r\n")
            }
            "" => String::new(),
            _ => "Unknown command\r\n".to_string(),
        };
        self.say(reply.as_bytes());
        if prompt {
            self.say(PROMPT.as_bytes());
        }
    }

    /// Hand the session the next piece of queued output (at most `BUFFER_BYTES`), if it can take
    /// one: the session refuses a new piece until the last one is acknowledged. Returns whether it
    /// took one.
    fn pump(&mut self, now: u32) -> bool {
        if self.out.is_empty() {
            return false;
        }
        let n = self.out.len().min(BUFFER_BYTES);
        match self.peer.session.send(&self.out[..n], now) {
            Ok(()) => {
                self.out = self.out.split_off(n);
                true
            }
            Err(SendError::Busy) => false,
            Err(SendError::Disconnected) => {
                self.out.clear();
                false
            }
            Err(SendError::TooLong) => unreachable!("pieces are at most BUFFER_BYTES"),
        }
    }
}

/// The terminal playing the user: a station peer, the BBS, the wire between them, and the transcript.
struct Terminal {
    station: Peer,
    /// Data the station received and has not yet put in the transcript.
    rx: Vec<u8>,
    bbs: Bbs,
    wire: Wire,
    transcript: Vec<Line>,
    now: u32,
    /// The station's callsign, sent at login.
    call: String,
    /// The BBS and station addresses.
    addrs: (Address, Address),
    /// Command lines the station has sent, one I-frame each.
    sent_lines: usize,
}

impl Terminal {
    fn new(bbs_call: &[u8], station_call: &[u8]) -> Self {
        Self::with_path(bbs_call, station_call, &[])
    }

    /// The station reaches the BBS through these digipeaters (at most two); the wire repeats every frame that names
    /// them, and the BBS learns the way back from the connect request.
    fn with_path(bbs_call: &[u8], station_call: &[u8], path: &[&[u8]]) -> Self {
        let bbs = Address::from_text(bbs_call).unwrap();
        let station = Address::from_text(station_call).unwrap();
        let path: Vec<Address> = path.iter().map(|p| Address::from_text(p).unwrap()).collect();
        Self {
            addrs: (bbs, station),
            sent_lines: 0,
            station: Peer::with(conn::Session::new_with_path(station, bbs, &path).unwrap()),
            rx: Vec::new(),
            bbs: Bbs::new(bbs, station),
            wire: Wire::default(),
            transcript: Vec::new(),
            now: 0,
            call: String::from_utf8(station_call.to_vec()).unwrap(),
        }
    }

    /// Collect one side's events; the BBS reacts to what it received. Returns whether there were any.
    fn pull(&mut self, bbs_side: bool) -> bool {
        if bbs_side {
            let was = self.bbs.peer.connected;
            let resets = self.bbs.peer.resets.len();
            let (moved, data) = self.bbs.peer.pull();
            // A real BBS loses the unsent rest of its reply when the link resets under it.
            if self.bbs.peer.resets[resets..].contains(&true) {
                self.bbs.out.clear();
            }
            if !was && self.bbs.peer.connected {
                self.bbs.on_connect();
            }
            for chunk in &data {
                self.bbs.receive(chunk);
            }
            moved
        } else {
            let (moved, data) = self.station.pull();
            for chunk in data {
                self.rx.extend_from_slice(&chunk);
            }
            moved
        }
    }

    /// Carry one side's pending frames across the wire (through its faults), recording each, and let
    /// the receiving side react after every frame. Returns whether there was anything to carry.
    fn flush(&mut self, from_station: bool) -> bool {
        let outbox = if from_station { &mut self.station.outbox } else { &mut self.bbs.peer.outbox };
        let mut frames = std::mem::take(outbox);
        if frames.is_empty() {
            return false;
        }
        if !from_station {
            self.wire.reorder(&mut frames);
        }
        for bytes in frames {
            let (ctrl, poll_final, info_len) = {
                let f = RawFrame::parse(&bytes).expect("the session wrote a valid frame");
                (f.ctrl, f.poll_final, f.info.len())
            };
            let dropped = self.wire.judge(from_station, ctrl);
            self.wire.log.push(Seen { from_bbs: !from_station, ctrl, poll_final, info_len, dropped });
            let via: Vec<String> =
                RawFrame::parse(&bytes).unwrap().digis().iter().map(|d| d.to_string()).collect();
            let routed = !via.is_empty();
            self.wire.vias.push(via.join(","));
            if !dropped {
                let to = if from_station { &mut self.bbs.peer.session } else { &mut self.station.session };
                if routed {
                    // The receiver may hear the frame before the repeaters set their H bits; it must ignore it.
                    to.feed(&bytes, self.now);
                    self.pull(from_station);
                }
                let to = if from_station { &mut self.bbs.peer.session } else { &mut self.station.session };
                to.feed(&repeated(&bytes), self.now);
                self.pull(from_station);
                if !from_station {
                    self.poison(ctrl);
                }
            }
        }
        true
    }

    /// After a BBS I-frame has been carried, feed one side an acknowledgment of frames never sent (a bad N(R)), so
    /// that it resets the link with a SABM (AX.25 v2.2 6.5, SDL error J).
    fn poison(&mut self, ctrl: Ctrl) {
        let Ctrl::I { ns, .. } = ctrl else { return };
        let carried = self.wire.log.iter().filter(|s| s.from_bbs && matches!(s.ctrl, Ctrl::I { .. })).count();
        let (bbs, station) = self.addrs;
        if self.wire.poison_bbs_after == Some(carried) {
            self.wire.poison_bbs_after = None;
            // V(A) is at most three behind this frame, so ns + 3 is past V(S) whatever the window holds.
            let f = RawFrame::new(bbs, station, Ctrl::Rr { nr: (ns + 3) & 7 }, conn::CommandResponse::Response);
            let mut buf = [0u8; 32];
            let n = f.write(&mut buf).unwrap();
            self.bbs.peer.session.feed(&buf[..n], self.now);
            self.pull(true);
        }
        if self.wire.poison_station_after == Some(carried) {
            self.wire.poison_station_after = None;
            // Every command line was one acknowledged I-frame, so V(A) is their count and the next number is bad.
            let nr = ((self.sent_lines + 1) & 7) as u8;
            let f = RawFrame::new(station, bbs, Ctrl::Rr { nr }, conn::CommandResponse::Response);
            let mut buf = [0u8; 32];
            let n = f.write(&mut buf).unwrap();
            self.station.session.feed(&buf[..n], self.now);
            self.pull(false);
        }
    }

    /// Put what the station received in the transcript as one BBS line.
    fn note_rx(&mut self) {
        if !self.rx.is_empty() {
            let text = String::from_utf8_lossy(&std::mem::take(&mut self.rx)).into_owned();
            self.transcript.push(Line { from: "BBS", text });
        }
    }

    /// Run the wire until nothing moves. More than `cap` rounds fails the test.
    fn settle_within(&mut self, cap: usize) {
        for _ in 0..cap {
            let mut moved = self.bbs.pump(self.now);
            moved |= self.pull(true);
            moved |= self.pull(false);
            moved |= self.flush(true);
            moved |= self.flush(false);
            if !moved {
                self.note_rx();
                return;
            }
        }
        panic!("the wire never went quiet in {cap} rounds");
    }

    fn settle(&mut self) {
        self.settle_within(SETTLE_CAP);
    }

    /// Let time pass: both sessions see the new time, then the wire runs until quiet.
    fn elapse(&mut self, ms: u32) {
        self.now = self.now.wrapping_add(ms);
        self.station.session.tick(self.now);
        self.bbs.peer.session.tick(self.now);
        self.settle();
    }

    /// Connect the link and let the BBS print its banner and callsign prompt.
    fn dial(&mut self) {
        self.station.session.connect(self.now);
        self.settle();
        assert!(self.station.connected, "station connected");
        assert!(self.bbs.peer.connected, "BBS connected");
    }

    /// Dial and log in.
    fn connect(&mut self) {
        self.dial();
        let call = self.call.clone();
        self.cmd(&call);
    }

    /// Send a command line from the user and run every reply.
    fn cmd(&mut self, text: &str) {
        let mut line = text.as_bytes().to_vec();
        line.push(b'\r');
        self.station.session.send(&line, self.now).expect("the station can send once the wire is quiet");
        self.sent_lines += 1;
        self.transcript.push(Line { from: "STN", text: text.to_string() });
        self.settle();
    }

    /// Sign off: the station sends DISC and both sides run the release.
    fn disconnect(&mut self) {
        self.station.session.disconnect(self.now);
        self.settle();
    }

    /// Everything the BBS said since the user's last line.
    fn reply(&self) -> String {
        let from = self.transcript.iter().rposition(|l| l.from == "STN").map_or(0, |i| i + 1);
        self.transcript[from..].iter().filter(|l| l.from == "BBS").map(|l| l.text.as_str()).collect()
    }

    /// The wire log as text, one frame per line, for failure messages.
    fn dump_log(&self) -> String {
        self.wire
            .log
            .iter()
            .map(|s| {
                format!(
                    "{} {:?} pf={} info={}{}\n",
                    if s.from_bbs { "BBS->STN" } else { "STN->BBS" },
                    s.ctrl,
                    s.poll_final,
                    s.info_len,
                    if s.dropped { " DROPPED" } else { "" }
                )
            })
            .collect()
    }

    /// Forget the transcript and the wire log, so a test sees only what comes next.
    fn start_fresh(&mut self, wire: Wire) {
        self.transcript.clear();
        self.wire = wire;
    }

    /// The I-frames the BBS put on the wire, in the order they went.
    fn bbs_i(&self) -> Vec<Seen> {
        self.wire.log.iter().copied().filter(|s| s.from_bbs && matches!(s.ctrl, Ctrl::I { .. })).collect()
    }

    /// The RR and REJ frames the station sent, as (name, N(R) relative to `base`).
    fn station_acks(&self, base: u8) -> Vec<(&'static str, u8)> {
        self.wire
            .log
            .iter()
            .filter(|s| !s.from_bbs)
            .filter_map(|s| match s.ctrl {
                Ctrl::Rr { nr } => Some(("RR", nr.wrapping_sub(base) & 7)),
                Ctrl::Rnr { nr } => Some(("RNR", nr.wrapping_sub(base) & 7)),
                Ctrl::Rej { nr } => Some(("REJ", nr.wrapping_sub(base) & 7)),
                Ctrl::I { .. } => None,
                other => panic!("unexpected station frame {other:?}"),
            })
            .collect()
    }
}

fn ns(s: &Seen) -> u8 {
    match s.ctrl {
        Ctrl::I { ns, .. } => ns,
        other => panic!("not an I-frame: {other:?}"),
    }
}

/// N(S) of each frame relative to the first one.
fn rel_ns(frames: &[Seen]) -> Vec<u8> {
    let base = ns(&frames[0]);
    frames.iter().map(|s| ns(s).wrapping_sub(base) & 7).collect()
}

/// The most I-frames that were ever unacknowledged at once, from the wire log of a run without loss.
fn max_outstanding(log: &[Seen]) -> usize {
    let base = log
        .iter()
        .find_map(|s| match (s.from_bbs, s.ctrl) {
            (true, Ctrl::I { ns, .. }) => Some(ns),
            _ => None,
        })
        .expect("an I-frame went by");
    let (mut sent, mut acked, mut worst) = (0usize, 0usize, 0usize);
    for s in log {
        match (s.from_bbs, s.ctrl) {
            (true, Ctrl::I { .. }) => {
                sent += 1;
                worst = worst.max(sent - acked);
            }
            (false, Ctrl::Rr { nr }) => {
                acked += usize::from(nr.wrapping_sub(base.wrapping_add(acked as u8)) & 7);
            }
            _ => {}
        }
    }
    worst
}

fn addr(t: &[u8]) -> Address {
    Address::from_text(t).unwrap()
}

/// A body of `n` letters, so a lost or repeated piece shows up as a different string.
fn body(n: usize) -> String {
    (0..n).map(|i| char::from(b'a' + (i % 26) as u8)).collect()
}

/// What `R 1` answers for a posted body.
fn read_reply(text: &str) -> String {
    format!("Message 1 from K1ABC-2\r\n{text}\r\n{PROMPT}")
}

/// A logged-in terminal with one posted message of `n` letters, the wire log fresh, and its script set.
fn with_message(n: usize, wire: Wire) -> (Terminal, String) {
    with_message_via(n, wire, &[])
}

/// The same, with the station reaching the BBS through digipeaters.
fn with_message_via(n: usize, wire: Wire, path: &[&[u8]]) -> (Terminal, String) {
    let mut t = Terminal::with_path(b"BBS-1", b"N0CALL-1", path);
    t.connect();
    let text = body(n);
    t.bbs.post(addr(b"K1ABC-2"), text.as_bytes());
    t.start_fresh(wire);
    (t, read_reply(&text))
}

#[test]
fn mock_bbs_login_asks_for_a_callsign() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.dial();
    let banner = &t.transcript[0];
    assert_eq!(banner.from, "BBS");
    assert!(banner.text.contains("LODESTONE MOCK BBS"), "{}", banner.text);
    assert!(banner.text.ends_with(LOGIN_PROMPT), "{}", banner.text);

    t.cmd("!!");
    assert!(t.reply().starts_with("Bad callsign"), "{}", t.reply());
    assert!(t.reply().ends_with(LOGIN_PROMPT), "{}", t.reply());

    t.cmd("N0CALL-1");
    assert!(t.reply().contains("L=list"), "{}", t.reply());
    assert!(t.reply().ends_with(PROMPT), "{}", t.reply());
}

#[test]
fn mock_bbs_login_greets() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    assert!(t.station.connected && t.bbs.peer.connected, "both ends connected");
    assert!(t.transcript.iter().any(|l| l.from == "BBS" && l.text.contains("LODESTONE MOCK BBS")));
    assert!(t.transcript.iter().any(|l| l.from == "BBS" && l.text.contains("L=list")));
}

#[test]
fn mock_bbs_prompt_follows_every_reply() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.bbs.post(addr(b"K1ABC-2"), b"One");
    for c in ["L", "R 1", "R 9", "S hi", "X", ""] {
        t.cmd(c);
        assert!(t.reply().ends_with(PROMPT), "after {c:?}: {}", t.reply());
    }
    t.cmd("B");
    assert!(t.reply().contains("Goodbye"));
    assert!(!t.reply().ends_with(PROMPT), "no prompt after goodbye");
}

#[test]
fn mock_bbs_lists_messages() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.bbs.post(addr(b"K1ABC-2"), b"Hello from K1ABC");
    t.bbs.post(addr(b"W1XYZ-3"), b"Second message");

    t.cmd("L");
    let list = t.reply();
    assert!(list.contains(" 1. K1ABC-2: Hello from K1ABC\r\n"), "{list}");
    assert!(list.contains(" 2. W1XYZ-3: Second message\r\n"), "{list}");
    assert!(list.contains("End of list"), "{list}");
}

#[test]
fn mock_bbs_reads_by_number() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.bbs.post(addr(b"K1ABC-2"), b"First body");
    t.bbs.post(addr(b"W1XYZ-3"), b"Second body");

    t.cmd("R 2");
    assert!(t.reply().contains("Message 2 from W1XYZ-3"), "{}", t.reply());
    assert!(t.reply().contains("Second body"), "{}", t.reply());

    t.cmd("R 9");
    assert!(t.reply().contains("No such message"));
}

#[test]
fn mock_bbs_stores_a_sent_message() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    let before = t.bbs.messages.len();
    t.cmd("S A test message to the BBS");
    assert_eq!(t.bbs.messages.len(), before + 1, "BBS stored the message");
    assert_eq!(&t.bbs.messages[before].1, b"A test message to the BBS");
    assert_eq!(t.bbs.messages[before].0, addr(b"N0CALL-1"), "stored from the station");
    assert!(t.reply().contains("Stored as message 1"));
}

#[test]
fn mock_bbs_logs_out() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.cmd("B");
    assert!(t.reply().contains("Goodbye"));
    t.disconnect();
    assert_eq!(t.station.ended, Some(conn::Reason::LocalRelease));
    assert_eq!(t.bbs.peer.ended, Some(conn::Reason::PeerRelease));
}

#[test]
fn mock_bbs_full_flow_transcript() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.bbs.post(addr(b"K1ABC-2"), b"First");
    t.bbs.post(addr(b"W1XYZ-3"), b"Second");

    t.cmd("L");
    t.cmd("R 1");
    t.cmd("R 2");
    t.cmd("S A reply to the BBS");
    t.cmd("B");
    t.disconnect();

    assert_eq!(t.bbs.messages.len(), 3, "two posted plus one sent");
    let first_stn = t.transcript.iter().position(|l| l.from == "STN").unwrap();
    let first_bbs = t.transcript.iter().position(|l| l.from == "BBS").unwrap();
    assert!(first_bbs < first_stn, "the banner precedes the first command");
    let stn: Vec<&str> = t.transcript.iter().filter(|l| l.from == "STN").map(|l| l.text.as_str()).collect();
    assert_eq!(stn, ["N0CALL-1", "L", "R 1", "R 2", "S A reply to the BBS", "B"]);
}

// Long output (M3): the BBS queues it and feeds the session in pieces as each one is acknowledged.

#[test]
fn mock_bbs_long_list_is_sent_in_pieces() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    for n in 1..=10 {
        t.bbs.post(addr(b"K1ABC-2"), format!("Message number {n} with some text to fill the preview").as_bytes());
    }
    t.start_fresh(Wire::default());

    t.cmd("L");
    let list = t.reply();
    assert!(list.len() > BUFFER_BYTES, "the listing is longer than one session buffer: {}", list.len());
    let mut at = 0;
    for n in 1..=10 {
        let line = format!(" {n}. K1ABC-2: Message number {n} ");
        let found = list[at..].find(&line).unwrap_or_else(|| panic!("line {n} in order: {list}"));
        at += found + line.len();
    }
    assert!(list.contains("End of list"), "{list}");
    assert!(list.ends_with(PROMPT), "{list}");
    let frames = t.bbs_i();
    assert_eq!(frames.len(), list.len().div_ceil(64), "every byte went out in 64-byte I-frames");
    assert!(frames.iter().all(|s| s.info_len <= 64));
}

#[test]
fn mock_bbs_long_read_body_arrives_whole() {
    let (mut t, expected) = with_message(600, Wire::default());
    t.cmd("R 1");
    assert_eq!(t.reply(), expected);
    assert_eq!(t.bbs_i().len(), expected.len().div_ceil(64));
}

// Frame level (M2): what actually crosses the wire.

#[test]
fn mock_bbs_reply_splits_into_64_byte_frames_with_rr_acks() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.start_fresh(Wire::default());
    t.bbs.say(&[b'x'; 200]);
    t.settle();

    let frames = t.bbs_i();
    let lens: Vec<usize> = frames.iter().map(|s| s.info_len).collect();
    assert_eq!(lens, [64, 64, 64, 8], "one send of 200 bytes is four I-frames");
    assert_eq!(rel_ns(&frames), [0, 1, 2, 3], "N(S) counts up");
    let base = ns(&frames[0]);
    assert_eq!(t.station_acks(base), [("RR", 1), ("RR", 2), ("RR", 3), ("RR", 4)], "one RR per frame, N(R) counts up");
    assert_eq!(max_outstanding(&t.wire.log), 4);
    assert!(frames.iter().all(|s| !s.poll_final && !s.dropped));
    assert_eq!(t.reply(), "x".repeat(200));
}

#[test]
fn mock_bbs_one_piece_in_flight_stalls_then_resumes() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.start_fresh(Wire::default());
    t.bbs.say(&[b'y'; 768]);

    // One piece is 256 B, four frames of 64; the session takes no second piece until it is all acked. This is
    // the one-piece-in-flight rule; the window itself is tested in conn.rs
    // (conn_sender_stops_at_four_outstanding_and_resumes_on_rr).
    assert!(t.bbs.pump(t.now), "the first piece goes in");
    assert_eq!(t.bbs.out.len(), 512);
    assert_eq!(t.bbs.peer.session.send(b"z", t.now), Err(SendError::Busy), "the session is full until acked");
    assert!(!t.bbs.pump(t.now), "the BBS waits");
    assert_eq!(t.bbs.out.len(), 512);

    t.settle();
    assert_eq!(t.reply(), "y".repeat(768));
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames), [0, 1, 2, 3, 4, 5, 6, 7, 0, 1, 2, 3], "N(S) wraps modulo 8 across pieces");
    assert!(frames.iter().all(|s| s.info_len == 64));
    assert_eq!(max_outstanding(&t.wire.log), 4, "one 256 B piece in flight is at most four frames");

    // Four frames leave before the first RR, and the fifth only after the fourth RR.
    let kinds: Vec<(bool, bool)> = t.wire.log.iter().map(|s| (s.from_bbs, matches!(s.ctrl, Ctrl::I { .. }))).collect();
    let first_rr = kinds.iter().position(|&(from_bbs, data)| !from_bbs && !data).unwrap();
    assert_eq!(kinds[..first_rr].iter().filter(|&&(_, data)| data).count(), 4);
    let fourth_rr = t.wire.log.iter().enumerate().filter(|(_, s)| !s.from_bbs).nth(3).unwrap().0;
    let fifth_i = t.wire.log.iter().enumerate().filter(|(_, s)| s.from_bbs && matches!(s.ctrl, Ctrl::I { .. })).nth(4).unwrap().0;
    assert!(fifth_i > fourth_rr, "resumes after the acks");
    let base = ns(&frames[0]);
    let acks: Vec<u8> = t.station_acks(base).iter().map(|&(_, nr)| nr).collect();
    assert_eq!(acks, [1, 2, 3, 4, 5, 6, 7, 0, 1, 2, 3, 4]);
}

// Loss, reordering and silence (M1): retries, REJ and the retry limit.

#[test]
fn mock_bbs_dropped_i_frame_is_recovered_by_rej() {
    let (mut t, expected) = with_message(200, Wire { drop_i: vec![2], ..Wire::default() });
    t.cmd("R 1");

    assert_eq!(t.reply(), expected, "the whole reply arrives once, in order");
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames[..4]), [0, 1, 2, 3]);
    let dropped: Vec<bool> = frames.iter().map(|s| s.dropped).collect();
    assert_eq!(dropped[..4], [false, false, true, false], "the third frame is lost");
    assert_eq!(rel_ns(&frames)[4..6], [2, 3], "the lost frame and the one after it are sent again");
    assert!(frames[4..].iter().all(|s| s.poll_final), "resent frames carry the poll bit");
    let base = ns(&frames[0]);
    assert!(t.station_acks(base).contains(&("REJ", 2)), "the gap is reported with REJ naming the first missing frame");
    assert!(t.station.ended.is_none() && t.bbs.peer.ended.is_none(), "the link stays up");
}

/// Regression for a core defect found by this test on 2026-12-08. Losing the second of the four frames of a
/// reply makes the receiver send REJ and the sender resend with the poll bit. Before the fix, `conn.rs`
/// answered each accepted polled frame RNR(F=1) then RR (AX.25 v2.2 6.4.2.1 wants RR), so the sender resent
/// the rest of its window again, and a stale duplicate four to six frames behind V(R) reset the link with a
/// DM (6.4.4.1 wants it discarded, with REJ once). Frame log of the failing run (N(R) relative to V(R)):
///
/// ```text
/// STN->BBS I { ns: 1, nr: 2 } pf=false info=4          the command "R 1\r"
/// BBS->STN Rr { nr: 2 } pf=false info=0
/// BBS->STN I { ns: 2, nr: 2 } pf=false info=64
/// BBS->STN I { ns: 3, nr: 2 } pf=false info=64 DROPPED
/// BBS->STN I { ns: 4, nr: 2 } pf=false info=64
/// BBS->STN I { ns: 5, nr: 2 } pf=false info=39
/// STN->BBS Rr { nr: 3 } pf=false info=0                 acks N(S)=2
/// STN->BBS Rej { nr: 3 } pf=false info=0                N(S)=4 is out of sequence: REJ 3 (correct, once)
/// BBS->STN I { ns: 3, nr: 2 } pf=true info=64           go-back-N resend, poll bit set
/// BBS->STN I { ns: 4, nr: 2 } pf=true info=64
/// BBS->STN I { ns: 5, nr: 2 } pf=true info=39
/// STN->BBS Rnr { nr: 4 } pf=true info=0                 accepted N(S)=3, but answered RNR (F=1)
/// STN->BBS Rr { nr: 4 } pf=false info=0                 then RR once the data is read
/// STN->BBS Rnr { nr: 5 } pf=true info=0
/// STN->BBS Rr { nr: 5 } pf=false info=0
/// STN->BBS Rnr { nr: 6 } pf=true info=0
/// STN->BBS Rr { nr: 6 } pf=false info=0
/// BBS->STN I { ns: 4, nr: 2 } pf=true info=64           RNR then RR: the BBS resends what is still unacked
/// BBS->STN I { ns: 5, nr: 2 } pf=true info=39
/// BBS->STN I { ns: 5, nr: 2 } pf=true info=39
/// STN->BBS Dm pf=true info=0                            stale N(S)=4 while V(R)=6: link reset
/// ```
///
/// Result then: station ended ProtocolError, BBS ended Refused. The fix is in `Session::accept_i`.
#[test]
fn mock_bbs_rej_recovery_after_a_middle_frame_is_lost_keeps_the_link_up() {
    let (mut t, expected) = with_message(200, Wire { drop_i: vec![1], ..Wire::default() });
    t.cmd("R 1");
    assert_eq!(t.reply(), expected, "the whole reply arrives once, in order");
    let base = ns(&t.bbs_i()[0]);
    assert_eq!(t.station_acks(base).last(), Some(&("RR", 4)), "everything is acknowledged");
    assert!(!t.station_acks(base).iter().any(|&(kind, _)| kind == "RNR"), "the station was never busy");
    assert!(
        t.station.ended.is_none() && t.bbs.peer.ended.is_none(),
        "station ended {:?}, BBS ended {:?}\n{}",
        t.station.ended,
        t.bbs.peer.ended,
        t.dump_log()
    );
}

#[test]
fn mock_bbs_dropped_last_i_frame_is_resent_on_timeout() {
    let (mut t, expected) = with_message(200, Wire { drop_i: vec![3], ..Wire::default() });
    t.cmd("R 1");
    assert!(t.reply().len() < expected.len(), "the tail is missing until the timer fires");
    assert_eq!(t.bbs_i().len(), 4);

    t.elapse(t.station.session.timeout_ms);
    assert_eq!(t.reply(), expected);
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames), [0, 1, 2, 3, 3], "only the lost frame is sent again");
    assert!(frames[4].poll_final, "the timeout resend polls");
    let base = ns(&frames[0]);
    assert_eq!(
        t.station_acks(base),
        [("RR", 1), ("RR", 2), ("RR", 3), ("RR", 4)],
        "no REJ was needed; the polled resend is accepted and answered RR F=1 (AX.25 v2.2 6.4.2.1)"
    );
    assert!(t.station.ended.is_none() && t.bbs.peer.ended.is_none(), "the link stays up");
}

#[test]
fn mock_bbs_dropped_rr_is_covered_by_the_next_rr() {
    let (mut t, expected) = with_message(130, Wire { drop_rr: vec![1], ..Wire::default() });
    t.cmd("R 1");
    assert_eq!(t.reply(), expected);
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames), [0, 1, 2], "nothing is sent again: RR 3 acknowledges frame 1 as well");
    assert_eq!(t.wire.log.iter().filter(|s| s.dropped).count(), 1);
    assert_eq!(t.bbs.peer.session.send(b"?", t.now), Ok(()), "the BBS session is free again");
}

#[test]
fn mock_bbs_dropped_final_rr_makes_the_bbs_poll() {
    let (mut t, expected) = with_message(130, Wire { drop_rr: vec![2], ..Wire::default() });
    t.cmd("R 1");
    assert_eq!(t.reply(), expected, "all three frames arrived");
    assert_eq!(t.bbs.peer.session.send(b"?", t.now), Err(SendError::Busy), "the last frame is still unacknowledged");

    t.elapse(t.station.session.timeout_ms);
    assert_eq!(t.reply(), expected, "the resend is not delivered twice");
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames), [0, 1, 2, 2]);
    assert!(frames[3].poll_final);
    let base = ns(&frames[0]);
    assert_eq!(
        t.station_acks(base),
        [("RR", 1), ("RR", 2), ("RR", 3), ("RR", 3)],
        "the duplicate is answered with RR, not taken as new"
    );
    assert_eq!(t.bbs.peer.session.send(b"?", t.now), Ok(()), "now everything is acknowledged");
}

#[test]
fn mock_bbs_reordered_frames_are_rejected_and_resent() {
    let (mut t, expected) = with_message(200, Wire { swap_i: Some(2), ..Wire::default() });
    t.cmd("R 1");

    assert_eq!(t.reply(), expected, "the reply is whole and in order");
    let frames = t.bbs_i();
    assert_eq!(rel_ns(&frames), [0, 1, 3, 2, 2, 3], "frames 2 and 3 cross swapped, then 2 and 3 are sent again");
    let base = ns(&frames[0]);
    assert_eq!(
        t.station_acks(base),
        [("RR", 1), ("RR", 2), ("REJ", 2), ("RR", 3), ("RR", 3), ("RR", 4)],
        "the early frame is rejected (6.4.4.1); the duplicate is only re-acknowledged; the polled resend is RR (6.4.2.1)"
    );
    assert!(t.station.ended.is_none() && t.bbs.peer.ended.is_none(), "the link stays up");
}

#[test]
fn mock_bbs_peer_that_never_answers_fails_the_link() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.connect();
    t.start_fresh(Wire { deaf_bbs: true, ..Wire::default() });
    t.cmd("L");

    let tries = usize::from(conn::MAX_RETRIES) + 1;
    let step = t.station.session.timeout_ms;
    let mut rounds = 0;
    while t.station.ended.is_none() {
        assert!(rounds < 2 * tries, "the link must fail after the retry limit");
        t.elapse(step);
        rounds += 1;
    }
    assert_eq!(rounds, tries, "the first timeout resends; the one after the last resend gives up");
    assert_eq!(t.station.ended, Some(conn::Reason::Timeout));
    assert!(!t.station.connected);
    assert_eq!(t.station.session.state(), conn::State::Disconnected);
    assert_eq!(t.station.session.send(b"L\r", t.now), Err(SendError::Disconnected));

    let sent: Vec<Seen> =
        t.wire.log.iter().copied().filter(|s| !s.from_bbs && matches!(s.ctrl, Ctrl::I { .. })).collect();
    assert_eq!(sent.len(), tries, "the command and one resend per retry");
    assert!(sent.iter().all(|s| s.dropped && ns(s) == ns(&sent[0])), "every copy is the same frame");
    assert!(!sent[0].poll_final && sent[1..].iter().all(|s| s.poll_final));
}

#[test]
fn mock_bbs_unanswered_connect_times_out() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.wire.deaf_bbs = true;
    t.station.session.connect(t.now);
    t.settle();
    let tries = usize::from(conn::MAX_RETRIES) + 1;
    let step = t.station.session.timeout_ms;
    let mut rounds = 0;
    while t.station.ended.is_none() {
        assert!(rounds < 2 * tries, "the connect must fail after the retry limit");
        t.elapse(step);
        rounds += 1;
    }
    assert_eq!(t.station.ended, Some(conn::Reason::Timeout));
    let sabms = t.wire.log.iter().filter(|s| !s.from_bbs && s.ctrl == Ctrl::Sabm).count();
    assert_eq!(sabms, tries);
    assert!(!t.bbs.peer.connected);
}

#[test]
#[should_panic(expected = "never went quiet")]
fn mock_bbs_settle_fails_instead_of_truncating() {
    let mut t = Terminal::new(b"BBS-1", b"N0CALL-1");
    t.station.session.connect(t.now);
    t.settle_within(1);
}

// Digipeater path (M5 slice 1): AX.25 v2.2 3.12.4 and 3.12.5. The wire plays the repeaters.

/// Every frame has its route, outbound as dialed and inbound reversed, and the link works end to end.
#[test]
fn mock_bbs_via_digipeaters_full_flow() {
    for (path, out, back) in [
        (&[b"WIDE1-1".as_slice()][..], "WIDE1-1", "WIDE1-1"),
        (&[b"WIDE1-1".as_slice(), b"WIDE2-1".as_slice()][..], "WIDE1-1,WIDE2-1", "WIDE2-1,WIDE1-1"),
    ] {
        let (mut t, expected) = with_message_via(150, Wire::default(), path);
        assert_eq!(t.station.session.timeout_ms, conn::t1_ms(path.len()));
        t.cmd("L");
        t.cmd("R 1");
        assert_eq!(t.reply(), expected);
        t.cmd("B");
        t.disconnect();
        assert_eq!(t.station.ended, Some(conn::Reason::LocalRelease));
        assert_eq!(t.bbs.peer.ended, Some(conn::Reason::PeerRelease));
        assert_eq!(t.bbs.peer.session.timeout_ms, conn::t1_ms(path.len()), "T1 follows the learned route");
        assert!(!t.wire.log.is_empty());
        for (seen, via) in t.wire.log.iter().zip(&t.wire.vias) {
            assert_eq!(via, if seen.from_bbs { back } else { out }, "{:?}", seen.ctrl);
        }
    }
}

/// The connect itself (SABM and UA) crosses the repeaters, and a frame heard before it is repeated is ignored.
#[test]
fn mock_bbs_connect_through_two_digipeaters() {
    let mut t = Terminal::with_path(b"BBS-1", b"N0CALL-1", &[b"WIDE1-1", b"WIDE2-1"]);
    t.dial();
    assert_eq!(t.wire.vias[..2], ["WIDE1-1,WIDE2-1", "WIDE2-1,WIDE1-1"]);
    assert_eq!((t.wire.log[0].ctrl, t.wire.log[1].ctrl), (Ctrl::Sabm, Ctrl::Ua));
}

#[test]
fn mock_bbs_via_digipeater_recovers_a_lost_frame() {
    let (mut t, expected) = with_message_via(200, Wire { drop_i: vec![2], ..Wire::default() }, &[b"WIDE1-1"]);
    t.cmd("R 1");
    assert_eq!(t.reply(), expected);
    assert!(t.station.connected && t.station.ended.is_none());
    assert!(t.station_acks(ns(&t.bbs_i()[0])).contains(&("REJ", 2)));
}

#[test]
fn mock_bbs_via_digipeater_unanswered_connect_uses_the_longer_t1() {
    let mut t = Terminal::with_path(b"BBS-1", b"N0CALL-1", &[b"WIDE1-1", b"WIDE2-1"]);
    t.wire.deaf_bbs = true;
    t.station.session.connect(t.now);
    t.settle();
    let step = t.station.session.timeout_ms;
    assert_eq!(step, 8_000);
    t.elapse(step - 1);
    assert_eq!(t.wire.log.len(), 1, "no resend before T1");
    t.elapse(1);
    assert_eq!(t.wire.log.len(), 2);
    assert!(t.wire.vias.iter().all(|v| v == "WIDE1-1,WIDE2-1"));
}

// Link reset (M5 slice 1): AX.25 v2.2 6.5 and 6.3.3. A bad N(R) or a SABM keeps the connection.

/// Frames the BBS carried before the reset must still make sense afterwards: the link comes back at N(S) 0.
fn assert_recovers_after_reset(t: &mut Terminal, expected: &str) {
    assert!(t.station.connected && t.bbs.peer.connected, "the link stayed up");
    assert_eq!((t.station.ended, t.bbs.peer.ended), (None, None), "nothing disconnected");
    assert_eq!(t.station.session.state(), conn::State::Connected);
    assert_eq!(t.bbs.peer.session.state(), conn::State::Connected);
    t.start_fresh(Wire::default());
    t.cmd("R 1");
    assert_eq!(t.reply(), expected, "the same command now gets its whole reply");
    assert_eq!(ns(&t.bbs_i()[0]), 0, "the first frame after the reset is N(S) 0");
}

#[test]
fn mock_bbs_reset_by_the_bbs_mid_reply_recovers() {
    for path in [&[][..], &[b"WIDE1-1".as_slice()][..]] {
        let (mut t, expected) = with_message_via(600, Wire { poison_bbs_after: Some(3), ..Wire::default() }, path);
        t.cmd("R 1");
        let got = t.reply();
        assert_ne!(got, expected, "the BBS lost the rest of its reply");
        assert!(got.len() < expected.len() && expected.starts_with(&got), "what arrived is a cut-short prefix");
        assert_eq!(t.bbs.peer.resets, [true], "the BBS sent SABM and lost its unacknowledged data");
        assert_eq!(t.station.resets, [false], "the station answered UA and lost nothing");
        let sabms = t.wire.log.iter().filter(|s| s.ctrl == Ctrl::Sabm).count();
        assert_eq!(sabms, 1);
        assert_recovers_after_reset(&mut t, &expected);
    }
}

#[test]
fn mock_bbs_reset_by_the_station_mid_reply_recovers() {
    let (mut t, expected) = with_message(600, Wire { poison_station_after: Some(2), ..Wire::default() });
    t.cmd("R 1");
    assert_eq!(t.station.resets, [false], "the station had nothing in flight");
    assert_eq!(t.bbs.peer.resets, [true], "the BBS received the SABM with a reply in flight");
    assert_ne!(t.reply(), expected);
    assert_recovers_after_reset(&mut t, &expected);
}

/// The station's UA is lost: the BBS resends its SABM after T1 and the link still comes back.
#[test]
fn mock_bbs_reset_with_a_lost_ua_retries_the_sabm() {
    let (mut t, expected) = with_message(600, Wire { poison_bbs_after: Some(1), drop_ua: 1, ..Wire::default() });
    t.cmd("R 1");
    assert_eq!(t.bbs.peer.session.state(), conn::State::AwaitingConnection, "no UA yet, the SABM is outstanding");
    t.elapse(t.bbs.peer.session.timeout_ms);
    assert_eq!(t.bbs.peer.session.state(), conn::State::Connected);
    assert_eq!(t.wire.log.iter().filter(|s| s.ctrl == Ctrl::Sabm).count(), 2);
    assert_eq!(t.bbs.peer.resets, [true]);
    assert_eq!(t.station.resets, [false, false], "the repeated SABM resets the link again, harmlessly");
    assert_recovers_after_reset(&mut t, &expected);
}

/// No UA ever comes back: the SABM is sent once and resent N2 times, then the link ends with a timeout (6.5).
#[test]
fn mock_bbs_reset_that_nobody_answers_ends_the_link() {
    let (mut t, _) = with_message(600, Wire { poison_bbs_after: Some(1), drop_ua: usize::MAX, ..Wire::default() });
    t.cmd("R 1");
    let tries = usize::from(conn::MAX_RETRIES) + 1;
    let step = t.bbs.peer.session.timeout_ms;
    let mut rounds = 0;
    while t.bbs.peer.ended.is_none() {
        assert!(rounds < 2 * tries, "the reset must give up after the retry limit");
        t.elapse(step);
        rounds += 1;
    }
    assert_eq!(t.bbs.peer.ended, Some(conn::Reason::Timeout));
    assert_eq!(t.wire.log.iter().filter(|s| s.ctrl == Ctrl::Sabm).count(), tries);
    assert!(t.bbs.peer.resets.is_empty(), "no reset completed");
}
