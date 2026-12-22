//! Lodestone: the SSTV screens (MENU 0 3 7) for the README, in every theme: the screen as it opens (the test card),
//! a picture coming in part way, a picture received, the Send page, and a picture going out. The pictures are a
//! synthetic test pattern drawn here (no photographs); the simulator has no SSTV decoder or transmitter, so the
//! decoder's events and the key-up are given to the App as the firmware's SSTV task gives them.
use ferrite_core::keys::Key;
use ferrite_core::sstv::{Event, WIDTH};
use ferrite_sim::simcore::{jump_names, SimCore};
use ferrite_ui::panel::{H, W};
use std::path::Path;

/// Robot 36's VIS code (the mode received in the shots).
const ROBOT36: u8 = 8;

/// Row `y` of the synthetic picture: colour bars over a hue ramp, a grey ramp at the foot, and a ring in the middle.
fn row(y: u16) -> [u16; WIDTH] {
    let mut r = [0u16; WIDTH];
    for (x, p) in r.iter_mut().enumerate() {
        let (xi, yi) = (x as i32, y as i32);
        let (cx, cy) = (xi - 160, yi - 120);
        let d2 = cx * cx + cy * cy;
        let (rr, gg, bb) = if (44 * 44..=56 * 56).contains(&d2) {
            (255, 255, 255)
        } else if y < 60 {
            [(255, 255, 255), (255, 255, 0), (0, 255, 255), (0, 255, 0), (255, 0, 255), (255, 0, 0), (0, 0, 255), (0, 0, 0)][x * 8 / WIDTH]
        } else if y < 200 {
            let h = x as u32 * 6 * 255 / WIDTH as u32;
            let f = (h % 255) as u8;
            let shade = |v: u8| (v as u32 * (60 + (200 - yi as u32) / 2) / 130).min(255) as u8;
            let (a, b, c) = match h / 255 {
                0 => (255, f, 0),
                1 => (255 - f, 255, 0),
                2 => (0, 255, f),
                3 => (0, 255 - f, 255),
                4 => (f, 0, 255),
                _ => (255, 0, 255 - f),
            };
            (shade(a), shade(b), shade(c))
        } else {
            let v = (x * 255 / (WIDTH - 1)) as u8;
            (v, v, v)
        };
        *p = ferrite_core::usstv::color::rgb565(rr, gg, bb);
    }
    r
}

struct Shot {
    sim: SimCore,
    t: u32,
}

impl Shot {
    fn wait(&mut self, ms: u32) {
        let end = self.t + ms;
        while self.t < end {
            self.sim.step(self.t);
            self.t += 20;
        }
    }

    fn press(&mut self, k: Key) {
        self.sim.key(k, true);
        self.wait(80);
        self.sim.key(k, false);
        self.wait(300);
    }

    fn save(&self, name: &str) {
        let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../target/sim");
        ferrite_sim::save_rgb(&self.sim.screen_rgb(), W as usize, H as usize, &dir.join(format!("{name}.png")));
    }
}

/// The five SSTV screens in each theme Lodestone ships, as `sstv-<screen>-<theme>.png` (dark has no suffix).
pub fn run() {
    let at = jump_names().position(|n| n.ends_with(" SSTV")).expect("the SSTV screen in the jump list");
    for (theme, suffix) in [
        (ferrite_ui::theme::DARK, ""),
        (ferrite_ui::theme::DAYLIGHT, "-day"),
        (ferrite_ui::theme::NIGHT_RED, "-night"),
        (ferrite_ui::theme::CYBERPUNK, "-cyber"),
        (ferrite_ui::theme::PHOSPHOR, "-phosphor"),
        (ferrite_ui::theme::AMBER_CRT, "-amber"),
    ] {
        let mut s = Shot { sim: SimCore::new(1, false), t: 0 };
        s.wait(200);
        while s.sim.booting() && s.t < 20_000 {
            s.wait(100);
        }
        s.sim.app_mut().settings_mut().theme = theme;
        s.wait(500);
        s.sim.jump(at);
        s.wait(1500);
        s.save(&format!("sstv-start{suffix}"));
        // A Robot 36 picture comes in: 110 of its 240 lines so far.
        s.sim.sstv_event(Event::Start(ROBOT36), &[0; WIDTH]);
        s.wait(100);
        for y in 0..110u16 {
            s.sim.sstv_event(Event::Line(y, 0), &row(y));
            if y % 3 == 2 {
                s.wait(20); // the store writes the rows as they come (it holds four at a time)
            }
        }
        s.wait(600);
        s.save(&format!("sstv-receiving{suffix}"));
        for y in 110..240u16 {
            s.sim.sstv_event(Event::Line(y, 0), &row(y));
            if y % 3 == 2 {
                s.wait(20); // the store writes the rows as they come (it holds four at a time)
            }
        }
        s.sim.sstv_event(Event::End(true), &[0; WIDTH]);
        s.wait(800);
        s.save(&format!("sstv-received{suffix}"));
        s.wait(3000); // the toast gone
        // OK: the Send page, the knob on to Martin M1.
        s.press(Key::Menu);
        s.press(Key::Right);
        s.wait(300);
        s.save(&format!("sstv-send{suffix}"));
        // OK sends: keyed (as the firmware's SSTV task reports it), 100 of Martin M1's 256 lines out.
        s.press(Key::Menu);
        s.sim.sstv_sending(99);
        s.wait(600);
        s.save(&format!("sstv-sending{suffix}"));
    }
    ferrite_ui::theme::set(ferrite_ui::theme::DARK);
}
