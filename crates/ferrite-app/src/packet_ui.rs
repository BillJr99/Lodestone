//! The packet terminal's host side (M5 slice 3, PLAN 3.1): the App owns the [`packet::Engine`], so the screen and
//! the simulator see the same session the radio's APRS task drives. The task moves bytes only: an outbound frame
//! from the engine goes out as a data transmission, and a heard frame goes back into the engine. The state the
//! task reports is what the screen reads, so this side keeps the engine and that side keeps the radio.

use super::*;
use crate::packet::SCROLL_BYTES;
#[cfg(target_os = "none")]
use crate::packet::WIRE_MAX;

impl App {
    /// OK on the terminal: connect to the peer the target holds, opening the session first (PLAN 2.1.2).
    pub(crate) fn packet_connect(&mut self, store: &impl ChannelStore) {
        if let Some(why) = super::screens::packet::refusal(self) {
            return self.show_toast(b"Packet", why, false);
        }
        let Some(engine) = self.packet.as_mut() else {
            return super::screens::packet::edit_target(self, store);
        };
        engine.connect(self.now);
    }

    /// A digit key: its shortcut line goes out as a frame, or the editor opens for a free one (PLAN 2.1.4).
    pub(crate) fn packet_key(&mut self, d: u8, store: &impl ChannelStore) {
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

    /// One line out: the engine queues it, and the APRS task keys the frame it builds (PLAN 3.1). A line that
    /// does not fit is refused rather than sent short.
    fn packet_send(&mut self, line: &[u8]) {
        let Some(engine) = self.packet.as_mut() else {
            return self.show_toast(b"Packet", b"Not connected", false);
        };
        if line.is_empty() || !engine.send_line(line) {
            self.show_toast(b"Packet", b"Line too long or busy", false);
        }
    }

    /// BACK: release the session and leave the screen (PLAN 2.1.7).
    pub(crate) fn packet_release(&mut self) {
        self.packet = None;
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



    /// The session's state, for the store the screen and the APRS task read.
    pub(crate) fn packet_state(&mut self) -> crate::data::PacketState {
        let mut out = crate::data::PacketState::default();
        let Some(engine) = self.packet.as_mut() else { return out };
        out.state = engine.state();
        out.tries = engine.tries();
        // The transcript: the ring's bytes, oldest first, and the lines it dropped past the cap.
        let mut buf = [0u8; SCROLL_BYTES];
        let n = engine.scrollback(&mut buf);
        out.scroll[..n].copy_from_slice(&buf[..n]);
        out.len = n as u16;
        out.dropped = engine.dropped().min(u16::MAX as u32) as u16;
        if let Some(t) = self.packet_address() {
            out.theirs.set(t.as_bytes());
        }
        out
    }

    /// The engine's turn: its timers and state (PLAN 3.1). Its next frame is handed to the APRS task by
    /// [`Self::packet_outbound`] once the task polls.
    pub(crate) fn packet_tick(&mut self) {
        if let Some(engine) = self.packet.as_mut() {
            engine.poll(self.now);
        }
    }

    /// The engine's next outbound frame, for the APRS task to key (PLAN 3.1). `None` while the engine has nothing.
    #[cfg(target_os = "none")]
    pub fn packet_outbound(&mut self) -> Option<[u8; WIRE_MAX]> {
        let engine = self.packet.as_mut()?;
        let frame = engine.outbound();
        if frame.is_empty() {
            return None;
        }
        let mut out = [0u8; WIRE_MAX];
        self.packet_len = frame.len() as u8;
        out[..frame.len()].copy_from_slice(frame);
        Some(out)
    }


    /// A frame the APRS task heard, into the engine.
    #[cfg(target_os = "none")]
    pub fn packet_heard(&mut self, frame: &[u8]) {
        if let Some(engine) = self.packet.as_mut() {
            engine.on_heard(frame, self.now);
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


    /// The length of the frame [`App::packet_outbound`] last returned.
    #[cfg(target_os = "none")]
    pub fn packet_frame_len(&self) -> usize {
        self.packet_len as usize
    }
}
