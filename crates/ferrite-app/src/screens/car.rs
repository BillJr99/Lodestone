//! The Car radar (the APRS list's Car, C3d; lodestone-aprs-car-radar M1): receive-only, what a driver can
//! glance at. The nearest heard station big (callsign, range, bearing), and a small north-up plot of the
//! nearest few within a fixed radius. It reads the APRS heard list as it stands and the fix the radio has;
//! nothing is transmitted, beaconed, tuned or kept between visits beyond the radius on screen now.
//!
//! Stations with no position, or with coordinates off the globe, are passed over; a station exactly on the
//! outer ring stays plotted; one at the centre sits at the centre with no bearing. The radius steps with the
//! knob and ▲▼ (1, 2, 5, 10, 20, 50 km; 10 km at first) and starts again at 10 km on the next visit.

use super::lists::*;
use super::shared::*;
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::data::{Data, Pos, Sym};
use crate::keys::{KeyEvent, Press};
use crate::{App, Screen};
use ferrite_core::keys::Key;
use ferrite_ui::assets::*;
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ufmt::uwrite;

/// The radius steps, in metres: the outer ring's range.
pub const RADII: [u32; 6] = [1000, 2000, 5000, 10_000, 20_000, 50_000];
/// 10 km: enough of a district without crowding the plot.
const RADIUS_DEFAULT: u8 = 3;
/// Markers on the plot, the nearest first; more stations than this are left off.
const PLOT_MAX: usize = 8;

const CX: i32 = 120;
const CY: i32 = 217;
const PR: i32 = 70;

/// The view's state: which radius step shows. Anything else comes from the store as it is drawn.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Car {
    pub radius: u8,
}

crate::screens::shared::mix_fields!(Car { radius });

impl Default for Car {
    fn default() -> Self {
        Car { radius: RADIUS_DEFAULT }
    }
}

/// One station on the plot: its range, callsign (the stable key equal ranges sort by), bearing and age.
#[derive(Clone, Copy)]
struct Cand {
    dist: u32,
    call: Buf<10>,
    sym: Sym,
    deg: u16,
    age_s: u32,
}

impl Cand {
    /// Nearest first, ties by callsign: what stays when there are more than [`PLOT_MAX`] in range, and the same
    /// station on screen from one second to the next.
    fn before(&self, other: &Cand) -> bool {
        self.dist < other.dist || (self.dist == other.dist && self.call.as_bytes() < other.call.as_bytes())
    }
}

/// What one pass over the heard list found: how many stations have a usable position, the nearest of them
/// anywhere, and the nearest [`PLOT_MAX`] within the radius, nearest first.
struct Scan {
    positioned: u16,
    nearest: Option<Cand>,
    plots: [Cand; PLOT_MAX],
    n: usize,
}

/// A position the radio can plot: latitude and longitude within the globe (GPS-3.2).
fn on_globe(p: Pos) -> bool {
    (-900_000_000..=900_000_000).contains(&p.lat) && (-1_800_000_000..=1_800_000_000).contains(&p.lon)
}

fn radius_m(radius: u8) -> u32 {
    RADII[(radius as usize).min(RADII.len() - 1)]
}

fn radius_text(radius: u8, b: &mut Buf<12>) {
    let mut d = Buf::<12>::new();
    dist_text(radius_m(radius), &mut d);
    b.set(d.as_bytes());
}

