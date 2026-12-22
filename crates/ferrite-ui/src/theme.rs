//! Themes (0 7 1; manual chapter 31, DISP-9): dark is the token table in [`crate::gfx`] as drawn; daylight and
//! night red change colours where they enter the drawing primitives ([`crate::gfx::Gfx::fill`], `text4_rows`,
//! `mask4`), once per call, never per pixel. Text is blended from the mapped colours, so anti-aliasing stays right.
//!
//! - **Daylight**: the dark tokens swapped for the look-review's daylight palette (HomeADay, MenuQuickDay,
//!   TransmitDay, ScopeDay). A colour that isn't a token passes through (the scope's waterfall stays dark, as drawn).
//! - **Cyberpunk**: the owner's mock-up palette (Oct 15, 2026): deep violet grounds, cyan for the accent and the
//!   frequency, magenta for receive, the meter and the bars' rules, yellow for the battery and slot C. The role
//!   tokens ([`FREQ`], [`KEYS`], [`RULE`], [`BATT`]) take their own colours here and their base token's elsewhere.
//! - **Night red** (DISP-18, strict): red or black only. Grounds, surfaces and card backgrounds are black; text,
//!   digits, lines, outlines and meters full red; a filled highlight (a selected row, the active slot's letter, a
//!   tag) solid red with black text on it ([`ink_on`]). A dim fill (LINE, DIM: an empty meter segment, a track)
//!   is drawn as a red outline, black inside ([`outlined`]). Only colours that aren't tokens (the scope's
//!   spectrum and waterfall gradient) keep red levels, at their own brightness ([`graded`]). Hue can't carry
//!   meaning here; DISP-10 already gives every state a shape and a word.

use crate::gfx::*;

pub const DARK: u8 = 0;
pub const DAYLIGHT: u8 = 1;
pub const NIGHT_RED: u8 = 2;
pub const CYBERPUNK: u8 = 3;
/// Lodestone: semantic monochrome themes (inspired in spirit by SPARK's phosphor palettes, original colours): one
/// hue, meaning carried by brightness, shape and word (DISP-10). A green phosphor screen and an amber one.
pub const PHOSPHOR: u8 = 4;
pub const AMBER_CRT: u8 = 5;
pub const OLDTIMER: u8 = 6;
pub const GREEN_LCD: u8 = 7;
pub const CUSTOM: u8 = 8;

/// Twelve contrast-checked hue presets for [`CUSTOM`], ordered cool to warm and back.
pub const HUES: ferrite_core::strtab::List = ferrite_core::strtab::List("Cyan\x00Aqua\x00Jade\x00Mint\x00Leaf\x00Spring\x00Lime\x00Chartreuse\x00Yellow\x00Gold\x00Sand\x00Ice\x00");

#[inline]
pub fn hue_rgb(i: u8) -> (u8, u8, u8) {
    const RGB: [(u8, u8, u8); 12] = [
        (0x00, 0xFF, 0xFF),
        (0x48, 0xFF, 0xE8),
        (0x68, 0xFF, 0xC0),
        (0x84, 0xFF, 0x9C),
        (0x94, 0xFF, 0x70),
        (0x94, 0xFF, 0x44),
        (0xB0, 0xFF, 0x18),
        (0xD4, 0xFF, 0x10),
        (0xFF, 0xF8, 0x10),
        (0xFF, 0xEC, 0x68),
        (0xFF, 0xEA, 0xAC),
        (0xAC, 0xF8, 0xFF),
    ];
    RGB[i as usize % RGB.len()]
}

// The radio: one global, set and read by the UI task only (never from interrupts). On the PC, one per thread, so
// parallel tests and simulators can't change each other's theme.
#[cfg(not(any(test, feature = "std")))]
static THEME: core::sync::atomic::AtomicU8 = core::sync::atomic::AtomicU8::new(DARK);
#[cfg(not(any(test, feature = "std")))]
static HUE: core::sync::atomic::AtomicU8 = core::sync::atomic::AtomicU8::new(0);
#[cfg(any(test, feature = "std"))]
std::thread_local! {
    static THEME: core::cell::Cell<u8> = const { core::cell::Cell::new(DARK) };
    static HUE: core::cell::Cell<u8> = const { core::cell::Cell::new(0) };
}

