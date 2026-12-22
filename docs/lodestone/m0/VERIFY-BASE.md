# Ferrite v0.9.8 (Radtel RT-950 Pro) Base Source Verification

Read-only source verification of this repository (`Cargo.toml:7-8`, workspace version `0.9.8`, upstream commit `54a1c62` per `docs/lodestone/PLAN.md:3`). Every claim cites `path:line` relative to the repository root; gaps and unsupported features are stated plainly.

---

## 1. Supported Board and Board-Revision Checks

### 1.1 Hardware Inventory and Pinout Assumptions

* **Target & MCU:** Radtel RT-950 Pro (`firmware/Cargo.toml:8`), Artery **AT32F403AVGT7** (`EXPECTED_PID = 0x7005_0344`, `crates/ferrite-core/src/chipid.rs:4,9`), ARM Cortex-M4F `thumbv7em-none-eabihf` (`.cargo/config.toml:10-11`). No RTC is present (`firmware/src/tasks/gps.rs:399-400`).
* **Internal memory (`firmware/memory.x:1-8`, `crates/ferrite-core/src/memmap.rs:12-16`):** **1024 KB** internal flash (`0x0800_0000..0x0810_0000`, first 256 KB zero-wait `0x0800_0000..0x0804_0000`) and **96 KB** SRAM (`0x2000_0000..0x2001_8000`, assuming `EOPB0 = 1`).
* **Clocking:** External 8 MHz crystal `HEXT` (`crates/ferrite-core/src/clocktree.rs:10-11`, `firmware/src/hal/clock.rs:1-3`): `NORMAL` PLL x15 = **120 MHz** (`firmware/src/hal/clock.rs:35`), `LOW` PLL x3 = **24 MHz** (`clock.rs:36-37`), `TOP` PLL x30 = **240 MHz** for SGP4 pass prediction (`clock.rs:38-40`), plus compile-time `clock-*` bench options (`firmware/Cargo.toml:48-53`). HICK (48 MHz) is used only during PLL reconfiguration in `clock::init()`, then disabled (`firmware/src/hal/clock.rs:135-163`). Watchdog uses LICK (~40 kHz) `/64` reload `0xFFF` (~6.5 s nominal, `firmware/src/hal/wdt.rs:1-27`).
* **RF Transceivers (2x Beken BK4829, 26 MHz crystal):** Bit-banged 3-wire bus `BK_SCK = PE10`, `BK_SDA = PE11`, `BK_CS = [PE8, PE15]` (`firmware/src/board.rs:23-25`, `drivers/bk4829/src/wire.rs:1-4`, `drivers/bk4829/src/lib.rs:280-281`).
  * **BK4829 #0 (`PE8`):** VHF (`64-200 MHz`) and 200 MHz (`200-300 MHz`) (`crates/ferrite-core/src/freq.rs:18-27,34`, `crates/ferrite-core/src/path.rs:42-50,78-86`).
  * **BK4829 #1 (`PE15`):** UHF (`400+ MHz`), 300 MHz (`300-400 MHz`), and HF (`18-64 MHz`) through the energised band relay (`crates/ferrite-core/src/path.rs:42-50,78-86`). Combined BK4829 receive ranges: 18-630 MHz and 756-1300 MHz (`freq.rs:34`).
* **Broadcast / HF Receiver (1x SI4732):** Bit-banged I2C at 7-bit address `0x11` on `SI_SCL = PB6`, `SI_SDA = PB7`, reset `SI_RST = PA6` (active-low), antenna mux `SI_IN = [PA7, PC5]` (FM `0/0`, AM/SW/SSB `1/1`, back to BK4829 `1/0`; `firmware/src/board.rs:54-61,100-103,164`, `drivers/si4732/src/lib.rs:22-23`, `firmware/src/tasks/radio/mod.rs:623-629`). Receives 64-108 MHz FM (RDS), AM/LW/MW/SW (<18 MHz), and SSB/CW up to 30 MHz with owner-supplied patch (`drivers/si4732/src/lib.rs:325-332`, `firmware/src/tasks/radio/hf.rs:32-33,49-50`).
* **RF Path Selects, PA Drive, and Band Relay (`firmware/src/board.rs:11-22`):** `PB0` (VHF RX), `PB1` (VHF TX), `PE12` (UHF RX), `PE7` (UHF TX), `PE13` (HF RX), `PE14` (HF TX), `PA5` (PA drive / APC, GPIO low off -> DAC2 `DAC_DHR8R2` analog output in `tx` builds, `firmware/src/hal/pa.rs:1-29`), and `PC4` (Omron G6K band relay for `< 64 MHz` HF path).
* **Display & Backlight (ST7789V 240x320 RGB565 IPS):** 8-bit 8080 parallel bus `PD8-PD15` data, `PD0` WR, `PD1` CS, `PD2` RST, `PD3` DC, `MADCTL = 0xC0`, `INVON` (`firmware/src/board.rs:68-73`, `drivers/st7789/src/lib.rs:3-5,76-98`). Backlights: `PC6` (TMR8 CH1 PWM), `PB3` (TMR2 CH2 PWM after disabling JTAG, `firmware/src/board.rs:79-83`, `firmware/src/hal/gpio.rs:95-98`). LEDs: `PC13` red, `PC14` green (`board.rs:76-77,84`).
* **External SPI NOR Flash (W25Q / Zbit ZB25VQ32D 4 MB):** SPI2 Mode 3 (<=15 MHz) on `PB13` SCK, `PB14` MISO, `PB15` MOSI, `PB12` CS (`firmware/src/board.rs:51-52`, `firmware/src/store.rs:50-58`, `drivers/w25q/src/lib.rs:3`).
* **GPS (ATGM336H), BLE (BT513), Cable (UART4), Keypad, Audio, Power:**
  * GPS: USART3 (`PB10` TX, `PB11` RX) at 9600 baud, `GPS_PWR_N = PA8` active-low (`firmware/src/board.rs:63-64,166`, `firmware/src/hal/uart.rs:4,28`); `PB10` held low during TX (`firmware/src/tasks/gps.rs:57-64,236-242`).
  * BLE: BT513 on USART1 (`PA9` TX, `PA10` RX) at 9600 resting / 115200 fast baud, `BT_PWR = PB9` active-high (`firmware/src/board.rs:63-66,167`, `firmware/src/tasks/link.rs:1,160-174`).
  * Cable: UART4 (`PC10` TX, `PC11` RX) at 115200 default (`firmware/src/hal/uart.rs:5,29`); `PC10` held high as speaker-mic bias when `ACC_DET` (`PC15`) is low (`firmware/src/board.rs:137-139`, `firmware/src/tasks/link.rs:146-158`).
  * Keypad & rotary encoder: 4x4 matrix `KEY_DRIVE = [PC0..PC3]` / `KEY_SENSE = [PD7..PD4]`, direct `PE5` (PF1), `PA12` (PF2), PTTs `PE3`/`PE2`/`PE6` (active-low pull-up), encoder `PB4`/`PB5` (`firmware/src/board.rs:86-98`).
  * Audio/Power: `PB8` (`AMP_EN[0]`), `PE4` (`AMP_EN[1]`), `PA15` (`REPEAT_AUDIO`), `PC12` (`MIC_INJECT`), `PC9` (`PC9_AUDIO`, kept low; role unknown in source), `PC15` (`ACC_DET`), `PE1` (`ACC_ROUTE`), ADC1 ch0/1/2 (`PA0` VOX, `PA1` battery, `PA2` RX audio), DAC1 ch1 (`PA4`), `POWER_HOLD = PA11`, `POWER_SW = PE0` (`firmware/src/board.rs:28-49`).

### 1.2 Board-Revision Checks and Probe Mismatch Behavior

