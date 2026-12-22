//! Slot B receive tools. The frequency and tones in a candidate are only shown until accepted.

use super::shared::*;
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::tracking::{self, B, Candidate, Hit};
use crate::{App, Screen};
use ferrite_core::freq::{Freq10, receivable};
use ferrite_core::keys::Key;
use ferrite_ui::assets::{UI_12, UI_12B};
use ferrite_ui::gfx::{Align, BG, SUB, SURFACE, TEXT};
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets as w;
use ufmt::uwrite;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Track {
    row: u8,
    scratch: bool,
    preview: Option<Candidate>,
}

crate::screens::shared::mix_fields!(Track { row, scratch, preview });

impl Track {
    fn hit(self, app: &App) -> Hit {
        if self.scratch { app.tracking.scratch(self.row as usize) } else { app.tracking.hit(self.row as usize) }
    }
}

/// Load a B receive preview without inheriting a previous duplex offset or transmit tone.
pub(crate) fn listen(app: &mut App, f: Freq10, tone: u16, store: &impl ChannelStore) -> bool {
    if !receivable(f) || app.aprs_slot(B) || app.off_refuse(B) {
        return false;
    }
    if !app.tracking.has_preview() {
        let slot = *app.slot(B);
        app.tracking.set_preview_slot(&slot);
    }
    if app.scan_mask & (1 << B) != 0 {
        app.stop_scan(B, store);
    }
    let mut cfg = *app.slot(B).cfg();
    cfg.offset = 0;
    cfg.split = false;
    cfg.reverse = false;
    cfg.rx_tone = tone;
    cfg.tx_tone = 0;
    app.set_vfo(B, f);
    app.set_vfo_cfg(B, cfg);
    true
}

impl View for Track {
    fn name(self) -> crate::text::Txt {
        txt!("B Tracking")
    }

