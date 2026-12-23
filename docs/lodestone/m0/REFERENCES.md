# Lodestone M0: references, dependencies and licences

Lodestone is an unofficial build based on Ferrite v0.9.8 (tag `v0.9.8`, commit `54a1c627d1365f6b0ef0462e8081e4a4d0413a01`, UPSTREAM.md) for the Radtel RT-950 Pro, plus the planned Lodestone Companion Android app (docs/lodestone/PLAN.md). This page records every third-party dependency in the imported tree and the outside specifications the milestones in PLAN.md need, with a licence note for each.

How this page was made (2026-11-28):

- Read: docs/lodestone/PLAN.md, docs/lodestone/m0/VERIFY-BASE.md, UPSTREAM.md, LICENSE.md, TRADEMARKS.md, CONTRIBUTING.md, THIRD-PARTY-LICENSES.md, the workspace Cargo.toml and all 26 member manifests plus fuzz/Cargo.toml, Cargo.lock and fuzz/Cargo.lock, tools/requirements.txt, tools/setup.sh, and the imports of the 111 Python files under tools/.
- Crate licences: there is no `~/.cargo/registry` on the development machine (no `~/.cargo` at all) or on the build host, so no crate's own `Cargo.toml` metadata could be read offline. Every crate is therefore marked "license not checked" in the registry column. Where Ferrite's own THIRD-PARTY-LICENSES.md (generated upstream by `tools/thirdparty.py` from `cargo metadata`) records a licence, it is shown in a separate column as recorded there; it was not re-verified here.
- Web sources: a URL is listed as confirmed only when it was fetched on 2026-11-28 and its content matched. Several sites (aprs.org, winlink.org, chirpmyradio.com, gnu.org, classicsstv.com) answered HTTP 403 to automated fetches; those entries are marked unconfirmed.
- Nothing here is legal advice. The licence notes state what the licence texts say and flag the open questions.

## 1. Rust dependencies (Cargo.lock)

The main Cargo.lock has 182 packages: 26 are this workspace's own crates (Ferrite code, PolyForm Noncommercial 1.0.0 through `workspace.package.license`) and 156 are third-party crates from crates.io (no git or path sources). fuzz/ is a separate workspace with its own fuzz/Cargo.lock (17 third-party packages, 7 of them not in the main lock).

Grouping method. Cargo.lock records which package depends on which, but not the dependency kind (normal, build, dev) or the target platform. The groups below follow the graph from each group's direct dependencies as declared in the manifests:

- A, firmware image: the crates THIRD-PARTY-LICENSES.md lists as linked into the radio image (`tools/thirdparty.py`: normal dependencies of `ferrite` for `thumbv7em-none-eabihf`, less proc-macro crates). Direct firmware dependencies (firmware/Cargo.toml): cortex-m 0.7, cortex-m-rt 0.7.5, critical-section 1.2, embassy-executor 0.10, embassy-sync 0.8, embassy-futures 0.1, embassy-time 0.5, embassy-time-driver 0.2, embassy-time-queue-utils 0.3, ufmt 0.2. reader/ and restorer/ use the same crates except embassy-executor and embassy-futures. THIRD-PARTY-LICENSES.md also lists the Rust standard library (core, compiler_builtins) from the toolchain as MIT OR Apache-2.0, and two fonts drawn into the image: JetBrains Mono and Barlow Semi Condensed, both SIL Open Font License 1.1.
- B, firmware graph, not in the linked list: reachable from the firmware's dependencies in Cargo.lock but absent from THIRD-PARTY-LICENSES.md. These are proc-macro and build-time crates (for example cortex-m-rt-macros, embassy-executor-macros, ufmt-macros, syn, quote) or crates behind a cfg or platform gate (for example cordyceps pulls in loom, which pulls in tracing and generator). Which of these is build-only and which is cfg-gated was not confirmed: that needs `cargo metadata`, which was not run.
- C, host simulator: sim/ (`ferrite-sim`) declares png 0.17, minifb 0.27 and libc 0.2 for non-wasm targets; sim-web/ has no third-party dependency of its own and reaches these through ferrite-sim. The lock includes every platform's crates (Wayland, X11, SDL2, Windows, wasm-bindgen), whether or not a given host builds them.
- D, host tests only: dev-dependencies miniz_oxide 0.8, sgp4 2.4 and serde_json 1 (crates/ferrite-core; serde_json also in digimodes/uaprs and digimodes/udsc). Crates these share with A to C are listed in the earlier group.
- E, tools: the fuzz workspace (libfuzzer-sys 0.4, cargo-fuzz targets in fuzz/fuzz_targets/).

A crate reachable from several groups is listed once, in the first group that reaches it; the "Used by" column names every group.

### A. Firmware image (linked into the radio image), 32 crates