/// The theme every following draw uses.
pub fn set(t: u8) {
    #[cfg(not(any(test, feature = "std")))]
    THEME.store(t, core::sync::atomic::Ordering::Relaxed);
    #[cfg(any(test, feature = "std"))]
    THEME.with(|c| c.set(t));
}

pub fn get() -> u8 {
    #[cfg(not(any(test, feature = "std")))]
    return THEME.load(core::sync::atomic::Ordering::Relaxed);
    #[cfg(any(test, feature = "std"))]
    THEME.with(|c| c.get())
}

/// The hue preset index every following draw uses when [`CUSTOM`] is active.
pub fn set_hue(h: u8) {
    #[cfg(not(any(test, feature = "std")))]
    HUE.store(h, core::sync::atomic::Ordering::Relaxed);
    #[cfg(any(test, feature = "std"))]
    HUE.with(|c| c.set(h));
}

pub fn hue() -> u8 {
    #[cfg(not(any(test, feature = "std")))]
    return HUE.load(core::sync::atomic::Ordering::Relaxed);
    #[cfg(any(test, feature = "std"))]
    HUE.with(|c| c.get())
}

/// A colour as the current theme draws it (an ink: text, lines, a mask, a thin or a highlight fill).
#[inline]
pub fn map(c: u16) -> u16 {
    let t = get();
    if t == CYBERPUNK {
        return cyber(c);
    }
    let c = base(c);
    match t {
        DAYLIGHT => day(c),
        NIGHT_RED => night(c),
        PHOSPHOR => mono(c, (0x33, 0xFF, 0x66)),
        AMBER_CRT => mono(c, (0xFF, 0xB0, 0x20)),
        OLDTIMER | GREEN_LCD => oldtimer(c),
        CUSTOM => mono(c, (0, 0, 0)),
        _ => c,
    }
}

/// Reflective green-yellow LCD face with dark olive-green lettering.
#[inline(always)]
fn green_lcd(c: u16) -> u16 {
    match c {
        BG | BLUE_FG => rgb565(184, 206, 152),
        SURFACE | WHITE => rgb565(198, 218, 168),
        TEXT | BLACK => rgb565(20, 38, 18),
        SUB => rgb565(38, 62, 34),
        DIM => rgb565(76, 98, 66),
        LINE => rgb565(118, 142, 96),
        BLUE => rgb565(22, 62, 52),
        GREEN => rgb565(28, 72, 24),
        RED | ALERT_TONE => rgb565(128, 28, 20),
        AMBER => rgb565(96, 56, 12),
        VIOLET => rgb565(70, 44, 90),
        FOCUS => rgb565(162, 188, 128),
        TOAST => rgb565(168, 192, 134),
        PASS_FILL => rgb565(166, 194, 132),
        ALERT_BG => rgb565(214, 196, 164),
        _ => c,
    }
}

/// An ivory instrument face, dark lettering and an oxide-red needle accent.
fn oldtimer(c: u16) -> u16 {
    if get() == GREEN_LCD {
        return green_lcd(c);
    }
    match c {
        BG | BLUE_FG => rgb565(236, 220, 182),
        SURFACE | WHITE => rgb565(249, 237, 207),
        TEXT | BLACK => rgb565(51, 39, 28),
        SUB => rgb565(94, 67, 47),
        DIM => rgb565(122, 94, 65),
        LINE => rgb565(164, 134, 97),
        BLUE => rgb565(72, 87, 65),
        GREEN => rgb565(64, 95, 65),
        RED | ALERT_TONE => rgb565(157, 49, 31),
        AMBER | VIOLET => rgb565(130, 73, 38),
        FOCUS | TOAST | PASS_FILL => rgb565(220, 197, 151),
        ALERT_BG => rgb565(237, 197, 157),
        _ => c,
    }
}

