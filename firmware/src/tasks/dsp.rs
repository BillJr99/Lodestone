//! DSP: audio from ADC1 (PA2, the BK4829s' EARO) through the 4:1 step into the one decoder slot, and AFSK out
//! of DAC1 (APRS-1, APRS-14; roadmap 2f, 5b, 5c). Runs on its own interrupt executor, above the Radio task's (decision 357).
//!
//! - **Receive:** while a decoder runs, the capture runs ([`hal::audio`]); each 8 ms half goes through
//!   [`Decim`] to the slot. An AFSK frame with a good CRC goes to the UI task's APRS task through [`APRS_RX`], a
//!   nothing else goes to the UI task from here.
//! - **One slot, two wanting it (DEC-18):** the APRS task asks for AFSK, the UI task for the pager decoder; APRS
//!   comes first (APRS mode gives it slot C), the pagers get the slot whenever APRS doesn't want it. Background
//!   jobs on watched slots (roadmap 6f) will share it more finely.
//! - **Transmit:** the UI task keys slot C, then hands a frame to [`AFSK_TX`]; it is played from TX delay's
//!   flags to the end (the flags cover the key-up), PC12 high meanwhile, and [`AFSK_DONE`] says it's out so the
//!   UI task unkeys. Receiving pauses while it plays.
//! - **Transmit test (TERM-33, TERM-34, the tx-bench build; TERM-38):** the Radio task, after a PTT key-up with `txtest` armed,
//!   signals [`TXTEST`] with the generator to play (a test signal at the arming's level, made a sample at a time:
//!   [`ferrite_core::txtest::Gen`]); a new generator while one plays takes over at the next half (the suite's
//!   steps, DAC1 running throughout); None at the release stops it. Receiving pauses while it plays, as for AFSK.

use crate::chan::DSP;
use crate::hal::{adc, audio, clock};
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering::Acquire, Ordering::Relaxed};
use embassy_futures::select::{select, select4, Either, Either4};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex as M;
use embassy_sync::channel::Channel;
use embassy_sync::signal::Signal;
use ferrite_app::aprs_live::FRAME_MAX;
use ferrite_core::audio::{afsk_tx_tail, to_dac, tx_bits, uafsk, Decim, TxBits, BLOCK_IN, BLOCK_OUT};
use ferrite_core::decoders::{BaseDecoder, Claim, Found};
use ferrite_core::msg::{DecoderKind, DspCmd};

/// An AX.25 frame without its FCS, as the demodulator gives it and the modulator takes it.
#[derive(Clone, Copy)]
pub struct Frame {
    pub len: u16,
    pub digi_id: u16,
    /// Transmit: the flags ahead of it, in 10 ms (KISS's TX delay; 30 = 300 ms, KISS-2's default).
    pub txdelay_10ms: u8,
    /// Transmit: the flags after it, in 10 ms (KISS's TXTAIL, honoured from 3 to 40 flags; 0 = 3, the default).
    pub txtail_10ms: u8,
    /// Transmit: FX.25 check bytes (16, 32, 64), or 0 for plain AX.25 (APRS-45).
    pub fx25: u8,
    /// Transmit: the AFSK level (APRS-49: 0 Low, 1 Mid, 2 High).
    pub level: u8,
    pub b: [u8; FRAME_MAX],
}

impl Frame {
    pub fn bytes(&self) -> &[u8] {
        &self.b[..self.len as usize]
    }
}

/// What the decoder heard, for the APRS task: a frame, or an FX.25 block for it to correct (APRS-44: 0.27 to 1.03
/// M instructions, 3 to 13 ms at 120 MHz, too long for this task's 8 ms halves).
pub enum Heard {
    Frame(Frame, u32),
    Fx25(uafsk::Fx25Block, u32),
    /// APRS-56: a packet heard but not decoded (bad FCS on every slicer) and the audio's peak (0-32767) then, for
    /// the decode log.
    Miss(uafsk::Miss, u16),
}

/// Frames heard, to the UI task's APRS task: two deep (a second waits while the first is read; 672 B).
pub static APRS_RX: Channel<M, Heard, 2> = Channel::new();
/// A frame to send on the transmission the UI task just keyed, and its "sent" (true) or "not sent" (false).
pub static AFSK_TX: Signal<M, Frame> = Signal::new();
pub static AFSK_DONE: Signal<M, bool> = Signal::new();
#[cfg(all(feature = "tx", feature = "digi-eval"))]
pub static DIGI_AFSK_DONE: Signal<M, u16> = Signal::new();
/// TERM-33, TERM-34: the transmit test's generator to play now (Some, from the key-up; another Some takes over
/// seamlessly) or to stop (None, at the release), and the equaliser its samples go through (TERM-33.16).
#[cfg(all(feature = "tx", feature = "bench-core"))]
pub static TXTEST: Signal<M, Option<(ferrite_core::txtest::Gen, ferrite_core::txeq::Eq)>> = Signal::new();
/// One capture half, ms (the blocks [`audio::ADC_HALF`] marks: 8 ms, decision 358).
const HALF_MS: u32 = BLOCK_IN as u32 * 1_000 / ferrite_core::audio::ADC_HZ;
#[repr(C)]
struct NormalArena {
    dec: BaseDecoder,
    sstv_rows: [[u16; ferrite_core::sstv::WIDTH]; 4],
}

#[repr(C)]
union DspArena {
    normal: core::mem::ManuallyDrop<NormalArena>,
}

const _: () = assert!(core::mem::size_of::<DspArena>() <= ferrite_core::decoders::BUDGET);
const _: () = assert!(!core::mem::needs_drop::<BaseDecoder>());

struct ArenaCell(core::cell::UnsafeCell<DspArena>);

// SAFETY: `dsp::task` owns all transitions and decoder state in `ARENA`; `ui::task` only reads
// `sstv_rows` inside a critical section while `SSTV_ROWS_VALID` is true.
unsafe impl Sync for ArenaCell {}

static ARENA: ArenaCell = ArenaCell(core::cell::UnsafeCell::new(DspArena {
    normal: core::mem::ManuallyDrop::new(NormalArena {
        dec: BaseDecoder::off(),
        sstv_rows: [[0; ferrite_core::sstv::WIDTH]; 4],
    }),
}));
static SSTV_ROWS_VALID: AtomicBool = AtomicBool::new(true);

/// Read a decoded SSTV pixel row into `out` if SSTV still owns the shared decoder arena.
pub fn read_sstv_row(idx: usize, out: &mut [u16; ferrite_core::sstv::WIDTH]) -> bool {
    critical_section::with(|_| {
        if !SSTV_ROWS_VALID.load(Acquire) {
            return false;
        }
        // SAFETY: critical section prevents `dsp::task` from transitioning `ARENA` or mutating the row.
        unsafe {
            let norm = core::ptr::addr_of!((*ARENA.0.get()).normal).cast::<NormalArena>();
            *out = (*core::ptr::addr_of!((*norm).sstv_rows))[idx];
        }
        true
    })
}

