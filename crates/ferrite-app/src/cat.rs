//! FT-817 CAT session management and App dispatch.
//!
//! CAT is opt-in, off at boot, mutually exclusive (`Cable` vs `Bluetooth`),
//! refuses Bluetooth when a PIN lock is configured, and rejects mutations while
//! transmitting, locked, channel-only, scanning, or held by APRS.

use crate::chan::ChannelStore;
use crate::screens::activity::Mode;
use crate::slotctl::SlotChange;
use crate::term::Sink;
use crate::App;
use ferrite_core::cat::{rssi_to_s_nibble, CatMode, Cmd, ParseErr, Parser, Reply};
use ferrite_core::msg::LiveAll;

/// Selected physical port holding the raw FT-817 CAT stream (volatile; `Off` at boot).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[repr(u8)]
pub enum CatPort {
    #[default]
    Off = 0,
    Cable = 1,
    Bt = 2,
}

impl CatPort {
    pub const fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Cable,
            2 => Self::Bt,
            _ => Self::Off,
        }
    }
}

/// On-radio `MENU 0 9 2 4` choice labels.
pub const CAT_PORTS: [&str; 3] = ["Off", "Cable", "Bluetooth"];

/// Inactivity timeout (ms) before CAT automatically releases the port.
pub const CAT_IDLE_MS: u32 = 120_000;

/// Bitmasks for [`App::cat_busy`], tracking whether an existing native session
/// (Link or terminal) currently owns the Cable (`1`) or Bluetooth (`2`) port.
pub const CAT_BUSY_CABLE: u8 = 1;
pub const CAT_BUSY_BT: u8 = 2;

/// Bounded per-port CAT protocol state owned by [`crate::ports::Ports`].
pub struct CatSession {
    parser: Parser,
    reply: Reply,
    reply_off: u8,
    active_port: CatPort,
    last_ms: u32,
}

impl Default for CatSession {
    fn default() -> Self {
        Self::new()
    }
}

impl CatSession {
    pub const fn new() -> Self {
        Self {
            parser: Parser::new(),
            reply: Reply::empty(),
            reply_off: 0,
            active_port: CatPort::Off,
            last_ms: 0,
        }
    }

    /// Clears partial incoming bytes and any queued reply.
    pub fn reset(&mut self) {
        self.parser.clear();
        self.reply = Reply::empty();
        self.reply_off = 0;
    }

    pub const fn has_reply(&self) -> bool {
        (self.reply_off as usize) < self.reply.len()
    }

    pub const fn active(&self) -> bool {
        !matches!(self.active_port, CatPort::Off)
    }

    pub const fn owns(&self, is_bt: bool) -> bool {
        match self.active_port {
            CatPort::Cable => !is_bt,
            CatPort::Bt => is_bt,
            CatPort::Off => false,
        }
    }

    pub const fn ready_for(&self, is_bt: bool) -> bool {
        !self.owns(is_bt) || !self.has_reply()
    }

    pub const fn pending_bytes(&self) -> usize {
        self.parser.pending()
    }

    pub const fn is_desynced(&self) -> bool {
        self.parser.is_desynced()
    }

    /// Synchronizes CAT ownership with current lock, PIN, Bluetooth, KISS, and timeout state.
    pub fn sync(&mut self, app: &mut App, busy: u8, now: u32) {
        app.set_cat_busy(busy);
        let cur = app.cat_port();
        if cur != self.active_port {
            self.reset();
            self.active_port = cur;
            self.last_ms = now;
        }
        let release = match cur {
            CatPort::Off => false,
            CatPort::Cable => {
                app.locked()
                    || app.set.kiss_on_cable()
                    || now.wrapping_sub(self.last_ms) >= CAT_IDLE_MS
            }
            CatPort::Bt => {
                app.locked()
                    || !app.bt_on()
                    || app.pin_required()
                    || app.set.kiss_on_bt()
                    || now.wrapping_sub(self.last_ms) >= CAT_IDLE_MS
            }
        };
        if release {
            app.clear_cat();
            self.active_port = CatPort::Off;
            self.reset();
        }
    }

    /// Whole seconds remaining before inactivity release (0 when inactive).
    pub fn remaining_s(&self, app: &App, now: u32) -> u16 {
        if app.cat_port() == CatPort::Off || self.active_port != app.cat_port() {
            return 0;
        }
        let elapsed = now.wrapping_sub(self.last_ms);
        if elapsed >= CAT_IDLE_MS {
            0
        } else {
            (CAT_IDLE_MS - elapsed).div_ceil(1000) as u16
        }
    }

    /// Consumes one byte from the active CAT port and prepares at most one bounded reply.
    pub fn feed(
        &mut self,
        app: &mut App,
        store: &impl ChannelStore,
        live: &LiveAll,
        other_writing: bool,
        b: u8,
        now: u32,
    ) {
        self.last_ms = now;
        let Some(res) = self.parser.push(b, now) else {
            return;
        };
        self.reply = match res {
            Ok(cmd) => dispatch(app, store, live, other_writing, cmd),
            Err(ParseErr::BadBcd | ParseErr::UnsupportedMode(_)) => Reply::nack(),
            Err(
                ParseErr::BadParams
                | ParseErr::PttForbidden(_)
                | ParseErr::EepromForbidden
                | ParseErr::UnsupportedOpcode(_),
            ) => Reply::empty(),
        };
        self.reply_off = 0;
    }

