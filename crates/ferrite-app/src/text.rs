//! The text pack (decision 335, UPD-22): long, rarely read text (notes, help, the terminal's usage lines) kept on the
//! SPI flash instead of the MCU's. A call site names its text by the literal itself, `txt!("...")`, which build.rs
//! turns into the text's number; the literal never reaches the MCU's flash. The pack is an SPI part
//! ([`ferrite_core::part::TEXT`]) installed with every update; without it (missing, another build's, damaged) a text
//! reads empty and its user shows its short fallback, or nothing for a note.
//!
//! A text is read when it is drawn or sent, into the caller's [`Text`] (255 bytes at most, on the stack): two short
//! reads, never per frame (a screen's region hashes the text's number, not its bytes).
//!
//! The body (the part after its header): count u16, 0 u16, an entry per text (u32: the offset from the body's start,
//! the length in the top 8 bits), then the texts, UTF-8.

use ferrite_core::part;

/// Offset into the resident dictionary. Reading a diagnostic must not depend on SPI or the installed pack.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Resident(pub(crate) u16);

impl Resident {
    #[inline(never)]
    pub fn read(self) -> Text {
        let data = &include_bytes!(concat!(env!("OUT_DIR"), "/resident.bin"))[self.0 as usize..];
        let mut out = Text::EMPTY;
        out.n = data[0];
        let mut bytes = data[1..].iter();
        let (mut bits, mut n) = (0u32, 0);
        for b in &mut out.b[..out.n as usize] {
            // At most 13 bits per symbol. The last byte can be padded with zeroes.
            while n < 13 {
                bits |= u32::from(bytes.next().copied().unwrap_or(0)) << n;
                n += 8;
            }
            let i = (bits & 31) as usize;
            bits >>= 5;
            n -= 5;
            if i == 31 {
                *b = bits as u8;
                bits >>= 8;
                n -= 8;
            } else {
                *b = b" abcdefghijklmnopqrstuvwxyz_=-:"[i];
            }
        }
        out
    }
}

/// A text in the pack, by number (`txt!`).
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub struct Txt(pub u16);

impl Txt {
    /// Stable labels for simulator logs. These borrow the bundled body even when a simulated part is absent.
    /// Host builds only, unlike [`Txt::load`] (which reads the simulated part): a host test and an MCU test
    /// can disagree about the same `Txt`, by design.
    #[cfg(not(target_os = "none"))]
    pub fn built_in(self) -> &'static str {
        if self.0 >= u16::from_le_bytes([BODY[0], BODY[1]]) {
            return "";
        }
        let at = 4 + 4 * self.0 as usize;
        let entry = u32::from_le_bytes(BODY[at..at + 4].try_into().unwrap());
        let start = (entry & 0xff_ffff) as usize;
        core::str::from_utf8(&BODY[start..start + (entry >> 24) as usize]).unwrap()
    }

    /// Whether the text is empty (the pack didn't have it, or it is the empty literal).
    pub fn is_empty(self) -> bool {
        load(self).is_empty()
    }
}

/// A text read from the pack.
#[derive(Clone)]
pub struct Text {
    n: u8,
    b: [u8; 255],
}

/// A number is its text: a `Txt` compares to, and prints, the literal it names (read from the pack). Tests and
/// readbacks compare a screen's name to a literal without loading it themselves.
impl PartialEq<&str> for Txt {
    fn eq(&self, other: &&str) -> bool {
        load(*self).as_str() == *other
    }
}
impl PartialEq<Txt> for &str {
    fn eq(&self, other: &Txt) -> bool {
        *self == load(*other).as_str()
    }
}
impl core::fmt::Display for Txt {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.write_str(load(*self).as_str())
    }
}

impl Text {
    pub const EMPTY: Text = Text { n: 0, b: [0; 255] };

    pub fn as_bytes(&self) -> &[u8] {
        &self.b[..self.n as usize]
    }

    pub fn as_str(&self) -> &str {
        core::str::from_utf8(self.as_bytes()).unwrap_or("")
    }

    pub fn is_empty(&self) -> bool {
        self.n == 0
    }

    /// A text from bytes (cut at 255).
    pub fn from_bytes(b: &[u8]) -> Text {
        let mut t = Text::EMPTY;
        let n = b.len().min(255);
        t.b[..n].copy_from_slice(&b[..n]);
        t.n = n as u8;
        t
    }

    /// The text, or `or` when the pack didn't have it.
    pub fn or<'a>(&'a self, or: &'a [u8]) -> &'a [u8] {
        if self.n == 0 { or } else { self.as_bytes() }
    }
}

/// The pack's body as built with this crate (host builds only: the packer, tests and the simulators without parts).
/// Keep this cfg paired with `Txt::built_in`: both are host-only, and neither may be referenced from firmware.
#[cfg(not(target_os = "none"))]
pub static BODY: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/text_en.bin"));

#[cfg(test)]
std::thread_local! {
    static PACK_DOWN: core::cell::Cell<bool> = const { core::cell::Cell::new(false) };
}

/// Tests: while this guard lives, every read of the pack fails on this thread, as when the SPI part cannot be
/// read. Dropping it (also on a panic) puts the pack back.
#[cfg(test)]
pub(crate) struct PackDown;

#[cfg(test)]
impl PackDown {
    pub(crate) fn new() -> Self {
        PACK_DOWN.with(|c| c.set(true));
        PackDown
    }
}

#[cfg(test)]
impl Drop for PackDown {
    fn drop(&mut self) {
        PACK_DOWN.with(|c| c.set(false));
    }
}

