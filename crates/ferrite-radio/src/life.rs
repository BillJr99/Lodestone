//! A transmission owns its sequencer until the exact exit has completed.
use crate::{ft8seq, ssbseq, Hw};
use ferrite_core::ft8tx::{self, Req};
use ferrite_core::msg::{Param, RadioCmd, SLOTS};
use ferrite_core::ssbtx::{reg, KeyUp, Log, Refusal, Step};

#[derive(Clone, Copy, Debug)]
enum Run {
    Ssb(ssbseq::Seq),
    Ft8(ft8seq::Seq),
}

#[derive(Clone, Copy, Debug)]
pub struct Exit {
    pub chip: u8,
    pub mic_chip: u8,
    pub log: Log,
    pub ssb: bool,
}

#[derive(Clone, Copy, Debug, Default)]
enum Phase {
    #[default]
    Idle,
    Setup(Run),
    Keyed(Run),
    Exiting(Exit),
    CleanupPending(Exit),
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Life {
    phase: Phase,
    retry_at: Option<u32>,
    battery_at: u32,
    slot: u8,
}

/// The independent feeder checks both clocks even if Radio never runs again.
#[derive(Clone, Copy)]
pub struct Ft8Guard {
    start: u32,
    last: u32,
}

impl Ft8Guard {
    pub fn new(start: u32) -> Self { Self { start, last: start } }

    pub fn expired(self, now: u32) -> bool {
        now.wrapping_sub(self.last) > 250
            || now.wrapping_sub(self.start) > ft8tx::TONE_COUNT as u32 * ft8tx::SYMBOL_MS + 250
    }

    pub fn watchdog_ok(self, now: u32, stopped: bool, cut: impl FnOnce()) -> bool {
        if stopped || self.expired(now) {
            cut();
            return false;
        }
        true
    }

    pub fn beat(&mut self, now: u32) -> bool {
        if self.expired(now) { return false; }
        self.last = now;
        true
    }
}

impl Life {
    pub fn owns(&self, path_keyed: bool) -> bool {
        path_keyed || !matches!(self.phase, Phase::Idle)
    }

    pub fn new() -> Self { Self::default() }

    pub fn cleanup(&self) -> Option<Exit> {
        if let Phase::CleanupPending(e) = self.phase { Some(e) } else { None }
    }

    pub fn ssb_active(&self) -> bool { matches!(self.phase, Phase::Keyed(Run::Ssb(_))) }
    pub fn ft8_active(&self) -> bool { matches!(self.phase, Phase::Keyed(Run::Ft8(_))) }

    pub fn ssb_start(&mut self, slot: u8, k: &KeyUp, path_keyed: bool, reg30: u16, now_us: u32) -> Result<Log, Refusal> {
        if !matches!(self.phase, Phase::Idle) { return Err(Refusal::InProgress); }
        let mut seq = ssbseq::Seq::new();
        let mut up = Log::new();
        seq.start(k, path_keyed, reg30, now_us, ssbseq::LIMIT_US, &mut up)?;
        self.slot = slot;
        self.phase = Phase::Setup(Run::Ssb(seq));
        Ok(up)
    }

    pub fn ft8_start(&mut self, slot: u8, req: &Req, path_keyed: bool, chip: u8, base_pa: u8, now_ms: u32) -> Result<Log, ft8tx::Refusal> {
        if !matches!(self.phase, Phase::Idle) { return Err(ft8tx::Refusal::InProgress); }
        let mut seq = ft8seq::Seq::new();
        let mut up = Log::new();
        seq.start_at(req, now_ms, path_keyed, chip, base_pa, &mut up)?;
        self.slot = slot;
        self.battery_at = now_ms;
        self.phase = Phase::Setup(Run::Ft8(seq));
        Ok(up)
    }

