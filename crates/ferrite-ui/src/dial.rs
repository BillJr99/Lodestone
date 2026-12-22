//! Lodestone M1: an analog-style arc gauge drawn in code (no stored artwork), a half circle with a track, the part
//! up to the value filled, named step ticks, and a needle on a pivot. The transmit screen shows the power level
//! this way. Original design for Lodestone (inspired in spirit by SPARK's analog meters, no SPARK code or art).
//!
//! Every pixel of the dial's box is written once, a row at a time, anti-aliased from each part's distance in
//! 1/16 px. Angles use [`crate::bootanim::sin_cos`].
use crate::bootanim::sin_cos;
use crate::gfx::blend;
use crate::panel::Panel;

/// How a dial looks: the ground, the track, the filled arc, the ticks and the needle's colours.
#[derive(Clone, Copy)]
pub struct Look {
    pub bg: u16,
    pub track: u16,
    pub fill: u16,
    pub tick: u16,
    pub needle: u16,
}

/// The arc's width and the ticks' reach inside it, px.
const ARC_W: i32 = 5;
const TICK_IN: i32 = 9;

/// A value 0-1000 along the half circle as an angle (1/1024 turns, counter-clockwise from the right): 0 at the
/// left (512), 1000 at the right (0).
fn angle(v: u16) -> i32 {
    512 - (v.min(1000) as i32 * 512 + 500) / 1000
}

#[inline(always)]
fn cover(d: i32) -> u8 {
    (((d + 8).clamp(0, 16) * 15 + 8) >> 4) as u8
}

/// Draws a dial centred on (cx, cy) (the pivot, on the box's bottom row), radius `r`: the box is
/// cx - r - 1 .. cx + r + 1 by cy - r - 1 .. cy + 1. `value` 0-1000 places the needle and fills the arc to it;
/// `steps` (0-1000) are the named steps' ticks.
pub fn draw(lcd: &mut impl Panel, cx: i32, cy: i32, r: i32, value: u16, steps: &[u16], l: &Look) {
    draw_arc(lcd, (cx, cy), (r, r), value, steps, l);
}

/// Draw a flattened dial in a shallow receive meter area, with the same scale as the full dial.
pub fn draw_arc(lcd: &mut impl Panel, (cx, cy): (i32, i32), (r, height): (i32, i32), value: u16, steps: &[u16], l: &Look) {
    let (x0, x1, y0, y1) = (cx - r - 1, cx + r + 1, cy - height - 1, cy + 1);
    lcd.window(x0, y0, x1, y1);
    lcd.mask_hint(x0, y0, x1, y1, l.needle);
    if lcd.text_only() {
        return;
    }
    let (s, c) = sin_cos(angle(value));
    let mut tk = [(0i32, 0i32); 8];
    for (t, &v) in tk.iter_mut().zip(steps) {
        *t = sin_cos(angle(v));
    }
    let nt = steps.len().min(tk.len());
    let mut line = [0u16; 240];
    let w = (x1 - x0 + 1) as usize;
    for y in y0..=y1 {
        // Off-screen band redraws only need pixels in the band, except a direct streaming
        // window expects each row in order. Keep this loop row-major in either case.
        let yy = (cy - y) * 16 * r / height; // up in the dial's coordinates, 1/16 px
        for (i, px) in line[..w].iter_mut().enumerate() {
            let xx = (x0 + i as i32 - cx) * 16;
            let mut p = l.bg;
            let r16 = ((xx * xx + yy * yy) as u32).isqrt() as i32;
            if yy >= -8 {
                // the track and the fill: the band r - ARC_W .. r
                let band = cover((ARC_W * 8) - (r16 - (r * 16 - ARC_W * 8)).abs());
                if band > 0 {
                    // filled where the pixel is counter-clockwise of the value (toward the left)
                    let cross = (c * yy - s * xx) >> 14; // 1/16 px from the value's line
                    let col = blend(l.track, l.fill, cover(cross));
                    p = blend(p, col, band);
                }
                // the step ticks: on their lines, inside the arc
                for &(ts, tc) in &tk[..nt] {
                    let dot = (tc * xx + ts * yy) >> 14;
                    let off = ((tc * yy - ts * xx) >> 14).abs();
                    if dot > (r - TICK_IN) * 16 - 8 && dot < (r - ARC_W) * 16 + 8 {
                        let a = cover(12 - off);
                        if a > 0 {
                            p = blend(p, l.tick, a);
                        }
                    }
                }
                // the needle: from the pivot to just inside the arc
                let dot = (c * xx + s * yy) >> 14;
                let off = ((c * yy - s * xx) >> 14).abs();
                if dot > -16 && dot < (r - 2) * 16 {
                    let taper = 20 - dot * 12 / (r * 16); // 1.25 px at the pivot to 0.5 px at the tip
                    let a = cover(taper - off);
                    if a > 0 {
                        p = blend(p, l.needle, a);
                    }
                }
            }
            // the pivot
            let a = cover(3 * 16 - r16);
            if a > 0 {
                p = blend(p, l.needle, a);
            }
            *px = p;
        }
        lcd.push_buf(&line[..w]);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fb::FrameBuffer;

    const L: Look = Look { bg: 0x0000, track: 0x4208, fill: 0x07E0, tick: 0xFFFF, needle: 0xF800 };

    /// The needle points where the value says: left at 0, straight up at 500, right at 1000; the arc is filled up
    /// to it and not past it; the dial stays in its box.
    #[test]
    fn the_needle_follows_the_value() {
        for (v, (nx, ny)) in [(0u16, (100, 120)), (500, (120, 100)), (1000, (140, 120))] {
            let mut fb = FrameBuffer::new();
            fb.px.fill(0x1234);
            draw(&mut fb, 120, 120, 30, v, &[], &L);
            assert_eq!(fb.at(nx, ny), L.needle, "value {v}: needle at ({nx}, {ny})");
            assert_eq!(fb.at(120 - 32, 100), 0x1234, "left of the box untouched");
            assert_eq!(fb.at(120, 122), 0x1234, "below the box untouched");
        }
        let mut fb = FrameBuffer::new();
        draw(&mut fb, 120, 120, 30, 500, &[], &L);
        assert_eq!(fb.at(120 - 27, 119), L.fill, "filled on the left");
        assert_eq!(fb.at(120 + 27, 119), L.track, "track on the right");
    }

    #[test]
    fn flattened_dial_keeps_its_needle_and_stays_in_the_meter_band() {
        let mut fb = FrameBuffer::new();
        fb.px.fill(0x1234);
        draw_arc(&mut fb, (120, 120), (106, 17), 500, &[], &L);
        assert_eq!(fb.at(120, 113), L.needle);
        assert_eq!(fb.at(12, 120), 0x1234);
        assert_eq!(fb.at(120, 101), 0x1234);
        assert_eq!(fb.at(120, 122), 0x1234);
    }

    /// A step's tick shows inside the arc where its value lies.
    #[test]
    fn steps_have_ticks() {
        let mut fb = FrameBuffer::new();
        draw(&mut fb, 120, 120, 30, 0, &[500], &L);
        assert_eq!(fb.at(120, 120 - 23), L.tick);
    }
}
