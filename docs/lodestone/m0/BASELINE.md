# Lodestone M0 baseline: unmodified Ferrite v0.9.8

Measured 2026-11-28 on the unmodified import (Ferrite v0.9.8, commit 54a1c62), in a throwaway Docker container on the build host. Nothing was installed on either host. The container is built from `tools/lodestone/Dockerfile.m0` and runs `tools/lodestone/m0-baseline.sh`:

```
docker build -t lodestone-m0 -f tools/lodestone/Dockerfile.m0 . && docker run --rm -v "$PWD:/work" -w /work lodestone-m0 bash tools/lodestone/m0-baseline.sh
```

The image is Ubuntu 24.04 with build tools, ARM binutils, X11 and Wayland headers for the simulator, rustup and `just` 1.40.0. Ubuntu's own `just` is too old for Ferrite's justfile. Ferrite's `just setup` installs the pinned toolchain (nightly-2026-10-01), cargo-nextest 0.9.151 and the repository `.venv`.

## Results

| Step | Command | Result |
|---|---|---|
| Setup | `just setup` | ok |
| Doctor | `just doctor` | ok (installed versions match the pins) |
| Host tests | `just test` | ok: 2,440 tests run, 2,440 passed (6 slow), 24 skipped; drivers ok; Python tools ok |
| Lint | `just lint` | ok: clippy with warnings as errors on the host crates, the radio build and the reader |
| Firmware build | `cargo fw` | ok (release, thumbv7em-none-eabihf, build-std with optimize_for_size) |
| Size | `arm-none-eabi-size` | see below |
| Simulator | `cargo sim` | ok: 50 screens rendered to `target/sim/` |
| Image | `just image tx` | produced `target/ferrite-tx.btf` (844,800 bytes) and `target/ferrite-tx.ffw` (897,603 bytes), then stopped at a later `git rev-parse` step: root in the container could not read the host-owned checkout. `Dockerfile.m0` now marks `/work` as a safe git directory; the next run should pass this step. |

## Flash and RAM

From `memory.x`: FLASH starts at 0x08003000 with 1012 KiB (1,036,288 bytes), after the stock bootloader; RAM is 96 KiB (98,304 bytes).

| Region | Used | Limit | Free | Used % |
|---|---|---|---|---|
| Flash (text 818,960 + data 708) | 819,668 bytes | 1,036,288 bytes | 216,620 bytes (about 211 KiB) | 79.1% |
| RAM (data 708 + bss 65,552) | 66,260 bytes | 98,304 bytes | 32,044 bytes (about 31 KiB) | 67.4% |

This is the budget every later milestone must fit inside. Codec 2 in the firmware (private builds only, measured first) and a real KISS transmit queue are the two items most likely to press on it.

## Notes

- The returned copy of the run shows `rsync` permission errors on `target/debug/incremental/*.lock`. Those are build-cache lock files the container created as root; they are not results, and every log above came back.
- Logs: `build output, run-20261128-230705-2569436/target/m0/` (setup, doctor, test, lint, fw, size, sim, image, summary).
- Nothing here was run on a radio. These are simulator and build results only.
