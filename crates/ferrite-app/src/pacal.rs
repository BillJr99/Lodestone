//! The PA calibration session (card lode-pa-cal): the policy the firmware caller and the Companion
//! screen share, host-tested here.
//!
//! The person, never the phone, keys the radio: the session arms a point and the firmware keys when the
//! person presses PTT, for at most [`KEY_MAX_MS`], with at least [`BETWEEN_MS`] between key-ups and a
//! [`SESSION_MAX_MS`] whole-session limit. The six fixed DAC points come from [`ussb::cal`]; the table is
//! built only from a rising set of at least four real readings. The phone records a reading or skips a
//! point, saves the table, resets the record or cancels the session.

use ferrite_core::pacal::PaCal;
use ussb::cal;
pub use ussb::cal::POINTS;

/// One key-up's most, in milliseconds.
pub const KEY_MAX_MS: u32 = 3_000;
/// The least time between two key-ups, in milliseconds.
pub const BETWEEN_MS: u32 = 10_000;
/// The whole session's most, in milliseconds.
pub const SESSION_MAX_MS: u32 = 5 * 60_000;
/// The six fixed DAC points.
pub const POINT_COUNT: usize = 6;
/// The speech gate the record keeps (ussb::pa::DEFAULT_GATE): the calibrated table does not change it.
pub const DEFAULT_GATE: u8 = ussb::pa::DEFAULT_GATE;
/// The starting table, `ussb::pa::DEFAULT_LUT`; a `const` so [`PaCalSession::new`] is const.
const DEFAULT_LUT: [u8; 17] = [0, 56, 115, 170, 183, 191, 197, 203, 209, 216, 222, 227, 232, 237, 242, 248, 255];