| Crate | Version | Used by (Cargo.lock graph) | License from ~/.cargo/registry | License recorded in THIRD-PARTY-LICENSES.md |
|---|---|---|---|---|
| bare-metal | 0.2.5 | firmware image | license not checked | MIT OR Apache-2.0 |
| bitfield | 0.13.2 | firmware image | license not checked | MIT OR Apache-2.0 |
| byteorder | 1.5.0 | firmware image | license not checked | Unlicense OR MIT |
| cfg-if | 1.0.5 | firmware image, simulator, fuzz | license not checked | MIT OR Apache-2.0 |
| cordyceps | 0.3.5 | firmware image | license not checked | MIT |
| cortex-m | 0.7.9 | firmware image | license not checked | MIT OR Apache-2.0 |
| cortex-m-rt | 0.7.7 | firmware image | license not checked | MIT OR Apache-2.0 |
| critical-section | 1.2.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-executor | 0.10.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-executor-timer-queue | 0.1.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-futures | 0.1.2 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-sync | 0.8.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-time | 0.5.1 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-time-driver | 0.2.2 | firmware image | license not checked | MIT OR Apache-2.0 |
| embassy-time-queue-utils | 0.3.2 | firmware image | license not checked | MIT OR Apache-2.0 |
| embedded-hal | 0.2.7 | firmware image | license not checked | MIT OR Apache-2.0 |
| embedded-hal | 1.0.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embedded-hal-async | 1.0.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| embedded-io | 0.7.1 | firmware image | license not checked | MIT OR Apache-2.0 |
| embedded-io-async | 0.7.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| futures-core | 0.3.34 | firmware image, simulator | license not checked | MIT OR Apache-2.0 |
| futures-sink | 0.3.34 | firmware image, simulator | license not checked | MIT OR Apache-2.0 |
| hash32 | 0.3.1 | firmware image | license not checked | MIT OR Apache-2.0 |
| heapless | 0.9.3 | firmware image | license not checked | MIT OR Apache-2.0 |
| nb | 0.1.3 | firmware image | license not checked | MIT OR Apache-2.0 |
| nb | 1.1.0 | firmware image | license not checked | MIT OR Apache-2.0 |
| stable_deref_trait | 1.2.1 | firmware image | license not checked | MIT OR Apache-2.0 |
| ufmt | 0.2.0 | firmware image, fuzz | license not checked | MIT OR Apache-2.0 |
| ufmt-write | 0.1.0 | firmware image, fuzz | license not checked | MIT OR Apache-2.0 |
| vcell | 0.1.3 | firmware image | license not checked | MIT OR Apache-2.0 |
| void | 1.0.2 | firmware image | license not checked | MIT |
| volatile-register | 0.2.2 | firmware image | license not checked | MIT OR Apache-2.0 |

### B. Firmware dependency graph, not linked (build-time or cfg-gated), 51 crates

| Crate | Version | Used by (Cargo.lock graph) | License from ~/.cargo/registry | License recorded in THIRD-PARTY-LICENSES.md |
|---|---|---|---|---|
| aho-corasick | 1.1.5 | firmware graph | license not checked | not listed |
| cc | 1.5.1 | firmware graph, simulator | license not checked | not listed |
| cortex-m-macros | 0.7.8 | firmware graph | license not checked | not listed |
| cortex-m-rt-macros | 0.7.7 | firmware graph | license not checked | not listed |
| darling | 0.20.11 | firmware graph | license not checked | not listed |
| darling_core | 0.20.11 | firmware graph | license not checked | not listed |
| darling_macro | 0.20.11 | firmware graph | license not checked | not listed |
| document-features | 0.2.12 | firmware graph | license not checked | not listed |
| embassy-executor-macros | 0.8.0 | firmware graph | license not checked | not listed |
| find-msvc-tools | 0.1.14 | firmware graph, simulator | license not checked | not listed |
| fnv | 1.0.7 | firmware graph | license not checked | not listed |
| generator | 0.8.10 | firmware graph | license not checked | not listed |
| ident_case | 1.0.1 | firmware graph | license not checked | not listed |
| lazy_static | 1.5.1 | firmware graph, simulator | license not checked | not listed |
| libc | 0.2.190 | firmware graph, simulator | license not checked | not listed |
| litrs | 1.0.0 | firmware graph | license not checked | not listed |
| log | 0.4.34 | firmware graph | license not checked | not listed |
| loom | 0.7.2 | firmware graph | license not checked | not listed |
| matchers | 0.2.0 | firmware graph | license not checked | not listed |
| memchr | 2.8.3 | firmware graph, simulator, host tests | license not checked | not listed |
| nu-ansi-term | 0.50.3 | firmware graph | license not checked | not listed |
| once_cell | 1.21.4 | firmware graph, simulator | license not checked | not listed |
| pin-project-lite | 0.2.17 | firmware graph, simulator | license not checked | not listed |
| proc-macro2 | 1.0.107 | firmware graph, simulator, host tests, fuzz | license not checked | not listed |
| quote | 1.0.47 | firmware graph, simulator, host tests, fuzz | license not checked | not listed |
| regex-automata | 0.4.18 | firmware graph | license not checked | not listed |
| regex-syntax | 0.8.11 | firmware graph | license not checked | not listed |
| rustc_version | 0.2.3 | firmware graph | license not checked | not listed |
| rustversion | 1.0.23 | firmware graph, simulator | license not checked | not listed |
| scoped-tls | 1.0.1 | firmware graph, simulator | license not checked | not listed |
| semver | 0.9.0 | firmware graph | license not checked | not listed |
| semver-parser | 0.7.0 | firmware graph | license not checked | not listed |
| sharded-slab | 0.1.7 | firmware graph | license not checked | not listed |
| shlex | 2.0.1 | firmware graph, simulator, fuzz | license not checked | not listed |
| smallvec | 1.16.2 | firmware graph, simulator | license not checked | not listed |
| strsim | 0.11.1 | firmware graph | license not checked | not listed |
| syn | 1.0.109 | firmware graph, fuzz | license not checked | not listed |
| syn | 2.0.119 | firmware graph | license not checked | not listed |
| syn | 3.0.6 | firmware graph, simulator, host tests | license not checked | not listed |
| thread_local | 1.1.10 | firmware graph | license not checked | not listed |
| tracing | 0.1.44 | firmware graph | license not checked | not listed |
| tracing-attributes | 0.1.31 | firmware graph | license not checked | not listed |
| tracing-core | 0.1.36 | firmware graph | license not checked | not listed |
| tracing-log | 0.2.0 | firmware graph | license not checked | not listed |
| tracing-subscriber | 0.3.23 | firmware graph | license not checked | not listed |
| ufmt-macros | 0.3.0 | firmware graph, fuzz | license not checked | not listed |
| unicode-ident | 1.0.26 | firmware graph, simulator, host tests | license not checked | not listed |
| valuable | 0.1.1 | firmware graph | license not checked | not listed |
| windows-link | 0.2.1 | firmware graph, simulator | license not checked | not listed |
| windows-result | 0.4.1 | firmware graph | license not checked | not listed |
| windows-sys | 0.61.2 | firmware graph, simulator | license not checked | not listed |