    /// Expires stale half-frames and drains queued reply bytes into the owning transport sink.
    pub fn poll(&mut self, sink: &mut impl Sink, now: u32) {
        self.parser.expire(now);
        let rem = &self.reply.as_slice()[self.reply_off as usize..];
        if rem.is_empty() {
            return;
        }
        let n = rem.len().min(sink.room());
        if n > 0 {
            sink.put(&rem[..n]);
            self.reply_off += n as u8;
            if !self.has_reply() {
                self.reply = Reply::empty();
                self.reply_off = 0;
            }
        }
    }
}

fn slot_to_cat_mode(mode: u8) -> Option<CatMode> {
    match mode {
        0 | 1 => Some(CatMode::Fm), // FM (25 kHz) and NFM (12.5 kHz)
        2 | 7 => Some(CatMode::Am), // AM and NAM (8.33 kHz)
        _ => None,                  // WFM (6) and HF-only modes are not aliased to ordinary FM
    }
}

fn cat_to_slot_mode(mode: CatMode) -> Option<u8> {
    match mode {
        CatMode::Fm => Some(0),
        CatMode::Am => Some(2),
        CatMode::Lsb | CatMode::Usb | CatMode::Cw => None,
    }
}

fn active_ab_slot(app: &App) -> Option<u8> {
    if app.active < 2 && app.radio.mode == Mode::Off {
        Some(app.active)
    } else {
        None
    }
}

fn tx_active(app: &App, live: &LiveAll) -> bool {
    app.radio.keyed.is_some() || app.radio.data_keyed || live.tx.keyed
}

fn slot_mutable(app: &App, slot: u8, tx_busy: bool, other_writing: bool) -> bool {
    !tx_busy
        && !other_writing
        && !app.locked()
        && !app.set.chan_only
        && !app.aprs_slot(slot)
        && (app.scan_mask & (1 << slot)) == 0
        && !app.slot_off(slot)
}

/// Dispatches one validated FT-817 command against `App` and `LiveAll`.
// Keep the firmware command jump table local to this function for the stack audit.
#[cfg_attr(target_os = "none", inline(never))]
pub fn dispatch(
    app: &mut App,
    store: &impl ChannelStore,
    live: &LiveAll,
    other_writing: bool,
    cmd: Cmd,
) -> Reply {
    let tx_busy = tx_active(app, live);
    match cmd {
        Cmd::GetFreqMode => {
            let Some(slot) = active_ab_slot(app) else {
                return Reply::empty();
            };
            let st = app.slot_state(slot);
            let Some(mode) = slot_to_cat_mode(st.mode) else {
                return Reply::empty();
            };
            Reply::freq_mode(st.freq, mode).unwrap_or_else(Reply::empty)
        }
        Cmd::SetFreq(freq) => {
            let Some(slot) = active_ab_slot(app) else {
                return Reply::nack();
            };
            if !slot_mutable(app, slot, tx_busy, other_writing) {
                return Reply::nack();
            }
            let ch = SlotChange { freq: Some(freq), ..Default::default() };
            if app.slot_apply(slot, &ch, store).is_ok() {
                Reply::ack()
            } else {
                Reply::nack()
            }
        }
        Cmd::SetMode(mode) => {
            let Some(slot) = active_ab_slot(app) else {
                return Reply::nack();
            };
            if !slot_mutable(app, slot, tx_busy, other_writing) {
                return Reply::nack();
            }
            let Some(slot_mode) = cat_to_slot_mode(mode) else {
                return Reply::nack();
            };
            let ch = SlotChange { mode: Some(slot_mode), ..Default::default() };
            if app.slot_apply(slot, &ch, store).is_ok() {
                Reply::ack()
            } else {
                Reply::nack()
            }
        }
        Cmd::ToggleVfo => {
            let Some(cur) = active_ab_slot(app) else {
                return Reply::nack();
            };
            let next = 1 - cur;
            if tx_busy
                || other_writing
                || app.locked()
                || app.set.chan_only
                || app.aprs_slot(next)
                || (app.scan_mask & ((1 << cur) | (1 << next))) != 0
                || app.slot_off(next)
            {
                return Reply::nack();
            }
            let ch = SlotChange { active: true, ..Default::default() };
            if app.slot_apply(next, &ch, store).is_ok() {
                Reply::ack()
            } else {
                Reply::nack()
            }
        }
        Cmd::ReadVfoState => {
            let Some(slot) = active_ab_slot(app) else {
                return Reply::empty();
            };
            Reply::vfo_state(slot == 1)
        }
        Cmd::ReadRxStatus => {
            let Some(slot) = active_ab_slot(app) else {
                return Reply::rx_status(0, true);
            };
            let sl = live.slots[slot as usize];
            let avail = live.chips != 0 && !live.rx_asleep;
            let s_nibble = if avail { rssi_to_s_nibble(sl.rssi) } else { 0 };
            let sq_closed = !(avail && sl.squelch_open);
            Reply::rx_status(s_nibble, sq_closed)
        }
        Cmd::ReadTxStatus => Reply::tx_status(tx_busy),
    }
}