/// A monochrome theme (Lodestone): `hue` at the brightness each token stands for. Grounds near black with a trace
/// of the hue; text and the accent full; receive, warnings and lines a step down each; transmit and alerts full
/// with a little white, so they still stand out. Colours that aren't tokens (the scope's gradient) keep their
/// luminance in the hue.
pub fn mono(c: u16, (r, g, b): (u8, u8, u8)) -> u16 {
    let (r, g, b) = if (r | g | b) == 0 { hue_rgb(hue()) } else { (r, g, b) };
    let at = |k: u32| rgb565((r as u32 * k / 255) as u8, (g as u32 * k / 255) as u8, (b as u32 * k / 255) as u8);
    let hot = |k: u32| {
        let w = |v: u8| (v as u32 + (255 - v as u32) * k / 255) as u8;
        rgb565(w(r), w(g), w(b))
    };
    match c {
        BG | BLACK | BLUE_FG => at(10),
        SURFACE | TOAST | PASS_FILL => at(26),
        FOCUS => at(48),
        ALERT_BG => at(40),
        LINE => at(70),
        DIM => at(110),
        SUB => at(170),
        GREEN => at(200),
        AMBER | VIOLET => at(225),
        TEXT | BLUE | WHITE => at(255),
        RED | ALERT_TONE => hot(110),
        _ => {
            let (cr, cg, cb) = (((c >> 11) & 31) as u32 * 255 / 31, ((c >> 5) & 63) as u32 * 255 / 63, (c & 31) as u32 * 255 / 31);
            at(((77 * cr + 150 * cg + 29 * cb) >> 8).min(255))
        }
    }
}

/// A role token as the token it is drawn as outside cyberpunk; other colours as they are.
#[inline(always)]
pub fn base(c: u16) -> u16 {
    match c {
        FREQ | KEYS => TEXT,
        RULE => LINE,
        BATT => GREEN,
        c => c,
    }
}

/// The cyberpunk palette (0 7 1, DISP-18): the owner's mock-up (Oct 15, 2026), colour only, no glows.
pub fn cyber(c: u16) -> u16 {
    const GROUND: u16 = rgb565(0x0A, 0x04, 0x14);
    const CYAN: u16 = rgb565(0x00, 0xF0, 0xFF);
    const MAGENTA: u16 = rgb565(0xFF, 0x2B, 0xD6);
    const YELLOW: u16 = rgb565(0xFF, 0xE6, 0x00);
    match c {
        BG => GROUND,
        SURFACE => rgb565(0x12, 0x08, 0x26),
        LINE => rgb565(0x3A, 0x24, 0x66),
        TEXT => rgb565(0xF2, 0xE9, 0xFF),
        SUB => rgb565(0xB9, 0xA6, 0xD9),
        DIM => rgb565(0x6C, 0x5A, 0x8E),
        BLUE | FREQ | KEYS => CYAN,
        BLUE_FG => GROUND,
        GREEN | RULE | AMBER => MAGENTA,
        VIOLET | BATT => YELLOW,
        RED => rgb565(0xFF, 0x3B, 0x5C),
        FOCUS => rgb565(0x24, 0x10, 0x48),
        TOAST => rgb565(0x1E, 0x0E, 0x3A),
        ALERT_BG => rgb565(0x2A, 0x08, 0x20),
        ALERT_TONE => MAGENTA,
        PASS_FILL => rgb565(0x08, 0x26, 0x2C),
        _ => c,
    }
}

/// A colour as the current theme draws it as a ground behind text or a mask, or a band's background: night red
/// puts LINE and DIM grounds to black, as [`outlined`] fills are inside.
#[inline]
pub fn map_bg(c: u16) -> u16 {
    match get() {
        NIGHT_RED if matches!(c, LINE | DIM) => BLACK,
        _ => map(c),
    }
}

/// Night red's full red, the one colour besides black.
pub const NIGHT_INK: u16 = 0xF800;

