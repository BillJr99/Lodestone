//! 4-bit fonts and masks (`tools/mkassets.py` generates them into `assets.rs`).
//!
//! A font holds only the characters it is generated with (English: printable ASCII plus the few symbols the UI
//! draws), stored as pairs of first code point and count. A missing character draws as '?'.

pub struct Glyph4 {
    /// Offset of the glyph's pixels in `bits` (two pixels per byte).
    pub off: u16,
    pub w: u8,
    pub h: u8,
    pub x: i8,
    pub y: i8,
    pub adv: u8,
}

pub struct Font4 {
    pub line_h: u8,
    pub ascent: u8,
    /// Each glyph's pixels run-length encoded as a [`Mask4`]'s (the big fonts), not two pixels per byte.
    pub rle: bool,
    /// Sorted runs of consecutive code points, each stored as a start and a count.
    pub codes: &'static [u16],
    pub glyphs: &'static [Glyph4],
    pub bits: &'static [u8],
}

impl Font4 {
    /// The glyph for a code point, if the font has it.
    pub fn glyph(&self, c: u32) -> Option<&Glyph4> {
        self.glyphs.get(self.index(c)?)
    }

    /// Where a code point's glyph is in `glyphs`, if the font has it.
    pub fn index(&self, c: u32) -> Option<usize> {
        let mut i = 0;
        for &[first, n] in self.codes.as_chunks::<2>().0 {
            let k = c.wrapping_sub(first as u32);
            if k < n as u32 {
                return Some(i + k as usize);
            }
            i += n as usize;
        }
        None
    }

    pub fn has(&self, c: char) -> bool {
        self.glyph(c as u32).is_some()
    }
}

/// A 4-bit mask: rows top to bottom, either two pixels per byte or run-length encoded (`rle`, the format
/// `tools/mkassets.py` documents: per row, runs of 0, runs of 15 and literal pixels).
pub struct Mask4 {
    pub w: u8,
    pub h: u8,
    pub rle: bool,
    pub bits: &'static [u8],
}

/// A mask's rows, one at a time, top to bottom: no frame buffer, nothing on the heap. Damaged data reads as
/// empty pixels rather than panicking.
pub struct MaskRows<'a> {
    m: &'a Mask4,
    /// Byte position (RLE) or pixel index (plain).
    pos: usize,
}

impl<'a> MaskRows<'a> {
    pub fn new(m: &'a Mask4) -> Self {
        MaskRows { m, pos: 0 }
    }

    /// The next row's pixels (0-15) into out[..w].
    pub fn next_row(&mut self, out: &mut [u8]) {
        let w = (self.m.w as usize).min(out.len());
        let bits = self.m.bits;
        let nib = |k: usize| bits.get(k >> 1).map_or(0, |&b| if k & 1 == 0 { b >> 4 } else { b & 15 });
        if !self.m.rle {
            for (i, px) in out[..w].iter_mut().enumerate() {
                *px = nib(self.pos + i);
            }
            self.pos += self.m.w as usize;
            return;
        }
        rle_row(bits, &mut self.pos, w, out);
    }
}

/// One run-length encoded row (the format [`Mask4`] names) from `bits` at byte `pos` into out[..w], `pos` moved
/// to the next row. Damaged data reads as empty pixels.
pub fn rle_row(bits: &[u8], pos: &mut usize, w: usize, out: &mut [u8]) {
    let nib = |k: usize| bits.get(k >> 1).map_or(0, |&b| if k & 1 == 0 { b >> 4 } else { b & 15 });
    let mut x = 0;
    while x < w {
        let Some(&t) = bits.get(*pos) else {
            out[x..w].fill(0);
            return;
        };
        *pos += 1;
        match t >> 6 {
            0 | 1 => {
                let n = ((t & 63) as usize + 1).min(w - x);
                out[x..x + n].fill(if t & 0x40 != 0 { 15 } else { 0 });
                x += n;
            }
            _ => {
                let n = (t & 127) as usize + 1;
                for i in 0..n.min(w - x) {
                    out[x + i] = nib(*pos * 2 + i);
                }
                *pos += n.div_ceil(2);
                x += n.min(w - x);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use crate::assets::*;

    #[test]
    fn matching_fonts_share_one_code_table() {
        assert_eq!(core::mem::size_of::<super::Glyph4>(), 8);
        assert!(core::ptr::eq(UI_12.codes, UI_12B.codes));
        for f in [&DIG_17, &DIG_26, &DIG_28] {
            assert!(core::ptr::eq(f.codes, DIG_46.codes));
        }
    }

    /// Every font's runs cover its glyphs one for one, in order: each run's characters find their own glyphs, the
    /// character after a run (when not the next run's) none, and the runs' counts add up to the glyphs.
    #[test]
    fn code_runs_index_every_glyph() {
        for f in [&UI_12, &UI_12B, &UI_15B, &NAME_22, &NAME_26, &DIG_17, &DIG_26, &DIG_28, &DIG_46] {
            assert_eq!(f.codes.len() % 2, 0);
            let mut i = 0;
            let runs: std::vec::Vec<_> = f.codes.as_chunks::<2>().0.iter().map(|&[a, n]| (a as u32, n as u32)).collect();
            for (k, &(first, n)) in runs.iter().enumerate() {
                assert!(n > 0 && runs.get(k + 1).is_none_or(|&(next, _)| next > first + n), "runs sorted, apart");
                for c in first..first + n {
                    assert_eq!(f.index(c), Some(i));
                    assert!(core::ptr::eq(f.glyph(c).unwrap(), &f.glyphs[i]));
                    i += 1;
                }
                assert_eq!(f.index(first + n), None);
            }
            assert_eq!(i, f.glyphs.len());
            assert_eq!(f.index(0x1F), None);
        }
        assert_eq!((UI_12.index(' ' as u32), UI_12.index('~' as u32), UI_12.index('\u{2605}' as u32)), (Some(0), Some(94), Some(98)));
        assert!(UI_15B.has('\u{b1}') && !UI_15B.has('\u{2605}') && DIG_46.has('-') && !DIG_46.has(','));
    }
}
