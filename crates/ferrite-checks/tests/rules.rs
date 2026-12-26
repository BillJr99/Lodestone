//! The manual's code-review rules, checked on the sources, assets and build structure (`docs/test-plan.md`
//! counts a rule as automated when its ID is in a test's doc comment). Each check is about structure, not
//! behaviour: what may touch what, what is compiled in, what ships. Behaviour is tested in the crates and the
//! simulator; the radio and the bench confirm the hardware.

use ferrite_checks::{code, files_using, hex_literals, root, rs_files, walk};
use std::collections::BTreeSet;
use std::io::Read;

fn set(v: Vec<String>) -> BTreeSet<String> {
    v.into_iter().collect()
}

/// The Radio task's module directory: an `allowed` entry ending in `/` covers every file under it.
const RADIO: &str = "firmware/src/tasks/radio/";

fn only(found: Vec<String>, allowed: &[&str], what: &str) {
    let ok = |f: &str| allowed.iter().any(|a| if a.ends_with('/') { f.starts_with(a) } else { f == *a });
    let extra: Vec<_> = set(found).into_iter().filter(|f| !ok(f)).collect();
    assert!(extra.is_empty(), "{what}: only {allowed:?} may, but also {extra:?}");
}

/// GOAL-3, SAFE-10, TX-17, KISS-3, APRS-7: one owner per chip. Only the Radio task (`tasks/radio/`) uses the
/// BK4829 driver and the PA drive (`hal::pa`), so every transmission, whether PTT, VOX, DTMF, APRS, KISS or a
/// remote key, has to ask it; only the UI task and its display driver use the ST7789.
#[test]
fn one_owner_per_chip() {
    only(files_using("firmware/src", "bk4829"), &[RADIO], "the BK4829 driver");
    only(files_using("firmware/src", "pa::"), &[RADIO], "the PA drive (hal::pa)");
    only(
        files_using("firmware/src", "st7789"),
        &["firmware/src/display.rs", "firmware/src/bus.rs", "firmware/src/tasks/ui.rs"],
        "the ST7789 display driver",
    );
    only(files_using("firmware/src", "display::"), &["firmware/src/tasks/ui.rs"], "the display");
    // The tasks that ask for transmissions (APRS, KISS over the link, the UI) never reach the radio's chips.
    for t in ["firmware/src/tasks/aprs.rs", "firmware/src/tasks/link.rs", "firmware/src/tasks/ui.rs"] {
        let c = code(&root().join(t));
        assert!(!c.contains("bk4829") && !c.contains("pa::set"), "{t} must ask the Radio task to transmit");
    }
}

/// GOAL-8, INST-1, UPD-10 (with SAFE-3): Ferrite never writes MCU flash or the option bytes and has no update
/// code: nothing in the firmware or the crates names the flash controller's unlock keys or its write registers
/// (unlock, option-byte unlock, control and address, banks 1 and 2). Reading the option bytes and the flash
/// status (the boot report, `:mem`) is fine. Updates go through the stock bootloader.
#[test]
fn no_mcu_flash_writes() {
    const BANNED: [(u64, &str); 9] = [
        (0x4567_0123, "flash unlock key 1"),
        (0xCDEF_89AB, "flash unlock key 2"),
        (0x4002_2004, "FLASH_UNLOCK"),
        (0x4002_2008, "FLASH_USD_UNLOCK"),
        (0x4002_2010, "FLASH_CTRL"),
        (0x4002_2014, "FLASH_ADDR"),
        (0x4002_2044, "FLASH_UNLOCK2"),
        (0x4002_2050, "FLASH_CTRL2"),
        (0x4002_2054, "FLASH_ADDR2"),
    ];
    let r = root();
    let mut files = rs_files("firmware/src");
    files.extend(rs_files("crates"));
    for p in files {
        if p.starts_with(r.join("crates/ferrite-checks")) {
            continue;
        }
        for v in hex_literals(&code(&p)) {
            if let Some((_, name)) = BANNED.iter().find(|(b, _)| *b == v) {
                panic!("{} names {name} (0x{v:08X}): Ferrite never writes MCU flash", p.strip_prefix(&r).unwrap().display());
            }
        }
    }
    // No update code: the firmware has no module or task for it.
    assert!(files_using("firmware/src", "fn write_flash").is_empty() && files_using("firmware/src", "fn program").is_empty());
}

