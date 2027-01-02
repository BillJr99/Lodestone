//! Transmitting (manual chapter 15): the checks at PTT (TX-1 to TX-5, TX-20, TX-35), the Transmit screen
//! (TX-12, TX-22, TX-30; Transmit mock-up), the refused screen with its fix (TX-20; TxRefused mock-up) and the
//! emergency-frequency prompt (TX-3).
//!
//! PTT goes home first (KEY-7) and runs the checks the UI can make: the crossband repeater (XB-14), the build,
//! the battery cut-off, the region's bands or Extend TX, busy lockout, the emergency frequencies. The Radio
//! task checks again when it keys (TX-17) and any refusal of its own comes back in `LiveAll::tx`.

use super::activity::{mmss, txt};
use super::nav::Dest;
use super::parts::{self, wrap};
use super::shared::*;
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::slot::{band_name, mode_chip, tone_text, Item};
use crate::{App, Screen};
use ferrite_core::freq::Freq10;
use ferrite_core::keys::Key;
use ferrite_core::msg::{LiveAll, RadioCmd, SLOTS};
use ferrite_core::txplan::{self, Refusal};
use ferrite_ui::assets::*;
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets as w;
use ufmt::uwrite;

/// TX-30.2: the timeout bar turns to its warning colour this long before the timeout (the pre-alert is the bar,
/// decision 249); the timeout itself is 0 8 1 (`Settings::tx_timeout_s`).
pub const PREALERT_S: u32 = 10;
/// The emergency prompt waits this long for the second PTT (TX-3).
pub const EMERGENCY_MS: u32 = 5000;
/// "HF": the slot number HF mode transmits as.
pub const HF_SLOT: u8 = 3;

/// The frequency a slot transmits on: the offset applied unless reversed (TX-6 checks this one).
pub fn tx_freq(app: &App, slot: u8) -> Freq10 {
    if slot == HF_SLOT {
        return app.set.hf.freq;
    }
    app.tuned_cfg(slot).tx_of(app.tuned_freq(slot)) // the APRS frequency on the APRS slot (APRS-20)
}

/// Why this slot can't transmit now, by the checks the UI can make. An automatic transmission (a beacon, KISS)
/// is also refused while the crossband repeater runs; a person's PTT isn't ([`ptt_refusal`], XB-14).
pub fn refusal(app: &App, slot: u8) -> Option<Refusal> {
    if app.radio.mode == super::activity::Mode::Xb {
        return Some(Refusal::Crossband);
    }
    ptt_refusal(app, slot)
}

/// [`refusal`] for PTT: the same checks, but a running crossband repeater doesn't refuse it.
pub fn ptt_refusal(app: &App, slot: u8) -> Option<Refusal> {
    if app.radio.keyed.is_some() {
        return Some(Refusal::InProgress);
    }
    if !app.radio.tx_built {
        return Some(Refusal::RxOnlyBuild);
    }
    if app.radio.batt_cut {
        return Some(Refusal::Battery);
    }
    if let Some(r) = tx_block(app, slot) {
        return Some(r);
    }
    // TX-21: busy lockout, on or off as nicFW: refuse while the squelch is open.
    if slot < SLOTS as u8 && app.rx_mask & 1 << slot != 0 && app.tuned_cfg(slot).busy != 0 {
        return Some(Refusal::Busy);
    }
    // SSTV-5.6, last: a picture coming in is the reason only when nothing else blocks. Every route
    // (PTT, VOX, a remote key, the dialer, the automatic frames) meets it here; a person's confirmed
    // emergency key is let through in `key_as`.
    if app.sstv.watch_claimed() || app.sstv.rx.is_some() {
        return Some(Refusal::SstvRx);
    }
    None
}

/// [`ptt_refusal`] for a person's key-up (PTT, the dialer, VOX, a remote key-up): a data key-up under way (an SSTV
/// picture, an APRS frame) refuses it too, here, before anything is sent (TX-24.2, SSTV-5.6): the Radio task's own
/// refusal was answered with an unkey, which cut the picture and left the SSTV screen stuck on "Sending". The
/// automatic transmissions wait for it instead (`App::tx_busy`).
pub(crate) fn key_refusal(app: &App, slot: u8) -> Option<Refusal> {
    if app.radio.data_keyed {
        return Some(Refusal::InProgress);
    }
    // TX-52: with Console connected over the cable, only a remote key-up (the link's own PTT) transmits, or any
    // key-up with Dry TX on (the PA held at 0, the bench's setting).
    if app.cable_ptt_refused() {
        return Some(Refusal::Cable);
    }
    ptt_refusal(app, slot)
}

/// PTT down for a slot (KEY-7): home first, then refuse, prompt (emergency) or key.
pub fn ptt(app: &mut App, slot: u8) {
    if app.qmenu.is_some() || app.remote_tx_refused() {
        return; // HOME-17 (safety): never while the quick menu is up (its PTTs never get here: the last check)
    }
    if slot == crate::aprs::APRS_SLOT && app.ariss_active() {
        // The ARISS profile owns C for listening: voice there is refused outright, never queued behind it.
        app.beep_refused();
        return app.toast_rr(txtr!("Not sent"), txtr!("ARISS listening on C"), false);
    }
    let emergency = txplan::emergency(tx_freq(app, slot));
    // SSTV-5.6 (tx-exclusive review): a PTT while a picture comes in is refused without leaving the screen or
    // ending the picture: the firmware's poll closes the receive as soon as the SSTV screen is gone, so going
    // home here would lose a half-received picture. A real emergency outranks it below (TX-3); with the screen
    // already closed (a background watch) the refusal screen stays as it was.
    if !emergency && app.sstv.open && matches!(key_refusal(app, slot), Some(Refusal::SstvRx)) {
        if !app.virtual_ptt {
            app.ptt_block |= app.local_ptt << 4; // the held-edge fence: holding it does not key when the picture ends
        }
        return app.toast_tt(txt!("SSTV receiving"), txt!(""), false);
    }
    if app.radio.mode != super::activity::Mode::Xb {
        app.go_home();
    } // XB-14: while the repeater runs, PTT transmits on its own slot and the repeater carries on after
    if slot < SLOTS as u8 && app.off_refuse(slot) {
        return; // HOME-15.4: an off slot is turned on first (\*)
    }
    // Every transmit check runs before a calibration session's own key (the master order): battery cut, cable,
    // data keyed or already keyed refuse here rather than arming a point. TX-3's emergency exception below is
    // unchanged; in a session a picture refuses too.
    if let Some(r) = key_refusal(app, slot) {
        if !emergency || r != Refusal::SstvRx {
            return refuse(app, slot, r);
        }
    }
    // Card lode-pa-cal H2: a running session keys only on the person’s local PTT. A remote key-up
    // (the Companion, the terminal) is refused with plain words; the local one goes as a calibration PTT.
    #[cfg(feature = "tx")]
    if ferrite_core::msg::PA_CAL_ACTIVE.load(core::sync::atomic::Ordering::Relaxed) {
        if app.virtual_ptt {
            return refuse(app, slot, Refusal::CalSession);
        }
        app.out.push(RadioCmd::PaCalKey(slot));
        return;
    }
    if emergency || app.aprs_voice_gate(slot) {
        // TX-3, APRS-21.3: the second PTT within 5 s transmits.
        app.radio.t0 = app.now.wrapping_add(EMERGENCY_MS);
        app.screen = Screen::Emergency(Emergency { slot, aprs: !emergency });
        return;
    }
    key(app, slot);
}

/// TX-30: unkey at the timeout; PTT must come up before the next transmission. Every tick, whatever screen shows:
/// no key leaves the Transmit screen (TX-22), and the time-out still ends it there or anywhere else.
pub(crate) fn timeout(app: &mut App) {
    if app.radio.keyed.is_some() && app.now.wrapping_sub(app.radio.t0) >= app.set.tx_timeout_s() * 1000 {
        app.ptt_released();
        if matches!(app.screen, Screen::Transmit(_)) {
            app.back();
        }
        app.toast_rr(txtr!("TX timeout"), txtr!("release PTT"), false);
        app.timeout_beep = app.now.wrapping_add(400).max(1); // TX-30.2: a beep once it is off
    }
}