### C. Host: simulator (sim/, sim-web/), 67 crates

| Crate | Version | Used by (Cargo.lock graph) | License from ~/.cargo/registry | License recorded in THIRD-PARTY-LICENSES.md |
|---|---|---|---|---|
| adler2 | 2.0.1 | simulator, host tests | license not checked | not listed |
| autocfg | 1.5.1 | simulator, host tests | license not checked | not listed |
| bitflags | 1.3.2 | simulator | license not checked | not listed |
| bitflags | 2.13.2 | simulator | license not checked | not listed |
| bumpalo | 3.20.3 | simulator | license not checked | not listed |
| crc32fast | 1.5.2 | simulator | license not checked | not listed |
| dlib | 0.5.3 | simulator | license not checked | not listed |
| downcast-rs | 1.2.1 | simulator | license not checked | not listed |
| errno | 0.3.14 | simulator | license not checked | not listed |
| fastrand | 2.5.0 | simulator | license not checked | not listed |
| fdeflate | 0.3.7 | simulator | license not checked | not listed |
| flate2 | 1.1.10 | simulator | license not checked | not listed |
| futures | 0.3.34 | simulator | license not checked | not listed |
| futures-channel | 0.3.34 | simulator | license not checked | not listed |
| futures-executor | 0.3.34 | simulator | license not checked | not listed |
| futures-io | 0.3.34 | simulator | license not checked | not listed |
| futures-macro | 0.3.34 | simulator | license not checked | not listed |
| futures-task | 0.3.34 | simulator | license not checked | not listed |
| futures-util | 0.3.34 | simulator | license not checked | not listed |
| getrandom | 0.4.3 | simulator, fuzz | license not checked | not listed |
| instant | 0.1.13 | simulator | license not checked | not listed |
| js-sys | 0.3.106 | simulator | license not checked | not listed |
| libloading | 0.8.9 | simulator | license not checked | not listed |
| libredox | 0.1.25 | simulator | license not checked | not listed |
| linux-raw-sys | 0.12.1 | simulator | license not checked | not listed |
| memoffset | 0.6.5 | simulator | license not checked | not listed |
| minifb | 0.27.0 | simulator | license not checked | not listed |
| miniz_oxide | 0.8.9 | simulator, host tests | license not checked | not listed |
| miniz_oxide | 0.9.1 | simulator | license not checked | not listed |
| nix | 0.24.3 | simulator | license not checked | not listed |
| orbclient | 0.3.55 | simulator | license not checked | not listed |
| pkg-config | 0.3.34 | simulator | license not checked | not listed |
| plain | 0.2.3 | simulator | license not checked | not listed |
| png | 0.17.16 | simulator | license not checked | not listed |
| r-efi | 6.0.0 | simulator, fuzz | license not checked | not listed |
| raw-window-handle | 0.6.2 | simulator | license not checked | not listed |
| redox_syscall | 0.9.4 | simulator | license not checked | not listed |
| rustix | 1.1.5 | simulator | license not checked | not listed |
| sdl2 | 0.38.0 | simulator | license not checked | not listed |
| sdl2-sys | 0.38.0 | simulator | license not checked | not listed |
| serde | 1.0.229 | simulator, host tests | license not checked | not listed |
| serde_core | 1.0.229 | simulator, host tests | license not checked | not listed |
| serde_derive | 1.0.229 | simulator, host tests | license not checked | not listed |
| simd-adler32 | 0.3.10 | simulator, host tests | license not checked | not listed |
| slab | 0.4.12 | simulator | license not checked | not listed |
| tempfile | 3.27.0 | simulator | license not checked | not listed |
| tokio | 1.53.1 | simulator | license not checked | not listed |
| version-compare | 0.1.1 | simulator | license not checked | not listed |
| wasm-bindgen | 0.2.129 | simulator | license not checked | not listed |
| wasm-bindgen-futures | 0.4.79 | simulator | license not checked | not listed |
| wasm-bindgen-macro | 0.2.129 | simulator | license not checked | not listed |
| wasm-bindgen-macro-support | 0.2.129 | simulator | license not checked | not listed |
| wasm-bindgen-shared | 0.2.129 | simulator | license not checked | not listed |
| wayland-client | 0.29.5 | simulator | license not checked | not listed |
| wayland-commons | 0.29.5 | simulator | license not checked | not listed |
| wayland-cursor | 0.29.5 | simulator | license not checked | not listed |
| wayland-protocols | 0.29.5 | simulator | license not checked | not listed |
| wayland-scanner | 0.29.5 | simulator | license not checked | not listed |
| wayland-sys | 0.29.5 | simulator | license not checked | not listed |
| web-sys | 0.3.106 | simulator | license not checked | not listed |
| winapi | 0.3.9 | simulator | license not checked | not listed |
| winapi-i686-pc-windows-gnu | 0.4.0 | simulator | license not checked | not listed |
| winapi-x86_64-pc-windows-gnu | 0.4.0 | simulator | license not checked | not listed |
| x11-dl | 2.21.0 | simulator | license not checked | not listed |
| xcursor | 0.3.11 | simulator | license not checked | not listed |
| xml-rs | 0.8.29 | simulator | license not checked | not listed |
| zlib-rs | 0.6.8 | simulator | license not checked | not listed |