/// GOAL-2: receive never depends on transmit code. Transmit is the firmware's `tx` cargo feature, which is what
/// turns on the BK4829 driver's own `tx` feature (directly and through `ferrite-radio`'s, which only forwards it
/// and is no default); nothing else enables the driver's transmit code, so a build without it has no transmit
/// code at all. `ferrite-radio`'s host tests enable its `tx` as a dev-dependency, which never reaches `cargo fw`.
/// `ferrite-core`'s `tx` (the FT8 transmit planning module, M16 slice 2a) is a forward of the same feature, so the
/// receive image leaves it out and its flash and RAM delta stays 0.
#[test]
fn transmit_is_a_feature() {
    let section = |manifest: &str| {
        let m = std::fs::read_to_string(root().join(manifest)).unwrap();
        m.split("[features]").nth(1).and_then(|s| s.split("\n[").next()).unwrap_or("").to_string()
    };
    let fw = section("firmware/Cargo.toml");
    let fw_tx = fw.lines().find(|l| l.trim_start().starts_with("tx = ")).unwrap();
    for needed in ["bk4829/tx", "ferrite-radio/tx", "ferrite-core/tx"] {
        assert!(fw_tx.contains(needed), "the firmware's tx feature enables {needed}");
    }
    let radio = section("crates/ferrite-radio/Cargo.toml");
    assert!(radio.contains("tx = [\"bk4829/tx\"]"), "ferrite-radio's tx only forwards the driver's");
    for f in [&fw, &radio] {
        assert!(!f.lines().any(|l| l.trim_start().starts_with("default") && l.contains("tx")), "tx is not a default");
    }
    // No other manifest switches the driver's transmit code on.
    let mut others = Vec::new();
    walk(&root(), &mut |p| {
        if p.file_name().is_some_and(|n| n == "Cargo.toml")
            && !p.ends_with("firmware/Cargo.toml")
            && !p.ends_with("crates/ferrite-radio/Cargo.toml")
            && std::fs::read_to_string(p).unwrap_or_default().contains("bk4829/tx")
        {
            others.push(p.display().to_string());
        }
    });
    assert!(others.is_empty(), "only the firmware's tx feature may enable bk4829/tx: {others:?}");
}

/// Whether a `dev-cmds = [...]` feature line in `manifest` forwards only what that crate may forward. The lists
/// are deliberately one entry each: the app forwards the shared bench items its debug handlers read (and no
/// transmit feature), the firmware forwards only the app's `dev-cmds`. A second entry, or a `dev-cmds` in any
/// other manifest, is a change to review, so this test fails until the list here is edited on purpose.
fn dev_cmds_allowed(manifest: &str, l: &str) -> bool {
    // The path is the manifest's path relative to the workspace root, so a different tree whose absolute
    // path happens to end in the same suffix cannot match.
    let allowed: &[&str] = if manifest == "crates/ferrite-app/Cargo.toml" {
        &["ferrite-core/bench"]
    } else if manifest == "firmware/Cargo.toml" {
        &["ferrite-app/dev-cmds"]
    } else {
        &[]
    };
    let Some(list) = l.strip_prefix("dev-cmds = [").and_then(|r| r.split(']').next()) else { return false };
    let entries: Vec<&str> = list.split(',').map(|e| e.trim().trim_matches('"')).filter(|e| !e.is_empty()).collect();
    !entries.is_empty() && entries.iter().all(|e| allowed.contains(e))
}