    fn key(self, app: &mut App, e: KeyEvent, store: &impl ChannelStore) {
        use Press::*;
        let hit = self.hit(app);
        if let Some(p) = self.preview {
            match (e.key, e.press, app.tracking.has_preview()) {
                (Key::Menu, Short, true) if !app.slot(B).on_channel()
                    && app.slot(B).freq() == p.rx && app.scan_mask & (1 << B) == 0 => {
                    let cfg = p.accept(*app.slot(B).cfg());
                    app.tracking.clear_preview();
                    app.set_vfo_cfg(B, cfg);
                    app.screen = Screen::Track(Track { preview: None, ..self });
                    app.show_toast(crate::text::load(txt!("Offset accepted")).as_bytes(), crate::text::load(txt!("Slot B")).as_bytes(),  false);
                }
                (Key::Exit, Short, _) => app.screen = Screen::Track(Track { preview: None, ..self }),
                _ => {}
            }
            return;
        }
        match (e.key, e.press) {
            (Key::Digit(1), Short) if app.low_power() => app.lpm_refuse(),
            (Key::Digit(1), Short) if !app.aprs_slot(B) && !app.off_refuse(B) => {
                let next = super::scope::open_tracking(app);
                app.open_screen(next);
            }
            (Key::Digit(2), Short) if !app.aprs_slot(B) => {
                if app.scan_mask & (1 << B) != 0 {
                    app.open_screen(Screen::Scan(super::scan::Scan { slot: B, list: false, sel: 0 }));
                } else {
                    let before = app.screen;
                    super::scan::side2_slot(app, B, store);
                    if let next @ Screen::Scan(_) = app.screen {
                        app.screen = before;
                        app.open_screen(next);
                    }
                }
            }
            (Key::Digit(3), Short) if app.scan_hit[B as usize] != 0 => super::scan::skip(app, B),
            (Key::Digit(5), Short) => app.open_screen(Screen::Heatmap(super::heatmap::Heatmap)),
            (Key::Digit(4), Short) if app.low_power() => app.lpm_refuse(),
            (Key::Digit(4), Short) if hit.freq != 0 && listen(app, hit.freq, 0, store) => {
                let next = super::probe::open_tracking_tone(app);
                app.open_screen(next);
            }
            (Key::Digit(d @ 1..=3), Long) if hit.freq != 0 => {
                app.tracking.set_scratch((d - 1) as usize, hit);
                app.show_toast(crate::text::load(txt!("Scratch saved")).as_bytes(),  w::freq3(hit.freq).as_bytes(),  false);
            }
            (Key::Up | Key::Down, Short | Repeat) => {
                let n = if self.scratch { tracking::SCRATCH } else { tracking::CAP };
                let d = if e.key == Key::Up { n - 1 } else { 1 };
                app.screen = Screen::Track(Track { row: ((self.row as usize + d) % n) as u8, ..self });
            }
            (Key::Hash, Short) => app.screen = Screen::Track(Track { row: 0, scratch: !self.scratch, ..self }),
            (Key::Menu, Short) if hit.freq != 0 && listen(app, hit.freq, hit.tone, store) => {
                if !self.scratch {
                    let usual = crate::slot::usual_shift(hit.freq, app.set.region());
                    let preview = tracking::candidate(store, hit.freq, usual);
                    app.screen = Screen::Track(Track { preview, ..self });
                }
            }
            (Key::Exit, Short) => app.back(),
            _ => {}
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, _: &Cx<impl ChannelStore>) {
        let hit = self.hit(app);
        let rx_only = app.tracking.has_preview();
        if !app.dirty(R_PAGE, app.tracking.state_hash_into(Mix::new().h(&self)).get()) {
            return;
        }
        line(app, lcd, R_TOP, 44, crate::text::load(if rx_only { txt!("Slot B  |  Receive only") } else { txt!("Slot B  |  Receive tracking") }).as_bytes(), true);
        // Both views own the same row rectangles. Empty rows erase old content on a layout change.
        for i in 0..tracking::CAP {
            let mut b = Buf::<40>::new();
            let selected = if let Some(p) = self.preview {
                match i {
                    0 => b.push(p.source.label()),
                    1 => {
                        b.push(crate::text::load(txt!("RX ")).as_bytes());
                        b.push(w::freq3(p.rx).as_bytes());
                    }
                    2 => {
                        b.push(crate::text::load(txt!("Candidate TX ")).as_bytes());
                        b.push(w::freq3(p.tx).as_bytes());
                    }
                    3 => {
                        let mut tone = Buf::<16>::new();
                        crate::slot::tone_text(p.tone, &mut tone);
                        b.push(crate::text::load(txt!("Candidate tone ")).as_bytes());
                        b.push(if tone.is_empty() { b"none" } else { tone.as_bytes() });
                    }
                    6 => b.push(crate::text::load(txt!("OK sets offset and TX tone.")).as_bytes()),
                    7 => b.push(crate::text::load(txt!("BACK keeps slot B receive-only.")).as_bytes()),
                    _ => {}
                }
                i == 0
            } else {
                let h = if self.scratch { app.tracking.scratch(i) } else { app.tracking.hit(i) };
                let has_slot = if self.scratch { i < tracking::SCRATCH } else { i < tracking::CAP };
                if has_slot {
                    let _ = uwrite!(b, "{}  ", i + 1);
                    if h.freq == 0 {
                        b.push(crate::text::load(txt!("Empty")).as_bytes());
                    } else {
                        b.push(w::freq3(h.freq).as_bytes());
                        let _ = uwrite!(b, "  {}dBm  {}x", h.peak, h.count);
                    }
                }
                i == self.row as usize
            };
            line(app, lcd, R_ROW + i, 69 + 22 * i as i32, b.as_bytes(), selected);
        }
        let mut observed = Buf::<32>::new();
        let (actions, capture) = if self.preview.is_none() {
            let mut tone = Buf::<16>::new();
            crate::slot::tone_text(hit.tone, &mut tone);
            if !tone.is_empty() {
                observed.push(crate::text::load(txt!("Observed tone: ")).as_bytes());
                observed.push(tone.as_bytes());
            }
            let actions = if self.scratch { txt!("Hold 1-3 to copy into scratch") } else { txt!("1 Scope  2 Scan  3 Skip current") };
            (actions, txt!("4 Capture tone  5 Heatmap"))
        } else {
            (txt!(""), txt!(""))
        };
        line(app, lcd, R_NOTE, 244, observed.as_bytes(), false);
        line(app, lcd, R_LINE, 264, crate::text::load(actions).as_bytes(), false);
        line(app, lcd, R_LINE + 1, 284, crate::text::load(capture).as_bytes(), false);
    }

    fn hints(self, _: &App) -> HintList {
        if self.preview.is_some() {
            crate::hints!("OK" "Accept", "BACK" "RX only").list()
        } else if self.scratch {
            crate::hints!("#" "Hits", "OK" "Listen", UD "Move").list()
        } else {
            crate::hints!("#" "Scratch", "OK" "Preview", UD "Move").list()
        }
    }
}

fn line(app: &mut App, lcd: &mut impl Panel, region: usize, y: i32, text: &[u8], selected: bool) {
    if !app.dirty(region, Mix::new().b(text).h(&selected).get()) {
        return;
    }
    let style = if selected { w::st(&UI_12B, TEXT, SURFACE, Align::Left) } else { w::st(&UI_12, SUB, BG, Align::Left) };
    w::field(lcd, 8, 224, y, (y + 20).min(300), (y + 15).min(298), text, &style);
}