pub(super) fn sstv_write_row(idx: usize, px: &[u16; ferrite_core::sstv::WIDTH]) {
    critical_section::with(|_| {
        if !SSTV_ROWS_VALID.load(Acquire) {
            return;
        }
        // SAFETY: `sstv_rows` is disjoint from `dec` and `dsp::task` keeps `NormalArena` active here.
        unsafe {
            let norm = core::ptr::addr_of_mut!((*ARENA.0.get()).normal).cast::<NormalArena>();
            (*core::ptr::addr_of_mut!((*norm).sstv_rows))[idx] = *px;
        }
    });
}

#[inline(never)]
fn arena_set(cur_claim: &mut Claim, next_claim: Claim, kind: DecoderKind) {
    let arena = ARENA.0.get();
    let norm = unsafe { core::ptr::addr_of_mut!((*arena).normal).cast::<NormalArena>() };
    // SAFETY: `ARENA` always holds `NormalArena`.
    let dec = unsafe { &mut *core::ptr::addr_of_mut!((*norm).dec) };
    dec.set(next_claim, kind);
    *cur_claim = next_claim;
}

/// SSTV-5: a picture to send on the transmission the UI task just keyed; stop it (SSTV-5.4); its end (true: all of
/// it); and the frame being sent.
pub static SSTV_TX: Signal<M, ferrite_core::sstv::Send> = Signal::new();
pub static SSTV_STOP: AtomicBool = AtomicBool::new(false);
pub static SSTV_DONE: Signal<M, bool> = Signal::new();
pub static SSTV_FRAME: AtomicU32 = AtomicU32::new(0);
/// LINK-13.4: blocks made; dropped (the queue below full: the cable's ring had no room for 128 ms); and the times
/// a block waited (the ring full, or a thread-mode writer mid-frame). The readback's `audio` line.
pub static AUDIO_MADE: AtomicU32 = AtomicU32::new(0);
pub static AUDIO_DROPS: AtomicU32 = AtomicU32::new(0);
pub static AUDIO_WAITS: AtomicU32 = AtomicU32::new(0);
/// TERM-32.1 (decision 294): raw PA2 counts at a rail since power-on, the loudest sample of the last second (after
/// the DC is taken off, full scale 32767), and the stream's gain (Q8, LINK-13.8). The readback's `audio` line.
pub static AUDIO_CLIPS: AtomicU32 = AtomicU32::new(0);
pub static AUDIO_PEAK: AtomicU32 = AtomicU32::new(0);
pub static AUDIO_GAIN: AtomicU32 = AtomicU32::new(ferrite_core::rxlevel::UNITY as u32);
/// PWR-26.4: how often (in capture halves: 10 s) a capture running at 24 MHz asks again for the build's speed.
const RECHECK_HALVES: u32 = 10_000 / HALF_MS;
/// The peak's window, in capture halves: one second.
const PEAK_HALVES: u32 = 1_000 / HALF_MS;
/// The miss log's level buckets (`lvl`), in capture halves: 64 ms each.
const LVL_HALVES: u32 = 64 / HALF_MS;
/// Decision 290: blocks waiting for room in `TERM_OUT`, at most this many (128 ms of 16 ms blocks, decision 330),
/// each with what it was heard from.
const AUDIO_QUEUE: usize = 8;
/// A keep-alive this many blocks apart while nothing is heard (about 1 s, LINK-13.4).
const KEEPALIVE_BLOCKS: u8 = (ferrite_core::rxaudio::RATE_HZ as usize / ferrite_core::rxaudio::BLOCK) as u8;

/// Decision 290: the DSP task's own sender of receive audio. Blocks are framed and put straight into the cable's
/// output ring (its transmit interrupt sends them), never waiting for the UI task, whose redraws took longer than
/// the old six-block hand-off held. A block waits here only while the ring is full or a thread-mode writer is
/// mid-frame ([`crate::chan::TERM_OUT_LOCK`]).
struct AudioOut {
    q: [(ferrite_core::rxaudio::Block, u16); AUDIO_QUEUE],
    head: u8,
    n: u8,
    seq: u16,
    quiet: u8,
}

impl AudioOut {
    /// Initialize an `AudioOut` directly in caller-owned storage so switching stream modes never
    /// stages the 8-block queue on the DSP stack.
    #[inline(never)]
    unsafe fn init_in_place(dst: *mut Self) {
        core::ptr::write_bytes(dst, 0, 1);
    }

    /// One whole frame into `TERM_OUT`, or nothing (`false`).
    fn put(&mut self, src: u16, blk: Option<&ferrite_core::rxaudio::Block>) -> bool {
        let (slot, flags) = ferrite_core::rxaudio::unpack_source(src);
        let mut w = [0u8; ferrite_core::link::MAX_WIRE];
        let Some(k) = ferrite_core::rxaudio::frame(self.seq, slot, flags, blk, &mut w) else { return false };
        if !to_cable(&w[..k]) {
            return false;
        }
        self.seq = self.seq.wrapping_add(1);
        true
    }

    /// A block made: queued if something is heard (the oldest dropped when full), a keep-alive about once a second
    /// otherwise; then as many queued as fit go out.
    fn block(&mut self, b: &ferrite_core::rxaudio::Block) {
        let src = crate::chan::AUDIO_SRC.load(Relaxed);
        if ferrite_core::rxaudio::unpack_source(src).1 & ferrite_core::rxaudio::SQ_OPEN != 0 {
            if self.n as usize == AUDIO_QUEUE {
                AUDIO_DROPS.fetch_add(1, Relaxed); // the oldest goes: the PC hears a gap
                self.head = (self.head + 1) % AUDIO_QUEUE as u8;
                self.n -= 1;
            }
            self.q[(self.head + self.n) as usize % AUDIO_QUEUE] = (*b, src);
            self.n += 1;
            self.quiet = 0;
        } else {
            self.quiet = self.quiet.saturating_add(1);
            if self.quiet >= KEEPALIVE_BLOCKS && self.n == 0 && self.put(src, None) {
                self.quiet = 0;
            }
        }
        self.drain(true);
    }

    /// As many queued as fit go out. `fresh`: a block was just made (a block still left then counts as waiting);
    /// else the capture half's retry (decision 331), which keeps the ring topped up between blocks.
    fn drain(&mut self, fresh: bool) {
        while self.n > 0 {
            let (b, src) = self.q[self.head as usize];
            if !self.put(src, Some(&b)) {
                if fresh {
                    AUDIO_WAITS.fetch_add(1, Relaxed);
                }
                return;
            }
            self.head = (self.head + 1) % AUDIO_QUEUE as u8;
            self.n -= 1;
        }
    }
}
/// A whole link frame into the cable's send ring (decision 290), or nothing (`false`): not while the bring-up log has
/// the cable, a thread-mode writer is mid-frame, or the ring lacks room. Decision 331: room for the frame and one
/// more of the session's ([`ferrite_core::link::MAX_WIRE`]) stays free, so a session that found room for its answer
/// before working it out still finds it after, whatever audio went in meanwhile.
fn to_cable(w: &[u8]) -> bool {
    use crate::chan::{TERM_OUT, TERM_OUT_LOCK};
    if crate::bringup::ON.load(Relaxed)
        || TERM_OUT_LOCK.load(core::sync::atomic::Ordering::SeqCst)
        || (TERM_OUT.room() as usize) < w.len() + ferrite_core::link::MAX_WIRE
    {
        return false;
    }
    for &b in w {
        TERM_OUT.put(b);
    }
    crate::hal::uart::tx_ring(crate::report::UART_CPS, &TERM_OUT);
    true
}

