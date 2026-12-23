//! Context-aware Modulation picker: shared bounded mode list for the active VFO slot editor and HF mode.
//! Holds only the cursor and target context until OK confirms, leaving the active mode unchanged on BACK.

use super::hf;
use super::shared::*;
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::slot::{band_name, chan_label, mode_chip, slot_mode_ok, Item, MODES, NAM, SLOT_MODE_IDS, WFM};
use crate::{App, MENU_TIMEOUT_MS};
use ferrite_core::keys::Key;
use ferrite_core::msg::SLOTS;
use ferrite_ui::assets::{UI_12, UI_12B};
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets::{self as w, Row};
use ufmt::uwrite;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Modulation {
    pub slot: u8,
    pub row: u8,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Context {
    Slot(u8),
    Hf,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Choice {
    pub mode: u8,
    pub label: &'static str,
    pub detail: &'static str,
    pub disabled: Option<&'static str>,
}

pub(crate) const SLOT_ORDER: [u8; 8] = [0, 1, 2, NAM, WFM, 3, 4, 5];
pub(crate) const HF_ORDER: [u8; 5] = [hf::FM, hf::AM, hf::USB, hf::LSB, hf::CW];

impl Modulation {
    pub fn for_slot(app: &App, slot: u8) -> Self {
        let s = slot % SLOTS as u8;
        Modulation { slot: s, row: initial_row(app, Context::Slot(s)) }
    }
}

pub(crate) fn count(ctx: Context) -> u8 {
    match ctx {
        Context::Slot(_) => SLOT_ORDER.len() as u8,
        Context::Hf => HF_ORDER.len() as u8,
    }
}

pub(crate) fn active_mode(app: &App, ctx: Context) -> u8 {
    match ctx {
        Context::Slot(slot) => app.slots[slot as usize % SLOTS].cfg().mode,
        Context::Hf => app.set.hf.mode,
    }
}

pub(crate) fn initial_row(app: &App, ctx: Context) -> u8 {
    let m = active_mode(app, ctx);
    let pos = match ctx {
        Context::Slot(_) => SLOT_ORDER.iter().position(|&x| x == m),
        Context::Hf => HF_ORDER.iter().position(|&x| x == m),
    };
    pos.unwrap_or(0) as u8
}

pub(crate) fn move_row(row: u8, d: i32, ctx: Context) -> u8 {
    (row as i32 + d).rem_euclid(count(ctx) as i32) as u8
}

fn slot_block(app: &App, slot: u8) -> Option<(&'static str, Option<crate::text::Resident>)> {
    let s = slot as usize % SLOTS;
    if app.locked() {
        Some(("Locked", Some(txtr!("Keys locked: hold # to unlock."))))
    } else if app.active != slot {
        Some(("Slot changed", Some(txtr!("Active slot changed; open again."))))
    } else if app.slots[s].on_channel() {
        Some(("Channel mode", Some(txtr!("Slot switched to channel mode."))))
    } else if app.slot_off(slot) {
        Some(("Slot off", Some(txtr!("Slot is off: * turns it back on."))))
    } else if app.scan_mask & (1 << slot) != 0 {
        Some(("Scanning", Some(txtr!("Stop scan before changing mode."))))
    } else if app.radio.keyed.is_some() {
        Some(("Transmitting", Some(txtr!("Nothing changes while transmitting."))))
    } else if app.greyed(Item::Mode).is_some() {
        Some(("Blocked", None))
    } else {
        None
    }
}

fn reason(app: &App, full: Option<crate::text::Resident>) -> crate::text::Text {
    full.map_or_else(|| crate::text::Text::from_bytes(app.greyed(Item::Mode).unwrap_or("").as_bytes()), |t| t.read())
}

pub(crate) fn choice(app: &App, ctx: Context, idx: u8) -> Choice {
    match ctx {
        Context::Slot(slot) => {
            let mode = SLOT_ORDER[idx as usize % SLOT_ORDER.len()];
            let label = MODES[mode as usize % MODES.len()];
            let detail = match mode {
                0 => "25 kHz",
                1 => "12.5 kHz",
                2 => "RX only",
                NAM => "8.33 kHz",
                WFM => "Broadcast",
                _ => "HF only",
            };
            let disabled = if let Some((short, _)) = slot_block(app, slot) {
                Some(short)
            } else if matches!(mode, 3..=5) {
                Some("HF only")
            } else {
                None
            };
            Choice { mode, label, detail, disabled }
        }
        Context::Hf => {
            let mode = HF_ORDER[idx as usize % HF_ORDER.len()];
            let label = hf::mode_name(mode);
            let h = app.set.hf;
            let patch = app.radio.ssb_patch;
            let detail = match mode {
                hf::FM => "Chip 1",
                hf::AM => if h.freq >= hf::CHIP1_FROM { "Chip 1" } else { "SI4732" },
                _ => if h.freq >= hf::CHIP1_FROM { "SI4732 exp" } else { "SI4732" },
            };
            let disabled = if app.locked() {
                Some("Locked")
            } else if app.radio.keyed.is_some() {
                Some("Transmitting")
            } else if h.allowed(mode, patch) {
                None
            } else if mode == hf::FM {
                Some("18 MHz+")
            } else if h.freq >= hf::SSB_TOP {
                Some("Below 30 MHz")
            } else {
                Some("Patch needed")
            };
            Choice { mode, label, detail, disabled }
        }
    }
}

pub(crate) fn row_value(c: Choice, active: bool) -> &'static str {
    if let Some(why) = c.disabled {
        why
    } else if active {
        if c.detail == "SI4732 exp" { "Active exp" } else { "Active" }
    } else {
        c.detail
    }
}

pub(crate) fn help_text(app: &App, ctx: Context, idx: u8, b: &mut Buf<64>) {
    b.clear();
    if let Context::Slot(slot) = ctx {
        if let Some((_, full)) = slot_block(app, slot) {
            b.set(reason(app, full).as_bytes());
            return;
        }
    }
    let c = choice(app, ctx, idx);
    if let Some(why) = c.disabled {
        let _ = uwrite!(b, "{}: {}.", c.label, why);
    } else if matches!(ctx, Context::Hf) && c.detail == "SI4732 exp" {
        let _ = uwrite!(b, "OK sets {}. Experimental 18-30 MHz.", c.label);
    } else {
        let _ = uwrite!(b, "OK sets {} ({}). BACK cancels.", c.label, c.detail);
    }
}

pub(crate) fn path_tag(ctx: Context) -> &'static [u8] {
    match ctx {
        Context::Slot(0) => b"EDIT A",
        Context::Slot(1) => b"EDIT B",
        Context::Slot(_) => b"EDIT C",
        Context::Hf => b"HF MODE",
    }
}

