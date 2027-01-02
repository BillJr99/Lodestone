//! The PA calibration session (card lode-pa-cal): the policy the firmware caller and the Companion
//! screen share, host-tested here.
//!
//! The person, never the phone, keys the radio: the session arms a point and the firmware keys when the
//! person presses PTT, for at most [`KEY_MAX_MS`], with at least [`BETWEEN_MS`] between key-ups and a
//! [`SESSION_MAX_MS`] whole-session limit. The six fixed DAC points come from [`ussb::cal`]; the table is
//! built only from a rising set of at least four real readings. The phone records a reading or skips a
//! point, saves the table, resets the record or cancels the session.
//!
//! The firmware's own decisions (drive cap, key gate, session exit, published table, 3 s limit) are the
//! small functions here, so host tests exercise the exact code the radio runs.

use ferrite_core::pacal::{PaCal, DEFAULT_TABLE};
use ussb::cal;
pub use ussb::cal::drive_dac as cal_drive;
pub use ussb::cal::POINTS;

/// One key-up's most, in milliseconds.
pub const KEY_MAX_MS: u32 = ferrite_core::msg::PA_CAL_KEY_MAX_MS;
/// The least time between two key-ups, in milliseconds.
pub const BETWEEN_MS: u32 = ferrite_core::msg::PA_CAL_BETWEEN_MS;
/// The whole session's most, in milliseconds.
pub const SESSION_MAX_MS: u32 = ferrite_core::msg::PA_CAL_SESSION_MAX_MS;
/// The six fixed DAC points.
pub const POINT_COUNT: usize = 6;
/// The speech gate the record keeps (ussb::pa::DEFAULT_GATE): the calibrated table does not change it.
pub const DEFAULT_GATE: u8 = ussb::pa::DEFAULT_GATE;
/// The most a reading may claim, in hundredths of a watt (20.00 W).
pub const MAX_CENTIWATTS: u32 = 2_000;
/// A front-panel key: no local PTT slot.
pub const FRONT_KEY: u8 = 0xFF;

/// Whether a reading is a sane wattmeter value for this Low-power calibration.
pub fn cal_watts_ok(centiwatts: u32) -> bool {
    centiwatts > 0 && centiwatts <= MAX_CENTIWATTS
}

/// Card lode-pa-cal H2/F1: a key-up is allowed while a session runs only for the local calibration PTT.
pub fn cal_key_allowed(local_ptt: bool) -> bool {
    local_ptt
}

/// Card lode-pa-cal F1/K1: a session cannot arm while a transmission is already running (the crossband
/// repeater keyed, a remote PTT, an SSB or FT8 run, a satellite pass).
pub fn cal_arm_ok(transmission_running: bool) -> bool {
    !transmission_running
}

/// Card lode-pa-cal K2: a `CalSession` refusal keeps the session's queued plan, so the person's next PTT
/// on the planned slot can still key. Any other refusal drops the plan.
pub fn cal_plan_kept(why: ferrite_core::txplan::Refusal) -> bool {
    why == ferrite_core::txplan::Refusal::CalSession
}

/// Card lode-pa-cal F-L1: a session whose five minutes ran out is over, even if the phone is gone. The
/// radio tick uses this to clear a stale session and give normal transmit back.
pub fn cal_expired(started_us: u32, now_us: u32) -> bool {
    !cal_session_ok(started_us, now_us)
}

/// Card lode-pa-cal H4: the firmware's own ten-second gap, in microseconds.
pub fn cal_gap_ok(had_key: bool, last_key_us: u32, now_us: u32) -> bool {
    !had_key || now_us.wrapping_sub(last_key_us) >= BETWEEN_MS * 1_000
}

/// Card lode-pa-cal H4: the firmware's own five-minute session end, in microseconds.
pub fn cal_session_ok(started_us: u32, now_us: u32) -> bool {
    now_us.wrapping_sub(started_us) < SESSION_MAX_MS * 1_000
}