/// The ink drawn over a ground already themed: black on night red's solid red (a filled highlight's text), else
/// `fg` as it is.
#[inline]
pub fn ink_on(fg: u16, bg: u16) -> u16 {
    if bg == NIGHT_INK && get() == NIGHT_RED {
        BLACK
    } else {
        fg
    }
}

/// Night red draws a fill of this colour, more than 2 px both ways, as a red outline with black inside (an empty
/// meter segment, a bar's track; DISP-18): the dim fills that separate by shade in the other themes.
#[inline]
pub fn outlined(c: u16) -> bool {
    matches!(c, LINE | DIM) && get() == NIGHT_RED
}

/// The alert screen's dark red ground and the crossband "passing" card's dark green fill (screens' own tints).
const ALERT_BG: u16 = rgb565(0x1A, 0x0E, 0x10);
const ALERT_TONE: u16 = rgb565(0xF2, 0x8B, 0x8E);
const PASS_FILL: u16 = rgb565(0x10, 0x22, 0x16);

/// The daylight palette: high contrast for sun, from the daylight boards.
pub fn day(c: u16) -> u16 {
    match c {
        BG => rgb565(0xFF, 0xFF, 0xFF),
        SURFACE => rgb565(0xEE, 0xF1, 0xF4),
        LINE => rgb565(0xB3, 0xBC, 0xC7),
        TEXT => rgb565(0x0B, 0x0D, 0x10),
        SUB => rgb565(0x3D, 0x46, 0x52),
        DIM => rgb565(0x7A, 0x83, 0x8E),
        BLUE => rgb565(0x00, 0x57, 0xC2),
        BLUE_FG => WHITE,
        GREEN => rgb565(0x0E, 0x7A, 0x2A),
        AMBER => rgb565(0x9A, 0x67, 0x00),
        RED => rgb565(0xC2, 0x1A, 0x1F),
        VIOLET => rgb565(0x6A, 0x3F, 0xD1),
        FOCUS => rgb565(0xE1, 0xEC, 0xFA),
        TOAST => rgb565(0xDC, 0xE7, 0xF5),
        ALERT_BG => rgb565(0xFC, 0xEC, 0xEC),
        ALERT_TONE => rgb565(0xC2, 0x1A, 0x1F),
        PASS_FILL => rgb565(0xE6, 0xF4, 0xEA),
        _ => c,
    }
}

/// Night red (DISP-18): the grounds black, every other token full red; a colour that isn't a token (the scope's
/// gradient) red at its own brightness.
pub fn night(c: u16) -> u16 {
    match c {
        BG | SURFACE | TOAST | BLUE_FG | BLACK | ALERT_BG | PASS_FILL => BLACK,
        LINE | TEXT | SUB | DIM | BLUE | GREEN | AMBER | RED | VIOLET | FOCUS | WHITE | ALERT_TONE => NIGHT_INK,
        _ => graded(c),
    }
}

/// Red at the colour's luminance (Rec. 601 weights), scaled so the brightest text reaches full red: the levels
/// night red keeps for colours that aren't tokens (the scope's spectrum and waterfall).
pub fn graded(c: u16) -> u16 {
    let r = ((c >> 11) & 31) as u32 * 255 / 31;
    let g = ((c >> 5) & 63) as u32 * 255 / 63;
    let b = (c & 31) as u32 * 255 / 31;
    let l = (77 * r + 150 * g + 29 * b) >> 8;
    let red = (l * 268 / 255).min(255); // TEXT (luminance 243) -> full red
    ((red as u16) >> 3) << 11
}

#[cfg(test)]
mod tests {
    use super::*;

