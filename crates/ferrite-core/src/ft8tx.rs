//! FT8 transmit planning (M16 slice 2a): the sums and the rules, and nothing that keys.
//!
//! FT8 on USB is one constant-strength carrier moved in 6.25 Hz steps, 79 steps of 160 ms. The BK4829 frequency
//! word moves in 10 Hz steps, so the fine steps come from the frozen-tone method already in [`crate::synthfsk`]:
//! tone 1 held constant, its gain (0..=127) moving the carrier, the size set by REG_40. The gain-to-Hz slope is
//! measured on the radio (`synthfsk cal`) and entered by the user; it is never guessed.
//!
//! This module turns the 79 tone numbers, the wanted carrier and that slope into the carrier word and the eight
//! per-level gains, and it holds the whole refusal rule list as one pure function. It touches no register, no PTT
//! and no key-up: the key-up is slice 2b, in the transmit image only.

use crate::freq::{mhz, Freq10};
use crate::txplan::{self, Region};
use core::sync::atomic::{AtomicU32, AtomicU8, Ordering};

/// The tones one FT8 transmission sends.
pub const TONE_COUNT: usize = 79;
/// The tone levels (0..=7), and so the gains a plan carries.
pub const LEVELS: usize = 8;
/// Tone 1's gain field is 0..=127.
pub const MAX_GAIN: u8 = 127;
/// One tone step, in milli-Hz.
pub const TONE_SPACING_MILLI_HZ: u64 = 6_250;
/// The largest error against the ideal tone grid this planner accepts, in milli-Hz (0.5 Hz).
pub const MAX_SPACING_ERROR_MILLI_HZ: u64 = 500;
/// The guard above the carrier that must also be inside the band, in 10 Hz units (50 Hz).
pub const GUARD: Freq10 = 5;
/// A start later than this many milliseconds into the slot is refused. The 79 tones of 160 ms run 12.64 s, so they
/// would still fit if they started up to 2.36 s in, but a receiver that starts late loses sync and the first
/// tones: the real limit is one second.
pub const LATE_START_MS: u32 = 1_000;
/// One tone's duration, milliseconds.
pub const SYMBOL_MS: u32 = 160;

/// Why an FT8 transmission is refused. The band cases come from [`txplan`]; the rest are this slice's own rules.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Refusal {
    /// The build has no transmit code at all.
    NotTxImage,
    /// The FT8 transmit setting is off (its default).
    SettingOff,
    /// No slope has been measured and entered on this radio.
    SlopeUnset,
    /// The carrier, or the carrier plus the guard, is outside what [`txplan`] allows.
    OutOfBand,
    /// FT8 is a data emission: the carrier and the carrier plus [`GUARD`] must both sit in one of the region's data
    /// segments. In the US that is 47 CFR 97.305(c); every region other than the US is refused here.
    NotDataSegment,
    /// Busy lockout: the channel is in use.
    Busy,
    /// The radio is PIN locked.
    PinLocked,
    /// Console is connected over the cable: the radio's own PTT does not key.
    Cat,
    /// Remote keys are on: the radio is keyed from elsewhere.
    Remote,
    /// Dry TX is on. It keeps its own meaning (the PA drive held at 0), so it is not an FT8 transmit.
    DryRun,
    /// The start is too late in the slot for the 79 tones.
    LateStart,
    /// Another transmission already holds the transmit path. The owner supplies this flag, as
    /// [`crate::ssbtx::Ssb::check`] does; the executor refuses before any action.
    InProgress,
    /// A tone is not 0..=7.
    BadTone,
    /// No carrier word puts all eight gains in 0..=127.
    GainRange,
    /// Even the best carrier word leaves a spacing error over [`MAX_SPACING_ERROR_MILLI_HZ`].
    Spacing,
}

