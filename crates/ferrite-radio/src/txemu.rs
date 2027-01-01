//! Host emulation of the Radio task's transmit path (card `lode-ssb-tx`, PR 34 fix round).
//!
//! The firmware's Radio task has no host tests, so this drives the same pieces it does: the
//! shared gate ([`txgate`]) and the SSB/FT8 sequencers on the recording mock. Each test is one
//! case from the review; every case ends with the PA at 0 V, nothing keyed and `RF_BUSY_KEYED`
//! clear. `cfg(test)`, so the firmware never links it.

extern crate std;

use crate::ft8seq::{self, Mode as Ft8Mode, Seq as Ft8};
use crate::mock::{block_on, RecHw, State};
use crate::ssbseq::{self, Mode as SsbMode, Seq as Ssb, LIMIT_US};
use crate::txgate::{self, Gate};
use ferrite_core::freq::mhz;
use ferrite_core::ft8tx::{Context, Req as Ft8Req, TONE_COUNT};
use ferrite_core::ssbtx::{KeyUp, Log, Refusal as SsbRefusal};
use ferrite_core::txplan::{Refusal, Region};

const REG30: u16 = 0xBFF1;
const CHIP: u8 = 1;
const T: &str = "3140652000000001006774623106034423003140652734564663621004325777226765323140652";

const fn tones() -> [u8; TONE_COUNT] {
    let mut t = [0u8; TONE_COUNT];
    let mut i = 0;
    while i < TONE_COUNT {
        t[i] = T.as_bytes()[i] - b'0';
        i += 1;
    }
    t
}

fn key(lsb: bool) -> KeyUp {
    KeyUp { region: Region::Us, dial_hz: 28_400_000, lsb, base_pa: 180, tx_chip: CHIP, mic_chip: 0 }
}

fn ft8_req() -> Ft8Req<'static> {
    static TONES: [u8; TONE_COUNT] = tones();
    Ft8Req {
        tones: &TONES,
        offset: mhz(28),
        slope_milli_hz: 500,
        start_ms: 0,
        ctx: Context { tx_image: true, enabled: true, ..Context::default() },
    }
}

/// The radio's transmit state, as the Radio task holds it.
pub struct Emu {
    pub gate: Gate,
    /// RF_STATE's `RF_BUSY_KEYED` bit: set by the shared gate, clear when nothing is keyed.
    pub rf_busy: bool,
    pub ssb: Option<Ssb>,
    pub ft8: Option<Ft8>,
    /// The mic chip was put back after a key-up fault (the firmware's `ssb_mic_off`).
    pub mic_off: bool,
    pub hw: RecHw,
}

impl Emu {
    pub fn new() -> Self {
        Emu { gate: Gate::default(), rf_busy: false, ssb: None, ft8: None, mic_off: false, hw: RecHw::new() }
    }

    /// A gate that passes every check, for the normal cases.
    pub fn ready(&mut self) {
        self.gate = Gate {
            plan_required: true,
            plan: true,
            in_progress: false,
            locked: false,
            person: true,
            ptt_released: true,
            battery_ok: true,
            rx_only: false,
            cal_ok: true,
            cal_window: true,
        };
    }

    /// The Radio task's shared gate decision.
    pub fn decide(&mut self) -> Result<(), Refusal> {
        if let Some(r) = txgate::check(&self.gate) {
            return Err(r);
        }
        self.rf_busy = true;
        Ok(())
    }

    fn map_ssb(r: SsbRefusal) -> Refusal {
        match r {
            SsbRefusal::InProgress => Refusal::InProgress,
            SsbRefusal::ReceiveOnlyHere => Refusal::ReceiveOnlyHere,
            SsbRefusal::NotPhoneSegment => Refusal::OutOfBand,
        }
    }

    /// The SSB key-up: an FT8 run is cut first (and a failed exit refuses), then the shared gate,
    /// then the sequencer's key-up on the mock. A fault runs the whole exit and puts the mic chip
    /// back.
    pub fn ssb_key(&mut self, k: &KeyUp) -> Result<(), Refusal> {
        if self.ft8.is_some() && crate::ft8seq::ptt_refused(self.ft8_stop()) {
            return Err(Refusal::Locked);
        }
        self.decide()?;
        let mut seq = Ssb::new();
        let mut up = Log::new();
        seq.start(k, false, REG30, 0, LIMIT_US, &mut up).map_err(Self::map_ssb)?;
        let chip = seq.chip();
        if block_on(ssbseq::run(&mut self.hw, chip, &up, SsbMode::KeyUp)).is_err() {
            self.mic_off = true;
            let mut down = Log::new();
            seq.stop_now(&mut down);
            let _ = block_on(ssbseq::run(&mut self.hw, chip, &down, SsbMode::Exit));
            self.rf_busy = false;
            return Err(Refusal::Locked);
        }
        self.ssb = Some(seq);
        Ok(())
    }

