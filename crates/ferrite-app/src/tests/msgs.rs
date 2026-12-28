//! DISP-31 (#507): the Messages screen's list, notice, message and "No such message" each draw their own regions, so
//! each is its own page. The page key is what the app clears on, so this checks that key rather than pixels: the
//! notice and the message draw the same rows in the same places, and a pixel test cannot tell them apart.

use super::*;
use std::{format, vec};
use crate::data::{Data, Notice};
use crate::sample::Sample;
use crate::screens::lists::Cursor;
use crate::screens::msgs::Msgs;
use ferrite_core::msg::{Device, LiveAll};
use ferrite_ui::fb::FrameBuffer;

struct M {
    app: App,
    s: Sample,
    t: u32,
    live: LiveAll,
    fb: FrameBuffer,
}

impl M {
    fn new() -> Self {
        let mut app = App::new(crate::tests::set(), crate::tests::alert());
        while app.pop_cmd().is_some() {}
        let mut m = M { app, s: Sample::new(), t: 1000, live: LiveAll::default(), fb: FrameBuffer::new() };
        m.wait(100);
        m.s.add_notice(Notice {
            from: ferrite_ui::text::Buf::from(b"N0CALL-11"),
            to: ferrite_ui::text::Buf::from(b"CQ"),
            text: ferrite_ui::text::Buf::from(b"Net at 8"),
            ago_s: 30,
            unread: true,
        });
        m.wait(50);
        m
    }

    fn tick(&mut self) {
        self.app.tick(self.t, &self.live, &self.s);
        while let Some(w) = self.app.pop_write() {
            self.s.apply(w);
        }
        while self.app.pop_cmd().is_some() {}
    }

    fn wait(&mut self, ms: u32) {
        let end = self.t + ms;
        while self.t < end {
            self.t += 100;
            self.tick();
        }
    }

    fn render(app: &mut App, live: &LiveAll, s: &Sample, fb: &mut FrameBuffer) {
        app.render(fb, live, &Device::default(), s);
    }

    fn msgs(cur: Cursor, open: bool, thread_idx: Option<u16>) -> Screen {
        Screen::Msgs(Msgs { cur, open, thread_idx })
    }

    /// Draws `screen` over the screen as it stands, then reports how many pixels differ from a whole new drawing
    /// of the same state (DISP-31): a region the incremental pass left out shows here.
    fn step(&mut self, screen: Screen) -> usize {
        self.app.screen = screen;
        Self::render(&mut self.app, &self.live, &self.s, &mut self.fb);
        let mut fresh = FrameBuffer::new();
        self.app.drawn.screen = None;
        self.app.drawn.sbar = None;
        Self::render(&mut self.app, &self.live, &self.s, &mut fresh);
        let diff = (0..self.fb.px.len()).filter(|&i| self.fb.px[i] != fresh.px[i]).count();
        self.fb.px.copy_from_slice(&fresh.px);
        diff
    }
}

/// DISP-31 (#507): the Messages screen opened on a notice, then on a message. The notice and the message draw the
/// same rows in the same places (only their text differs), so no pixel test can tell them apart; what tells them
/// apart is the page key the app clears on. A shared key left the last one's rows behind when the two pages were
/// otherwise identical, so each is its own page now.
#[test]
fn notice_and_message_are_separate_pages() {
    let mut m = M::new();
    let open_at = |sel: u16| M::msgs(Cursor { sel, top: sel }, true, None);
    m.step(M::msgs(Cursor { sel: 0, top: 0 }, false, None));
    m.step(open_at(0)); // the notice
    let notice_page = m.app.drawn.hash[crate::screens::shared::R_PAGE];
    m.step(open_at(1)); // the message
    assert_ne!(notice_page, m.app.drawn.hash[crate::screens::shared::R_PAGE], "the notice and the message are each their own page");
}

