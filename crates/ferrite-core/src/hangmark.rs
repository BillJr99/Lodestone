//! SAFE-8.4 (decision 547): where the radio was when the watchdog ran out. The firmware keeps four bytes in RAM the
//! start-up code doesn't clear, written as it goes: the thread task being run and its step, the interrupt executor
//! running (if any), and the Radio task's step. A hang's restart reads them back, and the readback's `restart` line
//! and the cable log name them: `at=ui.draw irq=radio radio=decoders`.
//!
//! The bytes, low to high: [`THREAD`], [`STEP`], [`IRQ`], [`RADIO`]. Each is written alone (a byte store), so a task
//! never overwrites another's byte.

use crate::strtab;

/// Byte 0: the thread-mode task last marked as running (0: between polls).
pub const THREAD: usize = 0;
/// Byte 1: that task's step.
pub const STEP: usize = 1;
/// Byte 2: the interrupt executor running (0: none).
pub const IRQ: usize = 2;
/// Byte 3: the Radio task's step (0: waiting).
pub const RADIO: usize = 3;

/// The thread-mode tasks (byte 0).
pub mod task {
    pub const NONE: u8 = 0;
    pub const UI: u8 = 1;
    pub const STORAGE: u8 = 2;
    pub const LINK: u8 = 3;
    pub const GPS: u8 = 4;
}

/// The UI task's steps (byte 1 with [`task::UI`]): its pass's sections in order, then the input, `App::tick` and
/// satellite prediction. The other thread tasks use [`WAIT`] and [`WORK`].
pub mod ui {
    pub const WAIT: u8 = 0;
    /// The cable and Bluetooth ports in, the battery.
    pub const PORTS: u8 = 1;
    /// The link's requests.
    pub const LINK: u8 = 2;
    /// APRS and the decoders' events.
    pub const APRS: u8 = 3;
    /// The Radio task's commands and the store.
    pub const STORE: u8 = 4;
    pub const GPS: u8 = 5;
    /// The clock and drawing.
    pub const DRAW: u8 = 6;
    /// The lights and the next pass's time.
    pub const LIGHTS: u8 = 7;
    /// A key, the knob or an alert.
    pub const INPUT: u8 = 8;
    /// `App::tick`.
    pub const TICK: u8 = 9;
    /// Satellite pass prediction (SAT-6).
    pub const SAT: u8 = 10;
    /// SAFE-8.5: a clock switch waiting for its timer tick (`hal::clock::set_tree`).
    pub const CLOCK: u8 = 11;
    /// SAFE-8.5: a clock switch at a step: this plus the step's number (`clocktree::Step as u8`).
    pub const CLOCK_STEP: u8 = 12;
    /// The nine clock steps above keep their original numbers in restart records.
    pub const CLOCK_FLUSH: u8 = CLOCK_STEP + 9;
    pub const DRAW_PANEL: u8 = CLOCK_FLUSH + 1;
    pub const DRAW_CLOCK: u8 = DRAW_PANEL + 1;
    pub const DRAW_RENDER: u8 = DRAW_CLOCK + 1;
}

/// A thread task waiting, or at work (byte 1 for storage, link and GPS).
pub const WAIT: u8 = 0;
pub const WORK: u8 = 1;

/// The interrupt executors (byte 2).
pub mod irq {
    pub const NONE: u8 = 0;
    pub const RADIO: u8 = 1;
    pub const DSP: u8 = 2;
    pub const INPUT: u8 = 3;
}

/// The Radio task's steps (byte 3).
pub mod radio {
    pub const WAIT: u8 = 0;
    pub const CMD: u8 = 1;
    pub const TICK: u8 = 2;
    pub const HF: u8 = 3;
    pub const SAT: u8 = 4;
    pub const XB: u8 = 5;
    pub const TX: u8 = 6;
    pub const SCOPE: u8 = 7;
    pub const COUNTER: u8 = 8;
    pub const TSEARCH: u8 = 9;
    /// Each chip's squelch and tone read (the tick's part 1).
    pub const SQUELCH: u8 = 10;
    /// SAME, the pager and DTMF heard.
    pub const DECODERS: u8 = 11;
    pub const SCAN: u8 = 12;
    pub const WATCH: u8 = 13;
    /// The chip to listen on, tuned.
    pub const PATH: u8 = 14;
    pub const AUDIO: u8 = 15;
    /// The snapshot, and Battery Save's changes applied.
    pub const APPLY: u8 = 16;
    /// Battery Save asleep.
    pub const SLEEP: u8 = 17;
}