#[test]
fn dev_cmds_exception_is_an_exact_allowlist() {
    let app = "crates/ferrite-app/Cargo.toml";
    assert!(dev_cmds_allowed(app, r#"dev-cmds = ["ferrite-core/bench"]"#));
    assert!(dev_cmds_allowed("firmware/Cargo.toml", r#"dev-cmds = ["ferrite-app/dev-cmds"]"#));
    for bad in [
        r#"dev-cmds = ["ferrite-core/bench", "tx"]"#,
        r#"dev-cmds = ["ferrite-core/bench", "bk4829/tx"]"#,
        r#"dev-cmds = ["ferrite-core/bench", "ferrite-radio/tx"]"#,
        r#"dev-cmds = ["tx"]"#,
        r#"dev-cmds = ["bk4829/tx"]"#,
        r#"dev-cmds = []"#,
    ] {
        assert!(!dev_cmds_allowed(app, bad), "{bad} must be refused");
    }
    // Each crate has its own list: the firmware forwards only the app's feature, the app only core's.
    assert!(!dev_cmds_allowed("firmware/Cargo.toml", r#"dev-cmds = ["ferrite-core/bench"]"#));
    assert!(!dev_cmds_allowed(app, r#"dev-cmds = ["ferrite-app/dev-cmds"]"#));
    // An absolute path (the walker's) must be made relative first: the same suffix in another tree is not this crate.
    assert!(!dev_cmds_allowed("/tmp/xcrates/ferrite-app/Cargo.toml", r#"dev-cmds = ["ferrite-core/bench"]"#));
    assert!(!dev_cmds_allowed("/tmp/x/firmware/Cargo.toml", r#"dev-cmds = ["ferrite-app/dev-cmds"]"#));
}

/// The entry lists of every `dev-cmds` feature in a manifest's text: only inside `[features]`, comments cut,
/// spaces and tabs around the name and `=` ignored, and an array spread over several lines joined.
fn dev_cmds_lists(text: &str) -> Vec<Vec<String>> {
    let mut out = Vec::new();
    let (mut in_features, mut open) = (false, None::<String>);
    for raw in text.lines() {
        let l = raw.split('#').next().unwrap_or("").trim();
        if let Some(acc) = open.as_mut() {
            acc.push_str(l);
        } else if l.starts_with('[') {
            in_features = l == "[features]";
            continue;
        } else if in_features {
            let rest = l.strip_prefix("dev-cmds").map(str::trim_start).and_then(|r| r.strip_prefix('='));
            match rest {
                Some(r) => open = Some(r.trim().to_string()),
                None => continue,
            }
        } else {
            continue;
        }
        if open.as_ref().is_some_and(|a| a.contains(']')) {
            let acc = open.take().unwrap();
            let list = acc.trim_start_matches('[').split(']').next().unwrap_or("");
            out.push(list.split(',').map(|e| e.trim().trim_matches('"').to_string()).filter(|e| !e.is_empty()).collect());
        }
    }
    out
}

/// Whether every `dev-cmds` list in `text` stays on its manifest's allowlist. An unknown manifest path has an
/// empty allowlist, so any `dev-cmds` there is refused on purpose: a new crate that adds the feature must add its
/// own entry here, in review (fail closed).
fn dev_cmds_text_ok(manifest: &str, text: &str) -> bool {
    dev_cmds_lists(text).iter().all(|l| {
        let one = format!("dev-cmds = [{}]", l.iter().map(|e| format!("\"{e}\"")).collect::<Vec<_>>().join(", "));
        dev_cmds_allowed(manifest, &one)
    })
}

/// The spellings TOML allows must all be seen: no spaces around `=`, leading whitespace, an array over several
/// lines, and a line inside a different table or a comment must not count.
#[test]
fn dev_cmds_lines_are_found_in_every_spelling() {
    let app = "crates/ferrite-app/Cargo.toml";
    for bad in [
        "[features]\ndev-cmds=[\"tx\"]\n",
        "[features]\n  dev-cmds = [\"tx\"]\n",
        "[features]\n\tdev-cmds = [\"ferrite-core/bench\", \"tx\"]\n",
        "[features]\ndev-cmds = [\n  \"ferrite-core/bench\",\n  \"tx\",\n]\n",
        "[features]\ndev-cmds = [\"ferrite-core/bench\",\n \"bk4829/tx\"]\n",
    ] {
        assert!(!dev_cmds_text_ok(app, bad), "{bad:?} must be refused");
    }
    for good in [
        "[features]\ndev-cmds = [\"ferrite-core/bench\"]\n",
        "[features]\ndev-cmds=[ \"ferrite-core/bench\" ]\n",
        "[features]\ndev-cmds = [\n  \"ferrite-core/bench\",\n]\n",
        "[features]\n# dev-cmds = [\"tx\"]\ndev-cmds = [\"ferrite-core/bench\"]\n",
    ] {
        assert!(dev_cmds_text_ok(app, good), "{good:?} must pass");
    }
    // A manifest with no allowlist (a third crate) is refused whatever it forwards.
    assert!(!dev_cmds_text_ok("crates/other/Cargo.toml", "[features]\ndev-cmds = [\"ferrite-core/bench\"]\n"));
    assert!(dev_cmds_text_ok("crates/other/Cargo.toml", "[features]\nbench = []\n"));
}

/// Every `dev-cmds` feature in every manifest is checked, whether or not it names "bench" (the bench scan below
/// only sees lines that do).
#[test]
fn every_dev_cmds_line_is_allowlisted() {
    let mut bad = Vec::new();
    let r = root();
    walk(&r, &mut |p| {
        if p.file_name().is_some_and(|n| n == "Cargo.toml") {
            let m = std::fs::read_to_string(p).unwrap_or_default();
            if !dev_cmds_text_ok(&p.strip_prefix(&r).unwrap_or(p).display().to_string(), &m) {
                bad.push(p.display().to_string());
            }
        }
    });
    assert!(bad.is_empty(), "dev-cmds may forward only its crate's allowlist: {bad:?}");
}

/// A manifest's `tx` or `default` feature list that turns `dev-cmds` on (it forwards `ferrite-core/bench`).
fn release_enables_dev_cmds(manifest: &str) -> bool {
    manifest.lines().any(|l| (l.starts_with("tx = [") || l.starts_with("default = [")) && l.contains("dev-cmds"))
}

/// TERM-38: `tx = ["dev-cmds"]` and `default = ["dev-cmds"]` put the debug commands on a release image.
#[test]
fn release_features_reject_dev_cmds() {
    assert!(release_enables_dev_cmds("[features]\ntx = [\"dev-cmds\"]\n"));
    assert!(release_enables_dev_cmds("[features]\ndefault = [\"dev-cmds\"]\n"));
    assert!(!release_enables_dev_cmds("[features]\ntx = [\"x\"]\nbench = [\"dev-cmds\"]\n"));
}

/// Whether `l` in the manifest at `rel` (relative to the workspace root) is a feature line that may turn bench on.
/// Every crate may forward its own `bench`; `bench-core`, `tx-bench` and `bringup` exist only in the firmware's.
fn bench_forwarding(rel: &str, l: &str) -> bool {
    l.starts_with("bench = [")
        || (rel == "firmware/Cargo.toml" && ["bench-core = [", "tx-bench = [", "bringup = ["].iter().any(|p| l.starts_with(p)))
}

#[test]
fn bench_core_forwarding_is_firmware_only() {
    let line = r#"bench-core = ["ferrite-core/bench"]"#;
    assert!(bench_forwarding("firmware/Cargo.toml", line));
    assert!(!bench_forwarding("crates/ferrite-app/Cargo.toml", line), "a non-firmware manifest may not forward bench-core");
    for l in [r#"tx-bench = ["bench"]"#, r#"bringup = ["bench-core"]"#] {
        assert!(!bench_forwarding("crates/ferrite-app/Cargo.toml", l));
    }
    assert!(bench_forwarding("crates/ferrite-app/Cargo.toml", r#"bench = ["ferrite-core/bench"]"#));
}

/// TERM-38 (decision 151): the bench commands are the `bench` cargo feature, never a default. The firmware's
/// `bringup` and `tx-bench` turn it on and its plain `tx` doesn't, so the receive and tx images a user installs have
/// none of it; no other manifest turns it on but by forwarding a `bench` feature of its own (the sims' is off), and
/// the transmit test generators, the readable memory map and the TMR5 bit clock are compiled out without it.
#[test]
fn bench_is_a_feature() {
    let section = |manifest: &str| {
        let m = std::fs::read_to_string(root().join(manifest)).unwrap();
        m.split("[features]").nth(1).and_then(|s| s.split("\n[").next()).unwrap_or("").to_string()
    };
    let fw = section("firmware/Cargo.toml");
    let line = |name: &str| fw.lines().find(|l| l.starts_with(&format!("{name} = "))).unwrap_or_default().to_string();
    // `bench` is `bench-core` (the commands) plus the drawing profile; the bring-up image takes the commands alone
    // because the profile overflows its FLASH region. Either way the commands reach ferrite-core/bench.
    // tx-bench takes the commands alone too: it leaves out the profile (lode-txbench-trim).
    assert!(line("tx-bench").contains("\"bench-core\"") && line("bringup").contains("\"bench-core\""), "tx-bench and bringup are bench builds");
    assert!(line("bench-core").contains("\"ferrite-core/bench\"") && line("bench").contains("\"bench-core\""), "bench-core carries the commands");
    assert!(!line("tx").contains("bench") && !line("default").contains("bench"), "bench is never a default or in tx");
    assert!(!line("tx").contains("bench"), "the tx build a user installs has no bench commands");
    let mut on = Vec::new();
    walk(&root(), &mut |p| {
        if p.file_name().is_some_and(|n| n == "Cargo.toml") {
            let m = std::fs::read_to_string(p).unwrap_or_default();
            assert!(!release_enables_dev_cmds(&m), "{}: tx and default must not enable dev-cmds", p.display());
            // Feature lists and dependency lines (`bench = false` on a [[bin]] is cargo's own benchmark switch).
            for l in m.lines().filter(|l| l.contains("bench") && !l.trim_start().starts_with('#') && l.trim() != "bench = false") {
                let rel = p.strip_prefix(root()).unwrap_or(p).to_string_lossy().replace('\\', "/");
                let forwarding = bench_forwarding(&rel, l);
                if (!forwarding && !dev_cmds_allowed(&rel, l)) || l.trim_start().starts_with("default") {
                    on.push(format!("{}: {l}", p.display()));
                }
            }
        }
    });
    assert!(on.is_empty(), "only a crate's own bench (or tx-bench, bringup) feature may turn bench on: {on:?}");
    let core = code(&root().join("crates/ferrite-core/src/lib.rs"));
    for m in ["pub mod txtest;", "pub mod txsuite;", "pub mod memmap;"] {
        let before = core.split(m).next().unwrap_or("");
        assert!(core.contains(m) && before.trim_end().ends_with("#[cfg(feature = \"bench\")]"), "{m} only in a bench build");
    }
    let hal = code(&root().join("firmware/src/hal/mod.rs"));
    assert!(hal.contains("#[cfg(all(feature = \"tx\", feature = \"bench-core\"))]\npub mod edge;"), "TMR5's bit clock only in a tx bench-core build");
}

/// GOAL-2: the receive-only firmware builds (and the transmit one too). Slow (two firmware builds, a minute or
/// more), so ignored by default: `cargo test -p ferrite-checks -- --ignored`, or CI. Builds into
/// `target/checks` so the image you flash is left alone.
#[test]
#[ignore = "builds the firmware twice; run with -- --ignored"]
fn receive_only_firmware_builds() {
    for features in [&[][..], &["--features", "tx"][..]] {
        let st = std::process::Command::new(env!("CARGO"))
            .current_dir(root())
            .args(["fw", "--target-dir", "target/checks"])
            .args(features)
            .status()
            .expect("cargo");
        assert!(st.success(), "cargo fw {features:?}");
    }
}

/// GOAL-11, DISP-7: English only. Every font is generated from the TTFs in `fonts/` (no stock font data) and
/// holds only Latin code points: printable ASCII, Latin-1 and a few UI symbols, nothing from CJK or other
/// scripts; no pinyin input or translation tables anywhere.
#[test]
fn fonts_are_english_only() {
    let assets = std::fs::read_to_string(root().join("crates/ferrite-ui/src/assets.rs")).unwrap();
    assert!(assets.starts_with("// Generated by tools/mkassets.py"), "fonts come from mkassets.py");
    let mut fonts = 0;
    for block in assets.split("_CODES: [u16;").skip(1) {
        let body = block.split("];").next().unwrap();
        let body = body.split_once('=').map(|(_, b)| b).unwrap_or(body);
        for v in hex_literals(body) {
            assert!(v < 0x2E80, "a font has code point U+{v:04X}, outside Latin and the UI's symbols");
        }
        fonts += 1;
    }
    assert!(fonts >= 5, "found {fonts} font code lists in assets.rs");
    // Each generated font names a TTF that is in fonts/.
    for line in assets.lines().filter(|l| l.starts_with("// ") && l.contains(".ttf,")) {
        let ttf = line.split(": ").nth(1).and_then(|s| s.split(',').next()).unwrap();
        assert!(root().join("fonts").join(ttf).exists(), "{ttf} is not in fonts/");
    }
    let mut hits = Vec::new();
    for dir in ["firmware/src", "crates", "sim/src"] {
        hits.extend(files_using(dir, "pinyin"));
    }
    assert!(hits.is_empty(), "pinyin found in {hits:?}");
}

/// GOAL-11: no voice prompts: no recorded audio ships with the firmware (no WAV, MP3, raw PCM or ADPCM files
/// among the sources and assets).
#[test]
fn no_voice_prompts() {
    let mut audio = Vec::new();
    for dir in ["assets", "firmware", "crates", "fonts"] {
        walk(&root().join(dir), &mut |p| {
            let ext = p.extension().map(|e| e.to_string_lossy().to_lowercase()).unwrap_or_default();
            if ["wav", "mp3", "pcm", "adpcm", "ogg", "flac", "raw", "voc"].contains(&ext.as_str()) {
                audio.push(p.display().to_string());
            }
        });
    }
    assert!(audio.is_empty(), "audio files: {audio:?}");
}

/// GOAL-10: no digital voice yet: no codec or digital-voice crate is linked (Codec2 and M17 wait for the
/// baseband checks).
#[test]
fn no_digital_voice_yet() {
    let lock = std::fs::read_to_string(root().join("Cargo.lock")).unwrap();
    for name in lock.lines().filter_map(|l| l.strip_prefix("name = \"")).map(|l| l.trim_end_matches('"')) {
        let n = name.to_lowercase();
        assert!(
            !["codec2", "m17", "mbelib", "ambe", "dmr", "dstar"].iter().any(|d| n.starts_with(d)),
            "digital voice crate linked: {name}"
        );
    }
}

/// TEXT-8: the dictionary is small on purpose, about 570 words, and costs a few KB of flash.
#[test]
fn dictionary_is_small() {
    let words = std::fs::read_to_string(root().join("assets/words/dict.txt")).unwrap();
    let n = words.lines().filter(|l| !l.trim().is_empty()).count();
    assert!((500..=650).contains(&n), "{n} words");
    let bin = std::fs::metadata(root().join("assets/words/dict.bin")).unwrap().len();
    assert!(bin < 4096, "dict.bin is {bin} bytes");
}

/// TONE-12, SND-11: tones that go on air come from the BK4829's generator; only local beeps use DAC1, as stock's
/// key beeps do (decision 100). The DAC tone (`hal::tone`) is used by the board's reset, the bring-up build and
/// the Radio task's `beep`, `chime` and `boot_sound` only; the tone code (`ferrite_core::tonegen`) never touches the DAC,
/// and the Radio task never uses the audio DAC's DMA path (`audio::`). BOOT-18.2 (decision 321): the boot sound is a
/// local sound like the key beeps, played once at power-on before anything can key, so it joins them; it is the Radio
/// task's (not the UI's boot path's) because that task owns the speaker amp, which its tick switches every pass.
#[test]
fn tones_never_use_the_dac() {
    only(files_using("firmware/src", "tone::"), &["firmware/src/board.rs", "firmware/src/bringup.rs", "firmware/src/hal/clock.rs", "firmware/src/hal/audio.rs", RADIO], "the DAC tone");
    let tonegen = code(&root().join("crates/ferrite-core/src/tonegen.rs"));
    assert!(!tonegen.contains("hal::tone") && !tonegen.contains("audio::"), "tonegen must not use the DAC");
    let radio: String = rs_files(RADIO).iter().map(|p| code(p)).collect();
    assert!(!radio.is_empty(), "the Radio task's sources");
    assert!(!radio.contains("audio::"), "the Radio task must not use the audio DAC path");
    let uses: Vec<_> = radio.match_indices("hal::tone::").map(|(i, _)| i).collect();
    let span = |name: &str| {
        let at = radio.find(name).expect(name);
        (at, at + radio[at..].find("\n    }\n").expect("its end"))
    };
    let (beep, chime) = (span("async fn beep"), span("async fn chime")); // APRS-6.1: the message sound
    let boot = span("async fn boot_sound"); // BOOT-18.2: the boot sound
    // TX-30.6: the transmit-timeout warning beep. It is keyed, so `beep()` refuses it (it returns when a path
    // is keyed); this beep sounds under the key instead, which is what the finding asked for.
    let tx_warn = span("async fn tx_warn");
    // TERM-54: the bench builds' `dac` command plays the tone on request (debug.rs, `DebugReq::Dac`'s arm).
    let dac = {
        let at = radio.find("DebugReq::Dac {").expect("the dac command's arm");
        let ans = at + radio[at..].find("DebugAns::Dac").expect("its answer");
        (at, ans + radio[ans..].find('\n').expect("the answer's line"))
    };
    let inside = |i: usize| [beep, chime, boot, tx_warn, dac].iter().any(|s| i > s.0 && i < s.1);
    assert!(uses.iter().all(|&i| inside(i)), "only the beep, the chime, the boot sound, the transmit warning and the bench's dac use the DAC tone");
}

/// Decision 290: the DSP task, which preempts every thread-mode task, puts its audio frames into the cable's send
/// ring while `TERM_OUT_LOCK` is clear. So a thread-mode task writes there only inside `term_out_locked`, or an
/// audio frame can land inside its own. The DSP task asks the lock first, and the cable log masks interrupts.
/// Seen: every `TERM_OUT.put(`, wrapped onto the next line or not, and the two writers that hold the ring under
/// another name today (the session's `Out::put`, KISS). Not seen: a new writer that gets the ring under another name
/// (`let r = &TERM_OUT`, `use ... as`, a parameter), and a helper that puts and is called outside the lock.
#[test]
fn cable_frames_are_written_under_the_lock() {
    let at_open = |c: &str, i: usize, call: &str| {
        c[..i].rfind(call).is_some_and(|from| {
            let depth = |ch| c[from..i].matches(ch).count();
            depth('(') > depth(')')
        })
    };
    let flat = |s: &str| s.split_whitespace().collect::<String>();
    let mut seen = 0;
    for f in files_using("firmware/src", "TERM_OUT") {
        let c = code(&root().join(&f));
        // the DSP task's one way in, which asks the lock before its put
        let cable = c.find("\nfn to_cable(").map(|at| at..at + c[at..].find("\n}\n").expect("its end"));
        for (i, name) in c.match_indices("TERM_OUT") {
            if !c[i + name.len()..].trim_start().starts_with(".put(") {
                continue;
            }
            seen += 1;
            let safe = match f.as_str() {
                "firmware/src/tasks/dsp.rs" => cable.as_ref().is_some_and(|r| r.contains(&i) && c[r.start..i].contains("TERM_OUT_LOCK.load(")),
                "firmware/src/bringup.rs" => at_open(&c, i, "critical_section::with("),
                _ => at_open(&c, i, "term_out_locked("),
            };
            assert!(safe, "{f}:{}: TERM_OUT.put outside term_out_locked", c[..i].matches('\n').count() + 1);
        }
    }
    assert!(seen > 0, "nothing puts into TERM_OUT: it has moved, fix this check");

    let ui = flat(&code(&root().join("firmware/src/tasks/ui.rs")));
    assert!(ui.contains("ifcore::ptr::eq(r,&TERM_OUT){crate::chan::term_out_locked(copy);}else{copy();}"), "ui.rs: the session's frames (Out::put) go into TERM_OUT under term_out_locked");
    let aprs = code(&root().join("firmware/src/tasks/aprs.rs"));
    let kiss: Vec<_> = aprs.match_indices("out.put(").map(|(i, _)| i).collect();
    assert!(!kiss.is_empty() && kiss.iter().all(|&i| at_open(&aprs, i, "term_out_locked(")), "aprs.rs: the KISS frames (out.put) go into the cable's ring under term_out_locked");
}

/// BCR-14: PA7/PC5, the SI4732's input switch, are set only by the Radio task's path state.
#[test]
fn si_input_pins_belong_to_the_radio_task() {
    only(files_using("firmware/src", "SI_IN"), &["firmware/src/board.rs", RADIO], "PA7/PC5 (SI_IN)");
}

/// GPS-1.1, GPS-22: the GPS task owns the module's power (PA8) and its TX pin PB10 (driven low while keyed); only
/// the board's safe state and the UART driver's pin table name them too.
#[test]
fn gps_pins_belong_to_the_gps_task() {
    only(files_using("firmware/src", "GPS_PWR_N"), &["firmware/src/board.rs", "firmware/src/tasks/gps.rs"], "PA8 (GPS power)");
    only(
        files_using("firmware/src", "pin(GPIOB, 10)"),
        &["firmware/src/board.rs", "firmware/src/tasks/gps.rs", "firmware/src/hal/uart.rs"],
        "PB10 (GPS TX)",
    );
}

/// KEY-2: one table maps the matrix codes, direct keys, PTTs and side keys to logical keys (`ferrite_core::keys`);
/// the firmware's input task scans with it and defines no key map of its own.
#[test]
fn one_key_table() {
    let input = code(&root().join("firmware/src/tasks/input.rs"));
    assert!(input.contains("ferrite_core::keys::"), "the input task uses ferrite_core::keys");
    for def in ["const ROWS: [[u8; 4]; 4]", "const GROUND_ROW: [u8; 4]", "const DIRECT: [u8; 2]"] {
        assert!(files_using("firmware/src", def).is_empty(), "the firmware defines its own `{def}`");
        assert_eq!(files_using("crates", def), ["crates/ferrite-core/src/keys.rs"], "{def}");
    }
}

/// TERM-26: no CHIRP CSV in the terminal: the web app converts CHIRP and RepeaterBook files. The one CSV the
/// terminal reads is a satellite's OMM line (`sat add`, SAT-3), parsed in ferrite-core: lines naming OMM are left out.
#[test]
fn no_csv_in_the_terminal() {
    let mut hits = Vec::new();
    for p in rs_files("crates/ferrite-app/src") {
        let name = p.to_string_lossy();
        let src = code(&p).to_lowercase();
        if name.contains("/term") && src.lines().any(|l| l.contains("csv") && !l.contains("omm") && !l.contains("parse_csv")) {
            hits.push(name.into_owned());
        }
    }
    assert!(hits.is_empty(), "CSV handling in the terminal: {hits:?}");
}

/// HF-17: Ferrite never ships or commits the SSB patch: no binary file in the repository is the size of the
/// patch (15,832 bytes, or with its 64-byte header), and none is named after it.
#[test]
fn ssb_patch_never_committed() {
    let root = root();
    let kotlin_classes = root.join("companion/app/build/tmp/kotlin-classes");
    let mut found = Vec::new();
    walk(&root, &mut |p| {
        let n = p.file_name().unwrap().to_string_lossy().to_lowercase();
        let len = std::fs::metadata(p).map(|m| m.len()).unwrap_or(0);
        // Python's bytecode cache (git-ignored) is code, not data: tools/ssbpatch.py's own .pyc is named after it.
        if p.components().any(|c| c.as_os_str() == "__pycache__") {
            return;
        }
        let binary = !matches!(p.extension().and_then(|e| e.to_str()), Some("rs" | "md" | "txt" | "toml" | "py" | "svg" | "html" | "json" | "lock" | "sh" | "yml" | "kt" | "kts" | "xml"));
        if binary && ((15_800..=15_960).contains(&len) || n.contains("ssb") && !n.ends_with(".png")) {
            // Generated KissBridge classes match the name check, and other classes can match the size check.
            let mut magic = [0; 4];
            if p.starts_with(&kotlin_classes)
                && p.extension().is_some_and(|extension| extension == "class")
                && std::fs::File::open(p).and_then(|mut file| file.read_exact(&mut magic)).is_ok()
                && magic == [0xca, 0xfe, 0xba, 0xbe]
            {
                return;
            }
            found.push(p.display().to_string());
        }
    });
    assert!(found.is_empty(), "possible SSB patch files: {found:?}");
}

/// BOOT-1 (as SAFE-7): the safe state comes first, before RAM is initialised: the reset path's `__pre_init` masks
/// interrupts and calls `before_ram`, whose first act is the board's safe state.
#[test]
fn safe_state_before_ram() {
    let main = std::fs::read_to_string(root().join("firmware/src/main.rs")).unwrap();
    assert!(main.contains("__pre_init:") && main.contains("cpsid i") && main.contains("b before_ram"));
    let board = code(&root().join("firmware/src/board.rs"));
    let body = board.split("pub fn before_ram()").nth(1).expect("board::before_ram");
    let first = body.lines().map(str::trim).find(|l| !l.is_empty() && *l != "{").unwrap();
    assert_eq!(first, "safe_state();", "before_ram starts with the safe state");
}

/// PWR-10, GOAL-9: the core sleeps (WFE) whenever every task waits: the thread-mode executor's loop ends each
/// pass with `wfe`.
#[test]
fn core_sleeps_when_idle() {
    let main = code(&root().join("firmware/src/main.rs"));
    assert!(main.contains("cortex_m::asm::wfe()"), "the thread executor's loop sleeps with WFE");
    let fw = std::fs::read_to_string(root().join("firmware/Cargo.toml")).unwrap();
    assert!(fw.contains("executor-thread") && fw.contains("executor-interrupt"));
}

/// CHAN-7, CHAN-9, CHAN-36 (decision 333): no channel list in RAM and no per-channel field at all: the store keeps
/// the member lists of the slots' zones (three, each at most a zone's 256 channels) and reads channel records from
/// flash when asked.
#[test]
fn channels_are_read_on_demand() {
    let store = code(&root().join("crates/ferrite-store/src/store.rs"));
    let body = store.split("pub struct FlashStore").nth(1).unwrap().split("\n}").next().unwrap();
    let per_channel: Vec<_> = body.lines().filter(|l| l.contains("MAX_CHANNELS")).collect();
    assert!(per_channel.is_empty(), "no per-channel field: {per_channel:?}");
    assert!(body.contains("lists: RefCell<[Members; 3]>"), "the slots' member lists");
    let members = code(&root().join("crates/ferrite-store/src/members.rs"));
    let member_fields = members.split("pub struct Members {").nth(1).unwrap().split("\n}").next().unwrap();
    assert_eq!(
        member_fields.lines().map(str::trim).filter(|line| !line.is_empty()).collect::<Vec<_>>(),
        ["pub zone: ZoneId,", "pub n: u16,", "pub over: bool,", "low: [u8; MEMBERS_LEN],", "high: [u8; HIGH_LEN],"],
        "a list stores only its zone metadata and packed channel numbers",
    );
    assert!(members.contains("const MEMBERS_LEN: usize = ZONE_CAP as usize;"));
    assert!(members.contains("const HIGH_LEN: usize = MEMBERS_LEN.div_ceil(2);"));
    assert!(!body.contains("Channel;") && !body.contains("[Channel"), "no channel array in the store");
}

/// DISP-23.1, PWR-23: DMA2's clock bit (CRM AHBEN 0x4002_1014 bit 1) has one owner. Only `hal/audio.rs` names
/// the register; its writes there are each inside a critical section (the DMA1 bit's around the capture, and
/// `dma2_use`, which counts DMA2's users: the playback and the screen light's dither), so neither clears the
/// other's bit and no user drops the clock while another runs. `hal/backlight.rs` may read it (the bench `lcd`
/// readback) but never writes it. TMR8's DMA request enable (IDEN) is the backlight's alone.
#[test]
fn dma2_clock_one_owner() {
    let r = root();
    let named: Vec<String> = rs_files("firmware/src")
        .into_iter()
        .filter(|p| hex_literals(&code(p)).contains(&0x4002_1014))
        .map(|p| p.strip_prefix(&r).unwrap().to_string_lossy().into_owned())
        .collect();
    only(named, &["firmware/src/hal/audio.rs"], "CRM AHBEN's address");
    only(files_using("firmware/src", "CRM_AHBEN"), &["firmware/src/hal/audio.rs", "firmware/src/hal/backlight.rs"], "CRM_AHBEN");
    let bl = code(&r.join("firmware/src/hal/backlight.rs"));
    assert!(!bl.contains("modify(super::audio::CRM_AHBEN") && !bl.contains("wr(super::audio::CRM_AHBEN"), "backlight.rs writes AHBEN");
    let audio = code(&r.join("firmware/src/hal/audio.rs"));
    let writes: Vec<&str> = audio.lines().filter(|l| l.contains("modify(CRM_AHBEN") || l.contains("wr(CRM_AHBEN")).collect();
    assert!(!writes.is_empty());
    let in_cs = |l: &str| l.contains("critical_section::with");
    // dma2_use's two writes sit in its critical section; every other write carries its own.
    let body = audio.split("fn dma2_use").nth(1).expect("dma2_use").split("\n}").next().unwrap();
    assert!(body.contains("critical_section::with"), "dma2_use outside a critical section");
    for l in writes {
        assert!(in_cs(l) || body.contains(l.trim()), "an AHBEN write outside a critical section: {l}");
    }
    only(files_using("firmware/src", "TMR8 + TMR_IDEN"), &["firmware/src/hal/backlight.rs"], "TMR8's DMA request enable");
}