/// The US data segments for the bands [`txplan`] knows, in 10 Hz units: 47 CFR § 97.305(c), read at eCFR on
/// 2026-12-24 (title 47, part 97, section 97.305(c)). Each pair is `(low, high)`, low included and high excluded,
/// the same half-open rule [`txplan::check`] uses. FT8 is a data emission, so the carrier and the carrier plus
/// [`GUARD`] must both sit in one of these.
static US_DATA_SEGMENTS: [(Freq10, Freq10); 8] = [
    (mhz(18) + 6_800, mhz(18) + 11_000),  // 17 m: 18.068-18.110 MHz, RTTY and data.
    (mhz(21), mhz(21) + 20_000),          // 15 m: 21.000-21.200 MHz, RTTY and data.
    (mhz(24) + 89_000, mhz(24) + 93_000), // 12 m: 24.890-24.930 MHz, RTTY and data.
    (mhz(28), mhz(28) + 30_000),          // 10 m: 28.000-28.300 MHz, RTTY and data (28.300 up is phone).
    (mhz(50) + 10_000, mhz(54)),          // 6 m: 50.100-54.000 MHz, data (50.000-50.100 is CW and beacon).
    (mhz(144) + 10_000, mhz(148)),        // 2 m: 144.100-148.000 MHz, data (144.000-144.100 is CW).
    (mhz(222), mhz(225)),                 // 1.25 m: 222.000-225.000 MHz, RTTY and data.
    (mhz(420), mhz(450)),                 // 70 cm: 420.000-450.000 MHz, the whole band is data.
];

/// Whether `word` sits in one of the US data segments ([`US_DATA_SEGMENTS`]). A region other than the US is
/// always refused: this table is US law, and the other regions' data segments are not in this build.
pub fn us_data_ok(region: Region, word: Freq10) -> bool {
    region == Region::Us && US_DATA_SEGMENTS.iter().any(|&(lo, hi)| lo <= word && word < hi)
}


/// What the planner needs to know about the radio and the slot. Nothing here is a register or a hardware path.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Context {
    /// The build has transmit code.
    pub tx_image: bool,
    /// The FT8 transmit setting. Default off.
    pub enabled: bool,
    /// Busy lockout is on for the slot and its squelch is open.
    pub busy: bool,
    /// The radio is PIN locked.
    pub pin_locked: bool,
    /// Console is connected over the cable.
    pub cat: bool,
    /// Remote keys are on.
    pub remote: bool,
    /// Dry TX is on.
    pub dry_run: bool,
    /// The region whose band plan applies.
    pub region: Region,
    /// Extend TX is on.
    pub extend: bool,
}

impl Default for Context {
    fn default() -> Self {
        Context {
            tx_image: false,
            enabled: false,
            busy: false,
            pin_locked: false,
            cat: false,
            remote: false,
            dry_run: false,
            region: Region::Us,
            extend: false,
        }
    }
}

/// One planned transmission: the 79 tones, the wanted carrier and the measured slope.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Req<'a> {
    /// The 79 tone numbers, each 0..=7.
    pub tones: &'a [u8; TONE_COUNT],
    /// The wanted carrier (tone 0), in 10 Hz units.
    pub offset: Freq10,
    /// The measured slope, milli-Hz per gain step. 0 means not set.
    pub slope_milli_hz: u32,
    /// The start time into the slot, milliseconds.
    pub start_ms: u32,
    /// The radio and slot state.
    pub ctx: Context,
}

/// The request the Companion sent (M16 slice 3), published for the Radio task. The 79 tones and the parameters
/// are plain atomics; [`GEN`](self::GEN) is released last, so a reader that sees its generation reads the fields
/// the writer wrote. A newer request bumps the generation, so a command that waited too long on the queue is
/// dropped ([`take`]) rather than sending the wrong tones.
pub static TONES: [AtomicU8; TONE_COUNT] = [const { AtomicU8::new(0) }; TONE_COUNT];
pub static OFFSET: AtomicU32 = AtomicU32::new(0);
pub static SLOPE: AtomicU32 = AtomicU32::new(0);
pub static START: AtomicU32 = AtomicU32::new(0);
/// The region as an index into [`Region::ALL`], as [`crate::txplan`] carries it. `u8::MAX` until a request
/// publishes one, so an unpublished request is unknown and refused, never the US by accident.
pub static REGION: AtomicU32 = AtomicU32::new(u8::MAX as u32);
pub static GEN: AtomicU32 = AtomicU32::new(0);

/// Publish one request and return its generation: the fields first, then the generation release.
pub fn publish(tones: &[u8; TONE_COUNT], offset: Freq10, slope_milli_hz: u32, start_ms: u32, region: u8) -> u32 {
    for (i, &t) in tones.iter().enumerate() {
        TONES[i].store(t, Ordering::Relaxed);
    }
    OFFSET.store(offset, Ordering::Relaxed);
    SLOPE.store(slope_milli_hz, Ordering::Relaxed);
    START.store(start_ms, Ordering::Relaxed);
    REGION.store(u32::from(region), Ordering::Relaxed);
    GEN.fetch_add(1, Ordering::Release).wrapping_add(1)
}