const TASKS: &str = "-\0ui\0storage\0link\0gps\0";
/// The UI task's steps: the `clock.*` names are `clocktree::Step` in its declared order (SAFE-8.5).
const UI_STEPS: &str = "\
     wait\0\
     ports\0\
     link\0\
     aprs\0\
     store\0\
     gps\0\
     draw\0\
     lights\0\
     input\0\
     tick\0\
     sat\0\
     clock.tick\0\
     clock.autostep\0\
     clock.crystal\0\
     clock.apb\0\
     clock.plloff\0\
     clock.dividers\0\
     clock.pllconfig\0\
     clock.lock\0\
     clock.pll\0\
     clock.autostepoff\0\
     clock.flush\0\
     draw.panel\0\
     draw.clock\0\
     draw.render\0";
const WORK_STEPS: &str = "wait\0work\0";
const IRQS: &str = "-\0radio\0dsp\0input\0";
const RADIO_STEPS: &str = "\
     wait\0\
     cmd\0\
     tick\0\
     hf\0\
     sat\0\
     xb\0\
     tx\0\
     scope\0\
     counter\0\
     tsearch\0\
     squelch\0\
     decoders\0\
     scan\0\
     watch\0\
     path\0\
     audio\0\
     apply\0\
     sleep\0";

fn name(list: &'static str, i: u8) -> &'static str {
    strtab::nth(list, i as usize).unwrap_or("?")
}

/// A UI step's name (SAFE-8.5: the readback's `clock_stuck`).
pub fn ui_step(i: u8) -> &'static str {
    name(UI_STEPS, i)
}

