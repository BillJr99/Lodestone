use std::path::PathBuf;
use std::process::Command;

fn main() {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let out = PathBuf::from(std::env::var("OUT_DIR").unwrap()).join("packet_real.rs");
    let status = Command::new("python3")
        .arg(manifest.join("generate.py"))
        .arg(&out)
        .current_dir(&manifest)
        .status()
        .expect("run generate.py (python3 must be on PATH)");
    assert!(status.success(), "generate.py failed");
    println!("cargo:rerun-if-changed=generate.py");
    println!("cargo:rerun-if-changed={}", manifest.join("../../../firmware/src/tasks/aprs.rs").display());
    println!("cargo:rerun-if-changed={}", manifest.join("../../../firmware/src/tasks/ui.rs").display());
}