* **Board-revision or GPIO-strapping checks: NOT supported.** No hardware revision pins, strapping checks, or per-revision pin tables exist anywhere in `firmware/`, `crates/`, `drivers/`, `reader/`, or `restorer/`. "V1" and "V2" are mentioned only in comments noting V2 erased MCU markings (`firmware/src/hal/sys.rs:34`, `crates/ferrite-core/src/chipid.rs:1-4`). The pinout in `firmware/src/board.rs` is fixed at compile time.
* **Probes and mismatch / missing-chip behavior:**
  * **AT32 `DEBUG_IDCODE` (`0xE004_2000`):** Probed at boot (`firmware/src/main.rs:230`, `firmware/src/tasks/ui.rs:321,598`) against `EXPECTED_PID = 0x7005_0344`. Mismatch allows receive, pauses the boot screen until a key press (`CHECK_MCU`, `ui.rs:465-469`), shows `Unknown <HEX>` in About (`crates/ferrite-app/src/screens/info.rs:121-131`), and in `tx` builds locks TX globally (`txcal::gate()` returns `Err(Fault::Mcu)`, `crates/ferrite-core/src/txcal.rs:72-75`).
  * **`DEV_FLASH_KB`, `SCB_CPUID`, Option bytes:** Defined in `firmware/src/hal/sys.rs:25-27,40-47` (`flash_kb()`, `cpuid()`, `options()`), **never called in `firmware/`** (`flash_kb()` is only called in `reader/src/main.rs:300,460`). 1024 KB flash / 96 KB SRAM is assumed statically.
  * **HEXT & PLL (`firmware/src/hal/clock.rs:95,108-120,145-152`):** Bounded poll failure calls `panic!()` -> immediate abort trap -> `HardFault` -> `board::fault_at()` (safe state + up to 3 reboots, then `board::stop()`, `firmware/src/main.rs:200-214`, `firmware/src/board.rs:189-233`, `firmware/src/restart.rs:12,44-71`).
  * **BK4829 #0 and #1 (`REG_00`):** Probed via `ThreeWire::detect()` for exact `0x4829` (`firmware/src/tasks/radio/mod.rs:778-791`, `drivers/bk4829/src/wire.rs:35,134-145`). Missing chip fails `CHECK_BK0`/`CHECK_BK1` (boot pause, `ui.rs:465-469`); firmware continues, refuses TX on missing chip (`Refusal::Locked`, `firmware/src/tasks/radio/tx.rs:69,174-176`). Fast SPI timing falls back to 5 us half-period if 8 ID reads fail (`radio/mod.rs:792-800`).
  * **SI4732 (`POWER_UP` + `GET_REV`):** Probed in `si_probe()` (`firmware/src/tasks/radio/mod.rs:633-665,966-967`); checks I2C ACK/CTS (500 ms), **does NOT check `part == 32`**. Failure fails `CHECK_SI` (`ui.rs:465-469`) and mutes FM/SI-HF (`radio/hf.rs:64-72`). (`info.rs:94-95` maps `t.si4732 == false` to `None` / "Not run" on Self-test.)
  * **W25Q SPI Flash (`JEDEC_ID 0x9F`):** Checked for capacity byte `0x10..=0x19` (`drivers/w25q/src/lib.rs:74-78`, `ferrite_core::chipid::flash_bytes()` checks `0x10..=0x18`, `chipid.rs:43-46`), **not** requiring a specific manufacturer/device byte; Winbond (`0xEF`) and Zbit (`0x5E`) enable Erase/Program Suspend (`firmware/src/store.rs:53-59,219-249`). Failure sets `Mounted::Failed` (RAM defaults only, nothing saved, `ui.rs:351-358,530`), RX uses `SqCal::DEFAULT` (`ui.rs:194`), and TX locks (`ui.rs:199,360`).
  * **ST7789, GPS, BT513, Keypad:** **No ID or presence probe in source**; assumed present (`firmware/src/bus.rs:178-245`, `firmware/src/tasks/gps.rs`, `firmware/src/tasks/link.rs`, `firmware/src/tasks/input.rs:84-93`).

---

## 2. Flash Map and Protected Regions

### 2.1 Internal MCU Flash (`0x0800_0000..0x0810_0000`, 1024 KB) and SRAM (96 KB)

* **Internal Flash (`firmware/memory.x:1-201`):**
  * `0x0800_0000..0x0800_3000` (12 KB): **Stock bootloader**, never modified by Ferrite (`memory.x:1`).
  * `0x0800_3000..0x0800_31C0` (448 B): `.vector_table` (`memory.x:18`, `firmware/src/main.rs:95-115`).
  * `0x0800_31C0..0x0800_33E0`: `.fast_gap1` (`u64_div_rem`, `memory.x:18-26,43`).
  * `0x0800_33E0..0x0800_33F0` (offset `0x3E0`): `.model_tag` = `b"RT-950      \0\0\0\0"` (`memory.x:11,27-30`, `main.rs:63-67`).
  * `0x0800_33F0..0x0800_37E0`: `.fast_gap2` (`memmove`, `memcpy`, `memory.x:31-36,44`).
  * `0x0800_37E0..0x0800_37F0` (offset `0x7E0`): `.model_tag_boot` = `b"RT-950      \0\0\0\0"`, checked by stock bootloader (`memory.x:11-13,37-40`, `main.rs:69-74`, `tools/btf.py:44-48`).
  * `0x0800_3800..__efast_ui`: **Fast zero-wait flash** (`<= 212 KB` budget inside the `256 KB` zero-wait window ending `0x0804_0000`, `memory.x:46-50,194-199`): vectors, executors, time driver, Radio/DSP/Input/Storage/Link tasks, drivers, per-pixel UI (`.fast_ui`).
  * `__sslow_rodata..__eslow_text` (contiguous after `.fast_ui` up to `0x0810_0000`): **Slow flash** (`.slow_rodata` fonts/logos/constants, `.slow_text` `ferrite_app`/`ferrite_ui`/`ferrite_store`/UI/APRS/GPS/sat, `.data` init image; asserts `.slow_text > 32K`, `memory.x:66,100-181,201`).
  * **Optional flasher-bundled SSB patch (`FERRSSB1`):** Placed on next 1 KB boundary after `.data` init image; scanned up to 4 boundaries at boot and copied to SPI `SSB_PATCH` (`firmware/src/tasks/ui.rs:495-520,1539-1558`, `crates/ferrite-core/src/ssb.rs:1-49`).
  * **Factory data in app MCU flash space (overwritten when flashing Ferrite; saved/restored on return to stock):** Stock menu icons `0x0808_0000..0x080A_76C0` (161,472 B) and stock marker `0x080F_0000` (`UV85`/`BJ90`, `tools/btf.py:33-43,119-149`, `tools/flash.py:27-32,159-178`). `reader` and `restorer` keep `FLASH` length `948K` (`0x0800_3000..0x080F_0000`) and `__eslow_rodata <= 0x0804_0000` (`reader/memory.x:6,39`, `restorer/memory.x:6,39`).
  * **`tools/slowcheck.py`:** Executed by `tools/mkbtf.sh:53-57` on `ferrite` ELF; verifies fast-flash budget and static reachability from interrupts/handlers/Radio/DSP/Input tasks against `.slow_text` and `.slow_rodata` allow-lists (`tools/slowcheck.py:26-52,98-266`).
* **SRAM (`0x2000_0000..0x2001_8000`, 96 KB, `firmware/memory.x:8`):** `.data`, `.bss`, `.uninit` (`.uninit.RESTART` 16-byte checksummed `[u32; 4]` crash counter `MAGIC = 0xFE77_1E5A`, `firmware/src/restart.rs:10-42`), and shared MSP stack (`0x5A5A_5A5A` painted by `paint_stack()` to measure peak usage, `firmware/src/hal/sys.rs:85-121`, `firmware/src/main.rs:232`).

### 2.2 Stock Bootloader, `.BTF`/`.ffw` Formats, and Calibration / Option Bytes

* **Stock bootloader & `.BTF`/`.ffw`:** At power-on, bootloader (`0x0800_0000..0x0800_2FFF`) probes UART4 for ~200 ms (`CMD_PROBE = 0x42`, or PF1+PF2 held, `tools/flash.py:34-45,57-74`), uses external SPI `BOOT_FONTS` (`0x0E_0000..0x15_D000`), and flashes from SPI `UPDATE_AREA` (`0x30_0000..0x40_0000`) when magic `0xA55A` is present (`crates/ferrite-core/src/layout.rs:68-72,87-88`, `tools/flash.py:22-25`). `.BTF` holds `0x000..0x3FF` plain, `0x400..0x7FF` 1 KB key block (all zero in Ferrite), `0x800+` body (`app <= 1012 KB`, `BTF_MAX = 0xFD400`, `tools/btf.py:9-50`). `.ffw` is an uncompressed zip (`manifest.json`, optional `manifest.minisig`, `firmware.btf`, `spi/*` parts; `tools/ffw.py:10-54,236-345`).
* **4 SPI Parts (`crates/ferrite-core/src/part.rs:36-47`, 32-byte header with build ID & CRC-32):** `TEXT` (`FTXT`, `0x09_0000..0x0A_0000`), `LOGO` (`FLGO`, `0x24_0000..0x24_8000`), `TERM` (`FVTP`, `0x24_8000..0x25_0000`), `DICT` (`FDIC`, `0x0B_0000..0x0C_0000`). UI bitmap fonts sit in MCU `.slow_rodata` (`tools/mkassets.py:1,48-60`), not SPI `FONTS`.
* **Calibration Storage (`0x00_F000..0x01_0000`, 4 KB, `crates/ferrite-core/src/layout.rs:39-41`):**
  * **Read-only (`firmware/src/tasks/ui.rs:187-241,353-366`):** Boot verifies non-all-`0xFF`/non-all-`0x00` and computes CRC-32 across all 4 KB (`CAL-7`) against `LAYOUT_HEADER + 6` or `accept_cal()` appended CRCs at `LAYOUT_HEADER + 0x100..0x1000` (`CAL-20`, `crates/ferrite-store/src/store.rs:543-609`). Reads `0x250` bytes (`SqCal` RX offsets/squelch/noise/trim + `TxCal` PA curves/battery gauge/tone dev/trim/TX windows, `crates/ferrite-core/src/sqcal.rs:10-66`, `crates/ferrite-core/src/txcal.rs:9-28,166-225,349-359`).
  * **Never written:** Excluded from `layout::WRITABLE` and refused by `Chip`, `restorer`, `DATA_WRITE`, `STOCK_RESTORE`, `FlashStore::format()`, and `tools/ffw.py`. No block-erase opcode exists (`drivers/w25q/src/lib.rs:20-31`, `firmware/src/store.rs:30-37`).
