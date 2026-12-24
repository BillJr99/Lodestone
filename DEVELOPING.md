# Developing Ferrite

For people who want to build Ferrite, change it or read the code. Using it on a radio: [README.md](README.md).

Ferrite is Rust on [Embassy](https://embassy.dev), for the AT32F403A in the RT-950 Pro.

## Set up

- git, [rustup](https://rustup.rs) and Python 3.
- The compiler is a pinned nightly (`rust-toolchain.toml`). rustup installs it, its components and the radio's target on the first build.
- The ARM binutils, for the fast-flash check and the size tools (`arm-none-eabi-readelf`, `-nm`, `-objdump`, `-addr2line`):
  - Fedora: `sudo dnf install arm-none-eabi-binutils-cs`
  - Debian and Ubuntu: `sudo apt install binutils-arm-none-eabi`
  - Arch: `sudo pacman -S arm-none-eabi-binutils`
  - macOS: `brew install arm-none-eabi-binutils`
- Everything else is in this repo, the chip drivers and the digital modes included.
- Or skip all of that and use the dev container: `.devcontainer/devcontainer.json` builds `tools/lodestone/Dockerfile.build`, the same image the landing gate uses, and installs the pinned toolchain when the container is created. It works in GitHub Codespaces (4-core machine or larger, no prebuilds) and in any editor that opens dev containers. The landing gate (host tests, lint and the Android Companion unit tests) runs there with `git rev-parse HEAD > merge-revision.txt && GATE_WORK=$PWD bash tools/lodestone/gate.sh full`. Keep secrets, signing keys and tokens out of a codespace.

## Commands

- The everyday commands are [just](https://just.systems) recipes: `just --list` shows them.
- First time: `just setup` makes `.venv` from `tools/requirements.txt`, installs the toolchain and cargo-nextest, and says what is missing.
- `just doctor` checks the installed versions against the pins.
- `just test`, `just image tx` and `just uitest` print summaries; test and image keep the full log in `target/just/`.
- Your settings: copy `.env.example` to `.env` (git-ignored).
- Your radios by name: copy `radios.example.toml` to `~/.config/ferrite/radios.toml`, or `just radio-add NAME`. A name works wherever a tool takes a port.
- No port given: `FERRITE_PORT`, then the default radio, then the only cable plugged in.
- Another machine for the heavy runs: `FERRITE_REMOTE=user@host:path` in `.env`, then `just remote test`.
- Recipes that need the private `../docs` say they skipped without it.
- The decoders' test data: `TESTDATA` if set, else `../testdata-private` (maintainers) if present, else `../testdata` (the public FerriteFW/testdata; its `fetch/all.sh` adds the third-party sets). Tests whose file is missing say skipped.

## Run it on the PC

```sh
cargo test        # the logic, the screens and the decoders
cargo simw        # the radio in a window, with a clickable front panel (-- --fresh starts at setup)
cargo sim         # every screen to target/sim/*.png
cargo simweb      # the simulator as wasm for a web page (sim-web/README.md)
```

The terminal (manual chapter 37) runs in the simulator too:

- `cargo simw` opens a pseudo-terminal as the radio's cable and prints how to connect (`screen /dev/ttys006 115200`, then Enter).
- `cargo simw -- --term-tcp 7300`, then `stty raw -echo; nc 127.0.0.1 7300; stty sane`.
- `cargo run -p ferrite-sim -- --term-headless 60`: no window, for scripts.

## Build for the radio

```sh
just setup                 # or: python3 -m venv .venv && .venv/bin/pip install -r tools/requirements.txt
tools/mkbtf.sh tx          # target/ferrite-tx.ffw (and .btf): the user build
tools/mkbtf.sh tx-bench    # target/ferrite-txbench.ffw: plus bench commands, Dry TX on at power-on
tools/mkbtf.sh reader      # target/ferrite-reader.btf: the read-only backup reader Console loads
```

- `mkbtf.sh` builds, checks what must sit in fast flash (`tools/slowcheck.py`), that shared registers change with interrupts off (`tools/regcheck.py`) and that the Radio task has no long wait its list does not name (`tools/stallcheck.py`), packs the image for the stock bootloader and the `.ffw` update file.
- Install your build with Ferrite Console (Install › Advanced, or Firmware Update), or over the cable: `.venv/bin/python tools/flash.py PORT target/ferrite-tx.ffw --backup backup.bin --dev-unsigned` (it refuses without a whole-chip backup).
- Your own builds aren't signed: Console takes them with "Allow unsigned files" ticked, `flash.py` with `--dev-unsigned`.
- Your own builds say "Unofficial build" on the boot screen (and Console says "Unofficial firmware"): only the release workflow sets `FERRITE_OFFICIAL=1` (SELF-5.1). Changed something? Send it back ([docs/upstream/CONTRIBUTING.md](docs/upstream/CONTRIBUTING.md)); a build you share needs its own name ([TRADEMARKS.md](TRADEMARKS.md)).
- Flash the `.ffw`, not the bare `.btf`: the `.btf` leaves out the text and other parts kept in SPI flash.

## Before a commit

```sh
cargo test
cargo test -p uradio-bus -p bk4829 -p si4732 -p st7789 -p w25q -p keypad -p nmea --all-features
cargo clippy --all-targets -- -D warnings
cargo fw-clippy -- -D warnings           # the radio's build (also --features tx, tx-bench, bench)
cargo fw-reader-clippy -- -D warnings    # the reader
python3 tools/uitest.py --sim auto       # the UI tests on the simulator
```

Start `.github/workflows/ci.yml` and `.github/workflows/lodestone-release.yml` manually with “Run workflow” or `gh workflow run`. Pushes, pull requests, tags and schedules never start those two workflows. The separate landing gate (`tools/lodestone/gate.sh full`) covers every check in `ci.yml`: it calls `just test` and `just lint` with no arguments, and those recipes run the same driver-crate feature tests and the same default-feature `cargo clippy --all-targets -- -D warnings` that `ci.yml` runs directly, alongside the image builds, the size limit, slowcheck, the TX stack gate, the bring-up build and the companion app unit tests. While the repository is private, run the gate on the build host or in a codespace. The jobs in `gate.yml` run only when the repository is public (every job is guarded by `if: ${{ !github.event.repository.private }}` and the workflow triggers on `lodestone/**` and `train/**`). Merge a pull request only after the gate passes on its head commit.

CI on Forgejo (`.forgejo/workflows/release.yml`) runs all of these on a release, then builds, signs and attaches the files.

## Layout

| Path | What |
| --- | --- |
| [`firmware/`](firmware) | The image: start-up and the safe state, the HAL, the board's pins, the tasks |
| [`crates/ferrite-core`](crates/ferrite-core) | Plain logic, tested on the PC: messages, frequencies, the transmit checks, the flash map, the link protocol |
| [`crates/ferrite-ui`](crates/ferrite-ui) | The drawing layer and the widgets screens are made of |
| [`crates/ferrite-app`](crates/ferrite-app) | The screens and the UI state machine, run by the firmware and the simulators; the terminal (`src/term/`) |
| [`crates/ferrite-radio`](crates/ferrite-radio) | The chips' recipes: tuning, modes, squelch, transmit sequences |
| [`crates/ferrite-store`](crates/ferrite-store) | The SPI-flash store, safe against a power cut at any byte |
| [`drivers/`](drivers) | Chip drivers: BK4829, SI4732, ST7789, W25Q, keypad, NMEA |
| [`digimodes/`](digimodes) | AFSK and FX.25, APRS, DSC and their DSP |
| [`reader/`](reader) | The read-only backup reader |
| [`sim/`](sim), [`sim-web/`](sim-web) | The radio on the PC, with the firmware's own code |
| [`tools/`](tools) | Packing and flashing, the size and fast-flash checks, the UI and bench test runners |
| [`assets/`](assets), [`fonts/`](fonts) | The logo and the fonts (OFL, licences beside them) |

## Tasks

Each piece of hardware has one owning task. Others send it commands; owners announce events on one bus (`firmware/src/chan.rs`, types in `ferrite_core::msg`).

| Task | Runs on | Owns |
| --- | --- | --- |
| Input sampler | interrupt, highest | The knob and the keys' sampling |
| DSP | interrupt | The decoders, audio in (ADC1) and out (DAC1) |
| Radio | interrupt | Both BK4829s, the SI4732, the RF path pins, the PA drive |
| UI | thread | The display and what the keys mean; runs the APRS and decoder sides too |
| Storage | thread | SPI flash (writes only inside Ferrite's own ranges) |
| Link | thread | The cable and Bluetooth: the link protocol, the terminal, KISS |
| GPS | thread | The GPS module, position and time |

## Rules worth knowing

- **Fast and slow flash.** Code that runs per sample or per pixel, or from interrupt context, must sit in the zero-wait part of flash (`firmware/memory.x`). `tools/slowcheck.py` fails the build if it doesn't.
- **Generics are copied into every caller.** A generic with a real body is a thin shim over one non-generic function.
- **Never write** calibration (SPI 0x00F000-0x00FFFF), the update area (0x300000 and up) or the MCU's option bytes.
- **The spec is the manual** ([FerriteFW/docs](https://github.com/FerriteFW/docs)). A behaviour change is a numbered rule there, with a test naming it.

## KISS TNC notes (Lodestone)

- The host-testable core is `uaprs::kiss::Tnc` (`digimodes/uaprs/src/kiss.rs`): decoder, parameters, an 8-frame FIFO (`TX_DEPTH`, about 340 bytes a frame), the Return flag and the drop counters. `firmware/src/tasks/aprs.rs` only moves frames between it and the transmit state machine, so the queue's rules are tested on the host (`just test`) without the firmware.
- A frame's 5 s channel wait (`CLEAR_WAIT_MS`) starts when it becomes the head, not when it is queued. `Tnc::take_report` limits drop lines to one per 5 s; `ferrite_app::aprs_live::kiss_drops_text` formats the line for the event log (name "KISS dropped").
- TXTAIL goes through `Frame::txtail_10ms` to `ferrite_core::audio::afsk_tx_tail`; `tail_flags` clamps 3 to 40 flags. Frames the app builds itself use 0, which is 3 flags.
- Return calls `App::kiss_exit`, which is `set_aprs_select(0)` when KISS is on.
- Changing `TX_DEPTH` costs about 340 bytes of RAM per frame in `.bss`; the reader and the link stack need 20 KB left, so check `arm-none-eabi-size` after a change.

## Checks and merge process

For a stack comparison, run `python3 tools/lodestone/analyze_tx_stack.py tx-stack.elf` and `python3 tools/stackcheck.py --nested tx-stack.elf` on the same gate build with `-Z emit-stack-sizes`. The gate takes the largest of three stack depths. It checks the ordinary executor poll, the flash writer alone and a task poll inside a flash wait. Both polls include the deepest of the UI, link, GPS and ticker tasks. The nested poll keeps the writer's frames through `thread_pause` and includes the full UI path, even initial store construction. The gate requires all six error counters to be zero and at least 2,048 bytes free after aligned exception frames.

Each branch gets a quick check and reviews. Ready branches land on `master` together in a merge train, and the full landing gate runs once for the whole batch. Nothing lands without a full GREEN gate on exactly the commit that becomes `master`.

1. **Quick check.** Every new commit on a branch gets a quick check: the RX firmware build with the size limit, `cargo check` and clippy on the crates it touches, and the Companion app tests it changed (it runs in the build image). A new commit cancels the quick check of the one before. A commit that only merges `master` in, and leaves the branch's own changes the same, keeps the earlier commit's quick check and reviews. The quick check never replaces the full gate.
2. **Gate.** `tools/lodestone/gate.sh full` runs every check in the build image: the RX and TX image builds, the size budget, the fast-flash check, the source check, the TX stack gate, the bring-up build, the host tests, the bench terminal golden, lint and the Companion app unit tests. The commit under test goes in `merge-revision.txt`.
3. **Sharding.** The gate can run as two parts at the same time: `gate.sh full --part fw` (the image builds and checks, the TX stack gate, the bring-up build, lint and the Companion app tests) and `gate.sh full --part host` (the host tests and the bench terminal golden). The two parts together check exactly the steps of `full`; `gate.sh --steps full --part fw` lists a part's steps. The verdict is GREEN only when every step of both parts passed on the same commit. The default, `--part all`, runs the whole gate in one container.
4. **Where it runs.** While the repository is private, the quick check and the gate run on the build host or in a codespace. Once it is public, every push to a `lodestone/` or `train/` branch runs `.github/workflows/gate.yml`. The host part is the job `gate-host`. The fw part runs as three slices at once (`images`, `extras`, `companion`, the same steps as `gate.sh full --part fw --slice ...`). The job named `gate-fw` adds those slices up and fails if one is missing, a step other than prep passed in two slices, a required step did not pass, the companion tests report 0 runs, the bench tests report 0 passed, or the doc-test count is missing. A recorded doc-test count of 0 is a pass. That run also serves as the branch's quick check. The workflow's jobs are skipped while the repository is private, and `tools/ci/check_workflow_triggers.py` allows a `push` trigger only in such a workflow. The build host and codespaces stay as overflow.
5. **Review order.** A cheap first-pass review starts with the quick check. The first full review starts once the quick check passes and the cheap review says SHIP. A branch is ready when its quick check passes and every review says SHIP, all on its latest commit.
6. **Merge train.** Ready branches land together. The train takes the merge queue, so `master` cannot move during the run. It merges each branch onto the current `master` in a temporary integration branch, marks each branch's row in the PLAN.md Status table as merged, and runs one full gate on the result. A branch that conflicts with `master` or with an earlier branch in the train leaves the train and goes back to its author. On GREEN, a scan of every added line for personal details and keys runs, and then `master` moves forward to the gated commit. Nothing is force-pushed and no branch is deleted. On RED, the train splits the branches into halves and gates both halves at the same time, and keeps splitting each RED half until it finds the branch that fails on its own. That branch goes back to its author for a fix, and the others land only after a GREEN gate on exactly that set. If the branches fail only together, nothing lands. The gate still checks every step, including the 970,752-byte image limit.

## Lodestone releases

`local-signing/` and `local-scripts/` at the top of a checkout are for that machine only. Git ignores both, and `check.py source` fails if a file in either one is staged.

1. **Bump.** `tools/lodestone/release.sh bump [patch|minor|major]` raises `LODESTONE_VERSION` and the phone app's build number and commits.
2. **Build offline on the build host** (see the `docker build` example at the top of `release.sh`; never on GitHub's minutes): `release-build.sh` writes `dist/lodestone-<version>/` with the firmware images, the phone app, the install tools and `SHA256SUMS`. Without the signing key mounted read-only the app is left out (or built unsigned with `--with-companion`).
3. **Publish.** `tools/lodestone/release.sh publish dist/lodestone-<version>` refuses an unsigned phone app (an `-unsigned.apk` file, or `COMPANION-BUILD.txt` with `signed=no`) instead of publishing it as signed. It copies the version's two `.ffw` files and a `release/SHA256SUMS-<version>` into the committed `release/` folder and commits them (refusing to overwrite a version's files with different bytes), tags `v<version>`, pushes the tag and creates the GitHub release with every dist file. The GitHub release is a **prerelease** by default, while the firmware is not bench-verified; pass `--final` to turn that off. Publishing needs `gh` signed in with write access.

## Licence

[PolyForm Noncommercial 1.0.0](LICENSE.md). Lodestone changes are also offered under that licence; see [NOTICE](NOTICE). Lodestone issues go to this repository, not to Ferrite.
