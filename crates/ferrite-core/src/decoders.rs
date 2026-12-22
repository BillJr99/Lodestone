//! The decoder slot. The radio runs one decoder at a time, so the active one lives in a single static of this
//! enum and every decoder shares its memory: the slot is as large as the largest. FT8/FT4 (uft48) and WSPR
//! (uwspr), about 12.75 KB each, join when their audio path is in (milestone 6); the budget below already holds
//! them.

type Dsc = udsc::Receiver;
type Afsk = uafsk::Demodulator;

/// Audio rate the DSP task feeds the decoders.
pub const RATE_HZ: u32 = 24_000;

/// RAM the slot may take: FT8's or WSPR's footprint.
pub const BUDGET: usize = 13 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
enum BaseKind {
    Off = 0,
    Afsk = 1,
    Dsc = 2,
    Sstv = 3,
}

#[repr(C)]
union BasePayload {
    empty: (),
    afsk: core::mem::ManuallyDrop<core::mem::MaybeUninit<Afsk>>,
    dsc: core::mem::ManuallyDrop<core::mem::MaybeUninit<Dsc>>,
    sstv: core::mem::ManuallyDrop<core::mem::MaybeUninit<usstv::Decoder>>,
}

/// Decoders that share storage inside `BUDGET` via in-place initialization
/// so mode transitions never stage a multi-kilobyte decoder temporary on the stack.
#[repr(C)]
pub struct BaseDecoder {
    kind: BaseKind,
    payload: BasePayload,
}

#[allow(clippy::large_enum_variant)] // the slot is as large as its largest decoder by design
#[repr(u8)]
pub enum Decoder {
    Off = 0,
    /// Standard decoders (AFSK, DSC, SSTV).
    Base(BaseDecoder),
}

/// A screen that takes the slot while it's open, the other decoders waiting (SSTV-1).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Claim {
    None,
    Sstv,
}