/// The dialer's Send (DTMF-1): the transmit checks, then the sequence to the Radio task, keyed like PTT; the
/// Radio task waits the first digit delay, sends each digit (DTMF-3) and says so, and the Transmit screen unkeys.
/// Not on an emergency frequency (its second-PTT prompt is for a person talking). True when it keyed.
pub fn dial(app: &mut App, slot: u8, keys: &[u8]) -> bool {
    if app.remote_tx_refused() || app.managed_tuned(slot) {
        return false; // managed memories key only on a local PTT
    }
    if let Some(r) = key_refusal(app, slot) {
        refuse(app, slot, r);
        return false;
    }
    if txplan::emergency(tx_freq(app, slot)) {
        app.toast_rr(txtr!("No DTMF"), txtr!("emergency frequency"), false);
        return false;
    }
    let n = keys.len().min(16);
    for chunk in 0..n.div_ceil(5) as u8 {
        let mut k = [0u8; 5];
        for (j, b) in k.iter_mut().enumerate() {
            *b = keys.get(chunk as usize * 5 + j).copied().filter(|_| chunk as usize * 5 + j < n).unwrap_or(0);
        }
        app.out.push(RadioCmd::DtmfSeq { chunk, keys: k });
    }
    key(app, slot);
    if app.radio.keyed != Some(slot) {
        return false;
    }
    app.out.push(RadioCmd::DtmfSend { len: n as u8 });
    if let Screen::Transmit(t) = &mut app.screen {
        t.dial = true;
    }
    true
}

/// Key up (after the checks): the Transmit screen over where it was.
pub fn key(app: &mut App, slot: u8) {
    key_as(app, slot, false);
}

/// [`key`], saying whether a person's second PTT on the emergency prompt confirmed it (TX-3): the Radio task
/// refuses an emergency frequency without it (TX-35, TX audit F11).
fn key_as(app: &mut App, slot: u8, confirmed: bool) {
    // HOME-17 (safety): nothing keys while the quick menu is up. Its PTTs never get this far and the side
    // connector's closes it first; this is the last check before the one key-up command.
    if app.qmenu.is_some() {
        return;
    }
    // LINK-19 (safety): nothing a remote key does keys the transmitter; the last check before the key-up too.
    if app.remote_tx_refused() {
        return;
    }
    if slot < SLOTS as u8 && app.off_refuse(slot) {
        return; // HOME-15.4: VOX, the dialer and a remote key-up too
    }
    if let Some(r) = key_refusal(app, slot) {
        // TX-3: the emergency prompt's second press is a person's confirmed key, and it still goes
        // when the picture is the only thing in the way. `ptt_refusal` puts SstvRx last, so every
        // other check has already passed. An APRS voice gate is not an emergency.
        let emergency = confirmed && txplan::emergency(tx_freq(app, slot));
        if !(emergency && r == Refusal::SstvRx) {
            return refuse(app, slot, r);
        }
    }
    if app.managed_tuned(slot) && (app.virtual_ptt || !app.managed_tx_ready(slot)) {
        return refuse(app, slot, Refusal::Locked);
    }
    app.radio.keyed = Some(slot);
    app.radio.refusals_at_key = app.radio.refusals_seen; // TX-50: only a refusal after this one ends it
    app.reconcile_mode(); // MODE-1: a mode that doesn't run keyed stops before the key-up (BCR-16, SCOPE-12)
    app.radio.t0 = app.now;
    let region = txplan::Region::ALL.iter().position(|&r| r == app.set.tx_region()).unwrap_or(0) as u8;
    let managed = app.managed_tuned(slot);
    let region = region | if managed { 0x80 } else { 0 };
    app.out.push(RadioCmd::TxPlan { tx: tx_freq(app, slot), region, extend: app.set.extend_tx && !managed, confirmed });
    app.out.push(RadioCmd::Transmit { slot, on: true });
    app.open(Dest::Transmit);
    if let Screen::Transmit(t) = &mut app.screen {
        t.slot = slot;
    }
}

/// The refused screen (TX-20) and the refusal beep (SND-4), over the screen BACK returns to: a PTT's refusal and
/// a remote key-up's alike (LINK-20.3).
pub fn refuse(app: &mut App, slot: u8, why: Refusal) {
    // SSTV-5.6: a PTT refused while a data transmission (an SSTV picture, an APRS frame) is under way doesn't beep:
    // DAC1 is playing it. Neither does a key refused because a picture is coming in: the old physical-key guard
    // was silent. The screen still says why.
    if !((why == Refusal::InProgress && app.radio.data_keyed) || why == Refusal::SstvRx) {
        app.beep_refused();
    }
    app.open(Dest::TxRefused);
    app.screen = Screen::TxRefused(TxRefused { why, slot });
}

/// TX-35: an automatic transmission (beacon, KISS frame, VOX, remote KEY) on this slot may go, or is refused
/// with a toast saying why. Only a person pressing PTT twice transmits on an emergency frequency.
pub fn auto_tx(app: &mut App, slot: u8, what: &[u8]) -> bool {
    let f = tx_freq(app, slot);
    let why: crate::text::Text = if app.managed_tuned(slot) {
        txtr!("managed repeater").read()
    } else if txplan::emergency(f) {
        txtr!("emergency frequency").read()
    } else if app.set.callsign.as_bytes().is_empty() {
        txtr!("no callsign set").read()
    } else if app.set.callsign.as_bytes().split(|&c| c == b'-').next().map_or(0, <[u8]>::len) > AX25_CALL && what != b"KISS" && what != b"SSTV" {
        // SETUP-13: AX.25 carries 6; KISS frames carry the client's own addresses; SSTV draws it, any length. An
        // SSID typed into the callsign isn't counted: 0 5 5 1's replaces it (APRS-30).
        txtr!("callsign over 6").read()
    } else if let Some(r) = refusal(app, slot) {
        short_resident(r)
    } else {
        return true;
    };
    not_sent(app, what, why.as_bytes());
    false
}

/// SETUP-13: an AX.25 address holds 6 characters of callsign (the SSID apart).
pub const AX25_CALL: usize = 6;

/// APRS-7, APRS-20: a data transmission on `slot` (the APRS task's frame): an automatic one's checks (TX-35,
/// [`auto_tx`]), then the plan and the data key-up at `power` (0 5 6 3). No screen opens (the card shows it).
/// True when it was asked for; the Radio task may still refuse ([`ferrite_core::msg::TxLive`]), and the caller
/// unkeys with [`data_unkey`] once the frame is out.
pub fn full_digi_rf_allowed(app: &App) -> bool {
    let slot = crate::aprs::APRS_SLOT;
    let f = tx_freq(app, slot);
    app.radio.tx_built && !app.radio.batt_cut && !app.dry_tx() && !app.locked()
        && !app.auto_tx_paused() && app.aprs_on() && !app.kiss_on()
        && app.cat_port() == crate::cat::CatPort::Off
        && app.radio.mode != super::activity::Mode::Xb
        && !app.rx_only(slot) && !txplan::emergency(f)
        && f == app.tuned_cfg(slot).rx_of(app.tuned_freq(slot))
        && txplan::check(f, app.set.tx_region(), false).is_ok()
        && txplan::relay_ok(app.tuned_freq(app.active()), f)
}

