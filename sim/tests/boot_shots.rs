//! The boot screen is a still text screen, so the screenshot generator must not render it twice under
//! other names (`boot-swing`, `boot-flash`): those were animation frames and would now be copies of `boot`.

#[test]
fn simulator_renders_no_boot_animation_frames() {
    let src = include_str!("../src/main.rs");
    for name in ["boot-swing", "boot-flash"] {
        assert!(!src.contains(&format!("\"{name}\"")), "main.rs still renders {name}");
    }
    assert!(!src.contains("mid-swing"), "doc comment still describes the boot animation");
}