/// What a decoder found, handed to the event bus.
pub enum Found<'a> {
    Frame(&'a [u8]),
    /// An FX.25 block, collected but not corrected (APRS-44): too slow for the DSP task, so the APRS task
    /// corrects it ([`uafsk::Fx25Block::decode`]).
    Fx25(&'a uafsk::Fx25Block),
    /// A frame heard but not decoded (APRS-56): its FCS failed on every slicer.
    Miss(&'a uafsk::Miss),
    Call(&'a udsc::Call<'a>),
    /// SSTV-2: a picture started (its VIS code), a line of it, or its end (whole or not).
    SstvStart(u8),
    SstvLine(u16, &'a [u16; usstv::mode::WIDTH]),
    SstvEnd(bool),
}

/// The SSTV decoder's lines, to the slot's caller.
struct SstvOut<'f, F: FnMut(Found) + ?Sized>(&'f mut F);

impl<F: FnMut(Found) + ?Sized> usstv::Sink for SstvOut<'_, F> {
    fn start(&mut self, mode: &'static usstv::Mode) {
        (self.0)(Found::SstvStart(mode.vis));
    }
    fn line(&mut self, y: u16, px: &[u16; usstv::mode::WIDTH]) {
        (self.0)(Found::SstvLine(y, px));
    }
    fn end(&mut self, complete: bool) {
        (self.0)(Found::SstvEnd(complete));
    }
}

impl BaseDecoder {
    pub const fn off() -> Self {
        Self { kind: BaseKind::Off, payload: BasePayload { empty: () } }
    }

    /// Reset a [`BaseDecoder`] slot to `Off` directly in place (zero stack temporary).
    ///
    /// # Safety
    /// `dst` must point to valid, aligned writable storage for `Self`.
    pub unsafe fn init_off_in_place(dst: *mut Self) {
        core::ptr::addr_of_mut!((*dst).kind).write(BaseKind::Off);
    }

    pub fn afsk() -> Self {
        let mut s = Self::off();
        s.init_afsk();
        s
    }

    pub fn dsc() -> Self {
        let mut s = Self::off();
        s.init_dsc();
        s
    }

    pub fn sstv() -> Self {
        let mut s = Self::off();
        s.init_sstv();
        s
    }

    #[inline(never)]
    fn init_afsk(&mut self) {
        self.kind = BaseKind::Off;
        // SAFETY: `self.payload.afsk` is valid writable storage for `Afsk` (`NeedsDrop == false`).
        unsafe {
            <Afsk>::init_in_place(
                core::ptr::addr_of_mut!(self.payload.afsk).cast::<Afsk>(),
                uafsk::fsk::Config::new(RATE_HZ),
            );
        }
        self.kind = BaseKind::Afsk;
    }

    #[inline(never)]
    fn init_dsc(&mut self) {
        self.kind = BaseKind::Off;
        // SAFETY: `self.payload.dsc` is valid writable storage for `Dsc` (`NeedsDrop == false`).
        unsafe {
            <Dsc>::init_in_place(
                core::ptr::addr_of_mut!(self.payload.dsc).cast::<Dsc>(),
                uafsk::fsk::Config::new(RATE_HZ),
            );
        }
        self.kind = BaseKind::Dsc;
    }

    #[inline(never)]
    fn init_sstv(&mut self) {
        self.kind = BaseKind::Off;
        // SAFETY: `self.payload.sstv` is valid writable storage for `usstv::Decoder` (`NeedsDrop == false`).
        unsafe {
            usstv::Decoder::init_in_place(
                core::ptr::addr_of_mut!(self.payload.sstv).cast::<usstv::Decoder>(),
                RATE_HZ,
            );
        }
        self.kind = BaseKind::Sstv;
    }

    /// Which screen has the slot now.
    pub fn claim(&self) -> Claim {
        match self.kind {
            BaseKind::Sstv => Claim::Sstv,
            BaseKind::Off | BaseKind::Afsk | BaseKind::Dsc => Claim::None,
        }
    }

    /// Switch among decoders (`Off`, `Afsk`, `Dsc`, `Sstv`) directly in place.
    #[inline(never)]
    pub fn set(&mut self, claim: Claim, kind: crate::msg::DecoderKind) {
        use crate::msg::DecoderKind;
        self.kind = BaseKind::Off;
        match (claim, kind) {
            (Claim::Sstv, _) => self.init_sstv(),
            (Claim::None, DecoderKind::Afsk) => self.init_afsk(),
            (Claim::None, DecoderKind::Dsc) => self.init_dsc(),
            (Claim::None, DecoderKind::Off) => {}
        }
    }

    /// SSTV-2.5: a mode started by hand (its VIS code; 0 stops the picture being received).
    pub fn sstv_force(&mut self, vis: u8, mut found: impl FnMut(Found)) {
        if self.kind == BaseKind::Sstv {
            // SAFETY: `self.kind == BaseKind::Sstv` guarantees `payload.sstv` is initialized.
            let d = unsafe { (*self.payload.sstv).assume_init_mut() };
            let mut out = SstvOut(&mut found);
            match usstv::Mode::by_vis(vis) {
                Some(m) => d.force(m, &mut out),
                None => d.stop(&mut out),
            }
        }
    }

    /// The AFSK demodulator's carrier detect: 1200-baud data heard now (APRS-56.4); false for the others.
    pub fn busy(&self) -> bool {
        if self.kind == BaseKind::Afsk {
            // SAFETY: `self.kind == BaseKind::Afsk` guarantees `payload.afsk` is initialized.
            unsafe { (*self.payload.afsk).assume_init_ref() }.busy()
        } else {
            false
        }
    }

    #[inline(never)]
    fn push_afsk(&mut self, block: &[i16], found: &mut dyn FnMut(Found)) {
        // SAFETY: caller verified `self.kind == BaseKind::Afsk`.
        let d = unsafe { (*self.payload.afsk).assume_init_mut() };
        block.iter().for_each(|&x| d.push(x, |f| found(Found::Frame(f))));
        // The demodulator's one block buffer: handed over (the DSP task copies it into APRS_RX's slot,
        // which a plain frame's size already sets), then freed for the next tag.
        if let Some(b) = d.pending_fx25() {
            found(Found::Fx25(b));
            d.release_fx25();
        }
        if let Some(m) = d.take_miss() {
            found(Found::Miss(&m)); // a miss's window (32 bits) is longer than a block: one at most
        }
    }

    #[inline(never)]
    fn push_dsc(&mut self, block: &[i16], found: &mut dyn FnMut(Found)) {
        // SAFETY: caller verified `self.kind == BaseKind::Dsc`.
        let d = unsafe { (*self.payload.dsc).assume_init_mut() };
        block.iter().for_each(|&x| d.push(x, |c| found(Found::Call(c))));
    }

    #[inline(never)]
    fn push_sstv(&mut self, block: &[i16], found: &mut dyn FnMut(Found)) {
        // SAFETY: caller verified `self.kind == BaseKind::Sstv`.
        let d = unsafe { (*self.payload.sstv).assume_init_mut() };
        d.feed(block, &mut SstvOut(found));
    }

    /// One block of audio.
    pub fn push(&mut self, block: &[i16], mut found: impl FnMut(Found)) {
        match self.kind {
            BaseKind::Off => {}
            BaseKind::Afsk => self.push_afsk(block, &mut found),
            BaseKind::Dsc => self.push_dsc(block, &mut found),
            BaseKind::Sstv => self.push_sstv(block, &mut found),
        }
    }

    /// Push one block with per-decoder callbacks so static call-graph analysis does not union
    /// unrelated emission paths across mutually exclusive decoders.
    pub fn push_split(
        &mut self,
        block: &[i16],
        on_afsk: &mut dyn FnMut(Found),
        on_dsc: &mut dyn FnMut(Found),
        on_sstv: &mut dyn FnMut(Found),
    ) {
        match self.kind {
            BaseKind::Off => {}
            BaseKind::Afsk => self.push_afsk(block, on_afsk),
            BaseKind::Dsc => self.push_dsc(block, on_dsc),
            BaseKind::Sstv => self.push_sstv(block, on_sstv),
        }
    }
}

impl Decoder {
    pub fn afsk() -> Self {
        Decoder::Base(BaseDecoder::afsk())
    }

    pub fn dsc() -> Self {
        Decoder::Base(BaseDecoder::dsc())
    }

    pub fn sstv() -> Self {
        Decoder::Base(BaseDecoder::sstv())
    }

    /// Which screen has the slot now.
    pub fn claim(&self) -> Claim {
        match self {
            Decoder::Off => Claim::None,
            Decoder::Base(b) => b.claim(),
        }
    }

    /// Puts a new decoder in the slot: SSTV's while its screen has it (SSTV-1), else `kind`. In a frame of its own:
    /// a decoder is built by value, as large as the slot, and built inline in the DSP task's poll it made that frame
    /// 12.9 KB on every poll, on top of what the DSP's interrupt preempts. Black faulted receiving SSTV (the stack ran
    /// into the statics, Nov 17, 2026); here the temporary (9.6 KB for SSTV's) is on the stack only while the slot
    /// changes, not on every block of audio.
    #[inline(never)]
    pub fn set(&mut self, claim: Claim, kind: crate::msg::DecoderKind) {
        use crate::msg::DecoderKind;
        *self = Decoder::Off; // the old one dropped first (nothing of it is kept)
        match (claim, kind) {
            (Claim::None, DecoderKind::Off) => {}
            _ => {
                *self = Decoder::Base(BaseDecoder::off());
                if let Decoder::Base(b) = self {
                    b.set(claim, kind);
                }
            }
        }
    }

    /// SSTV-2.5: a mode started by hand (its VIS code; 0 stops the picture being received).
    pub fn sstv_force(&mut self, vis: u8, found: impl FnMut(Found)) {
        if let Decoder::Base(b) = self {
            b.sstv_force(vis, found);
        }
    }

    /// The AFSK demodulator's carrier detect: 1200-baud data heard now (APRS-56.4); false for the others.
    pub fn busy(&self) -> bool {
        matches!(self, Decoder::Base(b) if b.busy())
    }

    /// One block of audio.
    pub fn push(&mut self, block: &[i16], found: impl FnMut(Found)) {
        match self {
            Decoder::Off => {}
            Decoder::Base(b) => b.push(block, found),
        }
    }
}

const _: () = assert!(core::mem::size_of::<Decoder>() <= BUDGET);
const _: () = assert!(!core::mem::needs_drop::<BaseDecoder>());
const _: () = assert!(
    core::mem::size_of::<BaseDecoder>() + core::mem::size_of::<[[u16; crate::sstv::WIDTH]; 4]>() <= BUDGET
);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slot_size() {
        let n = core::mem::size_of::<Decoder>();
        std::println!("decoder slot: {n} B");
        assert!(n <= BUDGET);
    }

    /// The other slots: Off takes audio and does nothing; DSC and AFSK decode nothing from silence.
    #[test]
    fn other_slots_on_silence() {
        let mut hits = 0;
        for mut d in [Decoder::Off, Decoder::dsc(), Decoder::afsk()] {
            d.push(&[0; 2400], |_| hits += 1);
        }
        assert_eq!(hits, 0);
    }
}
