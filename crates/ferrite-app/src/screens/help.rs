//! Help, from # on Home (the read-only ring; manual chapter 36, HELP-1 to HELP-5): the manual's QR code and the
//! key card as pages, reached with ◀▶ like the self-test. Read only, rarely opened: the text lives in slow flash.
//! Each table below is one NUL-ended string per row, "key|action", read through `ferrite_core::strtab`: a table of
//! 8-byte slices cost more than the text itself (the keys and actions are short).

use super::shared::*;
use crate::App;
use ferrite_core::strtab;
use ferrite_ui::assets::*;
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::qr::{MANUAL_URL, QR_SIZE};
use ferrite_ui::widgets as w;

/// A key and what it does, packed into one string as "key|action": a row's own separator is `|`, the table's is
/// NUL (a row ends at its NUL), and neither a key nor an action holds a `|` (the golden test asserts it).
#[derive(Clone, Copy)]
pub(crate) struct Row(&'static str);

impl Row {
    /// The key column and the action column; a row with an empty key is a section heading.
    pub(crate) fn parts(self) -> (&'static str, &'static str) {
        self.0.split_once('|').unwrap_or((self.0, ""))
    }

    /// The row's two columns as one "key|action" line, as the tables pack them.
    #[cfg(test)]
    pub(crate) fn text(self) -> &'static str {
        self.0
    }
}

/// The rows of a NUL-ended table, in order.
pub(crate) fn rows_in(table: &'static str) -> impl Iterator<Item = Row> {
    strtab::items(table).map(Row)
}

/// Where the action column starts; keys are drawn in bold from x = 8, as in the hint bar.
pub(crate) const ACTION_X: i32 = 80;
/// The action column's width (to an 8 px right margin).
pub(crate) const ACTION_W: i32 = 240 - 8 - ACTION_X;
const ROW_H: i32 = 18;

/// HELP-3: home's keys (Appendix B, the key card), one line each.
pub(crate) const HOME_KEYS: &str = concat!(
    "Knob \x18\x19|Tune or step channels\0",
    "\x1b\x1a|Band, or zone\0",
    "0-9|Type freq or channel\0",
    "*|Mute slot; point\0",
    "ABC|Next slot, A-B-C\0", // the SLOT key, named as it is marked
    "Hold ABC|Edit the slot\0",
    "V/M|VFO or channel\0",
    "Hold V/M|Zones\0",
    "MENU|Quick settings\0",
    "Hold MENU|More settings\0",
    "MENU 0|Menu by number\0",
    "#|Help; pause watch\0", // HOME-10 (decision 376): # opens the Help ring
    "Hold #|Key lock\0",
    "Hold *|Quick menu\0",
    "Hold BACK|Home, from anywhere\0",
);

/// HELP-3: the side keys and PTTs.
pub(crate) const SIDE_KEYS: &str = concat!(
    "|SIDE1 (PF1)\0",
    "Tap|Monitor on or off\0",
    "Hold|Monitor while held\0",
    "+ Knob \x18\x19|Squelch\0",
    "+ \x1b\x1a|Clarifier\0",
    "|SIDE2 (PF2)\0",
    "Tap|Scan start or stop\0",
    "Hold|Frequency counter\0",
    "+ Knob \x18\x19|1 MHz or 10 channels\0",
    "|PTT\0",
    "PTT A|Transmit, active slot\0",
    "PTT B|Transmit on slot B\0",
    "PTT+SIDE2|Tone burst\0",
);

/// HELP-5: the menu numbers most often wanted (MENU, then the digits).
pub(crate) const MENU_NOS: &str = concat!(
    "0 4 1|SSTV capture\0",
    "0 2 1|Channels\0",
    "0 2 3|Zones\0",
    "0 2 5|FM broadcast\0",
    "0 3 1 6|Band scope\0",
    "0 3 2|Frequency counter\0",
    "0 3 3|HF mode\0",
    "0 3 5|Tone search\0",
    "0 5 1|APRS heard\0",
    "0 5 2|Messages\0",
    "0 7 2|Home layout\0",
    "0 9 2 1|Bluetooth\0",
    "0 9 7 1|Run setup again\0",
);