/// The region a request's index names, or `None` when it is outside [`Region::ALL`]: the planner then refuses
/// rather than assume a default.
pub fn region_of(index: u8) -> Option<Region> {
    Region::ALL.get(index as usize).copied()
}

/// The published request as plain data, if its generation is still `gen`.
pub struct Published {
    pub tones: [u8; TONE_COUNT],
    pub offset: Freq10,
    pub slope_milli_hz: u32,
    pub start_ms: u32,
    /// The region as an index into [`Region::ALL`].
    pub region: u8,
}

/// Read the published request when its generation is `gen`; `None` when a newer request has replaced it.
pub fn take(gen: u32) -> Option<Published> {
    if GEN.load(Ordering::Acquire) != gen {
        return None;
    }
    let mut tones = [0u8; TONE_COUNT];
    for (i, t) in tones.iter_mut().enumerate() {
        *t = TONES[i].load(Ordering::Relaxed);
    }
    Some(Published {
        tones,
        offset: OFFSET.load(Ordering::Relaxed),
        slope_milli_hz: SLOPE.load(Ordering::Relaxed),
        start_ms: START.load(Ordering::Relaxed),
        region: REGION.load(Ordering::Relaxed) as u8,
    })
}

/// The plan: the carrier word and the eight gains, with the worst error against the ideal tone grid.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Plan {
    /// The BK4829 frequency word (10 Hz units).
    pub carrier_word: Freq10,
    /// The gain for each tone level 0..=7.
    pub gains: [u8; LEVELS],
    /// The worst error against the ideal grid, milli-Hz.
    pub worst_error_milli_hz: u64,
}

impl Plan {
    /// The gain for a tone level, if it is 0..=7.
    pub const fn gain(&self, tone: u8) -> Option<u8> {
        if tone as usize >= LEVELS {
            None
        } else {
            Some(self.gains[tone as usize])
        }
    }
}

/// The whole refusal rule list, in order. `None` means the transmission may be planned.
pub fn refusal(ctx: &Context, offset: Freq10, slope_milli_hz: u32, start_ms: u32) -> Option<Refusal> {
    if !ctx.tx_image {
        return Some(Refusal::NotTxImage);
    }
    if !ctx.enabled {
        return Some(Refusal::SettingOff);
    }
    if slope_milli_hz == 0 {
        return Some(Refusal::SlopeUnset);
    }
    if txplan::check(offset, ctx.region, ctx.extend).is_err() {
        return Some(Refusal::OutOfBand);
    }
    if txplan::check(offset.saturating_add(GUARD), ctx.region, ctx.extend).is_err() {
        return Some(Refusal::OutOfBand);
    }
    if !(us_data_ok(ctx.region, offset) && us_data_ok(ctx.region, offset.saturating_add(GUARD))) {
        return Some(Refusal::NotDataSegment);
    }
    if ctx.busy {
        return Some(Refusal::Busy);
    }
    if ctx.pin_locked {
        return Some(Refusal::PinLocked);
    }
    if ctx.cat {
        return Some(Refusal::Cat);
    }
    if ctx.remote {
        return Some(Refusal::Remote);
    }
    if ctx.dry_run {
        return Some(Refusal::DryRun);
    }
    if start_ms > LATE_START_MS {
        return Some(Refusal::LateStart);
    }
    None
}

/// Plans one transmission. The refusal rules run first, then the carrier word and gains.
pub fn plan(req: &Req) -> Result<Plan, Refusal> {
    if let Some(refusal) = refusal(&req.ctx, req.offset, req.slope_milli_hz, req.start_ms) {
        return Err(refusal);
    }
    if req.tones.iter().any(|&tone| tone as usize >= LEVELS) {
        return Err(Refusal::BadTone);
    }

    let base = req.offset as i64;
    let mut best: Option<Plan> = None;
    for delta in -200i64..=200 {
        let carrier_word = (base + delta).max(0) as Freq10;
        if txplan::check(carrier_word, req.ctx.region, req.ctx.extend).is_err() {
            continue;
        }
        if txplan::check(carrier_word.saturating_add(GUARD), req.ctx.region, req.ctx.extend).is_err() {
            continue;
        }
        if !(us_data_ok(req.ctx.region, carrier_word)
            && us_data_ok(req.ctx.region, carrier_word.saturating_add(GUARD)))
        {
            continue;
        }
        if let Some(candidate) = build(carrier_word, req.offset, req.slope_milli_hz) {
            if best.as_ref().is_none_or(|b| candidate.worst_error_milli_hz < b.worst_error_milli_hz) {
                best = Some(candidate);
            }
        }
    }

    let best = best.ok_or(Refusal::GainRange)?;
    if best.worst_error_milli_hz > MAX_SPACING_ERROR_MILLI_HZ {
        return Err(Refusal::Spacing);
    }
    Ok(best)
}

