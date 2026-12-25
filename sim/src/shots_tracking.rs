//! Lodestone M2 screens from synthetic receiver data. No external inputs.

use ferrite_app::chan::{ChanWrite, Channel, FLAG_IMPORTED, FLAG_RX_ONLY, NO_ZONE};
use ferrite_app::screens::nav::Dest;
use ferrite_app::slot::DEFAULT_CFG;
use ferrite_app::{App, sample::Sample};
use ferrite_core::keys::Key;
use ferrite_core::msg::{LiveAll, ModeLive, SCOPE_BARS, SlotLive};
use ferrite_ui::{fb::FrameBuffer, theme};

fn tap(app: &mut App, store: &Sample, now: &mut u32, key: Key, ms: u32) {
    app.key_down(key, *now, store);
    *now += ms;
    app.key_up(key, *now, store);
    *now += 100;
}

pub fn run(scale: u32) {
    for (palette, tag) in [
        (theme::DARK, "dark"),
        (theme::DAYLIGHT, "day"),
        (theme::NIGHT_RED, "night"),
        (theme::CYBERPUNK, "cyber"),
        (theme::PHOSPHOR, "phosphor"),
        (theme::AMBER_CRT, "amber"),
        (theme::OLDTIMER, "oldtimer"),
        (theme::GREEN_LCD, "green-lcd"),
        (theme::CUSTOM, "custom"),
    ] {
        let f = 14_688_000;
        let store = Sample::new();
        let mut c = Channel { num: 380, zone: NO_ZONE, rx: f, name: *b"Sample repeater ", cfg: DEFAULT_CFG, flags: FLAG_IMPORTED | FLAG_RX_ONLY, tones: 0 };
        c.cfg.offset = -60_000;
        c.cfg.tx_tone = 885;
        store.apply(ChanWrite::Put { ch: c, from: None });
        let mut app = crate::fake::app();
        app.settings_mut().theme = palette;
        app.settings_mut().backlight = 0;
        app.set_vfo(1, f);
        let dev = crate::fake::device();
        let mut now = 3_000;
        let mut live = LiveAll::default();
        for (freq, rssi, heard_tone) in [(44_362_500, -103, 0x8013), (14_641_000, -94, 1000), (f, -79, 885)] {
            live.slots[1] = SlotLive { freq, rssi, heard_tone, carrier: true, squelch_open: true, ..Default::default() };
            app.tick(now, &live, &store);
            now += 600;
        }
        app.open(Dest::TrackB);
        let mut fb = FrameBuffer::new();
        let draw = |app: &mut App, fb: &mut FrameBuffer, live: &LiveAll, name: &str| {
            app.render(fb, live, &dev, &store);
            crate::note_screen(app);
            crate::save(fb, &format!("m2-{name}-{tag}"), scale);
        };
        draw(&mut app, &mut fb, &live, "hits");
        tap(&mut app, &store, &mut now, Key::Menu, 100);
        draw(&mut app, &mut fb, &live, "candidate");
        tap(&mut app, &store, &mut now, Key::Exit, 100);
        app.key_down(Key::Digit(1), now, &store);
        now += 800;
        app.tick(now, &live, &store);
        app.key_up(Key::Digit(1), now, &store);
        now += 2_000;
        tap(&mut app, &store, &mut now, Key::Hash, 100);
        draw(&mut app, &mut fb, &live, "scratch");
        tap(&mut app, &store, &mut now, Key::Digit(4), 100);
        live.mode = ModeLive::Probe { freq: f, rssi: -79, tone: 885 };
        app.tick(now, &live, &store);
        draw(&mut app, &mut fb, &live, "tone");
        tap(&mut app, &store, &mut now, Key::Exit, 100);
        tap(&mut app, &store, &mut now, Key::Digit(1), 100);
        let mut bars = [0; SCOPE_BARS];
        for (i, v) in bars[..60].iter_mut().enumerate() {
            let spread = i.abs_diff(23).min(i.abs_diff(36)) as u8;
            *v = 42 + 3 * (i % 4) as u8 + 38u8.saturating_sub(spread * 8);
        }
        for sweeps in 1..12 {
            live.mode = ModeLive::Scope { centre: f, bars, n: 60, sweeps, listen: 0, open: false };
            now += 50;
            app.tick(now, &live, &store);
            app.render(&mut fb, &live, &dev, &store);
            crate::note_screen(&app);
        }
        draw(&mut app, &mut fb, &live, "spectrum");
    }
    theme::set(theme::DARK);
}
