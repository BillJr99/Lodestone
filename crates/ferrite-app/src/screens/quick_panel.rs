//! The Home key's tabbed quick panel. Favourites store stable destination IDs, never menu indices.

use super::nav::Dest;
use super::shared::{Mix, R_TOP};
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::{App, Screen, MENU_TIMEOUT_MS};
use ferrite_core::keys::Key;
use ferrite_ui::assets::{UI_12, UI_12B};
use ferrite_ui::gfx::{Align, Gfx, BG, BLUE, LINE, SUB, TEXT};
use ferrite_ui::panel::Panel;
use ferrite_ui::widgets::Row;

struct Item {
    id: u8,
    label: &'static str,
    dest: Dest,
}

const RADIO: &[Item] = &[
    Item { id: 2, label: "Quick settings", dest: Dest::Quick },
    Item { id: 3, label: "Channels", dest: Dest::Browse },
    Item { id: 4, label: "Zones", dest: Dest::Zones },
];
const RECEIVE: &[Item] = &[
    Item { id: 1, label: "Receive meter", dest: Dest::ReceiveMeter },
    Item { id: 5, label: "Squelch", dest: Dest::Value(crate::slot::Item::Squelch) },
    Item { id: 6, label: "Band scope", dest: Dest::BandScope },
];
const APRS: &[Item] = &[
    Item { id: 7, label: "Heard stations", dest: Dest::AprsHeard },
    Item { id: 8, label: "Messages", dest: Dest::AprsMessages },
    Item { id: 9, label: "Traffic", dest: Dest::AprsTraffic },
];
const TOOLS: &[Item] = &[Item { id: 10, label: "GPS position", dest: Dest::GpsPosition }];
const SYSTEM: &[Item] = &[Item { id: 12, label: "Advanced menu", dest: Dest::Advanced }];
const TABS: [(&str, &[Item]); 6] = [
    ("Favourites", &[]), ("Radio", RADIO), ("Receive", RECEIVE), ("APRS", APRS), ("Tools", TOOLS), ("System", SYSTEM),
];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct QuickPanel {
    pub tab: u8,
    pub row: u8,
}

impl QuickPanel {
    fn items(self) -> &'static [Item] {
        TABS[self.tab as usize].1
    }

    fn item(self, app: &App, row: usize) -> Option<&'static Item> {
        if self.tab == 0 {
            let id = app.set.favourites[row];
            TABS.iter().flat_map(|(_, items)| items.iter()).find(|item| item.id == id)
        } else {
            self.items().get(row)
        }
    }

    fn len(self) -> u8 {
        if self.tab == 0 { 9 } else { self.items().len() as u8 }
    }

    fn select(self, app: &mut App, row: usize) {
        if let Some(item) = self.item(app, row) {
            app.open(item.dest);
        } else {
            app.show_toast(crate::text::load(txt!("Empty favourite")).as_bytes(), crate::text::load(txt!("Hold a digit")).as_bytes(),  false);
        }
    }
}

impl View for QuickPanel {
    fn name(self) -> crate::text::Txt { txt!("Quick panel") }

    fn timeout(self) -> Option<u32> { Some(MENU_TIMEOUT_MS) }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        use Press::{Long, Repeat, Short};
        match (e.key, e.press) {
            (Key::Star | Key::Hash, Short) => {
                let dir = if e.key == Key::Star { 5 } else { 1 };
                app.screen = Screen::QuickPanel(Self { tab: (self.tab + dir) % 6, row: 0 });
            }
            (Key::Up | Key::Down, Short | Repeat) => {
                let n = self.len();
                let dir = if e.key == Key::Up { n - 1 } else { 1 };
                app.screen = Screen::QuickPanel(Self { row: (self.row + dir) % n, ..self });
            }
            (Key::Exit, Short) => app.back(),
            (Key::Menu, Short) => self.select(app, self.row as usize),
            (Key::Digit(d @ 1..=9), Short) if self.tab == 0 => self.select(app, (d - 1) as usize),
            (Key::Digit(d @ 1..=9), Long) => {
                let index = (d - 1) as usize;
                if self.tab == 0 {
                    app.set.favourites[index] = 0;
                    app.show_toast(crate::text::load(txt!("Favourite cleared")).as_bytes(),  b"",  false);
                } else if let Some(item) = self.item(app, self.row as usize) {
                    app.set.favourites[index] = item.id;
                    app.show_toast(crate::text::load(txt!("Favourite saved")).as_bytes(),  item.label.as_bytes(),  false);
                }
            }
            _ => {}
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, _: &Cx<impl ChannelStore>) {
        let tab = self.tab as usize;
        if app.dirty(R_TOP, Mix::new().h(&tab).get()) {
            for (i, &(label, _)) in TABS.iter().enumerate() {
                let x = (i % 3) as i32 * 80;
                let y = 22 + (i / 3) as i32 * 21;
                let current = i == tab;
                lcd.fill(x, y, 80, 20, BG);
                lcd.text4_aligned(x + 40, y + 14, Align::Center, label.as_bytes(), if current { &UI_12B } else { &UI_12 }, if current { TEXT } else { SUB }, BG);
                lcd.fill(x + 3, y + 19, 74, 1, if current { BLUE } else { LINE });
            }
        }
        for i in 0..9 {
            let item = self.item(app, i);
            let name = item.map_or(if self.tab == 0 { "Empty" } else { "" }, |item| item.label);
            let row = Row {
                num: (self.tab == 0).then_some(i as u8 + 1),
                name: name.as_bytes(),
                value: b"",
                dot: false,
                selected: i == self.row as usize,
                grey: item.is_none(),
            };
            app.menu_row(lcd, i, 66 + i as i32 * 23, 23, &row);
        }
    }

    fn hints(self, _: &App) -> HintList {
        HintList::new(&[("* / #", "Tabs"), ("OK", "Open"), ("Hold 1-9", if self.tab == 0 { "Clear" } else { "Save" })])
    }
}