fn scan(d: &dyn Data, here: Pos, radius: u32) -> Scan {
    let mut s = Scan { positioned: 0, nearest: None, plots: [Cand { dist: 0, call: Buf::new(), sym: Sym::Car, deg: 0, age_s: 0 }; PLOT_MAX], n: 0 };
    for i in 0..d.stations() {
        let Some(st) = d.station(i) else { continue };
        let Some(p) = st.pos.filter(|p| on_globe(*p)) else { continue };
        s.positioned += 1;
        let (dist, deg) = dist_bearing(here, p);
        let c = Cand { dist, call: st.call, sym: st.sym, deg, age_s: st.ago_s };
        if s.nearest.is_none_or(|b: Cand| c.before(&b)) {
            s.nearest = Some(c);
        }
        // The ring is part of the plot: a station exactly at the radius shows.
        if dist > radius {
            continue;
        }
        if s.n < PLOT_MAX {
            let mut at = s.n;
            while at > 0 && c.before(&s.plots[at - 1]) {
                s.plots[at] = s.plots[at - 1];
                at -= 1;
            }
            s.plots[at] = c;
            s.n += 1;
        } else if c.before(&s.plots[PLOT_MAX - 1]) {
            let mut at = PLOT_MAX - 1;
            while at > 0 && c.before(&s.plots[at - 1]) {
                s.plots[at] = s.plots[at - 1];
                at -= 1;
            }
            s.plots[at] = c;
        }
    }
    s
}

/// ▲▼ and the knob step the radius, and stop at either end.
fn step(app: &mut App, d: i32) {
    if let Screen::Car(c) = app.screen {
        let last = RADII.len() as i32 - 1;
        app.screen = Screen::Car(Car { radius: (c.radius as i32 + d).clamp(0, last) as u8 });
    }
}

impl View for Car {
    /// Hold MENU: the shared APRS list, as on the heard list. BACK from it returns here.
    fn options(self, app: &mut App) -> bool {
        app.open_screen(super::opts::Of::Heard.screen());
        true
    }

    fn name(self) -> crate::text::Txt {
        txt!("APRS car radar")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(crate::text::load(txt!("Radar")).as_bytes());
    }

    fn key(self, app: &mut App, e: KeyEvent, _store: &impl ChannelStore) {
        use Press::*;
        match (e.key, e.press) {
            (Key::Up | Key::Down, Short | Repeat) => step(app, if e.key == Key::Up { -1 } else { 1 }),
            (Key::Exit, Short) => app.back(),
            _ => {}
        }
    }