### D. Host tests only (dev-dependencies), 6 crates

| Crate | Version | Used by (Cargo.lock graph) | License from ~/.cargo/registry | License recorded in THIRD-PARTY-LICENSES.md |
|---|---|---|---|---|
| chrono | 0.4.45 | host tests | license not checked | not listed |
| itoa | 1.0.18 | host tests | license not checked | not listed |
| num-traits | 0.2.19 | host tests | license not checked | not listed |
| serde_json | 1.0.154 | host tests | license not checked | not listed |
| sgp4 | 2.4.0 | host tests | license not checked | not listed |
| zmij | 1.0.23 | host tests | license not checked | not listed |

### E. Tools: fuzz workspace (fuzz/Cargo.lock), 7 crates not in the main lock

| Crate | Version | Used by | License from ~/.cargo/registry | License recorded in THIRD-PARTY-LICENSES.md |
|---|---|---|---|---|
| arbitrary | 1.5.0 | fuzz | license not checked | not listed |
| cc | 1.10.0 | fuzz | license not checked | not listed |
| find-msvc-tools | 0.1.15 | fuzz | license not checked | not listed |
| jobserver | 0.1.35 | fuzz | license not checked | not listed |
| libc | 0.2.191 | fuzz | license not checked | not listed |
| libfuzzer-sys | 0.4.13 | fuzz | license not checked | not listed |
| unicode-ident | 1.0.27 | fuzz | license not checked | not listed |

Also in fuzz/Cargo.lock at the same versions as the main lock (listed above): cfg-if 1.0.5, getrandom 0.4.3, proc-macro2 1.0.107, quote 1.0.47, r-efi 6.0.0, shlex 2.0.1, syn 1.0.109, ufmt 0.2.0, ufmt-macros 0.3.0, ufmt-write 0.1.0.

### Toolchain and Rust tools (not in Cargo.lock)