* **MCU Option Bytes (USD) & Internal Flash Writes:** **Never written.** `crates/ferrite-checks/tests/rules.rs:46-74` (`no_mcu_flash_writes`) fails the test suite if any `.rs` file in `firmware/src` or `crates` references MCU flash unlock keys (`0x4567_0123`, `0xCDEF_89AB`) or flash/USD write registers (`0x4002_2004/08/10/14/44/50/54`), or defines `write_flash`/`program` in `firmware/src`. Read-only `sys::options()` (`firmware/src/hal/sys.rs:45-47`) is unused; `bench` `:mem32` only permits reads (`crates/ferrite-core/src/memmap.rs:15,30,49-65`).

### 2.3 External SPI Flash (W25Q, 4 MB = 1,024 x 4 KB Sectors, Layout v3)

Defined in `crates/ferrite-core/src/layout.rs:16-141,183-208`:

| Range | Size | Name (`layout.rs`) | Owner | Writable | Notes |
| --- | --- | --- | --- | --- | --- |
| `0x00_0000..0x00_1000` | 4 KB | `LAYOUT_HEADER` | Ferrite store | Yes (blocked to raw `DATA_WRITE`/`.ffw`) | `"FRRT"`, layout 3, cal CRC (`layout.rs:19`) |
| `0x00_1000..0x00_3000` | 8 KB | `SETTINGS` | Ferrite store | Yes | Settings + slot state A/B (`layout.rs:21`) |
| `0x00_3000..0x00_4000` | 4 KB | `TRIMS` | Ferrite store | Yes | Planned/user trims (`layout.rs:23`) |
| `0x00_4000..0x00_5000` | 4 KB | `PRESETS` | Ferrite store | Yes | 16 range presets + DTMF (`layout.rs:25`) |
| `0x00_5000..0x00_6000` | 4 KB | `HF_STATE` | Ferrite planned | Yes | Planned (`HfMem` is in `SETTINGS`, `layout.rs:27`) |
| `0x00_6000..0x00_8000` | 8 KB | `SATELLITES` | Ferrite store | Yes | 32 sats + logs (`layout.rs:30`) |
| `0x00_8000..0x00_C000` | 16 KB | `SSB_PATCH` | Owner stock | Yes (untouched by `format()`) | `SSB1` + SI4732 SSB patch (`layout.rs:32`) |
| `0x00_C000..0x00_E000` | 8 KB | `CONFIG_FREE` | Free | Yes | Reserved (`layout.rs:34`) |
| `0x00_E000..0x00_F000` | 4 KB | `MIGRATE_MARK` | Ferrite store | Yes (blocked to raw `DATA_WRITE`/`.ffw`) | Console migration marker (`layout.rs:38`) |
| **`0x00_F000..0x01_0000`** | **4 KB** | **`CALIBRATION`** | **Factory (stock)** | **NO (Protected)** | **Factory cal; read-only (`layout.rs:41,102-103`)** |
| `0x01_0000..0x05_0000` | 256 KB | `CHANNELS` | Ferrite store | Yes | 4,000 channels (`V2_HEADER` at `0x02_C000`, `layout.rs:43,92`) |
| `0x05_0000..0x05_5000` | 20 KB | `ZONES` | Ferrite store | Yes | 512 zones (`layout.rs:45`) |
| `0x05_5000..0x05_8000` | 12 KB | `APRS` | Ferrite store | Yes | APRS config & quick msgs A/B (`layout.rs:47`) |
| `0x05_8000..0x06_0000` | 32 KB | `CONTACTS` | Ferrite store | Yes | 1,016 APRS contacts (`layout.rs:49`) |
| `0x06_0000..0x07_0000` | 64 KB | `HEARD` | Ferrite store | Yes | 496-entry APRS heard ring (`layout.rs:52`) |
| `0x07_0000..0x08_0000` | 64 KB | `MESSAGES` | Ferrite store | Yes | 496-entry APRS msg ring (`layout.rs:54`) |
| `0x08_0000..0x09_0000` | 64 KB | `WAYPOINTS` | Ferrite store | Yes | 2,032 GPS waypoints (`layout.rs:56`) |
| `0x09_0000..0x0A_0000` | 64 KB | `TEXT_PACK` | Ferrite part | Yes (`.ffw`) | `FTXT` English text (`layout.rs:58`) |
| `0x0A_0000..0x0B_0000` | 64 KB | `MAILBOX` | Ferrite planned | Yes | Held for packet mailbox (`layout.rs:60`) |
| `0x0B_0000..0x0C_0000` | 64 KB | `DICTIONARY` | Ferrite part | Yes (`.ffw`) | `FDIC` predictive words (`layout.rs:62`) |
| `0x0C_0000..0x0E_0000` | 128 KB | `FREE` | Free | Yes | Reserved; the ACARS airline table that sat in its first 32 KB left with the decoder (slice 24) |
| **`0x0E_0000..0x15_D000`** | **500 KB** | **`BOOT_FONTS`** | **Stock bootloader** | **NO (Protected)** | **Bootloader GB2312/ASCII fonts (`layout.rs:68-72,102-103`)** |
| `0x15_D000..0x21_0000` | 716 KB | `SSTV` | Ferrite store | Yes | 4 SSTV picture slots x 41 sectors (`layout.rs:74`) |
| `0x21_0000..0x24_0000` | 192 KB | `LANGUAGES` | Ferrite planned | Yes (`.ffw`) | Language packs (`layout.rs:76`) |
| `0x24_0000..0x28_0000` | 256 KB | `SCREENS` | Ferrite parts/planned | Yes (`.ffw`) | `FLGO` (`0x24_0000`), `FVTP` (`0x24_8000`, `layout.rs:78`) |
| `0x28_0000..0x2C_0000` | 256 KB | `FONTS` | Ferrite planned | Yes (`.ffw`) | Larger fonts (`layout.rs:80`) |
| `0x2C_0000..0x2E_0000` | 128 KB | `EVENT_LOG` | Ferrite store | Yes | 992-entry event ring (`layout.rs:82`) |
| `0x2E_0000..0x30_0000` | 128 KB | `SCRATCH_RING` | Ferrite store | Yes | 32-sector atomic rewrite ring (`layout.rs:86`) |
| **`0x30_0000..0x40_0000`** | **1024 KB** | **`UPDATE_AREA`** | **Stock bootloader** | **NO (Protected)** | **OTA/BLE staging (`0xA55A`); never written (`layout.rs:88,102-103`)** |

### 2.4 Write Protection Guards (Defense in Depth)

1. **`drivers/w25q` (`drivers/w25q/src/lib.rs:11-35,128-213`):** `write` feature off by default; `reader` asserts `assert!(!w25q::WRITES)` (`reader/src/flash.rs:11`). Note: `firmware` and `restorer` enable `w25q/write` only to probe JEDEC ID and then release the SPI peripheral (`firmware/src/store.rs:227-240`), enforcing ranges at the `Chip` / `ferrite_radio::flash` layer instead.
2. **`ferrite_radio::flash` + `Chip` / `Restorer` (`crates/ferrite-radio/src/flash.rs:11-24`, `firmware/src/store.rs:64-67,116-120,173-186`, `restorer/src/nor.rs:19,110-122`):** `program_ok(WRITE_OK, addr, len)` and `erase_ok(WRITE_OK, addr)` validate overflow-free containment in `WRITABLE` (empty `&[]` in `bringup`), 256 B page boundary, and 4 KB sector alignment before `WRITE_ENABLE`/`PAGE_PROGRAM`/`SECTOR_ERASE`. Only 4 KB `SECTOR_ERASE (0x20)` exists (`store.rs:32`).
3. **`crates/ferrite-store` (`io.rs:162-194`, `scratch.rs:65-80`, `store.rs:341-349,509-538,620-629`):** Read-back verify after every program/erase; `scratch::recover()` allows only the 11 store data regions; `format()` skips `CALIBRATION`, `SSB_PATCH`, `BOOT_FONTS`, `UPDATE_AREA`, and SPI parts; `SimFlash` panics on protected writes (`sim.rs:119-124`).
4. **Link & Restore handlers (`crates/ferrite-app/src/link.rs:550,1324-1360`, `crates/ferrite-core/src/link.rs:263-266`, `crates/ferrite-core/src/restore.rs:66-87`):** `DATA_WRITE` is cable-only and additionally blocks `LAYOUT_HEADER` and `MIGRATE_MARK`; `STOCK_RESTORE` enforces `restore::allowed(WRITE_OK, addr, len)`.
5. **Host tools (`tools/ffw.py:41-51,65-80`, `tools/flash.py:181-202`):** Refuse `.ffw` parts outside the 5 `PART_REGIONS` or overlapping `CALIBRATION`/`UPDATE_AREA`/`LAYOUT_HEADER`/`MIGRATE_MARK`; refuse Ferrite flash without a valid whole-chip backup containing non-blank calibration and no pending `0xA55A` update.

