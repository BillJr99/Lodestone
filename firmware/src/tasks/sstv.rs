//! SSTV's side of the UI task (chapter 27a), beside the APRS and decode tasks:
//!
//! - **Receive:** while the SSTV screen is open the DSP task's decoder slot is SSTV's ([`DspCmd::Sstv`]); a mode
//!   started by hand goes as [`DspCmd::SstvForce`]. The watch can claim the decoder on a qualified carrier.
//!   Both owners receive tagged events and pixel rows from the shared DSP arena.
//! - **Send:** the App's picture to send keys the active slot as a data transmission ([`transmit::sstv_key`]);
//!   once the Radio task says it's keyed, the picture goes to the DSP task ([`SSTV_TX`]), and when it's out
//!   ([`SSTV_DONE`]) the slot unkeys. BACK stops it ([`SSTV_STOP`]).

use super::dsp::{SSTV_DONE, SSTV_FRAME, SSTV_STOP, SSTV_TX};
use crate::chan::DSP;
use crate::store::Store;
use core::sync::atomic::Ordering::Relaxed;
use ferrite_app::data::Data;
use ferrite_app::screens::{transmit, Screen};
use ferrite_core::msg::{DspCmd, LiveAll};
use ferrite_app::{App, sstv::{Hunt, Ownership, Phase}};
use ferrite_core::sstv::{Event, Owner, WatchSample, WIDTH};
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering::{Acquire,Release}};
use super::sstv_queue;

static SAMPLE: AtomicU32 = AtomicU32::new(WatchSample::ABSENT.0);
static ENABLED: AtomicBool = AtomicBool::new(false);

fn snapshot() -> WatchSample { WatchSample(SAMPLE.load(Acquire)) }

pub(super) fn put(sample: WatchSample) {
    let old = WatchSample(SAMPLE.swap(sample.0, Release));
    let still_quiet = sample.slot() == 3 && old.slot() == 3 && sample.adc_slot() == old.adc_slot();
    if sample != old && !still_quiet && ENABLED.load(Relaxed) { crate::chan::TERM_WAKE.signal(()); }
}
/// Acquire the live snapshot and its qualified observation in one critical section.
#[inline(never)]
pub(super) fn receive_snapshot(
    rx: &mut embassy_sync::watch::Receiver<'static, embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex, LiveAll, 2>,
    live: &mut LiveAll,
) -> WatchSample {
    critical_section::with(|_| {
        if let Some(current) = rx.try_get() { *live = current; }
        snapshot()
    })
}

/// How long a key-up may take before it counts as refused.
const KEY_WAIT_MS: u32 = 3_000;
/// The longest picture (Martin M1, 115 s) and some: a DSP task that never answers unkeys anyway.
const PLAY_WAIT_MS: u32 = 140_000;
/// SSTV-5: how long a send waits for the store's queued work (a slot's erase as the screen opens, about 2 s) before
/// keying, so the picture's rows can be read as it goes; after this it goes anyway.
const STORE_WAIT_MS: u32 = 5_000;
/// BACK (or a carrier that went) unkeys this long after the stop was asked, so a dead playback cannot hold the
/// carrier for the whole picture.
const BACK_UNKEY_MS: u32 = 250;

enum Tx {
    Idle,
    Keying { at_ms: u32, send: ferrite_core::sstv::Send, slot: u8 },
    Playing { at_ms: u32, slot: u8 },
    Stopping,
}

pub struct Sstv {
    hunt: Hunt,
    ownership: Ownership,
    // A tag is accepted only after its Start. 0xff remains a valid tag.
    picture: Option<u8>,
    prepare_spare: bool,
    /// M4: the capture profile's mode has been sent for this watch claim.
    watch_forced: bool,
    tx: Tx,
    /// When a send started waiting for the store (SSTV-5), if it is.
    wait_ms: Option<u32>,
    /// When BACK or a lost carrier first asked a playing picture to stop, and the unkey deadline.
    stop: ferrite_core::audio::StopWatch,
}

impl Sstv {
    pub fn new(enabled: bool) -> Self {
        ENABLED.store(enabled, Relaxed);
        Sstv { hunt: Hunt::new(), ownership: Ownership::new(), picture: None, prepare_spare: false, watch_forced: false, tx: Tx::Idle, wait_ms: None, stop: ferrite_core::audio::StopWatch::new(BACK_UNKEY_MS) }
    }

    /// Whether the next turn has anything to do (the screen open, a picture going out, news waiting).
    pub fn due(&self, app: &App) -> bool {
        app.sstv.open || !matches!(self.tx, Tx::Idle) || app.sstv.send.is_some() || !sstv_queue::empty()
            || app.settings().sstv_watch || ENABLED.load(Relaxed) || !self.ownership.settled(sstv_queue::applied().0)
    }

    pub fn fresh(&self) -> bool { ENABLED.load(Relaxed) && { let id = snapshot().id(); id != 0 && id != self.hunt.sample } }

