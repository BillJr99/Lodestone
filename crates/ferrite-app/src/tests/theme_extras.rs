//! Host tests for `lodestone-theme-extras`: themes 7-8, hue presets, the Clock list and its read-only Date.

use super::*;
use crate::gpsdata::{date_text, local_date};
use crate::persist::{Persist, Sink, Source};
use crate::screens::groups::Group;
#[cfg(feature = "line-cmds")]
use crate::screens::groups::{change, reset};
use crate::settings::{Settings, THEMES, TIME_ZONES, TZ_DEFAULT};
use crate::term::cmd::{dump_line, list_line, run as cmd_run, Done, DumpPos, Line};
use ferrite_core::gps::{civil_from_days, unix_time};
use ferrite_ui::fb::FrameBuffer;
use ferrite_ui::gfx::BG;
use ferrite_ui::text::Buf;
use ferrite_ui::theme;
use std::string::String;
use std::vec::Vec;

const UNIX_2026_11_30_1200: u32 = 1_796_040_000;

fn tz_idx(q: i8) -> u8 {
    TIME_ZONES.iter().position(|&x| x == q).expect("tz exists") as u8
}

fn menu0(t: &mut T, path: &[u8]) {
    t.hold(Key::Exit);
    t.tap(Key::Menu);
    t.tap(Key::Digit(0));
    for &d in path {
        t.tap(Key::Digit(d));
    }
}

fn term_run(app: &mut App, cmdline: &str) -> Vec<String> {
    let dev = Device::default();
    let st = store();
    let live = ferrite_core::msg::LiveAll::default();
    let mut lines = Vec::new();
    match cmd_run(app, &st, &dev, cmdline.as_bytes(), false) {
        Ok(Done::Said(m)) | Err(m) => {
            lines.push(String::from_utf8_lossy(m.as_bytes()).into_owned());
        }
        Ok(Done::List(l)) => {
            let mut out = Line::new();
            let mut i = 0u16;
            while list_line(app, &st, &dev, &live, l, i, &mut out) {
                lines.push(String::from_utf8_lossy(out.as_bytes()).into_owned());
                i += 1;
            }
        }
        Ok(_) => {}
    }
    lines
}

fn dump_all(app: &App) -> Vec<String> {
    let dev = Device::default();
    let st = store();
    let mut pos = DumpPos::default();
    let mut out = crate::term::cmd::Line::new();
    let mut lines = Vec::new();
    while dump_line(app, &st, &dev, &mut pos, &mut out) {
        lines.push(String::from_utf8_lossy(out.as_bytes()).into_owned());
    }
    lines
}

struct BufIo(Vec<u8>, usize);
impl Sink for BufIo {
    fn put(&mut self, b: &[u8]) {
        self.0.extend_from_slice(b);
    }
}
impl Source for BufIo {
    fn take(&mut self, b: &mut [u8]) -> bool {
        if self.1 + b.len() > self.0.len() {
            return false;
        }
        b.copy_from_slice(&self.0[self.1..self.1 + b.len()]);
        self.1 += b.len();
        true
    }
}

#[test]
fn clock_row_opens_its_list() {
    let mut t = T::new();
    assert_eq!(crate::screens::nav::menu0(&[6, 6]), None);
    menu0(&mut t, &[6, 6]);
    assert_eq!(t.app.screen(), Screen::Group(Group { g: 6, sub: 6, row: 0 }));

    // 0 6 6 1 cycles 4 states: 24h+GPS, 24h, 12h+GPS, 12h.
    let mut seen = Vec::new();
    for _ in 0..4 {
        seen.push((t.app.set.clock, t.app.set.clock_gps));
        t.knob(1);
    }
    assert_eq!(seen, [(0, true), (0, false), (1, true), (1, false)]);

    // 0 6 6 3 opens the Clock text entry screen.
    menu0(&mut t, &[6, 6, 3]);
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Text(_)));
}