pub(crate) fn confirm_slot(app: &mut App, slot: u8, row: u8) -> bool {
    if let Some((_, full)) = slot_block(app, slot) {
        app.beep_refused();
        app.show_toast(crate::text::load(txt!("Mode")).as_bytes(),  reason(app, full).as_bytes(),  false);
        return false;
    }
    let c = choice(app, Context::Slot(slot), row);
    if let Some(why) = c.disabled {
        app.beep_refused();
        app.show_toast(c.label.as_bytes(), why.as_bytes(), false);
        return false;
    }
    if !slot_mode_ok(c.mode) {
        app.beep_refused();
        app.show_toast(c.label.as_bytes(), crate::text::load(txt!("Unsupported mode")).as_bytes(),  false);
        return false;
    }
    let Some(target) = SLOT_MODE_IDS.iter().position(|&m| m == c.mode) else {
        return false;
    };
    let cur = Item::Mode.get(app.slots[slot as usize % SLOTS].cfg()).0;
    let d = target as i32 - cur;
    if d != 0 {
        app.change(Item::Mode, d);
    }
    true
}

pub(crate) fn confirm_hf(app: &mut App, row: u8) -> bool {
    let c = choice(app, Context::Hf, row);
    if let Some(why) = c.disabled {
        app.beep_refused();
        app.show_toast(c.label.as_bytes(), why.as_bytes(), false);
        return false;
    }
    let patch = app.radio.ssb_patch;
    if !app.set.hf.allowed(c.mode, patch) {
        app.beep_refused();
        app.show_toast(c.label.as_bytes(), crate::text::load(txt!("Unavailable here")).as_bytes(),  false);
        return false;
    }
    if matches!(c.mode, hf::USB | hf::LSB | hf::CW) {
        app.set.hf.step = hf::SSB_100HZ;
    }
    hf::tune_to(app, app.set.hf.freq, Some(c.mode));
    true
}

pub(crate) fn hints() -> HintList {
    crate::hints!(UD "Pick", "OK" "Set", "BACK" "Cancel").list()
}

pub(crate) fn active_label(app: &App, ctx: Context) -> &'static str {
    let m = active_mode(app, ctx);
    match ctx {
        Context::Slot(_) => MODES[m as usize % MODES.len()],
        Context::Hf => hf::mode_name(m),
    }
}