/// A checked slot-C lease; the Radio task independently owns permit and deadline enforcement.
pub fn full_digi_key(app: &mut App, id: u16, power: u8, now: u32) -> bool {
    let slot = crate::aprs::APRS_SLOT;
    if !full_digi_rf_allowed(app) || app.tx_busy() || !auto_tx(app, slot, b"Digipeat") {
        return false;
    }
    let region = txplan::Region::ALL.iter().position(|&r| r == app.set.tx_region()).unwrap_or(0) as u8;
    app.out.push(RadioCmd::TxPlan { tx: tx_freq(app, slot), region, extend: false, confirmed: false });
    app.out.push(RadioCmd::DigiKey { id, power, requested_ms: now });
    true
}

pub fn full_digi_unkey(app: &mut App, id: u16) {
    app.out.push(RadioCmd::DigiUnkey(id));
}

pub fn data_key(app: &mut App, slot: u8, power: u8, what: &[u8]) -> bool {
    // M5 slice 3: the packet session's own frame keys through the same gate as every data frame, minus the APRS
    // mode's own: the session's screen is the gate ([`aprs_live::packet_key`], the pure decision the host tests
    // drive). Its channel wait and its frame's end are the APRS task's ([`PacketTx`]), which then calls here once
    // the channel is clear.
    if what == b"Packet" {
        let step = crate::aprs_live::packet_key(
            app.screen_packet(),
            app.tx_busy(),
            false,
            false,
            false,
            crate::aprs_live::Clear::Send,
            app.auto_tx_paused(),
            app.pin_locked(),
            app.cat_port() != crate::cat::CatPort::Off,
            app.radio.tx_built,
            app.radio.batt_cut,
            true,
        );
        if step != crate::aprs_live::PacketKey::Yes {
            return false;
        }
        data_begin(app);
        let region = txplan::Region::ALL.iter().position(|&r| r == app.set.tx_region()).unwrap_or(0) as u8;
        app.out.push(RadioCmd::TxPlan { tx: tx_freq(app, slot), region, extend: app.set.extend_tx, confirmed: false });
        app.out.push(RadioCmd::TransmitData { slot, power, on: true });
        return true;
    }
    // APRS-10.1: a data frame keys only while APRS mode, KISS or beacons hold C, so it goes on the APRS frequency,
    // never on C's own channel given back meanwhile (refused quietly: the frame was dropped as it was let go).
    // TX-51 (HF-6, SCOPE-13, SAT-14): none while HF mode, the scope, the counter, tone search or the satellite
    // screen runs (refused quietly: the APRS task holds its frames until the mode ends).
    if slot == crate::aprs::APRS_SLOT && (!app.aprs_c() || app.ariss_active() != (what == b"ARISS position"))
        || app.auto_tx_paused() {
        return false;
    }
    // PIN-11 (ferrite#604): nothing is sent while the power-on PIN is up, KISS frames included: they wait in
    // the APRS task's queue (the task holds its KISS branch too) and the refusal's toast says why.
    if app.pin_locked() {
        not_sent(app, what, txtr!("PIN locked").read().as_bytes());
        return false;
    }
    if app.cat_port() != crate::cat::CatPort::Off {
        not_sent(app, what, txtr!("CAT active").read().as_bytes());
        return false;
    }
    if app.remote_tx_refused() || !auto_tx(app, slot, what) {
        return false;
    }
    data_begin(app);
    app.sync_now(slot); // as a PTT's: all its settings before the key-up
    let region = txplan::Region::ALL.iter().position(|&r| r == app.set.tx_region()).unwrap_or(0) as u8;
    app.out.push(RadioCmd::TxPlan { tx: tx_freq(app, slot), region, extend: app.set.extend_tx, confirmed: false });
    app.out.push(RadioCmd::TransmitData { slot, power, on: true });
    true
}

/// SSTV-5.2: a picture's data transmission on `slot`, any slot (no APRS gate): the automatic transmission's checks
/// (TX-35), then the plan and the data key-up at `power`. Never on a slot turned off (HOME-15.4). Unkey with
/// [`data_unkey`].
pub fn sstv_key(app: &mut App, slot: u8, power: u8) -> bool {
    if app.cat_port() != crate::cat::CatPort::Off {
        not_sent(app, b"SSTV", txtr!("CAT active").read().as_bytes());
        return false;
    }
    if app.tx_busy() || app.remote_tx_refused() || app.off_refuse(slot) || !auto_tx(app, slot, b"SSTV") {
        return false;
    }
    data_begin(app); // TX-24.1: the broadcast stops first
    app.sync_now(slot);
    let region = txplan::Region::ALL.iter().position(|&r| r == app.set.tx_region()).unwrap_or(0) as u8;
    app.out.push(RadioCmd::TxPlan { tx: tx_freq(app, slot), region, extend: app.set.extend_tx, confirmed: false });
    app.out.push(RadioCmd::TransmitData { slot, power, on: true });
    true
}

/// An automatic transmission refused or that couldn't be built, in a toast (TX-35): "Beacon not sent: no position".
/// Where the reason doesn't fit after that head, the head is the transmission alone ("Beacon: outside the band
/// plan"), then "Not sent:" ("Query reply" is long); the reason is cut to the line only if it fits after none of
/// them (WFM's after some: never an automatic transmission's slot but SSTV's, which fits).
#[inline(never)]
pub fn not_sent(app: &mut App, what: &[u8], why: &[u8]) {
    use ferrite_ui::widgets as w;
    let mut h = Buf::<24>::new();
    for i in 0..3 {
        h.clear();
        match i {
            0 => {
                h.push(what);
                h.push(txtr!(" not sent:").read().as_bytes());
            }
            1 => {
                h.push(what);
                h.push(b":");
            }
            _ => h.push(txtr!("Not sent:").read().as_bytes()),
        }
        if h.as_bytes().len() <= 20 && w::toast_fits(h.as_bytes(), why, false) {
            break;
        }
    }
    app.show_toast(h.as_bytes(), w::fit(why, &ferrite_ui::assets::UI_12, w::toast_room(h.as_bytes(), false)), false);
}

/// TX-50: the Radio task's answer to a data key-up asked for when its refusal count was `at_key`: the refusal,
/// once the count has moved (a refusal from before isn't this one's), else None (keyed, or no answer yet).
pub fn data_refused(tx: &ferrite_core::msg::TxLive, at_key: u8) -> Option<Refusal> {
    tx.refused.filter(|_| tx.refusals != at_key)
}

/// The data transmission's end (after [`data_key`]).
pub fn data_unkey(app: &mut App, slot: u8) {
    app.out.push(RadioCmd::TransmitData { slot, power: 0, on: false });
    app.radio.data_keyed = false;
    app.reconcile_mode(); // TX-24.1: the broadcast back
}

/// TX-24.1: before a data key-up (APRS, SSTV), the broadcast stops as it does before PTT's: the Radio task refuses
/// any key-up while it plays (TX-24), and a data key-up has no screen to say so. [`data_unkey`] starts it again.
pub fn data_begin(app: &mut App) {
    app.radio.data_keyed = true;
    app.reconcile_mode();
}

/// A refusal in a few words (toasts).
pub fn short(r: Refusal) -> crate::text::Txt {
    match r {
        Refusal::OutOfBand => txt!("outside the band plan"),
        Refusal::NotCalibrated => txt!("not calibrated there"),
        Refusal::RxOnlyChannel => txt!("receive-only channel"),
        Refusal::Busy => txt!("channel busy"),
        Refusal::Battery => txt!("battery low"),
        Refusal::Locked => txt!("transmit locked"),
        Refusal::InProgress => txt!("already transmitting"),
        Refusal::CleanupPending => txt!("RX recovery pending"),
        Refusal::NoCallsign => txt!("no callsign set"),
        Refusal::RxOnlyBuild => txt!("receive-only build"),
        Refusal::ReceiveOnlyHere => txt!("receive only here"),
        Refusal::Crossband => txt!("repeater running"),
        Refusal::RelayMismatch => txt!("TX needs the HF relay"),
        Refusal::AmRxOnly => txt!("AM is receive only"),
        Refusal::WfmRxOnly => txt!("WFM is broadcast: RX only"),
        Refusal::Emergency => txt!("emergency: PTT twice"),
        Refusal::ReleasePtt => txt!("release PTT first"),
        Refusal::PttAtBoot => txt!("PTT held at power-on"),
        Refusal::Hot => txt!("transmitter cooling"),
        Refusal::Broadcast => txt!("broadcast playing"),
        Refusal::Cable => txt!("cable connected"),
        Refusal::SstvRx => txt!("SSTV receiving"),
        Refusal::CalSession => txt!("PA calibration running"),
    }
}