/// Card lode-pa-cal M6 (firmware half): the three-second limit, in microseconds.
pub fn cal_limit_reached(keyed_us: u32, now_us: u32) -> bool {
    now_us.wrapping_sub(keyed_us) >= KEY_MAX_MS * 1_000
}

/// Card lode-pa-cal M6: how a running calibration key-up ends.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyEnd {
    /// Still inside the three seconds, or the radio has not reported the unkey yet.
    Wait,
    /// The radio is unkeyed at the three-second limit: clear the run and unkey the session.
    End,
}

/// Card lode-pa-cal M6: the firmware's three-second limit decision. It waits for the radio's own
/// `keyed = 0` report and never clears the run while the radio still says keyed.
pub fn cal_key_end(keyed_us: u32, now_us: u32, radio_keyed: bool) -> KeyEnd {
    if !radio_keyed && now_us.wrapping_sub(keyed_us) >= KEY_MAX_MS * 1_000 {
        KeyEnd::End
    } else {
        KeyEnd::Wait
    }
}

/// Card lode-pa-cal H5: the table to publish, stored or default.
pub fn cal_published(cal: Option<PaCal>) -> [u8; 17] {
    match cal {
        Some(c) if c.calibrated() => c.table,
        _ => DEFAULT_TABLE,
    }
}

/// A phone command.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cmd {
    /// Start a session. The dummy load must be confirmed, no transmission may be running, and the active
    /// slot must sit in a US phone segment.
    Start { confirmed: bool, busy: bool, region_ok: bool },
    /// Record the hundredths of a watt read on the wattmeter for `point`.
    Watts { point: u8, centiwatts: u32 },
    /// Skip `point`: no reading, the default shape keeps its place.
    Skip { point: u8 },
    /// Build the table and save the record.
    Save,
    /// Erase the record: the default curve, "Not calibrated".
    Reset,
    /// End the session.
    Cancel,
}

/// Why a command or a key-up was refused.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// No session is active.
    NotActive,
    /// A session is already active.
    Active,
    /// The dummy load was not confirmed.
    DummyLoad,
    /// A transmission is already running: no session starts.
    TxBusy,
    /// The region is not US or the active slot is outside the US phone segments.
    Region,
    /// The radio is keyed: no command changes a keyed session.
    Keyed,
    /// The point is not 0..6.
    BadPoint,
    /// The point was not keyed yet: a reading needs a key-up first.
    NotKeyed,
    /// The reading is outside a sane wattmeter range (over 20.00 W).
    TooHigh,
    /// Fewer than four real readings.
    TooFewPoints,
    /// The readings do not rise with the DAC.
    NotRising,
    /// The last key-up was less than [`BETWEEN_MS`] ago.
    Between,
    /// The five-minute session ended.
    SessionEnded,
    /// Every point is recorded or skipped.
    AllPointsDone,
}

/// What the firmware caller or the screen should do.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    /// Nothing.
    None,
    /// Refuse, with the reason.
    Refuse(Refusal),
    /// The person pressed PTT: key this DAC for at most [`KEY_MAX_MS`].
    KeyUp { point: u8, dac: u8 },
    /// Unkey at once (a key, a link loss, the three-second limit or the session end).
    Unkey,
    /// A valid table: write this record.
    Save { gate: u8, table: [u8; 17] },
    /// Erase the record.
    Reset,
}