    fn knob(self, app: &mut App, d: i32, _store: &impl ChannelStore) {
        step(app, d);
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let data = cx.store.data();
        let fix = data.fix().filter(|f| on_globe(f.pos));
        // The radius and the origin change the whole page; the gate then covers everything else.
        app.page(lcd, (self.radius, fix));
        if !app.gate((self, data.version(), fix, app.now / 1000)) {
            return;
        }
        let mut r = Buf::<12>::new();
        radius_text(self.radius, &mut r);
        app.list_head(lcd, crate::text::load(txt!("Nearest")).as_bytes(), r.as_bytes());
        let Some(f) = fix else {
            {
                let (pack_a, pack_b) = crate::App::two_lines(txt!("No GPS fix here"), txt!("The radar needs a position of its own"));
                app.empty(lcd, pack_a.as_bytes(), pack_b.as_bytes());
            }
            return;
        };
        let radius = radius_m(self.radius);
        let s = scan(data, f.pos, radius);
        if s.positioned == 0 {
            {
                let (pack_a, pack_b) = crate::App::two_lines(txt!("No positioned stations"), txt!("Stations plot once one sends a position"));
                app.empty(lcd, pack_a.as_bytes(), pack_b.as_bytes());
            }
            return;
        }
        let Some(near) = s.nearest else { return };
        // The nearest block: the station that matters, whether or not it is in range.
        let age_key = near.age_s;
        if app.dirty(R_FREQ, Mix::new().h(&(near.call, near.sym, near.dist, near.deg, age_key)).get()) {
            ferrite_ui::canvas::banded(lcd, 0, 42, 240, 78, BG, |lcd| {
                lcd.text4(8, 44, near.call.as_bytes(), &UI_15B, TEXT, BG);
                let mut sub = Buf::<32>::new();
                let mut age = Buf::<12>::new();
                age_text(near.age_s, &mut age);
                sub.push(near.sym.name().as_bytes());
                sub.push(crate::text::load(txt!(" \u{b7} ")).as_bytes());
                sub.push(age.as_bytes());
                lcd.text4(8, 64, sub.as_bytes(), &UI_12, SUB, BG);
                // The range big: "1.8" in the digit font, the unit beside it.
                let mut d = Buf::<12>::new();
                dist_text(near.dist, &mut d);
                let cut = d.as_bytes().iter().position(|&c| c == b' ').unwrap_or(d.len());
                let (num, unit) = d.as_bytes().split_at(cut);
                let x = 8 + lcd.text4(8, 74, num, &DIG_28, TEXT, BG);
                lcd.text4(x + 4, 74, unit.trim_ascii_start(), &UI_12B, TEXT, BG);
                let mut b = Buf::<12>::new();
                if near.dist == 0 {
                    b.set(crate::text::load(txt!("Here")).as_bytes());
                } else {
                    let _ = uwrite!(b, "{} {}\u{b0}", compass_name(near.deg), near.deg);
                }
                lcd.text4(8, 100, b.as_bytes(), &UI_12B, TEXT, BG);
                lcd.fill(0, 119, 240, 1, LINE);
            });
        }
        // The plot: north up, the outer ring at the radius and two rings inside it.
        let plot = Mix::new().h(&(data.version(), self.radius, fix, s.n)).get();
        if app.dirty(R_FRAME, plot) {
            ferrite_ui::canvas::banded(lcd, 0, 122, 240, 174, BG, |lcd| {
                let mut cap = Buf::<16>::new();
                if s.n == 0 {
                    cap.set(crate::text::load(txt!("None in range")).as_bytes());
                } else {
                    let _ = uwrite!(cap, "{} in range", s.n);
                }
                let w = text4_width(cap.as_bytes(), &UI_12);
                lcd.text4(8, 125, crate::text::load(txt!("North up")).as_bytes(), &UI_12, DIM, BG);
                lcd.text4(232 - w, 125, cap.as_bytes(), &UI_12, DIM, BG);
                lcd.text4(CX - 3, 136, b"N", &UI_12, SUB, BG);
                ring(lcd, CX, CY, PR, 2, LINE);
                ring(lcd, CX, CY, PR * 2 / 3, 1, DIM);
                ring(lcd, CX, CY, PR / 3, 1, DIM);
                // What each inner ring is worth, on the north axis.
                let mut ring_m = Buf::<12>::new();
                dist_text(radius * 2 / 3, &mut ring_m);
                lcd.text4(CX + 4, CY - PR * 2 / 3 - 6, ring_m.as_bytes(), &UI_12, DIM, BG);
                dist_text(radius / 3, &mut ring_m);
                lcd.text4(CX + 4, CY - PR / 3 - 6, ring_m.as_bytes(), &UI_12, DIM, BG);
                lcd.fill_r(CX - 2, CY - 2, 5, 5, 2, TEXT);
                for (k, c) in s.plots[..s.n].iter().enumerate() {
                    let p = if c.dist == 0 {
                        (CX, CY)
                    } else {
                        let rp = (c.dist as i64 * PR as i64 / radius as i64) as i32;
                        let (si, co) = (sin10(c.deg as i32 * 10) as i64, cos10(c.deg as i32 * 10) as i64);
                        (CX + (si * rp as i64 / 4096) as i32, CY - (co * rp as i64 / 4096) as i32)
                    };
                    // The nearest in range larger and blue; the rest small, in the text colour.
                    if k == 0 {
                        lcd.fill_r(p.0 - 3, p.1 - 3, 7, 7, 2, BLUE);
                    } else {
                        lcd.fill_r(p.0 - 2, p.1 - 2, 5, 5, 1, TEXT);
                    }
                }
            });
        }
    }

