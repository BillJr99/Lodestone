//! The connected-mode packet terminal (M5 slice 3, PLAN section 7): the APRS list's Packet row, inventory C3f.
//!
//! The radio's side is the packet engine in the APRS task (`firmware/src/tasks/aprs.rs`): it owns the connected
//! [`Session`], moves one frame per key-up over the same data path APRS and KISS use, and holds slot C.
//! Scheduled APRS frames can still run while the session is open. This screen is the other half: it reads
//! the state the APRS task reports through the store ([`Data::packet`]) and writes commands for it.
//!
//! The states are the plan's: no callsign, idle, dialing (`try n/6`), connected, releasing. Digit keys send the
//! stored shortcut line (1 list, 2 read, 3 guided send, 4 bye, 5 to 9 free, 0 a free line); the text editor edits
//! those lines and the target. The transcript is the engine's scrollback ring, RAM only, and the dropped count is
//! shown. Nothing here keys a transmitter by itself: every frame goes through [`super::transmit::data_key`], so
//! the radio checks the transmission before it starts.

use super::text::{self, TextFor};
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::packet::{EngineState, SCROLL_BYTES};
use crate::{App, Screen};
use ferrite_core::keys::Key;
use ferrite_ui::assets::*;
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets as w;
use ufmt::uwrite;

/// The ten shortcut lines, by digit (PLAN 2.1.4): 1 list, 2 read, 3 send, 4 bye, 5 to 9 free, 0 a free line.
pub(crate) const SHORTCUTS: [&str; 10] = ["", "L", "R", "S", "B", "", "", "", "", ""];
/// The longest shortcut line one holds.
pub(crate) const SHORTCUT_MAX: usize = 16;

/// The longest line a digit's editor takes: its own shortcut, or 16 for a free one.
pub(crate) fn shortcut_max(d: u8) -> usize {
    let _ = d;
    SHORTCUT_MAX
}

/// Dialing shows `try n/6`: the session's N2 ([`crate::packet::MAX_RETRIES`]).
pub(crate) const TRY_MAX: u8 = 6;
/// The transcript pane's top and the height of one line, from the hint bar up.
const PANE_Y: i32 = super::lists::LIST_Y;
const PANE_H: i32 = 14;
/// The typed line's box, just above the hint bar.
const LINE_Y: i32 = w::HINT_Y - 20;

/// The view's state: the scroll (lines back from the newest). The line itself is the App's shared text buffer,
/// which the editor reuses, so it is not held here.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Packet {
    /// How many transcript lines the view is scrolled back from the newest (0 is the newest).
    pub back: u16,
}

crate::screens::shared::mix_fields!(Packet { back });

impl Packet {
    /// The transcript's line count, and the scroll clamped to it.
    fn clamped_back(&self, total: usize) -> u16 {
        self.back.min(total.saturating_sub(1) as u16)
    }
}

/// Why the screen refuses to start, if it does: no callsign, KISS on (the two modes share the C slot and the TNC
/// role), another holder already on C, or Low Power Mode.
pub(crate) fn refusal(app: &App) -> Option<&'static [u8]> {
    if app.callsign().is_empty() {
        return Some(b"Set your callsign first");
    }
    if app.set.kiss_on() {
        return Some(b"KISS is on: turn it off");
    }
    if app.low_power() {
        return Some(b"Low Power Mode");
    }
    match app.aprs_holder() {
        Some(crate::aprs::Holder::Kiss) => Some(b"Slot C held by KISS"),
        Some(crate::aprs::Holder::Beacon) => Some(b"Slot C held by Tracker"),
        Some(crate::aprs::Holder::Ariss) => Some(b"Slot C held by ARISS"),
        Some(crate::aprs::Holder::Mode) => Some(b"Slot C held by APRS mode"),
        // The terminal itself owns C while its screen is up.
        _ => None,
    }
}

/// The shortcut line a digit sends: the stored line, or the default from [`SHORTCUTS`] when none is stored.
/// The keys are 1 to 9 then 0, so digit `d` is index `d` of 10 (`0` is the free line).
pub(crate) fn shortcut<'a>(out: &'a mut [u8; SHORTCUT_MAX], store: &impl ChannelStore, d: u8) -> &'a [u8] {
    let at = d as usize % 10;
    // The lines live in the APRS store record (the settings record cannot hold them), so the caller owns the
    // copy: the App holds no line buffer of its own.
    let line = store.data().packet_short()[at];
    let n = line.iter().position(|&c| c == 0).unwrap_or(line.len());
    if n == 0 {
        SHORTCUTS[at].as_bytes()
    } else {
        out[..n].copy_from_slice(&line[..n]);
        &out[..n]
    }
}

