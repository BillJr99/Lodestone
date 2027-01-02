//! What a page acts on, kept by what it is and not by its row (Ferrite 5c7ec72b, adapted for Lodestone).
//!
//! The browser's actions and channel editor, the preset editor and its pages, the zone editor and its pages,
//! and the GPS Go to page act on a list item. The list can move under them: Console or Pocket writes a channel,
//! a range preset or a zone, a fix re-sorts Nearby, a scan ends, a waypoint is marked on top. [`follow`] keeps
//! the row on the item picked (each tick, before a key and before drawing); an item that has gone closes what
//! acts on it with a toast. A plain list isn't followed: what is lit is what OK takes.
//!
//! The item's identity is never its row: channels by number plus a content snapshot, zones by id plus name,
//! range presets and waypoints by a hash of what they hold (nearest row wins for two equal ones). A destructive
//! action checks the identity again at the moment of its OK key ([`channel_state`], [`preset_state`], [`zone_state`]).

use super::aprs::Aprs;
use super::browse::{self, Browse};
use super::confirm::{Ask, Confirm};
use super::contacts::{Book, Contacts};
use super::entry::{Entry, EntryFor, FreqSet};
use super::gps::{Gps, Page as GpsPage};
use super::lists::Cursor;
use super::scanlists::{Page as ScanPage, ScanLists};
use super::shared::*;
use super::text::{Text, TextFor};
use super::zones::Zones;
use super::Screen;
use crate::chan::{Channel, ChannelStore};
use crate::data::{Contact, Data, Message, Station};
use crate::App;

/// The item acted on: its list, the row there, the key that finds it, the content snapshot OK is checked against
/// and the store version then.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Held {
    list: u8,
    n: u8,
    sel: u16,
    id: u32,
    check: u32,
    ver: u32,
}
impl Held {
    pub(crate) const NONE: Held = Held { list: 0, n: 0, sel: 0, id: 0, check: 0, ver: 0 };
}

const WAYPOINTS: u8 = 3;
const PRESETS: u8 = 4;
const ZONES: u8 = 5;
const CONTACTS: u8 = 2;
/// Compose's address book (APRS-38): rows made from contacts, recent, heard and the services.
const BOOK: u8 = 10;
/// The station page: the picked station in the heard list.
const STATION: u8 = 11;
/// A message the messages page (or its options) acts on.
const MESSAGES: u8 = 12;
/// A range preset or zone just asked for, not written yet (the radio's store writes later): opened when it is there.
const NEW_PRESET: u8 = 6;
const NEW_ZONE: u8 = 7;
/// A hold that was refused: the item is no longer in the list. The state checks tell this from one that never held.
const ENDED: u8 = 1;
/// A hold searching a list a chunk a tick: the item moved further than [`FAR`].
const SEARCH: u8 = 8;
/// Rows searched a tick while [`SEARCH`]: 64 record reads, about 4.6 ms on the radio, so a full list of 4,000
/// channels never freezes a frame.
const SCAN: u16 = 64;
/// The channel browser's lists: this plus the view.
const BROWSE: u8 = 16;

/// How far from its old row an item is looked for before the whole list is searched.
const FAR: u16 = 128;

/// Where the item is now.
enum Now {
    Same,
    At(u16),
    Gone,
}

/// What a destructive action finds at the moment of its OK key.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum State {
    Ok,
    /// The item is there but its content is not what the page showed.
    Changed,
    /// The item is no longer there.
    Gone,
}

impl Held {
    fn is_browse(self) -> bool {
        self.list >= BROWSE
    }

    /// The chunked search for an item that moved over [`FAR`]: a chunk a tick, so a full list never freezes a
    /// frame. The page stays and OK is refused ([`State::Changed`]) until the item is found or the list is done.
    /// `sel` is the row the search began from and `check` the next row to read; the snapshot is remade at the
    /// found row, so [`Held`] stays the same size.
    fn scan(&mut self, list: u8, n: u16, ver: u32, key: &dyn Fn(u16) -> Option<u32>, check: &dyn Fn(u16) -> Option<u32>) -> Now {
        if ver != self.ver {
            (self.check, self.ver) = (0, ver);
        }
        let start = self.check as u16;
        let end = start.saturating_add(SCAN).min(n);
        for i in start..end {
            if key(i) == Some(self.id) {
                let c = check(i).unwrap_or(self.id);
                *self = Held { list, n: n.min(255) as u8, sel: i, id: self.id, check: c, ver };
                return Now::At(i);
            }
        }
        if end >= n {
            *self = Held { list: ENDED, n: list, sel: 0, id: 0, check: 0, ver };
            return Now::Gone;
        }
        self.check = end as u32;
        Now::Same
    }