    pub fn remaining(&self, now: u32) -> Option<u32> { self.hunt.remaining(now) }

    fn release(&mut self, app: &mut App, store: &Store) {
        self.watch_forced = false;
        self.hunt.release();
        self.stop_capture(app, store);
    }

    fn stop_capture(&mut self, app: &mut App, store: &Store) {
        self.picture = None;
        self.ownership.want(Owner::Off);
        if app.sstv.watch_claimed() {
            app.sstv_hunt_end(store, false);
            app.sstv.set_watch_claimed(false);
        }
    }

    #[inline(never)]
    fn receive(&mut self, app: &mut App, store: &Store, live: &LiveAll, now: u32, sample: WatchSample) {
        app.sstv_watch_feedback(store);
        let enabled = app.settings().sstv_watch;
        if ENABLED.swap(enabled, Relaxed) != enabled { self.prepare_spare = enabled; }
        if self.prepare_spare && store.idle() && !app.sstv.open && app.sstv.rx.is_none() {
            self.prepare_spare = false;
            app.sstv_watch_enable(store);
        }
        let (applied, demand) = sstv_queue::applied();
        let (hard, soft) = app.sstv_watch_gates(live);
        let soft = soft || demand;
        self.hunt.observe(sample, hard || sample.adc_slot() != app.active(), soft, now);
        if self.ownership.rejected(applied) { self.release(app, store); }
        else if self.hunt.phase == Phase::Idle && app.sstv.watch_claimed() { self.stop_capture(app, store); }
        let want = if app.sstv.open {
            // The previous writer's header and rows must reach flash before manual preparation.
            app.sstv_prepare(store);
            if app.sstv.prep { Owner::Off } else { Owner::Manual }
        } else if self.hunt.phase != Phase::Idle { Owner::Watch } else { Owner::Off };
        self.ownership.transition(want, applied);
        self.ownership.synchronize(applied, |lease| DSP.try_send(DspCmd::Sstv(lease)).is_ok());
        app.sstv.set_watch_claimed(want == Owner::Watch && self.ownership.granted(applied));
        if !self.ownership.granted(applied) {
            self.picture = None;
            return;
        }
        if want == Owner::Watch {
            self.hunt.applied(now);
            // M4: the capture profile waits for its one mode in the watch too; Auto sends nothing.
            if !self.watch_forced {
                self.watch_forced = app.sstv_profile_vis().is_none_or(|vis| DSP.try_send(DspCmd::SstvForce { vis, generation: applied.generation }).is_ok());
            }
        } else {
            self.watch_forced = false;
        }
        if want == Owner::Manual {
            if let Some(vis) = app.sstv.force {
                if DSP.try_send(DspCmd::SstvForce { vis, generation: applied.generation }).is_ok() { app.sstv.force = None; }
            }
        }
        self.drain(app, store, live, sample, now);
    }

    #[inline(never)]
    fn drain(&mut self, app: &mut App, store: &Store, live: &LiveAll, sample: WatchSample, now: u32) {
        let mut row = [0; WIDTH];
        while let Some((tag, ev, valid)) = sstv_queue::take(&mut row) {
            let (lease, demand) = sstv_queue::applied();
            if !self.ownership.granted(lease) || lease.generation & 15 != tag >> 4 { continue; }
            let watch = lease.owner == Owner::Watch;
            if watch && (snapshot().epoch() != sample.epoch() || self.hunt.remaining(embassy_time::Instant::now().as_millis() as u32) == Some(0)) {
                self.release(app, store);
                break;
            }
            if let Event::Start(vis) = ev {
                if watch {
                    if self.hunt.phase == Phase::Picture { self.release(app, store); break; }
                    let Some(slot) = live.slots.get(sample.slot() as usize) else {
                        self.release(app, store);
                        break;
                    };
                    let freq = slot.freq;
                    let enqueue = |header| critical_section::with(|_| {
                        let now = embassy_time::Instant::now().as_millis() as u32;
                        sstv_queue::applied() == (lease, false)
                            && self.hunt.admits_start(snapshot(), now)
                            && store.picture_watch(header)
                    });
                    if demand || app.sstv_watch_gates(live).1 || !app.sstv_watch_start_with(store, vis, freq, enqueue) {
                        self.release(app, store); break;
                    }
                    self.hunt.progress(Phase::Picture, now);
                } else { app.sstv_event(ev, &row, store); }
                self.picture = Some(tag);
                continue;
            }
            if self.picture != Some(tag) { continue; }
            if let Event::End(whole) = ev {
                self.picture = None;
                if watch {
                    app.sstv_hunt_end(store, whole);
                    self.hunt.progress(Phase::Between, now);
                    if demand || app.sstv_watch_gates(live).1 { self.release(app, store); break; }
                } else { app.sstv_event(ev, &row, store); }
            } else if let Event::Line(y, _) = ev {
                if watch {
                    if !valid || !app.sstv_watch_line(store, y, &row) { self.release(app, store); break; }
                    self.hunt.progress(Phase::Picture, now);
                } else if valid { app.sstv_event(ev, &row, store); }
            }
        }
    }