/// M1: [`short`]'s texts as resident flash text, for the automatic-transmission and PTT-refusal toasts that
/// must read under flash pressure (DEGRADED shows pack short texts empty). Same arms, same order as [`short`].
pub fn short_resident(r: Refusal) -> crate::text::Text {
    match r {
        Refusal::OutOfBand => txtr!("outside the band plan").read(),
        Refusal::NotCalibrated => txtr!("not calibrated there").read(),
        Refusal::RxOnlyChannel => txtr!("receive-only channel").read(),
        Refusal::Busy => txtr!("channel busy").read(),
        Refusal::Battery => txtr!("battery low").read(),
        Refusal::Locked => txtr!("transmit locked").read(),
        Refusal::InProgress => txtr!("already transmitting").read(),
        Refusal::CleanupPending => txtr!("RX recovery pending").read(),
        Refusal::NoCallsign => txtr!("no callsign set").read(),
        Refusal::RxOnlyBuild => txtr!("receive-only build").read(),
        Refusal::ReceiveOnlyHere => txtr!("receive only here").read(),
        Refusal::Crossband => txtr!("repeater running").read(),
        Refusal::RelayMismatch => txtr!("TX needs the HF relay").read(),
        Refusal::AmRxOnly => txtr!("AM is receive only").read(),
        Refusal::WfmRxOnly => txtr!("WFM is broadcast: RX only").read(),
        Refusal::Emergency => txtr!("emergency: PTT twice").read(),
        Refusal::ReleasePtt => txtr!("release PTT first").read(),
        Refusal::PttAtBoot => txtr!("PTT held at power-on").read(),
        Refusal::Hot => txtr!("transmitter cooling").read(),
        Refusal::Broadcast => txtr!("broadcast playing").read(),
        Refusal::Cable => txtr!("cable connected").read(),
        Refusal::SstvRx => txtr!("SSTV receiving").read(),
        Refusal::CalSession => txtr!("PA calibration running").read(),
    }
}

/// The screen and menu path that fix a refusal (TX-20), if one does. The path and the name stay resident:
/// without the text pack the chip still reads (UPD-22).
pub(crate) fn fix(app: &App, r: Refusal) -> Option<(crate::text::Resident, crate::text::Resident, Dest)> {
    match r {
        Refusal::OutOfBand if app.set.region().is_none() => Some((txtr!("MENU 0 9 4"), txtr!("Region"), Dest::Group(9))),
        Refusal::OutOfBand => Some((txtr!("MENU 0 8 8 4"), txtr!("Extend TX"), Dest::Sub(8, 8))), // TX-10: the row itself, not 0 8 8
        Refusal::NotCalibrated => Some((txtr!("MENU 0 9 8 2"), txtr!("Calibration"), Dest::Calibration)),
        Refusal::RxOnlyChannel => Some((txtr!("MENU 8"), txtr!("Channel editor"), Dest::ChannelEdit)),
        Refusal::Busy => Some((txtr!("MENU 0 8 7"), txtr!("Busy lockout"), Dest::Group(8))),
        Refusal::Battery => None, // a low battery has no settings page
        Refusal::Locked | Refusal::RxOnlyBuild => None,
        Refusal::NoCallsign => Some((txtr!("MENU 0 8 6 1"), txtr!("Callsign"), Dest::Setup)),
        Refusal::RelayMismatch => Some((txtr!("MENU 5"), txtr!("Offset"), Dest::Value(Item::Offset))),
        Refusal::AmRxOnly | Refusal::WfmRxOnly => Some((txtr!("MENU 3"), txtr!("Mode"), Dest::Value(Item::Mode))),
        Refusal::InProgress
        | Refusal::CleanupPending
        | Refusal::ReceiveOnlyHere
        | Refusal::Crossband
        | Refusal::Emergency
        | Refusal::ReleasePtt
        | Refusal::PttAtBoot
        | Refusal::Hot
        | Refusal::Broadcast
        | Refusal::Cable
        | Refusal::SstvRx
        | Refusal::CalSession => None,
    }
}

// ---- Transmit ----

/// TX-48: the Transmit screen's note while the PA drive is held at 0.
pub const DRY_NOTE: &[u8] = b"Dry TX: no RF";

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Transmit {
    /// The slot keyed (3 = HF mode).
    pub slot: u8,
    /// A dialled sequence is being sent (DTMF-1): the transmission ends by itself when the Radio task has sent it.
    pub dial: bool,
}

/// HOME-4.2: why PTT can never transmit on this slot where it is now, whatever happens meanwhile: a receive-only
/// build or channel, AM, outside the band plan or the calibration, the relay. The checks in
/// [`ptt_refusal`] that pass with time (busy, battery, cooling, keyed elsewhere) aren't these.
pub fn tx_block(app: &App, slot: u8) -> Option<Refusal> {
    if !app.radio.tx_built {
        return Some(Refusal::RxOnlyBuild);
    }
    // CHAN-4 (safety): a receive-only channel never transmits.
    if app.rx_only(slot) {
        return Some(Refusal::RxOnlyChannel);
    }
    // TX-20: the BK4829 has no AM modulator; BCR-33: WFM is broadcast listening, receive only.
    if slot < SLOTS as u8 && crate::slot::mode_am(app.tuned_cfg(slot).mode) {
        return Some(Refusal::AmRxOnly);
    }
    if slot < SLOTS as u8 && app.tuned_cfg(slot).mode == crate::slot::WFM {
        return Some(Refusal::WfmRxOnly); // TX-20.6: says it's broadcast FM, not HF mode's "receive only here"
    }
    if app.managed_tuned(slot) {
        let cfg = app.tuned_cfg(slot);
        if !txplan::nearby_pair(cfg.rx_of(app.tuned_freq(slot)), tx_freq(app, slot), cfg.mode, app.set.tx_region())
            || cfg.power != 0
        {
            return Some(Refusal::Locked);
        }
    }
    if let Err(r) = txplan::check(tx_freq(app, slot), app.set.tx_region(), app.set.extend_tx) {
        return Some(r);
    }
    // TX-37: the band relay never switches at key-up. A split (or a VFO retuned under one) whose TX needs the
    // other relay state from RX is refused here, as a backstop to the check when it is set.
    if slot < SLOTS as u8 && !txplan::relay_ok(app.tuned_cfg(slot).rx_of(app.tuned_freq(slot)), tx_freq(app, slot)) {
        return Some(Refusal::RelayMismatch);
    }
    None
}

/// The level name (TX-12): LOW, MID, HIGH; "No TX" where PTT can't transmit (HOME-4.2).
pub fn power_name(app: &App, slot: u8) -> &'static str {
    if tx_block(app, slot).is_some() {
        return "No TX";
    }
    let p = if slot < SLOTS as u8 { app.tuned_cfg(slot).power } else { 0 }; // the APRS power on the APRS slot (APRS-19.1)
    // TX-9: 1.25 m keys Low whatever is chosen, and says so.
    ["LOW", "MID", "HIGH"][ferrite_core::txcal::band_power(tx_freq(app, slot), p) as usize % 3]
}

/// Lodestone M1: the power dial's box, under the transmit card and the other slots' rows.
pub(crate) const DIAL_Y: i32 = TOP + CARD_H + GAP + 2 * (ROW_H + GAP);