    /// A content-hash list (presets, waypoints): the item is what it holds; nearest row within FAR, then the
    /// whole list a chunk a tick.
    fn step_hash(&mut self, list: u8, sel: u16, n: u16, ver: u32, id: &dyn Fn(u16) -> Option<u32>) -> Now {
        if self.list == SEARCH {
            // the user opened another list or turned the knob: hold the new item afresh
            if list != self.n || sel != self.sel {
                let here = if sel < n { id(sel) } else { None };
                return match here {
                    Some(k) => {
                        *self = Held { list, n: n.min(255) as u8, sel, id: k, check: k, ver };
                        Now::Same
                    }
                    None => {
                        *self = Held { list: ENDED, n: list, sel: 0, id: 0, check: 0, ver };
                        Now::Gone
                    }
                };
            }
            let target = self.id;
            return self.scan(list, n, ver, id, &|_| Some(target));
        }
        let same = self.list == list && self.sel == sel;
        if same && self.ver == ver {
            return Now::Same;
        }
        let here = if sel < n { id(sel) } else { None };
        // A range preset changed in its place: as many as before, so none moved. A foreign change keeps the
        // snapshot OK checks against; only our own write ([`preset_written`]) moves it.
        let inplace = list == PRESETS && self.list == list && self.sel == sel && self.n as u16 == n && here.is_some();
        if !same || here == Some(self.id) || inplace {
            match here {
                Some(id) => {
                    let check = if inplace { self.check } else { id };
                    *self = Held { list, n: n.min(255) as u8, sel, id, check, ver };
                }
                None => *self = Held::NONE,
            }
            return Now::Same;
        }
        let find = |k: u16| [sel.checked_sub(k), sel.checked_add(k)].into_iter().flatten().find(|&i| i < n && id(i) == Some(self.id));
        match (0..=sel.max(n).min(FAR)).find_map(find) {
            Some(i) => {
                (self.sel, self.n, self.ver) = (i, n.min(255) as u8, ver);
                Now::At(i)
            }
            None => {
                *self = Held { list: SEARCH, n: list, sel, id: self.id, check: 0, ver };
                Now::Same
            }
        }
    }

    /// A stable-key list (channels by number, zones by id): the key finds the row, `check` is the content
    /// snapshot kept for the OK check and not updated by another writer's change. A move over FAR searches the
    /// whole list a chunk a tick.
    fn step_key(&mut self, list: u8, sel: u16, n: u16, ver: u32, key: &dyn Fn(u16) -> Option<u32>, check: &dyn Fn(u16) -> Option<u32>) -> Now {
        if self.list == SEARCH {
            // the user opened another list or turned the knob: hold the new item afresh
            if list != self.n || sel != self.sel {
                let here = if sel < n { key(sel) } else { None };
                return match (here, if sel < n { check(sel) } else { None }) {
                    (Some(k), Some(c)) => {
                        *self = Held { list, n: 0, sel, id: k, check: c, ver };
                        Now::Same
                    }
                    _ => {
                        *self = Held { list: ENDED, n: list, sel: 0, id: 0, check: 0, ver };
                        Now::Gone
                    }
                };
            }
            return self.scan(list, n, ver, key, check);
        }
        let same = self.list == list && self.sel == sel;
        if same && self.ver == ver {
            return Now::Same;
        }
        let here = if sel < n { key(sel) } else { None };
        if self.list != list {
            return match (here, if sel < n { check(sel) } else { None }) {
                (Some(k), Some(c)) => {
                    *self = Held { list, n: 0, sel, id: k, check: c, ver };
                    Now::Same
                }
                _ => {
                    *self = Held { list: ENDED, n: list, sel: 0, id: 0, check: 0, ver };
                    Now::Gone
                }
            };
        }
        if here == Some(self.id) {
            (self.sel, self.ver) = (sel, ver);
            return Now::Same;
        }
        let find = |k: u16| [sel.checked_sub(k), sel.checked_add(k)].into_iter().flatten().find(|&i| i < n && key(i) == Some(self.id));
        match (0..=sel.max(n).min(FAR)).find_map(find) {
            Some(i) => {
                (self.sel, self.ver) = (i, ver);
                Now::At(i)
            }
            None => {
                *self = Held { list: SEARCH, n: list, sel, id: self.id, check: 0, ver };
                Now::Same
            }
        }
    }
}