---

## 3. Packet Modem and KISS

### 3.1 1200-Baud Bell 202 AFSK & FX.25 Modem (`digimodes/uafsk/`, `digimodes/ufx25/`)

* **Present? YES (RX and TX).** Pure integer, `no_std`, zero-allocation 1200/2200 Hz Bell 202 AFSK modem.
* **Audio path & sample rates:** RX ADC1 CH2 (`PA2`) @ **48 kHz** (TMR4 CH4 + DMA1 CH1, `BLOCK_IN = 384`, `crates/ferrite-core/src/audio.rs:16,35`, `firmware/src/hal/audio.rs:117-147`) -> DC removal + 31-tap Kaiser LPF -> decimated 2:1 to **24 kHz** (`audio.rs:18,40-113`). TX DAC1 (`PA4`) @ **48 kHz** (TMR6 + DMA2 CH3, `BLOCK_DAC = 128`, `hal/audio.rs:194-231`) with `PC12` (`MIC_INJECT`) high, BK4829 `Filters::Data` (`REG_2B[2:0] = 100`, MIC AGC & ALC off, `crates/ferrite-core/src/txfilters.rs:13-15,37-39`), 3 AFSK deviation levels (`AFSK_AMPS = [3_250, 3_900, 4_550]`, `audio.rs:27-30`).
* **RX demodulator (`digimodes/uafsk/src/fsk.rs`, `demod.rs`, `hdlc.rs`):** `uafsk::Demodulator<3, 1>` at 24 kHz (`crates/ferrite-core/src/decoders.rs:7,69-71`): 2x cascaded 1200 Hz HPF (`fsk.rs:51,222`), 1.4-bit (28-sample) sliding I/Q correlators at 1200/2200 Hz (`fsk.rs:46,206,239-266`), peak/valley AGC (`fsk.rs:79-116`), **3 slicers** (`GAINS = [256, 171, 383]` = 0, -3.5, +3.5 dB, `fsk.rs:49,271-276`), per-slicer DPLL (`17/20` pull, `fsk.rs:278-304`), NRZI decode, HDLC bit-destuffing (`0x7E` flags, >= 7 ones = abort, `hdlc.rs:169-182`), CRC-16/X.25 (`CRC16_X25_GOOD = 0xF0B8`, `digimodes/udsp/src/crc.rs:3-22`), FCS dedup, and `k = 3` soft-decision bit-flip repair checked against `ax25_addresses_ok` (`hdlc.rs:104-157,233-248`). `Fsk::busy()` DCD (`fsk.rs:131-153`) is diagnostic-only (`firmware/src/tasks/dsp.rs:377-385`), **not** used for CSMA.
* **TX modulator (`digimodes/uafsk/src/modulate.rs:51-93`, `hdlc.rs:296-348`):** Phase-continuous 48 kHz DDS sine switching between 1200/2200 Hz with NRZI encoding and HDLC bit stuffing.
* **FX.25 FEC (`digimodes/ufx25/`):** Wired on **both RX and TX**:
  * **RX:** Always active (`fx25: true`, `fsk.rs:74`); 1 `Hunter` per slicer (<= 8 tag bit errors across all 11 FX.25 Table 1 64-bit Gold tags) collects up to 264 B RS block, decoded via Berlekamp-Massey + Chien + Forney in the APRS task (`firmware/src/tasks/dsp.rs:351-355`, `firmware/src/tasks/aprs.rs:156-172`).
  * **TX:** `MENU 0 5 9 5` selects RS check bytes `0 / 16 (default) / 32 / 64` (`crates/ferrite-app/src/aprs.rs:156-158`), automatically bypassed for digipeats (`aprs.rs:278-280`) and **all KISS TX** (`fx25: 0`, `firmware/src/tasks/aprs.rs:85`).

### 3.2 Arbitrary AX.25 vs. APRS UI-Only, KISS TNC, and Connected Mode

| Layer | Arbitrary AX.25? | Details & Citations |
| --- | --- | --- |
| **Modem / HDLC / FX.25** | **Yes (15..=328 B w/o FCS)** | `Deframer` (`hdlc.rs:10-12,208-218`), `ufx25::rx::deframe` (`ufx25/src/rx.rs:337`), and `Modulator`/`Framer` do not inspect control or PID bytes. (Soft-bit *repair* requires valid shifted ASCII AX.25 callsign headers, `hdlc.rs:233-248`.) |
| **KISS TNC (`aprs.rs`)** | **Yes (15..=328 B w/o FCS)** | RX encodes every valid frame via `kiss::encode` before `AprsLive::receive` (`firmware/src/tasks/aprs.rs:142-187`). TX passes raw Command 0 payloads `(15..=328)` straight to `AFSK_TX` (`aprs.rs:83-90`). |
| **APRS stack (`uaprs::ax25`)** | **NO (UI `0x03`/`0xF0` only)** | `Frame::parse` rejects `[control, pid] != [0x03, 0xF0]` (`digimodes/uaprs/src/ax25.rs:142-164`); `Frame::write` hardcodes `0x03, 0xF0` (`ax25.rs:206-207`). |

* **KISS protocol & limitations (`digimodes/uaprs/src/kiss.rs:4-175`, `firmware/src/tasks/aprs.rs:58-91,260-300`):**
  * Supports `FEND = 0xC0`, `FESC = 0xDB`, `TFEND = 0xDC`, `TFESC = 0xDD`; port 0 only (`r.for_single_port()`, `aprs.rs:78-80`).
  * Commands handled: `0x00 DATA` (plain AX.25, `fx25: 0`), `0x01 TXDELAY` (default overridden to 300 ms, `aprs.rs:39,71`), `0x02 P` (default 63), `0x03 SLOTTIME` (default 100 ms).
  * **Ignored commands:** `0x04 TXTAIL` (parsed, ignored on TX; postamble hardcoded to 3 flags in `crates/ferrite-core/src/audio.rs:139`), `0x05 FULLDUPLEX` (half-duplex forced, `kiss.rs:188-194`), `0x06 SETHARDWARE`, and `0xFF RETURN` (`aprs.rs:81-90` only matches `Command::Data`; host cannot exit KISS via `0xFF`).
  * **Queue limit:** `kiss_q: Option<Frame>` has **depth 1 frame**; extra back-to-back KISS frames are dropped silently (`aprs.rs:60,84`). Frames also drop if slot C carrier stays busy for `5000 ms` (`aprs.rs:283-288`) or `transmit::data_key` refuses (`aprs.rs:294-298`).
  * **KISS transports:** **Programming cable** (UART4, `0 5 8 = 0`, default 115200 baud) and **Bluetooth BLE** (BT513 USART1, `0 5 8 = 1`, `0 9 2 1 = On`; `crates/ferrite-app/src/settings.rs:466-478`, `crates/ferrite-app/src/ports.rs:200-206`, `firmware/src/tasks/aprs.rs:176-186`). An outdated comment at `aprs.rs:17` mentions "waits for roadmap 3d", but Bluetooth KISS routing is active in code. **Simulator (`sim/`):** **Not a working KISS TNC**; `sim/src/simcore.rs:884-886` only captures `To::Kiss` bytes into a 4 KB test buffer without modulation/RF loop.
* **Connected-mode AX.25 (I, S, U frames):** **External KISS passthrough only.** There is **no** on-radio AX.25 Layer 2 state machine (no SABM/UA/RR/RNR/REJ/DISC/DM/I-frames) and **no** packet mailbox engine (`crates/ferrite-core/src/layout.rs:60` reserves `MAILBOX`, `crates/ferrite-app/src/screens/info.rs:307-320` is a static placeholder).

---

## 4. BLE

### 4.1 BLE Chip, Pins, Baud Rate, and GATT Profile

