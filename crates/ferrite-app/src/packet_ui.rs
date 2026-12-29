//! The packet terminal's host side (M5 slice 3, PLAN 3.1): the App owns the [`packet::Engine`], so the screen and
//! the simulator see the same session the radio's APRS task drives. The task moves bytes only: an outbound frame
//! from the engine goes out as a data transmission, and a heard frame goes back into the engine. The state the
//! task reports is what the screen reads, so this side keeps the engine and that side keeps the radio.

use super::*;
use crate::packet::WIRE_MAX;
use crate::screens::packet::Packet;

impl App {
    /// OK on the terminal: connect to the target the screen holds (PLAN 2.1.2).
    pub(crate) fn packet_connect(&mut self, store: &impl ChannelStore) {
        if let Some(why) = super::screens::packet::refusal(self) {
            return self.show_toast(b"Packet", why, false);
        }
        // A session that ended (the peer went away, the tries ran out) is forgotten, so OK opens the peer editor
        // again instead of redialling the old peer (M7). A release still under way is left to [`Self::packet_tick`],
        // which drops the engine when the session ends.
        let dead = match self.packet.as_mut() {
            None => true,
            Some(engine) => {
                if engine.state() == crate::packet::EngineState::Disconnected {
                    true
                } else {
                    engine.connect(self.now);
                    false
                }
            }
        };
        if dead {
            self.packet_ended();
            super::screens::packet::edit_target(self, store);
        }
    }

    /// A digit key: its shortcut line goes out as a frame, or the editor opens for a free one (PLAN 2.1.4).
    pub(crate) fn packet_key(&mut self, d: u8, store: &impl ChannelStore) {
        // 0 is the free line: OK opens the editor and the line is sent once, not stored (M4). 5 to 9 store on
        // their first OK and send on a later press, as they do; 1 to 4 have defaults, so a press sends and an
        // empty stored line opens the editor.
        if d == 0 {
            return super::screens::packet::edit_shortcut(self, d, store);
        }
        let mut slot = [0u8; super::screens::packet::SHORTCUT_MAX];
        let line = super::screens::packet::shortcut(&mut slot, store, d);
        let mut buf = Buf::<16>::new();
        buf.push(line);
        let line = buf.as_bytes();
        if line.is_empty() {
            return super::screens::packet::edit_shortcut(self, d, store);
        }
        self.packet_send(line);
    }

    /// One line out: the engine queues it, and the APRS task keys the frame it builds (PLAN 3.1). The CR a
    /// connected-mode peer expects is added here, so a digit's line and a typed line both end it.
    fn packet_send(&mut self, line: &[u8]) {
        if line.is_empty() {
            return self.show_toast(b"Packet", b"Line too long or busy", false);
        }
        self.packet_send_line(line);
    }

    /// BACK: ask the session to release and leave the screen (PLAN 2.1.7). The engine is kept until the session
    /// ends (H5), so the DISC goes out and the peer sees the link go; [`Self::packet_tick`] then drops it.
    pub(crate) fn packet_release(&mut self) {
        if let Some(engine) = self.packet.as_mut() {
            engine.disconnect(self.now);
        }
    }

    /// The session ended after a release (the peer answered, or the tries ran out): the radio's engine slot is
    /// free for the next session (H4) and the App drops its engine. [`App::tick`] writes the default to the store
    /// on its next turn, so the screen stops showing the last state (H6).
    fn packet_ended(&mut self) {
        self.packet = None;
        #[cfg(target_os = "none")]
        crate::packet::engine_free();
    }

    /// A packet session is open: it alone holds slot C. The terminal's screen with no session holds nothing,
    /// so its keys never block another holder and BACK leaves cleanly.
    pub fn screen_packet(&self) -> bool {
        self.packet.is_some()
    }

    /// Whether the terminal has a session open (the radio's tasks, which are outside this crate, poll the
    /// engine only while it does).
    pub fn packet_open(&self) -> bool {
        self.packet.is_some()
    }


    /// The session's state, for the store the screen and the APRS task read. Without a session it is the default,
    /// so a released one does not keep the last state on the screen (H6).
    pub(crate) fn packet_state(&mut self) -> crate::data::PacketState {
        let mut out = crate::data::PacketState::default();
        let Some(engine) = self.packet.as_mut() else { return out };
        out.state = engine.state();
        out.tries = engine.tries();
        // The screen reads the engine's transcript directly; the store keeps only the session's state.
        out.dropped = engine.dropped_lines().min(u16::MAX as u32) as u16;
        if let Some(t) = self.packet_address() {
            out.theirs.set(t.as_bytes());
        }
        out
    }

