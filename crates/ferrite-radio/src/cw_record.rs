//! One bounded, disconnected CW recording session. All outputs are timestamped memory records.
extern crate alloc;
use alloc::vec::Vec;

/// A1A keys the simulated carrier. MCW holds it while the simulated audio tone is keyed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    A1a,
    Mcw,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    Carrier(bool),
    Tone(bool),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Entry {
    pub at: u32,
    pub action: Action,
}

/// Explicit inputs from the host scenario, independently changeable during a session.
pub struct Recorder {
    pub permit: bool,
    pub battery_ok: bool,
    pub owns_route: bool,
    mode: Mode,
    timeout_ms: u32,
    started: Option<u32>,
    carrier: bool,
    tone: bool,
    trace: Vec<Entry>,
}

impl Recorder {
    pub fn new(mode: Mode, timeout_ms: u32) -> Self {
        Self {
            mode,
            timeout_ms: timeout_ms.clamp(1, 120_000),
            permit: true,
            battery_ok: true,
            owns_route: true,
            started: None,
            carrier: false,
            tone: false,
            trace: Vec::new(),
        }
    }

    pub fn trace(&self) -> &[Entry] {
        &self.trace
    }
    pub fn active(&self) -> bool {
        self.started.is_some()
    }

    fn allowed(&self) -> bool {
        self.permit && self.battery_ok && self.owns_route
    }

    pub fn begin(&mut self, now: u32) -> bool {
        if self.active() || !self.allowed() {
            return false;
        }
        self.started = Some(now);
        if self.mode == Mode::Mcw {
            self.carrier(now, true);
        }
        true
    }

    pub fn poll(&mut self, now: u32) -> bool {
        if self.started.is_some_and(|start| now.wrapping_sub(start) < self.timeout_ms) && self.allowed() {
            return true;
        }
        self.cut(now);
        false
    }

    pub fn mark(&mut self, now: u32, down: bool) {
        if self.poll(now) {
            match self.mode {
                Mode::A1a => self.carrier(now, down),
                Mode::Mcw => self.tone(now, down),
            }
        }
    }

    pub fn cut(&mut self, now: u32) {
        self.tone(now, false);
        self.carrier(now, false);
        self.started = None;
    }

    fn carrier(&mut self, at: u32, on: bool) {
        if self.carrier != on {
            self.carrier = on;
            self.trace.push(Entry { at, action: Action::Carrier(on) });
        }
    }

    fn tone(&mut self, at: u32, on: bool) {
        if self.tone != on {
            self.tone = on;
            self.trace.push(Entry { at, action: Action::Tone(on) });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cw_recorder_expiry_and_interlocks_cut_audio_before_carrier() {
        for reason in 0..4 {
            let mut r = Recorder::new(Mode::Mcw, 90);
            assert!(r.begin(u32::MAX - 29));
            r.mark(u32::MAX - 29, true);
            match reason {
                0 => r.permit = false,
                1 => r.battery_ok = false,
                2 => r.owns_route = false,
                _ => {}
            }
            let cut = if reason == 3 { 60 } else { 10 };
            assert!(!r.poll(cut));
            r.mark(cut + 1, true);
            assert_eq!(
                r.trace(),
                &[
                    Entry { at: u32::MAX - 29, action: Action::Carrier(true) },
                    Entry { at: u32::MAX - 29, action: Action::Tone(true) },
                    Entry { at: cut, action: Action::Tone(false) },
                    Entry { at: cut, action: Action::Carrier(false) },
                ]
            );
        }
    }

    #[test]
    fn cw_recorder_denies_before_keying() {
        let mut r = Recorder::new(Mode::A1a, 200);
        r.permit = false;
        assert!(!r.begin(0));
        r.mark(10, true);
        assert!(r.trace().is_empty());
    }
}