/// One key | action line at baseline `b`, or a section heading when the key is empty.
fn row_pair(lcd: &mut impl Panel, b: i32, key: &str, action: &str) {
    if key.is_empty() {
        w::field(lcd, 8, 224, b - 13, b + 4, b, action.as_bytes(), const { &w::st(&UI_12B, BLUE, BG, Align::Left) });
        return;
    }
    w::key_label(lcd, 8, b, key, "", BG, true);
    w::field(lcd, ACTION_X, ACTION_W, b - 13, b + 4, b, action.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Left) });
}

/// A packed "key|action" row at baseline `b`.
fn row(lcd: &mut impl Panel, b: i32, r: Row) {
    let (key, action) = r.parts();
    row_pair(lcd, b, key, action);
}

/// A page of rows from the top of the content area, `h` px apart, with an optional heading line.
fn rows(lcd: &mut impl Panel, head: &[u8], rows: impl Iterator<Item = Row>, h: i32) {
    let mut b = 37;
    if !head.is_empty() {
        w::field(lcd, 8, 224, 22, 40, 36, head, const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
        lcd.fill(0, 41, 240, 1, LINE);
        b = 58;
    }
    for r in rows {
        row(lcd, b, r);
        b += h;
    }
}

/// HELP-4: the holds page's rows: closer than the others' so its 17 lines fit above the hint bar.
const HOLD_ROW_H: i32 = 16;

/// HELP-4: the ten hold digits, from the table the shortcut list (MENU 0 9 1 2) runs.
const DIGITS: [&str; 10] = ["0", "1", "2", "3", "4", "5", "6", "7", "8", "9"];

/// HELP-4: the holds that aren't digit shortcuts, before the ten (EDIT-1, KEY-26, MENU-2, KEY-5, HOME-17,
/// KEY-13; decision 376: the key holds first, as # opens this page first).
pub(crate) const HOLD_KEYS: &str = concat!(
    "ABC|Edit the slot\0",
    "V/M|Zones\0",
    "MENU|More settings\0",
    "BACK|Home, from anywhere\0",
    "*|Quick menu\0",
    "#|Key lock\0",
);

/// The Holds page's own first row: a heading, above the six key holds.
const HOLD_HEADING: &str = "|Shortcuts - long press (hold)";

/// HELP-2: the QR code, centred, and the address under it.
fn manual(lcd: &mut impl Panel) {
    const SCALE: i32 = 5;
    let side = (QR_SIZE + 8) * SCALE;
    let y = 30;
    w::manual_qr(lcd, (240 - side) / 2, y, SCALE);
    let t = y + side + 8;
    w::field(lcd, 8, 224, t, t + 17, t + 13, "The full manual".as_bytes(), const { &w::st(&UI_12B, TEXT, BG, Align::Center) });
    w::field(lcd, 8, 224, t + 18, t + 35, t + 31, MANUAL_URL.as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Center) });
}

/// Which help page, drawn once per visit (the page is static).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Help {
    Manual,
    HomeKeys,
    SideKeys,
    Digits,
    MenuNos,
}

crate::screens::shared::mix_enum!(Help);

pub(crate) fn render(app: &mut App, lcd: &mut impl Panel, h: Help) {
    if !app.dirty(R_TOP, Mix::new().h(&h).get()) {
        return;
    }
    lcd.fill(0, 21, 240, 279, BG);
    match h {
        Help::Manual => manual(lcd),
        Help::HomeKeys => rows(lcd, b"", rows_in(HOME_KEYS), ROW_H),
        Help::SideKeys => rows(lcd, b"", rows_in(SIDE_KEYS), ROW_H),
        Help::Digits => {
            // the heading a row of its own, then the six key holds (the table above), then the ten digit holds
            // from the shortcut list's own table; a plain loop, as core's iterator adapters (a zip) would land in
            // fast flash
            let mut b = 37;
            row(lcd, b, Row(HOLD_HEADING));
            b += HOLD_ROW_H;
            for r in rows_in(HOLD_KEYS) {
                row(lcd, b, r);
                b += HOLD_ROW_H;
            }
            let mut d = 0;
            while d < DIGITS.len() {
                row_pair(lcd, b, DIGITS[d], super::shortcut::SHORTCUTS[d]);
                d += 1;
                b += HOLD_ROW_H;
            }
        }
        Help::MenuNos => rows(lcd, "MENU, then the number".as_bytes(), rows_in(MENU_NOS), ROW_H),
    }
}

