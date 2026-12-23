//! UPD-31 (ferrite#463) for Lodestone master 0d6c2a0e: the channel-name fonts' pixels from their SPI part.
//! With the part they draw exactly as built in, band by band as home draws them; without it (missing, another
//! build's) names draw in UI_15B, never blank. Also pins the run-based code lookup and the name field's geometry.
//! One test: the parts reader is the process's.

use ferrite_core::part;
use ferrite_ui::assets::{NAME_22, NAME_26, UI_15B};
use ferrite_ui::canvas::banded;
use ferrite_ui::fb::FrameBuffer;
use ferrite_ui::font4::Font4;
use ferrite_ui::gfx::{text4_ink, text4_width, Align, Gfx, BG, TEXT};
use ferrite_ui::widgets;
use std::sync::atomic::{AtomicU32, Ordering::Relaxed};
use std::sync::Mutex;

/// The chip: each part's file at its address.
static CHIP: Mutex<Vec<(u32, Vec<u8>)>> = Mutex::new(Vec::new());
static READS: AtomicU32 = AtomicU32::new(0);
static BYTES: AtomicU32 = AtomicU32::new(0);

fn read(addr: u32, buf: &mut [u8]) -> bool {
    READS.fetch_add(1, Relaxed);
    BYTES.fetch_add(buf.len() as u32, Relaxed);
    buf.fill(0xFF);
    for (at, f) in CHIP.lock().unwrap().iter() {
        for (i, b) in buf.iter_mut().enumerate() {
            if let Some(&v) = (addr + i as u32).checked_sub(*at).and_then(|o| f.get(o as usize)) {
                *b = v;
            }
        }
    }
    true
}

/// The chip with every part for `build`, the name fonts' left out when `names` is false.
fn chip(build: &str, names: bool) {
    *CHIP.lock().unwrap() = ferrite_sim::parts::bodies()
        .iter()
        .filter(|(k, _)| names || *k != part::NAMES)
        .map(|(k, b)| (k.slot.start, ferrite_sim::parts::file(k, build, b)))
        .collect();
    part::mount();
}

const NAME: &[u8] = b"Ch 012-gy Rpt";

/// The frame buffer, noting what had been read when the host's last pass (the text hints, which the radio doesn't
/// run) began: the bands' reads alone.
struct Panel(FrameBuffer, Option<(u32, u32)>);

impl ferrite_ui::panel::Panel for Panel {
    fn window(&mut self, x0: i32, y0: i32, x1: i32, y1: i32) {
        self.0.window(x0, y0, x1, y1);
    }
    fn push(&mut self, color: u16, count: u32) {
        self.0.push(color, count);
    }
    fn push_buf(&mut self, px: &[u16]) {
        self.0.push_buf(px);
    }
    fn text_hint(&mut self, _x0: i32, _y0: i32, _x1: i32, _y1: i32, _s: &[u8]) {
        self.1.get_or_insert((READS.load(Relaxed), BYTES.load(Relaxed)));
    }
}

/// Home's large card's name, as home draws it: in a banded region, its glyph rows continued band to band. Also
/// the reads and bytes the bands took.
fn draw_counted(f: &'static Font4) -> (FrameBuffer, (u32, u32)) {
    let (r0, n0) = (READS.load(Relaxed), BYTES.load(Relaxed));
    let mut p = Panel(FrameBuffer::new(), None);
    banded(&mut p, 0, 40, 240, 60, BG, |lcd| {
        lcd.text4(10, 80, NAME, f, TEXT, BG);
    });
    let (r1, n1) = p.1.unwrap_or((READS.load(Relaxed), BYTES.load(Relaxed)));
    (p.0, (r1 - r0, n1 - n0))
}

fn draw(f: &'static Font4) -> FrameBuffer {
    draw_counted(f).0
}

fn same(a: &FrameBuffer, b: &FrameBuffer) -> bool {
    (0..320).all(|y| (0..240).all(|x| a.at(x, y) == b.at(x, y)))
}