    /// DISP-18: night red is red or black only: grounds black, every other token full red; only colours that
    /// aren't tokens (the scope's gradient) keep levels, red alone.
    #[test]
    fn night_is_red_or_black() {
        for c in [BG, SURFACE, TOAST, BLUE_FG, BLACK, ALERT_BG, PASS_FILL] {
            assert_eq!(night(c), BLACK, "{c:04x}: a ground is black");
        }
        for c in [LINE, DIM, SUB, TEXT, BLUE, GREEN, AMBER, RED, VIOLET, FOCUS, WHITE, ALERT_TONE] {
            assert_eq!(night(c), NIGHT_INK, "{c:04x}: full red");
        }
        let wf = rgb565(0x1A, 0x55, 0x80); // a waterfall level
        assert_eq!(night(wf) & 0x07FF, 0, "green and blue off");
        assert!(night(wf) > 0 && night(wf) < NIGHT_INK, "the scope's gradient keeps a level");
        set(NIGHT_RED);
        assert_eq!(ink_on(night(TEXT), night(FOCUS)), BLACK, "text on a filled highlight is black");
        assert_eq!(ink_on(night(TEXT), night(SURFACE)), NIGHT_INK);
        assert!(outlined(LINE) && outlined(DIM) && !outlined(SUB));
        assert_eq!(map_bg(LINE), BLACK);
        set(DARK);
        assert!(!outlined(LINE));
        assert_eq!(ink_on(TEXT, NIGHT_INK), TEXT, "only night red blacks it");
    }

    #[test]
    fn daylight_swaps_tokens_and_leaves_the_rest() {
        assert_eq!(day(BG), WHITE);
        assert_eq!(day(TEXT), rgb565(0x0B, 0x0D, 0x10));
        let other = rgb565(0x0F, 0x2A, 0x45); // the scope's waterfall
        assert_eq!(day(other), other);
    }

    /// The role tokens are distinct from every token and draw as their base token outside cyberpunk.
    #[test]
    fn role_tokens() {
        let all = [BG, SURFACE, LINE, TEXT, SUB, BLUE, BLUE_FG, GREEN, AMBER, RED, VIOLET, FOCUS, TOAST, DIM, WHITE, BLACK, ALERT_BG, ALERT_TONE, PASS_FILL];
        for r in [FREQ, KEYS, RULE, BATT] {
            assert!(!all.contains(&r), "{r:04x} is a token's value");
        }
        for (t, f) in [(DARK, (|c| c) as fn(u16) -> u16), (DAYLIGHT, day), (NIGHT_RED, night)] {
            set(t);
            assert_eq!((map(FREQ), map(KEYS), map(RULE), map(BATT)), (f(TEXT), f(TEXT), f(LINE), f(GREEN)), "theme {t}");
        }
        set(CYBERPUNK);
        assert_eq!(map(FREQ), rgb565(0x00, 0xF0, 0xFF));
        assert_eq!(map(RULE), rgb565(0xFF, 0x2B, 0xD6));
        assert_eq!(map(BATT), rgb565(0xFF, 0xE6, 0x00));
        set(DARK);
    }

    #[test]
    fn the_theme_switches_map() {
        set(NIGHT_RED);
        assert_eq!(map(BG), night(BG));
        set(DAYLIGHT);
        assert_eq!(map(BG), WHITE);
        set(GREEN_LCD);
        assert_eq!(map(BG), green_lcd(BG));
        set(CUSTOM);
        set_hue(4);
        assert_eq!(map(BG), mono(BG, hue_rgb(4)));
        set_hue(0);
        set(DARK);
        assert_eq!(map(BG), BG);
    }

    fn expand(c: u16) -> (i16, i16, i16) {
        (
            (((c >> 11) & 31) * 255 / 31) as i16,
            (((c >> 5) & 63) * 255 / 63) as i16,
            ((c & 31) * 255 / 31) as i16,
        )
    }

