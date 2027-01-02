//! What survives a power cycle, as bytes: the radio-wide settings and the slots (frequencies, VFO settings, the
//! channel each is on, watch and Battery Save). Each type writes its fields in a fixed order, little-endian, so
//! the format doesn't depend on the compiler's struct layout; a reader that runs out of bytes leaves the rest at
//! their current values (the defaults), so a record from an older firmware that had fewer fields still loads
//! (a version change migrates what it can). Values are not trusted: everything that indexes a table is taken
//! modulo or checked where it is used, as for a fresh setting.
//!
//! The storage crate streams these through its own sink and source, so no buffer of the whole record exists.

use crate::chan::ChannelStore;
use crate::screens::hf::HfMem;
use crate::settings::{Settings, Text};
use crate::slot::SlotCfg;
use crate::{App, SLOTS};
use ferrite_core::msg::{RadioCmd, XbCfg};

/// Where bytes go (a CRC, a flash page buffer, a test vector).
pub trait Sink {
    fn put(&mut self, b: &[u8]);
}

/// Where bytes come from. `take` fills `out` and returns true, or returns false (and leaves `out`) when fewer
/// bytes are left.
pub trait Source {
    fn take(&mut self, out: &mut [u8]) -> bool;
}

/// A type that saves and loads itself, field by field.
pub trait Persist {
    fn save(&self, s: &mut dyn Sink);
    fn load(&mut self, r: &mut dyn Source);
}

macro_rules! int {
    ($($t:ty),*) => {$(
        impl Persist for $t {
            fn save(&self, s: &mut dyn Sink) {
                s.put(&self.to_le_bytes());
            }
            fn load(&mut self, r: &mut dyn Source) {
                let mut b = [0u8; core::mem::size_of::<$t>()];
                if r.take(&mut b) {
                    *self = <$t>::from_le_bytes(b);
                }
            }
        }
    )*};
}
int!(u8, i8, u16, i16, u32, i32);

impl Persist for bool {
    fn save(&self, s: &mut dyn Sink) {
        s.put(&[*self as u8]);
    }
    fn load(&mut self, r: &mut dyn Source) {
        let mut b = [0u8];
        if r.take(&mut b) {
            *self = b[0] != 0;
        }
    }
}

/// A channel number or none: 0xFFFF is none.
impl Persist for Option<u16> {
    fn save(&self, s: &mut dyn Sink) {
        self.unwrap_or(0xFFFF).save(s);
    }
    fn load(&mut self, r: &mut dyn Source) {
        let mut v = self.unwrap_or(0xFFFF);
        v.load(r);
        *self = (v != 0xFFFF).then_some(v);
    }
}

impl<T: Persist, const N: usize> Persist for [T; N] {
    fn save(&self, s: &mut dyn Sink) {
        self.iter().for_each(|x| x.save(s));
    }
    fn load(&mut self, r: &mut dyn Source) {
        self.iter_mut().for_each(|x| x.load(r));
    }
}

impl<const N: usize> Persist for Text<N> {
    fn save(&self, s: &mut dyn Sink) {
        s.put(&self.0);
    }
    fn load(&mut self, r: &mut dyn Source) {
        let mut b = [0u8; N];
        if r.take(&mut b) {
            self.0 = b;
        }
    }
}