/// LINK-13.9 (decision 307): blocks of the bench's raw stream waiting for room in `TERM_OUT`, at most this many
/// (38 ms at 12 kHz, 28 ms at 16 kHz; the ring itself holds four more).
#[cfg(feature = "bench-core")]
const RAW_QUEUE: usize = 3;

/// LINK-13.9: the bench's raw receive audio, framed and sent by this task as the listening stream is: every block,
/// whatever the squelch; the oldest dropped when the queue is full (the PC sees the gap in the sample index).
#[cfg(feature = "bench-core")]
struct RawOut {
    pack: ferrite_core::rawaudio::Packer,
    q: [(ferrite_core::rawaudio::Block, u16); RAW_QUEUE],
    head: u8,
    n: u8,
    seq: u16,
}

#[cfg(feature = "bench-core")]
impl RawOut {
    #[inline(never)]
    unsafe fn init_in_place(dst: *mut Self, mode: u8) {
        core::ptr::write_bytes(core::ptr::addr_of_mut!((*dst).q), 0, 1);
        core::ptr::addr_of_mut!((*dst).pack).write(ferrite_core::rawaudio::Packer::new(mode));
        core::ptr::addr_of_mut!((*dst).head).write(0);
        core::ptr::addr_of_mut!((*dst).n).write(0);
        core::ptr::addr_of_mut!((*dst).seq).write(0);
    }

    /// A chunk of decoder samples in; the blocks made queued, and as many as fit sent.
    #[inline(never)]
    fn chunk(&mut self, x: &[i16]) {
        let (q, head, n) = (&mut self.q, &mut self.head, &mut self.n);
        for &s in x {
            self.pack.push(s, |b| {
                AUDIO_MADE.fetch_add(1, Relaxed);
                if *n as usize == RAW_QUEUE {
                    AUDIO_DROPS.fetch_add(1, Relaxed);
                    *head = (*head + 1) % RAW_QUEUE as u8;
                    *n -= 1;
                }
                q[(*head + *n) as usize % RAW_QUEUE] = (*b, crate::chan::AUDIO_SRC.load(Relaxed));
                *n += 1;
            });
        }
        while self.n > 0 {
            let (b, src) = &self.q[self.head as usize];
            let (slot, flags) = ferrite_core::rxaudio::unpack_source(*src);
            let mut w = [0u8; ferrite_core::link::MAX_WIRE];
            let Some(k) = ferrite_core::rawaudio::frame(self.seq, slot, flags, b, &mut w) else { return };
            if !to_cable(&w[..k]) {
                AUDIO_WAITS.fetch_add(1, Relaxed);
                return;
            }
            self.seq = self.seq.wrapping_add(1);
            self.head = (self.head + 1) % RAW_QUEUE as u8;
            self.n -= 1;
        }
    }
}

/// LINK-13.4, LINK-13.9: the stream to the PC. One place in the task's future for any: initialized in
/// place inside `MaybeUninit<StreamBuf>` so `set_mode` never copies large stream buffers on the stack.
struct ListenOut {
    pack: ferrite_core::rxaudio::Packer,
    sender: AudioOut,
    agc: ferrite_core::rxlevel::Agc,
}

impl ListenOut {
    #[inline(never)]
    unsafe fn init_in_place(dst: *mut Self) {
        AudioOut::init_in_place(core::ptr::addr_of_mut!((*dst).sender));
        core::ptr::addr_of_mut!((*dst).pack).write(ferrite_core::rxaudio::Packer::new());
        core::ptr::addr_of_mut!((*dst).agc).write(ferrite_core::rxlevel::Agc::new());
    }
}

const _: () = assert!(!core::mem::needs_drop::<ListenOut>());
#[cfg(feature = "bench-core")]
const _: () = assert!(!core::mem::needs_drop::<RawOut>());

#[derive(Clone, Copy, PartialEq, Eq)]
enum StreamKind {
    Off,
    Listen,
    #[cfg(feature = "bench-core")]
    Raw,
}

union StreamBuf {
    listen: core::mem::ManuallyDrop<ListenOut>,
    #[cfg(feature = "bench-core")]
    raw: core::mem::ManuallyDrop<RawOut>,
}

struct Stream {
    kind: StreamKind,
    buf: core::mem::MaybeUninit<StreamBuf>,
}

enum StreamMut<'a> {
    Off,
    Listen(&'a mut ListenOut),
    #[cfg(feature = "bench-core")]
    Raw(&'a mut RawOut),
}

impl Stream {
    const fn off() -> Self {
        Self { kind: StreamKind::Off, buf: core::mem::MaybeUninit::uninit() }
    }

    #[inline(never)]
    fn set_mode(&mut self, mode: u8) {
        self.kind = StreamKind::Off;
        match mode {
            0 => {}
            #[cfg(feature = "bench-core")]
            m if ferrite_core::rawaudio::rate(m).is_some() => {
                // SAFETY: `StreamBuf.raw` has valid alignment and `!needs_drop::<RawOut>()`.
                unsafe {
                    let dst = core::ptr::addr_of_mut!((*self.buf.as_mut_ptr()).raw).cast::<RawOut>();
                    RawOut::init_in_place(dst, m);
                }
                self.kind = StreamKind::Raw;
            }
            _ => {
                // SAFETY: `StreamBuf.listen` has valid alignment and `!needs_drop::<ListenOut>()`.
                unsafe {
                    let dst = core::ptr::addr_of_mut!((*self.buf.as_mut_ptr()).listen).cast::<ListenOut>();
                    ListenOut::init_in_place(dst);
                }
                self.kind = StreamKind::Listen;
            }
        }
    }

    fn as_mut(&mut self) -> StreamMut<'_> {
        match self.kind {
            StreamKind::Off => StreamMut::Off,
            StreamKind::Listen => {
                // SAFETY: `self.kind == StreamKind::Listen` means `buf.listen` was initialized.
                let l = unsafe { &mut *core::ptr::addr_of_mut!((*self.buf.as_mut_ptr()).listen).cast::<ListenOut>() };
                StreamMut::Listen(l)
            }
            #[cfg(feature = "bench-core")]
            StreamKind::Raw => {
                // SAFETY: `self.kind == StreamKind::Raw` means `buf.raw` was initialized.
                let r = unsafe { &mut *core::ptr::addr_of_mut!((*self.buf.as_mut_ptr()).raw).cast::<RawOut>() };
                StreamMut::Raw(r)
            }
        }
    }
}

/// TERM-44 (decision 315): the receive level meter's last report, for the Radio task's answer.
#[cfg(feature = "bench-core")]
static METER: embassy_sync::blocking_mutex::Mutex<M, core::cell::Cell<ferrite_core::rxmeter::Report>> =
    embassy_sync::blocking_mutex::Mutex::new(core::cell::Cell::new(ferrite_core::rxmeter::Report::OFF));