/// A channel's content snapshot: its number and every field an action shows or writes.
pub(crate) fn channel_id(c: &Channel) -> u32 {
    Mix::new().h(&c.num).h(&c.zone).h(&c.rx).b(&c.name).h(&c.cfg).h(&c.flags).h(&c.tones).get()
}

fn waypoint_id(d: &dyn Data, i: u16) -> Option<u32> {
    d.waypoint(i).map(|w| Mix::new().b(w.name.as_bytes()).h(&w.pos).get())
}

fn preset_id(p: &crate::data::RangePreset) -> u32 {
    Mix::new().b(p.name.as_bytes()).h(&p.start).h(&p.end).h(&p.step).h(&p.mode).h(&p.resume).get()
}

fn zone_id(store: &impl ChannelStore, z: u16) -> Option<u32> {
    store.zone_name(z).map(|n| Mix::new().h(&z).b(n.as_bytes()).get())
}

/// A callsign as an item key (contacts, heard stations, the address book): the call alone.
pub(crate) fn call_id(c: &[u8]) -> u32 {
    Mix::new().b(c).get()
}

fn contact_check(c: &Contact) -> u32 {
    Mix::new().b(c.call.as_bytes()).h(&c.name).get()
}

fn station_check(s: &Station) -> u32 {
    Mix::new().b(s.call.as_bytes()).h(&s.sym).h(&s.pos).get()
}

/// A message as an item key: who it is with, what it says and its addressee, so two equal ones are nearest-first.
pub(crate) fn message_id(m: &Message) -> u32 {
    Mix::new().b(m.peer.as_bytes()).b(m.text.as_bytes()).h(&m.inbound).b(m.to.as_bytes()).get()
}

/// The page that acts on a list's item: the list, its screen's place on the back stack (None: the screen up), and
/// whether the screen up is only there for the item (a question about it, its options, its name being typed, or
/// the channel editor opened from the browser's actions).
fn acting(app: &App) -> Option<(Screen, Option<usize>, bool)> {
    let under = app.back.iter().rposition(|b| b.is_some());
    let list = |i: Option<usize>| i.and_then(|i| app.back[i]);
    let over = match app.screen {
        Screen::Confirm(Confirm { ask: Ask::DeleteChannel(_), .. })
        | Screen::Text(Text { to: TextFor::Channel(_), .. }) => matches!(list(under), Some(Screen::Browse(_))),
        Screen::Confirm(Confirm { ask: Ask::DeletePreset(_), .. })
        | Screen::Text(Text { to: TextFor::Preset(_), .. })
        | Screen::Entry(Entry { to: EntryFor::Setting(FreqSet::RangeStart(_) | FreqSet::RangeEnd(_)), .. }) => matches!(list(under), Some(Screen::ScanLists(_))),
        Screen::Confirm(Confirm { ask: Ask::DeleteZone(_), .. })
        | Screen::Text(Text { to: TextFor::Zone(_), .. }) => matches!(list(under), Some(Screen::Zones(_))),
        _ => false,
    };
    if over {
        return Some((list(under)?, under, true));
    }
    // The channel editor opened from the browser's actions: the actions wait on the back stack.
    if matches!(app.screen, Screen::ChEdit(_)) {
        let i = app.back.iter().rposition(|b| matches!(b, Some(Screen::Browse(b)) if b.acting()))?;
        return Some((app.back[i]?, Some(i), true));
    }
    let acts = |s: &Screen| match s {
        Screen::Gps(g) => g.page == GpsPage::Go,
        Screen::ScanLists(s) => matches!(s.page, ScanPage::Edit(_)),
        Screen::Browse(b) => b.acting(),
        Screen::Zones(z) => z.edit().is_some(),
        _ => false,
    };
    if acts(&app.screen) {
        return Some((app.screen, None, false));
    }
    let i = app.back.iter().rposition(|b| b.as_ref().is_some_and(acts))?;
    Some((app.back[i]?, Some(i), false))
}