    fn luminance(c: u16) -> f32 {
        let lin = |v: u16, bits: u32| {
            let c = v as f32 / ((1u32 << bits) - 1) as f32;
            if c <= 0.039_28 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) }
        };
        0.2126 * lin(c >> 11, 5) + 0.7152 * lin((c >> 5) & 0x3F, 6) + 0.0722 * lin(c & 0x1F, 5)
    }

    /// WCAG contrast ratio of two RGB565 colours.
    fn contrast(a: u16, b: u16) -> f32 {
        let (x, y) = (luminance(a), luminance(b));
        (x.max(y) + 0.05) / (x.min(y) + 0.05)
    }

    #[test]
    fn green_lcd_is_light_ground_and_dark_ink() {
        assert!(luminance(green_lcd(BG)) > luminance(green_lcd(TEXT)), "ground must be lighter than ink");
        assert_ne!(green_lcd(BG), mono(BG, (0x33, 0xFF, 0x66)));
        assert_ne!(green_lcd(TEXT), mono(TEXT, (0x33, 0xFF, 0x66)));
        let pairs = [(TEXT, BG), (SUB, BG), (BLUE, BG), (GREEN, BG), (AMBER, BG), (RED, BG), (TEXT, SURFACE), (TEXT, TOAST), (BLUE_FG, BLUE)];
        for (f, g) in pairs {
            assert!(contrast(green_lcd(f), green_lcd(g)) >= 4.5, "green_lcd: {f:04x} on {g:04x} is {:.2}", contrast(green_lcd(f), green_lcd(g)));
        }
        for (fg, g) in [(TEXT, ALERT_BG), (TEXT, PASS_FILL), (TEXT, FOCUS), (SUB, SURFACE)] {
            assert!(contrast(green_lcd(fg), green_lcd(g)) >= 4.5, "green_lcd tint: {fg:04x} on {g:04x}");
        }
        assert!(contrast(green_lcd(ALERT_TONE), green_lcd(ALERT_BG)) >= 3.0);
    }

    #[test]
    fn hue_presets_hold_text_contrast() {
        let pairs = [(TEXT, BG), (SUB, BG), (BLUE, BG), (GREEN, BG), (AMBER, BG), (RED, BG), (TEXT, SURFACE), (TEXT, TOAST), (BLUE_FG, BLUE)];
        let tints = [(TEXT, ALERT_BG), (TEXT, PASS_FILL), (TEXT, FOCUS), (SUB, SURFACE)];
        let lp_red = rgb565(0xFF, 0x50, 0x50);
        for i in 0..HUES.len() as u8 {
            let h = hue_rgb(i);
            assert!(!(h.0 == h.1 && h.1 == h.2), "hue {i} ({}) must not be grey", HUES.at(i as usize));
            assert!(!(h.0 >= 200 && h.1 >= 200 && h.2 >= 200), "hue {i} ({}) must not be white", HUES.at(i as usize));
            for (f, g) in pairs {
                let c = contrast(mono(f, h), mono(g, h));
                assert!(c >= 4.5, "hue {i} ({}) {f:04x} on {g:04x}: {c:.2}", HUES.at(i as usize));
            }
            for (f, g) in tints {
                let c = contrast(mono(f, h), mono(g, h));
                assert!(c >= 4.5, "hue {i} ({}) tint {f:04x} on {g:04x}: {c:.2}", HUES.at(i as usize));
            }
            assert!(contrast(mono(ALERT_TONE, h), mono(ALERT_BG, h)) >= 3.0);
            assert!(contrast(mono(BLACK, h), mono(lp_red, h)) >= 4.5, "hue {i} ({}) TX tag contrast failed", HUES.at(i as usize));
            for tok in [RED, ALERT_TONE] {
                let a = mono(tok, h);
                let b = mono(TEXT, h);
                assert_ne!(a, b);
                let ea = expand(a);
                let eb = expand(b);
                let diff = (ea.0 - eb.0).abs().max((ea.1 - eb.1).abs()).max((ea.2 - eb.2).abs());
                assert!(diff >= 32, "hue {i} ({}) RED/ALERT_TONE too close to TEXT ({diff})", HUES.at(i as usize));
            }
        }
    }

    #[test]
    fn custom_uses_the_mono_engine() {
        let all = [BG, SURFACE, LINE, TEXT, SUB, BLUE, BLUE_FG, GREEN, AMBER, RED, VIOLET, FOCUS, TOAST, DIM, WHITE, BLACK, ALERT_BG, ALERT_TONE, PASS_FILL];
        set(CUSTOM);
        for i in 0..HUES.len() as u8 {
            set_hue(i);
            assert_eq!(hue(), i);
            let h = hue_rgb(i);
            for c in all {
                assert_eq!(map(c), mono(base(c), h), "hue {i} token {c:04x}");
            }
        }
        set_hue(0);
        set(DARK);
    }

    /// DISP-8: text is at least 4.5:1 against its ground in the dark, daylight and cyberpunk themes (main and secondary
    /// text, the state colours, text on the selected row and on a toast), and night red draws all text at full
    /// red on black. Greyed text (DIM, a setting that doesn't apply) is an inactive control, outside the rule.
    #[test]
    fn text_contrast() {
        let pairs = [(TEXT, BG), (SUB, BG), (BLUE, BG), (GREEN, BG), (AMBER, BG), (RED, BG), (TEXT, SURFACE), (TEXT, TOAST), (BLUE_FG, BLUE)];
        for (f, g) in pairs {
            assert!(contrast(f, g) >= 4.5, "dark: {f:04x} on {g:04x} is {:.2}", contrast(f, g));
            assert!(contrast(day(f), day(g)) >= 4.5, "daylight: {f:04x} on {g:04x} is {:.2}", contrast(day(f), day(g)));
            assert!(contrast(cyber(f), cyber(g)) >= 4.5, "cyberpunk: {f:04x} on {g:04x} is {:.2}", contrast(cyber(f), cyber(g)));
        }
        for (f, g) in [(FREQ, SURFACE), (KEYS, BG), (VIOLET, SURFACE), (TEXT, FOCUS)] {
            assert!(contrast(cyber(f), cyber(g)) >= 4.5, "cyberpunk: {f:04x} on {g:04x} is {:.2}", contrast(cyber(f), cyber(g)));
        }
        assert_eq!(night(TEXT), NIGHT_INK, "night red: text at full red");
        assert_eq!((night(SUB), night(DIM)), (NIGHT_INK, NIGHT_INK), "night red: secondary text too (DISP-18)");
    }

    /// DISP-8 on the screens' own tints: text on the alert screen's ground and on the crossband "passing" card,
    /// and the alert's tone on its ground, stay readable in every theme, and each theme gives the tints colours of
    /// its own; a colour that isn't a token (the scope's waterfall) passes through cyberpunk as drawn.
    #[test]
    fn the_screens_tints_in_every_theme() {
        for (name, f) in [("dark", (|c| c) as fn(u16) -> u16), ("daylight", day), ("cyberpunk", cyber), ("green_lcd", green_lcd)] {
            for (fg, g) in [(TEXT, ALERT_BG), (TEXT, PASS_FILL), (TEXT, FOCUS), (SUB, SURFACE)] {
                assert!(contrast(f(fg), f(g)) >= 4.5, "{name}: {fg:04x} on {g:04x} is {:.2}", contrast(f(fg), f(g)));
            }
            assert!(contrast(f(ALERT_TONE), f(ALERT_BG)) >= 3.0, "{name}: the alert's tone");
        }
        for f in [day as fn(u16) -> u16, cyber, green_lcd] {
            assert!([ALERT_BG, ALERT_TONE, PASS_FILL, DIM, LINE, TOAST].iter().all(|&c| f(c) != c), "a colour of its own");
        }
        set(CUSTOM);
        set_hue(0);
        for (fg, g) in [(TEXT, ALERT_BG), (TEXT, PASS_FILL), (TEXT, FOCUS), (SUB, SURFACE)] {
            assert!(contrast(map(fg), map(g)) >= 4.5);
        }
        assert!(contrast(map(ALERT_TONE), map(ALERT_BG)) >= 3.0);
        set_hue(0);
        set(DARK);
        let other = rgb565(0x0F, 0x2A, 0x45);
        assert_eq!(cyber(other), other);
        assert_eq!(green_lcd(other), other);
    }
}