/// The session as the screen shows it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct State {
    pub active: bool,
    pub confirmed: bool,
    /// The speech gate the record keeps.
    pub gate: u8,
    /// The point the next PTT keys, 0..6; 6 when every point is handled.
    pub point: u8,
    /// The six readings, hundredths of a watt: `None` not taken or skipped, `Some(0)` under
    /// the meter's floor.
    pub readings: [Option<u32>; POINT_COUNT],
    pub skipped: [bool; POINT_COUNT],
    /// Which points have actually been keyed this session (F9: a reading needs one).
    pub keyed_points: [bool; POINT_COUNT],
    pub keyed: bool,
    pub started_ms: u32,
    pub last_key_ms: u32,
    /// Whether a key-up has happened this session (the gap check’s first pass).
    pub had_key: bool,
    pub calibrated: bool,
    /// A save was handed to the store and has not been read back yet.
    pub pending_save: bool,
    /// The table the pending save wrote; the read-back must match it (F4).
    pub pending_expected: [u8; 17],
    /// How many state polls have waited on the pending save.
    pub pending_polls: u8,
    /// The last save's read-back differed from what was saved (F4).
    pub save_failed: bool,
    pub table: [u8; 17],
}

impl State {
    /// The blank state; a `const` so [`PaCalSession::new`] is const.
    pub const EMPTY: Self = Self {
        active: false,
        confirmed: false,
        gate: 0,
        point: 0,
        readings: [None; POINT_COUNT],
        skipped: [false; POINT_COUNT],
        keyed_points: [false; POINT_COUNT],
        keyed: false,
        started_ms: 0,
        last_key_ms: 0,
        had_key: false,
        calibrated: false,
        pending_save: false,
        pending_expected: [0; 17],
        pending_polls: 0,
        save_failed: false,
        table: [0; 17],
    };
}

/// The session. The clock is the caller's `now` (ms), the same one the firmware's key-up uses.
pub struct PaCalSession {
    st: State,
    gate: u8,
}

impl PaCalSession {
    /// A session with the speech gate `gate`; the stored table starts at the default curve.
    pub const fn new(gate: u8) -> Self {
        Self {
            st: State { gate, table: DEFAULT_TABLE, ..State::EMPTY },
            gate,
        }
    }

    /// The current state.
    pub fn state(&self) -> State {
        self.st
    }

    /// The stored record, if one was loaded.
    pub fn record_loaded(&mut self, cal: Option<PaCal>) {
        match cal {
            Some(c) if c.calibrated() => {
                self.st.calibrated = true;
                self.st.table = c.table;
            }
            _ => {
                self.st.calibrated = false;
                self.st.table = DEFAULT_TABLE;
            }
        }
    }

    /// Card lode-pa-cal F5: the store accepted the write; wait for the read-back to match.
    pub fn save_pending(&mut self, table: [u8; 17]) {
        self.st.pending_save = true;
        self.st.pending_expected = table;
        self.st.pending_polls = 0;
        self.st.save_failed = false;
    }

    /// Card lode-pa-cal F4: the read-back matches the saved table. Now, and only now, the session
    /// says Calibrated and ends.
    pub fn save_verified(&mut self) {
        self.st.calibrated = true;
        self.st.table = self.st.pending_expected;
        self.st.pending_save = false;
        self.st.save_failed = false;
        self.st.active = false;
        self.st.keyed = false;
    }

    /// Count one state poll spent waiting on the read-back.
    pub fn bump_pending_poll(&mut self) {
        self.st.pending_polls = self.st.pending_polls.saturating_add(1);
    }

    /// Card lode-pa-cal F4/F5: the read-back differs or never landed. Keep the readings and the
    /// session so Save can be tried again; the screen says Save failed.
    pub fn save_failed(&mut self) {
        self.st.pending_save = false;
        self.st.save_failed = true;
    }

    /// Card lode-pa-cal F5: the store accepted the erase.
    pub fn reset_done(&mut self) {
        self.st.calibrated = false;
        self.st.pending_save = false;
        self.st.save_failed = false;
        self.st.table = DEFAULT_TABLE;
    }