    fn hints(self, _: &App) -> HintList {
        crate::hints!(UD "Range", "Hold MENU" "APRS", "BACK" "Back").list()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::data::Station;
    use std::vec::Vec;

    const HERE: Pos = Pos { lat: 400_000_000, lon: -750_000_000 };

    struct D(Vec<Station>);
    impl Data for D {
        fn stations(&self) -> u16 {
            self.0.len() as u16
        }
        fn station(&self, i: u16) -> Option<Station> {
            self.0.get(i as usize).copied()
        }
    }

    /// A station `north_m` metres north of [`HERE`] (about 90 units of 1e-7 degree per metre).
    fn st(call: &[u8], north_m: i32, positioned: bool) -> Station {
        let pos = positioned.then(|| Pos { lat: HERE.lat + north_m * 9009 / 100, lon: HERE.lon });
        Station { call: Buf::from(call), sym: Sym::Car, pos, ago_s: 5, via: Buf::new(), course: None, alt_m: None, times: 1, device: None, comment: Buf::new(), msg: Buf::new(), msg_min: None, msg_to: Default::default(), fx25: None }
    }

    #[test]
    fn radii_are_ascending_and_start_at_ten_km() {
        assert!(RADII.windows(2).all(|w| w[0] < w[1]));
        assert_eq!(radius_m(Car::default().radius), 10_000);
        assert_eq!(radius_m(200), 50_000, "an out-of-range step clamps to the largest");
    }

    #[test]
    fn stations_without_a_position_or_off_the_globe_are_passed_over() {
        let mut off = st(b"OFF", 100, true);
        off.pos = Some(Pos { lat: 910_000_000, lon: 0 });
        let d = D(std::vec![st(b"NOPOS", 10, false), off, st(b"OK", 3000, true)]);
        let s = scan(&d, HERE, 10_000);
        assert_eq!(s.positioned, 1);
        assert_eq!(s.n, 1);
        assert_eq!(s.nearest.unwrap().call.as_bytes(), b"OK");
    }

    #[test]
    fn nearest_is_reported_even_out_of_range_and_the_plot_stays_empty() {
        let d = D(std::vec![st(b"FAR", 30_000, true), st(b"FARTHER", 40_000, true)]);
        let s = scan(&d, HERE, 10_000);
        assert_eq!(s.n, 0);
        let n = s.nearest.unwrap();
        assert_eq!(n.call.as_bytes(), b"FAR");
        assert!(n.dist > 29_000 && n.dist < 31_000, "{}", n.dist);
        assert_eq!(n.deg, 0, "due north");
    }

    #[test]
    fn plot_is_nearest_first_capped_and_ties_sort_by_callsign() {
        let mut v = Vec::new();
        for k in 0..12 {
            v.push(st(&[b'A' + (11 - k) as u8], 1000 + 100 * (k / 2), true));
        }
        let s = scan(&D(v), HERE, 10_000);
        assert_eq!(s.n, PLOT_MAX);
        for w in s.plots[..s.n].windows(2) {
            assert!(!w[1].before(&w[0]), "ordered");
        }
        assert!(s.plots[0].dist == s.plots[1].dist && s.plots[0].call.as_bytes() < s.plots[1].call.as_bytes());
    }

    #[test]
    fn a_station_exactly_on_the_ring_is_plotted_and_just_past_it_is_not() {
        let at = st(b"EDGE", 1000, true);
        let (d, _) = dist_bearing(HERE, at.pos.unwrap());
        assert_eq!(scan(&D(std::vec![at]), HERE, d).n, 1);
        assert_eq!(scan(&D(std::vec![at]), HERE, d - 1).n, 0);
    }

    #[test]
    fn a_station_at_the_centre_has_zero_range() {
        let s = scan(&D(std::vec![st(b"HERE", 0, true)]), HERE, 1000);
        assert_eq!((s.n, s.nearest.unwrap().dist), (1, 0));
    }
}
