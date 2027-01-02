//! The APRS task (manual chapter 25, roadmap 5b-5d), run by the UI task beside the App and the store it feeds,
//! as the simulators run theirs: frames from the DSP task's decoder go to [`AprsLive`] (the heard list, messages
//! to us into the inbox and the log, acks), and once a second it may give a frame to send (an ack, a digipeat,
//! one of ours, a beacon), which goes out as a data transmission on slot C:
//!
//! 0. APRS-10, APRS-29 (decision 181): the frame waits for a clear moment on the APRS frequency (p-persistence on
//!    C's squelch, [`ClearWait`]) for up to 5 s, else it isn't sent;
//! 1. [`transmit::data_key`]: the automatic transmission's checks (TX-35, APRS-8, APRS-10), then the data key-up
//!    at the APRS power (0 5 6 3, default Low);
//! 2. once the Radio task says slot C is keyed, the frame to the DSP task ([`AFSK_TX`]), which plays it from the TX
//!    delay's flags (the key-up's ramp fits in them);
//! 3. when it's out ([`AFSK_DONE`]), the unkey. A key-up the Radio task refuses, or a frame that never finishes,
//!    unkeys after a timeout.
//!
//! The decoder runs while APRS mode is on (APRS-16), and without it while a slot on a channel flagged APRS is
//! the active one (APRS-22: decode only, nothing sent). With APRS mode off and automatic beacons on (APRS-29),
//! beacons alone go out, on C. KISS frames wait in a queue of 8 (`kiss::Tnc`). The digipeater
//! follows 0 5 7 (off by default, APRS-12, APRS-26).

use super::dsp::{Frame, Heard, AFSK_DONE, AFSK_TX, APRS_RX};
use crate::chan::DSP;
use crate::store::Store;
use ferrite_app::aprs_live::uaprs::kiss;
use ferrite_app::aprs_live::{Clear, ClearWait, Sending, CLEAR_WAIT_MS, FRAME_MAX};
const _: () = assert!(FRAME_MAX == kiss::FRAME_MAX);
use ferrite_app::data::{Data, Event, MsgState, Src};
use ferrite_app::screens::{msgs, transmit};
use ferrite_app::App;
use ferrite_core::msg::{DecoderKind, DspCmd, LiveAll};
use ferrite_core::txplan;
use ferrite_ui::text::Buf;

/// APRS mode's slot (APRS-15).
const SLOT_C: u8 = 2;
/// The Radio task keys within this long, or it refused.
const KEY_WAIT_MS: u32 = 1_500;
/// The longest frame (330 bytes at 1200 Bd, about 2.2 s) after up to 2.55 s of flags, with margin.
const PLAY_WAIT_MS: u32 = 6_000;
/// KISS-2's TX delay default, 300 ms (the app may change it); the APRS task's own frames use it too.
const TXDELAY_10MS: u8 = 30;
/// KISS drops reach the event log at most this often.
const KISS_REPORT_MS: u32 = 5_000;