/// The APRS list's Packet row, C3f (PLAN 2.1): a connected-mode terminal over slot C.
impl View for Packet {
    fn name(self) -> crate::text::Txt {
        txt!("Packet terminal")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(b"Packet");
    }

    fn key(self, app: &mut App, e: KeyEvent, store: &impl ChannelStore) {
        match (e.key, e.press) {
            (Key::Exit, Press::Short) => {
                app.packet_release();
                app.back();
            }
            // The pane reads oldest at the top, newest at the bottom: UP goes to older lines, DOWN back to newer.
            (Key::Up | Key::Down, Press::Short | Press::Repeat) => self.scroll(app, if e.key == Key::Up { 1 } else { -1 }),
            (Key::Digit(d), Press::Short) => app.packet_key(d, store),
            (Key::Menu, Press::Short) => app.packet_connect(store),
            _ => {}
        }
    }

    fn knob(self, app: &mut App, d: i32, _store: &impl ChannelStore) {
        self.scroll(app, d as i8);
    }


    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let data = cx.store.data();
        let Some(p) = data.packet() else {
            app.empty(lcd, b"No packet state", b"The radio has not answered yet");
            return;
        };
        // A received line can change the transcript without changing the session state or ring length.
        let mut buf = [0u8; SCROLL_BYTES];
        let n = app.packet_transcript(&mut buf);
        let typed = app.text;
        // Scrolling past the oldest line leaves the visible transcript unchanged.
        let total = lines(&buf[..n]);
        let back = self.clamped_back(total);
        if !app.gate((Packet { back }, p, typed.as_bytes(), &buf[..n])) {
            return;
        }
        let mut head = Buf::<24>::new();
        match p.state {
            EngineState::Disconnected => head.set(b"Not connected"),
            EngineState::Dialing => {
                head.set(b"Try ");
                let _ = uwrite!(head, "{}/{}", p.tries.saturating_add(1).min(TRY_MAX), TRY_MAX);
            }
            EngineState::Connected => head.set(b"Connected"),
            EngineState::Releasing => head.set(b"Releasing"),
        }
        let mut peer = Buf::<32>::new();
        peer.set(p.theirs.as_bytes());
        if p.dropped > 0 {
            let _ = uwrite!(peer, "  {} dropped", p.dropped);
        }
        app.list_head(lcd, head.as_bytes(), peer.as_bytes());
        // The transcript: the ring's last lines, oldest at the top of the pane, newest at the bottom, so it reads
        // like the session. `back` counts lines up from the newest.
        let shown = ((LINE_Y - PANE_Y) / PANE_H) as usize;
        let last = total.saturating_sub(1 + usize::from(back));
        let first = last.saturating_sub(shown.saturating_sub(1));
        // A line wider than the pane wraps onto the rows below it: the whole transcript line is visible, and the
        // scroll (by lines) reaches it. `fit` cuts a line that still will not fit the pane's width.
        let mut y = PANE_Y;
        for i in first..=last {
            let text = line_text(&buf[..n], i);
            let mut left = text;
            while !left.is_empty() && y + PANE_H <= LINE_Y {
                let row = w::fit(left, &UI_12, 232);
                let row = if row.is_empty() { &left[..1] } else { row };
                w::field(lcd, 4, 232, y, y + PANE_H, y + 10, row, const { &w::st(&UI_12, TEXT, BG, Align::Left) });
                y += PANE_H;
                left = &left[row.len()..];
            }
        }
        // Clear rows that disappeared when scrolling back or starting a shorter transcript.
        // This screen has no scroll cue, so its slot holds the previous bottom pixel boundary.
        let bottom = &mut app.drawn.hash[super::shared::R_SCROLL];
        let old = *bottom as i32;
        if old > y && old <= LINE_Y {
            lcd.fill(4, y, 232, old - y, BG);
        }
        *bottom = y as u32;
        let mut cur = Buf::<32>::new();
        if !app.text.is_empty() {
            cur.push(b"> ");
            cur.push(app.text.as_bytes());
        }
        w::field(lcd, 4, 232, LINE_Y, w::HINT_Y - 3, LINE_Y + 10, cur.as_bytes(), const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
    }