/// The help rows become NUL-separated string tables read through `ferrite_core::strtab` (Ferrite v0.9.13
/// f038b165, 7e72037d): every key and action must read back exactly as it does now.
#[cfg(test)]
mod golden_tests {
    use super::*;

    /// Each table's rows, joined one per line as "key|action" (an empty key is a section heading).
    fn rows_text(table: &'static str) -> std::string::String {
        let mut out = std::string::String::new();
        for (i, r) in rows_in(table).enumerate() {
            if i > 0 {
                out.push('\n');
            }
            out.push_str(r.text());
        }
        out
    }

    /// HELP-3: home's keys, the side keys and the menu numbers.
    const HOME_KEYS_TEXT: &str = "Knob \x18\x19|Tune or step channels\n\
         \x1b\x1a|Band, or zone\n\
         0-9|Type freq or channel\n\
         *|Mute slot; point\n\
         ABC|Next slot, A-B-C\n\
         Hold ABC|Edit the slot\n\
         V/M|VFO or channel\n\
         Hold V/M|Zones\n\
         MENU|Quick settings\n\
         Hold MENU|More settings\n\
         MENU 0|Menu by number\n\
         #|Help; pause watch\n\
         Hold #|Key lock\n\
         Hold *|Quick menu\n\
         Hold BACK|Home, from anywhere";
    const SIDE_KEYS_TEXT: &str = "|SIDE1 (PF1)\n\
         Tap|Monitor on or off\n\
         Hold|Monitor while held\n\
         + Knob \x18\x19|Squelch\n\
         + \x1b\x1a|Clarifier\n\
         |SIDE2 (PF2)\n\
         Tap|Scan start or stop\n\
         Hold|Frequency counter\n\
         + Knob \x18\x19|1 MHz or 10 channels\n\
         |PTT\n\
         PTT A|Transmit, active slot\n\
         PTT B|Transmit on slot B\n\
         PTT+SIDE2|Tone burst";
    /// HELP-5: the menu numbers most often wanted.
    const MENU_NOS_TEXT: &str = "0 4 1|SSTV capture\n\
         0 2 1|Channels\n\
         0 2 3|Zones\n\
         0 2 5|FM broadcast\n\
         0 3 1 6|Band scope\n\
         0 3 2|Frequency counter\n\
         0 3 3|HF mode\n\
         0 3 5|Tone search\n\
         0 5 1|APRS heard\n\
         0 5 2|Messages\n\
         0 7 2|Home layout\n\
         0 9 2 1|Bluetooth\n\
         0 9 7 1|Run setup again";
    /// HELP-4: the holds that aren't digit shortcuts.
    const HOLD_KEYS_TEXT: &str = "ABC|Edit the slot\n\
         V/M|Zones\n\
         MENU|More settings\n\
         BACK|Home, from anywhere\n\
         *|Quick menu\n\
         #|Key lock";

    #[test]
    fn every_help_row_text_is_unchanged() {
        assert_eq!(rows_text(HOME_KEYS), HOME_KEYS_TEXT);
        assert_eq!(rows_text(SIDE_KEYS), SIDE_KEYS_TEXT);
        assert_eq!(rows_text(MENU_NOS), MENU_NOS_TEXT);
        assert_eq!(rows_text(HOLD_KEYS), HOLD_KEYS_TEXT);
    }

    /// A row's own separator is `|` and the table's is NUL: no key or action holds the other, so a row reads
    /// back as its two columns whatever the order (the holds page's own heading has an empty key).
    #[test]
    fn every_row_holds_one_separator() {
        for table in [HOME_KEYS, SIDE_KEYS, MENU_NOS, HOLD_KEYS] {
            for r in rows_in(table) {
                assert_eq!(r.text().matches('|').count(), 1, "{:?}", r.text());
                let (key, action) = r.parts();
                assert!(!key.contains('|') && !action.contains('|'), "{:?}", r.text());
            }
        }
    }
}