/// TERM-44: `meter on` zeroes the report, `meter off` keeps its bins.
#[cfg(feature = "bench-core")]
pub fn meter_reset(on: bool) {
    METER.lock(|m| {
        let r = m.get();
        m.set(if on { ferrite_core::rxmeter::FRESH.report } else { ferrite_core::rxmeter::Report { on: false, ..r } });
    });
}

#[cfg(feature = "bench-core")]
#[inline(never)]
fn meter_half(m: &mut ferrite_core::rxmeter::Meter, samples: &[core::sync::atomic::AtomicU16]) {
    for s in samples {
        if m.push(s.load(Relaxed)) {
            let r = m.report;
            METER.lock(|c| c.set(r));
        }
    }
}

/// TERM-44: the meter's last report.
#[cfg(feature = "bench-core")]
pub fn meter_report() -> ferrite_core::rxmeter::Report {
    METER.lock(|m| m.get())
}

/// Decision 316: the decimator for the listening mode: the data path (flat to 8 kHz) under the bench's raw stream
/// (LINK-13.9), the decoders' own otherwise. The decoders take the same samples.
fn decim(listen: u8) -> Decim {
    #[cfg(feature = "bench-core")]
    if ferrite_core::rawaudio::rate(listen).is_some() {
        return Decim::wide();
    }
    let _ = listen;
    Decim::new()
}

/// Frames decoded and dropped (the UI hadn't taken the last two). APRS-56: with the frames that failed their FCS
/// (an AX.25 address field: packets missed; none: noise between chance flags) and the FX.25 blocks the APRS task
/// couldn't correct, counted since power-on for the readback's `decode` line.
pub static FRAMES: AtomicU32 = AtomicU32::new(0);
pub static DROPPED: AtomicU32 = AtomicU32::new(0);
pub static MISSED: AtomicU32 = AtomicU32::new(0);
pub static NOISE: AtomicU32 = AtomicU32::new(0);
pub static FX25_FAILED: AtomicU32 = AtomicU32::new(0);
/// PWR-26.9.1: the last and the longest time from the APRS slot's squelch opening to the capture running, ms.
pub static CAPTURE_MS: AtomicU32 = AtomicU32::new(0);
pub static CAPTURE_MAX_MS: AtomicU32 = AtomicU32::new(0);
/// APRS-56.4: the receive path's later stages, counted since power-on: the AFSK capture starting on the APRS
/// squelch, and the demodulator hearing 1200-baud data (each start of its carrier detect). With the squelch's
/// opens (SQL-19.4), a packet lost shows where: no open, no capture, nothing heard, or heard but not framed.
pub static CAPTURES: AtomicU32 = AtomicU32::new(0);
/// APRS-56.7 (ferrite#566): captures found dead (running, but no half for [`CAPTURE_DEAD_MS`]) and started again.
/// The squelch tail is counted in halves, so a dead capture never ended either, and APRS stayed deaf.
/// `hal::modify_shared` closes the known cause; this catches whatever else stops the trigger or the DMA.
pub static CAPTURE_RESTARTS: AtomicU32 = AtomicU32::new(0);
/// A capture announces a half every 8 ms; none for this long and it's dead.
pub const CAPTURE_DEAD_MS: u64 = 100;
pub static HEARD: AtomicU32 = AtomicU32::new(0);
/// APRS-56.4: the longest a capture half waited for the DSP task after its interrupt, and the longest the task
/// spent on one, us since power-on: a half is 8 ms, so their sum over that loses audio (`late`).
#[cfg(feature = "bench-core")]
pub static WAKE_MAX_US: AtomicU32 = AtomicU32::new(0);
/// APRS-56.4, the last capture's timeline: the APRS squelch's lag (its first open reading to the slot opening, ms:
/// the Radio task's), the Radio task's tick period then (10 or 50 ms: a reading can be that late), and the time
/// from the capture starting to the demodulator first hearing data (ms; 0 when it already heard data in the
/// first half: the capture began inside the preamble or later).
pub static SQ_LAG_MS: AtomicU32 = AtomicU32::new(0);
pub static TICK_PERIOD_MS: AtomicU32 = AtomicU32::new(0);
pub static FIRST_DATA_MS: AtomicU32 = AtomicU32::new(0);

#[inline(never)]
fn send_aprs_frame(b: &[u8], epoch: u32) {
    FRAMES.fetch_add(1, Relaxed);
    let mut fr = Frame { digi_id: 0, len: b.len().min(FRAME_MAX) as u16, txdelay_10ms: 0, txtail_10ms: 0, fx25: 0, level: 1, b: [0; FRAME_MAX] };
    fr.b[..fr.len as usize].copy_from_slice(&b[..fr.len as usize]);
    if APRS_RX.try_send(Heard::Frame(fr, epoch)).is_err() {
        DROPPED.fetch_add(1, Relaxed);
    }
}

#[inline(never)]
fn send_aprs_fx25(b: &uafsk::Fx25Block, epoch: u32) {
    if APRS_RX.try_send(Heard::Fx25(*b, epoch)).is_err() {
        DROPPED.fetch_add(1, Relaxed);
    }
}

#[inline(never)]
fn send_aprs_miss(m: &uafsk::Miss, level: u16) {
    // APRS-56.1: an AX.25 address field, a packet missed; none, a packet whose start was lost (or chance
    // flags in noise): counted apart, both logged (0 5 9 8; rare, Alex, Nov 4)
    if m.addresses { &MISSED } else { &NOISE }.fetch_add(1, Relaxed);
    let _ = APRS_RX.try_send(Heard::Miss(*m, level)); // only for the log: a full queue skips it
}

/// Decoder samples through the slot's decoder: what it finds to the APRS task, the pager's to the UI task, and the
/// demodulator's carrier detect counted (APRS-56.4). `level`: the miss log's peak; `since_cap`: decoder samples since
/// the capture began, until data is first heard. Out of line: the live path, the backlog and the drain share it.
#[inline(never)]
fn feed(x: &[i16], level: u16, heard: &mut bool, since_cap: &mut Option<u32>, digi_epoch: u32) {
    // SAFETY: `ARENA.normal` is always active now, and only `dec` is borrowed.
    let dec = unsafe {
        let norm = core::ptr::addr_of_mut!((*ARENA.0.get()).normal).cast::<NormalArena>();
        &mut *core::ptr::addr_of_mut!((*norm).dec)
    };
    dec.push_split(
        x,
        &mut |f| match f {
            Found::Frame(b) => send_aprs_frame(b, digi_epoch),
            Found::Fx25(b) => send_aprs_fx25(b, digi_epoch),
            Found::Miss(m) => send_aprs_miss(m, level),
            _ => {}
        },
        &mut |_| {},
        &mut sstv_found,
    );
    let at = since_cap.map(|s| s * 1_000 / ferrite_core::decoders::RATE_HZ);
    if let Some(s) = since_cap {
        *s += x.len() as u32;
    }
    let busy = dec.busy();
    if busy && !*heard {
        HEARD.fetch_add(1, Relaxed); // APRS-56.4
        if let Some(ms) = at {
            FIRST_DATA_MS.store(ms, Relaxed); // the start of the chunk it was heard in
            *since_cap = None;
        }
    }
    *heard = busy;
}