    /// A phone command.
    pub fn cmd(&mut self, c: Cmd, now_ms: u32) -> Action {
        match c {
            Cmd::Start { confirmed, busy, region_ok } => {
                if self.st.active {
                    return Action::Refuse(Refusal::Active);
                }
                if !confirmed {
                    return Action::Refuse(Refusal::DummyLoad);
                }
                // K1: a transmission already running (a remote PTT, FT8, a data key-up) blocks the
                // session, so no point of it can be marked keyed by that other run.
                if busy {
                    return Action::Refuse(Refusal::TxBusy);
                }
                // F-L2: an out-of-region or out-of-segment slot would arm, then the first PTT would end
                // the session OutOfBand and lose the readings.
                if !region_ok {
                    return Action::Refuse(Refusal::Region);
                }
                self.st.active = true;
                self.st.confirmed = true;
                self.st.point = 0;
                self.st.readings = [None; POINT_COUNT];
                self.st.skipped = [false; POINT_COUNT];
                self.st.keyed_points = [false; POINT_COUNT];
                self.st.keyed = false;
                self.st.started_ms = now_ms;
                self.st.last_key_ms = 0;
                self.st.had_key = false;
                self.st.pending_save = false;
                self.st.save_failed = false;
                Action::None
            }
            Cmd::Watts { point, centiwatts } => {
                if !self.st.active {
                    return Action::Refuse(Refusal::NotActive);
                }
                if self.st.keyed {
                    return Action::Refuse(Refusal::Keyed);
                }
                if point != self.st.point || point as usize >= POINT_COUNT {
                    return Action::Refuse(Refusal::BadPoint);
                }
                if !self.st.keyed_points[point as usize] {
                    return Action::Refuse(Refusal::NotKeyed);
                }
                if !cal_watts_ok(centiwatts) {
                    return Action::Refuse(Refusal::TooHigh);
                }
                self.st.readings[point as usize] = Some(centiwatts);
                self.st.skipped[point as usize] = false;
                self.st.save_failed = false;
                self.advance();
                Action::None
            }
            Cmd::Skip { point } => {
                if !self.st.active {
                    return Action::Refuse(Refusal::NotActive);
                }
                if self.st.keyed {
                    return Action::Refuse(Refusal::Keyed);
                }
                if point != self.st.point || point as usize >= POINT_COUNT {
                    return Action::Refuse(Refusal::BadPoint);
                }
                self.st.readings[point as usize] = None;
                self.st.skipped[point as usize] = true;
                self.st.save_failed = false;
                self.advance();
                Action::None
            }
            Cmd::Save => {
                if !self.st.active {
                    return Action::Refuse(Refusal::NotActive);
                }
                if self.st.keyed {
                    return Action::Refuse(Refusal::Keyed);
                }
                if self.st.point as usize >= POINT_COUNT && self.st.readings.iter().all(|r| r.is_none()) {
                    return Action::Refuse(Refusal::TooFewPoints);
                }
                match cal::table(&self.st.readings) {
                    Ok(table) => Action::Save { gate: self.gate, table },
                    Err(cal::Refusal::TooFewPoints) => Action::Refuse(Refusal::TooFewPoints),
                    Err(cal::Refusal::NotRising) => Action::Refuse(Refusal::NotRising),
                }
            }
            Cmd::Reset => {
                if self.st.keyed {
                    return Action::Refuse(Refusal::Keyed);
                }
                Action::Reset
            }
            Cmd::Cancel => self.cancel(),
        }
    }

    /// The person pressed PTT: arm the next unhandled point.
    pub fn ptt(&mut self, now_ms: u32) -> Action {
        if !self.st.active {
            return Action::None;
        }
        if self.st.keyed {
            return Action::None;
        }
        if now_ms.wrapping_sub(self.st.started_ms) >= SESSION_MAX_MS {
            return self.end(now_ms, Refusal::SessionEnded);
        }
        if self.st.had_key && now_ms.wrapping_sub(self.st.last_key_ms) < BETWEEN_MS {
            return Action::Refuse(Refusal::Between);
        }
        if self.st.point as usize >= POINT_COUNT {
            return Action::Refuse(Refusal::AllPointsDone);
        }
        let p = self.st.point as usize;
        if self.st.readings[p].is_some() || self.st.skipped[p] {
            self.advance();
            if self.st.point as usize >= POINT_COUNT {
                return Action::Refuse(Refusal::AllPointsDone);
            }
        }
        let point = self.st.point;
        Action::KeyUp { point, dac: POINTS[point as usize] }
    }

