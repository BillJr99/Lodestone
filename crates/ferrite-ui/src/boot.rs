//! The boot screen: the name, version and callsign as text, nothing else while the start-up is quick (BOOT-9,
//! decision 215: no progress bar, no "Self-test n of m"); a step that takes long gets one line naming it ([`BootInfo::note`]).
//! A failed check shows on the same screen, in red, naming the check; the radio then waits for a key (BOOT-10).
//! With the boot screen set to the owner card (MENU 0 7 3 3, SETUP-11), the card fills the screen instead and
//! the wordmark, version and self-test shrink to its bottom line (BootC mock-up); a failed check still shows the
//! text screen, as the failure matters more.
//!
//! The animated compass mark is gone (M14 slim slice 6): the name and version are plain text, and [`draw_at`]
//! and [`frame`] remain only so the firmware's old animation loop links and draws the same still screen.
use crate::assets::*;
use crate::gfx::{text4_width, Align, Gfx, BG, LINE, RED, SUB, TEXT};
use crate::panel::Panel;
use crate::text::Buf;
use crate::v;
use crate::widgets::{fit, hint_bar};

#[derive(Clone, Copy, PartialEq)]
pub enum State {
    Pending,
    Ok,
    Off,
    Fail,
}

#[derive(Clone, Copy)]
pub struct Check {
    pub label: &'static str,
    pub value: &'static str,
    pub state: State,
}

/// The owner card's lines (SETUP-11): user data, any bytes. Characters the fonts lack draw as '?', and a line
/// too long for the screen is cut.
#[derive(Clone, Copy, Default)]
pub struct Owner<'a> {
    pub name: &'a [u8],
    pub phone: &'a [u8],
    pub email: &'a [u8],
}

pub struct BootInfo<'a> {
    /// Lodestone's version ([`ferrite_core::LODESTONE_VERSION`]); the Ferrite base is shown under it.
    pub version: &'a str,
    /// The owner's callsign, on the owner card; None until one is set.
    pub callsign: Option<&'a [u8]>,
    /// The text screen's line under the version: Power-on message (0 7 3 2) gives the callsign, a text or None.
    pub line: Option<&'a [u8]>,
    /// The owner card, when the boot screen is set to it (MENU 0 7 3 3); None: the text screen.
    pub owner: Option<Owner<'a>>,
    pub checks: &'a [Check],
    /// A slow step's line ("Checking GPS…", "Installing SSB patch"); None: the status line stays empty.
    pub note: Option<&'a [u8]>,
}

/// The text column's width, 12 px margins.
const COL: i32 = 216;

/// The callsign in capitals (SETUP-12), at most 16 characters.
fn upper(call: &[u8], out: &mut [u8; 16]) -> usize {
    let n = call.len().min(out.len());
    for (d, s) in out.iter_mut().zip(call) {
        *d = s.to_ascii_uppercase();
    }
    n
}

/// Full screen.
pub fn draw(lcd: &mut impl Panel, b: &BootInfo) {
    paint(lcd, b, true)
}

/// Only what the self-test changes: the bar and the status line (the name, version and card stay). Redrawing the
/// whole screen per check flashed the old mark on the radio (Oct 12, 2026). Call after [`draw`], with the same
/// owner/failed layout (a failure switches from the card to the text screen: [`draw`] again then).
pub fn update(lcd: &mut impl Panel, b: &BootInfo) {
    paint(lcd, b, false)
}

/// Whether `b` shows the owner card (the text screen otherwise): a change needs [`draw`].
pub fn shows_card(b: &BootInfo) -> bool {
    b.owner.is_some() && !b.checks.iter().any(|c| c.state == State::Fail)
}

/// The animation is gone; this draws the still text screen, as [`draw`] does. The `t` is ignored.
pub fn draw_at(lcd: &mut impl Panel, b: &BootInfo, _t: u32) {
    paint(lcd, b, true)
}