/// SSTV-2: the decoder's news to the UI task; a row into the ring first. A full queue drops it (the picture keeps
/// a gap).
fn sstv_found(f: Found) {
    if super::sstv_queue::push(f) {
        crate::chan::TERM_WAKE.signal(());
    } else {
        DROPPED.fetch_add(1, Relaxed);
    }
}

#[inline(never)]
fn push_listen_stream(l: &mut ListenOut, out: &[i16]) {
    // LINK-13.8: scaled for the PC only, held while nothing is heard
    let open = ferrite_core::rxaudio::unpack_source(crate::chan::AUDIO_SRC.load(Relaxed)).1 & ferrite_core::rxaudio::SQ_OPEN != 0;
    let mut y = [0i16; BLOCK_OUT];
    let n = out.len().min(BLOCK_OUT);
    y[..n].copy_from_slice(&out[..n]);
    // the AGC's steps are per 2 ms chunk (its release rate), whatever the half
    for c in y[..n].chunks_mut(ferrite_core::rxlevel::CHUNK) {
        l.agc.chunk(c, open);
    }
    AUDIO_GAIN.store(l.agc.gain() as u32, Relaxed);
    let mut made = false;
    for &x in &y[..n] {
        l.pack.push(x, |b| {
            AUDIO_MADE.fetch_add(1, Relaxed);
            l.sender.block(b);
            made = true;
        });
    }
    if !made {
        l.sender.drain(false); // decision 331: blocks left waiting go as soon as there's room
    }
}

/// Keep awaited TX futures out of `dsp::task`'s coroutine frame so RX paths stay shallow.
struct OwnFrame<F>(F);

impl<F: core::future::Future> core::future::Future for OwnFrame<F> {
    type Output = F::Output;
    #[inline(never)]
    fn poll(self: core::pin::Pin<&mut Self>, cx: &mut core::task::Context<'_>) -> core::task::Poll<F::Output> {
        // SAFETY: a plain projection to the only field, which is never moved out of the pinned wrapper.
        unsafe { self.map_unchecked_mut(|s| &mut s.0) }.poll(cx)
    }
}

fn own_frame<F: core::future::Future>(f: F) -> OwnFrame<F> {
    OwnFrame(f)
}

#[cfg(feature = "bench-core")]
pub static WORK_MAX_US: AtomicU32 = AtomicU32::new(0);