/// Lodestone M1: the transmit power as an analog dial (drawn in code, ferrite_ui::dial): the band's nominal watts
/// for Low, Mid and High as the named steps, the needle on the level `power` keys (1.25 m: Low, TX-9), the name
/// and the watts beside it. "No TX" (`block`): the needle rests at 0.
pub(crate) fn power_dial(lcd: &mut impl Panel, f: Freq10, power: u8, block: bool) {
    let watts = |l: u8| crate::aprs_live::beacon_watts10(f, l) as u32;
    let max = watts(2).max(1);
    let level = ferrite_core::txcal::band_power(f, power).min(2);
    let steps = [(watts(0) * 1000 / max) as u16, (watts(1) * 1000 / max) as u16, 1000];
    let value = if block { 0 } else { (watts(level) * 1000 / max) as u16 };
    let fill = [GREEN, AMBER, RED][level as usize];
    let look = ferrite_ui::dial::Look { bg: BG, track: DIM, fill: if block { DIM } else { fill }, tick: TEXT, needle: TEXT };
    lcd.fill(6, DIAL_Y, 228, 300 - DIAL_Y, BG);
    ferrite_ui::dial::draw(lcd, 120, 296, 40, value, &steps, &look);
    let name: crate::text::Text = if block { crate::text::load(txt!("No TX")) } else { crate::text::load([txt!("LOW"), txt!("MID"), txt!("HIGH")][level as usize]) };
    w::field(lcd, 12, 62, DIAL_Y + 8, DIAL_Y + 24, DIAL_Y + 20, crate::text::load(txt!("Power")).as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Left) });
    w::field(lcd, 12, 62, DIAL_Y + 26, DIAL_Y + 42, DIAL_Y + 38, name.as_bytes(), const { &w::st(&UI_12B, TEXT, BG, Align::Left) });
    let mut b = Buf::<16>::new();
    let wv = if block { 0 } else { watts(level) };
    let _ = uwrite!(b, "{}.{} W", wv / 10, wv % 10);
    w::field(lcd, 166, 62, DIAL_Y + 8, DIAL_Y + 24, DIAL_Y + 20, b.as_bytes(), const { &w::st(&UI_12B, TEXT, BG, Align::Right) });
    w::field(lcd, 166, 62, DIAL_Y + 26, DIAL_Y + 42, DIAL_Y + 38, crate::text::load(txt!("nominal")).as_bytes(), const { &w::st(&UI_12, SUB, BG, Align::Right) });
}

/// TX-12: the mic meter's segments (10, leaving room at the right for the mic in use, TX-12.4).
const MIC_SEGS: u8 = 10;

impl View for Transmit {
    fn name(self) -> crate::text::Txt {
        txt!("Transmit")
    }