    fn hints(self, _: &App) -> HintList {
        HintList::new(&[("OK", "Connect"), ("1-9", "Send"), ("BACK", "Back")])
    }
}

impl Packet {
    fn scroll(&self, app: &mut App, d: i8) {
        let next = self.back as i32 + d as i32;
        let at = Packet { back: next.clamp(0, u16::MAX as i32) as u16 };
        app.screen = Screen::Packet(at);
    }
}

/// The transcript's line count.
/// Line `i` (0 oldest) without its CR/LF, for a test and the screen's own reads.
pub(crate) fn line_text(all: &[u8], i: usize) -> &[u8] {
    let (start, end) = line(all, i);
    let mut e = end;
    if e > start && all[e - 1] == b'\n' {
        e -= 1;
    }
    if e > start && all[e - 1] == b'\r' {
        e -= 1;
    }
    &all[start..e]
}

/// A line ends at CR, LF or CRLF (a connected-mode peer sends CR, a forwarded frame may send either).
pub(crate) fn lines(all: &[u8]) -> usize {
    let mut n = 0;
    let mut i = 0;
    while i < all.len() {
        if all[i] == b'\r' {
            n += 1;
            i += usize::from(all.get(i + 1) == Some(&b'\n')) + 1;
        } else if all[i] == b'\n' {
            n += 1;
            i += 1;
        } else {
            i += 1;
        }
    }
    n + usize::from(!all.is_empty() && !matches!(all.last(), Some(b'\r' | b'\n')))
}

/// Line `i` (0 oldest) as a `(start, end)` pair, the end past its CR, LF or CRLF.
fn line(all: &[u8], i: usize) -> (usize, usize) {
    let mut start = 0;
    for _ in 0..i {
        // step over the next line end
        let mut j = start;
        while j < all.len() {
            if all[j] == b'\r' {
                j += usize::from(all.get(j + 1) == Some(&b'\n')) + 1;
                break;
            }
            if all[j] == b'\n' {
                j += 1;
                break;
            }
            j += 1;
        }
        start = j;
    }
    let mut end = start;
    while end < all.len() {
        if all[end] == b'\r' {
            end += usize::from(all.get(end + 1) == Some(&b'\n')) + 1;
            break;
        }
        if all[end] == b'\n' {
            end += 1;
            break;
        }
        end += 1;
    }
    (start, end)
}

/// The text editor's target for the peer: it starts from the last target dialled, so OK opens the session.
pub(crate) fn edit_target(app: &mut App, store: &impl ChannelStore) {
    text::open(app, TextFor::PacketTarget, store);
}

/// OK on the peer editor: the callsign becomes the terminal's target, the session opens and dials it, and the
/// terminal comes back (PLAN 2.1.2). A callsign the AX.25 address cannot read is refused, not stored.
pub(crate) fn keep_target(app: &mut App, store: &impl ChannelStore, t: &[u8]) {
    // The same refusal the terminal's OK checks (M2): no callsign, KISS on, Low Power, or C held elsewhere.
    if let Some(why) = refusal(app) {
        app.show_toast(b"Packet", why, false);
        return;
    }
    let Some(theirs) = uaprs::ax25::Address::from_text(t) else {
        app.show_toast(b"Packet", b"Not a callsign", false);
        return;
    };
    let Some(ours) = uaprs::ax25::Address::from_text(app.callsign()) else {
        app.show_toast(b"Packet", b"No callsign", false);
        return;
    };
    store.data().put_packet_target(t);
    app.aprs_st |= crate::aprs::DIRTY;
    // A reinitialised static slot on the radio ([`crate::packet::PACKET_ENGINE`], freed by
    // [`crate::packet::engine_free`]), a `Box` in the simulator: the same `&'static mut` treatment as `cw` and
    // `tracking`, so the engine's ~2 KB stays out of the App (RAM budget). The firmware build has no `alloc`,
    // so only the simulator takes the `Box` arm.
    #[cfg(target_os = "none")]
    let Some(engine) = crate::packet::singleton(ours, theirs) else {
        app.show_toast(b"Packet", b"A session is open", false);
        return;
    };
    #[cfg(all(not(target_os = "none"), not(test)))]
    let engine = alloc::boxed::Box::new(crate::packet::Engine::new(ours, theirs));
    #[cfg(test)]
    let engine = std::boxed::Box::new(crate::packet::Engine::new(ours, theirs));
    app.packet = Some(engine);
    // Dial at once: OK on the peer editor opens the session and dials it (M1), so a second OK is not needed.
    if let Some(e) = app.packet.as_mut() {
        e.connect(app.now);
    }
    app.packet_tick();
    app.back();
}