#[embassy_executor::task]
pub async fn task() {
    // Shared decoder arena lives in static `.bss` (`ARENA`), keeping `dsp::task::POOL` compact.
    let mut slot_claim = Claim::None;
    let mut dec = Decim::new();
    let mut capturing = false;
    // What each side asks for, and what runs (DEC-18).
    let (mut aprs, mut running) = (DecoderKind::Off, DecoderKind::Off);
    // SSTV-1: exclusive screen claims on the single decoder slot
    use ferrite_core::sstv::{Owner, Lease};
    let mut sstv = Lease::default();
    let mut digi_rx_fence = ferrite_app::aprs_digi::DigiRxFence::default();
    // LINK-13.4: receive audio for the PC, coded from the same samples the decoder gets (the `AUDIO` mode: 0 none, 1
    // µ-law, 2 or 3 the bench's raw stream, LINK-13.9). LINK-13.8: the listening stream's gain is its own, ahead of its
    // coder only (the decoders take the samples as they are).
    let mut listen = 0u8;
    let mut stream = Stream::off();
    let mut peak = 0i32;
    // APRS-56: the audio's peak over the last 64-128 ms (two 32-half buckets), a missed packet's level
    let mut lvl = (0u16, 0u16);
    let mut halves = 0u32;
    // TERM-44 (decision 315): the bench's receive level meter, on ADC1's 48 kHz samples ahead of `dec`
    let mut meter_on = false;
    #[cfg(feature = "bench-core")]
    let mut meter: Option<ferrite_core::rxmeter::Meter> = None;
    // PWR-26.9: the APRS slot's squelch (the Radio task's), and the halves left of the capture's tail once it shut
    let (mut sq, mut tail) = (false, 0u32);
    let mut sq_at: Option<embassy_time::Instant> = None;
    let mut heard = false; // APRS-56.4: the demodulator's carrier detect at the last block
    let mut since_cap: Option<u32> = None; // APRS-56.4: decoder samples since the capture began, until data is heard
    loop {
        // TERM-33's signal only in a `tx` bench build: the others never wait on it, nor carry its generators.
        #[cfg(all(feature = "tx", feature = "bench-core"))]
        let test = TXTEST.wait();
        #[cfg(not(all(feature = "tx", feature = "bench-core")))]
        let test = core::future::pending::<Option<core::convert::Infallible>>();
        // APRS-56.7: while capturing, a half or, after CAPTURE_DEAD_MS without one, None (the capture is dead)
        let half = async {
            if !capturing {
                return Some(audio::ADC_HALF.wait().await);
            }
            match select(audio::ADC_HALF.wait(), embassy_time::Timer::after_millis(CAPTURE_DEAD_MS)).await {
                Either::First(h) => Some(h),
                Either::Second(()) => None,
            }
        };
        // Keep the nested select and its packet buffers off the decoder call path.
        match own_frame(select4(DSP.receive(), half, select(AFSK_TX.wait(), SSTV_TX.wait()), test)).await {
            Either4::First(DspCmd::SstvForce { vis, generation }) => {
                if ferrite_app::sstv::force_lease_ok(slot_claim, sstv, generation) {
                    // SAFETY: `ARENA.normal` is always active.
                    let d = unsafe {
                        let norm = core::ptr::addr_of_mut!((*ARENA.0.get()).normal).cast::<NormalArena>();
                        &mut *core::ptr::addr_of_mut!((*norm).dec)
                    };
                    d.sstv_force(vis, sstv_found);
                }
            }
            Either4::First(cmd @ (DspCmd::Decoder(_) | DspCmd::Audio(_) | DspCmd::Meter(_) | DspCmd::Squelch(_) | DspCmd::Sstv(_))) => {
                let previous = sstv;
                match cmd {
                    DspCmd::Sstv(request) => sstv = request,
                    DspCmd::Decoder(k) => aprs = k,
                    DspCmd::Audio(mode) => {
                        if mode != listen {
                            stream.set_mode(mode);
                            dec = decim(mode); // the raw stream takes the data path (decision 316)
                        }
                        listen = mode;
                    }
                    DspCmd::Meter(on) => {
                        meter_on = on && cfg!(feature = "bench-core");
                        #[cfg(feature = "bench-core")]
                        {
                            meter = on.then_some(ferrite_core::rxmeter::FRESH);
                        }
                    }
                    DspCmd::Squelch(open) => {
                        if sq && !open {
                            tail = ferrite_core::msg::SQ_TAIL_MS / HALF_MS;
                        }
                        if open && !sq {
                            sq_at = Some(embassy_time::Instant::now());
                        }
                        sq = open;
                    }
                    _ => {}
                }
                let kind = aprs; // DEC-18: AFSK or nothing (DEC-23: the pager is the Radio task's, on the chip's modem)
                // SSTV-1: SSTV's decoder in the slot while its screen is open; the others back after
                // (`running` says Off meanwhile, so the decoder wanted is made again when SSTV lets go)
                // (`Decoder::set`: never built here, or this poll's frame holds a whole decoder)
                let demand = kind == DecoderKind::Afsk && (sq || tail != 0);
                if sstv.owner == Owner::Watch && previous != sstv && demand {
                    sstv.owner = Owner::Off;
                }
                let claim = if sstv.owner != Owner::Off {
                    Claim::Sstv
                } else {
                    Claim::None
                };
                if claim != slot_claim || claim == Claim::Sstv && previous != sstv {
                    arena_set(&mut slot_claim, claim, DecoderKind::Off);
                    running = DecoderKind::Off;
                }
                if claim == Claim::None && kind != running {
                    running = kind;
                    arena_set(&mut slot_claim, Claim::None, kind);
                }
                super::sstv_queue::apply(sstv, demand);
                // PWR-26.9: AFSK only while the APRS slot's squelch is open, and its tail; the pager decoder always
                let want = claim != Claim::None || kind != DecoderKind::Off && (kind != DecoderKind::Afsk || sq || tail != 0) || listen != 0 || meter_on;
                if want && !capturing {
                    clock::for_audio().await; // PWR-26.4: the speed first, never under a running capture
                    adc::init();
                    dec = decim(listen);
                    capturing = audio::capture_start();
                    if capturing && running == DecoderKind::Afsk {
                        CAPTURES.fetch_add(1, Relaxed);
                        since_cap = Some(0);
                    }
                    // PWR-26.9.1: how long after the squelch opened the capture started (the readback's `decode` line),
                    // to check it lands well inside a packet's TX delay
                    if let Some(at) = sq_at.take() {
                        let ms = at.elapsed().as_millis() as u32;
                        CAPTURE_MS.store(ms, Relaxed);
                        CAPTURE_MAX_MS.fetch_max(ms, Relaxed);
                    }
                } else if !want && capturing {
                    audio::capture_stop();
                    capturing = false;
                }
            }
            Either4::First(DspCmd::Beep { .. }) => {} // beeps are the BK4829's (SND-11)
            Either4::Second(None) => {
                // APRS-56.7: running with no samples: its timer, trigger and DMA set up again, and counted.
                // `capturing` stays true: a start the DMA refuses (a stop that wedged) is tried again the same way.
                audio::capture_stop();
                dec = decim(listen);
                if audio::capture_start() {
                    CAPTURE_RESTARTS.fetch_add(1, Relaxed);
                }
            }
            Either4::Second(Some(half)) => {
                // APRS-56.4: the half's wake and work times, bench builds only (decision 363)
                #[cfg(feature = "bench-core")]
                let (t0, mhz) = (crate::hal::time::cycles(), crate::hal::clock::mhz().max(1));
                #[cfg(feature = "bench-core")]
                WAKE_MAX_US.fetch_max(t0.wrapping_sub(crate::hal::audio::ADC_AT.load(Relaxed)) / mhz, Relaxed);
                // PWR-26.4: a capture that started at 24 MHz (the governor didn't answer in time) gets the build's
                // speed: stopped, the speed asked for, started again; looked at every 10 s.
                halves = halves.wrapping_add(1);
                // PWR-26.9: the squelch shut and its tail done: AFSK's capture stops (the build's speed may go)
                if tail != 0 {
                    tail -= 1;
                    if tail == 0 { super::sstv_queue::apply(sstv, sq && aprs == DecoderKind::Afsk); }
                    if tail == 0 && !sq && running == DecoderKind::Afsk && listen == 0 && !meter_on {
                        audio::capture_stop();
                        capturing = false;
                        continue;
                    }
                }
                if halves.is_multiple_of(RECHECK_HALVES) && clock::is_low() && clock::AUDIO_RAISES.load(Relaxed) {
                    audio::capture_stop();
                    clock::for_audio().await;
                    dec = decim(listen);
                    capturing = audio::capture_start();
                    continue;
                }
                let Some(samples) = audio::captured_half(half) else { continue };
                let mut out = [0i16; BLOCK_OUT];
                let mut n = 0;
                let mut clips = 0;
                for s in samples {
                    let s = s.load(Relaxed);
                    clips += ferrite_core::rxlevel::at_rail(s) as u32; // TERM-32.1
                    dec.push(s, |x| {
                        if n < BLOCK_OUT {
                            out[n] = x;
                            n += 1;
                        }
                    });
                }
                #[cfg(feature = "bench-core")]
                if let Some(m) = &mut meter {
                    meter_half(m, samples);
                }
                if clips != 0 {
                    AUDIO_CLIPS.fetch_add(clips, Relaxed);
                }
                peak = out[..n].iter().fold(peak, |p, &x| p.max((x as i32).abs()));
                lvl.0 = out[..n].iter().fold(lvl.0, |p, &x| p.max(x.unsigned_abs()));
                if halves.is_multiple_of(LVL_HALVES) {
                    lvl = (0, lvl.0);
                }
                if halves.is_multiple_of(PEAK_HALVES) {
                    AUDIO_PEAK.store(peak as u32, Relaxed);
                    peak = 0;
                }
                match stream.as_mut() {
                    StreamMut::Off => {}
                    StreamMut::Listen(l) => push_listen_stream(l, &out[..n]),
                    // LINK-13.9: the decoders' samples as they are (no gain)
                    #[cfg(feature = "bench-core")]
                    StreamMut::Raw(r) => r.chunk(&out[..n]),
                }
                let source = if running == DecoderKind::Afsk && slot_claim == Claim::None && crate::chan::DIGI_RX_AUDIO.load(Acquire) {
                    crate::chan::DIGI_RX_EPOCH.load(Acquire)
                } else {
                    0
                };
                let (digi_epoch, reset) = digi_rx_fence.observe(source, audio::ADC_LATE.load(Relaxed));
                if reset {
                    // The two DMA halves may have been queued before this epoch. Start a new AFSK
                    // decoder immediately before the first fully attributed input.
                    arena_set(&mut slot_claim, Claim::None, DecoderKind::Off);
                    arena_set(&mut slot_claim, Claim::None, DecoderKind::Afsk);
                }
                feed(&out[..n], lvl.0.max(lvl.1), &mut heard, &mut since_cap, digi_epoch);
                #[cfg(feature = "bench-core")]
                WORK_MAX_US.fetch_max(crate::hal::time::cycles().wrapping_sub(t0) / mhz, Relaxed);
            }
            Either4::Fourth(None) => {} // a stop with nothing playing
            #[cfg(not(all(feature = "tx", feature = "bench-core")))]
            Either4::Fourth(Some(never)) => match never {},
            #[cfg(all(feature = "tx", feature = "bench-core"))]
            Either4::Fourth(Some((g, eq))) => {
                if capturing {
                    audio::capture_stop();
                }
                own_frame(play_test(g, eq)).await;
                if capturing {
                    clock::for_audio().await;
                    dec = decim(listen);
                    capturing = audio::capture_start();
                }
            }
            Either4::Third(Either::Second(send)) => {
                // SSTV-5: the picture out of DAC1; the capture (SSTV's own, on its screen) back after
                if capturing {
                    audio::capture_stop();
                }
                let whole = own_frame(play_sstv(send)).await;
                if capturing {
                    clock::for_audio().await;
                    adc::init();
                    dec = decim(listen);
                    capturing = audio::capture_start();
                }
                SSTV_DONE.signal(whole);
                crate::chan::TERM_WAKE.signal(());
            }
            Either4::Third(Either::First(frame)) => {
                if capturing {
                    audio::capture_stop();
                }
                #[cfg(all(feature = "tx", feature = "digi-eval"))]
                if frame.digi_id != 0 {
                    crate::chan::DIGI_MODEM_ACTIVE.store(true, core::sync::atomic::Ordering::Release);
                }
                let whole = own_frame(play(&frame)).await;
                #[cfg(all(feature = "tx", feature = "digi-eval"))]
                if frame.digi_id != 0 {
                    crate::chan::DIGI_MODEM_ACTIVE.store(false, core::sync::atomic::Ordering::Release);
                }
                // PWR-26.9.1: a digipeater's copy comes back before the squelch's open reaches here (Alex, Nov 4,
                // clear: the speaker broke squelch on the echo, nothing framed): capture now, whatever the squelch.
                if running == DecoderKind::Afsk {
                    tail = tail.max(ferrite_core::msg::AFTER_TX_MS / HALF_MS);
                }
                let want = capturing || running == DecoderKind::Afsk;
                if want {
                    clock::for_audio().await;
                    if !capturing {
                        adc::init();
                    }
                    dec = decim(listen);
                    capturing = audio::capture_start();
                } else {
                    capturing = false;
                }
                #[cfg(all(feature = "tx", feature = "digi-eval"))]
                if frame.digi_id != 0 {
                    DIGI_AFSK_DONE.signal(frame.digi_id);
                } else {
                    AFSK_DONE.signal(whole);
                }
                #[cfg(not(all(feature = "tx", feature = "digi-eval")))]
                AFSK_DONE.signal(whole);
                crate::chan::TERM_WAKE.signal(()); // the UI task's APRS unkeys now, not at its next 20 ms pass
            }
        }
    }
}

