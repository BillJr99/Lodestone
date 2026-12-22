//! Analog VU meter simulation test: render vu::draw into FrameBuffer at fixed S values
//! and compare/bless PNG goldens exactly like sim/tests/golden.rs does.

use ferrite_ui::fb::FrameBuffer;
use ferrite_ui::vu::{draw, Look};
use std::path::{Path, PathBuf};

// Load golden PNG from sim/golden/
fn load_golden(name: &str) -> Option<Vec<u16>> {
    let path = golden_dir().join(name);
    let dec = png::Decoder::new(std::fs::File::open(&path).ok()?);
    let mut reader = dec.read_info().ok()?;
    let mut buf = vec![0; reader.output_buffer_size()];
    let info = reader.next_frame(&mut buf).ok()?;
    assert_eq!((info.width as usize, info.height as usize), (W, H), "{}", path.display());
    assert_eq!(info.color_type, png::ColorType::Rgb, "{}", path.display());

    // Convert RGB888 to RGB565
    let mut rgb565 = Vec::with_capacity(W * H);
    for chunk in buf[..info.buffer_size()].chunks(3) {
        let r = chunk[0] as u16;
        let g = chunk[1] as u16;
        let b = chunk[2] as u16;
        let rgb565_pixel = ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
        rgb565.push(rgb565_pixel);
    }
    Some(rgb565)
}

const W: usize = 240;
const H: usize = 320;

const VU_LOOK: Look = Look {
    face: 0xF79A,  // cream
    border: 0x4208, // dark
    arc: 0x0000,   // black
    arc_over: 0xD8A3, // red
    tick: 0x0000,  // black
    label: 0x0000, // black
    needle: 0x0000, // black
};

fn golden_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("golden")
}

fn bless() -> bool {
    std::env::var_os("FERRITE_BLESS").is_some_and(|v| v != "0")
}

fn write_png(path: &Path, px: &[u16]) {
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    let mut encoder = png::Encoder::new(
        std::fs::File::create(path).unwrap(),
        W as u32,
        H as u32,
    );
    encoder.set_color(png::ColorType::Rgb);
    encoder.set_depth(png::BitDepth::Eight);
    let mut writer = encoder.write_header().unwrap();

    // Convert RGB565 to RGB888
    let mut rgb = Vec::with_capacity(W * H * 3);
    for pixel in px {
        let r = (*pixel >> 11) & 0x1F;
        let g = (*pixel >> 5) & 0x3F;
        let b = *pixel & 0x1F;
        rgb.push(((r << 3) | (r >> 2)) as u8);
        rgb.push(((g << 2) | (g >> 4)) as u8);
        rgb.push(((b << 3) | (b >> 2)) as u8);
    }

    writer.write_image_data(&rgb).unwrap();
}

fn check(name: &str, value: u16) {
    let mut fb = FrameBuffer::new();
    draw(&mut fb, 4, 18, value, None, &VU_LOOK);

    let path = golden_dir().join(format!("vu-{name}.png"));
    if bless() {
        write_png(&path, &fb.px);
    } else {
        let golden = load_golden(&format!("vu-{name}.png"))
            .unwrap_or_else(|| {
                panic!("no golden for vu-{name}.png (run with FERRITE_BLESS=1 to add it)")
            });
        assert_eq!(fb.px, golden, "VU {name} meter rendering");
    }
}

#[test]
fn vu_s1() {
    check("s1", 94); // -121 dBm
}

#[test]
fn vu_s5() {
    check("s5", 472); // -97 dBm
}

#[test]
fn vu_s9() {
    check("s9", 850);
}

#[test]
fn vu_s9_plus_20() {
    check("s9p20", 900);
}

#[test]
fn vu_s9_plus_40() {
    check("s9p40", 950);
}

#[test]
fn vu_s9_plus_60() {
    check("s9p60", 1000);
}