    /// The firmware keyed the point: start the three-second clock and mark the point keyed.
    pub fn key_down(&mut self, now_ms: u32) {
        self.st.keyed = true;
        self.st.last_key_ms = now_ms;
        self.st.had_key = true;
        if (self.st.point as usize) < POINT_COUNT {
            self.st.keyed_points[self.st.point as usize] = true;
        }
    }

    /// The caller's regular tick: the three-second key-up limit and the five-minute session end.
    /// The limit only clears the session's key once the radio reports it unkeyed, so an early
    /// release ends at once and a late report cannot count a second key-up.
    pub fn tick(&mut self, now_ms: u32, radio_keyed: bool) -> Action {
        if !self.st.active {
            return Action::None;
        }
        // The session end comes first: a session that runs out while keyed still ends it.
        if now_ms.wrapping_sub(self.st.started_ms) >= SESSION_MAX_MS {
            return self.end(now_ms, Refusal::SessionEnded);
        }
        if self.st.keyed && !radio_keyed {
            // An early release ends at once; at the limit the session unkeys and the caller drops the arm.
            let at_limit = now_ms.wrapping_sub(self.st.last_key_ms) >= KEY_MAX_MS;
            self.st.keyed = false;
            return if at_limit { Action::Unkey } else { Action::None };
        }
        Action::None
    }

    /// Any front-panel key stops the session.
    pub fn key(&mut self) -> Action {
        if !self.st.active {
            return Action::None;
        }
        self.cancel()
    }

    /// A link loss stops the session.
    pub fn link_lost(&mut self) -> Action {
        if !self.st.active {
            return Action::None;
        }
        self.cancel()
    }

    fn cancel(&mut self) -> Action {
        if !self.st.active {
            return Action::None;
        }
        self.st.active = false;
        self.st.keyed = false;
        // The Radio task may still hold the armed point: the caller always disarms.
        Action::Unkey
    }

    fn end(&mut self, _now_ms: u32, why: Refusal) -> Action {
        let keyed = self.st.keyed;
        self.st.active = false;
        self.st.keyed = false;
        if keyed {
            Action::Unkey
        } else {
            Action::Refuse(why)
        }
    }

