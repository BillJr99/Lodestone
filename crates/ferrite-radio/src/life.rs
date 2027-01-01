//! The transmit lifecycle shared by the firmware Radio task and the host tests.
//!
//! One owner, one pending-cleanup record, one latch and one exit list: start, edge result, halt,
//! recovery and cancel. The firmware's `Radio` and the host emulation both drive this, so the
//! two cannot drift. The peripherals (the chips, the PA DAC, the pins and the step timer) stay
//! behind [`Hw`]; this module only decides *what* to do and *when* to forget a failure.

use ferrite_core::ft8tx::{self, Req};
use ferrite_core::ssbtx::{KeyUp, Log, Refusal, Step};
use crate::ft8seq::Seq as Ft8;
use crate::ssbseq::{Seq as Ssb, LIMIT_US};

/// A failed exit's cleanup, retained until its writes verify. One record for the whole radio, so
/// a failure on any path (an SSB stop, a failed SSB key-up, an FT8 key-up, an FT8 tick, an FT8
/// stop) can be retried from any later stop.
#[derive(Clone, Copy, Debug)]
pub struct Cleanup {
    /// The transmitting chip.
    pub chip: u8,
    /// The microphone chip (SSB; equal to `chip` for FT8, which has none).
    pub mic_chip: u8,
    /// The exact exit list to re-run.
    pub log: Log,
    /// The list restores a microphone chip: it runs on the SSB runner.
    pub ssb: bool,
}

/// Which sequencer a run is.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Ssb,
    Ft8,
}

/// The lifecycle. `Copy`, so the firmware holds it in `Tx` and the host tests hold one too.
#[derive(Clone, Copy, Debug)]
pub struct Life {
    ssb: Option<Ssb>,
    ft8: Option<Ft8>,
    kind: Option<Kind>,
    chip: u8,
    mic_chip: u8,
    slot: u8,
    reg30: u16,
    /// A failed exit's cleanup, retried until its writes verify.
    pub cleanup: Option<Cleanup>,
    /// The interrupt's stall latch.
    pub stopped: bool,
    /// When the battery was last sampled (us).
    pub batt_us: u32,
    /// The exit list an exiting edge produced, kept so a later halt or retry re-runs it.
    exit: Log,
}

impl Default for Life {
    fn default() -> Self {
        Self::new()
    }
}

impl Life {
    pub fn new() -> Self {
        Life {
            ssb: None,
            ft8: None,
            kind: None,
            chip: 0,
            mic_chip: 0,
            slot: 0,
            reg30: 0,
            cleanup: None,
            stopped: false,
            batt_us: 0,
            exit: Log::new(),
        }
    }

    /// Which run is active, if any.
    pub fn kind(&self) -> Option<Kind> {
        self.kind
    }

    /// Whether either sequencer holds the path.
    pub fn active(&self) -> bool {
        self.ssb.is_some_and(|s| s.active()) || self.ft8.is_some_and(|s| s.active())
    }

    pub fn ssb_active(&self) -> bool {
        self.ssb.is_some_and(|s| s.active())
    }

    pub fn ft8_active(&self) -> bool {
        self.ft8.is_some_and(|s| s.active())
    }

    pub fn chip(&self) -> u8 {
        self.chip
    }

    pub fn mic_chip(&self) -> u8 {
        self.mic_chip
    }

    pub fn slot(&self) -> u8 {
        self.slot
    }

    /// The saved microphone register an SSB exit restores.
    pub fn reg30(&self) -> u16 {
        self.reg30
    }

    /// Lost steps the SSB run has counted, for the screen and the bench log.
    pub fn lost_steps(&self) -> u32 {
        self.ssb.map_or(0, |s| s.lost_steps())
    }

    /// Start an SSB key-up: the key-up list. `path_keyed` is the transmit path's own state.
    pub fn ssb_start(&mut self, slot: u8, k: &KeyUp, path_keyed: bool, reg30: u16, now_us: u32) -> Result<Log, Refusal> {
        let mut seq = Ssb::new();
        let mut up = Log::new();
        seq.start(k, path_keyed, reg30, now_us, LIMIT_US, &mut up)?;
        self.ssb = Some(seq);
        self.kind = Some(Kind::Ssb);
        self.chip = k.tx_chip;
        self.mic_chip = k.mic_chip;
        self.slot = slot;
        self.reg30 = reg30;
        self.exit = Log::new();
        self.cleanup = None;
        self.stopped = false;
        Ok(up)
    }

