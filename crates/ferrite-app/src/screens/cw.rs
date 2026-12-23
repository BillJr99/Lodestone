//! Local Morse practice (MENU 0 4 5).
use super::shared::{Mix, R_ROW, R_TOP};
use super::text::{self, TextFor};
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::{App, Screen};
use ferrite_core::cw::{
    Decoder, Encoder, EncoderCursor, IambicKeyer, KeyerMode, Symbol, CW_WPM_DEFAULT, CW_WPM_MAX, CW_WPM_MIN,
};
use ferrite_core::cw_input::{Gate, Scan, Tag};
use ferrite_core::keys::Key;
#[cfg(not(target_os = "none"))]
pub use ferrite_radio::cw_record::{Mode, Recorder};
use ferrite_ui::assets::{UI_12, UI_15B};
use ferrite_ui::gfx::{Align, BG, DIM, TEXT};
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets as w;
use ufmt::uwrite;

const ROW_LEN: usize = 12;
const TEXT_LEN: usize = 2 * ROW_LEN;
#[cfg(not(target_os = "none"))]
const ARM_MS: u32 = 10_000;

struct Playback {
    message: Buf<24>,
    cursor: EncoderCursor,
    due: u32,
    #[cfg(not(target_os = "none"))]
    recording: bool,
}

pub struct State {
    decoder: Decoder,
    keyer: IambicKeyer,
    gate: Gate,
    accepted: u32,
    #[cfg(not(target_os = "none"))]
    synthetic_mask: u32,
    mode: KeyerMode,
    wpm: u16,
    swap: bool,
    text: [u8; TEXT_LEN],
    len: usize,
    pub(crate) draft: Buf<16>,
    playback: Option<Playback>,
    #[cfg(not(target_os = "none"))]
    recorder: Option<Recorder>,
    #[cfg(not(target_os = "none"))]
    arm_at: Option<u32>,
}

impl Default for State {
    fn default() -> Self {
        Self::new()
    }
}

fn contact(key: Key) -> u32 {
    match key {
        Key::Side(1) => 1,
        Key::Side(2) => 2,
        Key::Left => 1 << 4,
        Key::Right => 1 << 5,
        Key::Star => 1 << 13,
        _ => 0,
    }
}

impl State {
    pub fn new() -> Self {
        Self {
            decoder: Decoder::new(CW_WPM_DEFAULT),
            keyer: IambicKeyer::new(CW_WPM_DEFAULT, KeyerMode::Straight, false),
            gate: Gate::new(),
            accepted: 0,
            mode: KeyerMode::Straight,
            wpm: CW_WPM_DEFAULT,
            swap: false,
            text: [0; TEXT_LEN],
            len: 0,
            draft: Buf::new(),
            playback: None,
            #[cfg(not(target_os = "none"))]
            synthetic_mask: 0,
            #[cfg(not(target_os = "none"))]
            recorder: None,
            #[cfg(not(target_os = "none"))]
            arm_at: None,
        }
    }

    /// A direct simulator input represents an ordered sample. A separate unchanged scan
    /// before each input lets a caller observe idle before a newly arriving press.
    #[cfg(not(target_os = "none"))]
    pub(crate) fn synthetic(&mut self, key: Key, down: bool) -> Tag {
        let loss = self.gate.loss();
        let prior = self.gate.seq().wrapping_add(1);
        self.gate.observe(Scan { seq: prior, stable: self.synthetic_mask, loss });
        if down {
            self.synthetic_mask |= contact(key);
        } else {
            self.synthetic_mask &= !contact(key);
        }
        let tag = Tag { seq: prior.wrapping_add(1), loss };
        self.gate.observe(Scan { seq: tag.seq, stable: self.synthetic_mask, loss });
        tag
    }

    #[cfg(target_os = "none")]
    pub(crate) fn synthetic(&self, _: Key, _: bool) -> Tag {
        // Remote keys have no physical scan or authority to operate a paddle.
        Tag { seq: self.gate.seq(), loss: self.gate.loss().wrapping_add(1) }
    }

    fn owns(&self, key: Key) -> bool {
        match self.mode {
            KeyerMode::Straight => key == Key::Star,
            _ => matches!(key, Key::Side(1 | 2) | Key::Left | Key::Right),
        }
    }

