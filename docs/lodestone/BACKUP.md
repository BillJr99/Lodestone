# Backing up and restoring an RT-950 Pro

> [!CAUTION]
> UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.

Keep a backup for each radio. It contains the stock MCU application and a copy of the whole external SPI flash, including factory calibration and saved memories. These instructions and the flasher's recovery behavior have been tested with synthetic files and simulated serial connections.

## Before you start

1. On the radio, check and record the installed stock firmware version. Download the matching official Radtel RT-950 Pro `.BTF` to your computer. Keep the original download. If your radio is already running Lodestone, use the verified recovery folder from when it last ran stock. A fresh reader dump from Lodestone cannot recreate stock. If you never made that bundle, export any accessible Lodestone memories first, then return to the matching stock firmware using Radtel's official updater and its recovery instructions. Check stock's software version and start a new backup using the procedure below. This creates a recovery bundle for the stock state you now have. User data changed by the earlier install can only come from an earlier backup.
2. Charge the battery and use a reliable programming cable. [Install the tools and identify the cable port](../../README.md#flashing). Replace `PORT` with that device and use the Python executable from the virtual environment.
3. If you are updating an existing Lodestone install, export its memory with the [guided installer](../../README.md#the-easy-way-lodestone-install). It can save Lodestone channels, zones, presets and settings in a separate text file. Region and Callsign must be set again after installation. The grammar check validates the text file and does not ask the radio if it accepts each value. A PIN-locked radio cannot export or load the file. Stock's memories are stored in the SPI backup in stock's format.

## Taking the backup

Build the read-only reader from the same clean Lodestone checkout. With Docker running, enter these commands from the repository root. The second command creates `target/ferrite-reader.btf` and `target/ferrite-reader.btf.reader.json`. Keep the files together. If you use the packaged release tools, build the reader from the exact source revision recorded in `READER-SOURCE-COMMIT.txt`. The build record ties the reader bytes to that revision in the trusted local build workflow. It is unsigned, so use only the image and record from your own trusted build. You can instead run `tools/mkbtf.sh reader` if the build toolchain is already installed.

```sh
docker build -f tools/lodestone/Dockerfile.build -t lodestone-build .
docker run --rm -v "$PWD":/work lodestone-build bash tools/mkbtf.sh reader
```

Run the first command below to check the images and display the embedded stock software version. Compare it with the software version you recorded from the radio’s About page. If they match, run the second command with that value in place of `VERSION`. Stop if the tools cannot determine the version or it differs. If the flasher is waiting, turn the radio off and hold the bottom two side keys while turning it back on.

```sh
python tools/flash.py --dry-run - target/ferrite-reader.btf --stock-btf STOCK.BTF
python tools/flash.py PORT target/ferrite-reader.btf --stock-btf STOCK.BTF --stock-version VERSION
python tools/lodestone/backup.py PORT ../radio-backups/my-radio --stock-btf STOCK.BTF --reader-btf target/ferrite-reader.btf
```

The stock bootloader occupies MCU addresses `0x08000000–0x08002FFF`. Loading the reader writes from `0x08003000` and stays below `0x08040000`. It replaces the first pages of the stock application and leaves the bootloader, stock icons, stock marker and external SPI flash in place. The reader only reads. The backup utility checks the received SPI frames, compares the complete file with the radio's own CRC-32, checks the calibration sum, and reads the MCU flash and marker twice. `--spi-twice` also reads the full SPI twice. `--steps` prints the procedure without touching a radio.

The backup tool compares the downloaded stock firmware with every surviving byte covered by that stock image, then fills the overwritten span from the download. It cannot compare bytes that were overwritten before the read. Use the exact stock version that was installed. If a check fails, stop and inspect the error. A raw dump without a verified `stock-restore.json` cannot authorize a Lodestone install.

| File | Contents |
| --- | --- |
| `flash.bin` | Entire external SPI flash including calibration |
| `marker.bin`, `icons.bin`, `calibration.bin` | Separate copies of the stock MCU marker, icons and SPI calibration |
| `stock-mcu.bin` | Entire MCU flash as captured, including the bootloader and the reader-overwritten pages |
| `manifest.json` | Raw dump checksums, device IDs, geometry and read verification |
| `stock-original.BTF`, `stock-reader.BTF` | Verified copies of the selected stock and reader images |
| `stock-restore.BTF`, `stock-restore.json` | Recovery image and manifest recording the embedded stock software version and checksums of the input and output files |

Keep the entire directory outside Git. Keep two copies, one offline, and keep the factory calibration private. Use `--backup ../radio-backups/my-radio/flash.bin` with the flasher. A dry run with that flag verifies the recovery bundle without opening a serial port.

## Recovering before the backup is complete

If the first reader transfer fails, power off, hold the bottom two side keys while turning the radio back on, and retry the reader load from the first block. To give up on taking a backup and boot the same vendor firmware, the limited recovery mode can write the official stock image within its original span. Use the exact version you recorded earlier. At this point there is no verified recovery bundle to establish what was erased.

```sh
python tools/flash.py --dry-run - STOCK.BTF --bootstrap-recovery --stock-btf STOCK.BTF
python tools/flash.py PORT STOCK.BTF --bootstrap-recovery --stock-btf STOCK.BTF
```

This mode leaves the stock icon and marker regions and external SPI untouched. If the stock bootloader is damaged or the flash itself is faulty, this procedure cannot repair it.

## Returning to stock

Use the bundle from this radio. If both the firmware and its contents need restoring, restore SPI user data first with Ferrite Console's existing **Back to stock** restore procedure. It uses the running firmware's restore request or the [restorer image](../../restorer/) when needed. The restore writes within its allowed SPI regions and excludes factory calibration. Use the same radio's saved SPI dump. Its UID is recorded in `manifest.json`, but the stock bootloader cannot check it against the attached radio.

Then verify and send the saved stock recovery image. Enter the stock bootloader with the bottom two side keys at power-on if the running application cannot restart into it.

```sh
python tools/flash.py --dry-run - ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
python tools/flash.py PORT ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
```

The recovery image restores the application, MCU icons and MCU marker. This command leaves external SPI untouched. After an interrupted application transfer, return to the stock bootloader and retry the entire command.

## Applying the optional SSB patch

Use the stock file saved with the recovery bundle. Lodestone does not distribute the patch. The wrapper reports the extracted patch's checksum and performs a dry run. Add `--port PORT --yes` for the actual flash after the dry run passes.

```sh
tools/lodestone/flash-with-stock-patch.sh lodestone-0.1.0-rx.ffw ../radio-backups/my-radio ../radio-backups/my-radio/stock-original.BTF
```

## What is untested

No real cable, radio or chip has been used to validate the backup and restore. Serial timing, USB re-enumeration, the bootloader's behavior after a physical power cut and recovery from an interrupted SPI migration require hardware testing. The host tests cover interrupted application transfers and simulated retries, verification of the backup and reconstruction of the entire MCU application area.