enum Tx {
    Idle,
    /// [`Aprs::frame`] (a `what`) waits for a clear moment (APRS-10, APRS-29).
    Clearing { what: &'static str },
    /// Waiting for the Radio task's answer. Record the old refusal count so a stale refusal is ignored.
    Keying { at_ms: u32, what: &'static str, refusals: u8 },
    Playing { at_ms: u32 },
}

#[cfg(all(feature = "tx", feature = "digi-eval"))]
type DigiContext = (Buf<10>, ferrite_core::freq::Freq10, u8, txplan::Region);

#[cfg(all(feature = "tx", feature = "digi-eval"))]
struct DigiOwner {
    context: Option<DigiContext>,
    route: u32,
    pending_id: u16,
    playing: bool,
    waiting: bool,
    clearing: bool,
}

pub struct Aprs {
    on: bool,
    ariss_rx: bool,
    last_s: u32,
    tx: Tx,
    /// The frame being sent.
    frame: Frame,
    /// The frame in `frame` went out on the air this turn, or was dropped with the engine told: the App's
    /// engine may build the next one. The drive loop consumes it ([`Self::packet_keyed`]).
    packet_keyed: bool,
    /// The KISS TNC (chapter 26): the cable's bytes in, the app's settings, the frames waiting to go (a queue of
    /// 8, each with its 5 s from the moment it is next to go), the drop counts, and its channel access.
    kiss: kiss::Tnc,
    /// The clock of the last KISS byte, for a frame queued in the middle of a turn.
    now_ms: u32,
    access: kiss::Access,
    clear: ClearWait,
    seed: u32,
    #[cfg(all(feature = "tx", feature = "digi-eval"))]
    digi: DigiOwner,
}

impl Aprs {
    pub fn new() -> Self {
        let params = kiss::Params { tx_delay: TXDELAY_10MS, ..kiss::Params::default() };
        Aprs { on: false, ariss_rx: false, last_s: u32::MAX, tx: Tx::Idle, frame: Frame { digi_id: 0, len: 0, txdelay_10ms: 0, txtail_10ms: 0, fx25: 0, level: 1, b: [0; FRAME_MAX] }, packet_keyed: false, kiss: kiss::Tnc::new(params), now_ms: 0, access: kiss::Access::default(), clear: ClearWait::default(), seed: 0x2545_F491,
            #[cfg(all(feature = "tx", feature = "digi-eval"))]
            digi: DigiOwner { context: None, route: 0, pending_id: 0, playing: false, waiting: false, clearing: false },
        }
    }

    #[cfg(all(feature = "tx", feature = "digi-eval"))]
    fn full_route(&mut self, app: &App, store: &Store, me: Buf<10>, programming: bool) -> Option<u32> {
        use core::sync::atomic::Ordering::Acquire;
        let eligible = app.full_digi_armed() && transmit::full_digi_rf_allowed(app)
            && !programming && store.idle() && !me.is_empty();
        let context = (me, app.aprs_freq(), app.aprs_cfg().digi, app.settings().tx_region());
        if !eligible || self.digi.context.is_some_and(|old| old != context) {
            self.digi.context = None;
            return None;
        }
        self.digi.context = Some(context);
        if self.digi.pending_id != 0 {
            return Some(self.digi.route);
        }
        let epoch = crate::chan::DIGI_RX_EPOCH.load(Acquire);
        (epoch != 0).then_some(epoch)
    }

    #[cfg(all(feature = "tx", feature = "digi-eval"))]
    #[inline(never)]
    fn poll_full_digi(&mut self, app: &mut App, store: &Store, live: &LiveAll, now: u32, route: Option<u32>) -> bool {
        use core::sync::atomic::Ordering::{Acquire, Release};
        use crate::chan::{DIGI_TX_HOLD, DIGI_TX_PERMIT, DIGI_TX_ROUTE, DIGI_TX_STATUS};
        use ferrite_app::aprs_digi::{DigiIn, DigiOut};
        let aprs = &store.extra.aprs;
        let id = self.digi.pending_id;
        let reply = DIGI_TX_STATUS.load(Acquire);
        let keyed = id != 0 && reply as u16 == id && reply >> 16 == 1;
        let closed = id != 0 && reply as u16 == id && reply >> 16 > 1;
        if closed {
            DIGI_TX_PERMIT.store(0, Release);
            match reply >> 16 {
                2 => {
                    aprs.full_digi(DigiIn::Unkeyed { id: u32::from(id) }, now, &mut self.frame.b);
                    DIGI_TX_HOLD.store(false, Release);
                }
                4 => {
                    aprs.full_digi(DigiIn::Refused { id: u32::from(id) }, now, &mut self.frame.b);
                    DIGI_TX_HOLD.store(false, Release);
                }
                _ => return true, // uncertain RF-off: preserve the programming hold
            }
            self.digi.pending_id = 0;
            self.digi.playing = false;
            self.frame.digi_id = 0;
            return false;
        }
        if route.is_none() && id != 0 {
            DIGI_TX_PERMIT.store(0, Release);
        }
        let ready = id == 0 && route.is_some() && aprs.full_digi_waiting(now);
        if ready && !self.digi.clearing {
            self.clear.start(now);
            self.digi.clearing = true;
        }
        let clear = if ready && !app.tx_busy() {
            let r = self.random();
            matches!(self.clear.poll(now, live.slots[SLOT_C as usize].carrier, r), Clear::Send)
        } else {
            false
        };
        let mut input = DigiIn::Poll { route, channel_clear: clear };
        if id != 0 && super::dsp::DIGI_AFSK_DONE.try_take() == Some(id) {
            input = DigiIn::Done { id: u32::from(id) };
        } else if keyed && !self.digi.playing && route.is_some() {
            aprs.full_digi(DigiIn::Accepted { route, id: u32::from(id) }, now, &mut self.frame.b);
            input = DigiIn::Keyed { route, id: u32::from(id) };
        }
        match aprs.full_digi(input, now, &mut self.frame.b) {
            DigiOut::RequestKey { id, .. } => {
                let id = id as u16;
                self.digi.pending_id = id;
                self.digi.route = route.unwrap_or(0);
                self.digi.clearing = false;
                DIGI_TX_HOLD.store(true, Release);
                DIGI_TX_STATUS.store(0, Release); // A new request starts without a report, even if the ID wrapped.
                DIGI_TX_ROUTE.store(self.digi.route, Release);
                DIGI_TX_PERMIT.store(id, Release);
                if !transmit::full_digi_key(app, id, store.aprs_cfg().power, now) {
                    DIGI_TX_PERMIT.store(0, Release);
                    DIGI_TX_HOLD.store(false, Release);
                    aprs.full_digi(DigiIn::Refused { id: u32::from(id) }, now, &mut self.frame.b);
                    self.digi.pending_id = 0;
                }
            }
            DigiOut::Unkey { id } => {
                DIGI_TX_PERMIT.store(0, Release);
                transmit::full_digi_unkey(app, id as u16);
            }
            DigiOut::Play(len) => {
                self.frame.len = len as u16;
                self.frame.digi_id = id;
                self.frame.fx25 = 0;
                self.frame.txdelay_10ms = store.aprs_cfg().txdelay_10ms();
                self.frame.txtail_10ms = 0;
                self.frame.level = store.aprs_cfg().tx_level.min(2);
                AFSK_TX.signal(self.frame);
                self.digi.playing = true;
            }
            DigiOut::Drop => self.digi.clearing = false,
            DigiOut::None => {}
        }
        self.digi.waiting = aprs.full_digi_pending();
        self.digi.pending_id != 0
    }

    /// The packet terminal's screen is up and no KISS session owns C (M5 slice 3): the terminal's session holds C.
    pub fn packet_active(&self, app: &App) -> bool {
        app.screen_packet() && !app.kiss_on() && !app.low_power()
    }

    /// Consume the completion of one offer. Both key-up and a dropped attempt release the offer.
    pub fn packet_keyed(&mut self) -> bool {
        core::mem::take(&mut self.packet_keyed)
    }

    /// Take the packet session's next frame from the App's engine, unless one is already on its way out: the
    /// frame waits for a clear channel and keys the same data path an APRS frame does (PLAN 3.1), so the region,
    /// dry-TX and auto-TX rules apply. It is plain AX.25: a connected session has no FX.25. The take is refused
    /// while the last frame is still being handed over ([`Self::packet_keyed`]), while this task's transmitter
    /// is busy, or while the app's is. A busy transmitter leaves the offer for the next turn,
    /// and a frame already keying or playing is never overwritten.
    pub fn packet_take(&mut self, app: &mut App, store: &Store, live: &LiveAll, now_ms: u32) -> bool {
        if self.packet_keyed || !matches!(self.tx, Tx::Idle) || app.tx_busy() {
            return false; // handoff pending, ours in flight, or C owned elsewhere: hold, do not re-offer
        }
        let Some((frame, len)) = app.packet_take() else { return false };
        let len = len.min(FRAME_MAX);
        self.frame = Frame { digi_id: 0, len: len as u16, txdelay_10ms: store.aprs_cfg().txdelay_10ms(), txtail_10ms: 0, fx25: 0, level: 1, b: [0; FRAME_MAX] };
        self.frame.b[..len].copy_from_slice(&frame[..len]);
        self.clear.start(now_ms);
        self.tx = Tx::Clearing { what: "Packet" };
        let _ = live;
        true
    }

    /// A byte from the KISS port, the cable or Bluetooth (KISS-6; TERM-2's route on the cable). KISS-11: one port,
    /// port 0, frames of 15 to 328 bytes. KISS-12: only data acts; settings change the TNC's parameters, hardware
    /// commands do nothing, and Return (0xFF) leaves KISS mode (taken up in [`Aprs::poll`]). A frame behind a full
    /// queue is counted and reported to the event log, never to the host (a standard client would not understand).
    pub fn kiss_in(&mut self, b: u8) {
        self.kiss.byte_in(b, self.now_ms);
    }

    /// A random byte for p-persistence (xorshift).
    fn random(&mut self) -> u8 {
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 17;
        self.seed ^= self.seed << 5;
        self.seed as u8
    }

    /// PWR-26.15: something waits for this turn now (a frame heard, a KISS frame, one being sent), not only on the
    /// once-a-second turn.
    pub fn due(&self) -> bool {
        self.busy() || !self.kiss.is_empty() || !APRS_RX.is_empty()
    }

    /// A frame is being keyed or played: the UI task turns faster meanwhile.
    pub fn busy(&self) -> bool {
        #[cfg(all(feature = "tx", feature = "digi-eval"))]
        if self.digi.pending_id != 0 || self.digi.waiting {
            return true;
        }
        !matches!(self.tx, Tx::Idle)
    }

    /// One turn of the UI task's loop.
    #[inline(never)] // its frames and buffers in its own stack frame, not the UI task's (SBAR-23)
    pub fn poll(&mut self, app: &mut App, store: &Store, live: &LiveAll, dev: &ferrite_core::msg::Device, now_ms: u32, programming: bool) {
        let extra = &store.extra;
        extra.aprs.readings(dev.battery_mv, dev.mcu_temp, app.aprs_freq()); // APRS-54: the values in our position reports
        let me = app.aprs_call(); // APRS-30: callsign and SSID
        extra.set_callsign(me.as_bytes());
        // KISS-6: the cable (0 9 2 3 on KISS, or 0 5 8 on Cable) or Bluetooth (0 5 8, with Bluetooth on).
        let kiss_cable = app.settings().kiss_on_cable();
        let kiss_on = app.kiss_on(); // PWR-24: none in Low Power Mode. KISS-9: C is the APRS slot meanwhile (`App::aprs_c`)
        let on = app.aprs_on();
        let send = app.aprs_sending();
        let ariss = send == Sending::Ariss;
        let ariss_rx = ariss || self.ariss_rx;
        // Keep the exit drain listen-only until C has moved to its next owner, even if this
        // poll runs before the Radio task handles its queued restore.
        self.ariss_rx = ariss || self.ariss_rx
            && app.tuned_freq(SLOT_C) != App::ARISS_FREQ
            && live.slots[SLOT_C as usize].freq == App::ARISS_FREQ;
        if ariss_rx {
            extra.aprs.ariss_rx_only();
        }
        let paused = app.auto_tx_paused(); // TX-51: HF mode, the scope, the counter, tone search, the satellite screen
        // Ported from Ferrite 01680414.
        let decode = app.aprs_decode_on(); // APRS-22; the ARISS profile listens on C
        crate::chan::DIGI_RX_REQUEST.store(
            on && !kiss_on && !paused && app.full_digi_armed(),
            core::sync::atomic::Ordering::Release,
        );
        self.now_ms = now_ms;
        // KISS-13: a client's frames don't outlive KISS (nor wait in Low Power Mode, PWR-24).
        if !kiss_on {
            self.kiss.clear();
        }
        // 0xFF: the host leaves KISS mode (it is 0 5 3 set to Off; C goes back).
        if self.kiss.take_exit() {
            app.kiss_exit();
            store.log(&log_event(app.aprs_freq(), b"KISS", b"left KISS mode (host sent Return)"));
        }
        // Frames dropped (queue full, channel busy, key-up refused): one line in the event log, at most every 5 s.
        if let Some((now, total)) = self.kiss.take_report(now_ms, KISS_REPORT_MS) {
            let mut e = log_event(app.aprs_freq(), b"KISS dropped", b"");
            ferrite_app::aprs_live::kiss_drops_text(&now, &total, &mut e.text);
            store.log(&e);
        }
        if decode != self.on && DSP.try_send(DspCmd::Decoder(if decode { DecoderKind::Afsk } else { DecoderKind::Off })).is_ok() {
            self.on = decode;
        }
        // Seconds since power-on from the 64-bit count, never going back: `now_ms / 1000` went back to 0 after 49.7
        // days, and our messages being tried (APRS-13.6), a digipeat waiting and the beacon's timer then waited
        // another 49.7 days for the clock to come round (found by fuzz_aprs_clock).
        let now_s = embassy_time::Instant::now().as_secs() as u32;
        #[cfg(all(feature = "tx", feature = "digi-eval"))]
        let full_route = self.full_route(app, store, me, programming);
        #[cfg(not(all(feature = "tx", feature = "digi-eval")))]
        let _ = programming;
        // Frames heard (APRS-3, APRS-6), and FX.25 blocks corrected here (APRS-44: 3 to 13 ms of this task's
        // time, not the DSP task's).
        while let Ok(h) = APRS_RX.try_receive() {
            let mut block;
            let (f, fx, digi_epoch) = match h {
                Heard::Frame(ref f, epoch) => (f.bytes(), None, epoch),
                // APRS-56: heard, not decoded; logged only with 0 5 9 8 on, read (no badge: a diagnosis, not news)
                Heard::Miss(m, peak) => {
                    if app.settings().decode_log && ferrite_app::aprs_live::miss_logged(&m) {
                        let mut e = log_event(app.aprs_freq(), b"", b"");
                        ferrite_app::aprs_live::miss_text(&m, peak, &mut e.name, &mut e.text);
                        e.unread = false;
                        store.log(&e);
                    }
                    continue;
                }
                Heard::Fx25(b, epoch) => {
                    block = b;
                    let Some(d) = block.decode() else {
                        super::dsp::FX25_FAILED.fetch_add(1, core::sync::atomic::Ordering::Relaxed); // APRS-56
                        if app.settings().decode_log {
                            let mut e = log_event(app.aprs_freq(), b"?", b"Not decoded: FX.25 block, too many errors");
                            e.unread = false;
                            store.log(&e);
                        }
                        continue;
                    };
                    if d.duplicate {
                        extra.aprs.note_fx25(d.frame, d.corrected); // heard plain already
                        continue;
                    }
                    (d.frame, Some(d.corrected), epoch)
                }
            };
            // M5 slice 3: a heard frame goes into the packet session's engine while the terminal is up, so the
            // session's own flow control and transcript see it.
            if self.packet_active(app) {
                app.packet_heard_frame(f);
            }
            if kiss_on && !ariss_rx {
                extra.kiss_heard(); // APRS-17.2: the KISS card's count
                let out = if kiss_cable { &crate::chan::TERM_OUT } else { &crate::chan::BT_OUT };
                // decision 290: held against the DSP task's audio frames, as every thread-mode writer of TERM_OUT
                crate::chan::term_out_locked(|| {
                    // KISS-4; a full ring drops the frame, never the rest of one
                    ferrite_app::aprs_live::kiss_out(f, out.room() as usize, &mut |b| {
                        out.put(b);
                    })
                });
                if kiss_cable {
                    crate::hal::uart::tx_ring(crate::report::UART_CPS, &crate::chan::TERM_OUT);
                }
                crate::chan::TERM_WAKE.signal(());
            }
            #[cfg(all(feature = "tx", feature = "digi-eval"))]
            if !ariss_rx && digi_epoch != 0 && full_route == Some(digi_epoch) && self.digi.pending_id == 0 && matches!(self.tx, Tx::Idle) {
                use ferrite_app::aprs::{DIGI_CAP1, DIGI_VISCOUS};
                use ferrite_app::aprs_digi::{DigiIn, HopCap, Policy};
                let cfg = store.aprs_cfg();
                let policy = Policy {
                    own: cfg.digi_mycall(),
                    cap: if cfg.digi & DIGI_CAP1 != 0 { HopCap::One } else { HopCap::Two },
                    viscous: cfg.digi & DIGI_VISCOUS != 0,
                    wait_s: cfg.digi_wait_s(),
                };
                if let Some(local) = ferrite_app::aprs_live::uaprs::ax25::Address::from_text(me.as_bytes()) {
                    extra.aprs.full_digi(DigiIn::Receive { frame: f, route: digi_epoch, local, policy }, now_ms, &mut self.frame.b);
                    self.digi.waiting = true;
                }
            }
            #[cfg(not(all(feature = "tx", feature = "digi-eval")))]
            let _ = digi_epoch;
            let rx = extra.aprs.receive(f, now_s, me.as_bytes(), &store.aprs_cfg());
            if let Some(n) = fx {
                extra.aprs.note_fx25(f, n);
            }
            // APRS-4: the station's row, when its rule says one is due (the front of the heard list); through the
            // store, so details RAM no longer holds come from its last row (APRS-4.5).
            if let Some(s) = ferrite_app::data::Data::station(store, 0).filter(|_| rx.row) {
                store.heard_row(&s);
            }
            // APRS-58.1 (L4): the IGate that passed third-party traffic on is stored too, so it stays listed
            // after a power cycle (station 1 then: the inner station's is 0).
            if let Some(g) = ferrite_app::data::Data::station(store, 1).filter(|_| rx.row_igate) {
                store.heard_row(&g);
            }
            // APRS-32: a retry heard again after a power cycle is in the store already (acked all the same).
            if let Some((from, text)) = rx.inbound.filter(|(f, t)| !store.message_heard(f.as_bytes(), rx.inbound_id.as_bytes(), t.as_bytes())) {
                app.notify_message(from.as_bytes(), text.as_bytes()); // INBOX-3.1
                store.message_to_us(from.as_bytes(), text.as_bytes(), rx.inbound_id.as_bytes(), rx.inbound_to.as_bytes());
                store.log(&log_event(app.aprs_freq(), from.as_bytes(), text.as_bytes())); // INBOX-6
            }
            // APRS-6.4: a message to everyone: a quiet toast, and the event log ("To CQ: ...")
            if let Some((from, to, text)) = rx.notice {
                app.notify_notice(from.as_bytes(), to.as_bytes(), text.as_bytes());
                let mut t = ferrite_ui::text::Buf::<80>::new();
                t.push(b"To ");
                t.push(to.as_bytes());
                t.push(b": ");
                t.push(text.as_bytes());
                store.log(&log_event(app.aprs_freq(), from.as_bytes(), t.as_bytes()));
            }
            if let Some((peer, text, st)) = rx.state {
                store.message_state(peer.as_bytes(), text.as_bytes(), st);
                if st == MsgState::Rejected {
                    msgs::rejected(app, peer.as_bytes()); // APRS-34
                }
            }
            if let Some(by) = rx.echo {
                msgs::digipeated(app, by.as_bytes()); // APRS-36
                store.log(&log_event(app.aprs_freq(), by.as_bytes(), b"digipeated our frame")); // APRS-36.1: findable later
            }
            if rx.changed || rx.state.is_some() {
                extra.changed();
            }
        }
        // APRS-57: the auto reply, once its delay is up: one of our messages, stored and tried as any (APRS-13);
        // none without room for it (APRS-13.3) or a callsign to send as (APRS-8). None while the ARISS
        // profile holds C: hearing a packet must not queue a terrestrial reply behind it.
        if !ariss_rx {
            if let Some(to) = extra.aprs.reply_now(now_s) {
                let cfg = store.aprs_cfg();
                if !me.is_empty() && extra.aprs.room() && store.message_in(false, to.as_bytes(), cfg.reply_text(), 0) {
                    extra.aprs.send(to.as_bytes(), cfg.reply_text());
                }
            }
        }
        #[cfg(all(feature = "tx", feature = "digi-eval"))]
        if (self.digi.pending_id != 0 || self.digi.waiting && !extra.aprs.full_digi_ack_owed() && matches!(self.tx, Tx::Idle))
            && self.poll_full_digi(app, store, live, now_ms, full_route)
        {
            return;
        }
        match &self.tx {
            // APRS-10.1: APRS mode or beacons turned off (or Low Power Mode, or KISS) while it waited: dropped,
            // never keyed on C's own channel. Release the packet offer and leave retries to AX.25.
            &Tx::Clearing { what } if !send.may_send(what) => {
                if what == "Packet" {
                    self.packet_keyed = true;
                }
                self.tx = Tx::Idle;
            }
            // TX-51.2: an ack or a digipeat would be stale once the mode ends: dropped
            &Tx::Clearing { what: "Ack" | "Digipeat" } if paused => self.tx = Tx::Idle,
            // TX-24.2: another key-up under way (an SSTV picture, PTT): waited out, not timed against the channel;
            // TX-51.1: so is HF mode, the scope, the counter, tone search or the satellite screen
            Tx::Clearing { .. } if app.tx_busy() || paused => {}
            &Tx::Clearing { what } => {
                if what == "Packet" && !app.packet_handed_off() {
                    self.tx = Tx::Idle;
                    return;
                }
                let busy = live.slots[SLOT_C as usize].carrier; // SQL-13.1
                let r = self.random();
                match self.clear.poll(now_ms, busy, r) {
                    Clear::Wait => {}
                    Clear::Send => {
                        if what == "ARISS position" && live.slots[SLOT_C as usize].freq != App::ARISS_FREQ {
                            transmit::not_sent(app, b"ARISS", b"slot C not ready");
                            self.tx = Tx::Idle;
                        } else if transmit::data_key(app, SLOT_C, store.aprs_cfg().power, what.as_bytes()) {
                            self.tx = Tx::Keying { at_ms: now_ms, what, refusals: live.tx.refusals };
                        } else {
                            if what == "Packet" {
                                transmit::not_sent(app, b"Packet", b"key-up blocked");
                                self.packet_keyed = true;
                            }
                            self.tx = Tx::Idle;
                        }
                    }
                    Clear::GiveUp => {
                        let w = what.as_bytes();
                        transmit::not_sent(app, w, b"channel busy");
                        store.log(&log_event(app.c_freq(), w, b"not sent: channel busy"));
                        if what == "Packet" {
                            self.packet_keyed = true; // AX.25 handles any retry.
                        }
                        self.tx = Tx::Idle;
                    }
                }
            }
            Tx::Keying { what: "ARISS position", .. } if !ariss => {
                transmit::data_unkey(app, SLOT_C);
                self.tx = Tx::Idle;
            }
            &Tx::Keying { at_ms, what, refusals } => {
                if live.tx.keyed && live.tx.slot == SLOT_C {
                    AFSK_DONE.reset();
                    AFSK_TX.signal(self.frame);
                    if what == "Beacon" {
                        extra.aprs.beacon_sent(now_s); // APRS-53: on the Sent page
                        extra.changed();
                    }
                    if what == "KISS" {
                        extra.kiss_sent(); // Count a frame only when the radio confirms key-up.
                    }
                    if what == "Packet" {
                        self.packet_keyed = true; // Key-up completes this handoff.
                    }
                    self.tx = Tx::Playing { at_ms: now_ms };
                } else if let Some(refusal) = transmit::data_refused(&live.tx, refusals) {
                    transmit::data_unkey(app, SLOT_C);
                    let why = transmit::short_resident(refusal); // reads without the text pack too
                    transmit::not_sent(app, what.as_bytes(), why.as_bytes());
                    if what == "KISS" {
                        self.kiss.note_refused();
                    } else {
                        let mut detail = Buf::<48>::new();
                        detail.push(b"not sent: ");
                        detail.push(why.as_bytes());
                        store.log(&log_event(app.aprs_freq(), what.as_bytes(), detail.as_bytes()));
                        if what == "Packet" {
                            self.packet_keyed = true; // Drop this offer. AX.25 owns retries.
                        }
                    }
                    self.tx = Tx::Idle;
                } else if now_ms.wrapping_sub(at_ms) > KEY_WAIT_MS {
                    transmit::data_unkey(app, SLOT_C);
                    if what == "KISS" {
                        self.kiss.note_refused();
                    } else if what == "Packet" {
                        transmit::not_sent(app, b"Packet", b"key-up timeout");
                        self.packet_keyed = true;
                    }
                    self.tx = Tx::Idle;
                }
            }
            Tx::Playing { at_ms } => {
                // AFSK_DONE, a carrier that went (a cut playback must not leave a silent carrier), or the
                // frame's own backstop.
                if AFSK_DONE.try_take().is_some() || !live.tx.keyed || now_ms.wrapping_sub(*at_ms) > PLAY_WAIT_MS {
                    transmit::data_unkey(app, SLOT_C);
                    self.tx = Tx::Idle;
                }
            }
            // KISS-2: the app's frame, exempt from the 30 s spacing, once the channel is clear (p-persistence).
            // KISS-13: a frame the channel stays busy for gives up after APRS-10's 5 s (counted and logged; the
            // client resends as it sees fit), counted from when it is next to go, so the frames behind it keep
            // their own 5 s.
            // TX-51.3 (HF-7): one that waited out a paused mode is refused with the reason.
            // PIN-11: while the power-on PIN is up KISS frames wait, the same hold as APRS: neither dropped as
            // busy nor keyed below, so the queue keeps them until the PIN is entered.
            Tx::Idle if kiss_on && !app.pin_locked() && !self.kiss.is_empty() && self.kiss.head_expired(now_ms, CLEAR_WAIT_MS) => {
                self.kiss.drop_busy(now_ms);
                if let Some(why) = app.auto_tx_pause() {
                    transmit::not_sent(app, b"KISS", why.as_bytes());
                }
            }
            // TX-51.3: and while automatic transmissions are paused it just waits (within KISS-13's 5 s).
            Tx::Idle if kiss_on && !app.pin_locked() && !ariss_rx && !self.kiss.is_empty() && !app.tx_busy() && !paused => {
                let busy = live.slots[SLOT_C as usize].carrier; // SQL-13.1
                let r = self.random();
                if self.access.may_send(&self.kiss.params, now_ms, busy, r) {
                    let q = self.kiss.pop(now_ms).unwrap();
                    self.frame = Frame { digi_id: 0, len: q.len, txdelay_10ms: ferrite_app::aprs_live::kiss_txdelay(q.tx_delay), txtail_10ms: q.tx_tail, fx25: 0, level: 1, b: q.b };
                    if transmit::data_key(app, SLOT_C, store.aprs_cfg().power, b"KISS") {
                        self.tx = Tx::Keying { at_ms: now_ms, what: "KISS", refusals: live.tx.refusals };
                    } else {
                        self.kiss.note_refused(); // the key-up's checks said no (its toast says why)
                    }
                }
            }
            // TX-51.1, TX-51.2: paused, beacons and our messages wait for the mode's end; acks and digipeats go
            Tx::Idle if paused && now_s != self.last_s => {
                self.last_s = now_s;
                extra.aprs.paused();
            }
            Tx::Idle if (!ariss_rx || ariss) && now_s != self.last_s => {
                self.last_s = now_s;
                let relay_ok = txplan::relay_ok(app.tuned_freq(app.active()), app.c_freq());
                let cfg = store.aprs_cfg();
                let mut out = [0u8; FRAME_MAX];
                let t = extra.aprs.tick(now_s, send, relay_ok, me.as_bytes(), app.beacon_fix(extra.fix()), &cfg, &mut out);
                for (peer, text, st) in t.states.into_iter().flatten() {
                    store.message_state(peer.as_bytes(), text.as_bytes(), st);
                }
                if t.changed {
                    extra.changed();
                }
                if t.len > 0 {
                    // APRS-45: our own frames as FX.25 when 0 5 9 5 says so (a digipeat goes out plain).
                    // APRS-48, APRS-49: 0 5 9 3's delay and 0 5 9 4's level for our own frames (KISS's frames keep the host's)
                    self.frame = Frame { digi_id: 0, len: t.len as u16, txdelay_10ms: cfg.txdelay_10ms(), txtail_10ms: 0, fx25: cfg.fx25_for(t.what), level: cfg.tx_level.min(2), b: [0; FRAME_MAX] };
                    self.frame.b[..t.len].copy_from_slice(&out[..t.len]);
                    self.clear.start(now_ms);
                    self.tx = Tx::Clearing { what: t.what };
                } else if let Some(why) = match t.what {
                    "Beacon: no position" | "ARISS: no position" => Some(&b"no position"[..]),
                    "Beacon: old fix" | "ARISS: old fix" => Some(&b"fix too old"[..]),
                    "ARISS: no callsign" => Some(&b"no callsign set"[..]),
                    "ARISS: relay mismatch" => Some(&b"TX needs HF relay"[..]),
                    _ => None,
                } {
                    // GPS-33: a beacon not sent is said and logged (one waiting for a fresh fix says nothing yet).
                    let (what, event): (&[u8], &[u8]) =
                        if ariss { (b"ARISS", b"ARISS not sent") } else { (b"Beacon", b"Beacon not sent") };
                    transmit::not_sent(app, what, why);
                    store.log(&log_event(app.c_freq(), event, why));
                }
            }
            Tx::Idle => {}
        }
    }
}

fn log_event(freq: ferrite_core::freq::Freq10, name: &[u8], text: &[u8]) -> Event {
    Event { src: Src::Aprs, ago_s: 0, freq, slot: SLOT_C, unread: true, id: 0, x: 0, y: 0, pos: None, name: Buf::from(name), text: Buf::from(text) }
}