    fn mockup(self) -> Option<&'static str> {
        Some("Transmit.png")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(b"TX");
    }

    /// TX-22: while keyed, no key does anything here, and none leaves ([`App::on_key`]); PTT up unkeys.
    fn key(self, _: &mut App, _: KeyEvent, _: &impl ChannelStore) {}

    /// While keyed: SIDE2 sends the tone burst for as long as it is held (TONE-13), and the digits, \* and #
    /// send DTMF live for as long as each is held (DTMF-7), with A-D on MENU, ▲, ▼ and BACK (DTMF-11, as nicFW
    /// puts them on its four non-digit keys). The tones themselves are the Radio task's (milestone 4).
    fn raw(self, app: &mut App, key: Option<Key>, _: Option<u8>, down: bool) {
        if app.radio.keyed.is_none() {
            return;
        }
        match key {
            Some(Key::Side(2)) => {
                app.keys.used(Key::Side(2)); // a tone burst, not the counter (KEY-22)
                app.out.push(RadioCmd::ToneBurst { on: down })
            }
            Some(Key::Digit(d)) => app.out.push(RadioCmd::Dtmf { key: b'0' + d, on: down }),
            Some(Key::Star) => app.out.push(RadioCmd::Dtmf { key: b'*', on: down }),
            Some(Key::Hash) => app.out.push(RadioCmd::Dtmf { key: b'#', on: down }),
            Some(Key::Menu) => app.out.push(RadioCmd::Dtmf { key: b'A', on: down }),
            Some(Key::Up) => app.out.push(RadioCmd::Dtmf { key: b'B', on: down }),
            Some(Key::Down) => app.out.push(RadioCmd::Dtmf { key: b'C', on: down }),
            Some(Key::Exit) => app.out.push(RadioCmd::Dtmf { key: b'D', on: down }),
            _ => {}
        }
    }

    fn ptt(self, app: &mut App, down: bool) {
        if !down {
            app.back(); // home, or HF mode it was keyed from
        }
    }

    fn tick(self, app: &mut App, live: &LiveAll) {
        // DTMF-1: the dialled digits are out; unkey, back to the dialer.
        if self.dial && app.radio.keyed.is_some() && live.tx.dtmf_sent != app.radio.dtmf_seen {
            app.ptt_released();
            app.back();
            return;
        }
        // The Radio task refused (its own checks: calibration, read-back, battery under load), after this key-up
        // (TX-50: an earlier refusal still in its status isn't this one's); unkeyed all the same, in case it keyed.
        if let Some(r) = live.tx.refused.filter(|_| live.tx.slot == self.slot && app.radio.keyed.is_some() && live.tx.refusals != app.radio.refusals_at_key) {
            app.out.push(RadioCmd::Transmit { slot: self.slot, on: false });
            app.radio.keyed = None;
            app.beep_refused(); // SND-4: the Radio task's refusals beep as the UI's do
            app.screen = Screen::TxRefused(TxRefused { why: r, slot: self.slot });
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let live = cx.live;
        let s = self.slot;
        let hf = s == super::transmit::HF_SLOT;
        let secs = if app.radio.keyed.is_some() { app.now.wrapping_sub(app.radio.t0) / 1000 } else { 0 };
        let (y, h) = place(s, s);
        let remote = app.remote_keyed();
        if app.dirty(1, 1 + remote as u32) {
            parts::card(lcd, 6, y, 228, h, RED);
            lcd.fill_r(7, y + 1, 226, 20, 2, RED);
            lcd.fill(7, y + 12, 226, 9, RED);
            lcd.text4_rows(15, y + 15, b"TRANSMIT", &UI_12B, WHITE, RED, y + 2, y + 20);
            // LINK-20: keyed over the link, small beside the title; named by the link that keys it.
            if remote {
                let x = 15 + text4_width(b"TRANSMIT", &UI_12B) + 8;
                let label: &[u8] = if app.remote.is_some_and(|r| r.by == crate::remote::BY_BT) { b"Remote BT" } else { b"Remote cable" };
                lcd.text4_rows(x, y + 15, label, &UI_12, WHITE, RED, y + 2, y + 20);
            }
        }
        let mut t = Buf::<16>::new();
        mmss(secs, &mut t);
        if app.dirty(2, Mix::new().h(&t).get()) {
            w::field(lcd, 160, 66, y + 2, y + 20, y + 15, t.as_bytes(), const { &w::st(&UI_12B, WHITE, RED, Align::Right) });
        }
        // Slot, VFO/channel and band; what it receives on.
        let f = tx_freq(app, s);
        let rx = if hf { f } else { app.slot(s).cfg().rx_of(app.slot(s).freq()) }; // reverse listens on the TX side
        let mut head = Buf::<32>::new();
        if hf {
            head.set(b"HF mode");
        } else {
            app.head_text(s, live, cx.store, &mut head);
            // On a channel: its name in place of the band, "012 Club repeater" (HOME-4's short number).
            let name = app.chan_name(s, live);
            if !name.is_empty() {
                let sl = app.slot(s);
                head.clear();
                crate::slot::chan_num(sl.ch.map_or(0, |c| c.num), &mut head);
                head.push(b" ");
                head.push(name.as_bytes());
            }
        }
        let mut r = Buf::<16>::new();
        r.push(b"RX ");
        r.push(w::freq3(rx).as_bytes());
        if app.dirty(3, Mix::new().h(&head).h(&r).get()) {
            if hf {
                lcd.fill(15, y + 26, 14, 14, SURFACE);
            } else {
                w::badge(lcd, 15, y + 26, s, true, SURFACE);
            }
            w::field(lcd, 35, 110, y + 24, y + 42, y + 38, w::fit(head.as_bytes(), &UI_12, 108), const { &w::st(&UI_12, SUB, SURFACE, Align::Left) });
            w::field(lcd, 145, 80, y + 24, y + 42, y + 38, r.as_bytes(), const { &w::st(&UI_12, SUB, SURFACE, Align::Right) });
        }
        if app.dirty(4, Mix::new().h(&f).get()) {
            w::freq(lcd, 15, 226, y + 77, f, &DIG_46, &DIG_28, TEXT, SUB, SURFACE);
        }
        // Mode, the tone sent (red), the power level name (TX-12).
        let (mut m, mut tone) = (Buf::<16>::new(), Buf::<16>::new());
        if hf {
            m.set(super::hf::mode_name(app.set.hf.mode).as_bytes());
        } else {
            let c = app.slot(s).cfg();
            mode_chip(c, &mut m);
            tone_text(c.sent_tone(), &mut tone);
        }
        let pw = power_name(app, s);
        if app.dirty(5, Mix::new().h(&m).h(&tone).h(&pw).get()) {
            // Fixed slots (HOME-4): the tone being sent is the red chip; power is pinned right, wide enough for
            // "No TX".
            let cy = y + 89;
            w::chip_slot(lcd, w::SLOT_MODE, cy, m.as_bytes(), TEXT, LINE, SURFACE);
            w::chip_slot(lcd, w::SLOT_TONE, cy, tone.as_bytes(), RED, RED, SURFACE);
            lcd.fill(w::SLOT_TONE.0 + w::SLOT_TONE.1, cy, 136 - w::SLOT_TONE.0 - w::SLOT_TONE.1, 17, SURFACE);
            lcd.fill(136, cy, 90, 17, SURFACE);
            let pwd = text4_width(pw.as_bytes(), &UI_12) + 10;
            w::chip_slot(lcd, (226 - pwd, pwd), cy, pw.as_bytes(), if pw.len() > 4 { AMBER } else { TEXT }, LINE, SURFACE);
        }
        // Mic level (TX-12): how hard you are modulating; amber near full deviation. No power or drive
        // readout: the radio cannot measure output, and drive only ever reads ~100%.
        // TX-12.4: with a speaker mic plugged in, which mic this key-up uses (the PTT pressed picks it, SND-12.7).
        let mine = live.tx.keyed && live.tx.slot == s;
        let mic = if mine { live.tx.mic } else { 0 };
        let src = if mine { live.tx.mic_src } else { ferrite_core::msg::MIC_SRC_NONE };
        if app.dirty(6, Mix::new().h(&mic).h(&src).get()) {
            w::field(lcd, 15, 40, y + 110, y + 127, y + 123, b"Mic", const { &w::st(&UI_12, SUB, SURFACE, Align::Left) });
            let lit = ((mic as u32 * MIC_SEGS as u32 + 50) / 100) as u8;
            parts::segs(lcd, 56, y + 115, MIC_SEGS, lit, 8, 10, 8, if mic >= 90 { AMBER } else { GREEN }, SURFACE);
            let which: &[u8] = match src {
                ferrite_core::msg::MIC_SRC_SPK => b"Spk mic",
                ferrite_core::msg::MIC_SRC_RADIO => b"Radio mic",
                _ => b"",
            };
            w::field(lcd, 156, 70, y + 110, y + 127, y + 123, which, const { &w::st(&UI_12, TEXT, SURFACE, Align::Right) });
        }
        // Timeout: the bar fills to the limit; amber from the pre-alert (TX-30).
        if app.dirty(7, Mix::new().h(&secs).get()) {
            w::field(lcd, 15, 40, y + 127, y + 144, y + 140, b"TOT", const { &w::st(&UI_12, SUB, SURFACE, Align::Left) });
            let limit = app.set.tx_timeout_s();
            let c = if secs + PREALERT_S >= limit { AMBER } else { SUB };
            parts::bar(lcd, 56, y + 132, 110, 6, secs, limit, c, SURFACE);
            let mut b = Buf::<16>::new();
            b.push(b"of ");
            mmss(limit, &mut b);
            w::field(lcd, 168, 58, y + 127, y + 144, y + 140, b.as_bytes(), const { &w::st(&UI_12, TEXT, SURFACE, Align::Right) });
        }
        let mv = cx.dev.battery_mv as u32;
        // TX-48: with the PA drive held at 0 (Dry TX) the row says so first; the battery
        // isn't under a real load then, so it keeps only its volts.
        let dry = app.dry_tx();
        if app.dirty(8, Mix::new().h(&mv).h(&dry).get()) {
            let mut b = Buf::<32>::new();
            let c = if cx.dev.battery_low { AMBER } else { SUB };
            if dry {
                let _ = uwrite!(b, "{}.{} V", mv / 1000, mv % 1000 / 100);
                w::field(lcd, 15, 130, y + 144, y + 161, y + 157, DRY_NOTE, const { &w::st(&UI_12B, AMBER, SURFACE, Align::Left) });
                w::field(lcd, 145, 81, y + 144, y + 161, y + 157, b.as_bytes(), &w::st(&UI_12, c, SURFACE, Align::Right));
            } else {
                let _ = uwrite!(b, "Battery under load {}.{} V", mv / 1000, mv % 1000 / 100);
                w::field(lcd, 15, 211, y + 144, y + 161, y + 157, b.as_bytes(), &w::st(&UI_12, c, SURFACE, Align::Left));
            }
        }
        // The other slots, one row each in their fixed places: watched ones pause while transmitting (TX-34).
        // Each row's text in the key too: a slot can retune while another transmits (broadcast FM's station).
        // C held by APRS mode, KISS or Tracker shows what holds it, as home does (APRS-15.3, ferrite#431).
        fn row(app: &App, o: u8) -> Buf<40> {
            let mut t = Buf::<40>::new();
            if let Some(h) = app.aprs_holder().filter(|_| o == crate::aprs::APRS_SLOT) {
                t.push(w::freq3(app.c_freq()).as_bytes());
                t.push(" \u{b7} ".as_bytes());
                t.push(h.name().as_bytes());
                return t;
            }
            let sl = app.slot(o);
            t.push(w::freq3(sl.freq()).as_bytes());
            t.push(" \u{b7} ".as_bytes());
            match sl.ch.filter(|_| sl.on_channel()) {
                Some(c) => t.push(c.name()),
                None => t.push(band_name(sl.freq()).as_bytes()),
            }
            t
        }
        let mut key = Mix::new().h(&s).h(&app.watch_mask());
        for o in (0..SLOTS as u8).filter(|&o| o != s) {
            key = key.b(row(app, o).as_bytes());
        }
        if app.dirty(9, key.get()) {
            for o in (0..SLOTS as u8).filter(|&o| o != s) {
                let (by, bh) = place(s, o);
                ferrite_ui::canvas::banded(lcd, 6, by, 228, bh, BG, |lcd| {
                    lcd.frame_r(6, by, 228, bh, 3, LINE);
                    let ry = by + 3;
                    w::badge(lcd, 12, ry + 2, o, false, BG);
                    let t = row(app, o);
                    // a long channel name cut on purpose, to the room the state leaves
                    w::field(lcd, 32, 152, ry, ry + 17, ry + 13, w::fit(t.as_bytes(), &UI_12, 152), const { &w::st(&UI_12, DIM, BG, Align::Left) });
                    let watched = app.watch_mask() & 1 << o != 0;
                    let st: &[u8] = if watched { b"paused" } else { b"off" };
                    w::field(lcd, 184, 44, ry, ry + 17, ry + 13, st, const { &w::st(&UI_12, DIM, BG, Align::Right) });
                });
            }
        }
        // Lodestone M1: the power dial under the slots, the named steps LOW, MID and HIGH on its arc and the needle
        // on the level this key-up uses. Nominal watts for the band (the radio cannot measure its output, TX-12).
        if s != HF_SLOT {
            let f = tx_freq(app, s);
            let p = if s < SLOTS as u8 { app.tuned_cfg(s).power } else { 0 };
            let block = tx_block(app, s).is_some();
            if app.dirty(10, Mix::new().h(&f).h(&p).h(&block).get()) {
                power_dial(lcd, f, p, block);
            }
        }
    }

    fn hints(self, app: &App) -> HintList {
        if app.remote_keyed() {
            return crate::hints!("PTT" "Stop remote").list(); // LINK-20: a press on the radio ends it
        }
        crate::hints!("PTT" "Release to stop").list()
    }
}