/// See the module's text. Called each tick, before each key and knob step, and before drawing. True: the item
/// has gone and what was up for it has closed, so the key coming isn't for what shows now.
#[inline(never)]
pub(crate) fn follow(app: &mut App, store: &impl ChannelStore) -> bool {
    if matches!(app.held.list, NEW_PRESET | NEW_ZONE) {
        made(app, store);
        return false;
    }
    let Some((list, at, over)) = acting(app) else {
        // Compose's address book follows by its own held row (book_row); keep it while compose is up.
        // A hold that just ended stays ended: a surviving non-over screen (the editor's name) must refuse a
        // second OK. The contacts/station/message holds wait for their options' OK key; keeping them changes
        // nothing on screen.
        let keep = match app.held.list {
            BOOK => matches!(app.screen, Screen::Compose(_)),
            // Compose's book searches a chunk a tick too: keep the search while compose is up.
            SEARCH => matches!(app.screen, Screen::Compose(_)),
            ENDED => true,
            CONTACTS => matches!(app.screen, Screen::Contacts(_) | Screen::Options(_)),
            STATION => matches!(app.screen, Screen::Aprs(a) if a.station) || matches!(app.screen, Screen::Options(_)),
            MESSAGES => matches!(app.screen, Screen::Msgs(_)) || matches!(app.screen, Screen::Options(_)),
            _ => false,
        };
        if !keep {
            app.held = Held::NONE;
        }
        return false;
    };
    let d = store.data();
    let ver = d.version();
    let mut h = app.held;
    let now = match list {
        Screen::Gps(g) => h.step_hash(WAYPOINTS, g.cur.sel, d.waypoints(), ver, &|i| waypoint_id(d, i)),
        Screen::ScanLists(s) => {
            let n = if h.list == PRESETS && h.ver == ver { h.n as u16 } else { d.presets() as u16 };
            h.step_hash(PRESETS, s.cur.sel, n, ver, &|i| d.preset(i as u8).map(|p| preset_id(&p)))
        }
        Screen::Zones(z) => h.step_key(ZONES, z.cur.sel, store.zones(), ver, &|i| (store.zone_name(i).is_some()).then_some(i as u32), &|i| zone_id(store, i)),
        Screen::Browse(b) => {
            let near = Mix::new().n(store.chan_version());
            // Nearby's rows move with the fix too ([`super::zones::near_key`]), which `chan_version` does not count.
            let cver = match (b.view == browse::V_NEARBY, d.fix()) {
                (true, Some(f)) => near.h(&super::zones::near_key(f.pos, store, app.set.show_hidden)).get(),
                _ => near.get(),
            };
            if matches!(app.screen, Screen::ChEdit(_)) {
                // the editor acts on the active slot's channel: follow its number and content
                let a = app.active as usize;
                match app.slots[a].ch.filter(|_| app.slots[a].on_channel()) {
                    Some(c) => {
                        // keep the version from before the editor: when it closes, a changed store sends the
                        // hold looking for the channel at its new row
                        h = Held { list: BROWSE + b.view, n: 0, sel: b.cur.sel, id: c.num as u32, check: channel_id(&c), ver: h.ver };
                        Now::Same
                    }
                    None => {
                        h = Held::NONE;
                        Now::Gone
                    }
                }
            } else if h.list == BROWSE + b.view && h.sel == b.cur.sel && h.ver == cver {
                Now::Same
            } else {
                browse::held(b, app, store, |sel, n, key, check| h.step_key(BROWSE + b.view, sel, n, cver, key, check))
            }
        }
        _ => Now::Same,
    };
    app.held = h;
    let (what, list): (&[u8], _) = match (now, list) {
        (Now::Same, _) => return false,
        (Now::At(i), s) => {
            put(app, at, moved(s, i));
            // the questions, editors and entries that carry the row
            match &mut app.screen {
                Screen::Confirm(Confirm { ask: Ask::DeletePreset(p), .. })
                | Screen::Text(Text { to: TextFor::Preset(p), .. })
                | Screen::Entry(Entry { to: EntryFor::Setting(FreqSet::RangeStart(p) | FreqSet::RangeEnd(p)), .. }) => *p = i as u8,
                Screen::Confirm(Confirm { ask: Ask::DeleteZone(z), .. }) | Screen::Text(Text { to: TextFor::Zone(z), .. }) => *z = i,
                _ => {}
            }
            return false;
        }
        (Now::Gone, Screen::Gps(g)) => (b"Waypoint", Screen::Gps(Gps { page: GpsPage::Waypoints, cur: within(g.cur, d.waypoints()) })),
        (Now::Gone, Screen::ScanLists(s)) => (b"Range", Screen::ScanLists(ScanLists { page: ScanPage::Presets, cur: within(s.cur, d.presets() as u16) })),
        (Now::Gone, Screen::Zones(z)) => (b"Zone", Screen::Zones(Zones { mode: 0, cur: zone_cur(z.cur, store) })),
        (Now::Gone, Screen::Browse(b)) => (b"Channel", Screen::Browse(browse::after_delete(b, store, app))),
        _ => return false,
    };
    put(app, at, list);
    if over {
        app.back();
    }
    if over || at.is_none() {
        closed(app, what, b"left the list");
        return true;
    }
    false
}

