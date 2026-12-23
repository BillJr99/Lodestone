//! Lodestone UI: an analog VU meter face drawn in code (no stored artwork), inspired by SPARK's analog meters.
//! A cream face with thin black needle, ticks + S labels on a shallow arc, red over-S9 zone.
//! Original drawing for Lodestone (inspired in spirit by SPARK, no SPARK code or art).
//!
//! Every pixel of the face is written once, a row at a time, anti-aliased from each part's distance in
//! 1/16 px. Angles use [`crate::bootanim::sin_cos`].

use crate::assets::UI_12;
use crate::bootanim::sin_cos;
use crate::gfx::{blend, text4_ink, text4_width, text_row, RleAt};
use crate::panel::Panel;

#[inline(always)]
fn cover(d: i32) -> u8 {
    (((d + 8).clamp(0, 16) * 15 + 8) >> 4) as u8
}

/// How a VU meter looks: the face, border, arc, ticks, needle and over-S9 zone colours.
pub struct Look {
    pub face: u16,      // cream face fill
    pub border: u16,    // dark border
    pub arc: u16,       // arc line colour
    pub arc_over: u16,  // over-S9 arc colour (thicker)
    pub tick: u16,      // tick marks
    pub label: u16,     // S-unit labels
    pub needle: u16,    // needle colour
}

/// Meter face dimensions: 232 x 62 px.
pub const FACE_W: i32 = 232;
pub const FACE_H: i32 = 62;

/// Geometry: pivot 70 px below the face's last row, arc radius 110 px, span 100 degrees.
// FACE_H is the exclusive bottom, so 69 here is 70 px below the last row.
const PIVOT_BELOW: i32 = 69;
const ARC_R: i32 = 110;
const LABEL_R: i32 = 124;

/// Scale: 0-1000, same as rx_meter::position() (S0-S9 over 0-850, then 20 dB steps to 1000).
const S9: u16 = 850;

/// Each S unit adds 6 dB to -127 dBm. The receiver truncates the result after scaling 54 dB to 850.
const fn s_unit(unit: u16) -> u16 {
    unit * S9 / 9
}

/// Long ticks at odd S units and 20 dB steps above S9. Short ticks halfway between them.
const TICKS: [(u16, i32); 16] = [
    (0, 8), (s_unit(1), 8), (s_unit(2), 4), (s_unit(3), 8), (s_unit(4), 4),
    (s_unit(5), 8), (s_unit(6), 4), (s_unit(7), 8), (s_unit(8), 4), (S9, 8),
    (875, 3), (900, 6), (925, 3), (950, 6), (975, 3), (1000, 6),
];

/// S-unit labels: (value, text). Drawn just outside the arc, centred on the tick angle.
const LABELS: [(u16, &str); 8] = [
    (s_unit(1), "1"), (s_unit(3), "3"), (s_unit(5), "5"), (s_unit(7), "7"), (S9, "9"),
    (900, "+20"), (950, "+40"), (1000, "+60"),
];

/// Direction (sin, cos) Q14 for a 0-1000 scale value: 0 at -50 degrees from vertical, 1000 at +50.
#[inline]
fn dir(v: u16) -> (i32, i32) {
    sin_cos(((v.min(1000) as i32 - 500) * 1024) / 3600)
}