#[test]
#[cfg(feature = "line-cmds")]
fn date_row_shows_the_civil_date() {
    assert_eq!(unix_time(30_11_26, 12_00_00), Some(UNIX_2026_11_30_1200));

    let mut t = T::new();
    t.app.set.tz = TZ_DEFAULT;
    t.app.sat_clock(Some(UNIX_2026_11_30_1200), true, None);
    let dev = Device::default();
    let st = store();
    let (_, val, dot, _) = Group { g: 6, sub: 6, row: 1 }.row(&t.app, &dev, &st, 1);
    assert_eq!(val.as_bytes(), b"2026-11-30");
    assert!(!dot);
    let g = term_run(&mut t.app, "get 0 6 6 2");
    assert!(g.iter().any(|l| l.contains("0 6 6 2 Date: 2026-11-30")), "{g:?}");

    // Without clock -> "--" on both Group::row and `get 0 6 6 2`.
    t.app.sat_clock(None, false, None);
    let (_, val_none, _, _) = Group { g: 6, sub: 6, row: 1 }.row(&t.app, &dev, &st, 1);
    assert_eq!(val_none.as_bytes(), b"--");
    let g_none = term_run(&mut t.app, "get 0 6 6 2");
    assert!(g_none.iter().any(|l| l.contains("0 6 6 2 Date: --")), "{g_none:?}");

    // `dump` has no `set 0 6 6 2`; `set 0 6 6 2 ...` is refused; knob and # do nothing.
    let d = dump_all(&t.app);
    assert!(!d.iter().any(|l| l.starts_with("set 0 6 6 2")), "{d:?}");
    let refused = term_run(&mut t.app, "set 0 6 6 2 2026-11-30");
    assert!(refused.iter().any(|l| l.contains("can't be set yet")), "{refused:?}");
    assert!(!change(&mut t.app, &[6, 6, 2], 1));
    let before = *t.app.settings();
    reset(&mut t.app, &[6, 6, 2]);
    assert_eq!(*t.app.settings(), before);
}

#[test]
fn date_follows_the_zone_across_local_midnight() {
    // 2026-11-30 23:30:00Z and 2026-12-01 00:30:00Z
    let t_2330 = UNIX_2026_11_30_1200 + 11 * 3600 + 30 * 60;
    let t_0030 = UNIX_2026_11_30_1200 + 12 * 3600 + 30 * 60;
    let plus2 = tz_idx(8);
    let minus5 = tz_idx(-20);

    let mut b = Buf::<24>::new();
    date_text(Some(t_2330), plus2, &mut b);
    assert_eq!(b.as_bytes(), b"2026-12-01", "UTC 23:30 at +02:00 is next local day");
    date_text(Some(t_0030), minus5, &mut b);
    assert_eq!(b.as_bytes(), b"2026-11-30", "UTC 00:30 at -05:00 is previous local day");
    assert_eq!(local_date(t_2330, TZ_DEFAULT), (2026, 11, 30));

    // Non-leap 2027-02-28 vs leap 2028-02-29.
    let u27 = unix_time(28_02_27, 12_00_00).unwrap();
    date_text(Some(u27), TZ_DEFAULT, &mut b);
    assert_eq!(b.as_bytes(), b"2027-02-28");
    let d27 = civil_from_days((u27 / 86_400) as i32 + 1);
    assert_eq!(d27, (2027, 3, 1));
    let u28 = unix_time(29_02_28, 12_00_00).unwrap();
    date_text(Some(u28), TZ_DEFAULT, &mut b);
    assert_eq!(b.as_bytes(), b"2028-02-29");
}

#[test]
fn theme_picker_cycles_nine_names() {
    assert_eq!(THEMES.len(), 9);
    assert_eq!(THEMES.at(6), "Oldtimer");
    assert_eq!(THEMES.at(7), "Green LCD");
    assert_eq!(THEMES.at(8), "Custom");

    let mut t = T::new();
    t.app.set.theme = 6;
    menu0(&mut t, &[7, 1]);
    let dev = Device::default();
    let st = store();
    assert_eq!(Group { g: 7, sub: 0, row: 0 }.row(&t.app, &dev, &st, 0).1.as_bytes(), b"Oldtimer");
    t.knob(1);
    assert_eq!(t.app.set.theme, 7);
    assert_eq!(Group { g: 7, sub: 0, row: 0 }.row(&t.app, &dev, &st, 0).1.as_bytes(), b"Green LCD");
    t.knob(1);
    assert_eq!(t.app.set.theme, 8);
    assert_eq!(Group { g: 7, sub: 0, row: 0 }.row(&t.app, &dev, &st, 0).1.as_bytes(), b"Custom");
    t.knob(1);
    assert_eq!(t.app.set.theme, 0);
}

#[test]
fn custom_hue_redraws_without_a_theme_change() {
    let mut t = T::new();
    t.app.set.theme = theme::CUSTOM;
    t.app.set.theme_hue = 0;
    let mut fb = FrameBuffer::new();
    t.render(&mut fb);
    assert_eq!(fb.at(0, 0), theme::mono(BG, theme::hue_rgb(0)));

    // Changing only theme_hue while CUSTOM is active repaints the whole palette immediately.
    t.app.set.theme_hue = 6;
    t.render(&mut fb);
    assert_eq!(theme::hue(), 6);
    assert_eq!(fb.at(0, 0), theme::mono(BG, theme::hue_rgb(6)));

    // Changing theme_hue while another theme is active updates stored hue without changing palette.
    t.app.set.theme = theme::DARK;
    t.render(&mut fb);
    let frame0 = t.app.frames;
    t.app.set.theme_hue = 2;
    t.render(&mut fb);
    assert_eq!(t.app.frames, frame0, "non-Custom theme should not full-redraw on hue change");
    assert_eq!(t.app.set.theme_hue, 2);
}