/// A page closed on its own: a key still held was for that page, not for what shows now. Every held key but a
/// PTT is dropped (its release, long press and repeats go nowhere); a PTT still unkeys at its release.
fn closed(app: &mut App, what: &[u8], why: &[u8]) {
    app.keys.kill_keys();
    app.show_toast(what, why, false);
}

fn put(app: &mut App, at: Option<usize>, s: Screen) {
    match at {
        Some(i) => app.back[i] = Some(s),
        None => app.screen = s,
    }
}

fn within(c: Cursor, n: u16) -> Cursor {
    let sel = c.sel.min(n.saturating_sub(1));
    Cursor { sel, top: c.top.min(sel) }
}

fn zone_cur(c: Cursor, store: &impl ChannelStore) -> Cursor {
    if store.zone_name(c.sel).is_some() {
        return c;
    }
    let sel = (0..store.zones()).filter(|&i| store.zone_name(i).is_some()).min_by_key(|&i| i.abs_diff(c.sel)).unwrap_or(0);
    Cursor { sel, top: c.top.min(sel) }
}

/// The list's screen with its item at `i`.
fn moved(mut s: Screen, i: u16) -> Screen {
    match &mut s {
        Screen::Gps(Gps { cur, .. }) | Screen::ScanLists(ScanLists { cur, .. }) => *cur = cur.follow_to(i),
        // the browser keeps the Move target (a zone) and Renumber target (a number) in cur.top
        Screen::Browse(Browse { cur, mode, .. }) => {
            if matches!(mode, browse::Mode::Move | browse::Mode::Renumber) {
                cur.sel = i;
            } else {
                *cur = cur.follow_to(i);
            }
        }
        Screen::Zones(Zones { cur, .. }) => cur.sel = i,
        _ => {}
    }
    s
}

/// A range preset (or a zone) was asked for with `n` there before it: opened when it is written.
pub(crate) fn wait_new(app: &mut App, zone: bool, n: u16, store: &impl ChannelStore) {
    // the count is kept in `sel` (a u16): a zone list can pass 255.
    app.held = Held { list: if zone { NEW_ZONE } else { NEW_PRESET }, n: 0, sel: n, id: 0, check: 0, ver: store.data().version().wrapping_sub(1) };
    made(app, store);
}

fn made(app: &mut App, store: &impl ChannelStore) {
    let (d, h) = (store.data(), app.held);
    let ver = d.version();
    match app.screen {
        Screen::ScanLists(s) if h.list == NEW_PRESET && s.page == ScanPage::Presets => {
            app.held.ver = ver;
            if h.ver == ver || d.presets() as u16 <= h.sel {
                return;
            }
            // it takes the first place free, not the last
            let n = d.presets() as u16;
            let i = (0..n).rev().find(|&i| d.preset(i as u8).is_some_and(|p| p.is_new())).unwrap_or(n.saturating_sub(1));
            let cur = Cursor { sel: i, top: s.cur.top }.shown(n, super::lists::ROWS2, &|_| true);
            app.screen = Screen::ScanLists(ScanLists { page: ScanPage::Edit(0), cur });
        }
        Screen::Zones(z) if h.list == NEW_ZONE && z.mode == 0 => {
            if store.zones() <= h.sel {
                return;
            }
            app.screen = Screen::Zones(Zones::on(h.sel, z, app, store));
        }
        _ => {}
    }
    app.held = Held::NONE;
}

// ---- identity checks at the moment of the OK key ----

/// The channel `num`: whether the store still has it with the content the page showed.
pub(crate) fn channel_state(app: &App, store: &impl ChannelStore, num: u16) -> State {
    if app.held.list == SEARCH {
        return State::Changed; // still looking: refuse until the item is found
    }
    if !app.held.is_browse() {
        return if app.held.list == ENDED && app.held.n >= BROWSE { State::Gone } else { State::Ok }; // not a held page
    }
    if app.held.id != num as u32 {
        return State::Gone;
    }
    match store.get(num) {
        None => State::Gone,
        Some(c) if channel_id(&c) == app.held.check => State::Ok,
        Some(_) => State::Changed,
    }
}