fn modem_lease(frame: &Frame) -> bool {
    #[cfg(all(feature = "tx", feature = "digi-eval"))]
    if frame.digi_id != 0 {
        return crate::chan::DIGI_TX_PERMIT.load(Acquire) == frame.digi_id
            && crate::chan::DIGI_TX_STATUS.load(Acquire) == (1 << 16 | u32::from(frame.digi_id));
    }
    frame.digi_id == 0
}

/// A DAC half is 2.7 ms (BLOCK_DAC / DAC_HZ); a half that never comes means DAC1 is no longer being fed (a tone
/// took it). Returning `None` drops the [`audio::Playback`] lease, which stops the playback.
async fn wait_dac_half() -> Option<usize> {
    match select(audio::DAC_HALF.wait(), embassy_time::Timer::after_millis(ferrite_core::audio::DAC_HALF_WAIT_MS)).await {
        Either::First(half) => Some(half as usize),
        Either::Second(_) => None,
    }
}

/// One frame out of DAC1: both halves filled, then each half refilled as it goes out; mid-scale after the last
/// sample, and stopped once that has played too (guaranteed by [`audio::Playback`]'s `Drop`).
async fn play(f: &Frame) -> bool {
    let Some(mut playback) = audio::Playback::reserve() else { return false };
    // The TX delay's flags first: the transmitter's key-up fits in them. FX.25 (APRS-45) when the frame asks for it.
    let cfg = afsk_tx_tail(f.txdelay_10ms as u16 * 10, f.level, f.txtail_10ms);
    let mut enc = None;
    let mut m = uafsk::Modulator::from_bits(tx_bits(f.bytes(), f.fx25, &cfg, &mut enc), cfg);
    let fill = |playback: &audio::Playback, half: usize, m: &mut uafsk::Modulator<TxBits>, more: bool| -> bool {
        let mut more = more;
        for d in playback.half(half) {
            let s = if more { m.next() } else { None };
            more &= s.is_some();
            d.store(to_dac(s.unwrap_or(0)), Relaxed);
        }
        more
    };
    let more = fill(&playback, 0, &mut m, true);
    let mut more = fill(&playback, 1, &mut m, more);
    clock::for_audio().await; // PWR-26.4
    if !modem_lease(f) {
        return false;
    }
    if !playback.start() {
        return false;
    }
    // After the modulator ends: one half of silence written, then wait for it to play.
    let mut tail = 2;
    while tail > 0 {
        let Some(half) = wait_dac_half().await else {
            return false;
        };
        if !modem_lease(f) {
            return false;
        }
        // The sequencer can cut the carrier mid-packet; a playback that goes on is a silent carrier.
        if ferrite_core::audio::carrier_gone(crate::chan::RF_STATE.load(Relaxed)) {
            return false;
        }
        if more {
            more = fill(&playback, half, &mut m, true);
        } else {
            fill(&playback, half, &mut m, false);
            tail -= 1;
        }
    }
    true
}

/// SSTV-5: a picture to send, read from its slot a few rows ahead (the SPI flash, `part_read`: never inside the
/// sample loop) or drawn (the test card).
struct FlashPic {
    src: u8,
    call: [u8; 10],
    /// The stored picture's lines (SSTV-5.3: a shorter one repeats its last), and the rows skipped at the top
    /// (Robot 36's 240 from the middle of 256).
    lines: u16,
    skip: u16,
    /// The logical rows of a resampling mode (PD120's 496), else 0: rows then come from the shared `map_row`.
    logical: u16,
    rows: [[u8; ferrite_core::sstv::ROW_LEN]; 4],
    tag: [u16; 4],
}

impl FlashPic {
    #[inline(never)]
    unsafe fn init_in_place(dst: *mut Self, s: &ferrite_core::sstv::Send, mode: &usstv::Mode) {
        use ferrite_core::sstv::{slot_addr, Header, HEADER_LEN, LINES, TEST_CARD};
        let mut lines = LINES as u16;
        if s.src != TEST_CARD {
            let mut h = [0xFFu8; HEADER_LEN];
            lines = (crate::store::part_read(slot_addr(s.src), &mut h))
                .then(|| Header::decode(&h))
                .flatten()
                .and_then(|h| h.lines)
                .unwrap_or(LINES as u16)
                .max(1);
        }
        // SSTV-5.3: the picture's own middle (a 256-line one sent in Robot 36 loses 8 at each end; a 240-line one none).
        // A resampling mode (PD120) uses the full height instead: no crop, map_row spreads it.
        let skip = if mode.logical_lines() != mode.lines { 0 } else { lines.saturating_sub(mode.lines) / 2 };
        core::ptr::write_bytes(core::ptr::addr_of_mut!((*dst).rows), 0x80, 1);
        core::ptr::addr_of_mut!((*dst).src).write(s.src);
        core::ptr::addr_of_mut!((*dst).call).write(s.call);
        core::ptr::addr_of_mut!((*dst).lines).write(lines);
        core::ptr::addr_of_mut!((*dst).skip).write(skip);
        core::ptr::addr_of_mut!((*dst).logical).write(if mode.logical_lines() != mode.lines { mode.logical_lines() } else { 0 });
        core::ptr::addr_of_mut!((*dst).tag).write([u16::MAX; 4]);
    }