#[test]
fn settings_round_trip_and_downgrade() {
    let mut s = Settings::DEFAULT;
    s.theme = theme::CUSTOM;
    s.theme_hue = 9;
    let mut io = BufIo(Vec::new(), 0);
    s.save(&mut io);

    let mut loaded = Settings::DEFAULT;
    loaded.load(&mut io);
    assert_eq!(io.1, io.0.len());
    assert_eq!((loaded.theme, loaded.theme_hue), (theme::CUSTOM, 9));

    // Truncated pre-hue record: reader leaves theme_hue at its default 0.
    let short_len = io.0.len() - 9; // no hue, satellite Doppler, Remote keys, peak hold, SSTV capture profile, speaker mic gain, voice filters, ppm tail or Dual scan

    let mut short_io = BufIo(io.0[..short_len].to_vec(), 0);
    let mut short_loaded = Settings::DEFAULT;
    short_loaded.load(&mut short_io);
    assert_eq!(short_loaded.theme, theme::CUSTOM);
    assert_eq!(short_loaded.theme_hue, 0);

    // Out-of-range theme or hue sanitizes to 0.
    let mut bad = Settings { theme: 200, theme_hue: 99, ..Settings::DEFAULT };
    bad.sanitize();
    assert_eq!((bad.theme, bad.theme_hue), (0, 0));
}

#[test]
fn older_build_reads_new_theme_ids() {
    const OLD_THEMES: [&str; 7] = ["Dark", "Daylight", "Night red", "Cyberpunk", "Green phosphor", "Amber", "Oldtimer"];
    // Stored 7 (Green LCD) and 8 (Custom) on an older 7-theme build:
    // label uses THEMES.at(theme % 7), while map() falls through `_ => base(c)` (Dark palette).
    assert_eq!(OLD_THEMES[7 % OLD_THEMES.len()], "Dark");
    assert_eq!(OLD_THEMES[8 % OLD_THEMES.len()], "Daylight");
    assert_eq!(theme::base(BG), BG);
}

#[test]
fn clock_reset_moved_to_its_row() {
    let mut t = T::new();
    t.app.set.clock = 1;
    t.app.set.clock_gps = false;
    menu0(&mut t, &[6, 6, 1]);
    t.tap(Key::Hash);
    assert_eq!((t.app.set.clock, t.app.set.clock_gps), (Settings::DEFAULT.clock, Settings::DEFAULT.clock_gps));
}

#[test]
#[cfg(feature = "line-cmds")]
fn clock_carve_out_term() {
    let mut t = T::new();
    let r = term_run(&mut t.app, "set 0 6 6 12 h");
    assert!(!r.is_empty());
    assert_eq!((t.app.set.clock, t.app.set.clock_gps), (1, false));
    let g = term_run(&mut t.app, "get 0 6 6");
    assert!(g.iter().any(|l| l.contains("0 6 6 1 Clock: 12 h")), "{g:?}");
}

#[test]
#[cfg(feature = "line-cmds")]
fn no_radio_commands_from_display_settings() {
    let mut t = T::new();
    t.cmds();
    let allowed = |c: &RadioCmd| matches!(c, RadioCmd::Activity | RadioCmd::Beep { .. } | RadioCmd::PauseWatch(0) | RadioCmd::VoxScreen(_));

    // Clock row `[6, 6, 1]` and Date row `[6, 6, 2]`:
    menu0(&mut t, &[6, 6, 1]);
    t.knob(1);
    assert!(!t.app.settings().clock_gps);
    t.tap(Key::Down); // row 2: Date (read-only)
    let set_before = *t.app.settings();
    t.knob(1);
    assert_eq!(*t.app.settings(), set_before);

    // Theme `[7, 1]` and Theme colour `[7, 3, 4]`:
    menu0(&mut t, &[7, 1]);
    t.knob(-1);
    assert_eq!(t.app.settings().theme, theme::CUSTOM);
    menu0(&mut t, &[7, 3, 4]);
    t.knob(1);
    assert_eq!(t.app.settings().theme_hue, 1);

    // Every emitted command from keypad navigation & changes must be keypad-only.
    for cmd in t.cmds() {
        assert!(allowed(&cmd), "unexpected radio command: {cmd:?}");
    }

    // Same over terminal commands `set 0 7 1` and `set 0 7 3 4`:
    t.hold(Key::Exit);
    let out1 = term_run(&mut t.app, "set 0 7 1 Green LCD");
    assert!(!out1.is_empty());
    assert_eq!(t.app.settings().theme, theme::GREEN_LCD);
    let out2 = term_run(&mut t.app, "set 0 7 3 4 Lime");
    assert!(!out2.is_empty());
    assert_eq!(t.app.settings().theme_hue, 6);
    for cmd in t.cmds() {
        assert!(allowed(&cmd), "unexpected radio command from terminal: {cmd:?}");
    }
}