* **Chip & wiring:** External **BT513** transparent UART-to-BLE bridge advertising as `"walkie-talkie"` (`firmware/src/tasks/link.rs:1`, `crates/ferrite-core/src/link.rs:780`, `tools/ferrite_link.py:37`, `tools/webble/index.html:144`). Connected to **USART1** (`PA9` TX, `PA10` RX; 512 B ISR RX ring inserting `LOST = 0x18` on overrun, `firmware/src/board.rs:63`, `firmware/src/hal/uart.rs:3,27,34-49,314-334`) with power enable **`PB9 = BT_PWR`** (active-high, 20 ms power-up settle, forced off in Low Power Mode, reasserted high after every TX; `board.rs:65-66,167`, `firmware/src/tasks/link.rs:36,231-243`, `crates/ferrite-radio/src/bt.rs:9-28`). `PB9` shares TMR4 CH4 (internal ADC trigger), so it must remain plain GPIO output (`firmware/src/hal/audio.rs:7-9`).
* **Missing control/status signals:** **None present.** No connect-status pin, no AT-mode pin, no reset pin, and no RTS/CTS flow control (`firmware/src/board.rs:63-66`, `crates/ferrite-app/src/ports.rs:18-20`). Disconnects are inferred after 120 s of silence (`BT_IDLE_MS = 120_000`, `ports.rs:31,242-248`).
* **No BLE stack & no AT setup in firmware:** `firmware/Cargo.toml:55-77` has no BLE stack. The MCU **never configures the BT513** (`firmware/src/tasks/link.rs:161-162`); only `bench` terminal `bt <query>` sends read-only `AT`/`AT+HELP`/`AT+WORD?` queries (`crates/ferrite-core/src/msg.rs:819-837`, `firmware/src/tasks/ui.rs:907-929`).
* **Baud rates & pacing (`LINK-36`):** Boots at **9600 8N1**, optionally upgrades via `BAUD 115200` + 3 s `HELLO` probation, auto-swaps between 9600/115200 on framing error (`BT_SWAP_MS = 300 ms`, `crates/ferrite-core/src/link.rs:780-804`, `firmware/src/tasks/link.rs:28-33,160-174,314-340`). Firmware TX bursts are paced by `BtPacer` to avoid overflowing the BT513 (`20 B / 50 ms` @ 9600; `160 B / 100 ms` @ 115200, `link.rs:818-828`).
* **GATT services/characteristics (provided by stock BT513; assumed in `tools/`, not defined in `firmware/`/`crates/`/`sim/`):**
  * Service **`0xFFE0`** (`0000ffe0-0000-1000-8000-00805f9b34fb`, `tools/webble/index.html:288,687`, `tools/linktest/index.html:111-114`).
  * Data characteristic **`0xFFE1`** (`0000ffe1-0000-1000-8000-00805f9b34fb`): **write without response** (fallback write with response) + **notify** (`tools/ferrite_link.py:38-39,169,208,234`, `tools/webble/index.html:687-711`).
  * Module control characteristic **`0xFF31`** (`0000ff31-0000-1000-8000-00805f9b34fb`): `tools/ferrite_link.py:170,248-259,1486-1506` writes 20 bytes (`0x3F 0x3F 0x3F 0x3F 0x02` + 15 random bytes, with response) for the optional 115200 speed unlock (`webble/index.html:25` never uses `FF31`; `linktest/index.html:111-117` also notes `0xFFE2`/`0xFF32` KDH UUIDs). `sim/` models BLE only as raw TCP bytes (`sim/src/termport.rs:14,45`).

### 4.2 Host Link Protocol (`crates/ferrite-core/src/link.rs`, `crates/ferrite-app/src/link.rs`, `ports.rs`)

* **Framing & compression:** `COBS(type, seq, payload, crc16_le)` + `0x00` delimiter (`MAX_PAYLOAD = 240`, `MAX_WIRE = 247`, CRC-16/CCITT-FALSE `0x1021`, `crates/ferrite-core/src/link.rs:4-18,676-778`). Optional stateful LZSS compression (`Z = 0x7D`/`0xFD`, `caps::LZ`, excluded on `HELLO` answers, `AUDIO_DATA`, and `AUDIO_RAW`, `crates/ferrite-core/src/linkz.rs:12-17`, `crates/ferrite-app/src/link/z.rs:74-124`). `PROTOCOL = 1` in firmware and `ferrite_link.py` (`tools/webble/index.html:274` still says `PROTOCOL = 2`).
* **Commands (`link.rs:92-230`, `app/link.rs:501-644`):**
  * Session: `HELLO (0x01)`, `INFO (0x02)`, `AUTH (0x04)`, `BAUD (0x20)`, `REBOOT (0x21)`, `CLOCK (0x63)`, `SSB_WRITE (0x64)`, `STOCK_RESTORE (0x60, cable only)`.
  * Records & Flash: `READ (0x10)`, `WRITE (0x11)`, `DELETE (0x12)`, `BEGIN (0x13)`, `END (0x14)`, `USED (0x15)`, `READ_MANY (0x17)`, `WRITE_MANY (0x18)`, `STREAM (0x19)`/`STREAM_MORE (0x1A)`, `LOG_READ (0x40)`, `DATA_READ (0x61)`, `DATA_WRITE (0x62, cable only)`.
  * Control/UI/APRS/Audio: `SLOT (0x16)`, `KEY (0x30)` (remote PTT with 2 s keepalive), `CMD (0x31, line-cmds)`, `MORE (0x32)`, `UI (0x33)`, `STATE (0x34)`, `TUNE (0x35)`, `BEACON (0x36)`, `PHONE_POS (0x37)`, `SUBSCRIBE (0x50)`, `EVENT (0x51)`, `HEARD (0x52)`, `MSGS (0x53)`, `MSG_SEND (0x54)`, `MSG_STOP (0x55)`, `MSG_DELETE (0x59)`, `AUDIO (0x56, cable only)`, `AUDIO_DATA (0x57)`, `AUDIO_RAW (0x58, bench)`.
* **Auth:** Cable is always trusted; BLE enforces the 4-6 digit PIN lock (`0 9 3 1`) via `AUTH (0x04)` if enabled, otherwise unauthenticated without on-radio pairing prompt or encryption (`crates/ferrite-app/src/ports.rs:16,112`, `crates/ferrite-app/src/link.rs:208-210,501-511,834-846`).
* **Mux & chunking:** Priority per byte: `KISS` (exclusive when `0 5 8` selects port) > `Link` (claimed by `0x00` for 10 s, or `0 9 2 3` Link-only on cable) > `Terminal` (VT100, XON/XOFF; `crates/ferrite-app/src/ports.rs:194-221`, `crates/ferrite-app/src/link.rs:996-1006`). Audio frames (`0x57`/`0x58`) share cable `TERM_OUT` under `TERM_OUT_LOCK` leaving `MAX_WIRE` margin (`firmware/src/chan.rs:113-131`, `firmware/src/tasks/dsp.rs:182-199`). Host BLE clients chunk to 20 B / 25 ms (`tools/ferrite_link.py:171-172,232-235`).
* **Cable + BLE concurrency (`crates/ferrite-app/src/ports.rs:5-15,84-93,210-340`):** Independent link sessions; flash writes, remote PTT, LZSS `Zip` block, UI Live View, and `DebugReq` serialize or return `Busy`/replace; single VT100 terminal prioritizes cable over BLE; cable TX pauses when keyed (non-Dry) or when speaker-mic bias holds `PC10` (`firmware/src/tasks/link.rs:60-62,146-158`).

---

## 5. Audio Paths

### 5.1 Cable Receive Audio Stream (`AUDIO 0x56`)

