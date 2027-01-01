# Lodestone user guide

> [!CAUTION]
> UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.

This guide gets a Radtel RT-950 Pro from stock firmware to Lodestone, and back again if something goes wrong. It covers a quick start, flashing safely with a backup made first, and recovery. For everything the radio does after that, see the [README](../../README.md). Lodestone is an unofficial build of Ferrite and is not supported by the Ferrite project. It is meant for use in the United States, with US band plans.

> **You flash at your own risk.** Flashing replaces the radio's firmware. Do not transmit without the license your band needs, and follow the US band plan. Lodestone has not been run on a real radio by its authors, and its images are unsigned. If you only listen, use the receive-only (`rx`) image.

## Quick start

1. Make a verified backup of your radio first. Nothing below works without one.
2. Download a release and check it.
3. Run a dry run, then flash.

You need:

- an RT-950 Pro and its programming cable, with the battery charged
- a computer with Python 3, plus `just` if you want `just setup` to build the tools environment
- the official Radtel `.BTF` for the exact stock firmware version on your radio (the software version is on the radio's About page; write it down before you start)
- a folder for backups outside this repository, such as `../radio-backups/my-radio`

From the repository root, set up the tools once:

```sh
just setup
```

On Linux and macOS, use `.venv/bin/python` in every command below. On Windows PowerShell, create the environment with `py -3 -m venv .venv`, run `.venv/Scripts/python.exe -m pip install -r tools/requirements.txt`, and use `.venv/Scripts/python.exe` instead. To find the cable's port, list serial ports before and after you plug it in with `python -m serial.tools.list_ports`. The new entry is your `PORT`. It is often `/dev/ttyUSB0` on Linux, `/dev/cu.usbserial-...` on macOS, or `COM3` on Windows.

The simplest route is the guided installer, which asks before every step and defaults every question to No:

```sh
.venv/bin/python tools/lodestone/lodestone-install.py --stock-btf RT_950Pro_V0.29.BTF
```

It backs up the radio, checks the backup, downloads the newest GitHub release and checks its `SHA256SUMS`, runs a dry run, and flashes only after you type `FLASH`. Use `--dry-run` to walk through it without opening a port, and `--walkthrough-only` to print the physical steps at the radio. The rest of this guide is the same procedure by hand.

## Step 1: back up the radio

A backup holds your radio's factory calibration, saved settings and stock firmware. The flasher refuses to write Lodestone without it. Keep the folder private and outside the repository, and keep two copies, one of them offline.

Print the whole procedure without touching a radio:

```sh
.venv/bin/python tools/lodestone/backup.py --steps
```

The backup works in three parts. The full steps, including how to build the reader image, are in [BACKUP.md](BACKUP.md).

1. Build the read-only reader image (`target/ferrite-reader.btf`) as BACKUP.md describes.
2. Check it, then load it on the radio. The dry run shows the stock version embedded in your `.BTF`. Compare it with the version you wrote down, and stop if they differ. Replace `VERSION` with the version from the radio's About page.

   ```sh
   .venv/bin/python tools/flash.py --dry-run - target/ferrite-reader.btf --stock-btf STOCK.BTF
   .venv/bin/python tools/flash.py PORT target/ferrite-reader.btf --stock-btf STOCK.BTF --stock-version VERSION
   ```

3. With the reader running, read the radio and build the recovery bundle:

   ```sh
   .venv/bin/python tools/lodestone/backup.py PORT ../radio-backups/my-radio --stock-btf STOCK.BTF --reader-btf target/ferrite-reader.btf
   ```

   The folder must not exist yet. The tool reads everything twice, checks CRCs against the radio's own, and builds `stock-restore.BTF` from your stock file. It stops with an error if any check fails. `backup.py` uses `tools/lodestone/restorable_backup.py` to build that recovery image, so you never run that file yourself.

When it passes, the folder holds:

| File | What it is |
| --- | --- |
| `flash.bin` | The whole external SPI flash, including calibration. The flasher's `--backup` option takes this file. |
| `marker.bin`, `icons.bin`, `calibration.bin` | Separate copies of the stock marker, menu icons and calibration sector |
| `stock-mcu.bin` | The MCU flash as it was found. This is not a working stock firmware. |
| `stock-original.BTF`, `stock-reader.BTF`, `stock-restore.BTF`, `stock-restore.json` | Verified stock images and the recovery manifest |
| `manifest.json` | Sizes, checksums and the read checks |

A raw dump without a verified `stock-restore.json` cannot authorize an install. If your radio already runs Lodestone and you never made a stock backup, see the first section of BACKUP.md before going further.

If the radio runs Lodestone or Ferrite now, you can also save its channels, zones, presets and settings to a text file. This reads the radio and writes nothing to it:

```sh
.venv/bin/python tools/lodestone/memexport.py export PORT my-memory.txt
.venv/bin/python tools/lodestone/memexport.py check my-memory.txt
```

The export does not carry Region or Callsign. Set them again on the radio after the flash. Stock firmware and the reader cannot export. A PIN-locked radio cannot export or load.

## Step 2: get a release

Releases are published on the repository's GitHub releases page as `vX.Y.Z`. The current version is in the `LODESTONE_VERSION` file. Each release has, for version `X.Y.Z`:

| File | What it is |
| --- | --- |
| `lodestone-X.Y.Z-rx.ffw` and `.btf` | The receive-only build |
| `lodestone-X.Y.Z-tx.ffw` and `.btf` | The transmit build |
| `SHA256SUMS` | Checksums for the files |
| `BUILD-INFO.txt` | The version, source commit and toolchain |

Flash the `.ffw`, not the bare `.btf`. The `.ffw` also carries the parts kept in the radio's external flash. Download the files and `SHA256SUMS` into one folder, then check them there:

```sh
sha256sum -c SHA256SUMS
```

Add `--ignore-missing` if you downloaded only some of the files. Start with the `rx` file if you only listen. The images are unsigned, so the flasher needs `--dev-unsigned` to accept them.

## Step 3: flash

Charge the radio, connect the cable directly to your computer, and leave both in place until the flasher says it is finished and the radio restarts. Every ordinary write needs `--backup` pointing at the `flash.bin` from your verified recovery folder.

Run the dry run first. It checks the release and the backup and opens no port:

```sh
.venv/bin/python tools/flash.py --dry-run - lodestone-0.1.0-rx.ffw --backup ../radio-backups/my-radio/flash.bin --dev-unsigned
```

When it passes, flash. Replace the version and paths with your own:

```sh
.venv/bin/python tools/flash.py PORT lodestone-0.1.0-rx.ffw --backup ../radio-backups/my-radio/flash.bin --dev-unsigned
```

If the flasher keeps waiting for the bootloader, switch the radio off, hold the two bottom side keys, and switch it on while holding them. The flasher also sends a restart request, so power-cycling the radio while it waits often works too.

The flasher refuses a backup that holds a pending phone or Bluetooth update, because the bootloader would flash that over Lodestone at the next power-on. If it says so, restore stock first and update it the normal way, then make a new backup.

After the radio restarts into Lodestone, set Region and Callsign again. To put your saved channels back, check the file offline, rehearse against the radio, then load it:

```sh
.venv/bin/python tools/loadch.py --dry PORT my-memory.txt
.venv/bin/python tools/loadch.py PORT my-memory.txt
```

USB, LSB and CW in HF mode need an SSB patch taken from your own stock firmware. Lodestone does not ship it. The README explains `--ssb-from` and `tools/lodestone/flash-with-stock-patch.sh`.

## Recovery

Work from the most specific problem down.

**The flash was interrupted, or the radio does not start.** The stock bootloader is not overwritten, so you can usually try again. Reconnect the cable, put the radio in the bootloader (hold the bottom two side keys at power-on), and run the same flash command again from the start. Always retry the whole transfer.

**The flasher says the bootloader did not acknowledge, but the radio now runs the build you wanted.** Run the same flash command once more with `--parts-only` added, which finishes writing the release's external flash parts:

```sh
.venv/bin/python tools/flash.py PORT lodestone-0.1.0-rx.ffw --backup ../radio-backups/my-radio/flash.bin --parts-only
```

**You want stock firmware back.** Use the recovery folder from this same radio. Do the dry run, put the radio in the bootloader, then flash the saved stock image. This restores the MCU application, icons and marker, and leaves the external flash alone:

```sh
.venv/bin/python tools/flash.py --dry-run - ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
.venv/bin/python tools/flash.py PORT ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
```

Do not use `--stock-btf` here. That option is only for loading the backup reader. If you also need your saved settings or memories back, follow the SPI restore steps in the "Returning to stock" section of [BACKUP.md](BACKUP.md) first.

**The reader load failed and you have no verified backup yet.** Power off, hold the bottom two side keys while powering on, and retry the reader load from the first block. To give up on the backup and return to the same vendor firmware, use the limited recovery mode with the exact stock `.BTF` for the version you recorded. It touches only the application span, and cannot repair a damaged bootloader or faulty flash:

```sh
.venv/bin/python tools/flash.py --dry-run - STOCK.BTF --bootstrap-recovery --stock-btf STOCK.BTF
.venv/bin/python tools/flash.py PORT STOCK.BTF --bootstrap-recovery --stock-btf STOCK.BTF
```

**The radio will not enter the bootloader at all.** Remove the battery, wait ten seconds, reinstall it, and try the side-key sequence again. If that fails, the radio may need service.

What a backup cannot protect against: physical flash damage, a damaged stock bootloader, and an interrupted migration of the external flash can still need service or a separate SPI restore. None of the backup, flash or recovery steps has been run on a real radio by the Lodestone authors; they are tested against simulated radios. See "What is untested" in BACKUP.md.

## What a current release reads correctly

Three things a reader of an older guide would get wrong, all verified in the code that ships:

- **A three-digit APRS humidity.** Some stations send `h100` for 100 percent. The radio now reads the number as it was sent, so `h100` is 100% and `h50` is 50%.
- **A CHIRP Duplex of off.** The transmit is inhibited for that row, so it imports as a receive-only channel rather than simplex or split. An off flag word such as "OFF" in a CHIRP header now reads as off instead of being taken for on.
- **A KISS frame longer than 328 bytes.** With APRS mode set to KISS, a host frame over 328 bytes is dropped and counted like any other dropped frame; the decoder keeps running instead of stopping at a buffer one byte too small.

## What comes later

A saved crash record on the radio, readable from the Companion app, is planned. It does not exist yet, so nothing in this guide depends on it.