/// The text editor's target for a shortcut line: it starts from the line as stored (or its default).
pub(crate) fn edit_shortcut(app: &mut App, d: u8, store: &impl ChannelStore) {
    let mut slot = [0u8; SHORTCUT_MAX];
    app.text = Buf::from(shortcut(&mut slot, store, d));
    text::open(app, TextFor::Packet(d), store);
}

/// OK on the shortcut editor: the line goes to the terminal's own record (the APRS store's), and the terminal comes back. An empty line
/// clears the entry, so the digit falls back to its default (PLAN 2.1.4).
pub(crate) fn keep_line(app: &mut App, store: &impl ChannelStore, d: u8, t: &[u8]) {
    let mut s = crate::settings::Text::<SHORTCUT_MAX>::EMPTY;
    for &c in t {
        if !s.push(c) {
            break;
        }
    }
    // 0 is the free line: it is sent once and not stored, so a later 0 opens the editor again (M4).
    if d != 0 {
        store.data().put_packet_short(d, s.as_bytes());
        app.aprs_st |= crate::aprs::DIRTY;
    }
    if !s.is_empty() {
        app.packet_send_line(s.as_bytes());
    }
    app.back();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chan::{channel, Table};
    use crate::slot::DEFAULT_CFG;
    use crate::data::Data;
    use crate::keys::{KeyEvent, Press};
    use crate::tests::{alert, set};

    static ZONES: [&[u8]; 1] = [b"Local"];
    static CHANNELS: [crate::chan::Channel; 1] = [channel(0, 0, 14_652_000, "Calling", DEFAULT_CFG)];

    /// The test table with the packet record's storage: `Table` keeps no record, so the terminal's lines and
    /// targets would be written into the void and a test could not see them.
    struct Rec {
        table: Table<'static>,
        short: std::cell::RefCell<[[u8; crate::packet::SHORTCUT_LEN]; 10]>,
        targets: std::cell::RefCell<[[u8; crate::packet::TARGET_LEN]; 5]>,
    }

    impl Data for Rec {
        fn packet_short(&self) -> [[u8; crate::packet::SHORTCUT_LEN]; 10] {
            *self.short.borrow()
        }
        fn packet_targets(&self) -> [[u8; crate::packet::TARGET_LEN]; 5] {
            *self.targets.borrow()
        }
        fn put_packet_short(&self, d: u8, line: &[u8]) {
            let mut rows = *self.short.borrow();
            let at = d as usize % 10;
            let mut row = [0u8; crate::packet::SHORTCUT_LEN];
            let n = line.len().min(crate::packet::SHORTCUT_LEN);
            row[..n].copy_from_slice(&line[..n]);
            rows[at] = row;
            *self.short.borrow_mut() = rows;
        }
        fn put_packet_target(&self, to: &[u8]) {
            let rows = *self.targets.borrow();
            let mut row = [0u8; crate::packet::TARGET_LEN];
            let n = to.len().min(crate::packet::TARGET_LEN);
            row[..n].copy_from_slice(&to[..n]);
            let mut next = [row, [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN]];
            let mut at = 1;
            for r in rows {
                if at == next.len() || r.iter().all(|&c| c == 0) || r == row {
                    continue;
                }
                next[at] = r;
                at += 1;
            }
            *self.targets.borrow_mut() = next;
        }
    }

    impl crate::chan::ChannelStore for Rec {
        fn data(&self) -> &dyn Data {
            self
        }
        fn zones(&self) -> crate::chan::ZoneId {
            self.table.zones()
        }
        fn zone_name(&self, z: crate::chan::ZoneId) -> Option<crate::chan::Name> {
            self.table.zone_name(z)
        }
        fn zone_len(&self, z: crate::chan::ZoneId) -> u16 {
            self.table.zone_len(z)
        }
        fn zone_at(&self, z: crate::chan::ZoneId, i: u16) -> Option<crate::chan::Channel> {
            self.table.zone_at(z, i)
        }
        fn count(&self) -> u16 {
            self.table.count()
        }
        fn by_number(&self, i: u16) -> Option<crate::chan::Channel> {
            self.table.by_number(i)
        }
    }

    fn rec() -> Rec {
        Rec { table: Table { zones: &ZONES, channels: &CHANNELS }, short: std::cell::RefCell::default(), targets: std::cell::RefCell::default() }
    }

    /// An open session holds slot C; the terminal's screen alone does not, and BACK releases and leaves. The bug
    /// this catches: `screen_packet` once answered to the screen being up, so every key on a closed terminal
    /// reported "Slot C held by Packet" and no other holder could take C.
    #[test]
    fn only_an_open_session_holds_slot_c_and_back_releases_it() {
        let mut app = App::new(set(), alert());
        app.screen = Screen::Packet(Packet::default());
        assert!(!app.screen_packet(), "a closed terminal holds nothing");
        app.packet = Some(std::boxed::Box::new(crate::packet::Engine::new(
            uaprs::ax25::Address::from_text(b"N0CALL-1").unwrap(),
            uaprs::ax25::Address::from_text(b"K1ABC-2").unwrap(),
        )));
        assert!(app.screen_packet(), "an open session owns C");
        assert_eq!(app.aprs_holder(), Some(crate::aprs::Holder::Packet));
        // BACK asks the session to release and goes back to the previous screen. The engine stays until the
        // session reaches Disconnected (the DISC has to go out, H5), so C is held for that turn but the screen
        // has already left.
        let st = rec();
        Packet::default().key(&mut app, KeyEvent { key: Key::Exit, press: Press::Short }, &st);
        assert!(app.packet.is_some(), "BACK keeps the engine until the release ends (H5)");
        assert!(!matches!(app.screen, Screen::Packet(_)), "BACK leaves the terminal");
        assert_eq!(app.aprs_holder(), Some(crate::aprs::Holder::Packet), "the releasing session still owns C");
    }

    /// OK on the terminal with no session opens the peer editor, and OK there opens a session to that peer: the
    /// bug this catches is a terminal that could only answer "No target", because nothing ever built an engine.
    #[test]
    fn ok_opens_the_target_editor_and_ok_there_connects() {
        let mut app = App::new(set(), alert());
        app.set.set_callsign(b"N0CALL-1");
        app.screen = Screen::Packet(Packet::default());
        let st = rec();
        Packet::default().key(&mut app, KeyEvent { key: Key::Menu, press: Press::Short }, &st);
        assert!(matches!(app.screen, Screen::Text(_)), "OK with no session asks for a peer, not {}", app.screen.name());
        assert!(app.text.is_empty(), "padding leaves room to type a first target");
        keep_target(&mut app, &st, b"K1ABC-2");
        assert!(app.packet.is_some(), "a peer opens the session");
        assert!(app.screen_packet(), "the session is open");
        assert_eq!(app.aprs_holder(), Some(crate::aprs::Holder::Packet), "the session holds C");
        // The peer is remembered, so the next visit to the editor starts there.
        edit_target(&mut app, &st);
        assert_eq!(app.text.as_bytes(), b"K1ABC-2");
        assert_eq!(&st.targets.borrow()[0][..7], b"K1ABC-2");
        assert_eq!(&st.data().packet_targets()[0][..7], b"K1ABC-2", "the store reads it back");
    }

    /// A peer the AX.25 address cannot read is refused and stores nothing, so a later OK still asks.
    #[test]
    fn a_peer_that_is_not_a_callsign_is_refused() {
        let mut app = App::new(set(), alert());
        app.screen = Screen::Packet(Packet::default());
        let st = rec();
        keep_target(&mut app, &st, b"not a call");
        assert!(app.packet.is_none(), "no session from a refused peer");
        assert_eq!(st.data().packet_targets()[0], [0; crate::packet::TARGET_LEN], "nothing stored");
    }
}