/// The range preset at `i`: still there with the content the page showed.
pub(crate) fn preset_state(app: &App, d: &dyn Data, i: u8) -> State {
    if app.held.list == SEARCH {
        return State::Changed;
    }
    if app.held.list != PRESETS {
        return if app.held.list == ENDED && app.held.n == PRESETS { State::Gone } else { State::Ok }; // not a held page
    }
    match d.preset(i) {
        None => State::Gone,
        Some(p) => {
            let id = preset_id(&p);
            if id == app.held.check {
                State::Ok
            } else {
                State::Changed
            }
        }
    }
}

/// The zone `z`: still there with the name the page showed.
pub(crate) fn zone_state(app: &App, store: &impl ChannelStore, z: u16) -> State {
    if app.held.list == SEARCH {
        return State::Changed;
    }
    if app.held.list != ZONES {
        return if app.held.list == ENDED && app.held.n == ZONES { State::Gone } else { State::Ok }; // not a held page
    }
    if app.held.id != z as u32 {
        return State::Gone;
    }
    match zone_id(store, z) {
        None => State::Gone,
        Some(id) if id == app.held.check => State::Ok,
        Some(_) => State::Changed,
    }
}

pub(crate) fn body(s: State) -> &'static [u8] {
    if s == State::Changed { b"changed" } else { b"left the list" }
}

/// A channel action refused at its OK key: toast and close the browser's page, nothing written.
pub(crate) fn refuse(app: &mut App, store: &impl ChannelStore, what: &[u8], s: State) {
    app.show_toast(what, body(s), false);
    if !matches!(app.screen, Screen::Browse(_)) {
        app.back();
    }
    if let Screen::Browse(b) = app.screen {
        app.screen = Screen::Browse(browse::after_delete(b, store, app));
    }
}

/// A range-preset action refused at its OK key: toast and close to the presets list.
pub(crate) fn refuse_range(app: &mut App, store: &impl ChannelStore, s: State) {
    app.show_toast(b"Range", body(s), false);
    if !matches!(app.screen, Screen::ScanLists(_)) {
        app.back();
    }
    let n = store.data().presets() as u16;
    let cur = match app.screen {
        Screen::ScanLists(sl) => within(sl.cur, n),
        _ => Cursor::default(),
    };
    app.screen = Screen::ScanLists(ScanLists { page: ScanPage::Presets, cur });
}

/// A zone action refused at its OK key: toast and close the zone editor or its page.
pub(crate) fn refuse_zone(app: &mut App, store: &impl ChannelStore, s: State) {
    app.show_toast(b"Zone", body(s), false);
    if !matches!(app.screen, Screen::Zones(_)) {
        app.back();
    }
    if let Screen::Zones(z) = app.screen {
        app.screen = Screen::Zones(Zones { mode: 0, cur: zone_cur(z.cur, store) });
    }
}

/// APRS-40: the contact `call` the options or the name being typed acts on: still saved with the name it showed.
pub(crate) fn contact_state(app: &App, store: &impl ChannelStore, call: &[u8]) -> State {
    if app.held.list != CONTACTS {
        return State::Ok;
    }
    match store.data().contact_of(call) {
        None => State::Gone,
        Some(c) => if contact_check(&c) == app.held.check { State::Ok } else { State::Changed },
    }
}

/// The contact the held page acts on (by its callsign key), wherever it is now. None: gone.
pub(crate) fn held_contact(app: &App, store: &impl ChannelStore) -> Option<Contact> {
    if app.held.list != CONTACTS {
        return None;
    }
    let d = store.data();
    (0..d.contacts()).find_map(|i| {
        let c = d.contact(i)?;
        (call_id(c.call.as_bytes()) == app.held.id).then_some(c)
    })
}

/// Remember contact `i` as what the open options act on.
pub(crate) fn hold_contact(app: &mut App, store: &impl ChannelStore, i: u16) {
    let d = store.data();
    if let Some(c) = d.contact(i) {
        app.held = Held { list: CONTACTS, n: 0, sel: i, id: call_id(c.call.as_bytes()), check: contact_check(&c), ver: d.version() };
    }
}