/// Body bytes at `off`: from the SPI part, or on a host with no reader set, from [`BODY`].
fn read(off: u32, buf: &mut [u8]) -> bool {
    #[cfg(test)]
    if PACK_DOWN.with(|c| c.get()) {
        return false;
    }
    #[cfg(not(target_os = "none"))]
    if !part::has_reader() {
        return match BODY.get(off as usize..off as usize + buf.len()) {
            Some(s) => {
                buf.copy_from_slice(s);
                true
            }
            None => false,
        };
    }
    part::read_body(&part::TEXT, off, buf)
}

/// Whether the pack is there to read. The Checks page and the terminal say when it isn't (UPD-22).
pub fn present() -> bool {
    #[cfg(test)]
    if PACK_DOWN.with(|c| c.get()) {
        return false;
    }
    (cfg!(not(target_os = "none")) && !part::has_reader()) || part::ok(&part::TEXT)
}

/// Reads a text (empty when the pack is missing).
#[inline(never)]
pub fn load(t: Txt) -> Text {
    let mut out = Text::EMPTY;
    let mut e = [0u8; 4];
    if read(4 + 4 * t.0 as u32, &mut e) {
        let v = u32::from_le_bytes(e);
        let n = (v >> 24) as usize;
        if read(v & 0xFF_FFFF, &mut out.b[..n]) && core::str::from_utf8(&out.b[..n]).is_ok() {
            out.n = n as u8;
        }
    }
    out
}

/// The text a table string's two-character code names (`txtc!`: a control character 0x01-0x1F, then one of
/// 0x20-0x5F, so never a `|`), if it is one.
pub fn code(s: &str) -> Option<Txt> {
    match *s.as_bytes() {
        [a @ 1..=0x1F, b @ 0x20..=0x5F] => Some(Txt((a as u16 - 1) << 6 | (b as u16 - 0x20))),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_prompts_live_in_the_pack() {
        for label in ["After every position report", "Nearby sorts by distance from it", "Save this VFO as a channel"] {
            assert!(BODY.windows(label.len()).any(|bytes| bytes == label.as_bytes()), "missing from SPI text pack: {label}");
        }
    }

    /// UPD-22: every text in the built pack reads back as its literal (the host's built-in body).
    #[test]
    fn texts_read_back() {
        let n = u16::from_le_bytes([BODY[0], BODY[1]]) as usize;
        assert!(n > 100, "the texts went to the pack");
        for i in 0..n {
            let e = u32::from_le_bytes(BODY[4 + 4 * i..8 + 4 * i].try_into().unwrap());
            let t = load(Txt(i as u16));
            assert_eq!(Txt(i as u16).built_in(), t.as_str());
            assert_eq!(t.as_bytes(), &BODY[(e & 0xFF_FFFF) as usize..][..(e >> 24) as usize], "text {i}");
        }
        assert_eq!(load(txt!("Commands: type : then one of these, and Enter. A dump is made of the same lines.")).as_str(), "Commands: type : then one of these, and Enter. A dump is made of the same lines.");
        assert_eq!(code("\u{3}\u{25}"), Some(Txt(133)));
        assert_eq!((code("abc"), code("ab")), (None, None));
    }
}

#[cfg(test)]
mod pack_down_tests {
    use super::*;

    /// The pack-down switch is per thread and must clear when the guard drops, even through a panic.
    #[test]
    fn the_pack_down_guard_clears_after_a_panic() {
        let r = std::panic::catch_unwind(|| {
            let _g = PackDown::new();
            assert!(!read(0, &mut [0u8; 1]));
            panic!("an assert failed while the pack was down");
        });
        assert!(r.is_err());
        assert!(read(0, &mut [0u8; 1]), "the next test on this thread reads the pack again");
    }
}

#[cfg(test)]
#[test]
fn recovery_and_menu_directions_survive_a_missing_pack() {
    use crate::screens::{help, info::{self, Page}};
    let _down = PackDown::new();
    let dev = ferrite_core::msg::Device::default();
    let mut b = ferrite_ui::text::Buf::<40>::new();
    let mut body = ferrite_ui::text::Buf::<200>::new();
    for (page, busy, want) in [
        (Page::PowerOff, false, "Finishing writes, then off."),
        (Page::EmptyBattery, false, "Switching off safely."),
        (Page::SsbConfirm, false, "The patch in flash doesn't match a known stock version. Use it for USB, LSB and CW? You can change this in MENU 0 9 6."),
        (Page::FinishUpdate, true, "Writing the update to the radio's flash. Keep the cable in; the radio restarts when it's done."),
        (Page::FinishUpdate, false, "Your channels and settings are waiting in the old layout. Connect the cable and open the web app to finish the update. Until then nothing is saved."),
    ] {
        // The message bodies are resident, so they read the same with the text pack down.
        info::message(page, &dev, busy, &mut b, &mut body).unwrap();
        assert_eq!(body.as_bytes(), want.as_bytes());
    }
    let menu = help::rows_in(help::MENU_NOS).map(|r| r.parts().1);
    assert!(menu.eq(["SSTV capture", "Channels", "Zones", "FM broadcast", "Band scope", "Frequency counter",
                     "HF mode", "Tone search", "APRS heard", "Messages", "Home layout", "Bluetooth", "Run setup again"]));
    let note = info::note_text(Page::Checks, info::def(Page::Checks).note);
    assert_eq!(note.as_bytes(), b"Text pack missing: install this version's update file (.ffw) again with the web app or flash.py.");
}