    fn row_of(&self, y: usize) -> u16 {
        if self.logical != 0 {
            return usstv::mode::map_row(y.min(u16::MAX as usize) as u16, self.logical, self.lines);
        }
        ((y as u16).saturating_add(self.skip)).min(self.lines - 1)
    }

    /// The rows frame `f` and the next use, read now if they aren't here. False when a wanted row could
    /// not be read: the send aborts rather than putting grey rows on the air as a success.
    fn prefetch(&mut self, mode: &usstv::Mode, f: u16) -> bool {
        if self.src == ferrite_core::sstv::TEST_CARD {
            return true;
        }
        // The encoder's own helper, so the cache holds exactly the rows the next two frames read.
        let (a1, a2) = mode.source_rows(f);
        let (b1, b2) = mode.source_rows((f + 1).min(mode.frames - 1));
        let first = a1.min(b1);
        let last = a2.max(b2);
        let mut wanted = [0; 4];
        let Some(wanted) = wanted.get_mut(..usize::from(last - first + 1)) else { return false };
        for (y, row) in (first..=last).zip(wanted.iter_mut()) {
            *row = self.row_of(y as usize);
        }
        let src = self.src;
        ferrite_core::sstv::prefetch_rows(wanted, &mut self.tag, |slot, row| {
            crate::store::part_read(ferrite_core::sstv::row_addr(src, row), &mut self.rows[slot])
        })
    }
}

impl usstv::Picture for FlashPic {
    fn rgb(&mut self, x: usize, y: usize) -> (u8, u8, u8) {
        if self.src == ferrite_core::sstv::TEST_CARD {
            return ferrite_core::sstv::test_card(x, self.row_of(y) as usize, &self.call);
        }
        let r = self.row_of(y);
        match self.tag.iter().position(|&t| t == r) {
            Some(k) => usstv::color::from565(u16::from_le_bytes([self.rows[k][2 * x], self.rows[k][2 * x + 1]])),
            None => (128, 128, 128), // not read in time: grey
        }
    }
}

/// SSTV-5: a picture out of DAC1, VIS first, until it ends or [`SSTV_STOP`]; true when all of it went.
async fn play_sstv(s: ferrite_core::sstv::Send) -> bool {
    let Some(mode) = usstv::Mode::by_vis(s.vis) else { return false };
    let Some(mut playback) = audio::Playback::reserve() else { return false };
    let mut pic_slot = core::mem::MaybeUninit::<FlashPic>::uninit();
    // SAFETY: `init_in_place` initializes every field of `FlashPic` before `assume_init_mut`.
    let pic = unsafe {
        FlashPic::init_in_place(pic_slot.as_mut_ptr(), &s, mode);
        pic_slot.assume_init_mut()
    };
    let mut e = usstv::Encoder::new(mode, ferrite_core::audio::DAC_HZ, s.amp);
    SSTV_FRAME.store(0, Relaxed);
    if SSTV_STOP.load(Relaxed) || !pic.prefetch(mode, 0) {
        return false; // a required row cannot be read: nothing goes out, and no success is reported
    }
    let fill = |playback: &audio::Playback, half: usize, e: &mut usstv::Encoder, pic: &mut FlashPic, more: bool| -> bool {
        let mut more = more;
        for d in playback.half(half) {
            let x = if more { e.next(pic) } else { None };
            more &= x.is_some();
            d.store(to_dac(x.unwrap_or(0)), Relaxed);
        }
        more
    };
    let mut more = fill(&playback, 0, &mut e, pic, true);
    more = fill(&playback, 1, &mut e, pic, more);
    clock::for_audio().await; // PWR-26.4
    if SSTV_STOP.load(Relaxed) || !playback.start() {
        return false;
    }
    let mut stopped = false;
    let mut tail = 2;
    while tail > 0 {
        let Some(half) = wait_dac_half().await else {
            return false;
        };
        if ferrite_core::audio::carrier_gone(crate::chan::RF_STATE.load(Relaxed)) {
            return false;
        }
        if more && SSTV_STOP.load(Relaxed) {
            (more, stopped) = (false, true);
        }
        if more && !pic.prefetch(mode, e.frame()) {
            (more, stopped) = (false, true);
        }
        if more {
            SSTV_FRAME.store(e.frame() as u32, Relaxed);
        } else {
            tail -= 1;
        }
        more = fill(&playback, half, &mut e, pic, more);
    }
    !stopped
}

/// TERM-33, TERM-34: the test signal out of DAC1 until [`TXTEST`] says stop (None); a new generator (Some) takes
/// over from the next half filled, DAC1 still running (the suite's steps). Each generator loops or ends in silence
/// by itself. Then a half of silence, and stopped once that has played. TERM-33.16: the samples through the
/// equaliser asked for (its 380-byte delay line lives here, in the DSP task's future: bench builds only).
#[cfg(all(feature = "tx", feature = "bench-core"))]
async fn play_test(mut g: ferrite_core::txtest::Gen, eq: ferrite_core::txeq::Eq) {
    use ferrite_core::txeq::Fir;
    let Some(mut playback) = audio::Playback::reserve() else { return };
    let mut fir = Fir::new(eq);
    let fill = |playback: &audio::Playback, half: usize, g: Option<&mut ferrite_core::txtest::Gen>, fir: &mut Fir| match g {
        Some(g) => {
            for d in playback.half(half) {
                d.store(to_dac(fir.run(g.sample())), Relaxed);
            }
        }
        None => {
            for d in playback.half(half) {
                d.store(to_dac(0), Relaxed);
            }
        }
    };
    fill(&playback, 0, Some(&mut g), &mut fir);
    fill(&playback, 1, Some(&mut g), &mut fir);
    clock::for_audio().await; // PWR-26.4
    if !playback.start() {
        return;
    }
    loop {
        use embassy_futures::select::{select, Either};
        match select(wait_dac_half(), TXTEST.wait()).await {
            Either::First(Some(half)) => fill(&playback, half, Some(&mut g), &mut fir),
            Either::First(None) => break,
            Either::Second(Some((next, e))) => {
                g = next;
                if e != fir.eq() {
                    fir = Fir::new(e);
                }
            }
            Either::Second(None) => break,
        }
    }
    // Both halves silent, so whichever plays next is mid-scale; then off.
    for _ in 0..2 {
        let Some(half) = wait_dac_half().await else {
            return;
        };
        fill(&playback, half, None, &mut fir);
    }
}