| Item | Version | Where pinned | Licence |
|---|---|---|---|
| Rust nightly toolchain | `nightly-2026-10-01` (rustc 1.101.0-nightly, per the file's comment) with rust-src, llvm-tools, clippy; targets thumbv7em-none-eabihf, wasm32-unknown-unknown | rust-toolchain.toml | core and compiler_builtins recorded as MIT OR Apache-2.0 in THIRD-PARTY-LICENSES.md; rest of toolchain not checked |
| cargo-nextest | 0.9.151 | tools/setup.sh (`NEXTEST=`) | license not checked |
| just | from the Ubuntu 24.04 package | tools/lodestone/Dockerfile.build | license not checked |
| binutils-arm-none-eabi | from the Ubuntu 24.04 package | tools/lodestone/Dockerfile.build | license not checked |

## 2. Python tool dependencies (tools/)

tools/requirements.txt is the only requirements file; tools/setup.sh installs it into `.venv` and checks the module names below. `.python-version` asks for Python 3.11 or later. tools/lodestone/Dockerfile.build installs the same eight packages without version pins. No `.venv` exists in this tree, so no installed package metadata was available: every licence below is "license not checked".

| Package (pin) | Import name | Imported by (tools/) | Licence |
|---|---|---|---|
| pyserial >=3.5 | `serial` | term.py, dps150.py, aprsis_relay.py, aprslead.py, cablelog.py, ferrite_link.py, flash.py, uitest.py, uitests/core.py | license not checked |
| bleak >=0.22 | `bleak` | ferrite_link.py, radios.py | license not checked |
| numpy >=1.26 | `numpy` | bench.py, sdrtx.py, sdrsuite.py, sdrtones.py, aprsiq.py, tworadio.py, tworadio_fake.py, benchtests/ (2 files), 18 scripts in bench-blade/ | license not checked |
| matplotlib >=3.8 | `matplotlib` | sdrtx.py, sdrsuite.py, bench-blade/rxan.py | license not checked |
| Pillow >=10 | `PIL` | art.py, fontgen.py, bench-blade/sstvslot.py, promo/mkvideo.py | license not checked |
| fonttools >=4.40 | `fontTools` | mklogo.py, tighten.py | license not checked |
| segno >=1.5 | `segno` | mkqr.py | license not checked |
| Markdown >=3.5 | `markdown` | no file under tools/ imports it; requirements.txt says it builds the manual "in ../docs", which is not in this repository | license not checked |

Every other import in tools/ is the Python standard library (`tomllib` needs 3.11) or another file in tools/.

Outside programs the tools call (found in `subprocess` calls; not installed by setup.sh; licences not checked): `rtl_sdr` and `rtl_power` (rtl-sdr; sdrtones.py, aprsiq.py, miccodec.py over ssh), `ffmpeg` and `ffprobe`, `afplay` and `sips` (macOS), `ssh`, `git`, `cargo`, and `minisign` (signing, tools/minisign-key.sh).

Browser pages: tools/linktest/index.html loads `@xterm/xterm@5.5.0` and `@xterm/addon-fit@0.10.0` from cdn.jsdelivr.net (licences not checked). tools/webble/index.html loads no outside script.

## 3. External specifications and references

Role key: "reference" means read to implement our own code; "oracle" means an independent implementation used only to produce test fixtures or check interoperability, never copied into Lodestone; "integrate" means code that could be linked or copied, subject to its licence.

### 3.1 AX.25 2.2 (M5, M6)

- Confirmed: https://www.ax25.net/AX25.2.2-Jul%2098-2.pdf (fetched, 135-page PDF). Cover: "AX.25 Link Access Protocol for Amateur Packet Radio, Version 2.2 Revision: July 1998", TAPR. "Copyright (c) 1997 by Tucson Amateur Packet Radio Corporation; Portions Copyright (c) 1984, 1993 by The American Radio Relay League, Inc." Authors William A. Beech (NJ7P), Douglas E. Nielsen (N7LEM), Jack Taylor (N7OO).
- Not available: https://www.tapr.org/pdf/AX25.2.2.pdf and https://tapr.org/ax25.html returned 404.
- Role: reference for the connected-mode Layer 2 that Ferrite lacks (VERIFY-BASE.md section 3.2: no SABM/UA/RR/RNR/REJ/DISC/DM/I-frame state machine).
- Licence: a copyrighted document; no licence for reuse of the text was seen. Implementing the protocol from it is the normal use.

### 3.2 KISS TNC protocol (M5, M7)

- Confirmed: https://www.ka9q.net/papers/kiss.html, "The KISS TNC: A simple Host-to-TNC communications protocol", Mike Chepponis (K3MC) and Phil Karn (KA9Q), presented at the ARRL 6th Computer Networking Conference, Redondo Beach, CA, 1987; HTML version January 1997. Commands: 0 data, 1 TXDELAY, 2 P, 3 SlotTime, 4 TXtail, 5 FullDuplex, 6 SetHardware, FF Return.
- Role: reference. Ferrite's KISS (VERIFY-BASE.md section 3.2) handles 0 to 3, ignores 4, 5, 6 and FF, port 0 only, queue depth 1 frame.

### 3.3 FX.25 (M3, M5)

- Spec, confirmed reachable: https://web.archive.org/web/20110718212817/http://www.stensat.org/Docs/FX-25_01_06.pdf (HTTP 200, application/pdf; the link Wikipedia gives as "FX.25 Specification (pdf)"). Its contents were not read here. The original http://www.stensat.org/docs/FX-25_01_06.pdf did not answer.
- Background, confirmed: https://en.wikipedia.org/wiki/FX.25_Forward_Error_Correction says the Stensat Group created FX.25 in 2005 and presented it at the 2006 TAPR DCC. https://raw.githubusercontent.com/wb2osz/direwolf/master/doc/AX25_plus_FEC_equals_FX25.pdf: "AX.25 + FEC = FX.25", John Langner (WB2OSZ), December 2019 (Rev 3).
- Version and date of the Stensat spec: unconfirmed (the file name suggests 01, 2006; not stated in what was read).
- Role: reference. Ferrite's ufx25 already implements RX and TX (VERIFY-BASE.md section 3.1).
- Dire Wolf (https://github.com/wb2osz/direwolf): GPL-2.0 per the GitHub API. Oracle only (test fixtures, interoperability); its code cannot go into the PolyForm firmware, and CONTRIBUTING.md excludes GPL code from upstream contributions.

### 3.4 Bell 202 (M3, M5)

- No primary Bell System specification was found or fetched. Unconfirmed.
- Secondary, confirmed: https://en.wikipedia.org/wiki/Bell_202_modem gives mark 1200 Hz, space 2200 Hz, 1200 bit/s half duplex, and says ITU-T V.23 defines a similar scheme. Its external link http://www.softelectro.ru/bell202_en.html was not checked.
- Role: reference. Ferrite's uafsk modem implements it (VERIFY-BASE.md section 3.1: 1200/2200 Hz, 48 kHz TX, 24 kHz RX).

### 3.5 APRS 1.0.1 and APRS 1.2 addenda (M3)

- APRS 1.0.1 original: http://www.aprs.org/doc/APRS101.PDF returned 403 to every automated fetch (curl and WebFetch). Unconfirmed.
- APRS 1.2 addenda index: http://www.aprs.org/aprs12.html (and aprs11.html) also returned 403. Unconfirmed.
- Confirmed: https://github.com/wb2osz/aprsspec (fetched; repository licence: none declared, per the GitHub API and the page).
  - https://raw.githubusercontent.com/wb2osz/aprsspec/main/APRS12c.pdf: "APRS Protocol Reference, Protocol Version 1.2", "Document Version Draft 1.2 c", "Date of Issue November 2024", technical editors Ian Wade (G3NRW, v1.0) and John Langner (WB2OSZ, v1.2). It says "This is an independent compilation, not affiliated with the APRS Working Group." Copyright 2000 APRS Working Group, all rights reserved; APRS is a trademark licensed from Bob Bruninga.
  - https://raw.githubusercontent.com/wb2osz/aprsspec/main/APRS101.pdf in that repository is a short notice that APRS101.pdf is obsolete and points to the compilation; it is not the 1.0.1 text.
  - The repository also holds APRS12b.pdf, APRS-Digipeater-Algorithm.pdf, APRS-Symbols.pdf and other notes (contents not read).
- Role: reference. Gaps to close are in VERIFY-BASE.md section 6 (telemetry, objects, items, weather, bulletins, compressed TX and others not implemented).

### 3.6 SSTV modes: Martin, Scottie, Robot, PD (M4)

- Confirmed: https://www.darc.de/fileadmin/filemounts/distrikte/q/ortsverbaende/01/images/SSTV/Dayton_Paper.pdf, "Proposal for SSTV Mode Specifications", JL Barber (N7CXI), Silicon Pixels, presented at the Dayton SSTV forum, 20 May 2000. The text says the specifications are presented "for use or publication by anyone who finds them useful". Mode names found in its text: Martin 1 and 2, Scottie 1, 2 and DX, Robot 36 and 72, PD50, PD90, PD120, PD160, PD180, PD240, PD290. Per-mode timings were not transcribed here.
- Reachable, not read: https://sstv-handbook.com/download/sstv-handbook.pdf (HTTP 200, PDF).
- Unconfirmed: https://classicsstv.com/pdmodes.php ("The development of the PD modes") returned 403.
- Role: reference. Ferrite's usstv already does Robot 36, Martin M1, Scottie S1, PD90 and PD120 (VERIFY-BASE.md section 5.2).

### 3.7 Winlink B2F (M6)

- Official spec: https://winlink.org/B2F ("Open B2F -- Winlink Message Structure and B2 Forwarding Protocol", per search results) returned 403 to every fetch. Unconfirmed, including its revision date.
- Confirmed open implementation: https://github.com/la5nta/wl2k-go, MIT per the GitHub API and its README. Package `fbb` is "The FBB (Winlink 2000 - B2F) protocol implementation"; the README says paclink-unix was its reference implementation. Package `lzhuf` "implements the lzhuf compression used by the binary FBB protocols B, B1 and B2". Gzip compression is an experimental B2F extension (`GZIP_EXPERIMENT=1`).
- Secure login, confirmed in source: https://raw.githubusercontent.com/la5nta/wl2k-go/master/fbb/secure.go computes the response as MD5 over challenge + password + a fixed salt, then forms an 8-digit decimal token from the first 4 bytes; the comment says it was ported from paclink-unix. (The salt bytes are in that file and are not copied here.)
- Confirmed client: https://github.com/la5nta/pat, MIT per the GitHub API; README features list AX.25, telnet, PACTOR and ARDOP, and calls Pat the prototype application for wl2k-go. Usable as an oracle for fixtures; PLAN.md forbids connecting to a live gateway, so only offline or loopback use.
- FBB protocol background, reachable, not read: https://sources.debian.org/src/fbbdoc/1999/docfwpro.htm (HTTP 200).
- LZHUF licence: the original LZHUF (Okumura and Yoshizaki) licence was not checked. wl2k-go's Go port is MIT.
- Role: reference (B2F, secure login); oracle (Pat, wl2k-go); wl2k-go is MIT, so its code could be integrated with its copyright notice, mainly relevant to the Android app.

### 3.8 Codec 2 (M8, experimental)

- Confirmed: https://github.com/drowe67/codec2, LGPL-2.1 per the GitHub API; COPYING is the GNU LGPL version 2.1, February 1999; README: "Codec 2 is an open source (LGPL 2.1) low bit rate speech codec ... written in C99 standard C." Default branch `main`, head `310777b1c6f1af0bc7c72f5b32f80f6fd9136962` (2026-03-16); the only tag returned by the API is `1.2.0`; no GitHub releases are published.
- Author: David Rowe. His site https://www.rowetel.com/?page_id=452 now says the blog is retired and points to the GitHub repository.
- Status from the README: "a major re-development of Codec 2"; Codec 2 modes other than 3200 (for M17), FreeDV 1600/700C/700D/700E/2020 and the STM32/SM1000 firmware are not actively maintained.
- Footprint: the README says "Codec 2 requires a hardware Floating Point Unit (FPU) to run in real time". The radio's MCU is a Cortex-M4F (AT32F403A, VERIFY-BASE.md section 1.1). Flash, RAM and CPU figures for any mode on that MCU: unconfirmed; to be measured in M8.
- Whether individual source files say "version 2.1 only" or "2.1 or later": not checked (COPYING's "or any later version" wording is the licence's own how-to-apply template).
- Licence implications, from the LGPL 2.1 text:
  - Firmware (PolyForm Noncommercial). Section 6 lets a "work that uses the Library" be combined with it and distributed "under terms of your choice, provided that the terms permit modification of the work for the customer's own use and reverse engineering for debugging such modifications", with notice and a copy of the LGPL, and either (a) the Library's source plus the work as object or source code so the user can relink, or (b) "a suitable shared library mechanism". A single statically linked firmware image has no shared library mechanism (our inference), so option (a) or another section 6 option would apply. Section 10 forbids "any further restrictions" on the Library itself, so Codec 2's code stays LGPL and cannot be relicensed as noncommercial. Open question, unresolved: whether PolyForm Noncommercial's terms satisfy section 6's "terms permit modification ... for the customer's own use" condition. Upstream side: CONTRIBUTING.md excludes "code under a licence that doesn't allow the agreement (such as the GPL)"; it does not mention the LGPL, so whether Ferrite would ever accept Codec 2 code is unknown.
  - Android app. The app is new Lodestone code; its own licence is not yet set in PLAN.md. Building Codec 2 as a separate shared library (`.so` loaded through JNI) appears to fit section 6(b) (our reading, not confirmed). The APK must carry the LGPL notice and text, and the Codec 2 source (with any changes) must be offered.
  - Lowest-risk option on the facts above: keep the codec on Android only (PLAN.md M8 already routes voice through Android) so the firmware carries no LGPL code.

### 3.9 CHIRP CSV memory format (M9)

- Confirmed: CHIRP source https://github.com/kk7ds/chirp (GPL-3.0 per the GitHub API), file https://raw.githubusercontent.com/kk7ds/chirp/master/chirp/drivers/generic_csv.py at master head `f28d9202f98118af16706b3f1a8d89458da1fa1c` (2026-11-27). Its `ATTR_MAP` column names, in order: Location, Name, Frequency, Duplex, Offset, Tone, rToneFreq, cToneFreq, DtcsCode, DtcsPolarity, RxDtcsCode, CrossMode, Mode, TStep, Skip, Power, Comment. A file is recognised when it starts with `Location,` (optionally quoted). Unknown header names are logged (per a comment in the file).
- Unconfirmed: the user wiki page https://www.chirpmyradio.com/projects/chirp/wiki/MemoryEditorColumns returned 403. Search results mention D-STAR columns (URCALL, RPT1CALL, RPT2CALL, DVCODE) in some exports; they are not in `ATTR_MAP` in the file read.
- Role: interoperability format. We write our own reader and writer from the column list; CHIRP's GPL-3.0 code is not copied. CHIRP can be an oracle (export a sample file and compare).

### 3.10 BK4829 and BT513 datasheets

- BK4829 (Beken): no public datasheet found. Search found a JLCPCB part listing (https://jlcpcb.com/partdetail/BK-BK4829/C9900111561/C9900111561, QFN-32, no datasheet shown; not fetched) and datasheets for other Beken parts only. Ferrite's knowledge is in drivers/bk4829 (its manifest: "stock's start-up, tuning, squelch, CTCSS/DCS, DTMF, FSK modem") and crates/ferrite-radio ("the chips' set-ups (stock's register recipes)"). Status: not public, as far as found.
- BT513: no datasheet found under that name. The radio-side facts come from Ferrite's tools: advertises as "walkie-talkie", service 0xFFE0, data characteristic 0xFFE1 (write without response, notify), control characteristic 0xFF31 for the 115200 unlock (VERIFY-BASE.md section 4.1). Status: not public, as far as found; the profile must be verified against the radio in M7.

### 3.11 Upstream and licence sources

- Ferrite: https://github.com/FerriteFW/ferrite (fetched: "Free firmware for the Radtel RT-950 Pro", PolyForm Noncommercial 1.0.0, copyright 2026 Alex Harvey; the GitHub API reports the licence as NOASSERTION) and https://ferritefw.dev/ (HTTP 200).
- PolyForm Noncommercial 1.0.0: https://polyformproject.org/licenses/noncommercial/1.0.0 (HTTP 200); full text also in LICENSE.md.
- GNU LGPL 2.1: https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html returned 403; the text used above is Codec 2's COPYING file.

## 4. Licence compatibility notes

Base licence. Everything imported from Ferrite, drivers included, is under the PolyForm Noncommercial License 1.0.0 with the Required Notice "Copyright 2026 Alex Harvey (https://ferritefw.dev)" (LICENSE.md). From its text:

- Changes and new works are allowed "for any permitted purpose"; any noncommercial purpose is permitted, including "personal study, private entertainment, hobby projects, amateur pursuits". Lodestone is personal and noncommercial (UPSTREAM.md, PLAN.md).
- Distribution is allowed with changes. Anyone who gets a copy must also get the licence terms or their URL and every `Required Notice:` line. Lodestone keeps LICENSE.md unchanged (UPSTREAM.md).
- No sublicensing or transfer. Commercial use needs a separate licence from the copyright holder (LICENSE.md preamble).
- Patent licence ends on a patent claim against the software; a 32-day cure period applies to a first notified violation.

Third-party code against that base:

| Source | Licence (where confirmed) | May go into Lodestone firmware? | Note |
|---|---|---|---|
| Crates in group A (firmware image) | MIT, MIT OR Apache-2.0, Unlicense OR MIT, per THIRD-PARTY-LICENSES.md (not re-checked) | Already there | Permissive; their notices travel in THIRD-PARTY-LICENSES.md, which `tools/thirdparty.py --check` keeps current. Regenerate it when Lodestone adds crates. |
| Crates in groups B to E | license not checked | Not linked into the image (B per THIRD-PARTY-LICENSES.md's method; C to E are host-only) | Check each with `cargo metadata` or a populated registry before relying on this. |
| Fonts JetBrains Mono, Barlow Semi Condensed | SIL OFL 1.1 (THIRD-PARTY-LICENSES.md) | Already there | Barlow draws the FERRITE wordmark: see naming below. |
| Codec 2 | LGPL-2.1 | Open question | See 3.8. Prefer Android-side only. |
| Dire Wolf | GPL-2.0 | No | Oracle only. |
| CHIRP | GPL-3.0 | No code | Use the CSV column list only. |
| wl2k-go, Pat | MIT | Possible with notice | Most relevant to the Android app. |
| AX.25 2.2, APRS 1.2 compilation, KISS paper, Barber SSTV paper | Documents; APRS compilation "all rights reserved" | Not as text | Implement from them; do not copy the documents into the repository. |
| wb2osz/aprsspec repository | No licence declared | No copying | Reference only. |

Naming (TRADEMARKS.md). "Ferrite", "Ferrite Console", "Ferrite Pocket" and the Ferrite logo mean FerriteFW's own releases. A changed build "needs its own name", must say it is unofficial, built from Ferrite, and not supported by the Ferrite project, and must leave the logo off. Lodestone meets this in UPSTREAM.md. Places in the imported code that still carry the Ferrite identity and need a decision when Lodestone changes code (from VERIFY-BASE.md and THIRD-PARTY-LICENSES.md):

- About screen: the version row reads "Unofficial build" on any non-official build (crates/ferrite-app/src/screens/info.rs:113); the product name shown there was not checked.
- Logo: the `FLGO` SPI part (`LOGO`, 0x24_0000) and the FERRITE wordmark set in Barlow Semi Condensed. Both must be replaced or removed for a Lodestone build.
- On air: APRS tocall `APZFER` and the status reply `>Ferrite <ver>` to `?APRSS` (VERIFY-BASE.md section 6). Whether Lodestone should use another tocall: not decided; the tocall registry was not consulted.
- Host tools and crate names (`ferrite-*`, `ferrite_link.py`, "Ferrite terminal" mark checked by tools/flash.py) are internal; renaming them is not required by TRADEMARKS.md as read, but user-visible text should not present the build as Ferrite.

TRADEMARKS.md also allows describing the relation ("works with Ferrite", built from Ferrite) and using the logo only to point at the project.

## 5. Not confirmed

- Every crate licence from crate metadata (no offline registry). Group B's split between build-time and cfg-gated crates.
- Every Python package licence.
- APRS 1.0.1 original PDF and the aprs.org 1.2 addenda pages (403).
- Winlink's official Open B2F page (403) and its revision date; the original LZHUF licence.
- The Stensat FX.25 spec's version, date and contents (archive copy reachable, not read).
- A primary Bell 202 specification.
- The CHIRP wiki column page (403); D-STAR columns.
- SSTV per-mode timings (Barber paper reachable and identified, timings not transcribed); the classicsstv PD page (403); the SSTV handbook (reachable, not read).
- BK4829 and BT513 datasheets (none public found).
- Codec 2 footprint on the AT32F403A; "2.1 only" or "or later" in its source headers; whether PolyForm Noncommercial terms satisfy LGPL 2.1 section 6.
- Not covered in this regeneration: Spark by RadioGrid, nicFW950 and the RT-950-Pro-Web-Flasher, and TPRFN, which an earlier brief (docs/lodestone/briefs/m0-refs.txt) also asked about.

## 6. US channel pack frequency sources

Catalogued in [tools/lodestone/checks/credits.toml](../../../tools/lodestone/checks/credits.toml) (accessed 2026-12-03, frequency data only, no text copied):

| Source | URL | Edition / eCFR date | Section / rows | Use |
|---|---|---|---|---|
| ARRL band plan | https://www.arrl.org/band-plan | none published | 10 Meters; 6 Meters; 2 Meters (146.52); 70 Centimeters (446.00) | frequency data only, no text copied |
| ICAO Doc 9718 Vol II | https://www.icao.int/safety/FSMP/Documents/Doc9718/Doc.9718%20Vol.%20II%202nd%20Edition%202022_corr000.pdf | 2nd ed. 2022 | Table 2-3 | frequency data only, no text copied |
| FAA AIM Basic with Changes 1, 2, and 3 | https://www.faa.gov/air_traffic/publications/media/AIM_Basic_w_Chg_1_and_2_and_3_dtd_7-9-26_FINAL.pdf | dated 7-9-26 (effective 7/9/2026) | paragraph 4-1-11, TBL 4-1-2 | frequency data only, no text copied |
| 47 CFR 87.217 | https://www.ecfr.gov/on/2026-12-01/title-47/part-87/section-87.217 | eCFR title 47 as of 12/01/2026 | 87.217(a)(2) | frequency data only, no text copied |
| 47 CFR 87.241 | https://www.ecfr.gov/on/2026-12-01/title-47/part-87/section-87.241 | eCFR title 47 as of 12/01/2026 | 87.241(b) | frequency data only, no text copied |
| 47 CFR 80.313 | https://www.ecfr.gov/on/2026-12-01/title-47/part-80/section-80.313 | eCFR title 47 as of 12/01/2026 | table row 243 MHz | frequency data only, no text copied |
| U.S. Coast Guard VHF channel page | https://navcen.uscg.gov/us-vhf-channel-information | none published | U.S. VHF Channel Information, ship receive | frequency data only, no text copied |
| 47 CFR 95.963 | https://www.ecfr.gov/on/2026-12-01/title-47/part-95/section-95.963 | eCFR title 47 as of 12/01/2026 | 95.963 table, section order | frequency data only, no text copied |
| 47 CFR 95.971 | https://www.ecfr.gov/on/2026-12-01/title-47/part-95/section-95.971 | eCFR title 47 as of 12/01/2026 | 95.971(a) | frequency data only, no text copied |