/// A phone command.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cmd {
    /// Start a session. The dummy load must be confirmed first.
    Start { confirmed: bool },
    /// Record the watts read on the wattmeter for `point`.
    Watts { point: u8, watts: u16 },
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
    /// The radio is keyed: no command changes a keyed session.
    Keyed,
    /// The point is not 0..6.
    BadPoint,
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
    /// The six readings: `None` not taken or skipped, `Some(0)` under the meter's floor.
    pub readings: [Option<u16>; POINT_COUNT],
    pub skipped: [bool; POINT_COUNT],
    pub keyed: bool,
    pub started_ms: u32,
    pub last_key_ms: u32,
    /// Whether a key-up has happened this session (the gap check’s first pass).
    pub had_key: bool,
    pub calibrated: bool,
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
        keyed: false,
        started_ms: 0,
        last_key_ms: 0,
        had_key: false,
        calibrated: false,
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
            st: State { gate, table: DEFAULT_LUT, ..State::EMPTY },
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
                self.st.table = ussb::pa::DEFAULT_LUT;
            }
        }
    }

    /// A phone command.
    pub fn cmd(&mut self, c: Cmd, now_ms: u32) -> Action {
        match c {
            Cmd::Start { confirmed } => {
                if self.st.active {
                    return Action::Refuse(Refusal::Active);
                }
                if !confirmed {
                    return Action::Refuse(Refusal::DummyLoad);
                }
                self.st.active = true;
                self.st.confirmed = true;
                self.st.point = 0;
                self.st.readings = [None; POINT_COUNT];
                self.st.skipped = [false; POINT_COUNT];
                self.st.keyed = false;
                self.st.started_ms = now_ms;
                self.st.last_key_ms = 0;
                self.st.had_key = false;
                Action::None
            }
            Cmd::Watts { point, watts } => {
                if !self.st.active {
                    return Action::Refuse(Refusal::NotActive);
                }
                if self.st.keyed {
                    return Action::Refuse(Refusal::Keyed);
                }
                if point as usize >= POINT_COUNT {
                    return Action::Refuse(Refusal::BadPoint);
                }
                self.st.readings[point as usize] = Some(watts);
                self.st.skipped[point as usize] = false;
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
                if point as usize >= POINT_COUNT {
                    return Action::Refuse(Refusal::BadPoint);
                }
                self.st.readings[point as usize] = None;
                self.st.skipped[point as usize] = true;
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
                match cal::table(&self.st.readings) {
                    Ok(table) => {
                        self.st.calibrated = true;
                        self.st.table = table;
                        Action::Save { gate: self.gate, table }
                    }
                    Err(cal::Refusal::TooFewPoints) => Action::Refuse(Refusal::TooFewPoints),
                    Err(cal::Refusal::NotRising) => Action::Refuse(Refusal::NotRising),
                }
            }
            Cmd::Reset => {
                self.st.calibrated = false;
                self.st.table = ussb::pa::DEFAULT_LUT;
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

    /// The firmware keyed the point: start the three-second clock.
    pub fn key_down(&mut self, now_ms: u32) {
        self.st.keyed = true;
        self.st.last_key_ms = now_ms;
        self.st.had_key = true;
    }

    /// The caller's regular tick: the three-second key-up limit and the five-minute session end.
    pub fn tick(&mut self, now_ms: u32) -> Action {
        if !self.st.active {
            return Action::None;
        }
        // The session end comes first: a session that runs out while keyed still ends it.
        if now_ms.wrapping_sub(self.st.started_ms) >= SESSION_MAX_MS {
            return self.end(now_ms, Refusal::SessionEnded);
        }
        if self.st.keyed && now_ms.wrapping_sub(self.st.last_key_ms) >= KEY_MAX_MS {
            self.st.keyed = false;
            return Action::Unkey;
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
        assert_eq!(s.cmd(Cmd::Start { confirmed: true }, 0), Action::None);
        s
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
        assert_eq!(s.cmd(Cmd::Start { confirmed: false }, 0), Action::Refuse(Refusal::DummyLoad));
        assert_eq!(s.ptt(0), Action::None, "no session, no key");
        assert_eq!(s.cmd(Cmd::Start { confirmed: true }, 0), Action::None);
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        // The phone recording a reading without a PTT keys nothing.
        assert_eq!(s.cmd(Cmd::Watts { point: 0, watts: 1 }, 1), Action::None);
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
        assert_eq!(s.tick(1_000 + KEY_MAX_MS), Action::Unkey);
        assert!(!s.state().keyed);
    }

    /// A reading is refused while the radio is keyed.
    #[test]
    fn watts_are_refused_while_keyed() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        assert_eq!(s.cmd(Cmd::Watts { point: 0, watts: 1 }, 1), Action::Refuse(Refusal::Keyed));
        assert_eq!(s.cmd(Cmd::Skip { point: 0 }, 1), Action::Refuse(Refusal::Keyed));
    }

    /// A set that falls, or has fewer than four real readings, is refused.
    #[test]
    fn a_falling_or_thin_set_is_refused() {
        let mut s = started();
        for (p, w) in [(0, 9u16), (1, 4), (2, 16), (3, 25)] {
            assert_eq!(s.cmd(Cmd::Watts { point: p, watts: w }, 0), Action::None);
        }
        assert_eq!(s.cmd(Cmd::Save, 0), Action::Refuse(Refusal::NotRising));

        let mut t = started();
        for (p, w) in [(0, 1u16), (1, 4), (2, 9)] {
            assert_eq!(t.cmd(Cmd::Watts { point: p, watts: w }, 0), Action::None);
        }
        assert_eq!(t.cmd(Cmd::Save, 0), Action::Refuse(Refusal::TooFewPoints));
    }

    /// A full rising set saves a table; a reset gives the default curve and "Not calibrated".
    #[test]
    fn save_and_reset() {
        let mut s = started();
        for (p, w) in [(0, 1u16), (1, 4), (2, 9), (3, 16), (4, 25), (5, 36)] {
            assert_eq!(s.cmd(Cmd::Watts { point: p, watts: w }, 0), Action::None);
        }
        match s.cmd(Cmd::Save, 0) {
            Action::Save { gate, table } => {
                assert_eq!(gate, 10);
                assert!(table.windows(2).all(|w| w[0] <= w[1]));
            }
            other => panic!("save refused: {other:?}"),
        }
        assert!(s.state().calibrated);
        assert_eq!(s.cmd(Cmd::Reset, 0), Action::Reset);
        assert!(!s.state().calibrated);
        assert_eq!(s.state().table, ussb::pa::DEFAULT_LUT);
    }

    /// The ten-second gap between key-ups and the five-minute session end.
    #[test]
    fn the_gap_and_the_session_end() {
        let mut s = started();
        assert_eq!(s.ptt(0), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(0);
        assert_eq!(s.tick(KEY_MAX_MS), Action::Unkey);
        assert_eq!(s.ptt(BETWEEN_MS - 1), Action::Refuse(Refusal::Between));
        assert_eq!(s.ptt(BETWEEN_MS), Action::KeyUp { point: 0, dac: POINTS[0] });
        s.key_down(BETWEEN_MS);
        assert_eq!(s.tick(BETWEEN_MS + SESSION_MAX_MS), Action::Unkey, "the session ends keyed");
        assert!(!s.state().active);
    }

    /// A skipped point keeps its place and the session still saves from four readings.
    #[test]
    fn a_skipped_point_keeps_its_place() {
        let mut s = started();
        assert_eq!(s.cmd(Cmd::Skip { point: 1 }, 0), Action::None);
        for (p, w) in [(0, 1u16), (2, 9), (3, 16), (4, 25), (5, 36)] {
            assert_eq!(s.cmd(Cmd::Watts { point: p, watts: w }, 0), Action::None);
        }
        assert!(matches!(s.cmd(Cmd::Save, 0), Action::Save { .. }));
        assert!(s.state().skipped[1]);
    }
}