    /// The next point with neither a reading nor a skip.
    fn advance(&mut self) {
        let mut i = self.st.point as usize;
        while i < POINT_COUNT && (self.st.readings[i].is_some() || self.st.skipped[i]) {
            i += 1;
        }
        self.st.point = i as u8;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn started() -> PaCalSession {
        let mut s = PaCalSession::new(10);
        assert_eq!(s.cmd(Cmd::Start { confirmed: true, busy: false, region_ok: true }, 0), Action::None);
        s
    }

    /// A real point cycle: PTT, key-down, the radio's unkey, then the reading.
    fn sample(s: &mut PaCalSession, centiwatts: u32, now: u32) -> Action {
        let p = s.state().point;
        assert_eq!(s.ptt(now), Action::KeyUp { point: p, dac: POINTS[p as usize] });
        s.key_down(now);
        let _ = s.tick(now + KEY_MAX_MS, false);
        s.cmd(Cmd::Watts { point: p, centiwatts }, now + KEY_MAX_MS + 1)
    }

    /// The starting table is the default curve, and a record loaded over it replaces it.
    #[test]
    fn the_starting_table_is_the_default_curve() {
        assert_eq!(PaCalSession::new(10).state().table, ussb::pa::DEFAULT_LUT);
    }

    /// No key without the dummy-load confirm, and a phone command alone never keys.
    #[test]
    fn no_key_without_the_dummy_load_and_no_phone_key() {
        let mut s = PaCalSession::new(10);
        assert_eq!(
            s.cmd(Cmd::Start { confirmed: false, busy: false, region_ok: true }, 0),
            Action::Refuse(Refusal::DummyLoad)
        );
        assert_eq!(s.ptt(0), Action::None, "no session, no key");
        assert_eq!(s.cmd(Cmd::Start { confirmed: true, busy: false, region_ok: true }, 0), Action::None);
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        // The phone recording a reading without a PTT keys nothing.
        s.key_down(0);
        let _ = s.tick(KEY_MAX_MS, false);
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 100 }, 1), Action::None);
        assert!(!s.state().keyed);
    }

    /// A link loss while keyed unkeys and ends the session.
    #[test]
    fn a_link_loss_while_keyed_unkeys() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        assert!(s.state().keyed);
        assert_eq!(s.link_lost(), Action::Unkey);
        assert!(!s.state().active);
        assert!(!s.state().keyed);
    }

    /// The three-second limit unkeys by itself.
    #[test]
    fn the_three_second_limit_unkeys() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(1_000);
        assert_eq!(s.tick(1_000 + KEY_MAX_MS, false), Action::Unkey);
        assert!(!s.state().keyed);
    }

    /// A reading is refused while the radio is keyed.
    #[test]
    fn watts_are_refused_while_keyed() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 100 }, 1), Action::Refuse(Refusal::Keyed));
        assert_eq!(s.cmd(Cmd::Skip { point: 0 }, 1), Action::Refuse(Refusal::Keyed));
        assert_eq!(s.cmd(Cmd::Reset, 1), Action::Refuse(Refusal::Keyed), "no erase while keyed");
    }

    /// F9: Watts and Skip only for the current point, and Watts only after that point was keyed.
    #[test]
    fn readings_need_the_current_point_keyed() {
        let mut s = started();
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 100 }, 0), Action::Refuse(Refusal::NotKeyed));
        assert_eq!(s.cmd(Cmd::Skip { point: 1 }, 0), Action::Refuse(Refusal::BadPoint));
        assert_eq!(sample(&mut s, 100, 0), Action::None);
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 400 }, 0), Action::Refuse(Refusal::BadPoint));
    }

    /// F3: a reading above 20.00 W is refused.
    #[test]
    fn watts_above_the_sane_top_are_refused() {
        let mut s = started();
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 100 }, 0), Action::Refuse(Refusal::NotKeyed));
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        let _ = s.tick(KEY_MAX_MS, false);
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: MAX_CENTIWATTS + 1 }, KEY_MAX_MS + 1), Action::Refuse(Refusal::TooHigh));
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: 0 }, KEY_MAX_MS + 2), Action::Refuse(Refusal::TooHigh), "0 W is not a reading");
        assert_eq!(s.cmd(Cmd::Watts { point: 0, centiwatts: MAX_CENTIWATTS }, KEY_MAX_MS + 3), Action::None);
    }

    /// F6: all points read leaves point 6 and PTT refuses; Save still works.
    #[test]
    fn all_points_done_refuses_another_key_up() {
        let mut s = started();
        for i in 0..6u32 {
            assert_eq!(sample(&mut s, (i + 1) * 100, i * BETWEEN_MS), Action::None);
        }
        assert_eq!(s.state().point, 6);
        assert_eq!(s.ptt(6 * BETWEEN_MS), Action::Refuse(Refusal::AllPointsDone));
        assert!(matches!(s.cmd(Cmd::Save, 0), Action::Save { .. }));
    }

    /// A set that falls, or has fewer than four real readings, is refused.
    #[test]
    fn a_falling_or_thin_set_is_refused() {
        let mut s = started();
        for (i, w) in [(0u32, 900u32), (1, 400), (2, 900), (3, 1600)] {
            assert_eq!(sample(&mut s, w, i * BETWEEN_MS), Action::None);
        }
        assert_eq!(s.cmd(Cmd::Save, 0), Action::Refuse(Refusal::NotRising));

        let mut t = started();
        for (i, w) in [(0u32, 100u32), (1, 400), (2, 900)] {
            assert_eq!(sample(&mut t, w, i * BETWEEN_MS), Action::None);
        }
        assert_eq!(t.cmd(Cmd::Save, 0), Action::Refuse(Refusal::TooFewPoints));
    }

    /// A save ends the session only after the read-back matches; a failed save keeps the readings.
    #[test]
    fn save_and_reset() {
        let mut s = started();
        for i in 0..6u32 {
            assert_eq!(sample(&mut s, (i + 1) * 100, i * BETWEEN_MS), Action::None);
        }
        let saved = match s.cmd(Cmd::Save, 0) {
            Action::Save { gate, table } => {
                assert_eq!(gate, 10);
                assert!(table.windows(2).all(|w| w[0] <= w[1]));
                table
            }
            other => panic!("save refused: {other:?}"),
        };
        // The store accepted it: still active until the read-back matches.
        s.save_pending(saved);
        assert!(s.state().active, "F5: the session stays until the read-back");
        assert!(s.state().pending_save);
        // F4: an old, different record is Save failed; readings stay and Save is possible again.
        s.save_failed();
        assert!(s.state().save_failed);
        assert!(s.state().active);
        assert_eq!(s.state().readings[0], Some(100));
        assert!(matches!(s.cmd(Cmd::Save, 0), Action::Save { .. }));
        s.save_pending(saved);
        s.save_verified();
        assert!(s.state().calibrated);
        assert!(!s.state().pending_save);
        assert!(!s.state().active);
        assert_eq!(s.state().table, saved);
        // Reset changes nothing until the store accepts the erase.
        assert_eq!(s.cmd(Cmd::Reset, 0), Action::Reset);
        assert!(!s.state().active);
        s.reset_done();
        assert!(!s.state().calibrated);
        assert_eq!(s.state().table, DEFAULT_TABLE);
    }

    /// The ten-second gap between key-ups and the five-minute session end.
    #[test]
    fn the_gap_and_the_session_end() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        assert_eq!(s.tick(KEY_MAX_MS, false), Action::Unkey);
        assert_eq!(s.ptt(BETWEEN_MS - 1), Action::Refuse(Refusal::Between));
        assert_eq!(s.ptt(BETWEEN_MS), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(BETWEEN_MS);
        assert_eq!(s.tick(BETWEEN_MS + SESSION_MAX_MS, false), Action::Unkey, "the session ends keyed");
        assert!(!s.state().active);
    }

    /// A skipped point keeps its place and the session still saves from four readings.
    #[test]
    fn a_skipped_point_keeps_its_place() {
        let mut s = started();
        assert_eq!(s.cmd(Cmd::Skip { point: 0 }, 0), Action::None);
        for (i, w) in [(1u32, 100u32), (2, 400), (3, 900), (4, 1600), (5, 2000)] {
            assert_eq!(sample(&mut s, w, i * BETWEEN_MS), Action::None);
        }
        assert!(matches!(s.cmd(Cmd::Save, 0), Action::Save { .. }));
        assert!(s.state().skipped[0]);
    }

    /// H2: the firmware's key gate allows only the local calibration PTT.
    #[test]
    fn cal_gate_only_local_ptt() {
        assert!(!cal_key_allowed(false), "automatic, VOX, beacon, crossband, remote PTT wait");
        assert!(cal_key_allowed(true), "the person's local PTT keys");
    }

    /// F1: arming is refused while a transmission is already running.
    #[test]
    fn arm_refused_while_repeater_keyed() {
        assert!(!cal_arm_ok(true));
        assert!(cal_arm_ok(false));
    }

    /// K1: a running transmission blocks the Start; no session arms and no point can be marked keyed.
    #[test]
    fn start_refuses_a_running_transmission() {
        let mut s = PaCalSession::new(10);
        assert_eq!(
            s.cmd(Cmd::Start { confirmed: true, busy: true, region_ok: true }, 0),
            Action::Refuse(Refusal::TxBusy)
        );
        assert!(!s.state().active);
        assert_eq!(s.ptt(0), Action::None, "no session, no key");
    }

    /// K2: a `CalSession` refusal keeps the queued plan; any other refusal drops it.
    #[test]
    fn a_cal_session_refusal_keeps_the_plan() {
        use ferrite_core::txplan::Refusal as TxRefusal;
        assert!(cal_plan_kept(TxRefusal::CalSession));
        assert!(!cal_plan_kept(TxRefusal::InProgress));
        assert!(!cal_plan_kept(TxRefusal::Locked));
    }

    /// F-L1: the radio's own five-minute end, used to clear a stale session (a dead phone).
    #[test]
    fn a_session_past_five_minutes_is_expired() {
        assert!(cal_expired(0, SESSION_MAX_MS * 1_000));
        assert!(!cal_expired(0, SESSION_MAX_MS * 1_000 - 1));
    }

    /// F-L2: an out-of-region or out-of-segment slot refuses the Start, so the readings are not lost.
    #[test]
    fn start_refuses_a_non_us_slot() {
        let mut s = PaCalSession::new(10);
        assert_eq!(
            s.cmd(Cmd::Start { confirmed: true, busy: false, region_ok: false }, 0),
            Action::Refuse(Refusal::Region)
        );
        assert!(!s.state().active);
    }

    /// H1: the firmware's drive function never exceeds the factory Low level.
    #[test]
    fn cal_drive_cap_used() {
        for &p in POINTS.iter() {
            let d = cal_drive(p, 80).unwrap();
            assert!(d <= 80, "{p} drove {d}");
        }
        assert_eq!(cal_drive(POINTS[0], 0), None);
    }

    /// H4/M6: the firmware's own gap, session and three-second decisions.
    #[test]
    fn firmware_timing_decisions() {
        assert!(cal_gap_ok(false, 0, 0));
        assert!(!cal_gap_ok(true, 1_000, 1_000 + BETWEEN_MS * 1_000 - 1));
        assert!(cal_gap_ok(true, 1_000, 1_000 + BETWEEN_MS * 1_000));
        assert!(cal_session_ok(0, SESSION_MAX_MS * 1_000 - 1));
        assert!(!cal_session_ok(0, SESSION_MAX_MS * 1_000));
        assert!(!cal_limit_reached(0, KEY_MAX_MS * 1_000 - 1));
        assert!(cal_limit_reached(0, KEY_MAX_MS * 1_000));
        // M6: still keyed at 3 s waits; once the radio reports unkeyed at the limit it ends.
        assert_eq!(cal_key_end(0, KEY_MAX_MS * 1_000, true), KeyEnd::Wait);
        assert_eq!(cal_key_end(0, KEY_MAX_MS * 1_000 - 1, false), KeyEnd::Wait);
        assert_eq!(cal_key_end(0, KEY_MAX_MS * 1_000, false), KeyEnd::End);
    }

    /// N1: the core's default table is byte-for-byte ussb's PA curve, so an erase and a fresh mount
    /// publish the same curve.
    #[test]
    fn the_core_default_table_matches_the_pa_curve() {
        assert_eq!(ferrite_core::pacal::DEFAULT_TABLE, ussb::pa::DEFAULT_LUT);
        assert_eq!(cal_published(None), ussb::pa::DEFAULT_LUT);
    }

    /// H5: the published table is the stored one, or the default with no record.
    #[test]
    fn published_table_is_stored_or_default() {
        let table = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 255];
        assert_eq!(cal_published(None), DEFAULT_TABLE);
        assert_eq!(cal_published(Some(PaCal::new(10, table))), table);
    }
}