/// The animation is gone; a frame draws nothing. The firmware calls it only while it thinks the screen animates.
pub fn frame(_lcd: &mut impl Panel, _b: &BootInfo, _t: u32) {}

/// The wordmark: Lodestone's name (TRADEMARKS.md: a changed build has its own name).
pub const WORDMARK: &[u8] = b"LODESTONE";

/// BOOT-9: the text screen shows at least this long, ms.
pub const LOGO_MS: u32 = 1500;
/// BOOT-9 (decision 531, #268): the owner card shows at least this long, ms (any key skips it), long enough for a
/// finder to read it.
pub const CARD_MS: u32 = 8000;
/// BOOT-9: a check still pending this long, ms, counts as failed.
pub const CHECKS_MS: u32 = 5000;
/// The animation is gone: the firmware's `animating` is false from the first frame.
pub const ANIM_MS: u32 = 0;
/// Kept for the simulator's screenshot names; the animation is gone.
pub const NEEDLE_AT: u32 = 250;
/// Kept for the simulator's screenshot names; the animation is gone.
pub const FLASH_AT: u32 = 630;

/// BOOT-9: whether the boot screen ends `t` ms in: every check reported (`done`), the screen's least time gone or
/// a key pressed on the owner card (`skip`), the animation over; or a check still pending at [`CHECKS_MS`]. The
/// owner card's longer time holds only the screen: the checks still fail at [`CHECKS_MS`].
pub fn ends(t: u32, card: bool, done: bool, skip: bool, animating: bool) -> bool {
    let least = if card { CARD_MS } else { LOGO_MS };
    (done && (t >= least || skip) && !animating) || (!done && t >= CHECKS_MS) || t >= least.max(CHECKS_MS)
}

fn paint(lcd: &mut impl Panel, b: &BootInfo, full: bool) {
    let n = b.checks.len() as i32;
    let done = b.checks.iter().filter(|c| c.state != State::Pending).count() as i32;
    let failed = b.checks.iter().find(|c| c.state == State::Fail);
    if let (Some(o), None) = (b.owner, failed) {
        return card(lcd, b, &o, done, n, full);
    }
    if full {
        lcd.fill(0, 0, 240, 320, BG);
        lcd.text4_aligned(120, 188, Align::Center, WORDMARK, &NAME_26, TEXT, BG);
        // TRADEMARKS.md: Lodestone's version, that it is unofficial, and the Ferrite release it is built from.
        let mut v = Buf::<31>::new();
        lcd.text4_aligned(120, 209, Align::Center, v!(v, "{} \u{b7} unofficial build", b.version), &UI_12, SUB, BG);
        lcd.text4_aligned(120, 225, Align::Center, v!(v, "based on Ferrite {}", ferrite_core::VERSION), &UI_12, SUB, BG);
        if let Some(l) = b.line {
            lcd.text4_aligned(120, 249, Align::Center, fit(l, &UI_15B, COL), &UI_15B, TEXT, BG);
        }
    }
    let _ = (done, n);
    let mut line = Buf::<31>::new();
    let (text, col): (&[u8], u16) = if let Some(c) = failed {
        (v!(line, "{}: {}", c.label, if c.value.is_empty() { "failed" } else { c.value }), RED)
    } else {
        (b.note.unwrap_or(b""), SUB)
    };
    // Each line paints its own full width (no blank first).
    crate::widgets::field(lcd, 0, 240, 276, 298, 290, text, &crate::widgets::st(&UI_12, col, BG, Align::Center));
    // BOOT-9.1: the foot says # is help (HOME-10), unless a failed check needs its "any key"
    let more: &[u8] = if failed.is_some() { b"Any key: continue" } else { b"Press # for help" };
    crate::widgets::field(lcd, 0, 240, 298, 320, 308, more, const { &crate::widgets::st(&UI_12, SUB, BG, Align::Center) });
}