/// Draw a VU meter face at (x, y): 232x62 px, cream fill, 1 px border, shallow scale arc with ticks and
/// S labels, red thicker arc and labels over S9, and the needle for `value` (0-1000). `peak` is unused
/// in s1 (the peak marker lands in s2). Every pixel in the box is written once, row-major.
pub fn draw(lcd: &mut impl Panel, x: i32, y: i32, value: u16, _peak: Option<u16>, look: &Look) {
    let (x0, y0, x1, y1) = (x, y, x + FACE_W - 1, y + FACE_H - 1);
    lcd.window(x0, y0, x1, y1);
    lcd.mask_hint(x0, y0, x1, y1, look.needle);
    if lcd.text_only() {
        return;
    }

    let pivot_x = x + FACE_W / 2;
    let pivot_y = y + FACE_H + PIVOT_BELOW;
    let (ns, nc) = dir(value);
    let (s9s, s9c) = dir(S9);
    let (ls, lc) = dir(0);
    let (rs, rc) = dir(1000);

    // Precompute tick directions and label pens.
    let mut tick_dir = [(0i32, 0i32, 0i32, false); TICKS.len()];
    for (t, &(v, len)) in tick_dir.iter_mut().zip(TICKS.iter()) {
        let (s, c) = dir(v);
        *t = (s, c, len, v > S9);
    }
    // Labels: (pen x, baseline y, text, over-S9).
    let mut label_pen = [(0i32, 0i32, "", false); LABELS.len() + 1];
    for (l, &(v, s)) in label_pen.iter_mut().zip(LABELS.iter()) {
        let (s2, c2) = dir(v);
        let cx = pivot_x + (s2 * LABEL_R) / 16384;
        let cy = pivot_y - (c2 * LABEL_R) / 16384;
        let pen_x = match text4_ink(s.as_bytes(), &UI_12) {
            Some((a, b)) => cx - (a + b) / 2,
            None => cx - text4_width(s.as_bytes(), &UI_12) / 2,
        };
        *l = (pen_x, cy + UI_12.ascent as i32 / 2, s, v > S9);
    }
    // The middle unit letter.
    label_pen[LABELS.len()] = (pivot_x - text4_width(b"S", &UI_12) / 2, y + 54, "S", false);

    static IDENT: [u16; 16] = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15];
    let mut line = [0u16; FACE_W as usize];

    for row in 0..FACE_H {
        let yy = (pivot_y - (y + row)) * 16; // 1/16 px up from pivot
        for (i, px) in line.iter_mut().enumerate() {
            let col = x + i as i32;
            let xx = (col - pivot_x) * 16;
            let mut p = look.face;

            // Scale arc: normal 1 px, over S9 red and 2 px; only inside the span.
            let r16 = ((xx * xx + yy * yy) as u32).isqrt() as i32;
            let in_span = (xx * lc - yy * ls) >> 14 >= -128 && (-xx * rc + yy * rs) >> 14 >= -128;
            if in_span {
                let over = (xx * s9c - yy * s9s) >> 14 > 0;
                let half = if over { 16 } else { 8 };
                let a = cover(half - (r16 - ARC_R * 16).abs());
                if a > 0 {
                    p = blend(p, if over { look.arc_over } else { look.arc }, a);
                }
            }

            // Ticks: inside the arc from its radius inward.
            for &(ts, tc, len, over) in &tick_dir {
                let dot = (ts * xx + tc * yy) >> 14;
                if dot > (ARC_R - len) * 16 - 8 && dot < ARC_R * 16 + 8 {
                    let off = ((tc * xx - ts * yy) >> 14).abs();
                    let a = cover(12 - off);
                    if a > 0 {
                        p = blend(p, if over { look.arc_over } else { look.tick }, a);
                    }
                }
            }

            // Needle: from the pivot to the arc, tapering, clipped by the face box itself.
            let dot = (ns * xx + nc * yy) >> 14;
            if dot > 0 && dot <= ARC_R * 16 {
                let off = ((nc * xx - ns * yy) >> 14).abs();
                let taper = 20 - dot * 12 / (ARC_R * 16);
                let a = cover(taper - off);
                if a > 0 {
                    p = blend(p, look.needle, a);
                }
            }

            // 1 px border.
            if i == 0 || i == FACE_W as usize - 1 || row == 0 || row == FACE_H - 1 {
                p = look.border;
            }
            *px = p;
        }

        // Labels for this row, blended into the same row buffer (still one write per pixel).
        let abs_y = y + row;
        for &(pen_x, baseline, s, over) in &label_pen {
            if abs_y >= baseline - UI_12.ascent as i32 && abs_y < baseline - UI_12.ascent as i32 + UI_12.line_h as i32 {
                let mut cov = [0u16; FACE_W as usize];
                let mut at = RleAt::default();
                text_row(&mut cov, &IDENT, s.as_bytes(), &UI_12, pen_x, x0, baseline, abs_y, &mut at, None);
                let col = if over { look.arc_over } else { look.label };
                for (px, &c) in line.iter_mut().zip(cov.iter()) {
                    if c > 0 {
                        *px = blend(*px, col, c as u8);
                    }
                }
            }
        }

        lcd.push_buf(&line);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fb::FrameBuffer;

    const LOOK: Look = Look {
        face: 0xF79A,
        border: 0x4208,
        arc: 0x0000,
        arc_over: 0xD8A3,
        tick: 0x0000,
        label: 0x0000,
        needle: 0x0000,
    };

    #[test]
    fn ticks_and_labels_follow_receiver_levels() {
        // Receiver positions at 6 dB intervals from -127 dBm through -73 dBm.
        for (unit, value) in [0, 94, 188, 283, 377, 472, 566, 661, 755, 850].into_iter().enumerate() {
            let length = if unit == 0 || unit % 2 == 1 { 8 } else { 4 };
            assert!(TICKS.contains(&(value, length)), "missing S{unit} tick at {value}");
        }
        for mark in [(94, "1"), (283, "3"), (472, "5"), (661, "7"), (850, "9")] {
            assert!(LABELS.contains(&mark), "missing label {mark:?}");
        }
    }

    /// Face at (4, 18): pivot at (120, 149). Needle points along dir(value) at radius ~95-100 from pivot.
    #[test]
    fn needle_points_at_fixed_s_values() {
        // (value, point on the needle well inside the face)
        for (v, (nx, ny)) in [(94u16, (57, 75)), (100, (51, 66)), (472, (116, 52)), (500, (120, 40)), (850, (182, 60))] {
            let mut fb = FrameBuffer::new();
            fb.px.fill(0x1234);
            draw(&mut fb, 4, 18, v, None, &LOOK);
            assert_eq!(fb.at(nx, ny), LOOK.needle, "value {v}: needle at ({nx}, {ny})");
        }
        // S9+60: the needle tip is anti-aliased over the red arc, so pin the exact pixel.
        let mut fb = FrameBuffer::new();
        fb.px.fill(0x1234);
        draw(&mut fb, 4, 18, 1000, None, &LOOK);
        assert_eq!(fb.at(204, 78), 0x2820, "value 1000: needle tip at (204, 78)");
    }

    #[test]
    fn face_is_cream_and_bounded() {
        let mut fb = FrameBuffer::new();
        fb.px.fill(0x1234);
        draw(&mut fb, 4, 18, 500, None, &LOOK);
        assert_eq!(fb.at(10, 24), LOOK.face, "inside face is cream");
        assert_eq!(fb.at(30, 30), LOOK.face, "inside face is cream");
        // Just outside the box: untouched.
        assert_eq!(fb.at(3, 30), 0x1234);
        assert_eq!(fb.at(236, 30), 0x1234);
        assert_eq!(fb.at(120, 17), 0x1234);
        assert_eq!(fb.at(120, 80), 0x1234);
        // Every pixel inside the box written exactly once.
        for yy in 18..80 {
            for xx in 4..236 {
                assert_eq!(fb.writes[(yy * 240 + xx) as usize], 1, "({xx}, {yy}) written once");
            }
        }
    }

    /// Arc pixels: at S7 (661) the arc is black; at S9+40 (950) it is red. Points on radius 110 from pivot (120, 149).
    #[test]
    fn red_zone_only_over_s9() {
        let mut fb = FrameBuffer::new();
        draw(&mut fb, 4, 18, 500, None, &LOOK);
        assert_eq!(fb.at(150, 43), LOOK.arc, "S7 arc is black");
        assert_eq!(fb.at(156, 45), LOOK.arc, "arc between S7 and S8 is black");
        assert_eq!(fb.at(198, 71), LOOK.arc_over, "S9+40 arc is red");
        assert_eq!(fb.at(120, 40), LOOK.needle, "centre arc under needle at midscale");
    }
}