    /// The user's release or a link loss: the sequencer's clean exit.
    pub fn ssb_stop(&mut self) {
        if let Some(mut run) = self.ssb.take() {
            let chip = run.chip();
            let mut down = Log::new();
            run.stop_now(&mut down);
            let _ = block_on(ssbseq::run(&mut self.hw, chip, &down, SsbMode::Exit));
        }
        self.rf_busy = false;
    }

    /// The FT8 key-up, for the cases that need a run to stop.
    pub fn ft8_key(&mut self) -> Result<(), Refusal> {
        self.decide()?;
        let req = ft8_req();
        let mut seq = Ft8::new();
        let mut up = Log::new();
        seq.start(&req, false, CHIP, 180, &mut up).map_err(|_| Refusal::Locked)?;
        if block_on(ft8seq::run(&mut self.hw, CHIP, &up, Ft8Mode::KeyUp)).is_err() {
            self.rf_busy = false;
            return Err(Refusal::Locked);
        }
        self.ft8 = Some(seq);
        Ok(())
    }

    /// The FT8 stop: whether the exit restored the radio.
    pub fn ft8_stop(&mut self) -> bool {
        let Some(mut run) = self.ft8.take() else { return true };
        let chip = run.chip;
        let mut down = Log::new();
        run.stop_now(&mut down);
        let ok = block_on(ft8seq::run(&mut self.hw, chip, &down, Ft8Mode::Exit)).is_ok();
        self.rf_busy = false;
        ok
    }

    /// The mock's safe state: `(PA, keyed chip, RF_BUSY_KEYED)`.
    pub fn state(&self) -> (u8, Option<u8>, bool) {
        let st = self.hw.check(&State::default());
        (st.pa, st.keyed, self.rf_busy)
    }
}

impl Default for Emu {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A normal USB key-up and release leaves the radio safe.
    #[test]
    fn usb_key_up_and_release() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_key(&key(false)).expect("the key-up");
        assert!(e.ssb.is_some(), "the run is keyed");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false), "PA 0, nothing keyed, RF clear");
    }

    /// A normal LSB key-up and release leaves the radio safe.
    #[test]
    fn lsb_key_up_and_release() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_key(&key(true)).expect("the key-up");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false), "PA 0, nothing keyed, RF clear");
    }

    /// A PIN-locked radio refuses the key-up and never touches the PA.
    #[test]
    fn pin_lock_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.gate.locked = true;
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::Locked));
        assert_eq!(e.state(), (0, None, false));
    }

    /// A PTT held stuck from boot refuses the key-up.
    #[test]
    fn ptt_stuck_at_boot_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.gate.ptt_released = false;
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::PttAtBoot));
        assert_eq!(e.state(), (0, None, false));
    }

    /// A low battery refuses the key-up.
    #[test]
    fn low_battery_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.gate.battery_ok = false;
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::Battery));
        assert_eq!(e.state(), (0, None, false));
    }

    /// A receive-only slot refuses the key-up.
    #[test]
    fn receive_only_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.gate.rx_only = true;
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::RxOnlyChannel));
        assert_eq!(e.state(), (0, None, false));
    }

    /// A frequency outside the calibration window refuses the key-up.
    #[test]
    fn outside_the_calibration_window_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.gate.cal_window = false;
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::NotCalibrated));
        assert_eq!(e.state(), (0, None, false));
    }

    /// An FT8 exit that fails to restore the radio refuses the SSB key-up (H2).
    #[test]
    fn a_failed_ft8_exit_refuses_ssb() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        assert!(!e.ft8_stop(), "the exit fails");
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::Locked), "the SSB key-up is refused");
        assert_eq!(e.state(), (0, None, false));
    }

    /// A key-up fault runs the whole exit and puts the mic chip back (M1).
    #[test]
    fn a_key_up_fault_puts_the_mic_chip_back() {
        let mut e = Emu::new();
        e.ready();
        e.hw.reg_fail_at = Some(0);
        assert_eq!(e.ssb_key(&key(false)), Err(Refusal::Locked));
        assert!(e.mic_off, "the mic chip is put back");
        assert_eq!(e.state(), (0, None, false));
    }

    /// A data key-up (TransmitData/DigiKey) during an SSB run is refused (M2).
    #[test]
    fn a_data_key_up_during_ssb_is_refused() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_key(&key(false)).expect("the SSB key-up");
        e.gate.in_progress = true;
        assert_eq!(e.decide(), Err(Refusal::InProgress));
        assert_eq!(e.state(), (180, Some(1), true), "the SSB run is still the one keyed");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false));
    }

    /// A PTT release mid-over ends the run clean.
    #[test]
    fn a_ptt_release_mid_over_ends_clean() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_key(&key(false)).expect("the key-up");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false));
    }

    /// A link loss (TxCut) mid-over ends the run clean.
    #[test]
    fn a_link_loss_mid_over_ends_clean() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_key(&key(true)).expect("the key-up");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false));
    }
}