/// The best gains for one carrier word, or `None` when a level's gain falls outside 0..=127.
fn build(carrier_word: Freq10, offset: Freq10, slope_milli_hz: u32) -> Option<Plan> {
    let carrier_milli = carrier_word as u64 * 10_000;
    let offset_milli = offset as u64 * 10_000;
    let mut gains = [0u8; LEVELS];
    let mut worst = 0u64;
    for (level, slot) in gains.iter_mut().enumerate() {
        let ideal = offset_milli + level as u64 * TONE_SPACING_MILLI_HZ;
        let delta = ideal as i64 - carrier_milli as i64;
        let gain = div_round(delta, i64::from(slope_milli_hz));
        if gain < 0 || gain > i64::from(MAX_GAIN) {
            return None;
        }
        *slot = gain as u8;
        worst = worst.max((gain * i64::from(slope_milli_hz) - delta).unsigned_abs());
    }
    Some(Plan { carrier_word, gains, worst_error_milli_hz: worst })
}

/// `num / den` rounded to nearest, away from zero on a tie.
fn div_round(num: i64, den: i64) -> i64 {
    if num >= 0 {
        (num + den / 2) / den
    } else {
        -((-num + den / 2) / den)
    }
}

/// The tone at `now_ms` for a transmission that started at `start_ms`. `None` before the start and after tone 79:
/// the run stops after the last tone and never repeats.
pub fn tone_at(tones: &[u8; TONE_COUNT], start_ms: u32, now_ms: u32) -> Option<u8> {
    if now_ms < start_ms {
        return None;
    }
    let index = (now_ms - start_ms) / SYMBOL_MS;
    tones.get(index as usize).copied()
}