fn inked(a: &FrameBuffer) -> bool {
    (40..100).any(|y| (0..240).any(|x| a.at(x, y) != a.at(0, 40)))
}

fn name_fonts_from_their_part() {
    // Built in (no reader: the host's own pixels).
    let (b26, b22, ink) = (draw(&NAME_26), draw(&NAME_22), text4_ink(NAME, &NAME_26));
    let ui15 = draw(&UI_15B);
    assert!(inked(&b26) && inked(&b22) && !same(&b26, &ui15));

    // UPD-31: from the part, the same pixels; text4_ink (centring) the same.
    part::set_reader(read);
    chip(ferrite_core::BUILD, true);
    assert!(part::ok(&part::NAMES) && ferrite_ui::names::from_part(&NAME_26));
    let (p26, (reads, bytes)) = draw_counted(&NAME_26);
    let p22 = draw(&NAME_22);
    assert!(same(&b26, &p26), "NAME_26 from the part");
    assert!(same(&b22, &p22), "NAME_22 from the part");
    assert_eq!(text4_ink(NAME, &NAME_26), ink);
    // What one name costs: about one read per character per band, each glyph's bytes about once (ferrite#463's
    // estimate: 0.5-0.7 us a byte plus about 3 us a read on the radio).
    let glyphs: usize = NAME
        .iter()
        .map(|&c| {
            let i = NAME_26.index(c as u32).unwrap();
            let end = NAME_26.glyphs.get(i + 1).map_or(NAME_26.bits.len(), |g| g.off as usize);
            end - NAME_26.glyphs[i].off as usize
        })
        .sum();
    eprintln!("NAME_26 {:?}: {reads} reads, {bytes} bytes (glyphs {glyphs} bytes)", std::str::from_utf8(NAME).unwrap());
    assert!(bytes as usize <= glyphs * 3 / 2, "{bytes} bytes read for {glyphs} of glyphs");
    assert!(reads as usize <= NAME.len() * 5, "{reads} reads");

    // Without the part (an older .ffw, a failed write): UI_15B, not blank.
    chip(ferrite_core::BUILD, false);
    assert!(!part::ok(&part::NAMES));
    // Boot and GPS fit the text before drawing it. The fallback must use all available columns.
    for (font, width) in [(&NAME_26, 216), (&NAME_22, 224)] {
        let text = b"12345678901234567890";
        assert_eq!(widgets::fit(text, font, width), widgets::fit(text, &UI_15B, width));
    }
    let (f26, f22) = (draw(&NAME_26), draw(&NAME_22));
    assert!(same(&f26, &ui15) && same(&f22, &ui15), "UI_15B in their place");
    // Another build's part: the same.
    chip("zzzzzzz", true);
    assert!(!part::ok(&part::NAMES) && same(&draw(&NAME_26), &ui15));
    // And back with the right one.
    chip(ferrite_core::BUILD, true);
    assert!(same(&draw(&NAME_26), &b26));
}

/// The run-based code table (master's `Font4::codes` is pairs of first code point and count): every character
/// finds its own glyph in order, and the character after a run finds none. The upstream test's
/// `codes.iter().position(|&k| k == c as u16)` searched the run values and panicked here.
#[test]
fn run_codes_index_every_name_glyph() {
    for f in [&NAME_26, &NAME_22] {
        assert_eq!(f.codes.len() % 2, 0);
        let mut i = 0;
        let runs: Vec<_> = f.codes.as_chunks::<2>().0.iter().map(|&[a, n]| (a as u32, n as u32)).collect();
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
    }
    // Every character the home card can draw finds a glyph, and the two name fonts are the ones on the part.
    for &c in NAME {
        assert!(NAME_26.index(c as u32).is_some(), "NAME_26 lacks {:?}", c as char);
    }
    assert!(ferrite_ui::names::FONTS.iter().all(|f| f.spi.is_some()));
}