/// A contact action refused at its OK key: toast and close the contacts' options.
pub(crate) fn refuse_contact(app: &mut App, store: &impl ChannelStore, s: State) {
    app.show_toast(b"Contact", body(s), false);
    if !matches!(app.screen, Screen::Contacts(_)) {
        app.back();
    }
    if let Screen::Contacts(c) = app.screen {
        app.screen = Screen::Contacts(Contacts { cur: within(c.cur, store.data().contacts()) });
    }
}

/// APRS-41: the station `call` the station page's options act on: still in the heard list with what it showed.
pub(crate) fn station_state(app: &App, d: &dyn Data, call: &[u8]) -> State {
    if app.held.list != STATION {
        return State::Ok;
    }
    for i in 0..d.stations() {
        if let Some(s) = d.station_ram(i) {
            if s.call.as_bytes() == call {
                return if station_check(&s) == app.held.check { State::Ok } else { State::Changed };
            }
        }
    }
    State::Gone
}

/// The heard station the held page acts on (by its callsign key). None: gone.
pub(crate) fn held_station(app: &App, d: &dyn Data) -> Option<Station> {
    if app.held.list != STATION {
        return None;
    }
    (0..d.stations()).find_map(|i| {
        let s = d.station_ram(i)?;
        (call_id(s.call.as_bytes()) == app.held.id).then_some(s)
    })
}

/// Remember heard station `i` as what the station page's options act on.
pub(crate) fn hold_station(app: &mut App, d: &dyn Data, i: u16) {
    if let Some(s) = d.station_ram(i) {
        app.held = Held { list: STATION, n: 0, sel: i, id: call_id(s.call.as_bytes()), check: station_check(&s), ver: d.version() };
    }
}

/// The stored message [`message_id`] picks, wherever the messages list has moved it. None: gone. Two equal
/// messages share one id, so the nearest row to the held one wins (as the preset and waypoint paths do).
pub(crate) fn message_row(app: &App, d: &dyn Data, thread_idx: Option<u16>) -> Option<u16> {
    if app.held.list != MESSAGES {
        return None;
    }
    let sel = app.held.sel;
    let n = super::msgs::rows_count(d, thread_idx);
    let find = |k: u16| {
        [sel.checked_sub(k), sel.checked_add(k)].into_iter().flatten().find(|&r| {
            r < n && super::msgs::msg_at(d, thread_idx, r).is_some_and(|i| d.message(i).is_some_and(|m| message_id(&m) == app.held.id))
        })
    };
    (0..=sel.max(n)).find_map(find).and_then(|r| super::msgs::msg_at(d, thread_idx, r))
}

/// The message a page over the messages acts on: the held one wherever it moved, or the row's when none is held.
pub(crate) fn message_choice(app: &App, d: &dyn Data, thread_idx: Option<u16>, fallback: Option<u16>) -> Option<u16> {
    if app.held.list == MESSAGES {
        message_row(app, d, thread_idx)
    } else {
        fallback
    }
}

/// Remember the message under the cursor as what the messages' options act on.
pub(crate) fn hold_message(app: &mut App, d: &dyn Data, thread_idx: Option<u16>, sel: u16) {
    if let Some(id) = super::msgs::selected_message_id(d, thread_idx, sel) {
        app.held = Held { list: MESSAGES, n: 0, sel, id, check: id, ver: d.version() };
    }
}

/// Compose's address book (APRS-38): the row of the station picked at `sel`, wherever a packet or a contact has moved
/// it. By the counts and the newest station, which are in RAM: the book is some hundred reads to make. None: the
/// picked station is gone (or still being searched), so no row may stand in for it.
pub(crate) fn book_row(app: &mut App, d: &dyn Data, sel: u16) -> Option<u16> {
    if app.held.list == ENDED && app.held.n == BOOK {
        return None;
    }
    let first = d.station_ram(0).map_or(0, |s| call_id(s.call.as_bytes()));
    let ver = Mix::new().h(&d.contacts()).h(&d.messages()).h(&d.stations()).h(&first).get();
    if (app.held.list, app.held.sel, app.held.ver) == (BOOK, sel, ver) {
        return Some(sel);
    }
    let b = Book::new(d);
    match app.held.step_hash(BOOK, sel, b.len(), ver, &|i| b.row(d, i).map(|r| call_id(r.1.as_bytes()))) {
        Now::At(i) => Some(i),
        _ if app.held.list == BOOK => Some(app.held.sel),
        _ => None,
    }
}

/// Compose's address book: the picked station is gone; toast and clear the hold, no recipient written.
pub(crate) fn refuse_book(app: &mut App) {
    app.show_toast(b"Station", body(State::Gone), false);
    app.held = Held::NONE;
}

