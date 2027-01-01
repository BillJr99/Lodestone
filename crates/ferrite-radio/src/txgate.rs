//! The shared transmit gate: the hardware checks every key-up path runs before it touches the
//! radio, so no caller (a PTT, the FT8 caller, the SSB caller) can miss one.
//!
//! The Radio task fills a [`Gate`] from its own state and calls [`check`] before it consumes the
//! plan, keys the sequencer or raises the bias. The host tests pin every refusal.

use ferrite_core::txplan::Refusal;

/// The gate's inputs, read by the Radio task. Each field is one check; `check` returns the first
/// refusal in the order the radio's own UI names them.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Gate {
    /// This path needs a queued [`TxPlan`](ferrite_core::msg::TxPlan).
    pub plan_required: bool,
    /// A plan was queued.
    pub plan: bool,
    /// Another transmission already owns the path.
    pub in_progress: bool,
    /// The nearby or PIN lockout is on.
    pub locked: bool,
    /// A person's PTT started this key-up (the PTT-at-power-on check applies).
    pub person: bool,
    /// A PTT input has read released since power-on.
    pub ptt_released: bool,
    /// The battery is above the cut-off.
    pub battery_ok: bool,
    /// The keyed slot is receive-only.
    pub rx_only: bool,
    /// The calibration sector passed.
    pub cal_ok: bool,
    /// The frequency is inside the calibration's TX window.
    pub cal_window: bool,
}

/// The first shared refusal, or `None` when the key-up may proceed to its own sequencer check.
pub fn check(g: &Gate) -> Option<Refusal> {
    if g.plan_required && !g.plan {
        return Some(Refusal::Locked);
    }
    if g.in_progress {
        return Some(Refusal::InProgress);
    }
    if g.locked {
        return Some(Refusal::Locked);
    }
    if g.person && !g.ptt_released {
        return Some(Refusal::PttAtBoot);
    }
    if !g.battery_ok {
        return Some(Refusal::Battery);
    }
    if g.rx_only {
        return Some(Refusal::RxOnlyChannel);
    }
    if !g.cal_ok || !g.cal_window {
        return Some(Refusal::NotCalibrated);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A gate that passes every check.
    fn ok() -> Gate {
        Gate {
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
        }
    }

    #[test]
    fn a_clean_gate_passes() {
        assert_eq!(check(&ok()), None);
    }

    #[test]
    fn each_missing_check_is_refused() {
        let mut g = ok();
        g.plan = false;
        assert_eq!(check(&g), Some(Refusal::Locked), "no plan");

        let mut g = ok();
        g.in_progress = true;
        assert_eq!(check(&g), Some(Refusal::InProgress), "another transmission");

        let mut g = ok();
        g.locked = true;
        assert_eq!(check(&g), Some(Refusal::Locked), "locked");

        let mut g = ok();
        g.ptt_released = false;
        assert_eq!(check(&g), Some(Refusal::PttAtBoot), "PTT held at power-on");

        let mut g = ok();
        g.battery_ok = false;
        assert_eq!(check(&g), Some(Refusal::Battery), "battery low");

        let mut g = ok();
        g.rx_only = true;
        assert_eq!(check(&g), Some(Refusal::RxOnlyChannel), "receive-only slot");

        let mut g = ok();
        g.cal_ok = false;
        assert_eq!(check(&g), Some(Refusal::NotCalibrated), "no calibration");

        let mut g = ok();
        g.cal_window = false;
        assert_eq!(check(&g), Some(Refusal::NotCalibrated), "outside the calibration window");
    }

    /// A non-person key-up (the FT8 caller) has no PTT-at-power-on check.
    #[test]
    fn a_non_person_key_up_skips_the_ptt_check() {
        let mut g = ok();
        g.person = false;
        g.ptt_released = false;
        assert_eq!(check(&g), None);
    }

    /// The FT8 caller carries its own request, so the plan check does not apply.
    #[test]
    fn a_planless_path_skips_the_plan_check() {
        let mut g = ok();
        g.plan_required = false;
        g.plan = false;
        assert_eq!(check(&g), None);
    }

    /// The first refusal wins, in the UI's order.
    #[test]
    fn the_first_refusal_wins() {
        let g = Gate { plan: false, in_progress: true, locked: true, ..ok() };
        assert_eq!(check(&g), Some(Refusal::Locked), "the plan check is first");
    }
}