    /// One SSB running step: the action list. A step that ends the run (the time limit) leaves its
    /// exit list stored, so a later halt or a retry re-runs exactly that list rather than an empty
    /// one. A stopped latch writes nothing.
    pub fn ssb_edge(&mut self, now_us: u32, pcm: i16, env: u8, m: u8) -> Log {
        let Some(seq) = self.ssb.as_mut() else { return Log::new() };
        if !seq.active() || self.stopped {
            return Log::new();
        }
        let out = seq.tick(now_us, pcm, env, m);
        if !seq.active() {
            self.exit = out;
        }
        out
    }

    /// Start an FT8 key-up: the key-up list.
    pub fn ft8_start(&mut self, slot: u8, req: &Req, path_keyed: bool, chip: u8, base_pa: u8, now_ms: u32) -> Result<Log, ft8tx::Refusal> {
        let mut seq = Ft8::new();
        let mut up = Log::new();
        seq.start_at(req, now_ms, path_keyed, chip, base_pa, &mut up)?;
        self.ft8 = Some(seq);
        self.kind = Some(Kind::Ft8);
        self.chip = chip;
        self.mic_chip = chip;
        self.slot = slot;
        self.exit = Log::new();
        self.cleanup = None;
        Ok(up)
    }

    /// One FT8 slot tick: the action list. A tick that ends the run leaves its exit list stored.
    pub fn ft8_tick(&mut self, now_ms: u32) -> Log {
        let Some(seq) = self.ft8.as_mut() else { return Log::new() };
        if !seq.active() {
            return Log::new();
        }
        let out = seq.tick(now_ms);
        if !seq.active() {
            self.exit = out;
        }
        out
    }

    /// The exit list to run: the pending cleanup's list first, then the list an exiting edge
    /// produced, then the sequencer's own exit. Never empty while a run needs one, so an empty
    /// list cannot acknowledge a failed exit.
    pub fn halt(&mut self) -> Log {
        if let Some(c) = self.cleanup {
            return c.log;
        }
        let mut out = Log::new();
        if let Some(seq) = self.ssb.as_mut() {
            seq.stop_now(&mut out);
        }
        if let Some(seq) = self.ft8.as_mut() {
            seq.stop_now(&mut out);
        }
        if !out.is_empty() {
            self.forget();
            return out;
        }
        if !self.exit.is_empty() {
            let out = self.exit;
            self.forget();
            return out;
        }
        // No sequencer state left (a run already exited and its exit ran): a minimal unkey, so a
        // caller always has something to verify.
        let mut o = Log::new();
        o.push(Step::Pa(0));
        o.push(Step::TimerStop);
        o.push(Step::ChipRx(self.chip));
        o.push(Step::Reg(ferrite_core::ssbtx::reg::POWER, 0));
        o
    }

    /// The pending cleanup, if a failed exit is still open.
    pub fn recover(&mut self) -> Option<Cleanup> {
        self.cleanup
    }

    /// Record an exit's result. A failure keeps the exact list and chips until a later run of that
    /// list verifies; a success clears the record. An empty list never clears it.
    pub fn finished(&mut self, log: &Log, ok: bool, chip: u8, mic_chip: u8, ssb: bool) {
        if ok && !log.is_empty() {
            self.cleanup = None;
            self.exit = Log::new();
        } else if !ok {
            self.cleanup = Some(Cleanup { chip, mic_chip, log: *log, ssb });
        }
    }

    /// The interrupt's stall: latch the sequencer. The interrupt itself zeroes the bias; the halt
    /// then runs the sequencer's full exit.
    pub fn stall(&mut self) {
        self.stopped = true;
        if let Some(seq) = self.ssb.as_mut() {
            seq.stall(&mut Log::new());
        }
    }

    /// Clear the latch and the runs, as after a completed halt.
    pub fn latch_clear(&mut self) {
        self.stopped = false;
    }

    /// Drop every run, as at a reset or a mode change.
    pub fn reset(&mut self) {
        *self = Self::new();
    }

    /// The index of the chip-key step in a key-up list, for the pre-key cancellation check.
    pub fn key_step(log: &Log) -> Option<usize> {
        log.iter().position(|s| matches!(s, Step::ChipTx(_)))
    }

    fn forget(&mut self) {
        self.ssb = None;
        self.ft8 = None;
        self.kind = None;
        self.exit = Log::new();
    }
}