const TOP: i32 = 25;
const CARD_H: i32 = 164;
const ROW_H: i32 = 23;
const GAP: i32 = 6;

/// Where slot `o` sits while slot `s` transmits: A, B, C keep their order (HOME-11) and the keyed slot's card
/// grows in its own place. HF mode's card is not a slot, so it goes on top with A, B, C below.
pub(crate) fn place(s: u8, o: u8) -> (i32, i32) {
    let h = |i: u8| if i == s { CARD_H } else { ROW_H };
    if o == HF_SLOT {
        return (TOP, CARD_H);
    }
    let top = if s == HF_SLOT { TOP + CARD_H + GAP } else { TOP };
    (top + (0..o).map(|i| h(i) + GAP).sum::<i32>(), h(o))
}

// ---- Refused ----

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct TxRefused {
    pub why: Refusal,
    pub slot: u8,
}

crate::screens::shared::mix_fields!(TxRefused { why, slot });
crate::screens::shared::mix_enum!(Refusal);

impl View for TxRefused {
    fn name(self) -> crate::text::Txt {
        txt!("Transmit refused")
    }

    fn mockup(self) -> Option<&'static str> {
        Some("TxRefused.png")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(b"Refused");
    }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        match (e.key, e.press) {
            (Key::Menu, Press::Short) => {
                // The fix replaces this screen: its BACK returns to where the refusal came over.
                match fix(app, self.why) {
                    Some(_) if self.why == Refusal::NoCallsign => {
                        app.back();
                        super::setup::callsign(app); // just the callsign page
                    }
                    Some((_, _, d)) => {
                        app.back();
                        app.open(d);
                    }
                    None => {}
                }
            }
            (Key::Exit, Press::Short) => app.back(),
            _ => {}
        }
    }

    /// PTT again tries again (home first).
    fn ptt(self, app: &mut App, down: bool) {
        if down {
            if self.slot == HF_SLOT {
                app.back();
                return super::hf::transmit(app);
            }
            ptt(app, self.slot);
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let (a, more_t) = refused_text(app, cx, self.why, tx_freq(app, self.slot));
        let more = more_t.as_bytes();
        // Keyed on its text, not only the refusal: the frequency can move while it's up (broadcast FM's station).
        let fx = fix(app, self.why);
        let path_t = fx.map(|(p, _, _)| p.read());
        let name_t = fx.map(|(_, n, _)| n.read());
        let path = path_t.as_ref().map(|t| t.as_bytes()).unwrap_or(b"");
        let name = name_t.as_ref().map(|t| t.as_bytes()).unwrap_or(b"");
        if !app.dirty(1, Mix::new().h(&self).b(a.as_bytes()).b(more).b(path).b(name).get()) {
            return;
        }
        lcd.fill(0, w::SBAR_H, 240, w::HINT_Y - w::SBAR_H, BG);
        // The dialog sized to its text: title, the reason, what fixes it, the path.
        let n = parts::lines(a.as_bytes(), &UI_12, 204, 4);
        let m = parts::lines(more, &UI_12, 204, 2);
        let fixes = fx.is_some();
        let h = 38 + 17 * n + if m > 0 { 15 * m + 4 } else { 0 } + if fixes { 26 } else { 0 };
        let y = 150 - h / 2;
        parts::dialog(lcd, y, h, b"Can't transmit", RED);
        wrap(lcd, 19, 204, y + 45, 17, n, a.as_bytes(), &UI_12, TEXT, SURFACE);
        let mut ty = y + 45 + 17 * n + 4;
        if m > 0 {
            wrap(lcd, 19, 204, ty, 15, m, more, &UI_12, SUB, SURFACE);
            ty += 15 * m - 8;
        }
        if fixes {
            let wd = parts::path_chip(lcd, 19, ty, path, SURFACE);
            lcd.text4_rows(19 + wd + 6, ty + 13, name, &UI_12, TEXT, SURFACE, ty, ty + 18);
        }
    }

    fn hints(self, app: &App) -> HintList {
        if fix(app, self.why).is_some() {
            crate::hints!("OK" "Go there", "BACK" "Close").list()
        } else {
            crate::hints!("BACK" "Close").list()
        }
    }
}