/// The four bytes by name: the thread task, its step, the interrupt executor and the Radio task's step ("?" for a
/// value no build writes).
pub fn names(marks: u32) -> [&'static str; 4] {
    let b = marks.to_le_bytes();
    let steps = match b[THREAD] {
        task::NONE => "-",
        task::UI => UI_STEPS,
        _ => WORK_STEPS,
    };
    let step = if b[THREAD] == task::NONE { "-" } else { name(steps, b[STEP]) };
    [name(TASKS, b[THREAD]), step, name(IRQS, b[IRQ]), name(RADIO_STEPS, b[RADIO])]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn marks(t: u8, s: u8, i: u8, r: u8) -> u32 {
        u32::from_le_bytes([t, s, i, r])
    }

    /// A NUL table's items, in order.
    fn table(list: &'static str) -> std::vec::Vec<&'static str> {
        strtab::items(list).collect()
    }

    #[test]
    fn flush_and_draw_follow_the_existing_clock_steps() {
        assert_eq!(ui_step(20), "clock.autostepoff");
        assert_eq!([ui::CLOCK_FLUSH, ui::DRAW_PANEL, ui::DRAW_CLOCK, ui::DRAW_RENDER], [21, 22, 23, 24]);
        for (step, expected) in [(21, "clock.flush"), (22, "draw.panel"), (23, "draw.clock"), (24, "draw.render")] {
            assert_eq!(names(marks(task::UI, step, 0, 0))[1], expected);
        }
    }

    // The host cannot run the MCU register accesses. Check the order at the firmware call sites.
    #[test]
    fn both_clock_flushes_and_draw_phases_are_marked() {
        let clock = include_str!("../../../firmware/src/hal/clock.rs");
        for call in ["if !super::uart::flush_all()", "if !super::uart::flush_all_rx()"] {
            let (before, _) = clock.split_once(call).unwrap();
            assert!(before.trim_end().ends_with("ui::CLOCK_FLUSH);"), "{call}");
        }
        let ui = include_str!("../../../firmware/src/tasks/ui.rs");
        let mut rest = ui;
        for part in ["DRAW_PANEL", "let want_sleep", "DRAW_CLOCK", "clock::set_tree(", "DRAW_RENDER", "app.render_with_route("] {
            rest = rest.split_once(part).unwrap_or_else(|| panic!("missing or misplaced {part}")).1;
        }
    }

    /// SAFE-8.4: each byte names its part; unknown values read "?".
    #[test]
    fn hang_marks_name_where_it_was() {
        assert_eq!(names(marks(task::UI, ui::DRAW, irq::RADIO, radio::DECODERS)), ["ui", "draw", "radio", "decoders"]);
        assert_eq!(names(marks(task::STORAGE, WORK, irq::NONE, radio::WAIT)), ["storage", "work", "-", "wait"]);
        assert_eq!(names(marks(task::NONE, 3, irq::DSP, radio::SLEEP)), ["-", "-", "dsp", "sleep"]);
        assert_eq!(names(marks(9, 9, 9, 99)), ["?", "?", "?", "?"]);
        assert_eq!(names(0), ["-", "-", "-", "wait"]);
        assert_eq!(strtab::items(RADIO_STEPS).count(), radio::SLEEP as usize + 1);
        assert_eq!(strtab::items(UI_STEPS).count(), ui::DRAW_RENDER as usize + 1);
        assert_eq!(names(marks(task::UI, ui::CLOCK_STEP + 1, 0, 0))[1], "clock.crystal");
    }

    /// Every hang-mark name is unchanged when its table becomes a NUL-separated string table read through
    /// `ferrite_core::strtab` (Ferrite v0.9.13 f038b165, 7e72037d): each index names its part, and a value past
    /// the table still reads "?".
    #[test]
    fn every_hang_mark_name_is_unchanged() {
        const TASKS_WANT: [&str; 5] = ["-", "ui", "storage", "link", "gps"];
        const WORK_STEPS_WANT: [&str; 2] = ["wait", "work"];
        const IRQS_WANT: [&str; 4] = ["-", "radio", "dsp", "input"];
        const RADIO_STEPS_WANT: [&str; 18] = [
            "wait", "cmd", "tick", "hf", "sat", "xb", "tx", "scope", "counter", "tsearch", "squelch", "decoders",
            "scan", "watch", "path", "audio", "apply", "sleep",
        ];
        const UI_STEPS_WANT: [&str; 25] = [
            "wait", "ports", "link", "aprs", "store", "gps", "draw", "lights", "input", "tick", "sat", "clock.tick",
            "clock.autostep", "clock.crystal", "clock.apb", "clock.plloff", "clock.dividers", "clock.pllconfig",
            "clock.lock", "clock.pll", "clock.autostepoff", "clock.flush", "draw.panel", "draw.clock", "draw.render",
        ];
        assert_eq!(table(TASKS).as_slice(), &TASKS_WANT[..]);
        assert_eq!(table(WORK_STEPS).as_slice(), &WORK_STEPS_WANT[..]);
        assert_eq!(table(IRQS).as_slice(), &IRQS_WANT[..]);
        assert_eq!(table(RADIO_STEPS).as_slice(), &RADIO_STEPS_WANT[..]);
        assert_eq!(table(UI_STEPS).as_slice(), &UI_STEPS_WANT[..]);
        for (i, want) in TASKS_WANT.iter().enumerate() {
            assert_eq!(names(marks(i as u8, 0, 0, 0))[0], *want, "task {i}");
        }
        for (i, want) in IRQS_WANT.iter().enumerate() {
            assert_eq!(names(marks(0, 0, i as u8, 0))[2], *want, "irq {i}");
        }
        for (i, want) in RADIO_STEPS_WANT.iter().enumerate() {
            assert_eq!(names(marks(0, 0, 0, i as u8))[3], *want, "radio step {i}");
        }
        for (i, want) in UI_STEPS_WANT.iter().enumerate() {
            assert_eq!(ui_step(i as u8), *want, "ui step {i}");
            assert_eq!(names(marks(task::UI, i as u8, 0, 0))[1], *want, "ui step {i}");
        }
        for (i, want) in WORK_STEPS_WANT.iter().enumerate() {
            assert_eq!(names(marks(task::LINK, i as u8, 0, 0))[1], *want, "work step {i}");
        }
    }
}
