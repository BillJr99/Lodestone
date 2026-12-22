//! Label + value pages as data: the system pages ([`super::info`]), link status, the GPS position and an
//! APRS station. A page is a [`Table`], a `const` (in the slow flash with every unnamed constant; it is read
//! once per redraw): each row a label and a function that writes the value and returns its colour.
//! One renderer ([`App::table`]) draws any table through the one label + value drawer ([`w::kv`]).
//!
//! Adding a row is one line in its table.

use super::shared::*;
use crate::App;
use ferrite_core::msg::Device;
use ferrite_ui::gfx::{Gfx, BG};
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets::{self as w, KvStyle};

/// What a row's value is written from: the App, the radio-wide state, and the page's own thing `x`
/// (a GPS fix, a station; `()` for the radio's own pages).
pub(crate) struct Ctx<'a, C> {
    pub app: &'a App,
    pub dev: &'a Device,
    pub x: &'a C,
}

/// A row's value: written into the buffer, its colour returned.
pub(crate) type Val<C> = fn(&Ctx<'_, C>, &mut Buf<40>) -> u16;

/// A label + value page: its rows, the first row's top, the row height and the row style.
pub(crate) struct Table<C: 'static> {
    pub rows: &'static [(&'static str, Val<C>)],
    pub y: i16,
    pub h: i16,
    pub style: KvStyle,
}

/// Where a scrolling table's rows end (the hint bar starts below).
const TABLE_END: i32 = 298;

impl App {
    /// Label + value row `i` (region R_ROW + i) from y, drawn when what it shows changed. Returns where the next
    /// row starts.
    pub(crate) fn kv(&mut self, lcd: &mut impl Panel, i: usize, y: i32, h: i32, st: &KvStyle, label: &[u8], value: &[u8], c: u16, sel: bool) -> i32 {
        let h = w::kv_h(st, value, h);
        if self.dirty(R_ROW + i, Mix::new().h(&label).h(&value).h(&c).h(&sel).h(&y).get()) {
            w::kv(lcd, y, h, st, label, value, c, sel, self.cue());
        }
        y + h
    }

    /// The rows (bits by row index) a wrapping table draws on one line so it ends above the hint bar: the two-line
    /// rows from the last one up, until it fits (DISP-31, ferrite#575, upstream `5c29fb25`).
    #[inline(never)]
    fn table_one_line<C>(&self, t: &Table<C>, dev: &Device, x: &C, top: usize, shown: usize) -> u32 {
        let mut b = Buf::<40>::new();
        let mut hs = [0i32; 32];
        let mut end = t.y as i32;
        for (i, (_, f)) in t.rows.iter().enumerate().skip(top).take(shown.min(32 - top.min(32))) {
            b.clear();
            f(&Ctx { app: self, dev, x }, &mut b);
            hs[i] = w::kv_h(&t.style, b.as_bytes(), t.h as i32);
            end += hs[i];
        }
        let mut one = 0u32;
        for i in (top..(top + shown).min(32)).rev() {
            if end <= TABLE_END {
                break;
            }
            if hs[i] > 19 {
                one |= 1 << i;
                end -= hs[i] - 19;
            }
        }
        one
    }

    /// Draws a table's rows, row `sel` selected; returns where the next row would start.
    pub(crate) fn table<C>(&mut self, lcd: &mut impl Panel, t: &Table<C>, dev: &Device, x: &C, sel: Option<u8>) -> i32 {
        let mut y = t.y as i32;
        // A table with a selection scrolls to keep it in view when its rows don't all fit above the hint bar.
        let n = t.rows.len();
        // (h 0: rows size themselves, and such a table doesn't scroll)
        let fit = if t.h == 0 { n } else { ((TABLE_END - t.y as i32) / t.h as i32).max(1) as usize };
        let top = match sel {
            Some(s) if n > fit => (s as usize + 1).saturating_sub(fit).min(n - fit),
            _ => 0,
        };
        let shown = if sel.is_some() { fit.min(n) } else { n };
        // DISP-31 (ferrite#575, upstream `5c29fb25`): nothing past the table's end into the hint bar. Rows that
        // would wrap go on one line (cut to fit), from the last one up, until the table fits; a row that still
        // doesn't fit isn't drawn.
        let one_line = if t.style.wrap { self.table_one_line(t, dev, x, top, shown) } else { 0 };
        let one = KvStyle { wrap: false, ..t.style };
        let mut stopped = false;
        for (i, (label, f)) in t.rows.iter().enumerate().skip(top).take(shown) {
            if stopped {
                self.drawn.hash[R_ROW + (i - top)] = 0;
                continue;
            }
            let mut b = Buf::<40>::new();
            let c = f(&Ctx { app: self, dev, x }, &mut b);
            // A row the one-line pass picked draws cut to one line; any row still past the table's end
            // isn't drawn.
            let (st, h, v) = if t.style.wrap && i < 32 && one_line & (1 << i) != 0 {
                let vw = 232
                    - if one.right {
                        8 + ferrite_ui::gfx::text4_width(label.as_bytes(), &ferrite_ui::assets::UI_12) + 8
                    } else {
                        one.vx as i32
                    };
                (&one, 19, w::fit(b.as_bytes(), &ferrite_ui::assets::UI_12, vw))
            } else {
                (&t.style, t.h as i32, b.as_bytes())
            };
            if y + w::kv_h(st, v, h) > TABLE_END {
                self.drawn.hash[R_ROW + (i - top)] = 0;
                stopped = true;
                continue;
            }
            y = self.kv(lcd, i - top, y, h, st, label.as_bytes(), v, c, sel == Some(i as u8));
        }
        // DISP-31: rows that end higher than last time (shorter values, another station) clear what the old ones left
        // below; only on the same screen (a new screen's regions are all forgotten, R_SCROLL among them).
        let was = self.drawn.table_end as i32;
        if self.drawn.hash[R_SCROLL] != 0 && was > y {
            lcd.fill(0, y, 240, was.min(TABLE_END) - y, BG);
        }
        self.drawn.table_end = y as i16;
        // DISP-24: rows above or below the page. Each row draws its own part of the cue (w::kv), so a row's
        // change doesn't send the whole cue again: no rows for the cue's hash.
        let more = shown < n;
        self.scroll_cue(lcd, (0, 0), t.y as i32, y - t.y as i32, more, top as u32, shown as u32, n as u32);
        y
    }
}