/// The refused screen's reason and the line before its fix (TX-20), from the text pack (UPD-22). Without
/// the pack the reason is "TX refused (code N)", N the refusal's place in [`Refusal`] from 0, and that line
/// is left out. The lock sentences and the power-on PTT warning stay in flash, so they still show.
fn refused_text(app: &App, cx: &Cx<impl ChannelStore>, why: Refusal, f: Freq10) -> (Buf<96>, crate::text::Text) {
    use crate::term::cmd::{fmt_into, Arg};
    let fq = w::freq3(f);
    let (mut lo, mut hi) = (Buf::<96>::new(), Buf::<96>::new());
    let mut band = "";
    let (reason, more) = match why {
        Refusal::OutOfBand => {
            let b = txplan::nearest(f, app.set.tx_region());
            band = b.name;
            mhz_text(b.lo, &mut lo);
            mhz_text(b.hi, &mut hi);
            let more = if app.set.region().is_none() {
                txt!("Region isn't set. To set it:")
            } else {
                txt!("To allow any band the radio is calibrated for:")
            };
            (txt!("{} MHz is outside the {} band in {} ({}-{})."), Some(more))
        }
        Refusal::NotCalibrated => (txt!("{} MHz is outside every band the radio is calibrated for."), Some(txt!("The calibration, read only:"))),
        Refusal::RxOnlyChannel => (txt!("This channel is receive only."), None),
        Refusal::Busy => (txt!("Busy lockout: the channel is in use."), None),
        Refusal::Battery => (txt!("The battery is below the transmit cut-off."), Some(txt!("Charge it or fit a fresh one. Its level:"))),
        // Resident on purpose: a missing pack must still say which check failed.
        Refusal::Locked => {
            use ferrite_core::msg::CalState;
            let t = &cx.dev.selftest;
            let (buf, line): (Buf<96>, crate::text::Resident) = match (t.mcu_ok, t.cal) {
                (false, _) => (
                    Buf::from(txtr!("Transmit is locked: the MCU isn't the one this radio has.").read().as_bytes()),
                    txtr!("The check:"),
                ),
                (_, CalState::Blank) => (
                    Buf::from(txtr!("Transmit is locked: the calibration is blank.").read().as_bytes()),
                    txtr!("The check:"),
                ),
                (_, CalState::Ok) if super::groups::band_locked(t).is_some() => {
                    let mut w = Buf::<40>::new();
                    super::groups::cal_fault_text(t.cal_fault, t.cal_at, &mut w);
                    let mut x = Buf::<96>::new();
                    x.push(txtr!("Transmit is locked on this band: its calibration failed a check (").read().as_bytes());
                    let _ = uwrite!(x, "{}", super::lists::Txt(w.as_bytes()));
                    x.push(b").");
                    (x, txtr!("The other bands transmit. The check:"))
                }
                (_, CalState::Invalid) => {
                    let mut w = Buf::<40>::new();
                    super::groups::cal_fault_text(t.cal_fault, t.cal_at, &mut w);
                    let mut x = Buf::<96>::new();
                    x.push(txtr!("Transmit is locked: a calibration value failed its check (").read().as_bytes());
                    let _ = uwrite!(x, "{}", super::lists::Txt(w.as_bytes()));
                    x.push(b").");
                    (x, txtr!("The check:"))
                }
                (_, CalState::CrcMismatch) if t.cal_fault == ferrite_core::msg::CalFault::Unchecked => (
                    Buf::from(txtr!("Transmit is locked: the calibration couldn't be checked (the store isn't ready).").read().as_bytes()),
                    txtr!("Turn the radio off and on. The check:"),
                ),
                (_, CalState::CrcMismatch) => (
                    Buf::from(txtr!("Transmit is locked: the calibration changed since Lodestone first read it.").read().as_bytes()),
                    txtr!("OK on Calibration uses it as it is, if it checks out:"),
                ),
                _ => (
                    Buf::from(txtr!("Transmit is locked: a calibration or hardware check failed.").read().as_bytes()),
                    txtr!("Which check failed:"),
                ),
            };
            return (buf, line.read());
        }
        Refusal::InProgress => (txt!("Another transmission is in progress."), None),
        Refusal::SstvRx => (txt!("An SSTV picture is coming in. Wait for it to finish."), None),
        Refusal::CleanupPending => (txt!("Receive failed to restart. Wait for recovery and try again."), None),
        Refusal::NoCallsign => (txt!("Automatic transmit needs a callsign."), Some(txt!("OK sets it, on its own page:"))),
        Refusal::RxOnlyBuild => (txt!("This build of Lodestone has no transmit code."), Some(txt!("Flash a transmit build. The version:"))),
        Refusal::ReceiveOnlyHere => (txt!("Receive only here: below 18 MHz, USB, LSB and CW are on the SI4732."), None),
        Refusal::Crossband => (txt!("The crossband repeater is running. Any key on its screen stops it."), None),
        Refusal::RelayMismatch => {
            (txt!("Split TX needs the HF relay: not allowed with this RX frequency."), Some(txt!("Keep RX and TX on the same side of 64 MHz.")))
        }
        Refusal::AmRxOnly => (txt!("AM is receive only: the radio has no AM modulator."), None),
        Refusal::WfmRxOnly => (txt!("WFM is broadcast FM, receive only. For 25 kHz two-way FM pick FM, for 12.5 kHz NFM."), None),
        Refusal::Emergency => (txt!("An emergency frequency: only a person pressing PTT twice transmits here."), None),
        Refusal::ReleasePtt => (txt!("The timeout ended the last transmission. Release PTT, then press it again."), None),
        Refusal::Broadcast => (txt!("The broadcast receiver was still playing at key-up. Release PTT, then press it again. (TX-24)"), None),
        Refusal::Cable => (txt!("Console is connected over the cable: PTT is off until it disconnects. (TX-52)"), None),
        // Resident on purpose: SAFE-14 must show with the pack missing.
        Refusal::PttAtBoot => {
            let mut a = Buf::<96>::new();
            a.set(txtr!("PTT was held at power-on. Release every PTT, then press it again. (SAFE-14)").read().as_bytes());
            return (a, crate::text::Text::EMPTY);
        }
        Refusal::Hot => (txt!("The transmitter is cooling after a long time keyed."), Some(txt!("It transmits again in a few minutes. (TX-31)"))),
        Refusal::CalSession => (txt!("A PA calibration is running: only the local PTT on its slot keys it."), None),
    };
    let mut a = Buf::<96>::new();
    let t = crate::text::load(reason);
    if t.is_empty() {
        let _ = uwrite!(a, "TX refused (code {})", why as u8);
    } else if why == Refusal::OutOfBand {
        fn s(b: &[u8]) -> &str {
            core::str::from_utf8(b).unwrap_or("")
        }
        fmt_into(&mut a, t.as_str(), &[Arg::S(s(fq.as_bytes())), Arg::S(band), Arg::S(app.set.tx_region().name()), Arg::S(s(lo.as_bytes())), Arg::S(s(hi.as_bytes()))]);
    } else {
        fmt_into(&mut a, t.as_str(), &[Arg::S(core::str::from_utf8(fq.as_bytes()).unwrap_or(""))]);
    }
    (a, more.map_or(crate::text::Text::EMPTY, crate::text::load))
}

/// "430" or "24.89": a band edge in MHz, as short as it goes.
fn mhz_text(f: Freq10, b: &mut Buf<96>) {
    let (m, k) = (f / 100_000, f % 100_000 / 1000);
    let _ = uwrite!(b, "{}", m);
    if k != 0 {
        let _ = uwrite!(b, ".{}{}", k / 10, k % 10);
    }
}

// ---- Emergency prompt ----

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Emergency {
    pub slot: u8,
    /// APRS-21.3: the APRS frequency's prompt (data only), not an emergency frequency's.
    pub aprs: bool,
}

impl View for Emergency {
    fn name(self) -> crate::text::Txt {
        if self.aprs { txt!("APRS frequency") } else { txt!("Emergency frequency") }
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(if self.aprs { b"APRS" as &[u8] } else { b"Distress" }); // 8 or fewer (SBAR-5)
    }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        if (e.key, e.press) == (Key::Exit, Press::Short) {
            app.back();
        }
    }

    /// TX-3: the second PTT within 5 s transmits; the first one's release does nothing. VOX and remote PTT never
    /// confirm it (TX-35, LINK-20): neither is a person pressing PTT.
    fn ptt(self, app: &mut App, down: bool) {
        if down && !app.vox_on && !app.virtual_ptt {
            app.screen = Screen::Home;
            key_as(app, self.slot, true);
        }
    }

    fn tick(self, app: &mut App, _: &LiveAll) {
        if crate::after(app.now, app.radio.t0) {
            app.go_home();
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, _: &Cx<impl ChannelStore>) {
        let (y, h) = (80, 120);
        let f = tx_freq(app, self.slot);
        if app.dirty(1, Mix::new().h(&f).get()) {
            let mut a = Buf::<64>::new();
            if self.aprs {
                // APRS-21.3: data only while C is the APRS slot.
                parts::dialog(lcd, y, h, b"APRS frequency: data only", AMBER);
                let _ = uwrite!(a, "{} MHz carries APRS packets; voice blocks them.", txt(w::freq3(f).as_bytes()));
            } else {
                parts::dialog(lcd, y, h, b"Emergency frequency", AMBER);
                let _ = uwrite!(a, "{} MHz is kept for distress and rescue.", txt(w::freq3(f).as_bytes()));
            }
            wrap(lcd, 19, 204, y + 45, 17, 2, a.as_bytes(), &UI_12, TEXT, SURFACE);
            w::field(lcd, 19, 204, y + 70, y + 92, y + 86, b"PTT again to transmit", const { &w::st(&UI_12B, AMBER, SURFACE, Align::Left) });
        }
        let left = app.radio.t0.wrapping_sub(app.now).min(EMERGENCY_MS);
        let s = left.div_ceil(1000);
        if app.dirty(2, Mix::new().h(&(left / 100)).get()) {
            parts::bar(lcd, 19, y + 100, 170, 6, left, EMERGENCY_MS, AMBER, SURFACE);
            let mut b = Buf::<8>::new();
            let _ = uwrite!(b, "{} s", s);
            w::field(lcd, 192, 30, y + 95, y + 111, y + 107, b.as_bytes(), const { &w::st(&UI_12, SUB, SURFACE, Align::Right) });
        }
    }

    fn hints(self, _: &App) -> HintList {
        crate::hints!("PTT" "Transmit", "BACK" "Cancel").list()
    }
}
