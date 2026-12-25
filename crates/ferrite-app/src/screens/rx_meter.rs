//! Original Lodestone receive instrument. All readings come from the published receiver snapshot.

use super::shared::{Mix, R_HEAD, R_SUB};
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::App;
use ferrite_core::keys::Key;
use ferrite_ui::assets::{UI_12, UI_12B, UI_15B};
use ferrite_ui::dial::{self, Look};
use ferrite_ui::gfx::{Align, Gfx, AMBER, BG, DIM, GREEN, LINE, RED, SUB, SURFACE, TEXT};
use ferrite_ui::panel::Panel;
use ferrite_ui::theme::{self, OLDTIMER};
use ferrite_ui::{text::Buf, widgets as w};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct ReceiveMeter;

// Match the existing bar meter: S0 to S9 occupies 17 of its 20 segments, then 20 dB per segment.
const TICKS: [u16; 7] = [0, 283, 567, 850, 900, 950, 1000];

/// No held peak: the small meters elsewhere keep their needle only.
pub(crate) const NO_PEAK: i16 = i16::MIN;

/// How long the marker holds its value after the level last reached it, and how fast it then falls.
pub(crate) const HOLD_MS: u32 = 3_000;
pub(crate) const DECAY_DB_PER_S: i16 = 12;

/// One meter's held peak: `(peak dbm, when it was last reached)`. `now` is the app clock (ms, wrapping). The marker
/// holds for [`HOLD_MS`], then decays by [`DECAY_DB_PER_S`] until it meets the live level; a new high restarts it,
/// and with `enabled` off it simply is the live level.
pub(crate) fn hold_peak(peak: i16, at: u32, now: u32, dbm: i16, enabled: bool) -> (i16, u32) {
    if !enabled || peak == i16::MIN || dbm >= peak {
        return (dbm, now);
    }
    let held = now.wrapping_sub(at);
    if held <= HOLD_MS {
        return (peak, at);
    }
    let drop = ((held - HOLD_MS) as i32 * DECAY_DB_PER_S as i32 / 1000) as i16;
    let decayed = peak.saturating_sub(drop);
    if decayed <= dbm {
        (dbm, now)
    } else {
        (decayed, at)
    }
}

fn position(rssi: i16) -> u16 {
    let dbm = rssi.clamp(-127, -13) as i32;
    if dbm <= -73 {
        ((dbm + 127) * 850 / 54) as u16
    } else {
        (850 + (dbm + 73) * 150 / 60) as u16
    }
}

/// The peak marker's pixel on the arc, or None when it would sit on the needle.
fn marker(centre: (i32, i32), size: (i32, i32), rssi: i16, peak: i16) -> Option<(i32, i32)> {
    if peak <= rssi {
        return None;
    }
    let (s, c) = ferrite_ui::bootanim::sin_cos(arc_angle(position(peak)));
    let (cx, cy) = centre;
    let (r, h) = size;
    Some((cx + ((c * r) >> 14), cy - ((s * h) >> 14)))
}

/// The dial's angle for a 0-1000 value (the same convention as [`ferrite_ui::dial`]).
fn arc_angle(v: u16) -> i32 {
    512 - (v.min(1000) as i32 * 512 + 500) / 1000
}

pub(crate) fn gauge(lcd: &mut impl Panel, centre: (i32, i32), size: (i32, i32), rssi: i16, peak: i16, rx: bool, bg: u16) {
    let old = theme::get() == OLDTIMER;
    let look = Look {
        bg: theme::map_bg(bg),
        track: theme::map(LINE),
        fill: theme::map(if rx { GREEN } else { DIM }),
        tick: theme::map(if old { TEXT } else { SUB }),
        needle: theme::map(if old { RED } else if rx { GREEN } else { AMBER }),
    };
    dial::draw_arc(lcd, centre, size, position(rssi), &TICKS, &look);
    if let Some((x, y)) = marker(centre, size, rssi, peak) {
        // A small amber dot on the arc: bigger than one pixel so it reads at 4x6 text scale, no frame-wide redraw.
        lcd.fill(x - 1, y - 1, 3, 3, theme::map(AMBER));
    }
}