/// The owner card (D13, BootC mock-up): who owns the radio and how to reach them, with the name, version and
/// self-test in one line at the bottom. Any key skips it (the firmware's UI task).
fn card(lcd: &mut impl Panel, b: &BootInfo, o: &Owner, done: i32, n: i32, full: bool) {
    if full {
        card_static(lcd, b, o);
    }
    // The bottom line: wordmark and version, the self-test on the right (the version gives way); the bar.
    let x = 12 + text4_width(WORDMARK, &UI_12B);
    // A slow step's note on the right (the version gives way); nothing while the start-up is quick (decision 215).
    let _ = (done, n);
    let status: &[u8] = b.note.unwrap_or(b"");
    let right = 228 - crate::gfx::text4_width(status, &UI_12);
    crate::widgets::field(lcd, x + 6, 222 - x, 265, 281, 277, fit(b.version.as_bytes(), &UI_12, right - x - 8), const { &crate::widgets::st(&UI_12, SUB, BG, Align::Left) });
    crate::widgets::field(lcd, right, 228 - right, 265, 281, 277, status, const { &crate::widgets::st(&UI_12, SUB, BG, Align::Left) });
}

/// The card's fixed part: drawn once.
fn card_static(lcd: &mut impl Panel, b: &BootInfo, o: &Owner) {
    lcd.fill(0, 0, 240, 320, BG);
    lcd.text4(12, 32, b"THIS RADIO BELONGS TO", &UI_12, SUB, BG);
    if let Some(call) = b.callsign {
        let mut up = [0u8; 16];
        let k = upper(call, &mut up);
        lcd.text4(12, 66, fit(&up[..k], &NAME_26, COL), &NAME_26, TEXT, BG); // 13 characters fit (decision 220)
    }
    lcd.text4(12, 93, fit(o.name, &UI_12B, COL), &UI_12B, TEXT, BG);
    if !o.phone.is_empty() || !o.email.is_empty() {
        lcd.fill(12, 113, COL, 1, LINE);
        lcd.text4(12, 137, b"IF FOUND, PLEASE CONTACT", &UI_12, SUB, BG);
        let mut y = 155;
        for line in [o.phone, o.email].into_iter().filter(|l| !l.is_empty()) {
            lcd.text4(12, y, fit(line, &UI_12B, COL), &UI_12B, TEXT, BG);
            y += 17;
        }
    }
    lcd.text4(12, 277, WORDMARK, &UI_12B, TEXT, BG);
    hint_bar(lcd, &[("Any key", "skip"), ("", "Set in the web app")]);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fb::FrameBuffer;

    fn count(fb: &FrameBuffer, y0: i32, y1: i32, c: u16) -> usize {
        (y0..y1).flat_map(|y| (0..240).map(move |x| (x, y))).filter(|&(x, y)| fb.at(x, y) == c).count()
    }

    fn info<'a>(owner: Option<Owner<'a>>, checks: &'a [Check]) -> BootInfo<'a> {
        BootInfo { version: "v0.1.0", callsign: Some(b"va7fer"), line: Some(b"Hello"), owner, checks, note: None }
    }

    /// The boot screen is plain text: no mark in the old mark's square, the name and the version drawn.
    #[test]
    fn the_boot_screen_is_plain_text() {
        let b = info(None, &[]);
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &b);
        assert!((64..176).all(|x| (28..140).all(|y| fb.at(x, y) == BG)), "no mark in the mark's square");
        assert!((60..180).any(|x| (150..190).any(|y| fb.at(x, y) != BG)), "the name is drawn");
        assert!((60..180).any(|x| (205..220).any(|y| fb.at(x, y) != BG)), "the version is drawn");
    }

    /// BOOT-9 (decision 531, #268): the owner card shows at least 8 s, any key skips it; the text screen at least
    /// 1.5 s; a check still pending at 5 s ends the boot screen (it counts as failed) even while the card shows.
    #[test]
    fn the_owner_card_shows_8_s_unless_a_key_skips_it() {
        assert_eq!(CARD_MS, 8000);
        // The card, every check done: held until 8 s, or ended by a key.
        assert!(!ends(7999, true, true, false, false));
        assert!(ends(8000, true, true, false, false));
        assert!(ends(600, true, true, true, false));
        // The text screen: 1.5 s.
        assert!(!ends(1499, false, true, false, false));
        assert!(ends(1500, false, true, false, false));
        // A check still pending: 5 s, card or not; the card's time doesn't delay the failure.
        assert!(!ends(4999, true, false, false, false));
        assert!(ends(5000, true, false, false, false));
        assert!(ends(5000, false, false, false, true));
    }

    /// BOOT-10: a failed check names itself in red ("failed" when it has no value of its own) with "Any key:
    /// continue" under it, on the text screen even when the owner card is set.
    #[test]
    fn a_failed_check_shows_in_red_on_the_text_screen() {
        let owner = Owner { name: b"Alex", phone: b"", email: b"" };
        let bad = [Check { label: "Flash", value: "", state: State::Fail }];
        let b = info(Some(owner), &bad);
        assert!(!shows_card(&b));
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &b);
        assert!(count(&fb, 276, 298, RED) > 50, "the check's line in red");
        assert!((298..320).flat_map(|y| (0..240).map(move |x| (x, y))).any(|(x, y)| fb.at(x, y) != BG), "any key: continue");
    }

    /// BOOT-9.1: with every check fine, the text screen's foot says "Press # for help" (a line of text there).
    #[test]
    fn the_foot_says_hash_is_help() {
        let ok = [Check { label: "Flash", value: "", state: State::Ok }];
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &info(None, &ok));
        let lit = (298..320).flat_map(|y| (0..240).map(move |x| (x, y))).filter(|&(x, y)| fb.at(x, y) != BG).count();
        assert!(lit > 100, "the help line: {lit} pixels");
    }

    /// SETUP-11: the owner card with only a name has no contact block (no rule, no "If found"); with a phone or an
    /// email it has. The callsign shows in capitals.
    #[test]
    fn the_owner_card_shows_contact_lines_only_when_set() {
        let mut fb = FrameBuffer::new();
        let ok = [Check { label: "Flash", value: "", state: State::Ok }];
        let b = info(Some(Owner { name: b"Alex", phone: b"", email: b"" }), &ok);
        assert!(shows_card(&b));
        draw(&mut fb, &b);
        assert_eq!(count(&fb, 113, 114, LINE), 0);
        assert_eq!(count(&fb, 130, 190, TEXT) + count(&fb, 130, 190, SUB), 0, "no contact block");
        draw(&mut fb, &info(Some(Owner { name: b"Alex", phone: b"", email: b"a@example.ca" }), &ok));
        assert_eq!(count(&fb, 113, 114, LINE), COL as usize, "the rule over the contact block");
        assert!(count(&fb, 150, 170, TEXT) > 50, "the email on the first contact line");
        let mut up = [0u8; 16];
        let n = upper(b"va7fer-9", &mut up);
        assert_eq!(&up[..n], b"VA7FER-9");
    }

    /// BOOT-9: an update repaints only the status line (the name and version stay as drawn: redrawing them flashed
    /// on the radio).
    #[test]
    fn an_update_leaves_the_screen_alone() {
        let mut fb = FrameBuffer::new();
        let pending = [Check { label: "GPS", value: "", state: State::Pending }];
        let b = BootInfo { note: Some(b"Checking GPS"), ..info(None, &pending) };
        draw(&mut fb, &b);
        let before = fb.writes.clone();
        update(&mut fb, &BootInfo { note: None, ..b });
        for y in 0..270 {
            for x in 0..240 {
                let i = (y * 240 + x) as usize;
                assert_eq!(fb.writes[i], before[i], "({x}, {y}) written again");
            }
        }
        assert_eq!(count(&fb, 276, 298, SUB), 0, "the note cleared");
    }

    fn same(a: &FrameBuffer, b: &FrameBuffer) -> bool {
        (0..320).all(|y| (0..240).all(|x| a.at(x, y) == b.at(x, y)))
    }

    /// `draw_at` ignores the time: any `t` gives the same still screen as `draw`.
    #[test]
    fn draw_at_is_the_still_screen_at_any_time() {
        let b = info(None, &[]);
        let mut still = FrameBuffer::new();
        draw(&mut still, &b);
        for t in [0, NEEDLE_AT, FLASH_AT, 5000] {
            let mut fb = FrameBuffer::new();
            draw_at(&mut fb, &b, t);
            assert!(same(&fb, &still), "t = {t}");
        }
    }

    /// `frame` draws nothing, so the firmware's old animation loop leaves the still screen alone.
    #[test]
    fn frame_draws_nothing() {
        let b = info(None, &[]);
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &b);
        let before = fb.writes.clone();
        for t in [0, ANIM_MS, FLASH_AT, 5000] {
            frame(&mut fb, &b, t);
        }
        assert!(fb.writes == before, "frame wrote pixels");
    }

    /// There is no animation: `ANIM_MS` is 0, and with `animating` false the screen ends at its least time.
    #[test]
    fn there_is_no_animation_to_wait_for() {
        assert_eq!(ANIM_MS, 0);
        assert!(!ends(LOGO_MS - 1, false, true, false, false));
        assert!(ends(LOGO_MS, false, true, false, false));
        assert!(!ends(LOGO_MS, false, true, false, true), "an animation would still hold it");
    }

    /// The name and both version lines are drawn on the first frame, with no wait.
    #[test]
    fn the_version_lines_are_drawn() {
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &info(None, &[]));
        assert!(count(&fb, 205, 220, SUB) > 20, "Lodestone's version and unofficial build");
        assert!(count(&fb, 221, 236, SUB) > 20, "based on Ferrite and its version");
    }

    /// The power-on line shows under the version when set and leaves the space empty when not.
    #[test]
    fn the_power_on_line_is_drawn_only_when_set() {
        let with = info(None, &[]);
        let without = BootInfo { line: None, ..info(None, &[]) };
        let mut a = FrameBuffer::new();
        let mut b = FrameBuffer::new();
        draw(&mut a, &with);
        draw(&mut b, &without);
        assert!(count(&a, 240, 270, TEXT) > 50, "the line");
        assert_eq!(count(&b, 240, 270, TEXT), 0, "no line");
    }

    /// A slow step names itself on the status line, and `update` clears it again.
    #[test]
    fn a_slow_step_names_itself_on_the_status_line() {
        let pending = [Check { label: "GPS", value: "", state: State::Pending }];
        let mut fb = FrameBuffer::new();
        draw(&mut fb, &BootInfo { note: Some(b"Checking GPS"), ..info(None, &pending) });
        assert!(count(&fb, 276, 298, SUB) > 20, "the note");
        update(&mut fb, &info(None, &pending));
        assert_eq!(count(&fb, 276, 298, SUB), 0, "the note cleared");
    }

    /// The owner card is still too: `draw_at` gives the same card as `draw`, and the name is on it.
    #[test]
    fn the_owner_card_stays_still() {
        let ok = [Check { label: "Flash", value: "", state: State::Ok }];
        let b = info(Some(Owner { name: b"Alex", phone: b"", email: b"" }), &ok);
        let mut still = FrameBuffer::new();
        draw(&mut still, &b);
        assert!(count(&still, 80, 100, TEXT) > 20, "the owner's name");
        let mut fb = FrameBuffer::new();
        draw_at(&mut fb, &b, 400);
        assert!(same(&fb, &still));
    }
}