/// A plan for tests and callers that want the whole slot: the tone at each symbol and its gain.
pub fn slot(plan: &Plan, tones: &[u8; TONE_COUNT], start_ms: u32) -> [Option<u8>; TONE_COUNT] {
    let mut out = [None; TONE_COUNT];
    for (index, slot) in out.iter_mut().enumerate() {
        *slot = tone_at(tones, start_ms, start_ms + index as u32 * SYMBOL_MS)
            .and_then(|t| plan.gain(t));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::freq::mhz;

    /// The US 10 m band's bottom edge.
    const TEST_OFFSET: Freq10 = mhz(28);

    fn ok_ctx() -> Context {
        Context { tx_image: true, enabled: true, ..Context::default() }
    }

    fn req(tones: &[u8; TONE_COUNT], offset: Freq10, slope_milli_hz: u32, ctx: Context) -> Req<'_> {
        Req { tones, offset, slope_milli_hz, start_ms: 0, ctx }
    }

    fn tones(s: &str) -> [u8; TONE_COUNT] {
        let mut t = [0u8; TONE_COUNT];
        for (i, c) in s.chars().enumerate() {
            t[i] = c.to_digit(10).expect("tone digit") as u8;
        }
        t
    }

    /// The tone tables the Companion encoder pins (Ft8EncoderTest's known list), planned here: the carrier word
    /// and the eight gains come out in range and within the spacing limit.
    #[test]
    fn known_tone_tables_plan() {
        let tables = [
            "3140652000000001006774623106034423003140652734564663621004325777226765323140652",
            "3140652037773660505476704617461433313140652437277063756711347142416442043140652",
            "3140652032247523506774623127463520143140652717665217350323557440475530713140652",
            "3140652111430500374705657652164015643140652704613212654236351716653462753140652",
        ];
        for table in tables {
            let t = tones(table);
            let p = plan(&req(&t, TEST_OFFSET, 500, ok_ctx())).expect("plan");
            assert!(p.gains.iter().all(|&g| g <= MAX_GAIN));
            assert!(p.worst_error_milli_hz <= MAX_SPACING_ERROR_MILLI_HZ);
            assert_eq!(p.carrier_word, TEST_OFFSET, "the carrier word is the offset at 10 Hz steps");
            // every level's gain reproduces its ideal frequency within the limit
            for (level, &gain) in p.gains.iter().enumerate() {
                let ideal = TEST_OFFSET as u64 * 10_000 + level as u64 * TONE_SPACING_MILLI_HZ;
                let actual = p.carrier_word as u64 * 10_000 + gain as u64 * 500;
                assert!((actual as i64 - ideal as i64).unsigned_abs() <= MAX_SPACING_ERROR_MILLI_HZ);
            }
        }
    }

    /// The slope has to be coarse enough that eight levels fit in 0..=127 and fine enough that the rounding error
    /// stays under 0.5 Hz. 0.2 Hz per step cannot span 43.75 Hz; 2 Hz per step rounds too coarsely.
    #[test]
    fn slope_range() {
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        assert_eq!(plan(&req(&t, TEST_OFFSET, 200, ok_ctx())), Err(Refusal::GainRange));
        assert_eq!(plan(&req(&t, TEST_OFFSET, 300, ok_ctx())), Err(Refusal::GainRange));
        assert_eq!(plan(&req(&t, TEST_OFFSET, 2000, ok_ctx())), Err(Refusal::Spacing));
        for slope in [350, 500, 1000] {
            let p = plan(&req(&t, TEST_OFFSET, slope, ok_ctx())).unwrap();
            assert!(p.worst_error_milli_hz <= MAX_SPACING_ERROR_MILLI_HZ, "{slope}");
        }
    }

    /// Every refusal alone: one context that passes everything, then one field flipped at a time.
    #[test]
    fn every_refusal_alone() {
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        let good = req(&t, TEST_OFFSET, 500, ok_ctx());
        assert_eq!(refusal(&good.ctx, good.offset, good.slope_milli_hz, 0), None);
        assert_eq!(refusal(&Context { tx_image: false, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::NotTxImage));
        assert_eq!(refusal(&Context { enabled: false, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::SettingOff));
        assert_eq!(refusal(&ok_ctx(), TEST_OFFSET, 0, 0), Some(Refusal::SlopeUnset));
        assert_eq!(refusal(&ok_ctx(), mhz(28) - 1, 500, 0), Some(Refusal::OutOfBand), "below 10 m");
        assert_eq!(refusal(&ok_ctx(), mhz(29) + 69_995, 500, 0), Some(Refusal::OutOfBand), "29.69995 + 50 Hz is past 29.7");
        assert_eq!(refusal(&ok_ctx(), mhz(28) + 40_000, 500, 0), Some(Refusal::NotDataSegment), "28.4 is phone");
        assert_eq!(refusal(&Context { region: Region::Canada, ..ok_ctx() }, TEST_OFFSET, 500, 0),
            Some(Refusal::NotDataSegment), "only the US has data segments here");
        assert_eq!(refusal(&Context { busy: true, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::Busy));
        assert_eq!(refusal(&Context { pin_locked: true, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::PinLocked));
        assert_eq!(refusal(&Context { cat: true, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::Cat));
        assert_eq!(refusal(&Context { remote: true, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::Remote));
        assert_eq!(refusal(&Context { dry_run: true, ..ok_ctx() }, TEST_OFFSET, 500, 0), Some(Refusal::DryRun));
        assert_eq!(refusal(&ok_ctx(), TEST_OFFSET, 500, 1_001), Some(Refusal::LateStart));
        assert_eq!(plan(&req(&t, TEST_OFFSET, 500, ok_ctx())).map(|_| ()), Ok(()));
        assert_eq!(refusal(&ok_ctx(), TEST_OFFSET, 500, 1_000), None, "1.0 s is the last allowed start");
    }

    /// The band edges are data-segment edges now: FT8 is a data emission, so the carrier and the carrier plus the
    /// guard must both sit in a US data segment. The 10 m data segment is 28.000 to 28.300 MHz, so 29.6 MHz is
    /// refused; Extend TX opens the hardware window but does not widen the segments.
    #[test]
    fn band_edges() {
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        assert!(plan(&req(&t, TEST_OFFSET, 500, ok_ctx())).is_ok(), "28.000 is the data bottom");
        assert!(plan(&req(&t, mhz(28) + 29_994, 500, ok_ctx())).is_ok(), "28.29994 + 50 Hz is inside");
        assert_eq!(refusal(&ok_ctx(), mhz(28) + 29_995, 500, 0), Some(Refusal::NotDataSegment), "28.29995 + 50 Hz is past 28.300");
        assert_eq!(refusal(&ok_ctx(), mhz(28) + 30_000, 500, 0), Some(Refusal::NotDataSegment), "28.300 is phone");
        assert_eq!(refusal(&ok_ctx(), mhz(29) + 60_000, 500, 0), Some(Refusal::NotDataSegment), "29.600 is phone");
        assert_eq!(refusal(&Context { extend: true, ..ok_ctx() }, mhz(29) + 69_990, 500, 0),
            Some(Refusal::NotDataSegment), "Extend TX opens 18-64 MHz but not the data segments");
        assert_eq!(refusal(&ok_ctx(), TEST_OFFSET - 1, 500, 0), Some(Refusal::OutOfBand), "below 10 m");
    }

    /// Every US data segment: the bottom edge is in, 10 Hz below it is out, the top edge is out (half-open) and
    /// 10 Hz below the top is in. A region other than the US is always refused.
    #[test]
    fn us_data_segments_edges() {
        for &(lo, hi) in US_DATA_SEGMENTS.iter() {
            assert!(us_data_ok(Region::Us, lo), "bottom edge {lo} is in");
            assert!(!us_data_ok(Region::Us, hi), "top edge {hi} is out");
            assert!(!us_data_ok(Region::Us, lo - 1), "10 Hz below {lo} is out");
            assert!(us_data_ok(Region::Us, hi - 1), "10 Hz below the top is in");
        }
        for r in [Region::Canada, Region::Uk, Region::Europe, Region::Australia, Region::NewZealand, Region::Japan, Region::Other] {
            assert!(!us_data_ok(r, mhz(28)), "{r:?} is refused");
        }
    }

    /// A tone that is not 0..=7 is refused, and a start after 1.0 s is refused.
    #[test]
    fn bad_tone_and_late_start() {
        let mut t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        t[0] = 8;
        assert_eq!(plan(&req(&t, TEST_OFFSET, 500, ok_ctx())), Err(Refusal::BadTone));
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        let late = Req { start_ms: 1_001, ..req(&t, TEST_OFFSET, 500, ok_ctx()) };
        assert_eq!(plan(&late), Err(Refusal::LateStart));
    }

    /// The tone at time t: one tone per 160 ms, the run stops after tone 79 and never repeats.
    #[test]
    fn tone_at_walks_the_slot() {
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        assert_eq!(tone_at(&t, 0, 0), Some(3));
        assert_eq!(tone_at(&t, 0, 159), Some(3));
        assert_eq!(tone_at(&t, 0, 160), Some(1));
        assert_eq!(tone_at(&t, 0, 319), Some(1));
        assert_eq!(tone_at(&t, 0, 320), Some(4));
        let last = t[TONE_COUNT - 1];
        assert_eq!(tone_at(&t, 0, (TONE_COUNT as u32 - 1) * SYMBOL_MS), Some(last));
        assert_eq!(tone_at(&t, 0, TONE_COUNT as u32 * SYMBOL_MS), None, "stops after tone 79");
        assert_eq!(tone_at(&t, 0, 15_000), None, "never repeats");
        assert_eq!(tone_at(&t, 1_000, 999), None, "before the start");
        assert_eq!(tone_at(&t, 1_000, 1_000), Some(3));
    }

    /// The slot helper pairs every symbol with its gain.
    #[test]
    fn slot_pairs_tone_and_gain() {
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        let p = plan(&req(&t, TEST_OFFSET, 500, ok_ctx())).unwrap();
        let s = slot(&p, &t, 0);
        assert_eq!(s[0], Some(p.gains[t[0] as usize]));
        assert_eq!(s[1], Some(p.gains[t[1] as usize]));
        assert_eq!(s[TONE_COUNT - 1], Some(p.gains[t[TONE_COUNT - 1] as usize]));
    }

    /// M1: an unknown region index is `None`, so the firmware refuses instead of assuming the US. The published
    /// default is `u8::MAX`, not 0.
    #[test]
    fn an_unknown_region_is_refused() {
        assert_eq!(region_of(0), Some(Region::Us));
        assert_eq!(region_of(Region::ALL.len() as u8), None, "one past the last region");
        assert_eq!(region_of(u8::MAX), None);
        let t = tones("3140652000000001006774623106034423003140652734564663621004325777226765323140652");
        let gen = publish(&t, TEST_OFFSET, 500, 0, u8::MAX);
        let p = take(gen).expect("the request");
        assert_eq!(p.region, u8::MAX);
        assert_eq!(region_of(p.region), None, "the unknown region is refused");
    }
}