pub(crate) fn render(app: &mut App, lcd: &mut impl Panel, _cx: &Cx<impl ChannelStore>, ctx: Context, row: u8) {
    match ctx {
        Context::Slot(slot) => {
            let s = slot as usize % SLOTS;
            let sl = app.slots[s];
            let mut head = Buf::<32>::new();
            if sl.on_channel() {
                chan_label(sl.ch.map_or(0, |c| c.num), &mut head);
            } else {
                head.push(crate::text::load(txt!("VFO \u{b7} ")).as_bytes());
                head.push(band_name(sl.freq()).as_bytes());
            }
            let mut m = Buf::<16>::new();
            mode_chip(sl.cfg(), &mut m);
            let f = sl.freq();
            if app.dirty(R_TOP, Mix::new().h(&slot).h(&head).h(&m).h(&f).get()) {
                w::badge(lcd, 8, 23, slot, true, BG);
                w::field(lcd, 22, 4, 21, 39, 35, b"", const { &w::st(&UI_12, SUB, BG, Align::Left) });
                let fx = 26 + text4_width(head.as_bytes(), &UI_12).clamp(66, 94);
                w::field(lcd, 26, fx - 26, 21, 39, 35, head.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Left) });
                let mut fb = [0u8; 16];
                let n = ferrite_core::freq::format(f, &mut fb);
                w::field(lcd, fx, 200 - fx, 21, 39, 35, &fb[..n], const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
                w::field(lcd, 200, 32, 21, 39, 35, m.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Right) });
                lcd.fill(0, 40, 240, 1, LINE);
            }
        }
        Context::Hf => {
            let h = app.set.hf;
            let band = hf::band_name_of(&h);
            let m = hf::mode_name(h.mode);
            let mut head = Buf::<24>::new();
            head.set(crate::text::load(txt!("HF")).as_bytes());
            if !band.is_empty() {
                head.push(crate::text::load(txt!(" \u{b7} ")).as_bytes());
                head.push(band.as_bytes());
            }
            if app.dirty(R_TOP, Mix::new().h(&h.freq).h(&h.mode).h(&head).get()) {
                w::field(lcd, 8, 88, 21, 39, 35, w::fit(head.as_bytes(), &UI_12, 88), const { &w::st(&UI_12, SUB, BG, Align::Left) });
                let mut fb = [0u8; 16];
                let n = ferrite_core::freq::format(h.freq, &mut fb);
                w::field(lcd, 96, 102, 21, 39, 35, &fb[..n], const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
                w::field(lcd, 198, 34, 21, 39, 35, m.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Right) });
                lcd.fill(0, 40, 240, 1, LINE);
            }
        }
    }

    let now_label = active_label(app, ctx);
    let mut now_buf = Buf::<20>::new();
    let _ = uwrite!(now_buf, "Now {}", now_label);
    if app.dirty(R_NOTE, Mix::new().h(&now_buf).get()) {
        w::field(lcd, 8, 130, 42, 62, 56, crate::text::load(txt!("Modulation")).as_bytes(), const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
        w::field(lcd, 138, 94, 42, 62, 56, now_buf.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Right) });
    }

    let cur_mode = active_mode(app, ctx);
    let n = count(ctx);
    for i in 0..n {
        let c = choice(app, ctx, i);
        let is_active = c.mode == cur_mode;
        let r = Row {
            num: Some(i + 1),
            name: c.label.as_bytes(),
            value: row_value(c, is_active).as_bytes(),
            dot: c.disabled.is_none() && is_active,
            selected: i == row,
            grey: c.disabled.is_some(),
        };
        app.list_row(lcd, i as usize, 64 + 24 * i as i32, 24, &r);
    }

    let mut hbuf = Buf::<64>::new();
    help_text(app, ctx, row, &mut hbuf);
    app.help_box(lcd, 258, 40, hbuf.as_bytes(), path_tag(ctx));
}

impl View for Modulation {
    fn name(self) -> crate::text::Txt {
        txt!("Modulation")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(crate::text::load(txt!("Mode")).as_bytes());
    }

    fn timeout(self) -> Option<u32> {
        Some(MENU_TIMEOUT_MS)
    }

    fn ptt(self, _app: &mut App, _down: bool) {}

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        use Press::*;
        let ctx = Context::Slot(self.slot);
        match (e.key, e.press) {
            (Key::Up, Short | Repeat) => app.screen = crate::Screen::Modulation(Modulation { row: move_row(self.row, -1, ctx), ..self }),
            (Key::Down, Short | Repeat) => app.screen = crate::Screen::Modulation(Modulation { row: move_row(self.row, 1, ctx), ..self }),
            (Key::Digit(d), Short) if d >= 1 && d <= count(ctx) => {
                app.screen = crate::Screen::Modulation(Modulation { row: d - 1, ..self });
            }
            (Key::Menu, Short) => {
                if confirm_slot(app, self.slot, self.row) {
                    app.back();
                }
            }
            (Key::Exit, Short) => app.back(),
            _ => {}
        }
    }

    fn knob(self, app: &mut App, d: i32, _: &impl ChannelStore) {
        let ctx = Context::Slot(self.slot);
        app.screen = crate::Screen::Modulation(Modulation { row: move_row(self.row, d, ctx), ..self });
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        render(app, lcd, cx, Context::Slot(self.slot), self.row);
    }

    fn hints(self, _: &App) -> HintList {
        hints()
    }
}