/// A message action refused at its OK key: the held message is gone; toast and clear the hold.
pub(crate) fn refuse_message(app: &mut App) {
    app.show_toast(b"Message", body(State::Gone), false);
    app.held = Held::NONE;
}

/// A station action refused at its OK key: toast and leave the station page for the heard list, keeping its row.
pub(crate) fn refuse_station(app: &mut App, store: &impl ChannelStore, s: State) {
    app.show_toast(b"Station", body(s), false);
    if let Screen::Aprs(a) = app.screen {
        app.screen = Screen::Aprs(Aprs { cur: within(a.cur, store.data().stations()), station: false });
    }
    app.held = Held::NONE;
}

/// One of our own channel writes: the content snapshot follows it.
pub(crate) fn channel_written(app: &mut App, c: &Channel) {
    if app.held.is_browse() && app.held.id == c.num as u32 {
        app.held.check = channel_id(c);
    }
}

/// One of our own range-preset writes: the content snapshot follows it.
pub(crate) fn preset_written(app: &mut App, i: u8, p: &crate::data::RangePreset) {
    if app.held.list == PRESETS && app.held.sel == i as u16 {
        app.held.check = preset_id(p);
    }
}

/// One of our own zone renames: the content snapshot follows it.
pub(crate) fn zone_written(app: &mut App, z: u16, name: &[u8]) {
    if app.held.list == ZONES && app.held.id == z as u32 {
        app.held.check = Mix::new().h(&z).b(name).get();
    }
}

/// One of our own contact saves (a new one or a renamed one): the content snapshot follows it.
pub(crate) fn contact_written(app: &mut App, c: &Contact) {
    if app.held.list == CONTACTS && app.held.id == call_id(c.call.as_bytes()) {
        app.held.check = contact_check(c);
    }
}

#[cfg(test)]
mod far {
    use super::*;

    /// A move over FAR searches the whole list instead of saying Gone (a Rename draft is kept).
    #[test]
    fn a_shift_over_far_is_found() {
        let mut h = Held { list: BROWSE, n: 200, sel: 150, id: 10, check: 0, ver: 1 };
        let key = |i: u16| (i < 220).then_some(i as u32);
        assert!(matches!(h.step_key(BROWSE, 150, 220, 2, &key, &key), Now::Same), "the near miss starts a scan");
        assert!(matches!(h.step_key(BROWSE, 150, 220, 2, &key, &key), Now::At(10)));
    }

    /// The whole list is searched a chunk a tick: a full radio's 4,000 rows never freeze a frame.
    #[test]
    fn the_whole_list_is_searched_a_chunk_a_tick() {
        let mut h = Held { list: BROWSE, n: 0, sel: 3990, id: 5, check: 0, ver: 1 };
        let calls = core::cell::Cell::new(0u16);
        let key = |i: u16| {
            calls.set(calls.get() + 1);
            (i < 4000).then_some(i as u32)
        };
        assert!(matches!(h.step_key(BROWSE, 3990, 4000, 2, &key, &key), Now::Same));
        let near = calls.get();
        assert!(near <= 257, "the near search only: {near} reads");
        assert!(matches!(h.step_key(BROWSE, 3990, 4000, 2, &key, &key), Now::At(5)));
        assert!(calls.get() - near <= 64, "{} reads in the tick", calls.get() - near);
    }

    /// A cursor move during the search holds the new item, not the old one.
    #[test]
    fn a_cursor_move_during_the_search_holds_the_new_item() {
        let mut h = Held { list: SEARCH, n: BROWSE, sel: 150, id: 10, check: 0, ver: 1 };
        let key = |i: u16| (i < 220).then_some(i as u32);
        assert!(matches!(h.step_key(BROWSE, 200, 220, 1, &key, &key), Now::Same));
        assert_eq!(h.id, 200, "the new cursor's item is held");
        assert_eq!(h.sel, 200);
    }

    /// Opening another list during the search holds an item there, not the old list's.
    #[test]
    fn a_list_change_during_the_search_holds_the_new_list() {
        let mut h = Held { list: SEARCH, n: BROWSE, sel: 150, id: 10, check: 0, ver: 1 };
        let key = |i: u16| (i < 220).then_some(i as u32);
        assert!(matches!(h.step_key(PRESETS, 150, 220, 1, &key, &key), Now::Same));
        assert_eq!(h.list, PRESETS, "the new list is held");
        assert_eq!(h.id, 150);
    }
}