/// `persist!(Type { field, ... })`: saves and loads the fields in this order. New fields go at the end only.
macro_rules! persist {
    // Booleans after the fields share one byte, bit 0 first, each stored as "differs from the type's DEFAULT": a
    // record from before a flag joined reads the old byte (one bool, 0 or 1) as the first flag, and the flags it
    // didn't have read 0, their defaults.
    // Fields in `then` come after the flag byte, so an older record's flag byte stays where it was.
    ($t:ty { $($f:ident),* $(,)? } bits { $($b:ident),* $(,)? } $(then { $($g:ident),* $(,)? })?) => {
        impl Persist for $t {
            fn save(&self, s: &mut dyn Sink) {
                $(self.$f.save(s);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.save(s);
                $($(self.$g.save(s);)*)?
            }
            fn load(&mut self, r: &mut dyn Source) {
                $(self.$f.load(r);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.load(r);
                let mut _i = 0;
                $(self.$b = d.$b ^ (v >> _i & 1 != 0); _i += 1;)*
                $($(self.$g.load(r);)*)?
            }
        }
    };
    // SND-15, SND-16: the five voice-filter/gate bools as one byte at the record's end, the same fold and unfold
    // as the settings table's K_AUDIO (`AudioFilters::bits`/`from_bits`).
    ($t:ty { $($f:ident),* $(,)? } bits { $($b:ident),* $(,)? } then { $($g:ident),* $(,)? } audio { $($a:ident),* $(,)? }) => {
        impl Persist for $t {
            fn save(&self, s: &mut dyn Sink) {
                $(self.$f.save(s);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.save(s);
                $(self.$g.save(s);)*
                let mut ab = 0u8;
                let mut _j = 0;
                $(ab |= (self.$a as u8) << _j; _j += 1;)*
                ab.save(s);
            }
            fn load(&mut self, r: &mut dyn Source) {
                $(self.$f.load(r);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.load(r);
                let mut _i = 0;
                $(self.$b = d.$b ^ (v >> _i & 1 != 0); _i += 1;)*
                $(self.$g.load(r);)*
                let mut av = 0u8;
                if r.take(core::slice::from_mut(&mut av)) {
                    let f = ferrite_core::msg::AudioFilters::from_bits(av);
                    let mut _j = 0;
                    $(self.$a = match _j { 0 => f.tx_hpf, 1 => f.preemph, 2 => f.rx_hpf, 3 => f.deemph, _ => f.rx_gate }; _j += 1;)*
                } else {
                    $(self.$a = d.$a;)*
                }
            }
        }
    };
    ($t:ty { $($f:ident),* $(,)? }) => {
        impl Persist for $t {
            fn save(&self, s: &mut dyn Sink) {
                $(self.$f.save(s);)*
            }
            fn load(&mut self, r: &mut dyn Source) {
                $(self.$f.load(r);)*
            }
        }
    };
    // M15 row 95: fields after the audio byte, so the test reference writes the same record as the table.
    ($t:ty { $($f:ident),* $(,)? } bits { $($b:ident),* $(,)? } then { $($g:ident),* $(,)? } audio { $($a:ident),* $(,)? } tail { $($h:ident),* $(,)? }) => {
        impl Persist for $t {
            fn save(&self, s: &mut dyn Sink) {
                $(self.$f.save(s);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.save(s);
                $(self.$g.save(s);)*
                let mut ab = 0u8;
                let mut _j = 0;
                $(ab |= (self.$a as u8) << _j; _j += 1;)*
                ab.save(s);
                $(self.$h.save(s);)*
            }
            fn load(&mut self, r: &mut dyn Source) {
                $(self.$f.load(r);)*
                let d = <$t>::DEFAULT;
                let mut v = 0u8;
                let mut _i = 0;
                $(v |= ((self.$b != d.$b) as u8) << _i; _i += 1;)*
                v.load(r);
                let mut _i = 0;
                $(self.$b = d.$b ^ (v >> _i & 1 != 0); _i += 1;)*
                $(self.$g.load(r);)*
                let mut av = 0u8;
                if r.take(core::slice::from_mut(&mut av)) {
                    let f = ferrite_core::msg::AudioFilters::from_bits(av);
                    let mut _j = 0;
                    $(self.$a = match _j { 0 => f.tx_hpf, 1 => f.preemph, 2 => f.rx_hpf, 3 => f.deemph, _ => f.rx_gate }; _j += 1;)*
                } else {
                    $(self.$a = d.$a;)*
                }
                $(self.$h.load(r);)*
            }
        }
    };
}

persist!(crate::data::Pos { lat, lon });
persist!(XbCfg { side1, side2, power, timeout_10s, hang_ds, flags });
/// Tag bit on persisted `HfMem.step` marking the 0.9.12 SSB step order (10/100/500/1000 Hz).
/// Older records have bit 7 clear (10/50/100/1000 Hz), so legacy SSB index 2 (100 Hz) maps to 1.
const HF_STEP_V2: u8 = 0x80;

impl Persist for HfMem {
    fn save(&self, s: &mut dyn Sink) {
        self.freq.save(s);
        self.mode.save(s);
        ((self.step & 3) | HF_STEP_V2).save(s);
        self.bw.save(s);
        self.agc.save(s);
        self.lna.save(s);
        self.bfo.save(s);
        self.recent.save(s);
        self.bands.save(s);
        self.band_bfo.save(s);
    }
    fn load(&mut self, r: &mut dyn Source) {
        self.freq.load(r);
        self.mode.load(r);
        let mut raw = (self.step & 3) | HF_STEP_V2;
        raw.load(r);
        self.step = raw & 3;
        self.bw.load(r);
        self.agc.load(r);
        self.lna.load(r);
        self.bfo.load(r);
        self.recent.load(r);
        self.bands.load(r);
        self.band_bfo.load(r);
        // The bring-up Cortex-M4 image never reads SPI flash, so drop the legacy migration there to stay in FLASH.
        if !cfg!(all(feature = "bringup", target_os = "none")) && raw & HF_STEP_V2 == 0 {
            if self.mode >= crate::screens::hf::USB && self.step == 2 {
                self.step = crate::screens::hf::SSB_100HZ;
            }
            for e in &mut self.bands {
                if *e != 0 && ((*e >> 23) & 7) >= u32::from(crate::screens::hf::USB) && ((*e >> 26) & 3) == 2 {
                    *e ^= 3 << 26;
                }
            }
        }
    }
}
/// A slot's settings. Split rides in the reverse byte (bit 0 reverse, bit 1 split) so the record keeps its
/// length and older records (0 or 1 there) read as not split.
impl Persist for SlotCfg {
    fn save(&self, s: &mut dyn Sink) {
        self.mode.save(s);
        self.narrow.save(s);
        self.rx_tone.save(s);
        self.tx_tone.save(s);
        self.offset.save(s);
        self.power.save(s);
        self.step.save(s);
        self.squelch.save(s);
        self.busy.save(s);
        (self.reverse as u8 | (self.split as u8) << 1).save(s);
    }
    fn load(&mut self, r: &mut dyn Source) {
        self.mode.load(r);
        self.narrow.load(r);
        self.rx_tone.load(r);
        self.tx_tone.load(r);
        self.offset.load(r);
        self.power.load(r);
        self.step.load(r);
        self.squelch.load(r);
        self.busy.load(r);
        let mut f = self.reverse as u8 | (self.split as u8) << 1;
        f.load(r);
        (self.reverse, self.split) = (f & 1 != 0, f & 2 != 0);
        self.fold_bw(); // VFO-20: a saved FM + narrow reads as NFM
    }
}

macro_rules! settings_fields {
    ($m:ident, $t:ty) => {
        $m! { $t {
            callsign, owner, boot_card, region, extend_tx, extend_warned, tz, clock, clock_gps, units,
            layout, theme, pin_mode, pin, pin_len, pin_misses, pin_wait, bt, same, fm_freq, fm_step,
            fm_agc, fm_monitor, setup_done, home_ch, xb, hf, cable_port, coord_fmt, fixed_on, fixed,
            fixed_alt, same_codes, scope_bars, scope_step, scope_dwell, scope_trig, scope_line, scope_wf,
            scope_mode, spare_colour, aprs_mode, predictive, lpm, lpm_below, spare_tokens, backlight,
            keypad_light, leds, auto_off, auto_lock, dtmf_sidetone, arrival_tone,
        } bits {
            show_hidden, chan_only, cable_log, aprs_fixed, scan_tx, acars_text_old, sstv_watch, phone_ptt,
        } then {
            pon, pon_text, tone_level, scan_resume, scan_prio, tail_mode, tail_phase, end_tone, dtmf_ms,
            dtmf_delay, cw_id, gps, gps_rxtx, arrival, kiss_port, pocsag_on, pocsag_freq, pocsag_cap,
            popups, key_beep, beep_vol, alert_tones, vox, vox_level, vox_tail, fm_sleep, brightness,
            brightness_night, tx_light, wake_on, spare_temp, mic_gain, tx_timeout, menu_timeout,
            pause_time, spare_lock, busy_default, smeter_dbm, ch_display, scan_down, scan_return_hit,
            msg_vol, mcu_fixed, sq_chip_old, aprs_mute, dtmf_rx, aprs_share, spare_local, sat_min_el,
            decode_log, sq_soft, tracker, kiss_via, mic_v2, pocsag_fast, acars_freq_old, resume_tool,
            roles, favourites, theme_hue, sat_doppler, remote_keys, peak_hold, sstv_profile, spk_gain,
        } audio {
            // SND-15, SND-16: one record byte for the four voice filters and the receive noise gate (the menu
            // rows are the truth; `K_AUDIO` folds and unfolds them). Last in the record, so an S6 record still
            // reads its own spk_gain.
            snd15_tx_hpf, snd15_preemph, snd15_rx_hpf, snd15_deemph, snd16_rx_gate,
        } tail {
            // M15 row 95: after the voice-filter byte, so every older record keeps its length and reads 0.
            rx_ppm,
            // SCAN-30: the flag byte is full (phone_ptt took its eighth bit), so Dual scan rides its own byte
            // at the end: an older record reads Off.
            dual_scan,
        } }
    };
}

impl Persist for Settings {
    fn save(&self, s: &mut dyn Sink) {
        // SAFETY: SETTINGS is Settings' own table (built by `fields!` from its fields, each by `offset_of!`).
        unsafe { table_save((self as *const Settings).cast(), (&Settings::DEFAULT as *const Settings).cast(), &SETTINGS, s) }
    }
    fn load(&mut self, r: &mut dyn Source) {
        // SAFETY: as in `save`.
        unsafe { table_load((self as *mut Settings).cast(), (&Settings::DEFAULT as *const Settings).cast(), &SETTINGS, r) }
    }
}

// ---- Persisting by a table (ferrite#470: the settings' ~130 fields saved and loaded by one loop, not by code per
// field: about 3 KB less) ----

/// One field of a table: where it is in its struct and how it is stored. `code` is the kind (top 3 bits) and the
/// byte width for scalar fields (low 5 bits). `n` is the
/// number of elements (an array's length, 1 for a plain field), or for [`K_FLAGS`] the bools after it in the table.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Field {
    off: u16,
    code: u8,
    n: u8,
}

/// Little-endian bytes, as `to_le_bytes`: copied as they are in memory (the radio and the hosts are little-endian).
const K_BYTES: u8 = 0;
/// A bool: one byte, 0 or 1; a stored byte loads as `!= 0`.
const K_BOOL: u8 = 1;
/// An `Option<u16>`: 2 bytes, 0xFFFF none (as its [`Persist`]).
const K_OPT16: u8 = 2;
// Use the existing codecs for nested values so the table traversal never recurses.
const K_POS: u8 = 3;
const K_XB: u8 = 6;
impl Leaf for crate::data::Pos {
    const CODE: u8 = K_POS << 5;
}
impl Leaf for XbCfg {
    const CODE: u8 = K_XB << 5;
}
/// The flag byte: the `n` bools after it, bit 0 first, each "differs from the type's DEFAULT" (see [`persist!`]).
const K_FLAGS: u8 = 4;
// Lodestone tags the HF step order and migrates older SSB indices in HfMem::load.
const K_HF: u8 = 5;
impl Leaf for HfMem {
    const CODE: u8 = K_HF << 5;
}
/// SND-15: one record byte for the four voice filters (the menu rows are the truth; `K_AUDIO` folds and unfolds
/// them). The entry's `n` is the four bool fields that follow it, so a save reads those and a load writes them;
/// a record with no byte (S6) or a damaged one keeps the stock's rows.
const K_AUDIO: u8 = 7;

const _: () = assert!(cfg!(target_endian = "little"));

/// A type a table can hold, with its [`Field::code`] and element count.
pub(crate) trait Leaf {
    const CODE: u8;
    const N: u8 = 1;
}

macro_rules! leaf {
    ($($t:ty),*) => {$(
        impl Leaf for $t {
            const CODE: u8 = K_BYTES << 5 | core::mem::size_of::<$t>() as u8;
        }
    )*};
}
leaf!(u8, i8, u16, i16, u32, i32);

impl Leaf for bool {
    const CODE: u8 = K_BOOL << 5 | 1;
}

impl Leaf for Option<u16> {
    const CODE: u8 = K_OPT16 << 5 | 2;
}

impl<const N: usize> Leaf for Text<N> {
    const CODE: u8 = {
        assert!(N < 32 && core::mem::size_of::<Text<N>>() == N && core::mem::offset_of!(Text<N>, 0) == 0);
        K_BYTES << 5 | N as u8
    };
}

/// An array: its elements one after another, each loaded on its own (a short record loads the ones it has).
impl<T: Leaf, const N: usize> Leaf for [T; N] {
    const CODE: u8 = {
        // plain bytes or bools only: their stride is their size
        assert!(T::N == 1 && (T::CODE >> 5 == K_BYTES || T::CODE >> 5 == K_BOOL) && N < 256);
        assert!((T::CODE & 31) as usize == core::mem::size_of::<T>());
        T::CODE
    };
    const N: u8 = N as u8;
}

/// A field of `S` at `off`: its type `T` (from the accessor) gives its kind. Type-checked: the accessor names the
/// same field as the offset (`fields!`).
const fn field<S, T: Leaf>(_: fn(&S) -> &T, off: usize) -> Field {
    assert!(off <= u16::MAX as usize);
    Field { off: off as u16, code: T::CODE, n: T::N }
}

/// A bool of the flag byte.
const fn flag<S>(_: fn(&S) -> &bool, off: usize) -> Field {
    assert!(off <= u16::MAX as usize);
    Field { off: off as u16, code: K_BOOL << 5 | 1, n: 1 }
}

/// The table of `persist!`'s three-part form: the fields, the flag byte and its bools, the fields after it.
macro_rules! fields {
    ($t:ty { $($f:ident),* $(,)? } bits { $($b:ident),* $(,)? } then { $($g:ident),* $(,)? } audio { $($a:ident),* $(,)? } tail { $($h:ident),* $(,)? }) => {
        [
            $(field::<$t, _>(|s| &s.$f, core::mem::offset_of!($t, $f)),)*
            Field { off: 0, code: K_FLAGS << 5, n: { let n = [$(stringify!($b)),*].len(); assert!(n <= 8); n as u8 } },
            $(flag::<$t>(|s| &s.$b, core::mem::offset_of!($t, $b)),)*
            $(field::<$t, _>(|s| &s.$g, core::mem::offset_of!($t, $g)),)*
            Field { off: 0, code: K_AUDIO << 5, n: { let n = [$(stringify!($a)),*].len(); n as u8 } },
            $(flag::<$t>(|s| &s.$a, core::mem::offset_of!($t, $a)),)*
            $(field::<$t, _>(|s| &s.$h, core::mem::offset_of!($t, $h)),)*
        ]
    };
}

/// The number of entries `fields!` makes.
macro_rules! fields_len {
    ($t:ty { $($f:ident),* $(,)? } bits { $($b:ident),* $(,)? } then { $($g:ident),* $(,)? } audio { $($a:ident),* $(,)? } tail { $($h:ident),* $(,)? }) => {
        [$(stringify!($f),)* "flags", $(stringify!($b),)* $(stringify!($g),)* "audio", $(stringify!($a),)* $(stringify!($h),)*].len()
    };
}

/// The settings record's table. Read only when the settings are saved or loaded: slow flash.
#[cfg_attr(target_os = "none", link_section = ".slow_rodata")]
static SETTINGS: [Field; settings_fields!(fields_len, Settings)] = settings_fields!(fields, Settings);

/// What `persist!` saves, by `t`: the struct at `base`, its type's DEFAULT at `dflt` (for the flag byte).
///
/// # Safety
/// `t` is the table of the struct `base` and `dflt` point to.
#[inline(always)]
unsafe fn table_save(base: *const u8, dflt: *const u8, t: &[Field], s: &mut dyn Sink) {
    let mut i = 0;
    while i < t.len() {
        let f = t[i];
        let (off, size, n) = (f.off as usize, (f.code & 31) as usize, f.n as usize);
        // SAFETY: the table's offsets and kinds are its struct's fields' (`field`, `offset_of!`)
        unsafe {
            match f.code >> 5 {
                K_HF => (&*base.add(off).cast::<HfMem>()).save(s),
                // SND-15, SND-16: the five menu bools are the truth (each its own field in the table, at its
                // offset); the byte is folded from them, so a save cannot write one the screen's rows disagree
                // with. Bit 4 is the gate.
                K_AUDIO => {
                    let bit = |e: &Field| *(base.add(e.off as usize));
                    let bits = (bit(&t[i + 1]) & 1) | (bit(&t[i + 2]) & 1) << 1 | (bit(&t[i + 3]) & 1) << 2
                        | (bit(&t[i + 4]) & 1) << 3 | (bit(&t[i + 5]) & 1) << 4;
                    s.put(&[bits]);
                    i += n;
                }
                K_POS => (&*base.add(off).cast::<crate::data::Pos>()).save(s),
                K_XB => (&*base.add(off).cast::<XbCfg>()).save(s),
                K_OPT16 => base.add(off).cast::<Option<u16>>().read().save(s),
                K_FLAGS => {
                    let mut v = 0u8;
                    for (j, e) in t[i + 1..i + 1 + n].iter().enumerate() {
                        v |= ((*base.add(e.off as usize) != *dflt.add(e.off as usize)) as u8) << j;
                    }
                    s.put(&[v]);
                    i += n;
                }
                // bytes, and a bool's 0 or 1
                _ => (0..n).for_each(|k| s.put(core::slice::from_raw_parts(base.add(off + k * size), size))),
            }
        }
        i += 1;
    }
}

/// What `persist!` loads, by `t`: each field (each array element) from the bytes it takes; one past the record's
/// end keeps its current value.
///
/// # Safety
/// `t` is the table of the struct `base` and `dflt` point to.
#[inline(always)]
unsafe fn table_load(base: *mut u8, dflt: *const u8, t: &[Field], r: &mut dyn Source) {
    let mut i = 0;
    while i < t.len() {
        let f = t[i];
        let (off, size, n) = (f.off as usize, (f.code & 31) as usize, f.n as usize);
        // SAFETY: the table's offsets and kinds are its struct's fields' (`field`, `offset_of!`); a bool is written
        // 0 or 1 only
        unsafe {
            match f.code >> 5 {
                K_HF => (&mut *base.add(off).cast::<HfMem>()).load(r),
                K_AUDIO => {
                    // SND-15, SND-16: the record's one byte becomes the five menu bools
                    // ([`AudioFilters::from_bits`]); a record with no byte keeps them at the defaults (stock's
                    // filters, the gate off), and a damaged one loads stock's filters with the gate off.
                    let bits = &t[i + 1..i + 1 + n];
                    let mut v = 0u8;
                    let f = r.take(core::slice::from_mut(&mut v)).then(|| ferrite_core::msg::AudioFilters::from_bits(v));
                    for (j, e) in bits.iter().enumerate() {
                        *base.add(e.off as usize) = match f {
                            Some(f) => match j {
                                0 => f.tx_hpf as u8,
                                1 => f.preemph as u8,
                                2 => f.rx_hpf as u8,
                                3 => f.deemph as u8,
                                _ => f.rx_gate as u8,
                            },
                            None => *dflt.add(e.off as usize),
                        };
                    }
                    i += n;
                }
                K_POS => (&mut *base.add(off).cast::<crate::data::Pos>()).load(r),
                K_XB => (&mut *base.add(off).cast::<XbCfg>()).load(r),
                K_OPT16 => {
                    let p = base.add(off).cast::<Option<u16>>();
                    let mut v = p.read();
                    v.load(r);
                    p.write(v);
                }
                K_FLAGS => {
                    let bits = &t[i + 1..i + 1 + n];
                    let mut v = 0u8;
                    for (j, e) in bits.iter().enumerate() {
                        v |= ((*base.add(e.off as usize) != *dflt.add(e.off as usize)) as u8) << j;
                    }
                    v.load(r);
                    for (j, e) in bits.iter().enumerate() {
                        *base.add(e.off as usize) = *dflt.add(e.off as usize) ^ (v >> j & 1);
                    }
                    i += n;
                }
                kind => {
                    let mut b = [0u8; 31];
                    for k in 0..n {
                        if r.take(&mut b[..size]) {
                            if kind == K_BOOL {
                                b[0] = (b[0] != 0) as u8;
                            }
                            core::ptr::copy_nonoverlapping(b.as_ptr(), base.add(off + k * size), size);
                        }
                    }
                }
            }
        }
        i += 1;
    }
}

/// The format of [`App::save_state`]; a reader of a different one keeps the defaults. 2 (decision 333): a slot's
/// zone is 2 bytes; version 1's one byte (255 no zone, 254 the removed Local zone, read as no zone now) still
/// reads, so a settings record copied over from layout 2 by Console's update keeps its slots.
pub const STATE_VERSION: u8 = 2;

impl App {
    /// The App's part of what survives a power cycle: the active slot, watch, Battery Save and each slot (VFO or
    /// channel mode, its VFO, the VFO's settings and band memories, its zone and position, the channel it is
    /// on). The radio-wide [`Settings`] are saved apart, as the boot screen needs them before the App exists.
    pub fn save_state(&self, s: &mut dyn Sink) {
        // The bring-up Cortex-M4 image never writes SPI flash, so drop state serialization there to stay in FLASH.
        if cfg!(all(feature = "bringup", target_os = "none")) {
            return;
        }
        STATE_VERSION.save(s);
        (SLOTS as u8).save(s);
        self.active.save(s);
        self.watch.save(s);
        self.bsave.save(s);
        for (i, sl) in self.slots.iter().enumerate() {
            // A temporary B VFO must not come back after power-on without its receive-only guard.
            let base = if i == crate::tracking::B as usize { self.tracking.preview_base() } else { None };
            let (vfo_mode, vfo, cfg) = match base {
                Some(b) => (sl.vfo_mode && b.vfo_mode(), b.vfo(), b.cfg()),
                None => (sl.vfo_mode, sl.vfo, sl.cfg),
            };
            vfo_mode.save(s);
            vfo.save(s);
            cfg.save(s);
            sl.mem.save(s);
            sl.zone.save(s);
            sl.pos.save(s);
            sl.ch.map(|c| c.num).save(s);
        }
    }

    /// The saved state back, at power on before the first draw. A slot on a channel reads that channel from the
    /// store again (edits not saved to it are gone, as on the radio); a channel that no longer exists leaves the
    /// slot on its VFO. Then the radio gets every slot again.
    pub fn restore_state(&mut self, r: &mut dyn Source, store: &impl ChannelStore) {
        let (mut ver, mut n) = (0u8, 0u8);
        ver.load(r);
        n.load(r);
        if !(1..=STATE_VERSION).contains(&ver) || n as usize != SLOTS {
            return;
        }
        // MODE-6.5: everything App::new queued for the Radio task goes again below; its copies would overflow the
        // queue at power-on and push out the settings that matter (the active slot, the watch set, the APRS slot).
        self.out.q = ferrite_core::cmdq::CmdRing::new();
        self.tracking.clear_preview();
        self.active.load(r);
        self.active %= SLOTS as u8;
        self.watch.load(r);
        self.watch %= 3;
        self.bsave.load(r);
        self.bsave %= 4;
        for sl in &mut self.slots {
            sl.vfo_mode.load(r);
            sl.vfo.load(r);
            sl.cfg.load(r);
            sl.mem.load(r);
            if ver == 1 {
                let mut z = 0u8;
                z.load(r);
                sl.zone = match z {
                    254 | 255 => crate::chan::NO_ZONE, // 254 was the removed Local zone
                    z => z as crate::chan::ZoneId,
                };
            } else {
                sl.zone.load(r);
                if sl.zone == 0xFFFE {
                    sl.zone = crate::chan::NO_ZONE; // the removed Local zone
                }
            }
            sl.pos.load(r);
            let mut num: Option<u16> = None;
            num.load(r);
            sl.ch = None;
            if let Some((c, pos)) = num.and_then(|n| store.by_num(n)) {
                (sl.ch, sl.zone, sl.pos) = (Some(c), c.zone, pos);
            } else {
                sl.vfo_mode = true;
            }
        }
        for s in 0..SLOTS as u8 {
            self.send_slot(s);
        }
        self.out.push(RadioCmd::Active(self.active));
        self.out.push(RadioCmd::Watch(self.watch_mask()));
        self.send_aprs_slot();
        if self.mute != 0 {
            self.send_mute(); // APRS-15.2: C muted in APRS mode
        }
        self.c_settled();
        self.send_radio_settings();
        self.out.push(RadioCmd::BatterySave(crate::level(self.bsave)));
    }
}

/// A byte slice as a [`Source`] (tests, the simulator).
pub struct SliceSource<'a>(pub &'a [u8]);

impl Source for SliceSource<'_> {
    fn take(&mut self, out: &mut [u8]) -> bool {
        if self.0.len() < out.len() {
            return false;
        }
        let (a, b) = self.0.split_at(out.len());
        out.copy_from_slice(a);
        self.0 = b;
        true
    }
}

/// Counts what is saved (sizing a record before writing it).
pub struct Count(pub usize);

impl Sink for Count {
    fn put(&mut self, b: &[u8]) {
        self.0 += b.len();
    }
}

/// Settings and the slots' state from any bytes (ferrite-fuzzkit).
#[cfg(test)]
mod fuzz;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sample::Sample;

    struct Vec2(std::vec::Vec<u8>);
    impl Sink for Vec2 {
        fn put(&mut self, b: &[u8]) {
            self.0.extend_from_slice(b);
        }
    }

    /// A whole record saved by master d16680a7, the last one before the removals (RAD950, the Local zone, ACARS, the
    /// pager): its own encoder wrote it with another value than the default in every field (made by a test that set
    /// the fields below and printed `payload`). 610 bytes: the settings' length (2), the settings (439), the state (169,
    /// of which the last 2 were the RAD950 NMEA offset).
    const MASTER: &[u8; 610] = include_bytes!("persist/before_removals.record");
    const CH: u16 = 11;
    /// Slot A's `narrow` in the state: after the head (5), `vfo_mode` (1), `vfo` (4) and the mode (1).
    const NARROW_A: usize = 5 + 1 + 4 + 1;

    /// A radio updated from master keeps every setting and slot: nothing after a removed field moves.
    #[test]
    fn a_record_from_before_the_removals_loads_whole() {
        let n = u16::from_le_bytes([MASTER[0], MASTER[1]]) as usize;
        let (set, state) = MASTER[2..].split_at(n);
        // Every field by name (no `..`: a field added later has to say what an old record gives it).
        let want_set =
        Settings {
            callsign: Text(*b"W1AW/7\0\0\0\0"),
            owner: [Text(*b"First owner line\0\0\0\0"), Text(*b"Second line\0\0\0\0\0\0\0\0\0"), Text(*b"Third\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0")],
            boot_card: true,
            pon: 100,
            pon_text: Text(*b"Power on text\0\0\0"),
            region: 101,
            extend_tx: true,
            extend_warned: true,
            tz: 102,
            clock: 1,
            clock_gps: false,
            units: 103,
            layout: 104,
            theme: 6,
            favourites: [21, 22, 23, 24, 25, 26, 27, 28, 29],
            theme_hue: 7,
            pin_mode: 105,
            pin: 0x0102_0304,
            pin_len: 106,
            pin_misses: 107,
            pin_wait: 0x0506,
            bt: true,
            cable_port: 2,
            kiss_port: 108,
            same: false,
            pocsag_on: true,
            pocsag_freq: 15_298_750,
            pocsag_cap: 1_234_567,
            pocsag_fast: 109,
            popups: false,
            key_beep: false,
            beep_vol: 110,
            alert_tones: false,
            vox: true,
            vox_level: 111,
            vox_tail: 112,
            mic_gain: 11,
            tx_timeout: 17,
            fm_sleep: 113,
            brightness: 114,
            brightness_night: 115,
            tx_light: false,
            wake_on: 116,
            spare_temp: 117,
            sstv_watch: true,
            fm_freq: 9_870,
            fm_step: 118,
            fm_agc: 9,
            fm_monitor: false,
            setup_done: true,
            home_ch: Some(321),
            xb: XbCfg { side1: 31, side2: 32, power: 33, timeout_10s: 34, hang_ds: 35, flags: 36 },
            hf: HfMem { freq: 1_407_400, mode: 3, step: 2, bw: 37, agc: 38, lna: true, bfo: -390, recent: core::array::from_fn(|i| 700_000 + i as u32), bands: core::array::from_fn(|i| 0x0B00_0000 + i as u32), band_bfo: core::array::from_fn(|i| 41 + i as i8) },
            coord_fmt: 119,
            fixed_on: true,
            fixed: crate::data::Pos { lat: 401_234_567, lon: -754_321_098 },
            fixed_alt: -123,
            same_codes: core::array::from_fn(|i| 42_000 + i as u32),
            scope_bars: 120,
            scope_step: 121,
            scope_dwell: 122,
            scope_trig: 123,
            scope_line: 124,
            scope_wf: true,
            scope_mode: 125,
            spare_colour: true,
            aprs_mode: true,
            predictive: false,
            lpm: 1,
            lpm_below: 40,
            spare_tokens: core::array::from_fn(|i| 200 + i as u8),
            backlight: 126,
            keypad_light: 127,
            leds: 128,
            auto_off: 129,
            auto_lock: 130,
            dtmf_sidetone: false,
            arrival_tone: false,
            show_hidden: true,
            chan_only: true,
            cable_log: true,
            aprs_fixed: true,
            scan_tx: true,
            dual_scan: false,
            tone_level: 131,
            scan_resume: 132,
            scan_prio: 5,
            tail_mode: 133,
            tail_phase: 134,
            end_tone: 135,
            dtmf_ms: 136,
            dtmf_delay: 137,
            cw_id: 138,
            gps: 1,
            gps_rxtx: 139,
            arrival: 140,
            menu_timeout: 141,
            pause_time: 142,
            spare_lock: 143,
            busy_default: true,
            smeter_dbm: true,
            peak_hold: false,
            ch_display: 144,
            scan_down: true,
            scan_return_hit: false,
            msg_vol: 145,
            mcu_fixed: true,
            sq_soft: true,
            mic_v2: true,
            acars_freq_old: 5,
            acars_text_old: true,
            sq_chip_old: true,
            aprs_mute: false,
            dtmf_rx: false,
            aprs_share: 146,
            spare_local: 3,
            sat_min_el: 4,
            sat_doppler: 147,
            remote_keys: true,
            phone_ptt: false,
            decode_log: true,
            tracker: true,
            kiss_via: 148,
            resume_tool: 149,
            roles: true,
            sstv_profile: 3,
            // VOX-15.4: a record from before 0 8 3 2 reads Speaker mic gain's default
            spk_gain: ferrite_core::vox::SPK_DEFAULT,
            // SND-15: this fixture has no audio-filter byte, so it takes the stock's rows.
            snd15_tx_hpf: true,
            snd15_preemph: true,
            snd15_rx_hpf: true,
            snd15_deemph: true,
            // SND-16: the same absent byte leaves the gate at its default, off.
            snd16_rx_gate: false,
            // M15 row 95: a record from before the correction reads no ppm, so the default 0.
            rx_ppm: 0,
        };
        let mut got = Settings::DEFAULT;
        got.mic_v2 = false; // as the store's load_settings: the record carries it
        got.load(&mut SliceSource(set));
        assert_eq!(got, want_set);
        got.sanitize();
        assert_eq!(got, want_set, "no value is out of range, so none fell back to a default");
        let mut v = Vec2(std::vec::Vec::new());
        got.save(&mut v);
        // SND-15's filters are one more byte at the very end: spk_gain then the four voice filters, so an S6 record
        // (which ends at spk_gain) still reads its own bytes and a short one takes stock's rows.
        let mut set2 = std::vec::Vec::from(set);
        set2.push(ferrite_core::vox::SPK_DEFAULT);
        assert_eq!(v.0.len(), set2.len() + 3, "audio filters, the ppm correction and Dual scan: three bytes more");
        assert_eq!(&v.0[..set2.len()], &set2, "saved again byte for byte, the old bytes unchanged");
        assert_eq!(v.0[set2.len()], 0x0F, "audio filters: stock's default appended");
        assert_eq!(v.0[set2.len() + 1], 0, "the absent correction saves as 0");
        assert_eq!(v.0[set2.len() + 2], 0, "Dual scan off in an older record's byte");

        let store = Sample::new();
        let app = || App::new(std::boxed::Box::leak(std::boxed::Box::new(Settings::DEFAULT)), std::boxed::Box::leak(std::boxed::Box::new(crate::screens::alert::AlertInfo::NONE)));
        let (mut a, mut want) = (app(), app());
        for (i, sl) in want.slots.iter_mut().enumerate() {
            let k = i as u32 + 1;
            sl.vfo_mode = i != 1;
            sl.vfo = 14_000_000 + k;
            sl.cfg = SlotCfg { mode: k as u8 + 1, narrow: i == 0, rx_tone: 600 + k as u16, tx_tone: 700 + k as u16, offset: -60_000 - k as i32, power: 10 + k as u8, step: 20 + k as u8, squelch: 30 + k as u8, busy: 40 + k as u8, reverse: i != 1, split: i != 0 };
            sl.mem = core::array::from_fn(|b| 1_000_000 * k + b as u32);
            (sl.zone, sl.pos, sl.ch) = (50 + k as u16, 60 + k as u16, None);
        }
        let (c, pos) = store.by_num(CH).expect("the sample's channel");
        (want.slots[1].ch, want.slots[1].zone, want.slots[1].pos) = (Some(c), c.zone, pos);
        (want.active, want.watch, want.bsave) = (2, 1, 3);
        want.slots[0].cfg.fold_bw(); // VFO-20, on master too: narrow means nothing in mode 2 and loads as off
        a.restore_state(&mut SliceSource(state), &store);
        assert_eq!((a.active, a.watch, a.bsave), (want.active, want.watch, want.bsave));
        for (g, w) in a.slots.iter().zip(&want.slots) {
            assert_eq!((g.vfo_mode, g.vfo, g.cfg, g.mem, g.zone, g.pos, g.ch.map(|c| c.num)), (w.vfo_mode, w.vfo, w.cfg, w.mem, w.zone, w.pos, w.ch.map(|c| c.num)));
        }
        let mut v = Vec2(std::vec::Vec::new());
        a.save_state(&mut v);
        let mut bytes = state[..state.len() - 2].to_vec();
        assert_eq!(bytes[NARROW_A], 1);
        bytes[NARROW_A] = 0; // folded, as above
        assert_eq!(v.0, bytes, "saved again byte for byte, less the RAD950 offset at the very end");
    }

    #[test]
    fn settings_round_trip_and_short_records_keep_defaults() {
        let mut a = crate::sample::settings();
        a.set_callsign(b"ve3abc");
        a.home_ch = Some(11);
        a.hf.bfo = -120;
        let mut v = Vec2(std::vec::Vec::new());
        a.save(&mut v);
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&v.0));
        assert_eq!(a, b);
        // An older, shorter record: what it has loads, the rest stays default.
        let mut c = Settings::DEFAULT;
        c.load(&mut SliceSource(&v.0[..10]));
        assert_eq!(c.callsign, a.callsign);
        assert_eq!(c.hf, Settings::DEFAULT.hf);
    }

    #[test]
    fn old_records_keep_sstv_watch_off() {
        let mut old = Vec2(std::vec::Vec::new());
        Settings::DEFAULT.save(&mut old);
        let mut enabled = Vec2(std::vec::Vec::new());
        Settings { sstv_watch: true, ..Settings::DEFAULT }.save(&mut enabled);
        assert_eq!(enabled.0.len(), old.0.len());
        let shifts: std::vec::Vec<_> = old.0.iter().zip(&enabled.0).filter_map(|(a,b)| (a != b).then_some(a ^ b)).collect();
        assert_eq!(shifts, [1 << 6]);
        let mut set = Settings::DEFAULT;
        set.load(&mut SliceSource(&enabled.0));
        assert!(set.sstv_watch);
        set.load(&mut SliceSource(&old.0));
        assert!(!set.sstv_watch);
    }

    #[test]
    fn phone_ptt_is_the_eighth_flag_bit() {
        let mut old = Vec2(std::vec::Vec::new());
        Settings::DEFAULT.save(&mut old);
        let mut enabled = Vec2(std::vec::Vec::new());
        Settings { phone_ptt: true, ..Settings::DEFAULT }.save(&mut enabled);
        assert_eq!(enabled.0.len(), old.0.len(), "the eighth bit costs no record byte");
        let shifts: std::vec::Vec<_> = old.0.iter().zip(&enabled.0).filter_map(|(a, b)| (a != b).then_some(a ^ b)).collect();
        assert_eq!(shifts, [1 << 7]);
        let mut set = Settings::DEFAULT;
        set.load(&mut SliceSource(&enabled.0));
        assert!(set.phone_ptt);
        set.load(&mut SliceSource(&old.0));
        assert!(!set.phone_ptt);
    }

    #[test]
    fn old_terminal_colour_is_ignored() {
        let expected = Settings { spare_colour: true, ..Settings::DEFAULT };
        let record = saved(&old::Old(expected));
        assert_ne!(record, saved(&Settings::DEFAULT));
        let mut loaded = Settings::DEFAULT;
        loaded.load(&mut SliceSource(&record));
        assert_eq!(loaded, expected);
        assert_eq!(saved(&loaded), record);
    }

    /// KEY-14.5: the byte that held 0 9 1 2's Lock covers (decision 302) stays where it was, so the record keeps
    /// its length; a stored choice loads into the spare and changes nothing (the mode is chosen at each lock).
    #[test]
    fn old_lock_covers_is_ignored() {
        let mut v = Vec2(std::vec::Vec::new());
        Settings::DEFAULT.save(&mut v);
        let at = v.0.len() - AFTER_SPARE + 4; // mic gain, TX timeout, menu timeout, pause time, then it
        for stored in [1, 2] {
            let mut w = v.0.clone();
            w[at] = stored;
            let mut b = Settings::DEFAULT;
            b.load(&mut SliceSource(&w));
            assert_eq!(Settings { spare_lock: 0, ..b }, Settings::DEFAULT);
            let mut x = Vec2(std::vec::Vec::new());
            b.save(&mut x);
            assert_eq!(x.0, w, "saved back as read, the same length");
        }
    }

    /// CHAN-34 (removed in lode-slim-19): the byte that held 0 2 5's Local zone range stays where it was, so a
    /// record from before the removal keeps every later setting (satellite minimum elevation through SSTV
    /// profile) in place; an old range loads into the spare and changes nothing.
    #[test]
    fn old_local_zone_byte_is_ignored() {
        let mut want = Settings::DEFAULT;
        want.sat_min_el = 4; // a value no other field's default shares, to find its byte
        let mut base = Vec2(std::vec::Vec::new());
        Settings::DEFAULT.save(&mut base);
        let mut v = Vec2(std::vec::Vec::new());
        want.save(&mut v);
        let at = (0..v.0.len()).find(|&i| v.0[i] != base.0[i]).expect("sat_min_el is saved");
        assert_eq!(v.0[at], 4);
        assert_eq!(v.0[at - 1], 0, "the spare where the Local zone range was");
        let mut w = v.0.clone();
        w[at - 1] = 3; // 150 km, saved by the firmware that had the Local zone
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&w));
        assert_eq!(Settings { spare_local: 0, ..b }, want);
        let mut x = Vec2(std::vec::Vec::new());
        b.save(&mut x);
        assert_eq!(x.0, w, "saved back as read, the same length");
    }

    /// A settings record written by master's layout (before lode-slim-19 took the Local zone out) loads with every
    /// later setting in its place. The bytes are `Settings::save` from that layout with the Local zone range 3,
    /// satellite minimum elevation 4, decode log, soft squelch and tracker on, and the other later settings set to
    /// distinct values.
    #[test]
    fn record_from_the_layout_with_the_local_zone_keeps_later_settings() {
        const MASTER: &str = concat!(
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
            "00000000000000000000000000000000000000000000000000000e000100000000000000000000000000017e27010001",
            "00ffff000100120a01309e0e000281000000000000000000000000000000000000000000000000000000000000000000",
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
            "000000000000000000000000010000000000000000000000000000000000000000000000000000000000000000000000",
            "0000000000000000010b6400000000000001021400000000000000000000000000000000000000000000000000000000",
            "000005010200000101000100000000000000000000000000000000010502000000641e0002000000001e5e9f02000000",
            "000101020100050300070301010008040301000000000001030000010100030401010101010002030101020304050607",
            "08090501000002"
        );
        let bytes: std::vec::Vec<u8> = (0..MASTER.len() / 2).map(|i| u8::from_str_radix(&MASTER[2 * i..2 * i + 2], 16).unwrap()).collect();
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&bytes));
        assert_eq!(
            (b.sat_min_el, b.decode_log, b.sq_soft, b.tracker, b.kiss_via, b.acars_freq_old, b.resume_tool),
            (4, true, true, true, 1, 2, 3)
        );
        assert_eq!((b.theme_hue, b.sat_doppler, b.peak_hold, b.sstv_profile, b.remote_keys, b.roles), (5, 1, false, 2, false, true));
        assert_eq!(b.favourites, [1, 2, 3, 4, 5, 6, 7, 8, 9]);
    }

    /// A version-2 saved slot that held the removed Local zone (0xFFFE) comes back as no zone.
    #[test]
    fn removed_local_zone_in_a_saved_slot_reads_as_no_zone() {
        let store = Sample::new();
        let leak = || -> &'static mut Settings { std::boxed::Box::leak(std::boxed::Box::new(Settings::DEFAULT)) };
        let alert = || std::boxed::Box::leak(std::boxed::Box::new(crate::screens::alert::AlertInfo::NONE));
        let mut a = App::new(leak(), alert());
        a.slots[0].ch = None;
        a.slots[0].zone = 0xFFFE;
        let mut v = Vec2(std::vec::Vec::new());
        a.save_state(&mut v);
        let mut b = App::new(leak(), alert());
        b.restore_state(&mut SliceSource(&v.0), &store);
        assert_eq!(b.slots[0].zone, crate::chan::NO_ZONE);
    }

    /// Decision 112: the byte that held 0 9 7 4's MCU temperature offset (SBAR-21, withdrawn) stays where it was,
    /// so the record keeps its layout (settings added since come after it: 0 8 3's mic gain); an old offset still
    /// in it loads into the spare and changes nothing.
    #[test]
    fn old_mcu_temp_offset_is_ignored() {
        let mut v = Vec2(std::vec::Vec::new());
        Settings::DEFAULT.save(&mut v);
        let n = v.0.len() - AFTER_SPARE;
        assert_eq!(v.0[n - 1], 0, "the spare");
        v.0[n - 1] = (-5i8) as u8; // an offset of -5 saved by the firmware that had it
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&v.0));
        assert_eq!(Settings { spare_temp: 0, ..b }, Settings::DEFAULT);
    }

    /// The bytes saved after the spare: 0 8 3's mic gain, 0 8 1's timeout, then the eight settings wired in
    /// decision 243 (menu timeout to scan return), 0 7 5 6's message volume, 0 9 9 4's MCU clock (PWR-26.5), 0 9
    /// 5's squelch (SQL-18.3), 0 5 9 6's APRS mute, 0 4 2's DTMF decode, 0 5 9 7's shared VHF (WATCH-17.3),
    /// the satellite list's minimum elevation (SAT-22) and 0 5 9 8's decode log (APRS-56), a byte each; then 0 9 5's squelch again at the end (SQL-18.3, SQL-18.7: the old byte is ignored);
    /// then 0 5 3's Tracker and 0 5 8's KISS port (APRS-29.2, KISS-6.1), 0.9.6's mark (VOX-15.1), 0 4 2 5's speed
    /// (DEC-23), the ACARS frequency (ACARS-3) and the tool to reopen (BOOT-19); then Lodestone's slot roles (0 1 7 5),
    /// then the nine quick-panel favourites, the theme's hue, the satellite Doppler mode and 0 7 3 5's peak hold.
    const FAVOURITE_BYTES: usize = Settings::DEFAULT.favourites.len();
    const THEME_HUE_BYTES: usize = 1;
    const SAT_DOPPLER_BYTES: usize = 1;
    /// 0 7 3 5: the receive meter's peak hold, saved after the satellite Doppler byte.
    const PEAK_HOLD_BYTES: usize = 1;
    const REMOTE_KEYS_BYTES: usize = 1;
    const SSTV_PROFILE_BYTES: usize = 1;
    /// VOX-15.4: 0 8 3 2's Speaker mic gain, one byte after the SSTV profile.
    const SPK_GAIN_BYTES: usize = 1;
    /// SND-15: the four voice filters, one byte after the speaker mic gain.
    const AUDIO_BYTES: usize = 1;
    /// M15 row 95: the receive correction, one byte after the voice filters, the record's last.
    const RX_PPM_BYTES: usize = 1;
    const DUAL_SCAN_BYTES: usize = 1;
    const AFTER_SPARE: usize = 27 + FAVOURITE_BYTES + THEME_HUE_BYTES + SAT_DOPPLER_BYTES + REMOTE_KEYS_BYTES + PEAK_HOLD_BYTES + SSTV_PROFILE_BYTES + SPK_GAIN_BYTES + AUDIO_BYTES + RX_PPM_BYTES + DUAL_SCAN_BYTES;

    /// The field-by-field `persist!` the settings' table replaced (ferrite#470), kept as the reference.
    mod old {
        use super::super::*;

        #[derive(Clone, Copy, Debug, PartialEq)]
        pub struct Old(pub Settings);
        impl core::ops::Deref for Old {
            type Target = Settings;
            fn deref(&self) -> &Settings {
                &self.0
            }
        }
        impl core::ops::DerefMut for Old {
            fn deref_mut(&mut self) -> &mut Settings {
                &mut self.0
            }
        }
        impl Old {
            pub const DEFAULT: Old = Old(Settings::DEFAULT);
        }
        persist!(Old {
            callsign, owner, boot_card, region, extend_tx, extend_warned, tz, clock, clock_gps, units, layout, theme,
            pin_mode, pin, pin_len, pin_misses, pin_wait, bt, same, fm_freq, fm_step, fm_agc, fm_monitor, setup_done,
            home_ch, xb, hf, cable_port, coord_fmt, fixed_on, fixed, fixed_alt, same_codes, scope_bars, scope_step,
            scope_dwell, scope_trig, scope_line, scope_wf, scope_mode, spare_colour,
            aprs_mode, predictive,
            lpm, lpm_below, spare_tokens, backlight, keypad_light, leds, auto_off, auto_lock, dtmf_sidetone, arrival_tone,
        } bits { show_hidden, chan_only, cable_log, aprs_fixed, scan_tx, acars_text_old, sstv_watch, phone_ptt } then { pon, pon_text, tone_level, scan_resume, scan_prio, tail_mode, tail_phase, end_tone, dtmf_ms, dtmf_delay, cw_id, gps, gps_rxtx, arrival, kiss_port, pocsag_on, pocsag_freq, pocsag_cap, popups, key_beep, beep_vol, alert_tones, vox, vox_level, vox_tail, fm_sleep, brightness, brightness_night, tx_light, wake_on, spare_temp, mic_gain, tx_timeout, menu_timeout, pause_time, spare_lock, busy_default, smeter_dbm, ch_display, scan_down, scan_return_hit, msg_vol, mcu_fixed, sq_chip_old, aprs_mute, dtmf_rx, aprs_share, spare_local, sat_min_el, decode_log, sq_soft, tracker, kiss_via, mic_v2, pocsag_fast, acars_freq_old, resume_tool, roles, favourites, theme_hue, sat_doppler, remote_keys, peak_hold, sstv_profile, spk_gain } audio { snd15_tx_hpf, snd15_preemph, snd15_rx_hpf, snd15_deemph, snd16_rx_gate } tail { rx_ppm, dual_scan });
    }

    fn saved(p: &dyn Persist) -> std::vec::Vec<u8> {
        let mut v = Vec2(std::vec::Vec::new());
        p.save(&mut v);
        v.0
    }

    /// ferrite#470: the settings saved and loaded by their table ([`SETTINGS`]) as by the field-by-field code it
    /// replaced: the same bytes saved, and the same settings loaded from every prefix of a record (an older,
    /// shorter one: what it lacks keeps its value), over the defaults and over settings that differ from them
    /// everywhere, from records of the defaults, of changed settings and of arbitrary bytes (bools as `!= 0`).
    #[test]
    fn the_table_saves_and_loads_as_the_fields_did() {
        let mut loaded = Settings::DEFAULT;
        loaded.load(&mut SliceSource(&MASTER[2..441]));
        assert_eq!(saved(&loaded), saved(&old::Old(loaded)));
        let base = saved(&Settings::DEFAULT);
        // every byte changed, then whatever loading that makes of it: settings that differ from the defaults
        let bump: std::vec::Vec<u8> = base.iter().enumerate().map(|(i, b)| b.wrapping_add(1 + (i % 7) as u8)).collect();
        let mut changed = old::Old::DEFAULT;
        changed.load(&mut SliceSource(&bump));
        // arbitrary records: each flag of the flag byte set and clear among them
        let mut seed = 0x2545_F491u32;
        let mut noise = || -> std::vec::Vec<u8> {
            (0..base.len() + 8)
                .map(|_| {
                    seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                    (seed >> 24) as u8
                })
                .collect()
        };
        let noise: std::vec::Vec<std::vec::Vec<u8>> = (0..8).map(|_| noise()).collect();
        let mut sample = crate::sample::settings();
        sample.set_callsign(b"ve3abc");
        for s in [Settings::DEFAULT, changed.0, sample] {
            assert_eq!(saved(&s), saved(&old::Old(s)), "save");
        }
        assert_ne!(changed.0, Settings::DEFAULT);
        for rec in [base.clone(), saved(&changed.0), bump].into_iter().chain(noise) {
            for start in [Settings::DEFAULT, changed.0] {
                for n in 0..=rec.len() {
                    let (mut a, mut b) = (start, old::Old(start));
                    a.load(&mut SliceSource(&rec[..n]));
                    b.load(&mut SliceSource(&rec[..n]));
                    // the legacy record has no eighth flag bit: the new table reads it, the old code cannot
                    a.phone_ptt = b.0.phone_ptt;
                    assert!(a == b.0, "a record cut to {n} bytes loads differently");
                }
            }
        }
    }

    /// The table refactor (Ferrite v0.9.13) lists every field by byte offset. These are the trailing
    /// Lodestone fields the slice names, in the record's order: the nine favourites, the theme's hue, the
    /// satellite Doppler mode, Remote keys, peak hold and the SSTV capture profile. Setting each to a value
    /// no other field's default shares pins their order and the record's length (439 bytes, as the
    /// companion's `SettingsKeep` has it); a table that reorders or drops one moves these bytes.
    #[test]
    fn lodestone_trailing_fields_keep_their_bytes() {
        let want = Settings {
            favourites: [1, 2, 3, 4, 5, 6, 7, 8, 9],
            theme_hue: 7,
            sat_doppler: 5,
            remote_keys: true,
            phone_ptt: false,
            peak_hold: false, // the default is On
            sstv_profile: 3,
            spk_gain: ferrite_core::vox::SPK_DEFAULT,
            // SND-15: one filter off pins the new byte (stock's would be indistinguishable from a default).
            snd15_deemph: false,
            ..Settings::DEFAULT
        };
        let mut v = Vec2(std::vec::Vec::new());
        want.save(&mut v);
        let n = v.0.len();
        assert_eq!(n, 443, "the settings record's length (audio filters, the ppm correction and Dual scan)");
        assert_eq!(
            &v.0[n - 18..],
            &[1, 2, 3, 4, 5, 6, 7, 8, 9, 7, 5, 1, 0, 3, ferrite_core::vox::SPK_DEFAULT, 0b0111, 0, 0],
            "favourites, theme hue, Doppler, Remote keys, peak hold (off), SSTV profile, spk_gain, audio filters, ppm, Dual scan"
        );
        let mut back = Settings::DEFAULT;
        back.load(&mut SliceSource(&v.0));
        assert_eq!(back, want, "round-trips");
    }

    /// SND-16: the gate shares the audio byte (bit 4); the default and every legacy or damaged byte reads it off,
    /// only 0x1F reads it on, and a record truncated by the audio byte keeps the stock's filters with the gate off.
    #[test]
    fn snd_16_gate_bit_keeps_the_record_and_reads_off_for_legacy() {
        let mut s = Settings::DEFAULT;
        assert!(!s.snd16_rx_gate, "the gate defaults off");
        let base = saved(&s);
        assert_eq!(base.len(), 443, "the record keeps its length");
        assert_eq!(base[base.len() - 3], 0x0F, "an SND-15-era default byte");
        s.snd16_rx_gate = true;
        let on = saved(&s);
        assert_eq!(on.len(), 443, "still one byte for the five bools");
        assert_eq!(on[on.len() - 3], 0x1F, "stock's: four filters and the gate");
        let mut back = Settings::DEFAULT;
        back.load(&mut SliceSource(&on));
        assert!(back.snd16_rx_gate, "kept across a save and load");

        // A record from before the audio byte never turns the gate on.
        let mut cut = Settings::DEFAULT;
        cut.load(&mut SliceSource(&on[..on.len() - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES]));
        assert_eq!(
            cut.audio_filters(),
            ferrite_core::msg::AudioFilters { rx_gate: false, ..ferrite_core::msg::AudioFilters::STOCK },
            "truncated by the audio byte"
        );
        for (byte, want) in [
            (0x0F, ferrite_core::msg::AudioFilters { rx_gate: false, ..ferrite_core::msg::AudioFilters::STOCK }),
            (0x1F, ferrite_core::msg::AudioFilters { rx_gate: true, ..ferrite_core::msg::AudioFilters::STOCK }),
            (0x00, ferrite_core::msg::AudioFilters { rx_gate: false, tx_hpf: false, preemph: false, rx_hpf: false, deemph: false }),
            (0x10, ferrite_core::msg::AudioFilters { rx_gate: true, tx_hpf: false, preemph: false, rx_hpf: false, deemph: false }),
            (0xF0, ferrite_core::msg::AudioFilters { rx_gate: false, ..ferrite_core::msg::AudioFilters::STOCK }),
            (0xFF, ferrite_core::msg::AudioFilters { rx_gate: false, ..ferrite_core::msg::AudioFilters::STOCK }),
        ] {
            let mut r = on.clone();
            let n = r.len();
            r[n - 3] = byte;
            let mut got = Settings::DEFAULT;
            got.load(&mut SliceSource(&r));
            assert_eq!(got.audio_filters(), want, "audio byte {byte:#04X}");
        }
    }

    /// M15 row 95: a record written by master 668839b6, before the ppm tail existed, loads whole: every other
    /// setting keeps its value and the correction reads 0. The 441-byte record is this build's save without its
    /// last two bytes (Dual scan and ppm), which is byte for byte what master wrote for the same settings.
    #[test]
    fn a_master_record_without_the_ppm_tail_loads_whole() {
        let mut s = Settings::DEFAULT;
        s.mic_gain = 7;
        s.theme_hue = 9;
        s.snd16_rx_gate = true;
        s.rx_ppm = 33;
        let mut v = Vec2(std::vec::Vec::new());
        s.save(&mut v);
        assert_eq!(v.0.len(), 443, "this build's record carries the ppm byte");
        let master = &v.0[..v.0.len() - 2];
        assert_eq!(master.len(), 441, "master 668839b6's record length");
        let mut got = Settings::DEFAULT;
        got.load(&mut SliceSource(master));
        let mut want = s;
        want.rx_ppm = 0;
        assert_eq!(got, want, "every other setting unchanged, the correction at its default");
        assert_eq!(got.rx_ppm, 0, "an old record reads no correction");
    }

    /// The v0.1.0 settings encoder (commit 4ba3dc9b), kept as a test-only reference. It writes the same field
    /// order as the table, with the three names v0.1.0 used (`acars_text`, `local`, `acars_freq`), no
    /// `sstv_profile` at the end, and `HfMem` field by field with no `HF_STEP_V2` tag: the tag and the SSB step
    /// migration are the current loader's, not the old writer's.
    fn save_legacy_010(s: &Settings, out: &mut dyn Sink) {
        s.callsign.save(out);
        s.owner.save(out);
        s.boot_card.save(out);
        s.region.save(out);
        s.extend_tx.save(out);
        s.extend_warned.save(out);
        s.tz.save(out);
        s.clock.save(out);
        s.clock_gps.save(out);
        s.units.save(out);
        s.layout.save(out);
        s.theme.save(out);
        s.pin_mode.save(out);
        s.pin.save(out);
        s.pin_len.save(out);
        s.pin_misses.save(out);
        s.pin_wait.save(out);
        s.bt.save(out);
        s.same.save(out);
        s.fm_freq.save(out);
        s.fm_step.save(out);
        s.fm_agc.save(out);
        s.fm_monitor.save(out);
        s.setup_done.save(out);
        s.home_ch.save(out);
        s.xb.save(out);
        s.hf.freq.save(out);
        s.hf.mode.save(out);
        s.hf.step.save(out);
        s.hf.bw.save(out);
        s.hf.agc.save(out);
        s.hf.lna.save(out);
        s.hf.bfo.save(out);
        s.hf.recent.save(out);
        s.hf.bands.save(out);
        s.hf.band_bfo.save(out);
        s.cable_port.save(out);
        s.coord_fmt.save(out);
        s.fixed_on.save(out);
        s.fixed.save(out);
        s.fixed_alt.save(out);
        s.same_codes.save(out);
        s.scope_bars.save(out);
        s.scope_step.save(out);
        s.scope_dwell.save(out);
        s.scope_trig.save(out);
        s.scope_line.save(out);
        s.scope_wf.save(out);
        s.scope_mode.save(out);
        s.spare_colour.save(out);
        s.aprs_mode.save(out);
        s.predictive.save(out);
        s.lpm.save(out);
        s.lpm_below.save(out);
        s.spare_tokens.save(out);
        s.backlight.save(out);
        s.keypad_light.save(out);
        s.leds.save(out);
        s.auto_off.save(out);
        s.auto_lock.save(out);
        s.dtmf_sidetone.save(out);
        s.arrival_tone.save(out);
        // The flag byte: show_hidden, chan_only, cable_log, aprs_fixed, scan_tx, acars_text, sstv_watch. Phone PTT
        // (0 9 2 6) is not written: an older record reads it as its default, off.
        let d = Settings::DEFAULT;
        let mut v = 0u8;
        v |= (s.show_hidden != d.show_hidden) as u8;
        v |= ((s.chan_only != d.chan_only) as u8) << 1;
        v |= ((s.cable_log != d.cable_log) as u8) << 2;
        v |= ((s.aprs_fixed != d.aprs_fixed) as u8) << 3;
        v |= ((s.scan_tx != d.scan_tx) as u8) << 4;
        v |= ((s.acars_text_old != d.acars_text_old) as u8) << 5;
        v |= ((s.sstv_watch != d.sstv_watch) as u8) << 6;
        v.save(out);
        s.pon.save(out);
        s.pon_text.save(out);
        s.tone_level.save(out);
        s.scan_resume.save(out);
        s.scan_prio.save(out);
        s.tail_mode.save(out);
        s.tail_phase.save(out);
        s.end_tone.save(out);
        s.dtmf_ms.save(out);
        s.dtmf_delay.save(out);
        s.cw_id.save(out);
        s.gps.save(out);
        s.gps_rxtx.save(out);
        s.arrival.save(out);
        s.kiss_port.save(out);
        s.pocsag_on.save(out);
        s.pocsag_freq.save(out);
        s.pocsag_cap.save(out);
        s.popups.save(out);
        s.key_beep.save(out);
        s.beep_vol.save(out);
        s.alert_tones.save(out);
        s.vox.save(out);
        s.vox_level.save(out);
        s.vox_tail.save(out);
        s.fm_sleep.save(out);
        s.brightness.save(out);
        s.brightness_night.save(out);
        s.tx_light.save(out);
        s.wake_on.save(out);
        s.spare_temp.save(out);
        s.mic_gain.save(out);
        s.tx_timeout.save(out);
        s.menu_timeout.save(out);
        s.pause_time.save(out);
        s.spare_lock.save(out);
        s.busy_default.save(out);
        s.smeter_dbm.save(out);
        s.ch_display.save(out);
        s.scan_down.save(out);
        s.scan_return_hit.save(out);
        s.msg_vol.save(out);
        s.mcu_fixed.save(out);
        s.sq_chip_old.save(out);
        s.aprs_mute.save(out);
        s.dtmf_rx.save(out);
        s.aprs_share.save(out);
        s.spare_local.save(out); // v0.1.0's `local`
        s.sat_min_el.save(out);
        s.decode_log.save(out);
        s.sq_soft.save(out);
        s.tracker.save(out);
        s.kiss_via.save(out);
        s.mic_v2.save(out);
        s.pocsag_fast.save(out);
        s.acars_freq_old.save(out); // v0.1.0's `acars_freq`
        s.resume_tool.save(out);
        s.roles.save(out);
        s.favourites.save(out);
        s.theme_hue.save(out);
        s.sat_doppler.save(out);
        s.remote_keys.save(out);
        s.peak_hold.save(out);
        // No sstv_profile: a v0.1.0 record ends at peak_hold.
    }

    /// A record written by Lodestone 0.1.0 (commit 4ba3dc9b) loads with every field, through the table. The
    /// schema differs from this tree in three names, one appended field and the HF step tag, so the expected
    /// value is the input with the HF migration applied and `sstv_profile` at its default; every other field
    /// must come back exactly as written.
    #[test]
    fn a_v010_record_loads_every_field() {
        use crate::screens::hf::{AM, LSB, SSB_100HZ, USB};
        let mut s = Settings::DEFAULT;
        s.callsign = Text(*b"VE3ABCDEFG");
        s.owner = [Text(*b"AAAAAAAAAAAAAAAAAAAA"), Text(*b"BBBBBBBBBBBBBBBBBBBB"), Text(*b"CCCCCCCCCCCCCCCCCCCC")];
        s.boot_card = true;
        s.region = 1;
        s.extend_tx = true;
        s.extend_warned = true;
        s.tz = 5;
        s.clock = 1;
        s.clock_gps = false;
        s.units = 1;
        s.layout = 2;
        s.theme = 6;
        s.pin_mode = 1;
        s.pin = 0x0102_0304;
        s.pin_len = 4;
        s.pin_misses = 2;
        s.pin_wait = 30;
        s.bt = true;
        s.same = false;
        s.fm_freq = 9_870;
        s.fm_step = 2;
        s.fm_agc = 9;
        s.fm_monitor = false;
        s.setup_done = true;
        s.home_ch = Some(11);
        s.xb = XbCfg { side1: 1, side2: 2, power: 1, timeout_10s: 3, hang_ds: 4, flags: 5 };
        s.hf = HfMem {
            freq: 7_074_000,
            mode: USB,
            step: 2, // legacy index 2 = 100 Hz
            bw: 1,
            agc: 2,
            lna: true,
            bfo: -1_200,
            recent: core::array::from_fn(|i| 700_000 + i as u32),
            bands: {
                let mut b = [0u32; 19];
                // 40 m LSB with legacy step index 2 (100 Hz): migrates.
                b[5] = 707_400 | (u32::from(LSB) << 23) | (2u32 << 26);
                // 31 m AM with step index 2 (9 kHz): must not change.
                b[7] = 958_000 | (u32::from(AM) << 23) | (2u32 << 26);
                b
            },
            band_bfo: {
                let mut b = [0i8; 19];
                b[5] = 3;
                b[7] = -4;
                b
            },
        };
        s.cable_port = 2;
        s.coord_fmt = 2;
        s.fixed_on = true;
        s.fixed = crate::data::Pos { lat: 40_123_456, lon: -75_432_109 };
        s.fixed_alt = -123;
        s.same_codes = core::array::from_fn(|i| 42_000 + i as u32);
        s.scope_bars = 2;
        s.scope_step = 3;
        s.scope_dwell = 4;
        s.scope_trig = 1;
        s.scope_line = 5;
        s.scope_wf = true;
        s.scope_mode = 1;
        s.spare_colour = true;
        s.aprs_mode = true;
        s.predictive = true;
        s.lpm = 1;
        s.lpm_below = 20;
        s.spare_tokens = core::array::from_fn(|_| 7);
        s.backlight = 3;
        s.keypad_light = 1;
        s.leds = 2;
        s.auto_off = 2;
        s.auto_lock = 1;
        s.dtmf_sidetone = true;
        s.arrival_tone = true;
        s.show_hidden = true;
        s.chan_only = true;
        s.cable_log = true;
        s.aprs_fixed = true;
        s.scan_tx = true;
        s.acars_text_old = true;
        s.sstv_watch = true;
        s.pon = 2;
        s.pon_text = Text(*b"PowerOnText12345");
        s.tone_level = 2;
        s.scan_resume = 1;
        s.scan_prio = 3;
        s.tail_mode = 1;
        s.tail_phase = 2;
        s.end_tone = 1;
        s.dtmf_ms = 100;
        s.dtmf_delay = 50;
        s.cw_id = 1;
        s.gps = 2;
        s.gps_rxtx = 2;
        s.arrival = 1;
        s.kiss_port = 1;
        s.pocsag_on = true;
        s.pocsag_freq = 15_298_750;
        s.pocsag_cap = 1_234_567;
        s.popups = false;
        s.key_beep = false;
        s.beep_vol = 3;
        s.alert_tones = false;
        s.vox = true;
        s.vox_level = 6;
        s.vox_tail = 4;
        s.fm_sleep = 1;
        s.brightness = 9;
        s.brightness_night = 4;
        s.tx_light = false;
        s.wake_on = 2;
        s.spare_temp = 9;
        s.mic_gain = 7;
        s.tx_timeout = 17;
        s.menu_timeout = 4;
        s.pause_time = 2;
        s.spare_lock = 3;
        s.busy_default = true;
        s.smeter_dbm = true;
        s.ch_display = 2;
        s.scan_down = true;
        s.scan_return_hit = true;
        s.msg_vol = 3;
        s.mcu_fixed = true;
        s.sq_chip_old = true;
        s.aprs_mute = true;
        s.dtmf_rx = true;
        s.aprs_share = 1;
        s.spare_local = 3;
        s.sat_min_el = 4;
        s.decode_log = true;
        s.sq_soft = true;
        s.tracker = true;
        s.kiss_via = 1;
        s.mic_v2 = true;
        s.pocsag_fast = 1;
        s.acars_freq_old = 5;
        s.resume_tool = 1;
        s.roles = true;
        s.favourites = [1, 2, 3, 4, 5, 6, 7, 8, 9];
        s.theme_hue = 7;
        s.sat_doppler = 5;
        s.remote_keys = true;
        s.peak_hold = false; // the default is On

        let mut bytes = Vec2(std::vec::Vec::new());
        save_legacy_010(&s, &mut bytes);
        // v0.1.0's record is four bytes shorter: it has no sstv_profile, spk_gain, the voice filters or the ppm correction.
        let mut current = Vec2(std::vec::Vec::new());
        s.save(&mut current);
        assert_eq!(current.0.len(), bytes.0.len() + 5, "v0.1.0 has no sstv_profile, spk_gain, voice filters, the ppm correction or Dual scan");

        // The HF migration the current loader applies to a legacy record.
        let mut hf = s.hf;
        hf.step = SSB_100HZ;
        hf.bands[5] ^= 3u32 << 26; // legacy SSB step 2 -> 1
        let mut want = s;
        want.hf = hf;
        want.sstv_profile = Settings::DEFAULT.sstv_profile;

        let mut got = Settings::DEFAULT;
        got.load(&mut SliceSource(&bytes.0));
        assert_eq!(got, want, "every field");
        // The three renamed fields and the appended one, spelled out.
        assert_eq!(got.acars_text_old, s.acars_text_old);
        assert_eq!(got.spare_local, s.spare_local);
        assert_eq!(got.acars_freq_old, s.acars_freq_old);
        assert_eq!(got.sstv_profile, Settings::DEFAULT.sstv_profile);
        assert_eq!(got.hf.step, SSB_100HZ);
        assert_eq!((got.hf.bands[5] >> 26) & 3, u32::from(SSB_100HZ));
        assert_eq!((got.hf.bands[7] >> 26) & 3, 2);
    }

    #[test]
    fn satellite_doppler_round_trip_defaults_for_an_older_record() {
        for sat_doppler in 0..=7 {
            let settings = Settings { sat_doppler, theme_hue: 9, sstv_watch: true, ..Settings::DEFAULT };
            let mut v = Vec2(std::vec::Vec::new());
            settings.save(&mut v);
            let mut current = Settings::DEFAULT;
            current.load(&mut SliceSource(&v.0));
            assert_eq!((current.sat_doppler, current.theme_hue, current.sstv_watch), (sat_doppler, 9, true));
            let mut old = Settings::DEFAULT;
            old.load(&mut SliceSource(&v.0[..v.0.len() - SAT_DOPPLER_BYTES - REMOTE_KEYS_BYTES - PEAK_HOLD_BYTES - SSTV_PROFILE_BYTES - SPK_GAIN_BYTES - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES]));
            assert_eq!((old.sat_doppler, old.theme_hue, old.sstv_watch), (0, 9, true));
        }
    }

    /// M4: the SSTV capture profile (0 4 1) survives a save; a record from before it reads Auto (0).
    #[test]
    fn sstv_profile_round_trips_and_older_records_read_auto() {
        for sstv_profile in 0..=9u8 {
            let settings = Settings { sstv_profile, ..Settings::DEFAULT };
            let mut v = Vec2(std::vec::Vec::new());
            settings.save(&mut v);
            let mut current = Settings::DEFAULT;
            current.load(&mut SliceSource(&v.0));
            assert_eq!(current.sstv_profile, sstv_profile);
            let mut old = Settings::DEFAULT;
            old.load(&mut SliceSource(&v.0[..v.0.len() - SSTV_PROFILE_BYTES - SPK_GAIN_BYTES - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES]));
            assert_eq!(old.sstv_profile, 0);
        }
    }

    #[test]
    fn quick_panel_favourites_survive_save_and_older_records_keep_defaults() {
        let settings = Settings { favourites: [0, 5, 14, 1, 0, 0, 0, 0, 9], ..Settings::DEFAULT };
        let mut bytes = Vec2(std::vec::Vec::new());
        settings.save(&mut bytes);
        let mut fresh = Settings::DEFAULT;
        fresh.load(&mut SliceSource(&bytes.0));
        assert_eq!(fresh.favourites, settings.favourites);
        let mut old = Settings::DEFAULT;
        old.load(&mut SliceSource(
            &bytes.0[..bytes.0.len() - FAVOURITE_BYTES - THEME_HUE_BYTES - SAT_DOPPLER_BYTES - REMOTE_KEYS_BYTES - PEAK_HOLD_BYTES - SSTV_PROFILE_BYTES - SPK_GAIN_BYTES - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES],
        ));
        assert_eq!(old.favourites, Settings::DEFAULT.favourites);
    }

    /// APRS-29.2, KISS-6.1: 0 5 3's Tracker and 0 5 8's KISS port are saved; a record from before them (0.9.5) loads
    /// with Tracker off and the port Bluetooth, so no radio starts beaconing on its own after the update.
    #[test]
    fn tracker_and_kiss_port_round_trip() {
        let a = Settings { tracker: true, kiss_via: 1, ..Settings::DEFAULT };
        let mut v = Vec2(std::vec::Vec::new());
        a.save(&mut v);
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&v.0));
        assert_eq!((b.tracker, b.kiss_via, b.aprs_select()), (true, 1, 1));
        let mut old = Settings::DEFAULT;
        old.load(&mut SliceSource(
            &v.0[..v.0.len() - 7 - FAVOURITE_BYTES - THEME_HUE_BYTES - SAT_DOPPLER_BYTES - REMOTE_KEYS_BYTES - PEAK_HOLD_BYTES - SSTV_PROFILE_BYTES - SPK_GAIN_BYTES - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES],
        )); // 0.9.5's: no Tracker, KISS port, 0.9.6 mark, 0 4 1 4, ACARS frequency, tool, slot roles or peak hold
        assert_eq!((old.tracker, old.kiss_via, old.aprs_select()), (false, 2, 0));
    }

    /// GPS-1.4: a radio keeps the setting it has. 0 6 1's byte is where the old on/off bool was, with Off and On
    /// its 0 and 1 and Auto 2: an old record set to Off reads Off, one set to On reads On, the record's length is
    /// unchanged, and a value out of range reads Auto.
    #[test]
    fn old_gps_on_off_is_kept() {
        use crate::settings::{GPS_AUTO, GPS_OFF, GPS_ON};
        let save = |gps: u8| {
            let mut v = Vec2(std::vec::Vec::new());
            Settings { gps, ..Settings::DEFAULT }.save(&mut v);
            v.0
        };
        let (off, on, auto) = (save(GPS_OFF), save(GPS_ON), save(GPS_AUTO));
        assert_eq!((on.len(), auto.len()), (off.len(), off.len()), "the record's length stays");
        let at = off.iter().zip(&on).position(|(a, b)| a != b).unwrap();
        assert_eq!((off[at], on[at], auto[at]), (false as u8, true as u8, 2), "as the old bool saved Off and On");
        for (rec, want) in [(&off, GPS_OFF), (&on, GPS_ON), (&auto, GPS_AUTO)] {
            let mut b = Settings::DEFAULT;
            b.load(&mut SliceSource(rec));
            assert_eq!(b.gps, want);
        }
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&on[..at]));
        assert_eq!(b.gps, GPS_AUTO, "a record from before the byte: the default, Auto");
        let mut w = on.clone();
        w[at] = 7;
        b.load(&mut SliceSource(&w));
        b.sanitize();
        assert_eq!(b.gps, GPS_AUTO, "out of range: Auto");
    }

    /// A scan priority period past 0 1 3's choices (a damaged record) loads as the default (found by fuzzing).
    #[test]
    fn scan_priority_out_of_range_loads_as_the_default() {
        for (v, want) in [(5u8, 5u8), (6, Settings::DEFAULT.scan_prio), (195, Settings::DEFAULT.scan_prio)] {
            let mut b = Settings { scan_prio: v, ..Settings::DEFAULT };
            b.sanitize();
            assert_eq!(b.scan_prio, want, "{v}");
        }
    }

    /// VOX-15.1 (decision 436): a record from before 0.9.6 (no `mic_v2`, its last byte then; ACARS-3's byte is after it) with Mic gain at the old
    /// default 5 loads with the new default 8; another choice stays; a 0.9.6 record keeps a 5 chosen since.
    #[test]
    fn an_old_records_default_mic_gain_goes_to_9() {
        for (stored, want) in [(5, 8), (7, 7), (1, 1)] {
            let mut a = Settings::DEFAULT;
            a.mic_gain = stored;
            let mut v = Vec2(std::vec::Vec::new());
            a.save(&mut v);
            let mut b = Settings::DEFAULT;
            b.mic_v2 = false; // as the store's loader sets it
            b.load(&mut SliceSource(
                &v.0[..v.0.len() - 5 - FAVOURITE_BYTES - THEME_HUE_BYTES - SAT_DOPPLER_BYTES - REMOTE_KEYS_BYTES - PEAK_HOLD_BYTES - SSTV_PROFILE_BYTES - SPK_GAIN_BYTES - AUDIO_BYTES - RX_PPM_BYTES - DUAL_SCAN_BYTES],
            )); // before `mic_v2`, 0 4 1 4's speed, the ACARS frequency, the resumed tool, slot roles and peak hold
            b.mic_upgrade();
            assert_eq!((b.mic_gain, b.mic_v2), (want, true), "old record at {stored}");
        }
        let mut a = Settings::DEFAULT;
        a.mic_gain = 5;
        let mut v = Vec2(std::vec::Vec::new());
        a.save(&mut v);
        let mut b = Settings::DEFAULT;
        b.mic_v2 = false;
        b.load(&mut SliceSource(&v.0));
        b.mic_upgrade();
        assert_eq!(b.mic_gain, 5, "a 0.9.6 record's 5 is a choice");
    }

    /// VOX-15: a record from before 0 8 3 existed (it ends at the spare) loads with Mic gain at its default, 8.
    #[test]
    fn record_without_mic_gain_loads_the_default() {
        let mut a = Settings::DEFAULT;
        a.mic_gain = 8;
        let mut v = Vec2(std::vec::Vec::new());
        a.save(&mut v);
        let mut b = Settings::DEFAULT;
        b.load(&mut SliceSource(&v.0[..v.0.len() - AFTER_SPARE]));
        assert_eq!((b.mic_gain, b.tx_timeout_s()), (8, 120), "TX-30: an older record's timeout is the default");
        b.load(&mut SliceSource(&v.0));
        assert_eq!(b.mic_gain, 8);
    }

    /// TX-30: the 300 s choice (stored 10) round-trips, and older stored values keep their meaning.
    #[test]
    fn tx_timeout_300s_round_trips_and_old_values_hold() {
        for (stored, secs) in [(1u8, 30u32), (4, 120), (10, 300), (17, 510), (20, 600)] {
            let mut a = Settings::DEFAULT;
            a.tx_timeout = stored;
            let mut v = Vec2(std::vec::Vec::new());
            a.save(&mut v);
            let mut b = Settings::DEFAULT;
            b.load(&mut SliceSource(&v.0));
            assert_eq!((b.tx_timeout, b.tx_timeout_s()), (stored, secs));
        }
        assert_eq!(Settings { tx_timeout: 0, ..Settings::DEFAULT }.tx_timeout_s(), 30, "clamps low");
        assert_eq!(Settings { tx_timeout: 21, ..Settings::DEFAULT }.tx_timeout_s(), 600, "clamps high");
    }

    /// The settings' length, the settings and the slots must fit the store's 1 KB record (ferrite-store
    /// `settings::MAX_PAYLOAD`).
    #[test]
    fn record_fits_the_store() {
        let leak = || -> &'static mut Settings { std::boxed::Box::leak(std::boxed::Box::new(Settings::DEFAULT)) };
        let alert = || std::boxed::Box::leak(std::boxed::Box::new(crate::screens::alert::AlertInfo::NONE));
        let a = App::new(leak(), alert());
        let mut c = Count(2);
        Settings::DEFAULT.save(&mut c);
        a.save_state(&mut c);
        assert!(c.0 <= 1024, "{} bytes", c.0);
    }

    /// The last Active, Watch and AprsSlot the Radio task gets from the power-on burst (None: lost).
    fn boot_cmds(a: &mut App) -> [Option<u8>; 3] {
        let mut got = [None; 3];
        while let Some(c) = a.pop_cmd() {
            match c {
                crate::RadioCmd::Active(x) => got[0] = Some(x),
                crate::RadioCmd::Watch(x) => got[1] = Some(x),
                crate::RadioCmd::AprsSlot(x) => got[2] = Some(x),
                _ => {}
            }
        }
        got
    }

    /// MODE-6.5: the same with APRS mode on and C muted (black, Nov 3, 2026: A stayed active underneath, its
    /// squelch held the watch hop on it and the speaker played it while the cards said C).
    #[test]
    fn app_state_round_trip_aprs_muted() {
        let store = Sample::new();
        let leak = |aprs| -> &'static mut Settings {
            let mut s = Settings::DEFAULT;
            s.aprs_mode = aprs;
            std::boxed::Box::leak(std::boxed::Box::new(s))
        };
        let alert = || std::boxed::Box::leak(std::boxed::Box::new(crate::screens::alert::AlertInfo::NONE));
        let mut a = App::new(leak(true), alert());
        a.set_watch(0);
        a.active = 2;
        a.mute = 0b100;
        let mut v = Vec2(std::vec::Vec::new());
        a.save_state(&mut v);
        let mut b = App::new(leak(true), alert());
        b.restore_state(&mut SliceSource(&v.0), &store);
        assert_eq!(b.active, 2);
        assert!(b.out.q.len() <= 24, "{} waiting: the queue (32) keeps room past the burst", b.out.q.len());
        assert_eq!(boot_cmds(&mut b)[0], Some(2), "MODE-6.5: the saved active slot reaches the Radio task");
    }

    #[test]
    fn temporary_b_recall_preserves_the_original_vfo_state_and_other_slot_edits() {
        use crate::tracking::B;
        let store = Sample::new();
        let fresh = || App::new(crate::tests::set(), crate::tests::alert());
        let mut app = fresh();
        app.set_vfo(B, 14_652_000);
        app.set_vfo_cfg(B, SlotCfg { offset: -60_000, tx_tone: 1000, ..crate::slot::DEFAULT_CFG });
        app.set_channel(B, 1, 1, &store);
        let original = *app.slot(B);
        assert!(original.on_channel());

        assert!(crate::screens::tracking::listen(&mut app, 14_688_000, 885, &store));
        assert!(crate::screens::tracking::listen(&mut app, 14_640_000, 0, &store));
        assert!(app.rx_only(B));
        app.set_vfo(0, 14_655_000);

        let mut record = Vec2(std::vec::Vec::new());
        app.save_state(&mut record);
        let mut boot = fresh();
        boot.restore_state(&mut SliceSource(&record.0), &store);
        assert_eq!(boot.slot(0).freq(), 14_655_000);
        let restored = boot.slot(B);
        assert!(restored.on_channel());
        assert_eq!(restored.vfo, original.vfo);
        assert_eq!(restored.cfg, original.cfg);
        assert_eq!(restored.mem, original.mem);
        assert_eq!(restored.ch.map(|c| c.num), original.ch.map(|c| c.num));

        crate::screens::entry::tune_vfo(&mut app, B, 14_660_000);
        assert!(!app.rx_only(B));
        assert_eq!(app.slot(B).cfg.tx_tone, 1000, "normal tune keeps the original VFO tone");
        let mut record = Vec2(std::vec::Vec::new());
        app.save_state(&mut record);
        boot.restore_state(&mut SliceSource(&record.0), &store);
        assert!(boot.slot(B).vfo_mode);
        assert_eq!(boot.slot(B).freq(), 14_660_000, "explicit normal tune is persisted");
    }

    /// MODE-6.5: the power-on burst, App::new and then the saved state, fits the UI's queue: the Radio task gets the
    /// saved active slot and watch set (until Oct 22, 2026 both were pushed out, and A stayed active underneath).
    #[test]
    fn app_state_round_trip() {
        let store = Sample::new();
        let leak = || -> &'static mut Settings { std::boxed::Box::leak(std::boxed::Box::new(Settings::DEFAULT)) };
        let alert = || std::boxed::Box::leak(std::boxed::Box::new(crate::screens::alert::AlertInfo::NONE));
        let mut a = App::new(leak(), alert());
        a.set_channel(1, 1, 1, &store);
        a.set_watch(2);
        a.slots[0].vfo = 14_652_000;
        a.active = 2;
        let mut v = Vec2(std::vec::Vec::new());
        a.save_state(&mut v);
        let mut b = App::new(leak(), alert());
        b.restore_state(&mut SliceSource(&v.0), &store);
        assert_eq!(b.active, 2);
        assert_eq!(b.watch, 2);
        assert_eq!(boot_cmds(&mut b), [Some(2), Some(0b111), Some(0)], "MODE-6.5: active, watch, APRS slot");
        assert_eq!(boot_cmds(&mut App::new(leak(), alert()))[0], Some(0), "first boot: App::new alone");

        assert_eq!(b.slots[0].vfo, 14_652_000);
        assert_eq!(b.slots[1].ch.map(|c| c.num), a.slots[1].ch.map(|c| c.num));
        assert!(!b.slots[1].vfo_mode);
        // A record of another format leaves everything as it was.
        let mut c = App::new(leak(), alert());
        v.0[0] = 99;
        c.restore_state(&mut SliceSource(&v.0), &store);
        assert_eq!(c.active, 0);
    }

    /// HF-12.2 (ferrite#437): older records saved SSB step index 2 for 100 Hz (and 1 for 50 Hz);
    /// loading an untagged legacy record migrates SSB step 1 and 2 to SSB_100HZ (100 Hz) in both
    /// `hf.step` and `hf.bands`, while new-format records round-trip index 2 as 500 Hz.
    #[test]
    fn hf_ssb_step_migration_preserves_100hz_and_round_trips_500hz() {
        use crate::screens::hf::{AM, LSB, SSB_100HZ, USB};
        let mut legacy_bytes = Vec2(std::vec::Vec::new());
        let legacy = HfMem {
            freq: 707_400,
            mode: USB,
            step: 2, // legacy index 2 = 100 Hz
            bands: {
                let mut b = [0u32; 19];
                // 40 m LSB with legacy step index 2 (100 Hz)
                b[5] = 707_400 | (u32::from(LSB) << 23) | (2u32 << 26);
                // 31 m AM with step index 2 (9 kHz): must not change
                b[7] = 958_000 | (u32::from(AM) << 23) | (2u32 << 26);
                b
            },
            ..HfMem::DEFAULT
        };
        // Write raw pre-0.9.12 bytes (step without the v2 tag bit).
        legacy.freq.save(&mut legacy_bytes);
        legacy.mode.save(&mut legacy_bytes);
        legacy.step.save(&mut legacy_bytes);
        legacy.bw.save(&mut legacy_bytes);
        legacy.agc.save(&mut legacy_bytes);
        legacy.lna.save(&mut legacy_bytes);
        legacy.bfo.save(&mut legacy_bytes);
        legacy.recent.save(&mut legacy_bytes);
        legacy.bands.save(&mut legacy_bytes);
        legacy.band_bfo.save(&mut legacy_bytes);

        let mut loaded = HfMem::DEFAULT;
        loaded.load(&mut SliceSource(&legacy_bytes.0));
        assert_eq!(loaded.step, SSB_100HZ, "legacy SSB step index 2 (100 Hz) migrates to SSB_100HZ");
        assert_eq!((loaded.bands[5] >> 26) & 3, u32::from(SSB_100HZ), "legacy SSB band step migrates to 100 Hz");
        assert_eq!((loaded.bands[7] >> 26) & 3, 2, "legacy AM band step stays index 2");

        // New-format save/load preserves step index 2 (500 Hz) in SSB.
        let mut v2 = Vec2(std::vec::Vec::new());
        let saved = HfMem { freq: 707_400, mode: USB, step: 2, ..HfMem::DEFAULT };
        saved.save(&mut v2);
        let mut round = HfMem::DEFAULT;
        round.load(&mut SliceSource(&v2.0));
        assert_eq!(round.step, 2, "v2 SSB step index 2 (500 Hz) round-trips unchanged");
    }
}
