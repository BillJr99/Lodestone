# Flashing walkthrough: what you do at the radio, step by step

> [!CAUTION]
> UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.

The installer prints these steps at the right moments and waits for Enter between them
(`q` at any pause stops safely). `python3 tools/lodestone/lodestone-install.py --walkthrough-only`
prints the whole procedure and touches nothing; `--dry-run` shows the steps during a dry run and
opens no port. This page is the same walkthrough with the source of every physical fact, and the
facts nobody has confirmed yet. The safety gates (dry run first, typing `FLASH`, a verified backup
before any flash) are unchanged; the walkthrough only explains what happens around them.

1. **Charge the radio and know its power switch.** Put the radio on charge and leave it there: a
   power cut mid-flash leaves the radio in its bootloader. Find the volume-knob power switch and
   the two small side buttons (they matter only at the flash step, below).
2. **Plug in the programming cable.** Kenwood-style two-pin 3.5 mm plug into the socket under the
   screwed cover on the radio's left side; USB end into the computer. Close Radtel's CPS, CHIRP,
   Lodestone Companion and serial terminals so the port is free.
3. **Pick the port in the installer.** It lists what it sees (`/dev/ttyUSB*` or `/dev/ttyACM*` on
   Linux, `/dev/cu.usbserial-*` on macOS, a COM port on Windows) and never opens a port by itself.
   Unplug and replug the USB end to see which name appears and disappears.
4. **The backup reader.** Before the backup the installer offers to load a read-only reader image
   through the stock bootloader. This overwrites the first stock application pages: the radio
   cannot be used normally again until stock or Lodestone is flashed. While the reader runs, the
   screen says "Backing up your radio" with a progress bar.
5. **While the backup runs,** keep the cable connected until the installer prints that the backup
   verified; a partial backup is refused later.
6. **The flash needs no keys.** At every power-on the stock bootloader listens about 200 ms for a
   start signal from the cable; the flasher sends it (and first asks the running firmware to
   restart). If the installer says it is waiting for the bootloader, power-cycle the radio while
   it waits. If that fails, the fallback from the flashing tools: hold the bottom two side buttons
   while switching the radio on and keep them held until the transfer starts. Keep the cable
   connected until the installer says the flash is done; when it finishes, the radio restarts into
   Lodestone by itself.
7. **After the flash,** wait for Lodestone's home screen. The cable may come back as a different
   port name; the installer asks and keeps the old name unless you type `c`. From here on it is
   safe to unplug whenever the installer is not sending anything.
8. **The memory upload** happens with Lodestone running, line by line; it stops at the first line
   the radio refuses, and everything before it stayed applied. Region and Callsign are not in the
   file: set them again on the radio (0 9 4 and 0 8 6) after the upload.
9. **If something failed:** with the cable still connected, restore stock from the recovery bundle
   the backup made (`stock-restore.BTF`: dry run first, then the real flash after you type `FLASH`;
   see [BACKUP.md, Returning to stock](BACKUP.md#returning-to-stock)). If the first reader
   transfer interrupted the backup, BACKUP.md's limited bootstrap recovery writes your original
   stock file back within its own bounds. The radio starts stock by itself after the restore.

## Where each fact comes from

| Fact | Source |
|---|---|
| Charge the battery first; use a reliable cable | `docs/lodestone/BACKUP.md` ("Before you start") |
| Kenwood-style two-pin 3.5 mm plug, left-side socket under a screwed cover; ships with the radio; tight fit, strain relief can foul the top cap | Community reports (RadioReference "New Radtel RT-950" threads). Not from any manual this project could load |
| UART link is 115200 8N1, no flow control, over the programming cable | `tools/flash.py:494`; independently measured in pe1hvh/chirp_radtel_rt950pro `docs/protocol.md`; reverse-engineered in Hertzz58/Radtel-RT950-Pro-Firmware `tools/README.md` |
| Port names the installer lists | `tools/lodestone/lodestone-install.py` (`candidate_ports`) |
| CH340-family Windows driver for common cables | Community driver notes (cruzerdlc/RT-950-950Pro-Editor README) |
| Close CPS/CHIRP/Companion/terminals first | pe1hvh/chirp_radtel_rt950pro `docs/protocol.md`; cruzerdlc README |
| Bootloader entry needs no keys: ~200 ms probe window at every power-on; the flasher floods probes, sends Ferrite link REBOOT, `reboot`, then the stock `PROGRAMBT9000U`/`UPDATE` sequence; power-cycle while it waits; the installer waits up to 30 s | `tools/flash.py:26-29,111-132,317`; bootloader probe window confirmed in `docs/lodestone/m0/VERIFY-BASE.md:62`; Radtel's own updater enters the bootloader the same way (Hertzz58, reverse-engineered from `RT-950_EnUPDATE.exe`) |
| Key fallback: holding the two bottom side buttons at power-on enters the bootloader (inputs PA12 and PE5) | `tools/flash.py:30`; `docs/lodestone/m0/VERIFY-BASE.md:25` (PA12/PE5 are the PF2/PF1 direct keys, from `firmware/src/board.rs:86-98`). Which case legends those are is not confirmed (below) |
| Reader screen says "Backing up your radio" with progress | `reader/src/main.rs:10-11` |
| The reader overwrites the first stock application pages (0x08003000-0x08040000); the bootloader itself (0x08000000-0x08002FFF) is never overwritten | `docs/lodestone/BACKUP.md`; `tools/flash.py` docstring; `docs/lodestone/m0/VERIFY-BASE.md:47,52` |
| The backup is verified against its manifest before anything flashes | `tools/lodestone/backup.py`, enforced by the installer |
| After the flash the radio restarts into Lodestone by itself; the port may re-enumerate with another name | `tools/flash.py` docstring; the installer's post-flash port question |
| Region and Callsign are not in the dump; set them again (0 9 4, 0 8 6) | `tools/lodestone/memexport.py` / installer step 6 note |
| Recovery: `stock-restore.BTF` dry run then real; bootstrap recovery for an interrupted first reader transfer | `docs/lodestone/BACKUP.md` ("Returning to stock", "Recovering before the backup is complete") |

## Not confirmed: check on the bench

- **Which physical buttons are the fallback bootloader keys.** The tools say the bottom two side
  buttons (PA12/PE5, the PF2/PF1 direct keys); Hertzz58's uploader names its fallback flag `--ptt`,
  which suggests a different button. Check on the bench which case buttons PF1/PF2 are and whether
  holding them at power-on enters the bootloader.
- **What the radio's screen shows in bootloader mode.** The bootloader is closed source; it draws
  with stock `BOOT_FONTS`, but what it displays is unknown.
- **How long the reader load, the backup and the flash take** on real hardware.
- **How the USB serial port re-enumerates after the flash restart** (same name or a new one).
- **Whether the accessory jack charges the radio** (the walkthrough says to use the charger).

These are listed in the bench checklist
(`outputs/lodestone-bench-handoff/bench-checklist-draft.md`, section "Flashing walkthrough checks").