    fn paddle(&mut self, key: Key, down: bool, now: u32, tag: Tag) {
        let bit = contact(key);
        if !self.gate.accepts(tag) || self.playback.is_some() || (self.accepted & bit != 0) == down {
            return;
        }
        if down {
            self.accepted |= bit;
        } else {
            self.accepted &= !bit;
        }
        if self.mode == KeyerMode::Straight {
            self.edge(now, down);
            return;
        }
        let dit = self.accepted & (1 | (1 << 4)) != 0;
        let dah = self.accepted & (2 | (1 << 5)) != 0;
        if let Some(mark) = self.keyer.set_paddles(dit, dah, now) {
            self.edge(now, mark);
        }
    }
    pub(crate) fn decoded(&self) -> &[u8] {
        &self.text[..self.len]
    }

    pub(crate) fn edge(&mut self, now: u32, down: bool) {
        for symbol in self.decoder.edge(now, down).into_iter().flatten() {
            self.append(symbol);
        }
    }

    fn clear(&mut self, now: u32) {
        self.cancel(now);
        self.len = 0;
    }

    pub(crate) fn duration_ms(&self) -> u32 {
        self.encoder().map_or(0, |steps| steps.map(|step| u32::from(step.ms)).sum())
    }

    fn encoder(&self) -> Option<Encoder<'_>> {
        Encoder::new(core::str::from_utf8(self.draft.as_bytes()).ok()?, self.wpm).ok()
    }

    fn cut(&mut self, _now: u32) {
        self.decoder.reset();
        self.keyer.reset();
        self.accepted = 0;
        self.playback = None;
        #[cfg(not(target_os = "none"))]
        {
            self.arm_at = None;
            if let Some(rec) = &mut self.recorder {
                rec.cut(_now);
            }
        }
    }

    pub(crate) fn cancel(&mut self, now: u32) {
        self.cut(now);
        self.gate.fence(self.gate.seq());
    }

    fn configure(&mut self, mode: KeyerMode, wpm: u16, swap: bool, now: u32) {
        self.cancel(now);
        self.mode = mode;
        self.wpm = wpm;
        self.swap = swap;
        self.keyer = IambicKeyer::new(wpm, mode, swap);
        self.decoder = Decoder::new(wpm);
    }

    fn armed(&self) -> bool {
        #[cfg(not(target_os = "none"))]
        {
            self.arm_at.is_some()
        }
        #[cfg(target_os = "none")]
        {
            false
        }
    }

    fn play(&mut self, now: u32, message: Buf<24>, _armed: bool) -> bool {
        self.cancel(now);
        #[cfg(not(target_os = "none"))]
        if _armed && !self.recorder.as_mut().is_some_and(|rec| rec.begin(now)) {
            return false;
        }
        self.len = 0;
        self.playback = Some(Playback {
            message,
            cursor: EncoderCursor::new(self.wpm),
            due: now,
            #[cfg(not(target_os = "none"))]
            recording: _armed,
        });
        self.tick(now);
        true
    }

    pub(crate) fn tick(&mut self, now: u32) {
        #[cfg(not(target_os = "none"))]
        {
            if self.arm_at.is_some_and(|at| now.wrapping_sub(at) >= ARM_MS) {
                self.cancel(now);
            }
            if self.playback.as_ref().is_some_and(|p| p.recording)
                && !self.recorder.as_mut().is_some_and(|r| r.poll(now))
            {
                self.cancel(now);
                return;
            }
        }
        if let Some(p) = &mut self.playback {
            let delta = now.wrapping_sub(p.due) as i32;
            if delta >= 0 {
                if delta > 0 {
                    p.cursor.reset_remainder();
                }
                let step = p.cursor.next(p.message.as_bytes());
                if let Some(step) = step {
                    p.due = now.wrapping_add(u32::from(step.ms));
                }
                let down = step.is_some_and(|s| s.down);
                #[cfg(not(target_os = "none"))]
                if p.recording {
                    if let Some(r) = &mut self.recorder {
                        r.mark(now, down);
                        if step.is_none() {
                            r.cut(now);
                        }
                    }
                }
                self.edge(now, down);
                if step.is_none() {
                    self.playback = None;
                }
            }
        } else if let Some(edge) = self.keyer.tick(now) {
            self.edge(now, edge);
        }

        if let Some(symbol) = self.decoder.tick(now) {
            self.append(symbol);
        }
    }

    fn append(&mut self, symbol: Symbol) {
        if self.len == TEXT_LEN {
            self.text.copy_within(1.., 0);
            self.len -= 1;
        }
        self.text[self.len] = match symbol {
            Symbol::Character(byte) => byte,
            Symbol::Unrecognized => b'?',
        };
        self.len += 1;
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Practice {
    pub(crate) preview: bool,
}

pub(crate) fn open(app: &mut App) -> Screen {
    app.cw.configure(KeyerMode::Straight, CW_WPM_DEFAULT, false, app.now);
    app.cw.len = 0;
    app.cw.draft.clear();
    Screen::CwPractice(Practice { preview: false })
}

pub(crate) fn keep_draft(app: &mut App) {
    let text = core::str::from_utf8(app.text.as_bytes()).unwrap_or("");
    let Ok(mut steps) = Encoder::new(text, app.cw.wpm) else {
        return app.show_toast(crate::text::load(txt!("Bad Morse text")).as_bytes(),  b"",  false);
    };
    if steps.next().is_none() {
        return app.show_toast(crate::text::load(txt!("No Morse text")).as_bytes(),  b"",  false);
    }
    app.cw.draft = app.text;
    app.back();
    app.screen = Screen::CwPractice(Practice { preview: true });
    app.redraw_all();
}

impl View for Practice {
    fn name(self) -> crate::text::Txt {
        if self.preview {
            txt!("Morse preview")
        } else {
            txt!("CW practice")
        }
    }

    fn key(self, app: &mut App, event: KeyEvent, store: &impl ChannelStore) {
        match (event.key, event.press) {
            (Key::Hash, Press::Short) => {
                app.cw.cancel(app.now);
                text::open(app, TextFor::CwDraft, store);
            }
            (Key::Menu, Press::Short) if !self.preview => app.cw.clear(app.now),
            (Key::Digit(0), Press::Short) if !self.preview => {
                let mode = match app.cw.mode {
                    KeyerMode::Straight => KeyerMode::IambicA,
                    KeyerMode::IambicA => KeyerMode::IambicB,
                    KeyerMode::IambicB => KeyerMode::Straight,
                };
                let cw = &mut *app.cw;
                cw.configure(mode, cw.wpm, cw.swap, app.now);
            }
            (Key::Slot, Press::Short) if !self.preview => {
                let cw = &mut *app.cw;
                cw.configure(cw.mode, cw.wpm, !cw.swap, app.now);
            }
            (Key::Up | Key::Down, Press::Short | Press::Repeat) => {
                self.knob(app, if event.key == Key::Up { 1 } else { -1 }, store)
            }
            (Key::Digit(n @ 1..=3), Press::Short) if !self.preview => trigger(app, n),
            (Key::Menu, Press::Short) if self.preview => trigger(app, 4),
            #[cfg(not(target_os = "none"))]
            (Key::VfoMem, Press::Short) if app.cw.recorder.is_some() => {
                let was_armed = app.cw.armed();
                app.cw.cancel(app.now);
                if !was_armed {
                    app.cw.arm_at = Some(app.now);
                }
            }
            (Key::Exit, Press::Short) if self.preview => {
                app.cw.cancel(app.now);
                app.screen = Screen::CwPractice(Practice { preview: false });
                app.redraw_all();
            }
            (Key::Exit, Press::Short) => app.back(),
            _ => {}
        }
    }

    fn own_side1(self) -> bool {
        true
    }
    fn own_arrows(self) -> bool {
        true
    }

    fn knob(self, app: &mut App, d: i32, _: &impl ChannelStore) {
        let wpm = (i32::from(app.cw.wpm) + d).clamp(i32::from(CW_WPM_MIN), i32::from(CW_WPM_MAX)) as u16;
        let cw = &mut *app.cw;
        cw.configure(cw.mode, wpm, cw.swap, app.now);
    }

    fn own_hold_menu(self) -> bool {
        true
    }

    fn ptt(self, _: &mut App, _: bool) {}

    fn render(self, app: &mut App, lcd: &mut impl Panel, _: &Cx<impl ChannelStore>) {
        if self.preview {
            return render_preview(app, lcd);
        }
        let caption = match app.cw.mode {
            KeyerMode::Straight => "Straight",
            KeyerMode::IambicA => "Iambic A",
            KeyerMode::IambicB => "Iambic B",
        };
        let meta = (app.cw.wpm, caption, app.cw.swap, app.cw.armed());
        if app.dirty(R_TOP, Mix::new().h(&meta).get()) {
            let mut line = Buf::<40>::new();
            let _ = uwrite!(line, "{} WPM / {}{}", app.cw.wpm, caption, if app.cw.swap { " (swap)" } else { "" });
            w::field(lcd, 10, 220, 44, 64, 60, line.as_bytes(), const { &w::st(&UI_12, DIM, BG, Align::Left) });
            w::field(
                lcd,
                10,
                220,
                140,
                160,
                154,
                b"1 CQ     2 Call     3 73",
                const { &w::st(&UI_12, TEXT, BG, Align::Left) },
            );
            w::field(
                lcd,
                10,
                220,
                162,
                181,
                176,
                b"0 Keyer    A/B/C Swap",
                const { &w::st(&UI_12, DIM, BG, Align::Left) },
            );
            #[cfg(not(target_os = "none"))]
            if app.cw.recorder.is_some() {
                w::field(
                    lcd,
                    10,
                    220,
                    184,
                    204,
                    198,
                    if app.cw.armed() { b"Send armed (once)" } else { b"V/M: arm Send" },
                    const { &w::st(&UI_12, TEXT, BG, Align::Left) },
                );
            }
        }
        if app.dirty(R_ROW, Mix::new().h(&app.cw.decoded()).get()) {
            let (upper, lower) = app.cw.decoded().split_at(app.cw.len.min(ROW_LEN));
            w::field(lcd, 10, 220, 80, 106, 100, upper, const { &w::st(&UI_15B, TEXT, BG, Align::Left) });
            w::field(lcd, 10, 220, 106, 132, 126, lower, const { &w::st(&UI_15B, TEXT, BG, Align::Left) });
        }
    }

    fn hints(self, app: &App) -> HintList {
        if self.preview {
            crate::hints!("#" "Edit", "OK" "Play", "BACK" "Practice").list()
        } else if app.cw.mode == KeyerMode::Straight {
            crate::hints!("*" "Key", "OK" "Clear", "#" "Text").list()
        } else {
            crate::hints!("SIDE" "Paddles", "OK" "Clear", "#" "Text").list()
        }
    }
}

fn render_preview(app: &mut App, lcd: &mut impl Panel) {
    let draft = app.cw.draft;
    if !app.dirty(R_TOP, Mix::new().h(&(draft, app.cw.wpm, app.cw.armed())).get()) {
        return;
    }
    let mut summary = Buf::<40>::new();
    let _ = uwrite!(summary, "{} WPM / {} ms", app.cw.wpm, app.cw.duration_ms());
    w::field(lcd, 10, 220, 44, 64, 60, summary.as_bytes(), const { &w::st(&UI_12, DIM, BG, Align::Left) });
    w::field(lcd, 10, 220, 80, 106, 100, draft.as_bytes(), const { &w::st(&UI_15B, TEXT, BG, Align::Left) });

    #[cfg(not(target_os = "none"))]
    if app.cw.recorder.is_some() {
        w::field(
            lcd,
            10,
            220,
            206,
            227,
            222,
            if app.cw.armed() { b"Send armed (once)" } else { b"V/M: arm Send" },
            const { &w::st(&UI_12, TEXT, BG, Align::Left) },
        );
    }

    // Display the same normalized word boundaries as the encoder.
    let mut source = Buf::<16>::new();
    for word in draft.as_bytes().split(|&byte| byte == b' ').filter(|word| !word.is_empty()) {
        if !source.is_empty() {
            source.push(crate::text::load(txt!(" ")).as_bytes());
        }
        source.push(word);
    }
    // Four source characters per line fit even when each translates to five marks.
    for row in 0..4 {
        let mut marks = Buf::<24>::new();
        for byte in source.as_bytes().iter().skip(row * 4).take(4) {
            if *byte == b' ' {
                marks.push(crate::text::load(txt!("/ ")).as_bytes());
            } else if let Ok(text) = core::str::from_utf8(core::slice::from_ref(byte)) {
                if let Ok(steps) = Encoder::new(text, app.cw.wpm) {
                    for mark in steps.filter(|step| step.down) {
                        marks.push(if mark.ms < 2 * ferrite_core::cw::dit_ms(app.cw.wpm) { b"." } else { b"-" });
                    }
                }
                marks.push(crate::text::load(txt!(" ")).as_bytes());
            }
        }
        let top = 122 + 19 * row as i32;
        w::field(
            lcd,
            10,
            220,
            top,
            top + 18,
            top + 14,
            marks.as_bytes(),
            const { &w::st(&UI_12, TEXT, BG, Align::Left) },
        );
    }
}

fn message(slot: u8, call: &[u8], draft: Buf<16>, wpm: u16) -> Result<Buf<24>, &'static [u8]> {
    let call =
        core::str::from_utf8(call).ok().filter(|s| !s.is_empty() && !s.contains(' ') && Encoder::new(s, wpm).is_ok());
    let mut out = Buf::new();
    match (slot, call) {
        (1, Some(s)) => {
            out.push(crate::text::load(txt!("CQ CQ DE ")).as_bytes());
            out.push(s.as_bytes());
            out.push(crate::text::load(txt!(" K")).as_bytes());
        }
        (1, None) => out.push(crate::text::load(txt!("CQ CQ")).as_bytes()),
        (2, Some(s)) => out.push(s.as_bytes()),
        (2, None) => return Err(b"Bad callsign"),
        (3, Some(s)) => {
            out.push(crate::text::load(txt!("73 DE ")).as_bytes());
            out.push(s.as_bytes());
        }
        (3, None) => out.push(crate::text::load(txt!("73")).as_bytes()),
        _ => out.push(draft.as_bytes()),
    }
    let txt = core::str::from_utf8(out.as_bytes()).map_err(|_| b"Bad Morse text".as_slice())?;
    let mut enc = Encoder::new(txt, wpm).map_err(|_| b"Bad Morse text".as_slice())?;
    if enc.next().is_none() {
        return Err(b"No Morse text");
    }
    Ok(out)
}