* **Cable-only (`Status::Refused` on BLE, `crates/ferrite-app/src/link.rs:621-622`):**
  * **Source:** ADC1 CH2 (`PA2`, EARO sum of BK4829 #0 + #1 and SI4732 capped at volume `56/63`) at **48 kHz** -> decimated 2:1 to 24 kHz (`firmware/src/hal/audio.rs:117-147`, `firmware/src/tasks/radio/mod.rs:411-415,1111-1114`).
  * **`AUDIO 1` (`AUDIO_DATA 0x57`, user builds):** 24 kHz -> `rxlevel::Agc` (up to +24 dB) -> 2:1 half-band LPF to **12 kHz** -> **8-bit G.711 u-law**, 192 samples/block (16 ms, 196 B payload + keep-alive every ~1 s while squelch closed; `crates/ferrite-core/src/rxaudio.rs:1-156`, `firmware/src/tasks/dsp.rs:111-199,577-585`).
  * **`AUDIO 2`/`3` (`AUDIO_RAW 0x58`, `bench` only):** No AGC; wide 11 kHz LPF -> **12 kHz** (2:1) or **16 kHz** (3:2) -> **signed 12-bit PCM**, 152 samples/block (`crates/ferrite-core/src/rawaudio.rs:12-188`, `firmware/src/tasks/dsp.rs:204-254`). Stops automatically on 10 s silence or disconnect (`crates/ferrite-app/src/link.rs:248-255`).

### 5.2 SSTV TX and RX (`digimodes/usstv/`, `crates/ferrite-app/src/sstv.rs`)

* **Present? YES (both TX and RX).**
* **Modes (`digimodes/usstv/src/mode.rs:96-103`, `crates/ferrite-app/src/sstv.rs:11-14`):** **Robot 36** (VIS 8), **Martin M1** (VIS 44), **Scottie S1** (VIS 60), **PD90** (VIS 99), and **PD120** (VIS 95; RX Auto/forced supports all 5; UI Send lists the first 4, excluding PD120).
* **TX path:** `usstv::Encoder` generates 48 kHz phase-continuous FM audio (`AFSK_AMP = 3_900`, `digimodes/usstv/src/tx.rs:1-62`, `crates/ferrite-app/src/sstv.rs:330`, `firmware/src/tasks/dsp.rs:769-807`), played via **DAC1 (`PA4`) + `PC12` (`MIC_INJECT`) + `PB8`** (`firmware/src/hal/audio.rs:194-217`, `crates/ferrite-core/src/txseq.rs:199-203`) with `Filters::Data` (`firmware/src/tasks/radio/tx.rs:204-213`). Sends built-in 320x256 procedural test card (`TEST_CARD = 0xFF`) or SPI slots in `0x15D000..0x210000` (slot 0 = Console upload slot, slots 1-3 = RX captures; `crates/ferrite-core/src/sstv.rs:8-35,149,219-244`).
* **RX path:** Opens `Claim::Sstv` DSP slot (`crates/ferrite-core/src/decoders.rs:23,101`), feeds 24 kHz audio into `usstv::Decoder` (bandpass, quadrature discriminator, VIS, slant correction; `digimodes/usstv/src/rx.rs:1-100`) and stores 320x256 RGB565 images into SPI slots 1-3 (`firmware/src/tasks/sstv.rs:51-72`).

### 5.3 Arbitrary TX Audio Injection and Hardware Audio / Mic Routing

* **Arbitrary TX audio injection (host PCM/waveform over cable or BLE, voice playback): NOT supported.** No link/terminal/BLE command sends audio into TX (`crates/ferrite-core/src/link.rs:92-230`); `audio::play_start()` has only 3 callers: `AFSK_TX`, `SSTV_TX`, and bench-only `txtest` (fixed generators `4fsk`, `sweep`, `afsk`, `fsk`, `gmsk`, `g3ruh`; `firmware/src/tasks/dsp.rs:682,789,833`, `crates/ferrite-core/src/txtest.rs:76-92`).
* **TX / audio routing:**
  * **Voice:** Analog mic -> BK4829 mic ADC (`Source::Mic = 0xC1FE`, `drivers/bk4829/src/tx.rs:11,66-70`, `crates/ferrite-radio/src/chip.rs:396-418`).
  * **AFSK / SSTV:** DAC1 (`PA4`) DMA -> `PC12` high + `PB8` high -> BK4829 mic input (`Source::Mic = 0xC1FE`, `Filters::Data`, `MIC_DATA = 0x34`, `REG_19[15]` & `REG_7D[6]` AGC/ALC off, `REG_50[15]` clear; `crates/ferrite-radio/src/chip.rs:545-579`).
  * **DTMF / 1750 Hz / End tones / CW ID / Bench `afsk-bk`:** BK4829 internal tone generator (`Source::Tones = 0xC3FA`, mic ADC disabled, `REG_40 = 0x043C`; `drivers/bk4829/src/tx.rs:12,27-41,158-189`).
  * **CTCSS / DCS & Tail:** BK4829 sub-tone hardware (`REG_51/52/07/08`, calibration deviation in `REG_51[6:0]`, `tx.rs:43-52,115-154`).
  * **Crossband repeater:** Pure analog hardware mux (`PA15` low, `PB8` high; RX BK4829 -> TX BK4829, `crates/ferrite-radio/src/run.rs:116-122`, `firmware/src/tasks/radio/crossband.rs:130-154`).
  * **Local UI beeps:** DAC1 hardware triangle wave (TMR6) to speaker amp (`PC12` low, never keyed; `firmware/src/tasks/radio/beep.rs:10-156`).
* **Mic switching & VOX:**
  * **`PB8` high silences the internal radio microphone** and `PA0` VOX tap (`firmware/src/tasks/radio/tx.rs:46-51`, `crates/ferrite-core/src/vox.rs:66`). Note: `PE1` stays high if a speaker mic is connected during data key-ups, and source documents no separate external-mic mute during DAC1 injection (`crates/ferrite-radio/src/ptt.rs:46,55`).
  * **Speaker-mic vs internal mic (`SND-12.7`):** With `ACC_DET` (`PC15`) low, pressing radio PTT (`PE3`/`PE2`) clears `PE1` and `PB8` to use the internal mic; pressing connector PTT (`PE6`) keeps `PE1` high for speaker mic (`ptt.rs:43-57`, `tx.rs:43-53`). `PC10` is forced high for speaker-mic bias (`SND-14`, `firmware/src/tasks/link.rs:146-158`).
  * **VOX (`crates/ferrite-core/src/vox.rs:1-117`, `firmware/src/tasks/radio/tick.rs:40-65`):** `tx` builds only; polls MCU ADC1 CH0 (`PA0`) every 20 ms (levels 1-9 -> `21..=101`, hyst 8, tail `tail * 100 ms`), blocked for 5 s at boot, when speaker/SI4732/squelch/ACC debounce active, or off Home screen (plus 1.5 s holdoff). Does not work with speaker mic or when `PB8` is on (`vox.rs:65-66`).

---

## 6. APRS Stack Features

Build-flag note: `digimodes/uaprs/Cargo.toml:16` has `default = ["nmea", "ultimeter"]`, **overridden by workspace `default-features = false`** (`Cargo.toml:37`, `crates/ferrite-app/Cargo.toml:28`), compiling out raw NMEA and Ultimeter RX in firmware.

* **RX parsing (`digimodes/uaprs/src/parse.rs`, `crates/ferrite-app/src/aprs_live.rs`):**
  * **Working:** Uncompressed & Base-91 compressed positions (ambiguity, sym, course/speed, alt, `!DAO!`, comment; `AprsLive` discards PHG/RNG/ambiguity/timestamp/messaging bits, `aprs_live.rs:894-914`), Mic-E (pos/speed/course/alt/32 devices; **Mic-E status text discarded**, `aprs_live.rs:896`), `:ADDRESSEE:` messages/ACK/REJ/reply-ack `{MM}AA` (`aprs_live.rs:1001-1055`), directed queries (`?APRSP`/`?`/`S`/`D`/`H`/`T`/`PING?`/`VER`, `aprs_live.rs:1059-1119`), general `?APRS?` footprint queries (`aprs_live.rs:1124-1140`), `CQ`/`QST`/`ALL` notices (4 RAM slots, 30-min TTL), Status (`>` into heard comment), third-party (`}`) messages to our callsign (`aprs_live.rs:944-956`).
  * **Incomplete / broken / unparsed in `AprsLive`:** NMEA (`$GP*`/`$GN*`) & `$ULTW` (compiled out, `Cargo.toml:37`); `BLN0..9`/`BLNA..Z` & `NWS-*` (only shown in ephemeral `Traffic`, not inbox/notices, `aprs_live.rs:458-460`); Telemetry `T#...` & `PARM`/`UNIT`/`EQNS`/`BITS` (unparsed, `parse.rs:343`, `aprs_live.rs:957-960`); Objects (`;`) & Items (`)`) (filed under *sender* callsign and `live`/killed flag ignored, `aprs_live.rs:894-914`); Weather RX (positionless `Packet::Weather` discarded, and `position_tail` strips `DDD/SSS` before `AprsLive` passes `comment` to `aprs::wx`, `parse.rs:708-715`, `aprs_live.rs:894-913,957-960`); third-party non-messages.
* **TX generation (`digimodes/uaprs/src/build.rs`, `crates/ferrite-app/src/aprs.rs`, `aprs_live.rs`):**
  * **Supported:** Tocall `APZFER`, configurable SSID (`0..15`), symbol, 2-hop path (`None`, `WIDE1-1`, `WIDE1-1,WIDE2-1`, `APRSAT`, `ARISS`, custom), uncompressed or Mic-E (`Emergency` omitted) position beacons (manual, `1..60` min intervals, fixed-parameter SmartBeaconing in `beacon.rs:22-34`, after voice TX, GPS staleness guard `FIX_WAIT_S = 120 s`), comment-text telemetry (`7.8V 31C 9W`, `aprs_live.rs:1428-1487`), up to 4 concurrent outgoing messages (67 chars, `0..=4` retries at `[30,60,120,240]` s + 240 s wait, auto-ACKs up to 4, auto-reply with 30-min per-station hold), query-only Status (`>Ferrite <ver>` on `?APRSS`), and fill-in digipeater (`WIDE1-1` and optional mycall, `0..=5` s delay, 30 s dupe, 5 s rate limit, plain AX.25, `aprs_live.rs:1169-1205,1278-1394`).
  * **Not implemented for TX:** Compressed Base-91 TX (`uaprs::build::compressed` unused), Mic-E Emergency, Object/Item TX, Weather TX, standard `T#` telemetry & `PARM`/`UNIT`/`EQNS`/`BITS` TX, Bulletin TX, Query TX, periodic/user Status TX, `REJ`/reply-ack TX (`build::rej` unused), configurable SmartBeacon tuning, WIDEn-N decrementing digipeat, IGate / APRS-IS, 9600-baud G3RUH packet TX.
* **Storage (`crates/ferrite-core/src/layout.rs:46-54,82`, `crates/ferrite-store/src/logs.rs`):** Persisted across reboot: APRS config + 9 quick msgs (`APRS`, A/B sectors), 496 inbox/outbox messages (`MESSAGES`, in-flight outbox marked `Failed` on boot, `store.rs:375-382`), 496 heard rows (`HEARD`, top 50/8 detailed in RAM), 1,016 contacts (`CONTACTS`), 992 events (`EVENT_LOG`). RAM-only: 20 sent beacons (`SentLog`), 1024 B `Traffic` ring, 4 notices, 4 outbox/ACK slots, 1 digipeat, 1 KISS frame.
* **RF access & dual-watch (`crates/ferrite-core/src/watch.rs`, `aprssq.rs`, `firmware/src/tasks/aprs.rs`):** Slot C locked when APRS/Tracker/KISS active (default 144.390 US/CA, 144.800 EU/UK, 145.175 AU, 144.575 NZ, 144.640 JP; 64-300 MHz in 5 kHz steps; `aprs.rs:441-456`). `0 5 9 7` arbitration (`APRS first` 400/100 ms vs `A.B first` 100/150 ms), `AprsSq` (30 ms settle, 2-tick open), `AFTER_TX_MS = 1000 ms` echo window, carrier-based (`live.slots[SLOT_C].carrier`) p-persistence CSMA (5 s timeout), HF band-relay wait, pause during HF/scope/sat/LPM/busy TX, double-PTT prompt on A/B tuned to APRS frequency (`aprs.rs:610-614`, `screens/transmit.rs:89-95`).
* **UI & Terminal:** Full on-radio APRS screens (`aprs_card.rs`, `screens/aprs.rs`, `msgs.rs`, `contacts.rs`, `autoreply.rs`, `groups.rs` `0 5 ...`), VT100 page `5 APRS` (`term/natx.rs:94-251`), Link commands `BEACON`/`HEARD`/`MSGS`/`MSG_SEND`/`SUBSCRIBE`. No dedicated `:aprs`/`:beacon`/`:msg`/`:kiss` CLI line commands (and `line-cmds` is disabled in user builds, `firmware/Cargo.toml:40-42`).

---

## 7. Transmit Checks and Safe State

* **Boot safe state before RAM init (`firmware/src/main.rs:46-61`, `firmware/src/board.rs:114-147`):** `__pre_init` masks interrupts (`cpsid i`) and runs `board::before_ram()` -> `safe_state()` before `.data`/`.bss` init (verified by `safe_state_before_ram` test, `crates/ferrite-checks/tests/rules.rs:329-336`): resets DAC (`PA5` cannot float analog), drives `RF_PINS` (`PB0, PB1, PE12, PE7, PE13, PE14, PA5`) LOW, `AMP_EN` (`PB8, PE4`) LOW, `SAFE_LOW` (`PC4` relay, `PA7/PC5`, `PE9`, `PC12`, `PC9`, `PE1`, `PA3`, `PB2`) LOW, deselects `BK_CS` (`PE8, PE15`) & `FLASH_CS` (`PB12`) HIGH, sets `BK_SCK` LOW, `POWER_HOLD` (`PA11`) & `PC10` HIGH, and calls `sys::quiesce()` (`firmware/src/hal/sys.rs:59-65`). `board::init()` adds `REPEAT_AUDIO` (`PA15`) HIGH, `SI_RST` (`PA6`) LOW, `GPS_PWR_N` (`PA8`) HIGH, `BT_PWR` (`PB9`) LOW (`board.rs:150-179`).
* **Compile-time gating & Dry TX (`firmware/Cargo.toml:19,25,30`, `crates/ferrite-checks/tests/rules.rs:26-40,81-142`):** Default build omits `tx` (all TX functions/plans compile to no-ops; `bk4829::tx` absent). `tx-bench = ["tx", "bench"]` forces volatile RAM `DRY_TX = true` at every power-on (`firmware/src/tasks/ui.rs:565-567`, `crates/ferrite-app/src/lib.rs:1277-1280`). Hardware choke point `hal::pa::set(v)` gates on `DRY_TX` (`pa_drive(v, dry) -> 0 -> zero()`, forcing `DAC_DHR8R2 = 0` and `PA5` GPIO LOW; `firmware/src/hal/pa.rs:11-29`). Dry TX cannot be turned off remotely (`screens/groups.rs:1135-1136`, `term/cmd.rs:1220-1227`).
* **Runtime TX checks (checked in UI `crates/ferrite-app/src/screens/transmit.rs` and re-enforced in Radio task `firmware/src/tasks/radio/tx.rs` + `crates/ferrite-core/src/txseq.rs`):**
  * **Band plan & calibration windows (`txplan.rs:58-95,141-155`, `txcal.rs:277-279`):** Region ham bands (`[lo, hi)`), or `Extend TX` (`0 8 8 4`) `18-64`/`136-174`/`200-260`/`400-520` MHz intersected with calibration windows (`0x00F230..0x244` + `18-64`). Emergency `121.5`/`243.0`/`406.0-406.1` MHz requires human double-PTT within 5 s (`transmit.rs:89-95`; automatic/remote/crossband/sat refused).
  * **Channel/mode/PTT locks:** **No global TX inhibit setting** exists (`settings.rs:140-260`; use non-`tx` build or volatile Dry TX). Per-channel `FLAG_RX_ONLY`, AM/WFM/SI4732/broadcast/off/uncalled checks, plus `PttGuard` blocking all TX until `PE3`/`PE2`/`PE6` all read released simultaneously after boot (`crates/ferrite-radio/src/ptt.rs:11-41`).
  * **TOT & BCL:** `0 8 1` TOT `30-600` s (default 120 s) + Radio `txseq` independent `+5` s backstop; timeout cuts TX and latches `held` until PTT release (`txseq.rs:150-152,323-326`). Per-channel BCL (`busy`) checks `live.slots[s].carrier` (`tx.rs:152`, `txseq.rs:177-179`).
  * **Voltage & duty-cycle protection:** `Gauge` (`0x00F200` or stock default `0x81..0xBB`, `(adc >> 4) * 48.2 mV`) checks voltage before TX and cuts after **500 ms continuous** out-of-range (`txcal.rs:120-126,349-371`, `txseq.rs:320-321,329-330`). **No temperature sensor TX cutoff** (`mcutemp.rs:4-6` is informational only); instead, a leaky-bucket duty limiter (`DUTY_FULL_MS = 240_000`, weights `[1, 2, 4]`, half-rate drain -> 4/8/16 min max continuous, resumes at 50% cooled; `txseq.rs:86-95,298-312`).
  * **Calibration gate (`txcal::gate`, `txcal.rs:72-80,166-256`):** Boot verifies MCU PID `0x7005_0344`, calibration 4 KB CRC-32 (`CAL-7`), non-blank, trim `<= ±20 ppm`, tone dev `<= 0x7F`, valid TX windows; global fault locks all TX, per-band PA error locks that band row.
  * **TX-7 SPI read-back vs PLL check:** **No BK4829 PLL-lock bit check exists.** Instead, `Act::ChipTx` reads back `REG_30 == 0xC1FE`, `REG_38/39 == tx_freq`, `REG_3B == boot_reg3b`, and `REG_36 == 0x7F/0x57` **before** `Act::PaRamp` (`crates/ferrite-radio/src/chip.rs:457-475`, `crates/ferrite-radio/src/run.rs:124-130`).
  * **Relay / Dual-band / Crossband / Satellite / PA:** `relay_ok` forbids TX requiring `PC4` relay flip vs RX (`txplan.rs:141-143`, `path.rs:455-457`); break-before-make clears RX selects before TX; crossband requires different chips, non-HF, and <= Mid power (`xb.rs:57-69`, `crossband.rs:187`); satellite full-duplex requires `tx_chip != rx_chip` and re-checks calibration on every keyed Doppler retune (`sat.rs:138-159,193`). 1.25 m (`200-300 MHz`) forces Low power (`TX-9`, `txcal.rs:337-343`); PA ramps in 4 x 1 ms steps (`run.rs:134-141`).
* **Fault recovery, WDT, & cable disconnect (`firmware/src/main.rs:99-119,200-272`, `firmware/src/board.rs:189-233`, `firmware/src/hal/wdt.rs:14-33`):** `-Cpanic=immediate-abort` routes panics, `HardFault`, `DefaultHandler`, and unused vectors -> `board::fault_at()` -> disables interrupts, calls `safe_state()`, logs on UART4, reboots up to 3 consecutive times (`.uninit.RESTART`) before halting in `board::stop()`. WDT (~6.5 s) is fed only in the thread executor loop, catching hangs in any interrupt or thread task. Remote `KEY` PTT cuts TX immediately (`TxCut`) if `KEEPALIVE_MS = 2000 ms` expires, link drops, or local PTT is pressed (`crates/ferrite-app/src/remote.rs:174-241`). `POWER_SW` unkeys gracefully and flushes store before dropping `PA11` (`firmware/src/tasks/ui.rs:1057-1096`).

---

## 8. Storage of Memories/Settings and Backup/Reader Tools

### 8.1 Memories and Settings Storage (`crates/ferrite-store/`)

* **Power-cut safety & concurrency:**
  * **A/B dual-sector append log (`crates/ferrite-store/src/settings.rs:1-127`):** Used for `SETTINGS` (`0x00_1000..0x00_3000`, `MAX_PAYLOAD = 1024 B`, ~586 B used) and `APRS` (`0x05_5000..0x05_8000`). Records carry `magic "SA" | len | monotonic counter | payload | CRC-32`; on boot, highest valid counter wins. Saves debounce at 2 s after changes (`SAVE_CHECK_MS = 500`, `SAVE_DELAY_MS = 2000`, `store.rs:61-66`). Holds `Settings` (`HfMem`, `XbCfg`, radio settings) + `App::save_state` (`SLOTS = 3`, active slot, VFO/channel/zone per slot, `crates/ferrite-app/src/persist.rs:172-205`).
  * **32-sector `SCRATCH_RING` (`0x2E_0000..0x30_0000`, `crates/ferrite-store/src/scratch.rs:1-88`, `store.rs:1194-1234`):** Erased slots program in place; modifying/deleting occupied records copies the 4 KB sector + 14 B footer (`"FSCR" | target | content_crc32 | footer_crc16`) to the next scratch sector, rewrites target, and erases scratch (replayed on mount if interrupted; index seeded from save counter). Writes in the same sector merge; reads overlay in-flight writes (`io.rs:48-64`) using Winbond/Zbit Suspend (`0x75`/`0x7A`) and read-back verify every write (`io.rs:162-194`).
  * **Append rings (`logs.rs:30-150`):** 128 B CRC-16 records (31/sector) for `HEARD`, `MESSAGES`, `EVENT_LOG`; status bits sit outside CRC for in-place `1->0` updates.
* **Record formats & capacities (`crates/ferrite-store/src/records.rs:17-402`):**
  * **Channels (`0x01_0000..0x05_0000`):** **`MAX_CHANNELS = 4,000`** (`63/sector x 64 sectors`), **64 B** (`CH_VERSION = 2`, CRC-16 over `0..62`): `rx`/`tx` u32 (10 Hz), `mode`, `narrow`, `power`, `step`, `rx_tone`/`tx_tone`, `flags` (`skip/aprs/rx_only/busy/talkaround/hidden/has_pos/priority/reverse/split`), `zone`, `squelch`, `lat`/`lon`, `tones`, `name` (16 B). Read on demand (not cached as a full array in RAM, `crates/ferrite-checks/tests/rules.rs:352-361`).
  * **Zones / Scan lists (`0x05_0000..0x05_5000`):** **`MAX_ZONES = 512`** (`127/sector x 5 sectors`), **32 B** (CRC-16): `name` (16 B), `flags` (`scan_all`, `shown`, `by_distance`), `resume`, `dwell`, `pri[0..2]`, `count`. Up to `ZONE_CAP = 256` channels/zone; scan lists derive from zone membership + flags (`crates/ferrite-app/src/chan.rs:27-64`).
  * **Range presets & DTMF (`0x00_4000..0x00_5000`):** **16 range presets x 224 B** (30 B cfg + CRC-16 + 48 skips) + **16 DTMF sequences x 16 B** + **16 DTMF names x 12 B**.
  * **Other tables:** 32 Satellites x 192 B (`0x00_6000`), 1,016 Contacts x 32 B (`0x05_8000`), 2,032 Waypoints x 32 B (`0x08_0000`), 4 SSTV slots (`0x15_D000`).
* **Stock memory compatibility:** **Not supported.** Ferrite does **not** import or parse stock Radtel channels/settings (`crates/ferrite-store/src/store.rs:341-349,509-538,617-629`); first boot formats Ferrite regions while keeping `CALIBRATION`, `BOOT_FONTS`, `SSB_PATCH`, and `UPDATE_AREA`.

### 8.2 Reader, Restorer, `tools/flash.py`, and Packing Scripts

* **`reader/` (`tools/mkbtf.sh reader` -> `target/ferrite-reader.btf`):** Standalone `no_std` image (MCU `FLASH = 948K` so `0x080F_0000` is untouched, >= 20 KB stack enforced by `mkbtf.sh:59-66`). Enforces read-only SPI at compile time (`assert!(!w25q::WRITES)` with `w25q` `write` feature disabled, `reader/src/flash.rs:11,28`, `reader/Cargo.toml:22-23`). Dumps SPI flash (`fdump` @ 500k raw 4 KB blocks, `fdumpz` @ 230.4k DEFLATE/erased 16 KB blocks with CRC-32 + ACK/NAK framing, `flashcrc`), SPI JEDEC/UID/cal check (`flash`), chip/MCU info (`sys`), and read-only MCU flash hex (`mdump` for stock marker/icons, `reader/src/main.rs:295-475`, `crates/ferrite-core/src/reader.rs:392-682`).
* **`restorer/` (`tools/mkbtf.sh restorer` -> `target/ferrite-restorer.btf`):** Standalone `no_std` image accepting only `STOCK_RESTORE (0x60)` over COBS UART4 (`115200`) to restore whole-chip backups safely (`WRITABLE` + `restore::allowed` blocking `CALIBRATION` and `UPDATE_AREA`, `restorer/src/main.rs:191-254`, `restorer/src/nor.rs:19,110-122`).
* **`tools/flash.py` (Refuses Ferrite installs without whole-chip backup):**
  * **Backup check (`tools/flash.py:155-202,306-318`):** Refuses images containing `FERRITE_MARK = b"Ferrite terminal"` unless `--backup` (raw `.bin` or `.fbin` zip) is provided (except `--dry-run`, which notes the check). Validates backup is `2/4/8 MB`, calibration `0x00F000..0x010000` is non-blank (`not all 0xFF / 0x00`), and `0x300000` has no pending `0x5AA5`/`0xA55A` bootloader update.
  * **Formats & Signing:** `.ffw` requires `manifest.minisig` (Ed25519 against `minisign.pub`, `tools/ffw.py:84-210,303-310`) unless `--dev-unsigned` is passed, plus SHA-256 + `spi_target_problem()` checks. **Note:** standalone `.btf`/`.bin` files do NOT check `.minisig` signatures (only optional `.sha256` sidecar, `tools/flash.py:226-239,304-305`).
  * **Checks & flashing sequence (`tools/btf.py:75-93`, `tools/flash.py:119-152,324-416`):** Verifies SRAM SP, Thumb reset vector, both `RT-950      ` model tags (`0x3E0`, `0x7E0`), and max image size (`APP_MAX = 1012 KB`). Opens UART4 @ `115200`, triggers reboot (`REBOOT` / `reboot` / `PROGRAMBT9000U`), syncs `CMD_PROBE (0x42)` + `HELLO (0x0A)` + `MODEL (0x02)` + `COUNT (0x04)`, streams 1 KB `CMD_DATA (0x03)` blocks, commits `CMD_END (0x45)`, and if `.ffw` has SPI parts, connects over Ferrite link to write/CRC-verify `spi/*` parts and stamp layout 3 (`tools/ffw.py:397-441`). Stock return pads through `0x080F_07FF` with saved marker/icons (`flash.py:324-337`, `btf.py:136-149`); `--ssb-from` appends extracted Si4732 SSB patch (`tools/ssbpatch.py:52-67`).
* **Other tools:** `tools/mkbtf.sh` (build/slowcheck/pack/unsigned `.ffw`/size log), `tools/btf.py`, `tools/ffw.py`, `tools/spirestore.py` (link CRC-checked 4 KB sector restore), `tools/ssbpatch.py`.