    /// One turn of the UI task's loop.
    #[inline(never)]
    pub fn poll(&mut self, app: &mut App, store: &Store, live: &LiveAll, now_ms: u32, sample: WatchSample) {
        if app.sstv.watch_claimed() && app.sstv.open { self.release(app, store); }
        // SSTV-1: the screen gone (BACK, or something took its place) and nothing going out: the decoders back
        if app.sstv.open && !matches!(app.screen(), Screen::Sstv(_)) && matches!(self.tx, Tx::Idle) && app.sstv.send.is_none() {
            app.sstv_close(store);
        }
        self.receive(app, store, live, now_ms, sample);
        if app.sstv.send.is_none() {
            self.wait_ms = None;
        }
        match self.tx {
            Tx::Idle => {
                if let Some(send) = app.sstv.send {
                    // the store busy (an erase): its reads fail meanwhile and the rows would go out grey
                    let since = *self.wait_ms.get_or_insert(now_ms);
                    if store.has_jobs() && !app.sstv.stop && now_ms.wrapping_sub(since) < STORE_WAIT_MS {
                        return;
                    }
                    self.wait_ms = None;
                    // Frozen at confirmation: another slot, a changed frequency, a shorter timeout or the
                    // ARISS profile on C cancels the send with the reason instead of keying anything else.
                    let (slot, freq) = app.sstv.at;
                    let stale: Option<&[u8]> = if app.active() != slot {
                        Some(b"slot changed")
                    } else if transmit::tx_freq(app, slot) != freq {
                        Some(b"frequency changed")
                    } else if ferrite_app::sstv::mode_secs(send.vis) > app.settings().tx_timeout_s() {
                        Some(b"timeout too short")
                    } else if slot == ferrite_app::aprs::APRS_SLOT && app.ariss_active() {
                        Some(b"ARISS listening on C")
                    } else {
                        None
                    };
                    if let Some(why) = stale.filter(|_| !app.sstv.stop) {
                        app.sstv.send = None;
                        transmit::not_sent(app, b"SSTV", why);
                        return;
                    }
                    let power = app.slot(slot).cfg().power;
                    if app.sstv.stop || !transmit::sstv_key(app, slot, power) {
                        app.sstv.send = None;
                    } else {
                        self.tx = Tx::Keying { at_ms: now_ms, send, slot };
                    }
                }
            }
            Tx::Keying { at_ms, send, slot } => {
                if app.sstv.stop || now_ms.wrapping_sub(at_ms) > KEY_WAIT_MS {
                    transmit::data_unkey(app, slot);
                    app.sstv.send = None;
                    app.sstv.stop = false;
                    self.tx = Tx::Idle;
                } else if live.tx.keyed && live.tx.slot == slot {
                    SSTV_DONE.reset();
                    SSTV_STOP.store(false, Relaxed);
                    SSTV_TX.signal(send);
                    app.sstv.send = None;
                    app.sstv_sending(&send);
                    self.stop.reset();
                    self.tx = Tx::Playing { at_ms: now_ms, slot };
                }
            }
            Tx::Playing { at_ms, slot } => {
                let mut stop_asked = false;
                if app.sstv.stop {
                    SSTV_STOP.store(true, Relaxed);
                    stop_asked = true;
                }
                app.sstv.frame = SSTV_FRAME.load(Relaxed) as u16;
                // SSTV-5.4: the timeout or the battery unkeyed it: the picture stops too
                if !live.tx.keyed {
                    SSTV_STOP.store(true, Relaxed);
                    stop_asked = true;
                }
                if stop_asked {
                    self.stop.ask(now_ms);
                }
                let done = SSTV_DONE.try_take();
                if let Some(whole) = done {
                    transmit::data_unkey(app, slot);
                    app.sstv_sent(whole);
                    app.sstv.stop = false;
                    self.stop.reset();
                    self.tx = Tx::Idle;
                } else if self.stop.unkey(now_ms) {
                    // BACK, or a carrier that went: unkey even if the DSP task never answers.
                    transmit::data_unkey(app, slot);
                    // Wait for the old DSP completion before admitting another picture.
                    self.tx = Tx::Stopping;
                } else if now_ms.wrapping_sub(at_ms) > PLAY_WAIT_MS {
                    SSTV_STOP.store(true, Relaxed);
                    transmit::data_unkey(app, slot);
                    // Wait for the old DSP completion before admitting another picture.
                    self.tx = Tx::Stopping;
                }
            }
            Tx::Stopping => {
                if SSTV_DONE.try_take().is_some() {
                    app.sstv_sent(false);
                    app.sstv.stop = false;
                    self.tx = Tx::Idle;
                }
            }
        }
    }
}