/// The name field's geometry (crates/ferrite-app/src/screens/layouts.rs:80-81): the font choice, the fit and the
/// drawn width come from the built-in glyph tables, so the part must not move them. `field` measures and cuts with
/// the style font, which is the font that draws when the part is there.
fn name_field_font(nb: &[u8]) -> (&'static Font4, i32) {
    if text4_width(nb, &NAME_26) <= 224 { (&NAME_26, 70) } else { (&NAME_22, 68) }
}

fn name_field(fb: &mut FrameBuffer, nb: &[u8]) -> i32 {
    let (font, base) = name_field_font(nb);
    widgets::field(fb, 8, 224, 43, 76, base, widgets::fit(nb, font, 224), &widgets::st(font, TEXT, BG, Align::Left))
}

#[test]
fn name_field_geometry_is_the_same_from_the_part() {
    // 208 px in NAME_26 and 240 px in NAME_26 (195 in NAME_22): the two branches of layouts.rs:80.
    let fits26: &[u8] = b"ISS SSTV 70cm";
    let over26: &[u8] = b"ISS SSTV 70cmR3";
    let short: &[u8] = b"ISS Repeater";
    assert!(core::ptr::eq(name_field_font(fits26).0, &NAME_26));
    assert!(core::ptr::eq(name_field_font(over26).0, &NAME_22));

    let (mut built_a, mut built_b) = (FrameBuffer::new(), FrameBuffer::new());
    let (wa, wb) = (name_field(&mut built_a, fits26), name_field(&mut built_b, over26));
    assert_eq!(wa, text4_width(widgets::fit(fits26, &NAME_26, 224), &NAME_26));
    assert_eq!(wb, text4_width(widgets::fit(over26, &NAME_22, 224), &NAME_22));

    // The part reader is process-wide. Capture both built-in baselines before installing it once.
    name_fonts_from_their_part();
    let (mut part_a, mut part_b) = (FrameBuffer::new(), FrameBuffer::new());
    assert_eq!(name_field(&mut part_a, fits26), wa, "the NAME_26 field's width");
    assert_eq!(name_field(&mut part_b, over26), wb, "the NAME_22 field's width");
    assert!(same(&built_a, &part_a), "the NAME_26 field from the part");
    assert!(same(&built_b, &part_b), "the NAME_22 field from the part");

    // A shorter name clears a longer one in the same field (HOME-4): `field` paints its whole box with the style
    // font's widths.
    let (mut cleared, mut fresh) = (FrameBuffer::new(), FrameBuffer::new());
    name_field(&mut cleared, fits26);
    name_field(&mut cleared, short);
    name_field(&mut fresh, short);
    assert!(same(&cleared, &fresh), "the shorter name clears the longer one");

    // The fallback font must measure, draw and clear the same field.
    chip(ferrite_core::BUILD, false);
    let (mut fallback, mut expected) = (FrameBuffer::new(), FrameBuffer::new());
    let width = name_field(&mut fallback, fits26);
    assert_eq!(width, text4_width(fits26, &UI_15B));
    widgets::field(&mut expected, 8, 224, 43, 76, 70, fits26, &widgets::st(&UI_15B, TEXT, BG, Align::Left));
    assert!(same(&fallback, &expected), "fallback pixels match UI_15B");
    name_field(&mut fallback, b"IS");
    let mut fresh = FrameBuffer::new();
    name_field(&mut fresh, b"IS");
    assert!(same(&fallback, &fresh), "fallback clears the old name");

    for (align, reference) in [(Align::Center, Align::Center), (Align::Right, Align::Right)] {
        let (mut actual, mut expected) = (FrameBuffer::new(), FrameBuffer::new());
        actual.text4_aligned(120, 70, align, short, &NAME_22, TEXT, BG);
        expected.text4_aligned(120, 70, reference, short, &UI_15B, TEXT, BG);
        assert!(same(&actual, &expected), "fallback positions the visible name with UI_15B");
    }
}