/// DISP-31 (#507): a message opened inside a thread is not a notice. `open_page` tested `notice_at(sel)` without
/// `thread_idx.is_none()`, so with one notice stored, opening the first message of a thread returned the notice
/// page (1) instead of the message page (2); deleting that message left the key on the notice page, so the screen
/// never cleared and the deleted message's header and text stayed behind "No such message".
#[test]
fn a_deleted_thread_message_is_not_the_notice_page() {
    let mut m = M::new();
    m.step(M::msgs(Cursor { sel: 0, top: 0 }, true, None));
    let notice_page = m.app.drawn.hash[crate::screens::shared::R_PAGE];
    // The one-message thread (N0CALL-6), and its flat message index.
    let mut stack = [crate::screens::msgs::ThreadSummary {
        peer: Default::default(),
        newest: 0,
        count: 0,
        unread: 0,
    }; crate::screens::msgs::MAX_THREADS];
    let t = (0..crate::screens::msgs::threads(&m.s, &mut stack))
        .find(|&t| stack[t].count == 1)
        .expect("a one-message thread");
    let mut idx = [0u16; crate::screens::msgs::MAX_THREAD_MSGS];
    assert_eq!(crate::screens::msgs::thread_messages(&m.s, &stack[t].peer, &mut idx), 1);
    // Open that message inside its thread: the page is the message, not the notice.
    m.step(M::msgs(Cursor { sel: 0, top: 0 }, true, Some(t as u16)));
    let open_page = m.app.drawn.hash[crate::screens::shared::R_PAGE];
    assert_ne!(open_page, notice_page, "a message inside a thread is not the notice page");
    // Delete it: the page turns to "No such message", not the notice page.
    assert!(m.s.request(crate::data::Op::DeleteMessage(idx[0])));
    m.step(M::msgs(Cursor { sel: 0, top: 0 }, true, Some(t as u16)));
    let gone_page = m.app.drawn.hash[crate::screens::shared::R_PAGE];
    assert_ne!(gone_page, notice_page, "the deleted message is not the notice page");
}

/// A store of stored messages, newest first, for the thread grouping tests.
struct Many(Vec<crate::data::Message>);

impl Data for Many {
    fn messages(&self) -> u16 {
        self.0.len() as u16
    }
    fn message(&self, i: u16) -> Option<crate::data::Message> {
        self.0.get(i as usize).copied()
    }
}

fn msg(peer: &[u8], ago_s: u32, unread: bool) -> crate::data::Message {
    use crate::data::MsgState;
    crate::data::Message {
        inbound: true,
        peer: ferrite_ui::text::Buf::from(peer),
        text: ferrite_ui::text::Buf::from(b"hi"),
        ago_s,
        state: if unread { MsgState::Unread } else { MsgState::Read },
        to: ferrite_ui::text::Buf::new(),
    }
}

fn blank() -> crate::screens::msgs::ThreadSummary {
    crate::screens::msgs::ThreadSummary { peer: Default::default(), newest: 0, count: 0, unread: 0 }
}

/// M3: one peer with 13 stored messages and only the 13th unread. The thread shows all 13 and its unread count
/// is the one the list row and the badge show.
#[test]
fn a_thread_shows_every_message_of_its_peer() {
    use crate::screens::msgs::{thread_messages, threads, MAX_THREADS};
    let d = Many((0..13).map(|i| msg(b"W3ABC-7", 10 + i * 10, i == 12)).collect());
    let mut stack = [blank(); MAX_THREADS];
    assert_eq!(threads(&d, &mut stack), 1);
    assert_eq!((u32::from(stack[0].count), u32::from(stack[0].unread)), (13, 1));
    let mut idx = [0u16; crate::screens::msgs::MAX_THREAD_MSGS];
    assert_eq!(thread_messages(&d, &stack[0].peer, &mut idx), 13, "every stored message of the peer");
    assert_eq!(idx[0], 12, "oldest first");
    let visible = idx[..13].iter().filter(|&&k| d.message(k).unwrap().state == crate::data::MsgState::Unread).count();
    assert_eq!(visible as u32, u32::from(stack[0].unread), "the thread shows the unread the list counts");
    assert_eq!(crate::screens::msgs::unread_total(&d), 1, "the badge counts what the thread shows");
}

/// M3: more than 12 peers all get a row, and a ring-full of messages from one peer all show.
#[test]
fn threads_past_twelve_peers_and_a_full_ring() {
    use crate::screens::msgs::{thread_count, thread_messages, threads, MAX_THREADS, MAX_THREAD_MSGS};
    let calls: Vec<Vec<u8>> = (0..20).map(|i| format!("N0CAL-{i}").into_bytes()).collect();
    let d = Many(calls.iter().enumerate().map(|(i, c)| msg(c, 10 + i as u32, false)).collect());
    let mut stack = [blank(); MAX_THREADS];
    assert_eq!(thread_count(&d), 20, "one row per peer");
    assert_eq!(threads(&d, &mut stack), MAX_THREADS, "the first window is full");
    let full = Many((0..496).map(|i| msg(b"W3ABC-7", i * 5, i == 495)).collect());
    let mut idx = [0u16; MAX_THREAD_MSGS];
    let mut stack = [blank(); MAX_THREADS];
    assert_eq!(threads(&full, &mut stack), 1);
    assert_eq!((u32::from(stack[0].count), u32::from(stack[0].unread)), (496, 1), "counts past 255 do not wrap");
    assert_eq!(thread_messages(&full, &stack[0].peer, &mut idx), 496);
}