    /// The engine's turn: its timers and its next frame (PLAN 3.1), and the end of a release. The frame is handed
    /// to the APRS task by [`Self::packet_take`] once the task polls.
    ///
    /// BACK asks the session to release ([`Self::packet_release`]) and leaves the screen, but the engine is kept
    /// until the session reaches [`crate::packet::EngineState::Disconnected`] (the peer's UA, or the tries running
    /// out): dropping it at once would lose the DISC, and the peer would stay connected and keep calling (H5).
    /// A session the peer went away from is dropped the same way, so the screen opens the peer editor again
    /// instead of redialling the old peer (M7).
    pub(crate) fn packet_tick(&mut self) {
        let Some(engine) = self.packet.as_mut() else { return };
        engine.poll(self.now);
        if engine.state() == crate::packet::EngineState::Disconnected {
            self.packet_ended();
        }
    }

    /// A new frame going out means the session is live: the view goes back to the newest lines, so the screen
    /// follows the session instead of holding an old scroll position (the same follow the transcript's own
    /// growth needs).
    fn packet_back_to_newest(&mut self) {
        if let Screen::Packet(p) = self.screen {
            if p.back != 0 {
                self.screen = Screen::Packet(Packet { back: 0 });
            }
        }
    }

    /// The engine's next outbound frame, for the APRS task to key (PLAN 3.1). `None` while the engine has
    /// nothing new; the frame stays on offer until [`Self::packet_taken`] says the task keyed or dropped it, so a
    /// task that cannot take it (a busy channel, a refusal) finds it again on its next turn. The task holds one
    /// frame at a time and never takes a second copy of the same one (it takes only with no handoff pending,
    /// its transmitter idle, and the app's free).
    pub fn packet_take(&mut self) -> Option<([u8; WIRE_MAX], usize)> {
        self.packet_back_to_newest();
        let engine = self.packet.as_mut()?;
        let len = engine.outbound().len();
        if len == 0 {
            return None;
        }
        let mut out = [0u8; WIRE_MAX];
        out[..len].copy_from_slice(engine.outbound());
        engine.handed_off = true;
        Some((out, len))
    }

    /// A replacement offer or a new session does not own the previous handoff.
    pub fn packet_handed_off(&self) -> bool {
        self.packet.as_ref().is_some_and(|engine| engine.handed_off)
    }

    /// The radio task took the frame [`Self::packet_take`] offered, so the engine may build the next one.
    pub fn packet_taken(&mut self) {
        if let Some(engine) = self.packet.as_mut() {
            engine.take_frame();
        }
    }

    /// A frame the radio heard, into the engine (the APRS task's heard path).
    pub fn packet_heard_frame(&mut self, frame: &[u8]) {
        if let Some(engine) = self.packet.as_mut() {
            engine.on_heard(frame, self.now);
        }
    }

    /// The transcript the engine holds, into `out` (the screen's own buffer). The store keeps only the
    /// session's state, so the screen reads the engine and no second copy of the transcript exists.
    pub fn packet_transcript(&mut self, out: &mut [u8]) -> usize {
        let Some(engine) = self.packet.as_mut() else { return 0 };
        engine.scrollback(out)
    }

    /// One line out, with the CR a connected-mode peer's line ends with (H7): a BBS waits for CR.
    pub(crate) fn packet_send_line(&mut self, line: &[u8]) {
        let Some(engine) = self.packet.as_mut() else {
            return self.show_toast(b"Packet", b"Not connected", false);
        };
        let mut buf = [0u8; crate::packet::LINE_MAX];
        let n = line.len().min(crate::packet::LINE_MAX - 1);
        buf[..n].copy_from_slice(&line[..n]);
        buf[n] = b'\r';
        if !engine.send_line(&buf[..n + 1]) {
            self.show_toast(b"Packet", b"Line too long or busy", false);
        }
    }

    /// The session's peer as bytes: the engine holds it, so the App copies no address.
    fn packet_address(&mut self) -> Option<Buf<10>> {
        let engine = self.packet.as_mut()?;
        let mut out = Buf::<10>::new();
        let mut push = |c: u8| {
            out.push_byte(c);
        };
        engine.peer().emit(&mut push);
        (!out.is_empty()).then_some(out)
    }

}