fn trigger(app: &mut App, slot: u8) {
    #[cfg(not(target_os = "none"))]
    let armed = app.cw.arm_at.is_some_and(|at| app.now.wrapping_sub(at) < ARM_MS);
    #[cfg(target_os = "none")]
    let armed = false;
    app.cw.cancel(app.now);
    let call = app.set.callsign.as_bytes();
    let result = if slot == 2 && call.is_empty() {
        Err(b"No callsign".as_slice())
    } else {
        message(slot, call, app.cw.draft, app.cw.wpm)
    };
    match result {
        Ok(m) if app.cw.play(app.now, m, armed) => (),
        Ok(_) => app.show_toast(crate::text::load(txt!("Send refused")).as_bytes(),  b"",  false),
        Err(reason) => app.show_toast(reason, b"", false),
    }
}

impl App {
    /// Latest completed scanner publication, including scans that produced no input.
    pub fn cw_observe(&mut self, snapshot: Scan, now: u32) {
        if self.cw.gate.observe(snapshot) {
            self.cw.cut(now);
        }
    }
    pub fn cw_loss_pending(&mut self, loss: u32, now: u32) {
        if self.cw.gate.pending(loss) {
            self.cw.cut(now);
        }
    }

    pub fn cw_wake_ms(&self, now: u32) -> u32 {
        if !self.screen.local_cw() {
            return u32::MAX;
        }
        let keyer = self.cw.keyer.wake_ms(now);
        let playback = self.cw.playback.as_ref().map_or(u32::MAX, |p| (p.due.wrapping_sub(now) as i32).max(1) as u32);
        keyer.min(playback)
    }

    pub(crate) fn cw_cancel_at(&mut self, seq: u32) {
        if self.screen.local_cw() {
            self.cw.cut(self.now);
            self.cw.gate.fence(seq);
        }
    }

    pub(crate) fn cw_input_edge(&mut self, key: Key, down: bool, tag: Tag) -> bool {
        if !matches!(self.screen, Screen::CwPractice(Practice { preview: false }))
            || !self.cw.owns(key)
            || self.locked()
        {
            return false;
        }
        if self.swallowing() {
            self.cw_cancel_at(tag.seq);
        } else {
            self.cw.paddle(key, down, self.now, tag);
        }
        true
    }

    /// Grants only an in-memory recorder. The ordinary simulator also opens in Practice.
    #[cfg(not(target_os = "none"))]
    pub fn inject_cw_recorder(&mut self, recorder: Recorder) {
        self.cw.cancel(self.now);
        self.cw.recorder = Some(recorder);
        self.redraw_all();
    }

    #[cfg(not(target_os = "none"))]
    pub fn cw_recorder(&mut self) -> Option<&mut Recorder> {
        self.cw.recorder.as_mut()
    }
}