/// M3: stored out of order by age, a thread still opens oldest first and the thread list newest first.
#[test]
fn thread_order_follows_age_not_store_order() {
    use crate::screens::msgs::{thread_messages, threads, MAX_THREADS, MAX_THREAD_MSGS};
    let d = Many(vec![msg(b"A1AA", 50, false), msg(b"B2BB", 5, false), msg(b"A1AA", 400, false), msg(b"A1AA", 20, false)]);
    let mut stack = [blank(); MAX_THREADS];
    assert_eq!(threads(&d, &mut stack), 2);
    assert_eq!(stack[0].peer.as_bytes(), b"B2BB", "newest thread first");
    assert_eq!(stack[1].newest, 3, "A1AA's newest is the 20 s one");
    let mut idx = [0u16; MAX_THREAD_MSGS];
    assert_eq!(thread_messages(&d, &stack[1].peer, &mut idx), 3);
    assert_eq!(&idx[..3], &[2, 0, 3], "oldest first");
}

/// M3: past 32 peers, every peer still has a row, reachable window by window, and the unread count covers every
/// message.
#[test]
fn every_peer_past_thirty_two_is_reachable_and_counted() {
    use crate::screens::msgs::{thread_count, unread_total, window, MAX_THREADS};
    let calls: Vec<Vec<u8>> = (0..100).map(|i| format!("N0CAL-{i}").into_bytes()).collect();
    let d = Many(calls.iter().enumerate().map(|(i, c)| msg(c, 10 + i as u32, i == 99)).collect());
    assert_eq!(thread_count(&d), 100, "one row per peer, however many");
    let mut seen = Vec::new();
    for w in 0..100usize.div_ceil(MAX_THREADS) {
        let mut stack = [blank(); MAX_THREADS];
        let n = window(&d, w, &mut stack);
        assert_eq!(n, if w == 8 { 100 - 8 * MAX_THREADS } else { MAX_THREADS }, "window {w}");
        seen.extend(stack[..n].iter().map(|t| (t.peer.as_bytes().to_vec(), t.count, t.unread)));
    }
    assert_eq!(seen.len(), 100);
    assert_eq!(seen[0].0, b"N0CAL-0".to_vec(), "newest first");
    assert_eq!(seen[99].0, b"N0CAL-99".to_vec(), "oldest last");
    assert!(seen.iter().all(|t| t.1 == 1));
    assert_eq!(seen.iter().map(|t| u32::from(t.2)).sum::<u32>(), 1);
    assert_eq!(unread_total(&d), 1, "the unread message of the last peer counts");
}

/// M3: a thread past the first 255 can be opened (the thread number is 16 bits).
#[test]
fn the_three_hundredth_thread_opens() {
    use crate::screens::msgs::{thread_count, thread_messages, window, MAX_THREADS, MAX_THREAD_MSGS};
    let calls: Vec<Vec<u8>> = (0..300).map(|i| format!("N0CAL-{i}").into_bytes()).collect();
    let d = Many(calls.iter().enumerate().map(|(i, c)| msg(c, 10 + i as u32, false)).collect());
    assert_eq!(thread_count(&d), 300);
    let mut stack = [blank(); MAX_THREADS];
    let n = window(&d, 299 / MAX_THREADS, &mut stack);
    assert!(299 % MAX_THREADS < n);
    let t = &stack[299 % MAX_THREADS];
    assert_eq!(t.peer.as_bytes(), b"N0CAL-299");
    let mut idx = [0u16; MAX_THREAD_MSGS];
    assert_eq!(thread_messages(&d, &t.peer, &mut idx), 1);
    assert_eq!(idx[0], 299);
}

/// M3: the first window is the NEWEST threads, newest first (a smaller age is a newer message), and the next
/// window continues with the older ones.
#[test]
fn the_first_window_holds_the_newest_threads() {
    use crate::screens::msgs::{window, MAX_THREADS};
    let calls: Vec<Vec<u8>> = (0..20).map(|i| format!("N0CAL-{i}").into_bytes()).collect();
    // N0CAL-0 is the oldest (age 1000), N0CAL-19 the newest (age 10); stored oldest first.
    let d = Many(calls.iter().enumerate().map(|(i, c)| msg(c, 1000 - 50 * i as u32, false)).collect());
    let mut stack = [blank(); MAX_THREADS];
    assert_eq!(window(&d, 0, &mut stack), MAX_THREADS);
    let first: Vec<Vec<u8>> = stack.iter().map(|t| t.peer.as_bytes().to_vec()).collect();
    let want: Vec<Vec<u8>> = (8..20).rev().map(|i| format!("N0CAL-{i}").into_bytes()).collect();
    assert_eq!(first, want, "the twelve newest, newest first");
    assert_eq!(window(&d, 1, &mut stack), 8);
    assert_eq!(stack[0].peer.as_bytes(), b"N0CAL-7", "the next window starts with the next newest");
    assert_eq!(stack[7].peer.as_bytes(), b"N0CAL-0", "and ends with the oldest");
}