    pub(crate) fn exit(&mut self) -> Option<Exit> {
        let mut log = Log::new();
        let e = match &mut self.phase {
            Phase::Idle => return None,
            Phase::Exiting(e) | Phase::CleanupPending(e) => *e,
            Phase::Setup(run) | Phase::Keyed(run) => match run {
                Run::Ssb(s) => {
                    s.stop_now(&mut log);
                    Exit { chip: s.chip(), mic_chip: s.mic_chip(), log, ssb: true }
                }
                Run::Ft8(f) => {
                    f.stop_now(&mut log);
                    Exit { chip: f.chip, mic_chip: f.chip, log, ssb: false }
                }
            }
        };
        self.phase = Phase::Exiting(e);
        Some(e)
    }
}

/// Hardware and publication hooks. The order and retry policy belong to the shared runner.
#[allow(async_fn_in_trait)]
pub trait Driver {
    type Io: Hw;
    fn io(&mut self) -> &mut Self::Io;
    fn life(&mut self) -> &mut Life;
    fn cancelled(&mut self, slot: u8) -> bool;
    fn guard(&mut self, ft8: Option<Ft8Guard>);
    fn beat(&mut self, now: u32, sample_battery: bool) -> bool;
    fn reject(&mut self, slot: u8);
    fn disable_ssb(&mut self, index: usize);
    fn retire(&mut self);
    async fn release(&mut self, mic: Option<u8>);
}

pub async fn setup(d: &mut impl Driver, up: &Log) -> bool {
    let Phase::Setup(run) = d.life().phase else { return false };
    let ok = match run {
        Run::Ssb(s) => {
            let slot = d.life().slot;
            let mut ok = true;
            for &step in up.iter() {
                if matches!(step, Step::ChipTx(_)) {
                    if d.cancelled(slot) {
                        ok = false;
                        break;
                    }
                    d.guard(None);
                }
                if ssbseq::step(d.io(), s.chip(), s.mic_chip(), step, ssbseq::Mode::KeyUp).await.is_err() {
                    ok = false;
                    break;
                }
            }
            ok
        }
        Run::Ft8(f) => {
            let slot = d.life().slot;
            let mut armed = false;
            for step in up.iter() {
                if matches!(step, Step::Reg(reg::POWER, ferrite_core::ssbtx::val::POWER_TONE)) {
                    if d.cancelled(slot) { break; }
                    d.guard(Some(Ft8Guard::new(f.start_ms)));
                    armed = true;
                }
                if ft8seq::run_steps(d.io(), f.chip, core::slice::from_ref(step), ft8seq::Mode::KeyUp).await.is_err() {
                    armed = false;
                    break;
                }
            }
            armed
        }
    };
    if ok {
        d.life().phase = Phase::Keyed(run);
    } else {
        finalize(d).await;
    }
    ok
}

/// Zero first. A failed write never skips later steps. Retire the timer only after
/// the transmit chip has acknowledged POWER off, before the receive settling wait.
pub async fn finalize(d: &mut impl Driver) -> bool {
    let Some(e) = d.life().exit() else { return true };
    d.io().pa_zero();
    let ok = if e.ssb {
        let mut ok = true;
        let mut verified = false;
        for &step in e.log.iter() {
            ok &= ssbseq::step(d.io(), e.chip, e.mic_chip, step, ssbseq::Mode::Exit).await.is_ok();
            if let Step::ChipRx(n) = step {
                verified = crate::reg_retry(d.io(), n, ferrite_core::ssbtx::reg::POWER, 0);
                if verified { d.retire(); }
            }
        }
        ok && verified
    } else {
        let mut ok = true;
        for step in e.log.iter() {
            let done = ft8seq::run_steps(d.io(), e.chip, core::slice::from_ref(step), ft8seq::Mode::Exit).await.is_ok();
            if done && matches!(step, Step::Reg(reg::POWER, 0)) { d.retire(); }
            ok &= done;
        }
        ok
    };
    d.release(e.ssb.then_some(e.mic_chip)).await;
    d.life().retry_at = None;
    d.life().phase = if ok { Phase::Idle } else { Phase::CleanupPending(e) };
    ok
}

pub async fn edge(d: &mut impl Driver, now: u32, pcm: i16, bias: u8, m: u8) {
    let Phase::Keyed(Run::Ssb(s)) = &mut d.life().phase else { return };
    let out = s.tick(now, pcm, bias, m);
    let (chip, mic_chip) = (s.chip(), s.mic_chip());
    if !s.active() {
        d.life().phase = Phase::Exiting(Exit { chip, mic_chip, log: out, ssb: true });
    } else if ssbseq::run(d.io(), chip, mic_chip, &out, ssbseq::Mode::KeyUp).await.is_ok() {
        return;
    }
    finalize(d).await;
}

#[derive(PartialEq, Eq, Debug)]
pub enum Turn { Owned, Hf, Receive }

/// Reserve the entire turn, including the last one, before HF, watch or sleep can run.
pub async fn service(d: &mut impl Driver, now: u32, ptt: bool, hf: bool) -> Turn {
    if !d.life().owns(false) { return if hf { Turn::Hf } else { Turn::Receive }; }
    if d.life().cleanup().is_some() {
        // A command can retry sooner. Otherwise leave a full interval between bus attempts.
        let last = *d.life().retry_at.get_or_insert(now);
        if now.wrapping_sub(last) >= 100 && !finalize(d).await {
            d.life().retry_at = Some(now);
        }
    } else if d.life().ft8_active() {
        let sample = now.wrapping_sub(d.life().battery_at) >= 250;
        if sample { d.life().battery_at = now; }
        if ptt || !d.beat(now, sample) { finalize(d).await; } else { tick(d, now).await; }
    }
    Turn::Owned
}

async fn tick(d: &mut impl Driver, now: u32) {
    let Phase::Keyed(Run::Ft8(f)) = &mut d.life().phase else { return };
    let out = f.tick(now);
    let chip = f.chip;
    if !f.active() {
        d.life().phase = Phase::Exiting(Exit { chip, mic_chip: chip, log: out, ssb: false });
    } else if ft8seq::run(d.io(), chip, &out, ft8seq::Mode::Exit).await.is_ok() {
        // As on master, a running tone update retries transient register errors.
        return;
    }
    finalize(d).await;
}

/// The dispatcher remembers whether a tune was managed before calling this gate.
/// Only a fresh request may start a transmission. Never replay one after recovery.
pub async fn command(d: &mut impl Driver, c: RadioCmd, active: u8) -> Option<RadioCmd> {
    use RadioCmd::*;
    let c = match c {
        Tune(freq) => TuneSlot { slot: active, freq },
        TuneManaged { slot, freq } => TuneSlot { slot, freq },
        other => other,
    };
    let life = d.life();
    if matches!(life.phase, Phase::Idle) { return Some(c); }
    let pending = life.cleanup().is_some();
    let slot = life.slot;
    let end = match c {
        Tune(_) | TuneManaged { .. } => unreachable!(),
        TuneSlot { slot: s, .. } => s == slot || s as usize % SLOTS == slot as usize,
        SlotParam { slot: s, param, value } => match param {
            Param::SsbTx => s as usize % SLOTS == slot as usize % SLOTS && value == 0,
            Param::Mode | Param::Bandwidth | Param::RxTone | Param::Clarifier => s == slot,
            Param::Squelch | Param::Power | Param::TxTone | Param::EndTone | Param::BusyLock |
            Param::RxOnly | Param::Offset | Param::Reverse | Param::Split | Param::Tail => false,
        },
        Active(a) => a as usize % SLOTS != active as usize % SLOTS,
        Beep { .. } | Chime { .. } | BootSound { .. } => return None,
        SlotOff(mask) => mask & 1 << slot != 0,
        Transmit { on: true, .. } | PaCalPtt { .. } => life.ft8_active(),
        Ft8Tx(_) => !pending,
        Transmit { on: false, .. } | TransmitData { on: false, .. } | TxCut { .. } | Ft8Stop | Shutdown |
        Broadcast(_) | Hf { .. } | Crossband(_) | SatRx(_) | SatUp(_) |
        Sweep { .. } | ScopeListen { .. } | Counter(_) | Scan { .. } |
        HfSeek { .. } | ToneSearch { .. } => true,
        RxPpm(_) | BatterySave(_) | LowPower(_) | Squelch(_) | Activity | BcastSlot(_) | NearbyCheck { .. } | NearbyRelease(_) | Watch(_) | Awake(_) |
        AprsSlot(_) | ScanRangeSet { .. } | ScanTx(_) | ToneLevel(_) | TxTimeout(_) |
        MicGain(..) | AudioFilters(_) | BeepVol(_) | Vox { .. } | VoxScreen(_) |
        PauseWatch(_) | TransmitData { on: true, .. } | DigiKey { .. } | DigiUnkey(_) | TxPlan { .. } |
        ScanSkip { .. } | ScanSet { .. } | ScanPrio { .. } | ScanChans { .. } |
        ScanResume { .. } | ScanEntry { .. } | ScanEntryLook { .. } | ScanEntryTx { .. } |
        ToneBurst { .. } | Dtmf { .. } | Monitor { .. } | Mute(_) | ScanDir { .. } |
        ScopeCfg { .. } | SweepHold | Lease | Same(_) | DtmfRx(_) | SiOpts(_) |
        TxTones { .. } | CwCall { .. } |
        DtmfTiming { .. } | DtmfSeq { .. } | DtmfSend { .. } | Accessory(_) | SatTone { .. } |
        PaCalArm(_) | PaCalKey => false,
    };
    let request = match c {
        Transmit { slot, on: true } | TransmitData { slot, on: true, .. } | PaCalPtt { slot } => Some(slot),
        Ft8Tx(_) | DigiKey { .. } => Some(active),
        _ => None,
    };
    if end {
        // Store the disable before the first bus operation, even if shutdown stalls.
        if let SlotParam { slot, param: Param::SsbTx, value: 0 } = c {
            d.disable_ssb(slot as usize % SLOTS);
        }
        let ok = finalize(d).await;
        match c {
            Transmit { on: false, .. } | TransmitData { on: false, .. } | TxCut { .. } | Ft8Stop => return None,
            SlotParam { param: Param::SsbTx, value: 0, .. } | Shutdown => return Some(c),
            _ if !ok => {
                d.reject(request.unwrap_or(slot));
                return None;
            }
            _ => {}
        }
    } else if pending {
        if let Some(s) = request {
            d.reject(s);
            return None;
        }
    }
    Some(c)
}

/// Wrapping microsecond clock, sampled by the independent watchdog feeder.
pub fn overdue(now: u32, stalled_at: u32) -> bool {
    now.wrapping_sub(stalled_at) > 250_000
}