impl View for ReceiveMeter {
    fn name(self) -> crate::text::Txt { txt!("Receive meter") }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        if (e.key, e.press) == (Key::Exit, Press::Short) {
            app.back();
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let slot = app.active;
        let reading = cx.live.slots[slot as usize];
        let available = cx.live.chips != 0 && reading.freq != 0 && !cx.live.rx_asleep && !reading.relay &&
            super::home::card_kind(app, slot) == 0;
        let dbm = if available { reading.rssi } else { -127 };
        let rx = available && reading.squelch_open;
        let (peak, at) = hold_peak(app.meter_peak, app.meter_peak_at, app.now, dbm, app.set.peak_hold);
        (app.meter_peak, app.meter_peak_at) = (peak, at);
        let mut name = Buf::<24>::new();
        name.set(crate::text::load(txt!("Slot ")).as_bytes());
        name.push(&[b'A' + slot]);
        name.push(crate::text::load(txt!("  S-meter")).as_bytes());
        if app.dirty(R_HEAD, Mix::new().h(&slot).get() | 1) {
            lcd.fill_r(6, 32, 228, 224, 3, SURFACE);
            lcd.text4_aligned(120, 59, Align::Center, name.as_bytes(), &UI_12B, TEXT, SURFACE);
            for (x, label) in [(31, "S0"), (50, "S3"), (95, "S6"), (174, "S9"), (203, "+60")] {
                lcd.text4_aligned(x, 84, Align::Center, label.as_bytes(), &UI_12, SUB, SURFACE);
            }
        }
        if app.dirty(R_SUB, Mix::new().h(&dbm).h(&peak).h(&rx).h(&available).get() | 1) {
            gauge(lcd, (120, 199), (106, 104), dbm, peak, rx, SURFACE);
            let dbm = w::dbm_text(dbm);
            w::field(lcd, 12, 216, 208, 246, 238, if available { dbm.as_bytes() } else { b"No reading" },
                &w::st(if available { &UI_15B } else { &UI_12B }, if rx { GREEN } else { TEXT }, SURFACE, Align::Center));
            let signal = w::s_text(reading.rssi);
            w::field(lcd, 12, 216, 264, 286, 281, if available { signal.as_bytes() } else { b"" },
                &w::st(&UI_12B, SUB, BG, Align::Center));
        }
    }

    fn hints(self, _: &App) -> HintList {
        crate::hints!("BACK" "Return").list()
    }
}

#[cfg(test)]
mod tests {
    use super::position;

    #[test]
    fn peak_holds_three_seconds_then_decays_to_the_level() {
        use super::{hold_peak, HOLD_MS};
        // A new high sets the marker and restarts the hold.
        assert_eq!(hold_peak(-60, 0, 1_000, -40, true), (-40, 1_000));
        // Below the peak inside the hold: kept, and the hold does not restart.
        assert_eq!(hold_peak(-40, 1_000, 1_000 + HOLD_MS, -70, true), (-40, 1_000));
        // Past the hold: decays 12 dB a second from the peak, not from the last level.
        assert_eq!(hold_peak(-40, 1_000, 1_000 + HOLD_MS + 1_000, -70, true), (-52, 1_000));
        // Meets the live level: the marker drops onto the needle and the hold restarts from now.
        let (p, at) = hold_peak(-40, 1_000, 1_000 + HOLD_MS + 3_000, -70, true);
        assert_eq!(p, -70);
        assert_eq!(at, 1_000 + HOLD_MS + 3_000);
        // Off, or no reading before the first: the marker is the live level.
        assert_eq!(hold_peak(-40, 1_000, 1_100, -70, false), (-70, 1_100));
        assert_eq!(hold_peak(i16::MIN, 0, 5, -70, true), (-70, 5));
    }

    #[test]
    fn needle_follows_the_existing_receive_scale() {
        assert_eq!(position(-140), 0);
        assert_eq!(position(-109), 283);
        assert_eq!(position(-91), 566);
        assert_eq!(position(-73), 850);
        assert_eq!(position(-53), 900);
        assert_eq!(position(0), 1000);
    }
}
