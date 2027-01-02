# Lodestone

![UNTESTED: experimental only](https://img.shields.io/badge/UNTESTED-experimental%20only-red?style=for-the-badge)

> [!CAUTION]
> **UNTESTED.** This firmware and app have never been bench tested on a real radio. They are published so the code can be read, built and tested in the simulator.
>
> - **Do not use it on a real radio.** It can transmit where or when it should not, damage the radio, or leave it unable to start.
> - **Use it at your own risk.** The author accepts no responsibility or liability for any damage, injury, loss of data, license violation, interference, fine or other legal trouble.
> - **There is no warranty of any kind.** See [LICENSE.md](LICENSE.md).
> - **Transmitting has rules.** You need a license for the band, and you alone are responsible for following your license, the band plan and the law where you are. If you go against this warning anyway, transmit only into a dummy load, never into an antenna, and use only a radio you are willing to lose.

The radio itself shows no such warning once Lodestone is installed; its boot screen says only "unofficial build".

Lodestone is an unofficial build based on Ferrite, the free firmware for the Radtel RT-950 Pro handheld radio, plus a planned Android companion app, Lodestone Companion. It is an unofficial build based on Ferrite and is not supported by the Ferrite project. It is a personal, noncommercial project: it is built for its owner's own radio, it is not for sale, and nothing here is offered as a product or a service.

**Status:** M0 (build, test and verify the unmodified Ferrite base) is done, and M1 (the Lodestone name and mark, slot roles, the power dial and two monochrome themes) is built and tested in the simulator on branch `lodestone/m1`. Nothing has been run on a radio: every screenshot in this manual is a simulator screen, not a photograph of a radio. Where this manual describes something Lodestone intends to add, it says **Planned**.

> **Safety notice.** Flashing a radio and transmitting are the owner's own decisions, made at the owner's own risk. Never transmit without the licence the band needs and without following the band plan and rules where you are. Back the radio up before you flash anything. The release images are unsigned (see [Deployment manual](#deployment-manual)).

Lodestone includes selected fixes through Ferrite 0.9.13, including a fix for GPS readings with too many digits. [Upstream](UPSTREAM.md#selected-safety-fixes) lists the contributors and commits.

The Lodestone companion app (Android) gives the same radios a rich interface: APRS screens with the stations list, message UI, car radar and traffic view, quick messages (edit the radio's nine canned texts or reset them to the factory defaults), contacts (add, rename and delete contacts by callsign and name), and the radio's auto reply settings (on or off, who it answers, the delay and the reply text).

## Compliance and bench testing

> [!WARNING]
> **Lodestone has not been tested for regulatory or spectral compliance.** Nobody has measured its spurious emissions or harmonics, inside or outside the amateur bands. We neither recommend nor warrant bench testing it or transmitting with it.

- If you bench test anyway, you do so at your own risk. Transmit only into a dummy load, and use an appropriate filter.
- The licensed operator is responsible for following their license and every rule that applies to them.

## Screenshots

Simulator screens (240 by 320 pixels, synthetic data, no real callsigns or locations). Every picture in this manual is a simulator screen, not a photograph. The full set, grouped by topic, is in the [screenshot gallery](docs/lodestone/SCREENSHOTS.md).

| ![Home, receiving](docs/lodestone/screenshots/sim/home.png) | ![SSTV receiving](docs/lodestone/screenshots/sim/sstv-receiving.png) | ![Band scope](docs/lodestone/screenshots/sim/scope.png) |
| --- | --- | --- |
| *Home, receiving* | *SSTV receiving* | *Band scope* |
| ![Home, daylight palette](docs/lodestone/screenshots/sim/home-day.png) | ![HF receive](docs/lodestone/screenshots/sim/hf.png) | ![APRS messages](docs/lodestone/screenshots/sim/aprs-messages.png) |
| *Home, daylight palette* | *HF receive* | *APRS messages* |

## Contents

- [User manual](#user-manual)
  - [The keys](#the-keys)
  - [Home, and slots A, B and C](#home-and-slots-a-b-and-c)
  - [Menus and the quick menu](#menus-and-the-quick-menu)
  - [First-run setup](#first-run-setup)
  - [Channels and zones](#channels-and-zones)
  - [Scanning and the band scope](#scanning-and-the-band-scope)
  - [Tones](#tones)
  - [Transmitting, and what stops it](#transmitting-and-what-stops-it)
  - [APRS](#aprs)
  - [KISS TNC over the cable and Bluetooth](#kiss-tnc-over-the-cable-and-bluetooth)
  - [FT-817 CAT control](#ft-817-cat-control)
  - [GPS and waypoints](#gps-and-waypoints)
  - [Satellites](#satellites)
  - [HF receive](#hf-receive)
  - [SSTV](#sstv)
  - [Other tools](#other-tools)
  - [Settings and palettes](#settings-and-palettes)
  - [PIN lock](#pin-lock)
  - [Backup](#backup)
  - [Lodestone Companion (Android app)](#lodestone-companion-android-app)
  - [What Lodestone has changed, and plans to change](#what-lodestone-has-changed-and-plans-to-change)
- [Deployment manual](#deployment-manual)
- [Developer manual](#developer-manual)
- [Roadmap](#roadmap)
- [Credits and licences](#credits-and-licences)

---

# User manual

This chapter describes what the firmware does today: Ferrite v0.9.8's features with Lodestone's M1 changes, which are marked **Lodestone**. It is written from Ferrite's source and its own README ([docs/upstream/FERRITE-README.md](docs/upstream/FERRITE-README.md)); nothing in it has been checked on a radio by Lodestone. Menu numbers are keys you press after MENU, for example `MENU 0 5 2` is MENU, 0, 5, 2. The firmware's own help screen (`#` on home) lists the same keys.

The radio's short feature list, from Ferrite's README: three slots (A, B and C) that receive at once, transmit on the tested bands (repeater offsets, tones, a crossband repeater, a timeout warning), channels and zones, scanning and a band scope, APRS (beacons, messages with acknowledgements, stations heard, digipeating, FX.25, KISS over Bluetooth or the cable), FM broadcast on any slot, HF receive (AM, SSB and CW), weather alerts (US and Canada) and GPS.

## The keys

Home screen keys, from the firmware's key card:

| Key | What it does |
| --- | --- |
| Knob | Tune, or step through channels |
| Left and right arrows | Change band, or zone |
| 0-9 | Type a frequency or a channel number |
| `*` | Mute the slot; also the decimal point when typing a frequency |
| ABC (the slot key) | Next slot: A, B, C |
| Hold ABC | Edit the slot |
| V/M | Switch between VFO and channel |
| Hold V/M | Zones |
| MENU | Quick settings |
| Hold MENU | Full menu (APRS options on the APRS slot) |
| MENU 0 | The full menu, by number |
| `#` | Help; also pauses the watch |
| Hold `#` | Key lock |
| Hold `*` | Quick menu |
| Hold BACK | Home, from anywhere |

The two side keys and the PTT keys:

| Key | What it does |
| --- | --- |
| SIDE1, tap | Monitor on or off |
| SIDE1, hold | Monitor while held |
| SIDE1 + knob | Squelch |
| SIDE1 + left or right | Clarifier |
| SIDE2, tap | Start or stop a scan |
| SIDE2, hold | Frequency counter |
| SIDE2 + knob | 1 MHz, or 10 channels |
| PTT A | Transmit on the active slot |
| PTT B | Transmit on slot B |
| PTT + SIDE2 | Tone burst |

Holding a digit on home runs a shortcut. The defaults, from the firmware's shortcut map (`MENU 0 9 1 2`): 0 home channel, 1 band scope, 2 TX power, 3 squelch, 4 watch on or off, 5 tones, 6 step, 7 shift, 8 offset, 9 copy between VFO and channel.

| ![The shortcut map (hold a digit on home)](docs/lodestone/screenshots/m1/shortcut-map.png) | ![The quick menu, green phosphor palette](docs/lodestone/screenshots/m1/menu-quick-phosphor.png) | ![The quick menu, daylight palette](docs/lodestone/screenshots/m1/menu-quick-day.png) |
| --- | --- | --- |
| *The shortcut map (hold a digit on home)* | *The quick menu, green phosphor palette* | *The quick menu, daylight palette* |

## Home, and slots A, B and C

Home shows the radio's three slots. Each slot has its own frequency or channel, so the radio can receive on two or three at once. The active slot is the large one; ABC moves the active slot on, and Hold ABC opens the slot's editor. On a VFO slot, pressing OK on the Mode cell opens the context-aware Modulation picker (FM, NFM, AM, NAM, WFM available; USB, LSB, CW shown as HF only), while the knob keeps its quick edit. In the screens below, slot A is a VFO, slot B is on a channel named "Club repeater", and slot C is scanning an airband zone.

When APRS, the tracker or KISS is on, slot C is taken over for packet: it moves to the APRS frequency (the region's default, for example 144.390 MHz in the US and Canada, 144.800 in Europe and the UK) and the slot shows "APRS" with its mode. A "Slot C held by Tracker" notice appears if you try to use it.

| ![Slot B large (a channel), A and C below](docs/lodestone/screenshots/m1/home-ch.png) | ![Slot A large, split transmit (SPLIT), B and C below](docs/lodestone/screenshots/m1/home-split.png) | ![Monitor on (MON), after a tap of SIDE1](docs/lodestone/screenshots/m1/home-monitor.png) |
| --- | --- | --- |
| *Slot B large (a channel), A and C below* | *Slot A large, split transmit (SPLIT), B and C below* | *Monitor on (MON), after a tap of SIDE1* |
| ![The slot editor (Hold ABC): mode, tones, offset, power, step, squelch, busy lock, reverse](docs/lodestone/screenshots/m1/home-edit.png) | ![Daylight palette](docs/lodestone/screenshots/m1/home-day.png) | ![Slot C held by the Tracker](docs/lodestone/screenshots/m1/aprsmode-locked.png) |
| *The slot editor (Hold ABC): mode, tones, offset, power, step, squelch, busy lock, reverse* | *Daylight palette* | *Slot C held by the Tracker* |

### Slot roles (Lodestone)

`MENU 0 1 7 5` **Slot roles** gives the three slots fixed jobs. It is Off by default, which keeps Ferrite's behaviour (the active slot is large, PTT keys it and its audio comes first). With it On:

- **A is the operating slot.** PTT A and the side connector's PTT always key slot A, whichever slot is active. A's audio comes first: when A is heard, it plays over B and C. A is always the large card on home.
- **B is the tracked slot.** A tap of SIDE1 latches the monitor on B (its card says MON) instead of on the active slot, so B stays open while you work on A; A's voice still comes first when it is heard. Holding SIDE1 opens B while held. PTT B still keys B.
- **C is the APRS slot**, as in Ferrite: APRS, the tracker or KISS take it over (see [APRS](#aprs)).
- ABC still moves the active slot (the one the knob, the arrows and the digits act on); the active slot keeps a blue border even when it is a small card.

| ![Slot roles on: A large](docs/lodestone/screenshots/m1/home-roles.png) | ![B active for the knob and monitored (MON); A stays large](docs/lodestone/screenshots/m1/home-roles-monitor-b.png) | ![PTT with B active keys A](docs/lodestone/screenshots/m1/transmit-roles.png) |
| --- | --- | --- |
| *Slot roles on: A large* | *B active and monitored (MON); A stays large* | *PTT with B active keys A* |

The status bar at the top shows the active screen's name, the clock, GPS and Bluetooth state and the battery. The bottom bar shows the keys that work on the current screen.

### Receive meter and Quick Panel

The large Home receiver card shows its receive signal level. Choose **Oldtimer** in `MENU 0 7 1` for a full-width analog S-meter. To leave the receiver level on screen by itself, tap **MENU (OK)** on a radio slot to open Quick settings, hold **MENU (OK)** there, press **#** twice to reach **Receive**, then press **MENU (OK)** on **Receive meter**. You can also open the meter from **Favourites** with **1** on a fresh settings profile. Press **EXIT** to leave the meter.

The simulator shows an original analog meter inspired by SPARK. A thin black needle moves across a cream dial. The tick marks and labels follow the receiver scale in 6 dB steps from S0 to S9. The arc turns red above S9.

On a radio slot, tap **MENU (OK)** to open Quick settings, then hold **MENU (OK)** there to open the Quick Panel. Use **\*** and **#** to browse **Favourites**, **Radio**, **Receive**, **APRS**, **Tools**, and **System**. Use the arrows to highlight an item and press **MENU (OK)** to open it. On a category tab, highlight an item and hold a digit **1** through **9** to save it to that key. On **Favourites**, tap a digit to open its item or hold the digit to remove it.

Open **Decoders > CW practice** (`MENU 0 4 5`) to practice Morse. Hold the **star key** for a straight key. Press **0** to cycle through Straight, Iambic A and Iambic B. In either iambic mode, **SIDE1** or **Left** plays a dit and **SIDE2** or **Right** plays a dah. **A/B/C** swaps the paddles. **Up**, **Down** and the knob set speed from 5 to 45 WPM. Use **1** for CQ, **2** for the configured callsign, and **3** for 73. **#** opens a custom draft, **OK** previews it, and **OK** again plays it locally. All three stored messages and the draft use the same timing. The radio scans the whole keypad twice before accepting a change, at 10 ms per scan when lit or 25 ms when dark. Physical paddle fidelity at the upper speeds still requires measurement.

The simulator draws every palette for every screen; the full set is in the [screenshot gallery](docs/lodestone/SCREENSHOTS.md). Home receiving, in every palette:

| Theme | Home receiving |
| --- | --- |
| Dark | ![Home receiving, Dark](docs/lodestone/screenshots/m1b/m1b-receive-dark.png) |
| Daylight | ![Home receiving, Daylight](docs/lodestone/screenshots/m1b/m1b-receive-day.png) |
| Night red | ![Home receiving, Night red](docs/lodestone/screenshots/m1b/m1b-receive-night.png) |
| Cyberpunk | ![Home receiving, Cyberpunk](docs/lodestone/screenshots/m1b/m1b-receive-cyber.png) |
| Green phosphor | ![Home receiving, Green phosphor](docs/lodestone/screenshots/m1b/m1b-receive-phosphor.png) |
| Amber | ![Home receiving, Amber](docs/lodestone/screenshots/m1b/m1b-receive-amber.png) |
| Old timer | ![Home receiving, Old timer](docs/lodestone/screenshots/m1b/m1b-receive-oldtimer.png) |

## Menus and the quick menu

MENU opens the quick menu for the active slot (squelch, TX power, mode, tones, offset, step, watch, channel, battery save). Press MENU 0 to open the full menu. Hold MENU (OK) inside Quick settings to open the tabbed Quick Panel. The full menu has nine groups, and every item has a number, so a path like `MENU 0 5 2` goes straight to a screen. Menu rows use the 12 px font. The 14 px font was taken out of the image to save flash, and the 12 px rows fit the same names and values with room to spare. No menu lost an item to the font.

| Group | Contents (from the firmware) |
| --- | --- |
| 1 Watch and scan | Watch, resume, priority check, range presets, skip list, scan options |
| 2 Channels | Browse, add a repeater, zones, what home shows for a channel, FM broadcast (0 2 5) |
| 3 Tools | Band scope, frequency counter, HF mode, crossband repeater, tone search, satellites, SSTV |
| 4 Decoders and alerts | SSTV capture, DTMF decode, popups, weather alerts, CW practice, SSTV watch |
| 5 APRS | Heard, messages, APRS mode, frequency, my station, beacon, digipeat, KISS port, advanced |
| 6 GPS and time | GPS, position, coordinates, units, time zone, clock (Clock format/GPS, read-only YYYY-MM-DD Date, Set by hand), waypoints, GPS off during, fixed position |
| 7 Display, sound, power | Theme, layout, display, backlight, sounds, LEDs, power saving, auto power off, menu timeout |
| 8 Transmit | Timeout, VOX, mic gain, end tone, DTMF, callsign and ID, busy lockout default, advanced, voice filters (TX high-pass, pre-emphasis, RX high-pass, de-emphasis) |
| 9 System | Keys and lock, connections, PIN and lock, region, squelch, SSB patch, setup and reset, advanced |

The four voice filters at `0 8 8 6` through `0 8 8 9` start on. Receive filter changes apply to ordinary slot listening. The crossband repeater keeps the stock receive filters on its input channel.

For FM voice, use `0 7 5 7` to switch the receive noise gate on or off. Off is the default, including when loading older settings. It can reduce pumping on weak speech at the cost of more hiss. On restores the stock gate. The change takes effect while listening. AM, APRS data and crossband reception keep their own settings.

Some numbers worth knowing, from the help screen: `0 2 1` channels, `0 2 3` zones, `0 2 5` FM broadcast, `0 3 1 6` band scope, `0 3 2` frequency counter, `0 3 3` HF mode, `0 3 5` tone search, `0 4 1` SSTV capture, `0 5 1` APRS heard, `0 5 2` messages, `0 7 2` home layout, `0 9 2 1` Bluetooth, `0 9 7 1` run setup again.

Lodestone drops five read-only screens that repeated data the phone app already shows: the event log viewer, receive diagnostics (the old Status page's last row), the About page, the key test and the status screen. The log itself stays: a decode or alert still raises a pop-up when Popups are on, still moves the home status bar's unread count, and is still read by the phone's Event log page over Link and shown on the cable terminal's Monitor page. Group 4 lost its Event log row, and group 9 lost its About row, so the menu above is shorter than the base firmware's.

| ![The full menu (MENU 0)](docs/lodestone/screenshots/m1/menu-top.png) | ![Group 5, APRS](docs/lodestone/screenshots/m1/group-5.png) | ![Group 9, System](docs/lodestone/screenshots/m1/group-9.png) |
| --- | --- | --- |
| *The full menu (MENU 0)* | *Group 5, APRS* | *Group 9, System* |
| ![The quick menu, night red palette](docs/lodestone/screenshots/m1/menu-quick-night.png) | ![The quick menu, cyberpunk palette](docs/lodestone/screenshots/m1/menu-quick-cyber.png) | ![Squelch for the active slot](docs/lodestone/screenshots/m1/squelch.png) |
| *The quick menu, night red palette* | *The quick menu, cyberpunk palette* | *Squelch for the active slot* |

## First-run setup

On first boot the radio runs a setup of eight pages, one question each. Every page has a default, so pressing OK repeatedly gives a working radio. OK goes to the next page, BACK to the previous one, and `#` skips to the summary. Each answer is saved at once. The callsign page, region page and the rest can be run again from `MENU 0 9 7 1`. The region decides which bands the radio may transmit on and defaults such as the APRS frequency. On Lodestone the first page is "Welcome to Lodestone" and says that it is an unofficial build based on Ferrite, not supported by the Ferrite project.

| ![Setup page 1: Welcome to Lodestone](docs/lodestone/screenshots/m1/setup-1-welcome.png) |   |   |
| --- | --- | --- |
| *Setup page 1: Welcome to Lodestone* |   |   |

| ![Setup page 2: callsign (may be left empty)](docs/lodestone/screenshots/m1/setup-2-callsign.png) | ![Setup page 3: region, and the Extend TX warning](docs/lodestone/screenshots/m1/setup-3-region.png) | ![Setup page 8: the summary](docs/lodestone/screenshots/m1/setup-8-summary.png) |
| --- | --- | --- |
| *Setup page 2: callsign (may be left empty)* | *Setup page 3: region, and the Extend TX warning* | *Setup page 8: the summary* |

## Channels and zones

Channels are saved frequencies with a name, a number, tones, offset and power. Zones group channels. Browse them with `MENU 0 2 1` (zones, all channels, per band, nearby by GPS distance, recent) and open a channel's actions (edit, rename, move, renumber, copy to slot, skip, delete; deleting asks first). Add a repeater with `MENU 0 2 2` (frequency, shift, tone, name). Zones are at `MENU 0 2 3` or by holding V/M. A zone has a name, an "in scan all" setting, "show on home", sort by distance, resume, dwell, and two priority channels. Hold 9 on home saves the current VFO as a channel (or copies a channel to the VFO).

To tune a frequency by hand, type digits: after three digits the decimal point comes by itself, `*` types it, and a tune outside the radio's ranges is refused with the ranges named (18-630 MHz and 756-1300 MHz).

| ![The channel browser](docs/lodestone/screenshots/m1/browse.png) | ![The zone list](docs/lodestone/screenshots/m1/zones.png) | ![One zone's settings](docs/lodestone/screenshots/m1/zone-edit.png) |
| --- | --- | --- |
| *The channel browser* | *The zone list* | *One zone's settings* |

### Channel packs, Nearby bank and the local zone

The radio's own **Channel packs** screen (`MENU 0 2 7`), its **Nearby bank** row and its **local zone** row are gone; the channel write guard stays, so a managed memory is still left alone by raw channel and settings writes. Lodestone Companion still generates the four US packs and the HearHam nearby bank on the phone (**More -> Channel packs**, **More -> Repeaters, Nearby Repeaters**) and writes the channels over Link, so the starter lists and the bank are still available; see the companion manual.

CHIRP's Duplex of "off" means the transmit is inhibited, so a repeater row with that field imports as a receive-only channel rather than a simplex one. An off flag word such as "OFF" in a CHIRP header now reads as off instead of being taken for on.

### Setup wizard (Lodestone Companion)

**More, Setup wizard** runs the radio's first-boot steps from the phone: it reads the radio's settings record over Link, shows the callsign to edit and the region to confirm, and writes the callsign back (only a matching read-back counts as saved). The region itself can only be changed on the radio (`MENU 0 9 4`): the radio refuses a region change over the link, so the wizard sends the region back unchanged and says where to change it. A callsign holds letters, digits, `-` and `/`, at most 10 characters; the wizard refuses anything else, as Radio settings does. Nothing here tunes a slot or transmits.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/setup-wizard-1-light.png" width="170" alt="Setup wizard, light"><br><img src="docs/lodestone/screenshots/companion/setup-wizard-1-dark.png" width="170" alt="Setup wizard, dark"><br><sub>Setup wizard</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*

## Scanning and the band scope

SIDE2 on home starts a scan on the active slot and opens the scan screen. The scan screen shows its target, the resume rule, where the scan is, its hits (when, what, how strong) and how many were skipped. During a scan: `*` skips the current hit for this scan, the up and down keys set the direction, `#` skips a channel for good, digits add or remove zones 0 to 9 from the scan, SIDE2 stops it, and BACK leaves the screen with the scan still running. The scan keeps its last 16 hits. Range presets (`MENU 0 1 4`) are named ranges to scan, and the skip list (`MENU 0 1 5`) holds the skipped frequencies. More scan options (pause time, direction, scan inputs, where a stopped scan returns to) are in the Advanced item of group 1.

On a channel scan each stop is received as its own channel: its mode, bandwidth and receive tone are tuned for that stop, and the slot's own settings return when the scan ends. A scan that stops itself on a hit with Resume "Stop" keeps that channel's settings and moves the slot onto the hit, so what you hear and what a key-up uses are the same channel.

The band scope (`MENU 0 3 1`, or hold 1 on home) sweeps around the active slot, draws bars above the noise floor and can optionally add a waterfall row. Left and right move the marker, the knob moves the centre, digits type a frequency, OK tunes the slot to the marker, and SIDE1 listens to the marker or the strongest signal. Its options are bars (default 60), step, sweep speed, trigger and waterfall row. The scope can also sit under slot A on home.

| ![The scan screen](docs/lodestone/screenshots/m1/scan.png) | ![The skip list](docs/lodestone/screenshots/m1/skip-list.png) | ![Range presets](docs/lodestone/screenshots/m1/range-presets.png) |
| --- | --- | --- |
| *The scan screen* | *The skip list* | *Range presets* |
| ![The band scope](docs/lodestone/screenshots/m1/scope.png) | ![Listening to a signal found by the scope](docs/lodestone/screenshots/m1/scope-listen.png) | ![The scope in the cyberpunk palette](docs/lodestone/screenshots/m1/scope-cyber.png) |
| *The band scope* | *Listening to a signal found by the scope* | *The scope in the cyberpunk palette* |
| ![The scope on home](docs/lodestone/screenshots/m1/home-scope.png) |   |   |
| *The scope on home* |   |   |

### Dual scan (Lodestone)

`MENU 0 1 6` **Dual scan** walks a channel scan's whole list on both chips at once: VHF stops on one, UHF on
the other, and it stops on a call on either band without retuning the other away. It is Off by default, because
it keeps both receivers on and costs more battery. While it runs, Watch is paused (the screen says so); PTT or a
menu stops the pause as usual, and ending the scan brings Watch back. A single-band zone scans as before.

### Slot B tracking

Open **MENU 0 1 7 6** from any slot. B Tracking keeps the eight most recent distinct B frequencies. It moves a returning hit to the front, updates its peak strength, and counts a continuous carrier only once. The selected row shows the last CTCSS or DCS tone the receiver recognized.

| Key | B Tracking action |
| --- | --- |
| **1** | Open B Spectrum with its waterfall. Left and right move the marker, SIDE1 listens, and OK tunes B in receive-only mode. |
| **2** | Start or reopen B's scan. On a channel scan, digits add or remove zones 0 through 9. BACK returns to B Tracking and leaves the scan running. |
| **3** | Temporarily skip the current B scan hit. |
| **4** | Search for CTCSS or DCS on the selected frequency. OK captures the displayed tone for receive. |
| **#** | Switch between recent hits and the three scratch memories. |
| **Hold 1, 2, or 3** | Copy the selected row to that scratch memory. |
| **OK** | Tune the selected frequency in receive-only mode. A matching hit can also open a repeater preview. |

SIDE2 on the scan screen stops the scan. The **Return** setting at **MENU 0 1 7 4** selects the start frequency or the last hit. Hits, scratch memories, and B Tracking's receive-only state are held in RAM for the running session.

The repeater preview labels a match **Observed** when it came from a programmed memory, **Imported** when it came from an explicitly marked offline record, and **Inferred** when it came from the regional offset rule. It shows the receive frequency, candidate transmit frequency and tone. Opening or dismissing the preview leaves B receive-only. Press OK on the preview to accept the shown transmit settings. Regular transmit checks still apply.

An offline list can be loaded through the existing console's text import. Use free channel numbers and add `imported rxonly` to the repeater records you want to tag and keep receive-only. For example, a test record in an offline load file is `ch 300 "Test repeater" 146.88 offset=-0.6 tone=88.5 imported rxonly`. End the file with `end`. The full source list can stay off the radio. The companion's demo-only subset send remains separate from this console import.

The simulator generates B Tracking, B Spectrum, candidate preview, scratch memory, and tone capture scenes across all nine palettes in `docs/lodestone/screenshots/m2/` (`m2-hits-dark.png` through `m2-tone-green-lcd.png`).

| ![B Tracking hits](docs/lodestone/screenshots/m2/m2-hits-dark.png) | ![B Spectrum and waterfall](docs/lodestone/screenshots/m2/m2-spectrum-dark.png) | ![Repeater preview](docs/lodestone/screenshots/m2/m2-candidate-dark.png) |
| --- | --- | --- |
| *B Tracking hits* | *B Spectrum and waterfall* | *Repeater candidate preview* |
| ![Scratch memories](docs/lodestone/screenshots/m2/m2-scratch-dark.png) | ![Tone capture in Green LCD](docs/lodestone/screenshots/m2/m2-tone-green-lcd.png) |   |
| *Scratch memories* | *Tone capture (Green LCD)* |   |

## Tones

Tone search (`MENU 0 3 5`) listens for the CTCSS or DCS tone in use on a signal and shows it when found. The tone picker (OK on the tone cell, or `MENU 4`) sets the receive and transmit tones apart, each a mode (Off, CTCSS, DCS-N, DCS-I) and a value, so every cross mode is a pair. Digits type a tone: 885 is 88.5 Hz, 1000 is 100.0 Hz; any CTCSS from 60.0 to 260.0 Hz and any DCS code D000 to D777 can be typed. `#` turns the tone off, OK keeps the change and BACK puts both back. A channel also has an end tone and tail elimination, each following the radio's setting or its own.

| ![Tone search: listening](docs/lodestone/screenshots/m1/tone-search.png) | ![Tone search: a tone found](docs/lodestone/screenshots/m1/tone-found.png) | ![The tone picker](docs/lodestone/screenshots/m1/tones.png) |
| --- | --- | --- |
| *Tone search: listening* | *Tone search: a tone found* | *The tone picker* |

## Transmitting, and what stops it

The transmit-capable build is the "tx" image; the "rx" (receive) image has transmit compiled out. Even in the tx image the firmware checks before it keys, and the radio's own task checks again. From the source verification in [docs/lodestone/m0/VERIFY-BASE.md](docs/lodestone/m0/VERIFY-BASE.md):

- At power-on the transmitter is held off before anything else runs, and a fault returns the radio to that safe state.
- Bands: transmit is allowed only inside the amateur bands of the region you chose in setup, unless Extend TX (`MENU 0 8 8 4`) is on, which allows 18-64, 136-174, 200-260 and 400-520 MHz limited to what the radio's calibration covers. Turning Extend TX on shows a warning first.
- Emergency frequencies (121.5, 243.0 and 406.0-406.1 MHz) need a deliberate second PTT press within 5 seconds, and are refused for automatic, remote, crossband and satellite transmit.
- Timeout: `MENU 0 8 1`, 30 to 600 seconds (default 120), including a 300 s (5 minute) choice also offered in the phone app, with an independent backstop 5 seconds later in the radio task. A timeout cuts transmit until PTT is released.
- Busy lockout per channel, receive-only channels, and refusal when the battery voltage is out of range (cut after 500 ms out of range).
- A duty-cycle limiter keeps long transmissions bounded.
- All PTT keys must be seen released after boot before any transmit is allowed.
- Calibration is checked at boot: the chip ID, a checksum of the calibration sector and the transmit windows. A failed check locks transmit, a band at a time or globally. Factory calibration and the bootloader's update area are never written.
- The 1.25 m band (200-300 MHz) is held to low power. Split transmit that would need the HF relay is refused.
- Dry TX (`MENU 0 8 8 5`) keeps the power amplifier off while everything else runs; it is a setting in the Advanced item of the Transmit group.

When a transmit is refused the radio shows why and, where there is one, the menu that fixes it.

While PTT is held, the Transmit screen stays put: hold BACK is a long D on air (DTMF-11) and leaves neither the Transmit screen nor a satellite's; a dialled call still ends with it. Home shows TX for a voice transmission too, until the unkey.

A command the Radio task never took (a full queue) is sent again, so a PTT release always stops the radio; a second PTT still held, or a PTT held as VOX ends, keeps the transmitter and the last release unkeys. A crossband repeater never runs on a slot APRS or KISS holds, and a beacon asked with Beacon Off is dropped rather than sent when Beacon is next turned on. The time-out ends a transmission on whatever screen is up, and it survives the 49.7-day clock round; an alert arriving while you transmit waits for the unkey.

**Bench testing experimental transmit modes.** Before flashing an experimental build, keep a known-good firmware image for your exact radio model and revision, along with that radio's backup. See [Going back to stock](#going-back-to-stock) for recovery. Before using any experimental SSB, CW or AM transmit mode on the air, verify it on the radio with a dummy load rated for the test frequency and power in place of the antenna. Check the RF output and confirm it stops when you release PTT or cancel sending.

**M14 CW.** The radio supports CW receive on HF bands and has a built-in CW practice mode. A host-only CW renderer is also available for testing transmissions without hardware.

**Power dial (Lodestone).** While transmitting, an analog-style dial under the slots shows the power level this key-up uses. Its arc carries the named steps LOW, MID and HIGH at the band's nominal watts (2 m: 0.5, 2.5 and 9 W; other bands 1, 5 and 10 W; 1.25 m is always Low), and the needle and the coloured arc stop at the level in use (green Low, amber Mid, red High). The radio cannot measure its own output, so the dial shows the nominal setting, not a measurement. "No TX" leaves the needle at zero. The dial is drawn in code.

| ![Transmitting (daylight palette)](docs/lodestone/screenshots/m1/transmit-day.png) | ![Transmitting (cyberpunk palette)](docs/lodestone/screenshots/m1/transmit-cyber.png) | ![Refused: outside the region's band](docs/lodestone/screenshots/m1/tx-refused-day.png) |
| --- | --- | --- |
| *Transmitting (daylight palette)* | *Transmitting (cyberpunk palette)* | *Refused: outside the region's band* |
| ![Emergency frequency prompt](docs/lodestone/screenshots/m1/tx-emergency.png) | ![Refused: split transmit needs the HF relay](docs/lodestone/screenshots/m1/tx-refused-relay.png) |   |
| *Emergency frequency prompt* | *Refused: split transmit needs the HF relay* |   |

## APRS

APRS runs on slot C. `MENU 0 5 3` sets the APRS mode: Off, Tracker (beacons only), On, or KISS. The frequency (`0 5 4`) defaults to your region's. My station (`0 5 5`) holds the SSID, symbol, comment, position source (GPS or a fixed position), ambiguity and Mic-E. Beacon (`0 5 6`) sets manual, timed or smart beaconing, an option to beacon after you transmit voice, power, telemetry in the comment (battery, temperature and power) and how often timed beacons carry your text. Digipeat (`0 5 7`) relays others' packets using WIDE1-1 (and optionally your callsign), with a 0 to 5 second wait. The fill-in rewrites only the next unused address. It skips third-party packets, packets sourced from your base callsign and paths that already name your exact station elsewhere. Advanced (`0 5 9`) holds the path, TX delay and level, FX.25 check bytes on transmit (0, 16, 32 or 64) and a shared-VHF setting for when slot A or B uses the same radio chip as slot C. The source verification lists what is and is not supported on air:

- Received: positions (plain and compressed, Mic-E), messages, acknowledgements and rejects, directed queries, CQ and QST notices, status and third-party messages to your callsign.
- Sent: position beacons (manual, timed or SmartBeaconing with fixed parameters), up to four outgoing messages at once of up to 67 characters with retries, automatic acknowledgements, an auto reply, and fill-in digipeating.
- Not implemented for transmit: compressed positions, objects and items, weather, standard telemetry frames, bulletins, queries, IGate and APRS-IS.

The Full digipeater evaluation build can use traced WIDE2-N, a one- or two-hop path limit, a duplicate window and an optional viscous delay. Viscous mode listens before forwarding and cancels when another station advances the same path. Full must be confirmed locally after each power-on, even when the Companion saved the preference. The heard list shows up to 40 stations. The compact TX evaluation image keeps native Link available with compression disabled. Regular builds withhold Full and keep existing Fill-in operation available. Disable digipeating before downgrading from a build that can store Full, because older firmware sees only the legacy Fill-in bit.

**Lodestone** sends with the destination ("tocall") `APZLDS`. Ferrite's registered tocall, `APZFER`, names Ferrite, so Lodestone does not use it; `APZ` is the APRS experimental block and `APZLDS` is not registered, so treat it as experimental. A status query (`?APRSS`) answers `>Lodestone v0.1.0` and a version query (`?VER`) answers `Lodestone v0.1.0`.

The heard list (`0 5 1`) shows stations newest first, with distance and direction when there is a position, and one station's page offers a message or saving it as a waypoint. Messages (`0 5 2`) holds sent and received messages and pages; the composer takes quick messages (nine of them, editable) or typed text with the phone-style keypad, and shows retries ("try 2/5").

A weather report that sends its humidity as three digits, as some stations do, reads as 100 percent rather than zero: the number after `h` is taken as it was sent, so `h100` is 100% and `h50` is 50%.

| ![Heard list](docs/lodestone/screenshots/m1/aprs-heard.png) | ![One station](docs/lodestone/screenshots/m1/aprs-station.png) | ![A received message](docs/lodestone/screenshots/m1/aprs-message.png) |
| --- | --- | --- |
| *Heard list* | *One station* | *A received message* |
| ![Messages](docs/lodestone/screenshots/m1/aprs-messages.png) | ![Composing a message](docs/lodestone/screenshots/m1/aprs-compose.png) | ![Composing with quick messages](docs/lodestone/screenshots/m1/aprs-compose-quick.png) |
| *Messages* | *Composing a message* | *Composing with quick messages* |
| ![Editing the quick messages](docs/lodestone/screenshots/m1/quick-messages.png) | ![Beacon settings](docs/lodestone/screenshots/m1/aprs-beacon-list.png) | ![The APRS card's options](docs/lodestone/screenshots/m1/aprsmode-card-menu.png) |
| *Editing the quick messages* | *Beacon settings* | *The APRS card's options* |

**ARISS (Simulated).** The APRS list's **ARISS** row opens a listen-only profile for the ISS packet channel: OK holds slot C on 145.825 MHz simplex and packets heard join the heard list, with no beacons, replies, digipeating or KISS traffic while it listens, and BACK puts slot C back exactly as it was. Nothing is saved: leaving the screen, another holder taking C (APRS mode, KISS, Tracker beacons, Pager), the satellite screen or Low Power Mode ends it, and entry is refused while any of those owns C. A second OK, confirmed once more, sends exactly one plain AX.25 position packet with only the `ARISS` path, through the usual clear-channel and transmit checks; it is never scheduled or retried, and PTT on C is refused while listening. The radio does not know whether the ISS is in range or whether you may transmit; that stays the operator's call.

**Car radar (Simulated).** The APRS list's **Car** row (the second from the end, with Packet last) shows what a driver can glance at: the nearest heard station big (callsign, symbol and age, range and compass bearing) and a small north-up plot of up to eight stations around the radio's own position, with the outer ring at the chosen radius and two rings inside it. The radius steps through 1, 2, 5, 10, 20 and 50 km with the knob and the up and down keys, starts at 10 km on each visit, and is not saved. The nearest station is shown even when it is outside the radius; the plot then reads "None in range". Stations with no position, or with coordinates off the globe, are skipped. Without a GPS or phone fix the screen says so and plots nothing. Hold MENU opens the APRS list; BACK leaves. The row is the tenth, so it has no digit key; use the knob. The view is receive-only: it never transmits, beacons, tunes the radio or stores a position, and it reads the heard list as it stands.

**Packet terminal (Simulated).** The APRS list's last row, **Packet**, opens a connected-mode AX.25 terminal over slot C. OK with no session opens the peer editor; OK there stores the peer, opens the session and dials it. The header shows the state (dialing `try n/6`, connected, releasing) and the peer, and the pane shows the transcript, oldest line at the top. Digits 1 to 9 send that line's stored text: 1 `L`, 2 `R`, 3 `S`, 4 `B` and 5 to 9 free lines, each up to 16 bytes, edited on the text-entry screen; a first OK on a free line stores it and later presses send it, an empty line clears it so the digit falls back to its default. 0 opens the editor and sends the line once, storing nothing. Every line goes out with the CR a connected-mode peer's line ends with. The knob and the up and down keys scroll the transcript (up is older), the dropped count shows how many lines the ring overflowed, and BACK releases the session with a DISC and leaves the peer editor for the next one. The terminal can send control frames to open or release a session. Scheduled APRS transmissions can still run. A packet waits for an idle transmitter. If the radio blocks or refuses a key-up, or fails to confirm it in time, the terminal drops that attempt. The AX.25 session controls retries. If the session closes or replaces a waiting frame, the old frame cannot start later or clear the new one. Entry is refused while KISS is on, Low Power Mode is on, another holder owns slot C, or no callsign is set. The last five peers are remembered in the APRS store.

**Band heatmap.** Press 5 on the B Tracking screen to see how active each band has been: one bar per band (HF, 6 m, Airband, VHF, Marine, 1.25 m, UHF) with its count, scaled to the busiest band. It reads only the last eight hits Tracking remembers, adding up how many times each of those frequencies came back, so the bars show recent activity, not all-time totals, and the screen holds no history of its own (the per-band totals are a 14-byte table made when the screen draws). A hit outside every listed band gets no bar; the header then says how many, for example "3 out of band", instead of "no hits". The view is receive-only: it never tunes, scans or transmits. BACK returns to Tracking.

**Fox hunt core, not on the radio yet.** Strength 0 through 9 maps to a pitch from 200 Hz to 800 Hz, and a fixed log stores strength, latitude, longitude and time for a later screen and the Companion map. This change does not add that screen, the tone, or the map.

**Bench tests.** Open More, Bench tests for local diagnostics and manual radio checks. **Save results** writes one JSON file through the Android file picker (`lodestone-bench-YYYYMMDD-HHMM.json`, `format: "lodestone-bench"`, `version: 1`) with every safe, radio, pending and recovery check once, its mark, seconds, evidence, free note and the read-only `bench`/`ui radio` **Read before**/**Read after** readbacks; **Share report** sends that file once it exists, and the plain-text report before then. Marks, notes and readbacks are written to the phone at once, so they survive rotation and an app kill until **Clear** is confirmed. R01 through R11 cover [cable recovery](docs/lodestone/BACKUP.md). B26 is a non-transmit Bluetooth ordinary-data throughput measurement: the operator records only the whole byte count and the duration in milliseconds of an ordinary data readback, and the report shows the computed B/s (unknown when either is missing or invalid); the dump contents are never recorded. B40 is the PA calibration check into a rated dummy load: confirm the dummy load in the screen, press PTT on the radio at each of the six points, read the hundredths of a watt on a wattmeter in line while the radio is not keyed, type them and save. B41 is the hold-BACK check into a dummy load: key up by hand, hold BACK and confirm the radio stays on the Transmit screen and keeps transmitting, then release PTT and hold BACK again for home, and confirm home says TX while a voice transmission is up. B43 to B47 are the release-path checks into a dummy load: a release always stops the radio, the last of two PTTs (or a PTT held as VOX ends) unkeys, a crossband repeater never runs on a slot APRS or KISS holds, a beacon asked with Beacon Off is dropped, and a time-out ends a transmission on any screen. Share the report to send results. Run `python3 tools/bench.py --suite cable-recovery --dry-plan` to list the manual checks. The command never contacts a radio. Record results in Companion.

**Amplifier calibration.** More, Amplifier calibration measures the PA into a rated dummy load and stores the curve in the radio's own CONFIG_FREE flash record, never the factory calibration or option bytes. The phone never keys: confirm the dummy load, then at each of the six points press PTT on the radio, read the watts on a wattmeter in line while the radio is not keyed, and type them. The radio drives each point at the factory Low level, keys at most 3 s per point, at least 10 s apart, for at most five minutes; any front-panel key or a link loss drops the carrier. A falling set or fewer than four points is refused with the reason. Only the person's local PTT keys it: a remote PTT during a session is refused, Cancel while keyed drops the carrier at once, and a second PTT inside 10 s is refused. The record is read back after a save, and the screen says Calibrated only then; Reset asks first and erases it, and the default curve is used, shown as Not calibrated.

**APRS message threads.** The Messages list groups messages by callsign-SSID, newest thread first. A thread opens with all of its messages, oldest first, up to the 496 the message ring holds, with one row for every callsign-SSID however many there are, and the new count in the list header is the number of unread messages the threads hold. Hardware verification is listed in `docs/lodestone/BENCH-TESTS.md`.

The Lodestone plan for APRS (inbox and outbox with threads, retries, scheduled beacons and telemetry) is in [Roadmap](#roadmap) and is **Planned**.

**Status-bar GPS mark (SBAR-7).** The bar's GPS mark follows `MENU 0 6 1` on the next frame instead of waiting for the GPS task's report, which arrives about once a second: Off clears the mark at once, On shows searching at once and then the fix when the task reports one, and Auto keeps the task's word (the module may be off).

**Firmware recovery.** Use the USB cable and factory loader. Keep a verified stock recovery bundle for each radio. A settings snapshot alone cannot restore firmware.

### Connected-mode AX.25 development
The host packet engine (`crates/ferrite-app/src/packet.rs`) owns one connected session: it takes the session's events and puts received peer data straight into a fixed scrollback ring, keeps the line being typed in a 128-byte builder that a successful send clears, and hands one outbound frame to the caller per `poll`, which leaves a frame already offered until the caller takes it (`take_frame`). A frame that does not fit the 128-byte wire buffer is dropped and draining continues with the next event, so a failed control-frame write cannot strand the data queued behind it. The radio's screen (M5 slice 3) drives it through `App`: one poll per tick, an outbound frame offered until the APRS task keys it, a release that keeps the engine until the session ends so the DISC reaches the peer, and a second session after BACK (the engine is a reinitialised static slot, not a once-per-boot singleton). Every line goes out with the CR a connected-mode peer expects, and the transcript splits on CR, LF and CRLF. Host tests cover connect, send and ack, scrollback wrap, peer data, send-then-type, the four-byte write-failure case, and the App-level loopback (dial, CR line ends, BACK, a second session, a frame not taken).


The `uaprs::conn` library implements modulo-8 connected-mode AX.25 with a four-frame window, a caller-driven clock, and bounded staging buffers. Out-of-sequence I-frames (a gap or a stale duplicate) are discarded with one REJ per sequence error and never reset the link, and an accepted I-frame with the poll bit is answered RR with the final bit (AX.25 v2.2 sections 6.4.4.1 and 6.4.2.1); RNR is sent only when a frame arrives before the last one was read. A session can run through up to two digipeaters (`Session::new_with_path`): its frames carry the path, replies use the route a peer’s connect request took, reversed, and a frame whose digipeaters have not all repeated it yet is ignored (AX.25 v2.2 sections 3.12.4 and 3.12.5). A bad N(R), a FRMR, an unexpected UA or a SABM received while connected resets the link instead of ending it (section 6.5): the session sends or answers SABM/UA, zeroes V(S), V(R) and its buffers, stays connected, and reports `Event::Reset` with whether data it had sent was lost; N2 unanswered polls and a DM still end the link. The radio’s APRS and KISS features continue to use their existing paths. Connected mode is available for host tests and future integration. A mock BBS (`digimodes/uaprs/tests/mock_bbs.rs`) runs the BBS side of a connected session in the host tests: scripted login (callsign prompt), list, read, send and logout flows with a prompt after every reply and long output sent in session-sized pieces, with a transcript, driving two `conn::Session`s across a wire that can lose, reorder or swallow frames on a script (dropped I-frames and RRs, REJ recovery after a lost middle frame with the link kept up, timer resends, a peer that never answers) so every exchange crosses as real SABM/UA, I-frame, RR, REJ and DISC/UA traffic that the tests also check frame by frame. It is the test partner for the on-radio BBS terminal and costs no radio RAM.

### Connected-mode AX.25 session (Companion, offline)

`companion/app/src/main/java/dev/lodestone/companion/session/Ax25Session.kt` is a host-only
connected-mode AX.25 session over the KISS port: SABM handshake answered by UA, I frames
acknowledged with RR, N3V retransmissions on a T1 timer, one outstanding frame, and an incoming
I frame accepted only for the next expected N(S) (a duplicate is re-answered, not delivered
twice). It talks to the radio through a `KissWire` interface, so nothing here drives hardware;
the session's tests run it against an in-process mock BBS. The radio stays a plain KISS TNC, so
FX.25 transmit is untouched. For now it is offline session logic only: no UI, no screen entry,
no transmit path, and no new dependency.

### Codec 2 call segments (Companion, offline)

The offline call store counts eight bytes per encoded frame. It keeps the newest clips that fit the byte limit and ignores an oversized arrival. Clearing the store removes its index and the clips it lists. An unreadable index prevents writes, and an incomplete frame is set aside for inspection.

`companion/app/src/main/java/dev/lodestone/companion/calls/` is the Codec 2 capture path
(slice 2): `Resample12to8` is a streaming exact 3:2 rational resampler (12 kHz receive frames to
8 kHz, low-pass about 3.6 kHz, its filter state kept across calls so a frame edge drops no sample),
and `CallSegmenter` turns the 8 kHz stream into call clips: it resamples, buffers into 160-sample
20 ms frames, encodes each through the `Codec2Encoder` interface (160 samples in, 8 bytes out at
3200 bps) and emits a `CallClip` when the squelch closes. A clip shorter than `minMs` (500 ms, a
kerchunk) is dropped, a clip is split at `maxMs` (120 s), and a slot or frequency change closes the
open clip and starts a new one. A call the radio ends (the squelch drops, the slot or frequency
changes, or the clip reaches `maxMs`) keeps its last whole frame as the end of the call. Only an
explicit `closeCurrentClip()`, which a later slice will call when the user ends the call, pads a
trailing partial frame of more than 40 samples and encodes it. Everything is plain Kotlin against
a small encoder interface: the JNI Codec 2 binding is
slice 1's work and nothing here drives hardware, so the tests run it against a fake encoder. This
slice carries no audio source and no UI yet (slices 3 and 4), so the segmenter has no caller in the
app today.

## KISS TNC over the cable and Bluetooth

Ferrite includes a KISS TNC, and Lodestone keeps it in every build. With APRS mode set to KISS, a host program can send and receive any AX.25 frame of 15 to 328 bytes (without the checksum) at 1200 baud through the radio. The port is chosen with `MENU 0 5 8`: the programming cable (115200 baud by default) or Bluetooth (the Bluetooth link must also be on, `MENU 0 9 2 1`). The simulator does not work as a KISS TNC. A host frame longer than 328 bytes is dropped and counted like any other dropped frame, so the decoder keeps running rather than stopping at a buffer one byte too small.

What Lodestone changed (**Simulated**: built and tested on a host and in the simulator's test code; nothing is verified on a radio until the owner tries it, and no frame has been sent over the air):

- **A real transmit queue.** The radio holds up to 8 frames from the host (the base held one and dropped the rest without a word). Frames go out one at a time, in order, each waiting for a clear channel. Each frame keeps the TXDELAY and TXTAIL that were set when it arrived. A ninth frame, while 8 wait, is refused and counted.
- **TXTAIL (command 4) is honoured.** The flags after a frame follow the host's value (10 ms units, 1.5 flags per unit), kept between 3 flags (the base's fixed tail, and what a value of 0 gives) and 40 flags (about 267 ms). The radio's own APRS frames keep 3.
- **0xFF (Return) leaves KISS mode.** The host sends `C0 FF C0`; the radio behaves as if APRS mode (`MENU 0 5 3`) were set to Off: slot C goes back to you, the waiting frames are discarded, and a "KISS off" notice appears. The port in `0 5 8` is kept for the next time KISS is turned on.
- **Dropped frames are reported in the event log**, not in the KISS stream (a standard client would not understand extra bytes). A frame can be dropped because the queue was full, because slot C stayed busy for 5 seconds (counted from when the frame is next to go, so the frames behind it keep their own 5 seconds), because the radio refused to key up, or because the host sent fewer than 15 bytes. The event log (read with the link protocol's log read, or watched on the cable terminal's Monitor page) gets one line from "KISS dropped" at most every 5 seconds, for example `2 full, 1 busy (7 in all)`: the counts since the last line by reason (full, busy, refused, short), then the total since power-on. A host that needs to know whether a frame went out should leave room in its own pacing and check this log.

Limits that remain:

| Limit | Note |
| --- | --- |
| Port 0 only; commands handled: data, TXDELAY, P, SLOTTIME, TXTAIL, Return | FULLDUPLEX (5) is read but the radio stays half duplex; SETHARDWARE (6) does nothing |
| Frames of 15 to 328 bytes (without the checksum) | Shorter frames are counted as dropped; a longer frame is dropped too, instead of ending the decoder |
| KISS transmit skips FX.25 | Unchanged |
| The host is not told when a frame has gone out | Counts of sent and heard frames are on the APRS card |
| No on-radio connected-mode AX.25 or mailbox: a connected session is the host's job | Connected mode is the later packet milestone (M5) |

Bluetooth in the base is a BT513 transparent serial bridge that advertises as "walkie-talkie", with a data characteristic on service 0xFFE0 (0xFFE1). The firmware does not configure the module. With a PIN lock on, the radio's host link asks for the PIN over Bluetooth; there is no pairing prompt and no encryption on the radio's side.

| ![The APRS slot in KISS mode, on the home screen](docs/lodestone/screenshots/m1/aprskiss-card.png) | ![The same card, large](docs/lodestone/screenshots/m1/aprskiss-card-big.png) | ![Link status (MENU 0 9 2)](docs/lodestone/screenshots/m1/link-status.png) |
| --- | --- | --- |
| *The APRS slot in KISS mode, on the home screen* | *The same card, large* | *Link status (MENU 0 9 2)* |

## FT-817 CAT control

Lodestone adds an opt-in Yaesu FT-817 CAT subset (**Simulated**: verified with host unit tests and Hamlib `rigctl -m 1020` against the simulator over both PTY cable and TCP-bridged Bluetooth paths; on-radio serial 8N2 framing and physical BLE behaviour require hardware testing).

- **Selection (`MENU 0 9 2 4`, Off at boot):** Choose `Off`, `Cable`, or `Bluetooth` locally on the radio (`remote` key/terminal control is refused). Only one transport holds CAT at a time; selecting CAT is refused if KISS or an active native Link/terminal session holds that port. Turning CAT off, switching transport, locking the radio, disabling Bluetooth, or 120 seconds of inactivity releases the session and clears partial frames and queued replies.
- **Bluetooth PIN rule:** Bluetooth CAT is unavailable while the radio PIN lock (`MENU 0 9 3`) is enabled, because BT513 presents a transparent UART stream with no CAT PIN challenge or firmware peer identity. Wired `Cable` CAT remains available under PIN lock. The Companion's native Link is unaffected: it gives the PIN over `AUTH` (LINK-30), and with Phone PTT (`0 9 2 6`) on, a Bluetooth hold-to-talk press is accepted only while that PIN lock is on.
- **Framing:** Cable CAT configures the programming UART for `9600` baud `8N2` on entry and restores `115200` `8N1` on exit while honouring speaker-mic quiet restrictions. Bluetooth CAT leaves BT513 MCU UART timing untouched and requires a client-side BLE-to-PTY bridge for serial tools such as `rigctl`.
- **Supported commands (5-byte FT-817 frames, 10 Hz BCD, VFO A/B only):** `01` Set Frequency, `03` Read Frequency/Mode, `07` Set Mode (`04` AM, `08` FM), `81` Toggle A/B VFO, `00 55 00 00 BB` synthetic VFO A/B state query (`00 00` for A, `01 00` for B; note older Hamlib `4.5.5` queries `00 54 00 00 BB`, which is rejected under this `00 55`-only scope, while upstream Hamlib `49d0aeb3d6c6f2dd78623f973e057869ee8fa374` / `5.0.0~git` queries `00 55 00 00 BB` and completes all VFO operations), `E7` RX Status (low nibble S-meter `0..15`, bit 7 closed squelch), `F7` TX Status (`FF` idle, `00` keyed).
- **Refused / unsupported operations:** PTT opcodes (`08`, `88`) are unconditionally rejected and emit no transmit command. General EEPROM/memory reads or writes (`BB` addresses other than `00 55 00 00`), LSB/USB/CW mode writes on A/B VFOs, split, power, and calibration opcodes are rejected without mutating state. Writes are also refused while transmitting, locked, channel-only, held by APRS, scanning, off, or when slot C is active.

## GPS and waypoints

The GPS has an off, auto (when needed) and on setting (`MENU 0 6 1`). The position page (`0 6 2`) shows fix type, satellites, accuracy, fix age, position, grid square, altitude, speed, heading and UTC; its second page draws the sky view and signal bars. `#` marks a waypoint at the current position on every page. The waypoint list (`0 6 7`) shows each waypoint's distance and bearing, and going to one opens a compass. Coordinates can be shown as decimal, degrees and decimal minutes, degrees minutes seconds or a grid square; units, time zone and clock format are settings in the same group. The radio has no real-time clock: time comes from GPS or is set by hand.

| ![GPS position](docs/lodestone/screenshots/m1/gps-position.png) | ![GPS position, moving](docs/lodestone/screenshots/m1/gps-position-moving.png) | ![GPS sky view](docs/lodestone/screenshots/m1/gps-satellites.png) |
| --- | --- | --- |
| *GPS position* | *GPS position, moving* | *GPS sky view* |
| ![Waypoint list](docs/lodestone/screenshots/m1/waypoints.png) | ![Going to a waypoint](docs/lodestone/screenshots/m1/waypoint-go.png) |   |
| *Waypoint list* | *Going to a waypoint* |   |

## Satellites

The default firmware reads pass times from the phone. In the companion’s **Satellites** screen, use the radio’s GPS fix or fixed position and tap **Send**. The phone includes the earliest pass that has yet to end for each selected satellite, up to 32 satellites. The phone lists these passes in order of rise time and removes them as they end; the radio keeps them and tunes to the next one. Sync again to refresh the list or after changing location.

Each satellite record still takes 152 bytes. Without a position or a matching pass, the phone sends the satellite alone. The summaries contain times, peak elevation and rise and set directions. They carry no live pointing samples. Older firmware can discard the summary, in which case the companion reports a readback mismatch.

The simulator and firmware builds with `sat-predict` still calculate passes. Satellite mode (`MENU 0 3 6`) opens the pass page on the next pass the phone sent: a countdown, Doppler-corrected downlink and uplink, a transponder choice and the sky plot. Left and right trim the downlink by 100 Hz, `#` sets an alarm, and PTT sends on the uplink. The pass list and the pointing view live in the Companion (lode-slim-13).

Hold MENU on a satellite page for **Auto-track** (row 7, Off by default) and **RX step** (row 8). Set an alarm with `#` as usual. With Auto-track On, an idle radio on Home opens the armed pass up to 15 seconds before rise and tunes to the rise frequency. At 15 seconds after set, it returns Home when unkeyed, keeping the current slot if you changed it during the pass. After return or BACK, Auto-track shows **On (re-arm)** until you set an alarm again. Auto-track itself does not transmit.

With squelch closed, the downlink retunes after 250 Hz of drift. With squelch open, choose 1,000 Hz (default), 500 Hz, 250 Hz or 2,500 Hz; automatic retunes are at least two seconds apart. While transmitting, automatic downlink retunes require at least 1,000 Hz of drift. The retune timing and open-squelch audio still need a radio bench check.

In Lodestone Companion (**More, Satellites**), the pass list filters by satellite, marks active passes with `UP` and a countdown, and opens a receive-only Pass and Pointing view for any pass: a north-up polar sky plot with flown and upcoming track, Doppler-corrected downlink and uplink frequencies with transponder selection, a pass timeline, and a pointing page showing azimuth, 16-point compass, motion rate, elevation trend, magnetic or true compass bearing, and offset from the sun. Nothing in the app keys or transmits.

| ![A pass about to rise](docs/lodestone/screenshots/m1/sat-pass-before.png) | ![A pass overhead](docs/lodestone/screenshots/m1/sat-pass.png) |   |
| --- | --- | --- |
| *A pass about to rise* | *A pass overhead* |   |

## HF receive

HF mode (`MENU 0 3 3`) receives everything below 64 MHz on one screen: AM, with USB, LSB and CW once the SSB patch is installed (`MENU 0 9 6`; the patch must come from your own stock firmware file, see Deployment), through the broadcast receiver chip and, for 18-64 MHz, the main receiver chip through a relay. While HF mode is open, every other receive function pauses (the status bar shows this). On Auto gain the SI4732 HF and SSB path (HF below 18 MHz, and USB, LSB and CW up to 30 MHz) also guards against clipping: counted audio clips or a hot audio peak trim that chip's audio level first, and a strong front end, or clipping that persists at the floor, raises its RF attenuation; both hold and recover slowly when the band quietens. The main receiver chip's HF path (18-64 MHz) has no such guard, and a fixed gain setting leaves both alone. Keys: the knob or up and down tune by the step (SIDE2 + knob moves 1 MHz), left and right change the step, short SIDE2 opens the Modulation picker (FM, AM, USB, LSB, CW with availability reasons; OK sets, BACK cancels), SIDE1 changes band, `*` and `#` narrow or widen the filter, digits type a frequency, hold 3 or 1 seeks, hold 4 sets the AGC, hold 7 opens the recent list, hold 9 saves a channel, and BACK leaves.

| ![HF mode (the 40 m band)](docs/lodestone/screenshots/m1/hf.png) | ![HF mode, AM, with its key grid](docs/lodestone/screenshots/m1/hf-am.png) | ![HF options](docs/lodestone/screenshots/m1/hf-menu.png) |
| --- | --- | --- |
| *HF mode (the 40 m band)* | *HF mode, AM, with its key grid* | *HF options* |

## SSTV

SSTV (slow-scan television) sends and receives still pictures over FM voice audio. The manual SSTV screen is Ferrite's feature (`MENU 0 3 7`); this section describes it from the source (`crates/ferrite-app/src/screens/sstv.rs`, `crates/ferrite-app/src/sstv.rs`, `crates/ferrite-core/src/sstv.rs`, `digimodes/usstv/`, `firmware/src/tasks/sstv.rs`). The screenshots are simulator screens with a synthetic test pattern; the simulator has no SSTV decoder or transmitter, so the decoder's events and the key-up were fed to the screen as the firmware does. Nothing here has been tried on a radio by Lodestone.

**Modes.** Received: Robot 36, Martin M1, Martin M2, Scottie S1, Scottie S2, Scottie DX, PD50, PD90 and PD120 (`digimodes/usstv/src/mode.rs`). Sent: Robot 36, Martin M1, Scottie S1, PD90 and PD120. The VIS codes and the timings come from JL Barber (N7CXI), *Proposal for SSTV Mode Specifications*, Dayton SSTV forum, 20 May 2000, which the paper's author offers "for use or publication by anyone who finds them useful" (see [Credits and licences](#credits-and-licences)); no code or text of the paper is copied, only the numbers. PD180 is not received: its picture is 640 by 496 and the storage holds 320 by 256. Pictures are 320 pixels wide, up to 256 lines; PD120 sends its 496 lines resampled from the stored picture's full height (a 248-line picture gives two sent lines per stored line), so it carries the stored detail, not native 640-by-496 detail, and at 128 seconds it needs a transmit timeout of 150 seconds or more. Scottie DX is the slowest at 269 seconds, so it too needs a long transmit timeout if it is ever sent.

**Opening the screen.** `MENU 0 3 7` opens it on the active slot. It is refused while transmitting ("not keyed") or while the crossband repeater runs ("stop repeater first"). Opening it stops any scan (a scan moving the slot would cut a picture) and pauses the watch, so the active slot is the one listened on. While the screen is open with the watch on, the third line under the picture says so ("Watch paused", or "Mode: Robot 36, watch paused" once a mode is picked) instead of the listening line. The screen first shows the test card, then the newest picture received.

**Receiving.** The decoder listens on the active slot all the time the screen is open; the third line under the picture says "Listening on A, 146.520" (the slot and its frequency). In Auto (the default) the picture's VIS header picks the mode. `#` picks a mode by hand instead, one press at a time: Robot 36, Martin M1, Scottie S1, PD90, PD120, Martin M2, Scottie S2, Scottie DX, PD50, then Auto again. The first five profiles keep their saved numbers. The decoder then waits for that mode's next line sync ("Robot 36, waiting for sync"). The capture profile (`MENU 0 4 1`) is that same choice kept in settings: opening the screen starts from it, and the watch below waits for that one mode too. `#` still steps on from wherever the profile put it, for that picture only. While a picture comes in, its lines are drawn as they arrive and the lines under it say the mode and "Line 110 of 240"; the squelch is held open for the picture (a squelch closing for a moment would cut it) and released when it ends. When it ends the toast says "Picture saved" with the mode, or "Signal lost" if it stopped early. Leaving the screen while a picture is coming in ends it there, kept and marked incomplete.

**Receiving with the screen closed.** Turn on SSTV watch with `MENU 0 4 6`. It defaults to Off. A fresh carrier on the active slot's normal, tone-qualified audio starts a 12-second search for a VIS header. When squelch closes, a fresh quiet reading on that same receiver rearms the watch. The next capture still requires normal audio on a new carrier. The decoder uses the audio clock. Other decoder requests take priority during the search. A picture already being received can finish before APRS resumes. After the header and rows reach flash, the watch shows the saved-picture toast without opening the screen or changing monitor. If a write fails, the old pictures stay in place. Eight seconds without a new line ends a stalled picture.

The watch keeps one erased receive slot ready, leaving room for two saved pictures. It writes into that spare. After saving the last line and finishing the header, it erases the oldest other picture if it used the last spare. The lowest stored sequence number is oldest, with the lower slot number breaking ties. Enabling the watch also prepares a spare if every receive slot is occupied. A VIS arriving during that erase is skipped. An interrupted capture leaves an incomplete slot. A Link DATA read, including a Companion PNG export, can overlap an erase by the watch or by the manual screen.

**Where pictures are kept.** The radio's SPI flash holds four picture slots: slot 1 holds a picture to send (the web app writes it over the cable or Bluetooth; on the radio it reads "To send 1: empty" until then) and slots 2 to 4 hold received pictures. On the manual screen, a new picture goes into an empty receive slot, or over the oldest; that slot is erased ahead of time (as the screen opens and as each picture ends) so a picture never waits for an erase. Each received picture keeps its mode, the time, the frequency, how many lines came in and whether it was whole ("incomplete" otherwise). `◀` and `▶` (or the knob) step through the pictures and the test card, newest received first. Pictures survive power-off; the web app can read them out over the link.

**Sending.** `OK` on a picture (or on the test card) opens the Send page: the knob picks the mode, and the lines say "Send in Martin M1" with how long it takes and the slot and frequency it goes out on. `OK` sends, `BACK` goes back. `OK` on an empty slot says "Nothing to send". The test card is drawn on the radio: colour bars, your callsign large in the middle ("NO CALL" when none is set), the LODESTONE wordmark and a grey ramp.

What is checked before it transmits:

- The picture must fit the transmit timeout (`MENU 0 8 1`): a mode that takes longer is refused with "Too long" and the seconds of both.
- The checks every automatic transmission has (`auto_tx`): not on an emergency frequency, a callsign set (any length: the picture draws it), and the same refusals as PTT (outside the region's bands, calibration, a receive-only channel, and the rest in [Transmitting](#transmitting-and-what-stops-it)). A refusal shows as a toast, "SSTV not sent:" and the reason. It is refused too while a remote PTT session over the link holds the transmitter.
- Then the slot is keyed as a data transmission at the slot's power, with the band plan sent to the Radio task, which checks again and can still refuse. The send waits up to a few seconds for the store's queued work (a slot's erase) so the picture's rows can be read as it goes.

While it goes out, the screen shows the picture at half size, "Sending Martin M1" with the slot and power, the transmit frequency, a progress bar, "Line 100 of 256" and the time left. `BACK` stops it ("SSTV stopped"); the end says "SSTV sent". If the transmit timeout or the battery check cuts the key-up, the picture stops too. The power dial of the voice transmit screen is not shown here.

**Keys.**

| Screen | Keys |
| --- | --- |
| Viewing and receiving | `◀` `▶` or the knob: the previous or next picture. `OK`: the Send page. `#`: the receive mode (Auto, or one by hand). `BACK`: leave (a picture coming in ends, kept as incomplete) |
| Send page | The knob or `◀` `▶` `▲` `▼`: the mode. `OK`: send. `BACK`: back to the picture |
| Sending | `BACK`: stop |

**Timings and limits.** A picture's time on air is its mode's lines plus the VIS header (about 0.9 s); Martin M1, the longest sent, takes 1:56 (the Send page shows each mode's time before you send). With the default transmit timeout of 120 s every send mode fits; a shorter timeout refuses the longer modes. Three received pictures are kept; the fourth received overwrites the oldest. Received pictures are shown at three quarters (240 by 192 for 256 lines); a picture being sent at half size (160 by 128).

| ![The SSTV screen as it opens: the test card](docs/lodestone/screenshots/m1/sstv-start.png) | ![A Robot 36 picture coming in, line 110 of 240](docs/lodestone/screenshots/m1/sstv-receiving.png) | ![The picture received and saved](docs/lodestone/screenshots/m1/sstv-received.png) |
| --- | --- | --- |
| *As it opens: the test card* | *A Robot 36 picture coming in* | *Received and saved* |
| ![The Send page: Martin M1, its time and the slot](docs/lodestone/screenshots/m1/sstv-send.png) | ![Sending: the picture at half size, the progress and the time left](docs/lodestone/screenshots/m1/sstv-sending.png) | ![Receiving, daylight](docs/lodestone/screenshots/m1/sstv-receiving-day.png) |
| *The Send page* | *Sending, with its progress* | *Receiving, daylight* |
| ![Received, night red](docs/lodestone/screenshots/m1/sstv-received-night.png) | ![The Send page, cyberpunk](docs/lodestone/screenshots/m1/sstv-send-cyber.png) | ![Sending, green phosphor](docs/lodestone/screenshots/m1/sstv-sending-phosphor.png) |
| *Received, night red* | *The Send page, cyberpunk* | *Sending, green phosphor* |
| ![Opening, amber](docs/lodestone/screenshots/m1/sstv-start-amber.png) | ![Receiving, green phosphor](docs/lodestone/screenshots/m1/sstv-receiving-phosphor.png) | ![Sending, daylight](docs/lodestone/screenshots/m1/sstv-sending-day.png) |
| *Opening, amber* | *Receiving, green phosphor* | *Sending, daylight* |

Every SSTV screen in every theme is in [docs/lodestone/screenshots/m1/](docs/lodestone/screenshots/m1/) as `sstv-<screen>-<theme>.png` (no suffix for dark).

**Planned (M4).** A capture profile, timed capture metadata, a gallery, export, and an Android prepare-and-send path (the phone prepares the picture and the radio sends it), with a pause indication. None of it exists yet.

## Other tools

These exist in the base firmware and are covered by its own manual, not repeated here: frequency counter (`MENU 0 3 2`), crossband repeater (`0 3 4`), DTMF dialer and memories (16 memories), FM broadcast on any slot, and weather alerts (SAME). Every decode and alert still raises a pop-up when Popups are on, marks the home status bar's unread count, and stays in the store for the phone's Event log page over Link.

The radio itself no longer decodes radiosondes: the Radiosonde RX screen, its group-4 settings row and the decoder and its tables are gone. Lodestone Companion decodes the sonde from the phone's own audio input instead (receive only, nothing stored); see **More -> M10 radiosonde** in the companion manual.

| ![The band scope, amber](docs/lodestone/screenshots/m1/scope-amber.png) | ![The DTMF dialer](docs/lodestone/screenshots/m1/dtmf-dialer.png) |   |
| --- | --- | --- |
| *The band scope, amber* | *The DTMF dialer* |   |
| ![The crossband repeater, ready](docs/lodestone/screenshots/m1/xb-ready.png) | ![A weather alert](docs/lodestone/screenshots/m1/alert.png) |   |
| *The crossband repeater, ready* | *A weather alert* |   |

## Settings and palettes

**MCU clock** (`MENU 0 9 8 3`). In Dynamic mode outside Low Power Mode, a screen redraw that takes more than half a second at 24 MHz requests a faster clock for the next five seconds. Before switching speeds, the radio gives each serial port up to 250 ms to finish sending. If a port times out, the radio keeps its current speed and tries again later. When restarting or turning off a port, the radio waits for the current byte only, then proceeds even if the wait times out.

Theme (`MENU 0 7 1`) offers **Dark**, **Daylight**, **Night red**, **Cyberpunk**, **Green phosphor**, **Amber**, **Oldtimer**, **Green LCD** (reflective light green background with dark olive ink), and **Custom** (the semantic monochrome engine driven by the 12 contrast-checked hue presets under `MENU 0 7 3 4` **Theme colour**): one hue, with meaning carried by brightness, shape and words (text and the accent full, lines and hints dimmer, transmit and alerts brighter with a touch of white). Layout (`0 7 2`) chooses what home shows. Display (`0 7 3`) sets S-meter, power-on text, boot screen, and Theme colour (for Custom). In Clock (`MENU 0 6 6`), **Clock** selects 12/24 h and GPS time (`0 6 6 1`), **Date** is a read-only `YYYY-MM-DD` local date or `--` when unset (`0 6 6 2`, not in terminal `dump`), and **Set by hand** opens entry (`0 6 6 3`). Backlight (timeout, brightness, wake, key light), sounds, LEDs, power saving (Battery Save, Low Power Mode and the battery level that turns it on automatically), auto power off and menu timeout share group 7. Everything else is in group 9; `MENU 0 9 7` resets or reruns setup, and `MENU 0 9 8` is Advanced, which holds squelch, calibration, the terminal colour and the MCU clock. Holding `#` locks the keys. **Oldtimer** gives the large Home receiver card a full-width analog S-meter.

| ![Dark](docs/lodestone/screenshots/m1/home-ch.png) | ![Daylight](docs/lodestone/screenshots/m1/home-day.png) | ![Night red](docs/lodestone/screenshots/m1/home-night.png) |
| --- | --- | --- |
| *Dark* | *Daylight* | *Night red* |
| ![Cyberpunk](docs/lodestone/screenshots/m1/home-cyber.png) | ![Green phosphor](docs/lodestone/screenshots/m1/home-phosphor.png) | ![Amber](docs/lodestone/screenshots/m1/home-amber.png) |
| *Cyberpunk* | *Green phosphor (Lodestone)* | *Amber (Lodestone)* |
| ![Transmitting, green phosphor](docs/lodestone/screenshots/m1/transmit-phosphor.png) | ![Quick menu, amber](docs/lodestone/screenshots/m1/menu-quick-amber.png) | ![Transmitting, amber](docs/lodestone/screenshots/m1/transmit-amber.png) |
| *Transmitting, green phosphor* | *Quick menu, amber* | *Transmitting, amber* |
| ![Green LCD theme](docs/lodestone/screenshots/theme-extras/home-green-lcd.png) | ![Custom Cyan](docs/lodestone/screenshots/theme-extras/home-custom-cyan.png) | ![Custom Yellow](docs/lodestone/screenshots/theme-extras/home-custom-yellow.png) |
| *Green LCD* | *Custom (Cyan hue)* | *Custom (Yellow hue)* |
| ![Display menu](docs/lodestone/screenshots/theme-extras/display-menu.png) | ![Clock menu](docs/lodestone/screenshots/theme-extras/clock-menu.png) |   |
| *Display menu (`MENU 0 7 3 4` Theme colour)* | *Clock list (`MENU 0 6 6`)* |   |

### The boot screen (Lodestone)

The boot screen shows the LODESTONE name and the version as text. Under the name: Lodestone's version with "unofficial build", and "based on Ferrite" with Ferrite's version. A slow step names itself on the status line, and a failed check shows in red with "Any key: continue". With the boot screen set to the owner card (`MENU 0 7 3 3`), the card fills the screen with the owner's callsign, name and contact lines, and the name, version and self-test in one line at the bottom. Ferrite's logo is not used anywhere.

## PIN lock

`MENU 0 9 3` sets a PIN lock (4 to 6 digits), channel-only mode and the PIN itself. Depending on the choice the PIN is asked at power-on and at unlock. A wrong PIN is counted, and three misses bring a 30 second wait. The lock also governs Bluetooth access to the radio's host link. Over Bluetooth the radio's side has no pairing prompt and no encryption.

| ![Setting a PIN](docs/lodestone/screenshots/m1/pin-set.png) | ![Bluetooth access shows "PIN" when a PIN is set](docs/lodestone/screenshots/m1/link-status.png) |   |
| --- | --- | --- |
| *Setting a PIN* | *Bluetooth access shows "PIN" when a PIN is set* |   |

## Backup

Ferrite's flasher will not put Ferrite on a radio without a backup of the radio's whole external flash chip, and neither will Lodestone's use of it. The backup holds the factory calibration, so keep it safe and never share it. Ferrite Console (a separate Ferrite project program) takes the backup first and does not go on until the file is saved. The Console loads a small read-only "reader" image into the radio to do this (the reader's source is in [reader/](reader), build with `tools/mkbtf.sh reader`). The flasher checks the backup before anything is written; see [Deployment manual](#deployment-manual). Lodestone's backup script, with a manifest, is `tools/lodestone/backup.py` (see [Backing up your radio and the stock firmware](#backing-up-your-radio-and-the-stock-firmware)); a guided restore is **Planned** (M9).

## Lodestone Companion (Android app)

Lodestone Companion is an Android app that talks to the radio over Bluetooth and gives it a phone-sized face: a big frequency and a tuning dial, the channel list, APRS stations, messages, an APRSLink email screen and a radar, SSTV pictures, a mirror of the radio's screen, a KISS TNC port, and a repeater list that stays on the phone. It never transmits by itself: everything it asks the radio to send goes through the radio's own transmit checks. The app is **Planned** for the radio side as much as the firmware is: it has been built, unit-tested and rendered against a simulated radio, and it has **not** been run against a real radio or a real Bluetooth module by the people who wrote it. The pictures below are rendered by the app's own screenshot test with the built-in mock radio, in phone size, in the light and the dark theme; the people, callsigns and places in them are made up.

APRS has an offline station map on a Natural Earth basemap that ships with the app. The map does not fetch tiles and does not read the phone's location.

> The app's look was inspired by SPARK, the desktop companion for the same radio, by SP3ARK (radio view with a large frequency, tabs for radio, channels, APRS and SSTV, a live view, a radar). SPARK is closed source and publishes no licence, so no SPARK code, images or assets are used: every screen here is an original design.

On the Radio screen, a change that the radio has accepted counts as done. If the radio does not answer when the app then reads its state, the line under the dial says "Not confirmed" until the app has read the state again, which it tries every few seconds. It never sends the change a second time.

### Station map

APRS, Map draws stations the radio has heard. The scale bar is in miles. A station card still shows kilometers and bearing, the same numbers as the Stations list. The phone's location is not used.

To try it on a radio: connect in Link mode, open APRS, then Map, and compare two stations the radio has heard. Nothing on this screen keys the radio.

### Satellites

More, Satellites keeps fresh satellite data on the phone and sends the radio's satellite records over Link mode. Nothing on this screen keys the radio. The radio's `MENU 0 3 6` opens the pass page on the next pass it holds; the list and the pointing view are here.

- **Refresh** downloads CelesTrak's amateur orbits (the JSON form, which keeps catalogue numbers above 99999) and SatNOGS DB's live transmitters, over HTTPS and only when you tap it. Offline, or when a download fails or comes back empty, the last good data stays in use and the screen says why.
- **Import a .tle file** reads two- or three-line element sets (Alpha-5 catalogue numbers included, lines with a wrong checksum skipped) or a CelesTrak `.json` file, for use without a network.
- From SatNOGS DB only what this FM radio can use is kept: alive, active channels in 144-148 and 430-440 MHz that are FM voice (with the access tone when SatNOGS names one), 1200 baud APRS, or FM and AFSK beacons (receive only). Linear transponders, CW and faster data are left out. SO-50's 74.4 Hz arming tone is added, as in Ferrite's sample satellites. **Your own entries** replace SatNOGS's transponders for a catalogue number (2 m and 70 cm only).
- **Next passes** are worked out on the phone from the radio's position (its GPS fix or fixed position), with rise and set times, the highest elevation, compass directions, and the Doppler shift at rise and set on the first downlink.
- **Send to the radio** chooses up to 32 satellites (16 by default): pinned ones first, then those with the soonest pass of 10 degrees or more in 24 hours. It deletes the radio's list, writes each record and the list's info in one write session, then reads every record back. The radio keeps its per-satellite choices (trim, transponder, power) by catalogue number. Satellites go over Link mode only, never in KISS mode.

The pass math is the near-Earth SGP4 in double precision (WGS-84, as the radio). Its tests hold it to Vallado's verification satellite and to Skyfield's passes for fixed element sets (`companion/app/src/test/resources/sat/`).

### Shortwave schedule (EiBi)

More, Shortwave schedule says who the EiBi season file lists on the frequency the radio is tuned to. It reads the tuned slot, shows the UTC time, and lists the stations on that frequency within 5 kHz, nearest first, with the distance in kHz, the language, the target area and the transmitter site. Under them it lists the next stations due to start within 60 minutes. A **Search** box matches a station, language, target or site (`site:a` for one site, `"quoted"` for an exact station name).

The Radio screen also opens it: below 30 MHz, a button under the keypad asks "Who is listed on this frequency?". Nothing on the screen keys or tunes the radio, and the screen says out loud that a listing is not proof of who is heard.

No schedule ships with the app. Tap **Download** to fetch the current season file, or **Import a file** to choose one from the phone's storage. A line the reader cannot use is skipped and counted, and the screen shows how many. The file is kept on the phone only; it is never sent to the radio.

The season file name follows the date: `sked-B<yy>.csv` runs from the last Sunday of October to the last Sunday of March, and `sked-A<yy>.csv` is the summer half. The site publishes a new season a few days after it starts, so when the file for the current date is not there yet the download takes the season before it and the screen says which one it holds, along with the download time.

:::note Download over plain HTTP
`www.eibispace.de` answers HTTPS with a certificate for `*.evanzo-server.de`, which does not match its address, so the download cannot be verified. The app tries HTTPS, the handshake fails, and it fetches the same address over **plain HTTP**. The screen says this after a download, because the schedule then crossed the network without encryption.
:::

The pictures are rendered by the app's own screenshot test with a made-up season file and the built-in mock radio, so no real station or schedule appears in them.

| ![The shortwave schedule, a made-up listing on 9600 kHz](docs/lodestone/screenshots/companion/eibi-2-list-light.png) | ![The same screen, searching for a station](docs/lodestone/screenshots/companion/eibi-3-search-light.png) |
| --- | --- |
| *On the frequency, nearest first* | *A search* |

The file is EiBi's season CSV (`sked-Xzz.csv` from `eibispace.de/dx/`). The reader takes the frequency in kHz, the UTC time range (a range that ends at or before it starts runs past midnight), the days of operation (weekday names, `Mo-Fr` ranges that wrap past Sunday, `1235` digits, `1.Sa`, `Last7`, a `24Dec` date, and a comment such as `irr` that names no day), the station, its language and target codes, the site code, and the persistence code (an inactive `8` entry is skipped, and a `6` entry is only shown between its two dates). Times are read in UTC.

### HF outlook

More, HF outlook is a rough estimate of HF band conditions from NOAA SWPC's public Geophysical Alert message. Nothing on this screen keys the radio. Tap **Refresh** to download the current solar flux, A index and K index over HTTPS; offline, or when the download fails, the last good numbers stay in use and the screen says why.

The rating rule is deliberately coarse, and the screen says it is an estimate, not a forecast: a geomagnetic storm (K 5 or higher) makes every band Poor, an unsettled field (K 3 to 4) caps every band at Fair, and otherwise the solar flux picks the bands (high bands need about 120 for Good, mid bands about 100, low bands stay Good unless the flux reaches about 150, when they drop to Fair).

### Report a problem

More, Report a problem builds a text report you can copy or share. It includes the app version, the phone model, the connection stage, and the radio's handshake and state. The radio's event log stays off until you turn on "Include the radio's event log". Callsign, names, and event text stay off unless you turn those on. Coordinates, event ids, and the Bluetooth name or address are never included. Notes are scrubbed for obvious callsigns and coordinates. The scrub is best effort. Leftover free text can survive.

### Weather fax decoder tests

Companion includes a receive-only HF weather fax decoder library. It accepts 12 kHz mono PCM at 120 lines per minute, with 1500 Hz black and 2300 Hz white by default. It packs up to 1800 lines of 1809 pixels into 407,025 bytes. The JVM tests use synthetic tones and a manual start. The preview component draws complete rows from a full-width snapshot and shows “Waiting for weather fax” when the first line is incomplete. Its tests use synthetic images. The app has no weather fax screen, microphone connection or automatic line alignment yet.

### FT8 and FT4 receive

Open **More, FT8 and FT4**, choose the mode, and turn on **Listen**. Allow microphone access when Android asks. The phone uses the audio input Android has selected, such as the built-in microphone, a wired headset input, or a USB-C audio adapter. Bluetooth Link carries control data and cannot carry audio.

Tune the radio manually in USB. Example dial frequencies are 7.074 or 14.074 MHz for FT8 and 7.0475 or 14.080 MHz for FT4. The radio can receive USB from 1 to 30 MHz, so it cannot hear 50.313 MHz FT8 on 6 meters. Turn on automatic date and time if the app warns about clock offset. The Sync column reflects the decoder's sync score.

The feature is receive-only. It processes audio in memory while the screen is open and Listen is on. Audio and decoded messages are never stored or sent.

### Experimental SSB voice transmit

The TX build uses Hiram's polar modulation approach for USB and LSB. SSB transmit defaults to off. The entire signal must fit in a US phone segment. Use the [B39 bench procedure](docs/lodestone/BENCH-TESTS.md#ssb-voice-on-the-radio) with a rated dummy load. These changes have only been tested in simulation.

Releasing PTT, retuning the transmitting slot or disabling it ends the transmission. SSB and FT8 share the same cleanup routine. If a register fails verification, another key request cannot start a transmission. The radio retries cleanup about every 100 ms. Release PTT or send Stop to retry sooner. If a tune or broadcast request fails during cleanup, the radio reports “RX recovery pending.” Receive resumes automatically. Repeat the request after recovery. Transmit always requires a new request.

If the radio task misses three SSB samples, the timer interrupt sets PA drive to zero. If the chip still has not confirmed transmit off after 250 ms, the main loop stops feeding the watchdog. The watchdog reset takes several more seconds. The timer interrupt never uses the chip bus.

During SSB or FT8, the radio holds off receive tuning, calibration changes and speaker sounds. After release it sets up receive again even on the same frequency. Both modes check the battery under load every 250 ms. Changes to receive correction, Battery Save and Low Power take effect when receive resumes. The FT8 clock runs in HF mode too. If the task misses more than 250 ms of ticks or runs more than 250 ms past the 12.64-second slot, the main loop cuts PA drive and withholds watchdog feeds until the chip confirms transmit off.

### FT8 transmit

The FT8 screen also sends. Enter a message, the USB dial frequency in MHz and the measured slope in milli-Hz per gain step, and press **Send**. The radio plans the 79 tones, keys the transmitter and runs the 12.64 s slot; **Stop** ends it at once, as does a link loss, a PTT press or the slot's own end. Nothing transmits until you press Send, and the radio refuses with no measured slope entered, outside a US data segment, while busy, PIN locked, on a console or with Dry TX on.

The slope is measured on the radio into a rated dummy load (`synthfsk cal` on the bench, see `docs/lodestone/BENCH-TESTS.md`); it is never guessed. No agent keys a radio. The feature is bench-only until the operator runs the bench steps.

### APRSLink email

**More, APRSLink email** sends Winlink email over ordinary APRS messages to the WLNK-1 gateway. Type the Winlink password (it is used for this exchange only and is never stored), log in, then compose the message line by line: each line is one APRS message, and it waits for its acknowledgement before the next goes out. **Finish and send (/EX)** sends the message, and **List messages** and **Read** fetch and open the inbox. Every line goes through the radio's own APRS transmit path with your confirmation, and the radio's message number matches each acknowledgement to its line. APRS is public: anything you send can be heard by anyone, and the gateway's replies come back over the air. The screen says so, and the password is never stored.

### Channel packs and the local zone

**More, Channel packs** loads the four built-in US packs into the radio's free channel numbers: **Calling** (4 US amateur FM calling frequencies; transmitting requires the license), **Airband** (5 aviation frequencies), **Marine** (51 US VHF marine ship-receive channels) and **US CB** (40 FCC Citizens Band AM channels). The Airband, Marine and US CB records carry the receive-only flag, so the radio refuses to key on them even if Extend TX is on. The phone generates the channel records itself (the radio's own pack screen is gone in this build), and the write uses the existing channel-write session; nothing here tunes a slot or transmits.

**More, Local zone** lists the channels nearest your phone's own location, within 50 km, nearest first. The phone's coarse fix is read once on request and is not stored, not uploaded and not sent to the radio; channels without a position on the radio are left out. The radio's own local zone row is gone in this build; this phone list is the same idea.

### Memory file editor

**Channels, Edit a memory file** opens a Lodestone memory dump from the phone's storage and edits its channels there. The file is the `zone`/`ch` text `tools/loadch.py` uploads and the terminal's `dump` writes. Tap a channel to change its name, receive frequency, transmit (simplex, +, -, split or receive only), mode, transmit and receive tones, power, skip and zone. The editor rewrites only that channel's `ch` line and keeps every field it does not model (step, squelch, busy lockout, reverse, APRS, hidden, imported and any future one) exactly as the file had it. **Save as** writes a new file; **Save** writes back over the one that was opened, first keeping the previous version in the app's own storage. A file that cannot be read whole is shown with its problems and changed nothing. A channel whose receive frequency is outside the US amateur bands, or whose receive and transmit are not in the same one, is listed and kept as it is, marked not editable. An edit that would break one of the radio's own rules (an HF channel below 64 MHz must be simplex, FM below 18 MHz, a transmit above 1000 MHz, a CW-only sub-band) is refused with the reason and the line is left alone. The rules are the converter's (`tools/lodestone/chirp-convert.py`), the same ones `tools/chirp/lodestone_rt950.py` uses. Nothing here opens a port or writes to a radio.

### Snapshot and restore

**More, Snapshot and restore** saves the radio's settings and channels before a firmware update so they can be put back after. **Save snapshot** reads the three settings records (the radio-wide settings, the APRS settings and the radio state) and every channel record over Link mode. **Check changes** reads them again and lists what moved: which settings records changed and which channels were added, removed or changed. The GPS position and settings that only the newer firmware has do not count as changes. **Restore** asks for a confirm that names the radio. It then reads the radio and checks that it can take everything; if it can not, the app says why and writes nothing. After that it writes the three settings records, writes every saved channel back to its own number, and clears channels added since the snapshot, inside one write session so the radio shows its progress. If the radio refuses a settings record, stops answering or loses the link on the way, the message lists what was written, what was not, and the one part it can not be sure of. A channel the radio will not take, such as one whose zone was deleted, does not stop the restore: the rest goes on and the message names that channel and the radio's reason. Nothing here tunes a slot or transmits.

Some settings change only on the radio: the region, Extend TX, the PIN lock, the cable port, the KISS port and Remote keys. A restore leaves them as they are and names those that differ from the snapshot. It does the same with Low Power Mode (`MENU 0 7 7 2` and `0 7 7 3`) when the snapshot's setting could switch the mode on, because the mode turns Bluetooth off and would end the restore. Settings that are newer than the snapshot also keep the radio's values. If the snapshot would turn on the beacon, beacon after voice, the digipeater, VOX or transmit while scanning, the radio needs Remote keys on (`MENU 0 9 2 5`) first.

A snapshot carries the unique ID of its radio, and the app refuses to restore it onto another one. If the radio has not sent an ID, or an older version of the app saved the snapshot, the app can not tell; you then tick a box that names the connected radio before **Confirm restore** works. A confirm that is still open ends when the connection changes. The snapshot is saved in app storage on the phone, so it survives app restarts during a firmware update. In Demo mode it is kept in memory only and never replaces the one of your radio.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/snapshot-1-saved-light.png" width="170" alt="Snapshot saved, light"><br><img src="docs/lodestone/screenshots/companion/snapshot-1-saved-dark.png" width="170" alt="Snapshot saved, dark"><br><sub>Snapshot saved</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/snapshot-2-changes-light.png" width="170" alt="Check changes, light"><br><img src="docs/lodestone/screenshots/companion/snapshot-2-changes-dark.png" width="170" alt="Check changes, dark"><br><sub>Check changes</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/snapshot-3-confirm-light.png" width="170" alt="Confirm the restore, light"><br><img src="docs/lodestone/screenshots/companion/snapshot-3-confirm-dark.png" width="170" alt="Confirm the restore, dark"><br><sub>Confirm the restore</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/snapshot-4-unknown-radio-light.png" width="170" alt="The radio is not known, light"><br><img src="docs/lodestone/screenshots/companion/snapshot-4-unknown-radio-dark.png" width="170" alt="The radio is not known, dark"><br><sub>The radio is not known</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/snapshot-5-stopped-light.png" width="170" alt="A restore that stopped, light"><br><img src="docs/lodestone/screenshots/companion/snapshot-5-stopped-dark.png" width="170" alt="A restore that stopped, dark"><br><sub>A restore that stopped</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*

**More, Home status** shows the active slot's frequency with its channel name and mode, and the last heard APRS station. It reads the last Link state the phone already holds, takes no actions, and never keys the radio.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/home-status-1-light.png" width="170" alt="Home status, light"><br><img src="docs/lodestone/screenshots/companion/home-status-1-dark.png" width="170" alt="Home status, dark"><br><sub>Home status</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*

### Radio settings

**More, Radio settings** reads and changes the radio's own settings over Link, grouped like the radio's nine menu groups: the general settings record, the APRS record (`MENU 0 5`: frequency, beacon, path, digipeater, sound, comment, auto reply and the rest) and the radio record (Watch, Battery save, message sound, and the position read-back). Group 2 also edits the FM broadcast settings (`MENU 0 2 5`): the step (50, 100 or 200 kHz), the AGC (Auto or a fixed gain), the radio monitor and the sleep timer; the frequency itself is the FM screen's tuned value. Group 10 holds the receive frequency correction: the residual in Hz measured against a known carrier is added to the stored ppm and saved, and Reset returns it to 0. Each record is read in pages and every save is read back; only a matching read-back counts as saved, and one save runs at a time. Before a save the app reads the radio's record again and writes only the bytes that screen changed, so a setting changed on the radio while the screen was open is not reverted. A stored value the app does not know is kept as it is, not rewritten to a choice. The APRS frequency is typed in MHz and must be on a 5 kHz step, such as 144.39; the app refuses anything between two steps and names the nearest ones. Fields this screen does not decode stay on the radio's menu, and the region, PIN and setup are never written from the phone. Nothing here tunes a slot, sends a message or transmits.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/radio-settings-1-light.png" width="170" alt="Radio settings, light"><br><img src="docs/lodestone/screenshots/companion/radio-settings-1-dark.png" width="170" alt="Radio settings, dark"><br><sub>Radio settings</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*

### Amplifier calibration

**More, Amplifier calibration** measures the power amplifier into a rated dummy load and stores the curve in the radio's own CONFIG_FREE flash record, never the factory calibration or option bytes. The phone never keys: tick the dummy-load confirmation, press **Start session**, then at each of the six DAC points press PTT on the radio, read the watts on a wattmeter in line while the radio is not keyed, and type them. The radio drives each point at the factory Low level, keys at most 3 s per point, at least 10 s apart, for at most five minutes; any front-panel key or a link loss drops the carrier. A falling set or fewer than four points is refused with the reason. The record is read back after a save; **Reset** erases it and the default curve is used, shown as Not calibrated.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/pa-cal-1-light.png" width="170" alt="Amplifier calibration, light"><br><img src="docs/lodestone/screenshots/companion/pa-cal-1-dark.png" width="170" alt="Amplifier calibration, dark"><br><sub>Amplifier calibration</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*

### POCSAG receive

Open **More, POCSAG** and turn on **Listen**. Allow microphone access when Android asks. The phone uses the audio input Android has selected, such as the built-in microphone, a wired headset input, or a USB-C audio adapter. Bluetooth Link carries control data and cannot carry audio.

The decoder runs on the phone only. It finds the sync word at 512, 1200 or 2400 baud, corrects each BCH(31,21) codeword and shows the capcode, function and message text. The screen shows digits for function 0 and text without control characters for other functions. If the preferred reading is blank, it shows the other reading. When you tap **Stop** or the audio input disconnects, the screen shows the part of the current page already decoded once capture ends. The phone processes audio in memory and never stores or transmits it.

### ACARS receive

Open **More, ACARS** and turn on **Listen**. Allow microphone access when Android asks. The phone uses the audio input Android has selected, such as the built-in microphone, a wired headset input, or a USB-C audio adapter. Bluetooth Link carries control data and cannot carry audio.

The decoder is a Kotlin decoder written for the phone; the radio itself no longer decodes ACARS (size cut, slice 24). It tracks the 2400 bit/s MSK bit clock on 1200 and 2400 Hz tones, follows the `+`, `*`, SYN, SYN, SOH bit sync, checks the CRC-16/KERMIT and shows the registration, flight, label and message text; a frame with a bad CRC or with more blocks to follow is marked. The screen keeps the newest messages in memory, and the phone processes audio in memory and never stores or transmits it.

### M10 radiosonde

Open **More, M10 radiosonde** and turn on **Listen**. The phone hears the sonde's 9615-baud GFSK through its microphone or a USB-C audio adapter. The decoder recovers the symbols with an integrate-and-dump clock, hunts the `0x64 0x9F` frame header, checks the 16-bit checksum and reports the position. It is receive only: nothing is stored and nothing is transmitted. DFM and RS41 are follow-ups.

### Computers

The Companion has no desktop bridge and opens no network listener. A computer reaches the radio through the radio's own cable CAT and KISS modes (see the CAT and KISS sections above), which are unchanged.

### Pairing and connecting

1. On the radio, switch Bluetooth on (menu 0 9 2 1) and, for the app's normal Link session, leave KISS off (menu 0 5 8 = 0). The radio's Bluetooth module advertises as `walkie-talkie`.
2. Install the app (see [Installing the phone app](#installing-the-phone-app)). Do **not** pair the radio in Android's Bluetooth settings: the app connects directly.
3. Open the app, then **More, Connect**, then **Scan for radios**. Allow the Bluetooth permission when Android asks (on Android 11 and older it asks for Location, which Android requires for scanning; the app never reads your location).
4. Tap **Connect** next to your radio. The status line goes from "Scanning" to "Connecting" to "Connected", and the page shows the radio's firmware, build, callsign and the speed of the Bluetooth bridge.

If the radio has a PIN lock (menu 0 9 3 1), the app asks for the PIN. Three wrong PINs lock the radio's Bluetooth out for a while.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/connect-1-disconnected-light.png" width="170" alt="Not connected, light"><br><img src="docs/lodestone/screenshots/companion/connect-1-disconnected-dark.png" width="170" alt="Not connected, dark"><br><sub>Not connected</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/connect-2-scanning-light.png" width="170" alt="Scanning, light"><br><img src="docs/lodestone/screenshots/companion/connect-2-scanning-dark.png" width="170" alt="Scanning, dark"><br><sub>Scanning</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/connect-3-connecting-light.png" width="170" alt="Connecting, light"><br><img src="docs/lodestone/screenshots/companion/connect-3-connecting-dark.png" width="170" alt="Connecting, dark"><br><sub>Connecting</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/connect-4-connected-light.png" width="170" alt="Connected, light"><br><img src="docs/lodestone/screenshots/companion/connect-4-connected-dark.png" width="170" alt="Connected, dark"><br><sub>Connected</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/connect-5-pin-light.png" width="170" alt="PIN wanted, light"><br><img src="docs/lodestone/screenshots/companion/connect-5-pin-dark.png" width="170" alt="PIN wanted, dark"><br><sub>PIN wanted</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/connect-6-error-light.png" width="170" alt="A problem, light"><br><img src="docs/lodestone/screenshots/companion/connect-6-error-dark.png" width="170" alt="A problem, dark"><br><sub>A problem</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/connect-7-fast-link-light.png" width="170" alt="Fast link, light"><br><img src="docs/lodestone/screenshots/companion/connect-7-fast-link-dark.png" width="170" alt="Fast link, dark"><br><sub>Fast link</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


The **Session** choice picks what the radio is for during this connection. **Link (app)** is the app's own protocol: radio control, state, APRS messages. **KISS TNC** hands the Bluetooth port to packet software and the KISS screen; while KISS is on, the radio does not answer the app's link commands, so the Radio, Channels and APRS tabs say so and wait. The **Fast link** switch in Settings asks the radio for 115200 baud and unlocks the Bluetooth module's faster speed after connecting; if either step fails the app stays at 9600.

### Radio

The Radio tab shows the **active slot** large: its frequency, name, mode, power, and an S-meter (S1 to S9, then over S9). Below the frequency:

- **Dial.** Drag your finger around the dial; every 30 degrees steps the active slot once (next channel on a channel slot, the VFO step on a VFO).
- **Mode.** FM, NFM or AM for the slot. Power is shown but is set on the radio.
- **Keypad.** Type a frequency in MHz and tap **Set frequency**; the big display shows what you typed until you set it.
- **Slots.** Slots A, B and C as rows: frequency, name, mode, power, receiving or transmitting, muted, scanning, off. **Make active** switches slots.

The top line shows the battery, the GPS state and whether the radio is transmitting or has its keys locked. The app only reads and tunes; it has no push-to-talk button.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/radio-1-receiving-light.png" width="170" alt="Receiving, slot A, light"><br><img src="docs/lodestone/screenshots/companion/radio-1-receiving-dark.png" width="170" alt="Receiving, slot A, dark"><br><sub>Receiving, slot A</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/radio-2-transmitting-light.png" width="170" alt="Transmitting, light"><br><img src="docs/lodestone/screenshots/companion/radio-2-transmitting-dark.png" width="170" alt="Transmitting, dark"><br><sub>Transmitting</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/radio-3-keypad-light.png" width="170" alt="Typing a frequency, light"><br><img src="docs/lodestone/screenshots/companion/radio-3-keypad-dark.png" width="170" alt="Typing a frequency, dark"><br><sub>Typing a frequency</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/radio-4-slot-b-active-light.png" width="170" alt="Slot B active, light"><br><img src="docs/lodestone/screenshots/companion/radio-4-slot-b-active-dark.png" width="170" alt="Slot B active, dark"><br><sub>Slot B active</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/radio-5-vfo-slot-c-light.png" width="170" alt="Slot C on a VFO, B off, light"><br><img src="docs/lodestone/screenshots/companion/radio-5-vfo-slot-c-dark.png" width="170" alt="Slot C on a VFO, B off, dark"><br><sub>Slot C on a VFO, B off</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/radio-6-low-battery-light.png" width="170" alt="Low battery, no fix, light"><br><img src="docs/lodestone/screenshots/companion/radio-6-low-battery-dark.png" width="170" alt="Low battery, no fix, dark"><br><sub>Low battery, no fix</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/radio-7-not-connected-light.png" width="170" alt="Not connected, light"><br><img src="docs/lodestone/screenshots/companion/radio-7-not-connected-dark.png" width="170" alt="Not connected, dark"><br><sub>Not connected</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### GPS position and waypoints

More, GPS position shows the radio's GPS status, satellite count, coordinates and nearest saved waypoint. Waypoints lists the radio's saved points with their source, coordinates, distance and bearing from the radio fix. Both screens read the radio over Link and never use the phone's location. Without a fix, the list still shows waypoint coordinates and omits distance and bearing.

### Channels

The Channels tab lists the radio's channels (number, name, zone, frequency), with a search box. Tap a channel to tune the active slot to it. The list is read from the radio when you connect.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/channels-1-list-light.png" width="170" alt="Channel list, light"><br><img src="docs/lodestone/screenshots/companion/channels-1-list-dark.png" width="170" alt="Channel list, dark"><br><sub>Channel list</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/channels-2-not-connected-light.png" width="170" alt="Not connected, light"><br><img src="docs/lodestone/screenshots/companion/channels-2-not-connected-dark.png" width="170" alt="Not connected, dark"><br><sub>Not connected</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### APRS

The Companion includes an [APRSLink email exchange](docs/lodestone/APRSLINK.md) for tests with a simulated gateway. It waits for an acknowledgement before sending the next line and rejects standalone commands such as `R2` in the body. The screen is **More, APRSLink email** (see [APRSLink email](#aprslink-email)). APRS is public. Anyone can read the email.

The APRS tab has five parts.

- **Stations**: stations the radio has heard, nearest recent first, each with a symbol badge, comment, how long ago, how many times, the path, and the **distance and bearing from your radio's position**.
- **Messages**: a chat view, yours on the right. Each message shows when and its state (sending, retrying with the try count, delivered, failed). Delete with the bin. **New message** opens the compose page: a callsign (with SSID, such as W3ABC-9) and up to 67 characters; the radio queues it, retries until acknowledged, and sends it under its own rules (its callsign, path and Dry TX setting). If APRS mode is off on the radio, it waits for it.
- **Radar**: a car-mode view with you in the middle and each station placed by bearing and distance, north up, with rings.
- **Settings**: the radio's callsign, position and GPS state, and a **Send position beacon now** button (the radio says why if it will not: APRS off, no callsign, KISS on). The beacon schedule and path are set on the radio (menu 0 5). An authorized native Link connection can edit digipeater preferences when the radio advertises the record. Only the radio can arm Full. **Auto reply** reads and writes the radio's APRS-57 settings: a switch, the delay (10 s to 2 min), who gets the reply (`*` everyone, `VE7*` every callsign starting so, or one callsign-SSID) and the reply text (up to 45 characters). The write replaces only that slice of the radio's APRS record, so every other APRS setting is left as the radio holds it.
- **Map**: an offline Natural Earth map. Stations with a position are dots. The scale bar is in miles. The phone's location is not used. See [Station map](#station-map).

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-1-stations-light.png" width="170" alt="Stations, light"><br><img src="docs/lodestone/screenshots/companion/aprs-1-stations-dark.png" width="170" alt="Stations, dark"><br><sub>Stations</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-2-stations-empty-light.png" width="170" alt="No stations yet, light"><br><img src="docs/lodestone/screenshots/companion/aprs-2-stations-empty-dark.png" width="170" alt="No stations yet, dark"><br><sub>No stations yet</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-3-messages-light.png" width="170" alt="Messages, light"><br><img src="docs/lodestone/screenshots/companion/aprs-3-messages-dark.png" width="170" alt="Messages, dark"><br><sub>Messages</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-4-messages-empty-light.png" width="170" alt="No messages, light"><br><img src="docs/lodestone/screenshots/companion/aprs-4-messages-empty-dark.png" width="170" alt="No messages, dark"><br><sub>No messages</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-5-radar-light.png" width="170" alt="Radar, light"><br><img src="docs/lodestone/screenshots/companion/aprs-5-radar-dark.png" width="170" alt="Radar, dark"><br><sub>Radar</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-6-settings-light.png" width="170" alt="APRS settings, light"><br><img src="docs/lodestone/screenshots/companion/aprs-6-settings-dark.png" width="170" alt="APRS settings, dark"><br><sub>APRS settings</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-7-compose-light.png" width="170" alt="Compose, light"><br><img src="docs/lodestone/screenshots/companion/aprs-7-compose-dark.png" width="170" alt="Compose, dark"><br><sub>Compose</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-8-compose-queued-light.png" width="170" alt="Queued, light"><br><img src="docs/lodestone/screenshots/companion/aprs-8-compose-queued-dark.png" width="170" alt="Queued, dark"><br><sub>Queued</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-9-compose-error-light.png" width="170" alt="Too long, light"><br><img src="docs/lodestone/screenshots/companion/aprs-9-compose-error-dark.png" width="170" alt="Too long, dark"><br><sub>Too long</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-10-map-light.png" width="170" alt="Station map, light"><br><img src="docs/lodestone/screenshots/companion/aprs-10-map-dark.png" width="170" alt="Station map, dark"><br><sub>Station map</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-11-map-no-position-light.png" width="170" alt="Map, no radio position, light"><br><img src="docs/lodestone/screenshots/companion/aprs-11-map-no-position-dark.png" width="170" alt="Map, no radio position, dark"><br><sub>Map, no radio position</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-10-map-320-light.png" width="170" alt="Station map, narrow, light"><br><img src="docs/lodestone/screenshots/companion/aprs-10-map-320-dark.png" width="170" alt="Station map, narrow, dark"><br><sub>Station map, narrow</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/aprs-11-map-no-position-320-light.png" width="170" alt="Map, no radio position, narrow, light"><br><img src="docs/lodestone/screenshots/companion/aprs-11-map-no-position-320-dark.png" width="170" alt="Map, no radio position, narrow, dark"><br><sub>Map, no radio position, narrow</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### SSTV

The SSTV tab is the gallery of pictures the radio has received (it keeps three capture slots) and ones the phone has prepared: mode, which slot, how long ago, and **Export PNG**. **Prepare and send** crops a picture to the radio's 320 by 256 frame, lets you pick a mode (Robot 36, Martin M1, Scottie S1, PD90) and shows the transmit time, then **Prepare** and **Send**. The radio sends only when you tap Send, with its own transmit checks, and stops if you press PTT. **This build does not move pictures over the radio link yet**, so on a real radio the screen says so and Send is off; the demo mode shows the full flow with sample pictures and sends nothing.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/sstv-1-gallery-light.png" width="170" alt="Gallery, light"><br><img src="docs/lodestone/screenshots/companion/sstv-1-gallery-dark.png" width="170" alt="Gallery, dark"><br><sub>Gallery</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/sstv-2-empty-light.png" width="170" alt="Empty gallery, light"><br><img src="docs/lodestone/screenshots/companion/sstv-2-empty-dark.png" width="170" alt="Empty gallery, dark"><br><sub>Empty gallery</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/sstv-3-real-radio-light.png" width="170" alt="Real radio: not yet, light"><br><img src="docs/lodestone/screenshots/companion/sstv-3-real-radio-dark.png" width="170" alt="Real radio: not yet, dark"><br><sub>Real radio: not yet</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/sstv-4-prepare-light.png" width="170" alt="Prepare, light"><br><img src="docs/lodestone/screenshots/companion/sstv-4-prepare-dark.png" width="170" alt="Prepare, dark"><br><sub>Prepare</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/sstv-5-prepared-light.png" width="170" alt="Prepared, light"><br><img src="docs/lodestone/screenshots/companion/sstv-5-prepared-dark.png" width="170" alt="Prepared, dark"><br><sub>Prepared</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### Repeaters and the radio's small memory

The radio has little room, so the phone keeps the **whole** list and sends the radio only a **small subset** chosen from the radio's own position. **More, Repeaters** shows the list stored on the phone (in its private database) and the subset: the nearest repeaters within a radius you set, at most a count you set, and within a byte budget you set (the planner assumes 32 bytes for each repeater on the radio), stopping at whichever limit comes first. Rows in the subset are marked "on radio". The subset is chosen again when the radio has moved a set distance (the app's rule is 5 km) so a drive does not wear the radio's memory out.

**More, Repeaters, Import** reads a **CHIRP CSV** file: a CHIRP export or RepeaterBook's CSV download. The columns used are Name, Frequency, Duplex, Offset, Tone, rToneFreq, Mode and Comment, and, when the file has them, Latitude, Longitude and Nearest City. CHIRP's own export has no coordinates, so those repeaters are kept but are never chosen by distance (the import says how many); RepeaterBook's CSV includes them. Files stay on the phone. Importing the same file again replaces entries with the same name and frequency instead of adding copies.

**Sending the subset to the radio is switched off in this build** (the radio's channel record format is not wired in yet; the demo mode shows the flow and sends nothing).

In **More, Repeaters, Nearby Repeaters**, tap **Find nearby repeaters** to request the HearHam Live listing, or **Preview imported CSV** to use your own list. The phone gets one coarse location fix and ranks eligible operating US analog FM repeaters within 50 km. It shows up to five, with distance, date, receive and transmit frequencies, and separate receive and transmit tones. The fix expires after 60 seconds. The phone keeps it local and requests the feed only on a tap, at most once per 24 hours. HearHam's response is used for that preview only.

On supported US transmit firmware, the phone's **Apply** writes the previewed repeaters into the radio's free channel numbers over Link (the radio's own **Nearby bank** row is gone in this build; the phone's preview is the bank). When Companion is in an authorized Link session, inspect the proposed changes before applying. HearHam rows marked **Access unverified** require your confirmation per row. Closed and private listings are excluded. Apply writes the chosen memories one at a time and reads each back. After an interrupted update, refresh the preview and check which changes were verified before trying again. Use the radio's channel browser to select a programmed memory. The ordinary PTT checks still apply. Managed memories are omitted from ordinary channel exports, and raw channel and settings backup or restore is refused while a bank is managed.

Use a CSV you are permitted to use. For this preview, the file must give `Country` (`US`), `Latitude`, `Longitude`, `As Of` (YYYY-MM-DD, UTC, less than seven days old), `Access` (`open`), `Status` (`operating`), and an explicit `Mode` (`FM` or `NFM`). Give the repeater output in `Frequency` and the repeater input in `TX Frequency`, or use CHIRP's `Duplex` and `Offset` columns. Frequencies use MHz. Give `RX Tone` and `TX Tone` in Hz or enter `none` in either direction. The preview also understands explicit CHIRP `Tone`, `TSQL` or `None` entries in the `Tone` column. Older or incomplete files remain available in the ordinary repeater list. Reimport the desired file after restarting Companion.


<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/repeaters-1-empty-light.png" width="170" alt="Nothing imported, light"><br><img src="docs/lodestone/screenshots/companion/repeaters-1-empty-dark.png" width="170" alt="Nothing imported, dark"><br><sub>Nothing imported</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/repeaters-2-list-and-subset-light.png" width="170" alt="List and subset, light"><br><img src="docs/lodestone/screenshots/companion/repeaters-2-list-and-subset-dark.png" width="170" alt="List and subset, dark"><br><sub>List and subset</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/repeaters-3-no-position-light.png" width="170" alt="Radio has no position, light"><br><img src="docs/lodestone/screenshots/companion/repeaters-3-no-position-dark.png" width="170" alt="Radio has no position, dark"><br><sub>Radio has no position</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/repeaters-4-sent-demo-light.png" width="170" alt="Demo send, light"><br><img src="docs/lodestone/screenshots/companion/repeaters-4-sent-demo-dark.png" width="170" alt="Demo send, dark"><br><sub>Demo send</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/repeaters-5-byte-limit-light.png" width="170" alt="Stopped by the byte budget, light"><br><img src="docs/lodestone/screenshots/companion/repeaters-5-byte-limit-dark.png" width="170" alt="Stopped by the byte budget, dark"><br><sub>Stopped by the byte budget</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/import-1-idle-light.png" width="170" alt="Import, light"><br><img src="docs/lodestone/screenshots/companion/import-1-idle-dark.png" width="170" alt="Import, dark"><br><sub>Import</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/import-2-result-light.png" width="170" alt="Imported, light"><br><img src="docs/lodestone/screenshots/companion/import-2-result-dark.png" width="170" alt="Imported, dark"><br><sub>Imported</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/import-3-no-positions-light.png" width="170" alt="No positions in the file, light"><br><img src="docs/lodestone/screenshots/companion/import-3-no-positions-dark.png" width="170" alt="No positions in the file, dark"><br><sub>No positions in the file</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/import-4-error-light.png" width="170" alt="Not a CHIRP file, light"><br><img src="docs/lodestone/screenshots/companion/import-4-error-dark.png" width="170" alt="Not a CHIRP file, dark"><br><sub>Not a CHIRP file</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### Contact log and ADIF export

**More, Contact log** keeps the stations you worked or heard: callsign, the time in UTC, frequency, mode, RST both ways, an optional name and comment, and the grid squares of the station and of the radio when their positions are known. The log is one small JSON file in the app's private folder, capped at 2,000 entries (the oldest are dropped first). A heard APRS station with a position appears as a **quick-fill** row: tapping Fill puts its callsign and position into the form but does not save anything. Only **Save** creates an entry; entries can be edited or deleted by id, and **Clear log** asks first.

**Share ADIF** writes the whole log as an `.adi` file (ADIF 3.1.4) and opens Android's share sheet. Each share writes a new, exclusive snapshot under `cacheDir/adif-exports/` exposed by a read-only `FileProvider`, so a share you made earlier can never be overwritten by a later one. The header starts with a printable preamble line, then `<ADIF_VER:5>3.1.4`, `<PROGRAMID>`, `<PROGRAMVERSION>` and `<EOH>`; each record carries CALL, QSO_DATE and TIME_ON in UTC, FREQ, BAND when the frequency falls in a US band (logging only, no bearing on what the radio may transmit), MODE with SUBMODE USB or LSB for SSB, RST_SENT and RST_RCVD when given, NAME, COMMENT, GRIDSQUARE and MY_GRIDSQUARE. String fields are printable ASCII. The demo mode keeps its own in-memory log with two fictional contacts and never touches the real file.

**Delete** and **Clear log** each ask first. If the log file ever fails to read as JSON, the app moves it aside as `contact-log.json.corrupt-<time>` in the app's private storage instead of overwriting it, and starts a new log; if the file cannot be read at all, saving is refused with a message until it can.

### Radio pages over Link

The terminal classifies `ui`, `ui keys`, `ui status` and `ui radio` as read-only queries. The classifier treats unknown UI subcommands and extra arguments as writes. This classification does not change Link permissions.

**More, Event log**, **Receive diagnostics**, **About**, **Key test** and **Status** are read-only views of records the radio already sends. Event log reads the same `LOG_READ` records as Report a problem and lists them newest first with their source, age, slot and frequency. Receive diagnostics shows each slot's signal, squelch, scan and flags from the `STATE` record. The Link section shows the protocol version, capability flags, authorisation state and KISS frame counters. It reports whether the radio supplied a unique ID without displaying the ID itself. About shows the firmware and build from `HELLO`, the callsign and counts from `INFO`, and the battery, GPS and position from `STATE`. Key test shows the Remote keys flag from `INFO`, the stock key map the app can send, and the radio's own Key test screen as text through the `UI` read; the seen-key state itself is not in the Link records. Status shows the battery, GPS, position, active slot, transmit and lock flags, and each slot's state. None of these pages writes to the radio.

### Net control

Open **More, Net control** and choose **Start a net**. Enter the net name, frequency in MHz, and mode. Add a check-in by typing the callsign and an optional name or note, or choose **Check in** next to a station heard in the last ten minutes. A heard station with a position adds a grid square. Use the roster to cycle between **No traffic**, **Traffic**, and **Priority**, or check a station out. Under **Roll call**, mark each station **Answered** or **No answer**. Priority stations appear first.

Choose **Close net** and confirm to move the roster to **Closed nets**. Tap **Share** beside a closed net to send its plain-text report through Android's share chooser. The app keeps the active roster and up to 50 closed nets on the phone, including callsigns, notes, and grid squares. Net control never keys or tunes the radio.

### ICS-213 general message

Open **More, ICS-213 message** and fill in the form: who it goes to (a callsign), who it is from, a subject, the message body, and optionally the reply or action requested and who approved it. **Send as APRS messages** hands the message to the radio through the existing APRS message path, split into numbered parts that each fit one APRS message (67 characters) with an `ICS213 n/m:` header, so the receiving station can put the parts back in order and see when one is missing. The From, Subject, Reply and Approved-by fields lead the parts, so the whole form goes out. The radio's outgoing queue holds four messages at once across all stations, so the send counts every message still being tried, refuses to start while the queue is full, and waits between parts for a slot to free up; only one ICS-213 send can run at a time (the Send button turns off and shows which part is going out until the message is queued); a part the radio refuses, or a queue that stays full, stops the rest with a note of exactly which parts went out. Whitespace runs collapse to single spaces, only characters the radio can carry (plain ASCII, no `| ~ {`) pass validation, and the date/time heading is stamped from the clock at send and share when the form left it blank. **Share as plain text** hands the whole message, with every heading, to another app; this is the same text a later Winlink delivery would carry. The form never keys or tunes the radio by itself, and the radio transmits each part under its own rules (its callsign, its APRS path, Dry TX if on).

### Morse practice

Open **More, Morse practice** and tap **Slower** or **Faster** to choose 5 to 60 words per minute. Hold the key for a dot or dash. Pause briefly to see the last letter or longer to separate words. Tap **Clear** to start over. Practice stays on the phone and never transmits or contacts the radio. The **Key a dot** accessibility action enters one dot when the key is free and leaves a held press alone.

The phone's speed limits come from [CwPractice.dotMs and CwDecoder](companion/app/src/main/java/dev/lodestone/companion/data/CwPractice.kt).

### Live View, KISS TNC, Backups and Firmware

**Live View** mirrors the radio's screen as text (the screen name, the status bar, the three slot cards and the hint bar) and refreshes about once a second while the page is open. Turn on **Remote keys** on the radio under **MENU 0 9 2 5** to use the Companion keypad in Live View. It offers the ordinary radio keys and one-step knob controls. Tap for a short press or hold an ordinary key for a long press. The keypad waits for the radio's reply and refreshes after the action. A timed-out key is never sent again automatically. The keypad has no PTT button, and an out-of-date screen copy disables its controls. You can still share a screenshot that shows the age of the screen copy.

**More, Terminal** shows the radio's screen description in a read-only grid. Scroll sideways to read long lines or down to see the rest of the page. The app refreshes about once a second and collects additional lines through Link's `MORE` replies. Link sends text descriptions (`UI`). Use **Live View** for the keypad.

**Cable and Bluetooth terminal.** On a release build, pressing Enter points you to Lodestone Companion. In the simulator and on a bench build, press Enter, type `help` and press Enter again to list the commands. Press Ctrl-C to leave. FT-817 CAT still uses the port you select on the radio. The full-screen VT100 pages and Terminal colour setting are gone. Under System, Advanced, MCU clock is MENU 0 9 8 3 and Cable log is MENU 0 9 8 4 on bench builds.

**KISS TNC** is for packet software or a test. With the session set to KISS TNC on the Connect page, it shows the TNC's status (connected and idle, or active), counters (frames heard, frames sent, bad frames dropped), and the frames themselves (`TX` and `RX`, with callsigns, path and text). The Android app lets you set TXDELAY, persistence P and slot time, and send a test UI frame. In the merged firmware (host tests only, never keyed on air), the radio honors port 0 data, TXDELAY, P, SLOTTIME, TXTAIL (command 4: 3 to 40 flags, 10 ms units at 1.5 flags per unit, with 0 giving 3 flags) and Return (`0xFF` to leave KISS mode), while FULLDUPLEX (5) is read with the radio staying half duplex and SETHARDWARE (6) does nothing. The radio queues up to 8 outgoing frames in order (refusing and counting a ninth while 8 wait), and reports dropped frames (queue full, channel busy for 5 seconds, refused key-up, or fewer than 15 bytes) in the radio's event log rather than the KISS stream (at most one "KISS dropped" line every 5 seconds). To use it, turn KISS on for Bluetooth on the radio (menu 0 5 8 = 1, and 0 9 2 1 = On).

**Backups** and **Firmware** are read-only pages. Backups and flashing are done from a computer with the programming cable, never from the phone; these pages show what the radio reports and the steps (back up first, check the manifest, install with the install tools) that the scripts in [Deployment manual](#deployment-manual) perform.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/liveview-1-screen-light.png" width="170" alt="Live View, light"><br><img src="docs/lodestone/screenshots/companion/liveview-1-screen-dark.png" width="170" alt="Live View, dark"><br><sub>Live View</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/liveview-2-waiting-light.png" width="170" alt="Waiting, light"><br><img src="docs/lodestone/screenshots/companion/liveview-2-waiting-dark.png" width="170" alt="Waiting, dark"><br><sub>Waiting</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/kiss-1-not-started-light.png" width="170" alt="KISS not started, light"><br><img src="docs/lodestone/screenshots/companion/kiss-1-not-started-dark.png" width="170" alt="KISS not started, dark"><br><sub>KISS not started</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/kiss-2-idle-light.png" width="170" alt="KISS idle, light"><br><img src="docs/lodestone/screenshots/companion/kiss-2-idle-dark.png" width="170" alt="KISS idle, dark"><br><sub>KISS idle</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/kiss-3-active-light.png" width="170" alt="KISS active, light"><br><img src="docs/lodestone/screenshots/companion/kiss-3-active-dark.png" width="170" alt="KISS active, dark"><br><sub>KISS active</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/backups-1-light.png" width="170" alt="Backups, light"><br><img src="docs/lodestone/screenshots/companion/backups-1-dark.png" width="170" alt="Backups, dark"><br><sub>Backups</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/firmware-1-light.png" width="170" alt="Firmware, light"><br><img src="docs/lodestone/screenshots/companion/firmware-1-dark.png" width="170" alt="Firmware, dark"><br><sub>Firmware</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/more-1-menu-light.png" width="170" alt="More menu, light"><br><img src="docs/lodestone/screenshots/companion/more-1-menu-dark.png" width="170" alt="More menu, dark"><br><sub>More menu</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### Settings

Theme (follow the system, light or dark), the Fast link switch, **Demo mode** (a simulated radio instead of Bluetooth, nothing transmitted), the once-a-day update check, the optional GitHub access token, and the installed version.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/settings-1-light.png" width="170" alt="Settings, light"><br><img src="docs/lodestone/screenshots/companion/settings-1-dark.png" width="170" alt="Settings, dark"><br><sub>Settings</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/settings-2-token-saved-light.png" width="170" alt="A token is saved, light"><br><img src="docs/lodestone/screenshots/companion/settings-2-token-saved-dark.png" width="170" alt="A token is saved, dark"><br><sub>A token is saved</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


### Updating the app

The app can update itself from this project's GitHub releases. **Settings, Check for updates** (and, if the daily switch is on, a check once a day on an unmetered network) looks at the newest release for `LodestoneCompanion-<version>.apk`. If its version is newer, you see the release notes and **Download and install**. **Not now** keeps the daily check quiet about that version (a manual check offers it again).

Before Android is asked to install anything, the app checks, in this order: the file is the size the release lists; its **SHA-256 equals the release's `SHA256SUMS` line**; Android can read it; it is this app; its build number is higher than the installed one; and it is **signed with the same certificate as the installed app**. Any failure deletes the file and says which check failed. Then Android's own installer asks you to confirm. Android may first ask you to allow "Install unknown apps" for Lodestone Companion; the app sends you to that settings page and continues when you come back.

**Private repositories and the access token.** A public repository's release downloads need no login. A private repository's (or a private fork's) release downloads do. In **Settings, Updates**, enter a GitHub **fine-grained personal access token with read-only access to this repository's contents** (nothing else). The app keeps it encrypted with the Android Keystore, never shows it again, never writes it to a log, and sends it only to `api.github.com` over HTTPS (the release file itself is fetched from the address GitHub redirects to, without the token). With no token, a private repository answers "not found", and the app explains that updates need a token or a public release; you can always download the APK from the release page and install it by hand. Remove the token any time in Settings.

<table>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/update-1-idle-light.png" width="170" alt="Idle, light"><br><img src="docs/lodestone/screenshots/companion/update-1-idle-dark.png" width="170" alt="Idle, dark"><br><sub>Idle</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-2-checking-light.png" width="170" alt="Checking, light"><br><img src="docs/lodestone/screenshots/companion/update-2-checking-dark.png" width="170" alt="Checking, dark"><br><sub>Checking</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-3-up-to-date-light.png" width="170" alt="Up to date, light"><br><img src="docs/lodestone/screenshots/companion/update-3-up-to-date-dark.png" width="170" alt="Up to date, dark"><br><sub>Up to date</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-4-available-light.png" width="170" alt="Update available, light"><br><img src="docs/lodestone/screenshots/companion/update-4-available-dark.png" width="170" alt="Update available, dark"><br><sub>Update available</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/update-5-downloading-light.png" width="170" alt="Downloading, light"><br><img src="docs/lodestone/screenshots/companion/update-5-downloading-dark.png" width="170" alt="Downloading, dark"><br><sub>Downloading</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-6-verifying-light.png" width="170" alt="Verifying, light"><br><img src="docs/lodestone/screenshots/companion/update-6-verifying-dark.png" width="170" alt="Verifying, dark"><br><sub>Verifying</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-7-needs-permission-light.png" width="170" alt="Needs permission, light"><br><img src="docs/lodestone/screenshots/companion/update-7-needs-permission-dark.png" width="170" alt="Needs permission, dark"><br><sub>Needs permission</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-8-installing-light.png" width="170" alt="Installing, light"><br><img src="docs/lodestone/screenshots/companion/update-8-installing-dark.png" width="170" alt="Installing, dark"><br><sub>Installing</sub></td></tr>
<tr><td align="center"><img src="docs/lodestone/screenshots/companion/update-9-needs-token-light.png" width="170" alt="Needs a token, light"><br><img src="docs/lodestone/screenshots/companion/update-9-needs-token-dark.png" width="170" alt="Needs a token, dark"><br><sub>Needs a token</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-10-failed-checksum-light.png" width="170" alt="Checksum mismatch, light"><br><img src="docs/lodestone/screenshots/companion/update-10-failed-checksum-dark.png" width="170" alt="Checksum mismatch, dark"><br><sub>Checksum mismatch</sub></td><td align="center"><img src="docs/lodestone/screenshots/companion/update-11-failed-signature-light.png" width="170" alt="Wrong signing key, light"><br><img src="docs/lodestone/screenshots/companion/update-11-failed-signature-dark.png" width="170" alt="Wrong signing key, dark"><br><sub>Wrong signing key</sub></td></tr>
</table>

*Each picture is shown in the light theme (top) and the dark theme (below).*


## What Lodestone has changed, and plans to change

M1 changed what this chapter marks **Lodestone**: the name on the radio (boot screen, setup's "Welcome to Lodestone", the terminal's "Lodestone terminal", APRS replies and the SSTV test card), the boot mark, the APRS tocall, slot roles, the power dial and the Green phosphor and Amber themes. Everything else is the Ferrite base. The default firmware leaves out [satellite pass prediction](#satellites). The rest of the plan is in the [Roadmap](#roadmap).
Lodestone shares its constant tables. The FSK modems use the one quarter-wave sine table in `udsp::trig`, and the flash store uses the CRC-32 table in `ferrite_core::reader`, so the image carries one copy of each. A host test hashes both tables and checks the image's symbol map for one symbol per table.

The terminal's debug commands (`mem`, `gpio`, `bk`, `si`, `bt`, `rx`, `mic`, `txtest`, `fsk`, `meter`, `synthfsk`, `pin`, `dac`, `lcd`, `crash` and `mem32`) are in bench and bring-up builds only, each with its receive-side forms (`rx`, `mic` and `bt` are cut whole). A release image leaves them out. The `dev-cmds` feature that switches the debug commands on also turns on the shared `ferrite-core/bench` items they read, which today are the debug constants and message types. The line commands, dump and load, and CAT are unchanged.

The tx-bench image (`cargo fw --features tx-bench`, `tools/mkbtf.sh tx-bench`) omits the drawing profile to save flash. The gate links the tx, tx-bench and bench images to check that they fit.

The app shows the radio's frequency counter and tone-search results (More, Counter and tone search), read from the radio's screen over the Link UI readback. Open Frequency counter (MENU 0 3 2) or Tone search (MENU 0 3 5) on the radio and leave this page open. Companion checks for new readings about once a second while the page is visible and connected over Link. It never keys or tunes the radio.

**More, Shortwave guide** names the likely station on the radio's current frequency. The built-in table is only the US government time stations WWV (2.5, 5, 10, 15, 20 and 25 MHz) and WWVH (2.5, 5, 10 and 15 MHz); you can also import your own CSV (`freq_khz,start_utc_hhmm,end_utc_hhmm,station`). Nothing is downloaded and no third-party schedule is bundled. The frequency is the radio's own counter readback (open Frequency counter, MENU 0 3 2), read only; the app never tunes. A row's window is half open and crosses midnight when the end is at or before the start, and a station must be within 5 kHz of the counter. The counter is read in 10 Hz units and the match uses the kHz value rounded down, so a station at the edge of the window can be refused by up to 10 Hz. Times are `HHMM`; `2400` is refused (use `0000` for midnight). The WWV and WWVH frequencies are NIST's (see [Credits and licences](#credits-and-licences)).

Half-duplex voice is a host simulation only. `ferrite_core::voicebridge` keeps a fixed ring of already-encoded frames and a four-state machine (idle, radio-to-phone, phone-to-radio, fault). Hang time and maximum key time are arguments, and the clock is injected. A `txplan::Refusal` or a DMA-wedge flag forces fault, drops the ring, and leaves the machine unkeyed until the fault is cleared. Nothing in this slice runs on a radio, and there is no firmware caller.

`ferrite_core::voiceframe` is the byte layout for those frames: a sequence number, a codec id, a length and the payload (at most the ring's frame size). Decoding refuses a short buffer, a length byte that does not match the bytes present, and an empty or too long payload. A small tracker reports in-order, duplicate and gap (with the number of missing frames, wrapping at 256). The codec id is opaque, and no link opcode exists yet. Host simulation only; nothing is transmitted.

The Companion has a matching `VoiceStream` that runs one direction at a time over a fake capture source, playback sink and link. It frames captured bytes with the same layout, plays payloads from the radio only while receiving, counts gaps and duplicates, stops at a maximum key time, and a fault stops both directions until cleared. It does not open the microphone or speaker, and its tests use fakes only. Nothing is transmitted.

The simulator drives the bridge from a scripted squelch and a scripted phone key, and `SimCore::voice_line` gives a line with its state, the keyed flag, and the overrun and underrun counts. That line is beside the UI readback and not in it, because the radio's link readback has no voice line. Firmware RAM is unchanged: the firmware has no voice caller, so there is nothing for the size gate to measure yet.
The app posts an Android notification for each new inbound APRS message that arrives while it is connected, with the sender as the title and the text as the body. A repeat of the same sender and text inside 60 seconds does not post again, and your own sent messages never notify. The notification has a **Reply** action: type the answer in the notification and it goes out through the same path as the Messages screen, and it needs the app to still be running. Tapping the notification opens the app. On Android 13 and later the app asks once for the notification permission; refusing it only turns the notifications off.

---

# Deployment manual

> **Flashing and transmitting are the owner's decision.** Flashing replaces the radio's firmware. The images are unsigned and have not been run on a radio by Lodestone. Never transmit without a licence and the right band plan. If in doubt, use the receive-only ("rx") image.

## The easy way: lodestone-install

`tools/lodestone/lodestone-install.py` walks through the whole upgrade, one step at a time. Each step says what it will do and asks first, and every question defaults to No:

1. **Export the radio's memory** (channels, zones, presets, settings) with `tools/lodestone/memexport.py`, when Lodestone is already running on the radio (one read-only `dump` over the link). It lands in the backup folder as `memory.txt` with a SHA-256 file. Stock firmware and the reader have no link terminal and cannot export: the full SPI backup holds stock's memories in stock's format, but nothing here converts them, so the installer says so and goes on (or give `--memory FILE`).
2. **Back up the radio** (the whole SPI flash with its calibration, the MCU flash with the stock marker and menu icons) into a new dated folder outside the repository, loading the read-only reader image first if you ask; or point it to a backup folder you already have. It checks the backup against its manifest and never goes on to flashing without a verified one.
3. **Check for the optional SSB patch** in the stock file already paired with this backup.
4. **Get Lodestone**: the newest GitHub release of this repository (its `SHA256SUMS` checked), or with `--local dist` a folder you built with `tools/lodestone/release-build.sh`. You choose the rx or tx image. If no release has been published, it says so and offers `--local`.
5. **Flash**: it prints the exact `tools/flash.py` command, runs it with `--dry-run`, and flashes only when you type the word `FLASH`.
6. **Upload the memory**, after the flash and your confirmation that the radio is back up in Lodestone: `tools/loadch.py` on the file alone (a line-grammar check of the `set`, `zone`, `preset`, `ch` and `home` lines; it does not ask the radio whether it would accept the values), then its dry run against the radio, then the real upload only when you type `UPLOAD`. It asks whether to keep the serial port from before. It reports the lines applied or the first refusal, and treats any reply that is not the terminal's clear acceptance as a refusal. **Region and Callsign are not carried** by the dump and upload: set them again on the radio after the flash. A PIN-locked radio cannot export or load. You can skip it.

It never picks a serial port itself: it lists the ports it sees and asks. `--memory FILE` uploads a file of your choice; `--chirp FILE.csv` converts a CHIRP CSV export into a Lodestone memory file first and then uploads it exactly like `--memory` (see [CHIRP CSV imports](#chirp-csv-imports)); `--dry-run` walks through the steps and opens no port; `--walkthrough-only` prints the physical walkthrough (what to do at the radio, step by step, with the source of every physical fact in [docs/lodestone/FLASHING.md](docs/lodestone/FLASHING.md)) without touching a port.

```sh
.venv/bin/python tools/lodestone/lodestone-install.py --stock-btf RT_950Pro_V0.29.BTF
.venv/bin/python tools/lodestone/lodestone-install.py --local dist
.venv/bin/python tools/lodestone/lodestone-install.py --local dist --memory my-channels.txt
.venv/bin/python tools/lodestone/lodestone-install.py --local dist --chirp my-chirp.csv
.venv/bin/python tools/lodestone/lodestone-install.py --dry-run --local dist
```

A short run: answer `y` to the export, pick the port, `y` to the backup and the reader (typing `FLASH` to load it), `n` to the SSB patch, `y` to install and `rx`, type `FLASH`, wait for the radio to restart, `y` to the upload, and type `UPLOAD`; it ends with `loaded N lines`. **The memory export and upload have not been run on a radio**; they are tested against fakes only, like the rest of this procedure ([docs/lodestone/BACKUP.md](docs/lodestone/BACKUP.md#what-is-untested)).

The sections below are the same steps by hand. [docs/lodestone/BACKUP.md](docs/lodestone/BACKUP.md) has the full backup procedure.

### CHIRP CSV imports

If your channel list lives in [CHIRP](https://chirp.danplanet.com) (CHIRP's own export, US amateur bands only), give the installer `--chirp my-chirp.csv`: it converts the export into a Lodestone memory file first (printed as it goes, with every skipped row and its reason), then uploads it through the exact step 6 flow above, `UPLOAD` still typed by you. You can also convert on its own:

```sh
.venv/bin/python tools/lodestone/chirp-convert.py my-chirp.csv my-channels.txt
.venv/bin/python tools/lodestone/lodestone-install.py --local dist --chirp my-chirp.csv
```

The converter reads CHIRP's generic CSV columns by name (case-insensitively; a file without a `Frequency` or `Location` column, or with duplicate column names, is refused whole). A row becomes a `ch` line only when its receive and transmit frequencies both lie in the same US amateur band, its mode is FM or NFM, and every value is exactly representable on the radio (frequencies to 10 Hz, CTCSS 60.0-260.0 Hz, three-octal-digit DCS codes). It also mirrors what the radio itself refuses, so an upload never stops part way through a file: FM below 18 MHz, offsets or splits below 64 MHz (HF channels must be simplex), a transmit frequency above 1000 MHz, and the CW-only sub-bands 50.0-50.1 and 144.0-144.1 MHz (no FM privilege there); 60 m is not converted at all. A CHIRP row with Duplex `off` (transmit inhibited) becomes an `rxonly` channel, and a row with Skip `P` becomes a `priority` channel. Anything else (airband or broadcast, digital modes, cross-band splits, out-of-range tones) is skipped with a printed reason and a final count; nothing is rounded, clipped or guessed, and a name the radio cannot hold (non-ASCII or over 16 bytes) is altered with a printed note. Channels are numbered from 1 (or `--start N`) in file order, the output is checked with the same offline grammar check the uploader uses, and a `.sha256` sidecar is written next to it. The converter opens no port and writes nothing to a radio; zones, power and step are left at the radio's defaults for you to set there. A CHIRP driver (`tools/chirp/lodestone_rt950.py`) also opens and saves a Lodestone memory file directly, keeping every field CHIRP cannot show; see `tools/chirp/README.md`.

With `--chirp`, the installer still offers the step 1 memory export first and keeps it in the verified backup folder: the upload replaces whatever channels the converted list covers (it starts at channel 1 unless you give `--chirp-start N`), and step 6 says which range it will replace before you type `UPLOAD`. The converted file is written next to the CSV as `chirp-memory.txt` (refused if one is already there, and never inside the repository); the original CSV is never touched.

## Releases

No release has shipped yet. Version 0.1.0 was built but withdrawn before release because its firmware image was larger than the image size limit, so the `release/` folder is empty until the next version is published.

Once a version is published, its firmware update files live in two places:

- the committed `release/` folder in this repository, with `lodestone-X.Y.Z-rx.ffw` and `lodestone-X.Y.Z-tx.ffw` for every published version (one file per version, never replaced), beside a `SHA256SUMS-X.Y.Z` holding their checksums;
- the GitHub Releases page, as release `vX.Y.Z`, which carries the same `.ffw` files with the full set of release assets (the `.btf` images, the phone app, the install tools and `SHA256SUMS`).

The `rx` file is the receive-only build (transmit compiled out); start with it if you only listen. The `tx` file is the transmit build. While a version is not bench-verified, its GitHub release is marked as a prerelease.

To verify the files in `release/`, run `sha256sum -c SHA256SUMS-X.Y.Z` in that folder. For a GitHub release, download its `SHA256SUMS` beside the files and run `sha256sum -c SHA256SUMS` (add `--ignore-missing` if you downloaded only some of the files).

## Getting a release

Releases are published on the repository's GitHub releases page as `v<LODESTONE_VERSION>`; the version being prepared is in [LODESTONE_VERSION](LODESTONE_VERSION) (0.1.0, not yet released). A release holds, for version `X.Y.Z`:

| File | What it is |
| --- | --- |
| `lodestone-X.Y.Z-rx.btf` and `.ffw` | The receive build (transmit compiled out) |
| `lodestone-X.Y.Z-tx.btf` and `.ffw` | The transmit build |
| `lodestone-web-X.Y.Z.zip` | The browser simulator and its wasm: unpack, serve the folder over HTTP (`python3 -m http.server`) and open `index.html`; it runs the simulator only and never talks to a radio |
| `SHA256SUMS` | Checksums of the files above |
| `BUILD-INFO.txt` | Version, source commit, the Ferrite version it is built from, the toolchain, the build time |
| `THIRD-PARTY-LICENSES.md`, `LICENSE.md` | Licences |

The `.btf` is the firmware image for the stock bootloader. The `.ffw` is Ferrite's update file: the image plus the parts kept in the radio's external flash (text and other data). Flash the `.ffw`, not the bare `.btf`, which leaves those parts out. Check the files before use: `sha256sum -c SHA256SUMS` in the folder.

The text part holds the longer explanations, such as the reasons a transmit is refused and the replies Link sends for a bad message. If the text part cannot be read, those explanations are blank, but the lock after a failed calibration check and the held-PTT refusal are kept in the firmware image and still say what is wrong and how to recover.

Ferrite's own releases are signed with Ferrite's key. Lodestone does not have that key, so **Lodestone's images are unsigned**, and the flasher needs `--dev-unsigned` to take them. The firmware itself shows "Unofficial build" on its boot screen.

## Backing up your radio and the stock firmware

Download the official Radtel `.BTF` for the **exact stock firmware version installed on your RT-950 Pro**. Record the software version from the radio’s About page before loading the reader. The installer displays the stock BTF’s embedded software version and asks you to type the version from the radio. A mismatch stops installation. Follow [the backup procedure](docs/lodestone/BACKUP.md) to build a verified recovery folder for this particular radio. Keep two copies, including one offline. The full SPI flash dump contains factory calibration and your saved settings. Keep it private and outside the repository.

## Installing the phone app

The release carries the phone app as `LodestoneCompanion-<version>.apk` beside the firmware images, with its line in `SHA256SUMS`. A release also carries `COMPANION-BUILD.txt` (the app's version and build number, and whether it is signed) and `lodestone-install-tools-<version>.tar.gz` (see [The easy way: lodestone-install](#the-easy-way-lodestone-install)).

1. If the repository is private, sign in to GitHub with an account that has access. Download the APK and `SHA256SUMS` from the release page on your computer or phone.
2. Check it: `sha256sum -c --ignore-missing SHA256SUMS` in the folder that holds them.
3. Copy it to the phone if you used a computer, then open it. Android asks once to allow installs from the app you opened it with (your browser or file manager); allow that, then confirm the install.
4. Open **Lodestone Companion** and allow the Bluetooth permission when asked.

The release's app is signed with the project's own key. **Every release is signed with the same key, so each one installs over the last.** An APK named `-unsigned.apk` (a build made without the key) will not install over a signed one: uninstall first, which also removes the app's saved settings and repository list.

**Updating.** Use the app's own update check (see [Updating the app](#updating-the-app)), or install the newer APK over the old one as above. A build is accepted only when its build number is higher than the installed one, which `tools/lodestone/release.sh bump` guarantees.

## Flashing

1. Charge the radio, use a reliable programming cable and connect it directly to your computer. Keep the cable connected and the power on until the flasher reports completion and the radio restarts.
2. From the repository, run `just setup` to install the Python tools into `.venv`. On Linux and macOS, use `.venv/bin/python` in the commands below. In Windows PowerShell, create the environment with `py -3 -m venv .venv`, then run `.venv/Scripts/python.exe -m pip install -r tools/requirements.txt`. Use `.venv/Scripts/python.exe` for the commands below. List serial ports before and after connecting the cable with `python -m serial.tools.list_ports`, using the same Python executable. Replace `PORT` below with the new device. It commonly appears as `/dev/ttyUSB0` on Linux, `/dev/cu.usbserial-…` on macOS, or `COM3` under **Ports (COM & LPT)** in Windows Device Manager.
3. [Build and verify the recovery folder for your radio](docs/lodestone/BACKUP.md) before installing Lodestone. Download the release and verify its `SHA256SUMS`. Start with the receive-only `rx.ffw` image if you only listen. This firmware is intended for use in the United States.
4. Run the first command below to check the release and the backup without connecting to the radio. Replace the example version and backup path with your own. When it passes, run the second command and follow the flasher's prompts.

```sh
.venv/bin/python tools/flash.py --dry-run - lodestone-X.Y.Z-rx.ffw --backup ../radio-backups/my-radio/flash.bin --dev-unsigned
.venv/bin/python tools/flash.py PORT lodestone-X.Y.Z-rx.ffw --backup ../radio-backups/my-radio/flash.bin --dev-unsigned
```

The release packers and cable flasher refuse Lodestone application images larger than 970,752 bytes (948 KiB), excluding the BTF key block. The install walkthrough runs the same file check before it offers to flash. The tools check the model and verify any package signature before using the image. Unsigned development packages require the explicit option shown above. Use Python 3.11 or later for the host tools. Companion shows firmware instructions and updates its own APK. Install radio firmware from a computer with the cable.

If the flasher is waiting for the bootloader, turn the radio off. Hold the **bottom two side keys** while you turn it back on. The stock bootloader can start this way even when the application is incomplete.

### Flashing safely and recovering from a failed flash

The flasher checks the model tags, image size, stack pointer and reset vector before it opens the port. It checks every bundled file against the update manifest and checks the final padded MCU write range. The stock bootloader occupies the first 12 KiB of MCU flash. The application transfer starts after that region. The reader fits below the stock icons and marker and reads the external flash without writing to it. The host validates update parts against the external flash map before writing, including protection for factory calibration, the bootloader update area, the layout header and the migration mark.

If the cable disconnects or the radio loses power, the application can be incomplete and fail to boot. Reconnect the cable, start the flasher again, and use the bottom-two-side-keys power-on sequence. Retry the complete transfer from the start. If the failure happened during the first reader load and there is no verified recovery folder yet, use the [reader recovery procedure](docs/lodestone/BACKUP.md#recovering-before-the-backup-is-complete). Once you have a verified backup you can also [return to stock](#going-back-to-stock).

If the flasher reports that the bootloader did not acknowledge completion, check what the radio starts. If it already runs the intended Lodestone build, run the same flash command with `--parts-only` added to finish writing the verified release's SPI parts. Otherwise, re-enter the bootloader and retry the entire transfer. If the radio will not enter the bootloader, remove the battery, wait ten seconds, then reinstall it and retry the bottom-two-side-keys sequence. [Radtel firmware update guide](https://manuals.plus/m/d81dcc9dcd074f03a970d443bac362ccbef39a46bcc26a8acd40a16dfb87d969)

The first reader load overwrites the beginning of stock firmware before it can be read. The backup tool checks the supplied stock file against all comparable bytes that survive that load and uses the file for the overwritten pages. Verify the installed version yourself before the first write. A difference confined to those first pages cannot be detected. The bootloader also cannot match a backup's recorded unique ID to the radio on the cable. Keep each radio's backup separate. Physical flash damage, a damaged stock bootloader and an interruption during external-flash migration can still require service or a separate SPI restore. The transfer and recovery tests use simulated radios.

## Compatibility checks

- The `.ffw` manifest names the model, and the flasher refuses a file "for model X, not this radio (RT-950)". The images also carry the model tag `RT-950`, which the stock bootloader checks, and it rejects a mismatched tag.
- The firmware is for the RT-950 Pro's AT32F403A processor. At boot it checks the chip ID; if it does not match, receive still works, the boot screen waits for a key, the info page shows "Unknown", and transmit is locked in tx builds. The firmware has no board-revision detection: its pin map is fixed at compile time. Do not flash it to any other radio.
- A missing receiver chip fails its boot check, and transmit is refused.

## Going back to stock

Use the previously verified recovery folder for this radio. The saved `stock-restore.BTF` restores the MCU application area, including the captured stock icons and marker. Run the dry run first, then reconnect in the stock bootloader and use your cable port.

```sh
.venv/bin/python tools/flash.py --dry-run - ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
.venv/bin/python tools/flash.py PORT ../radio-backups/my-radio/stock-restore.BTF --backup ../radio-backups/my-radio/flash.bin
```

Restoring the MCU leaves the external SPI flash untouched. If you also need to restore saved settings or memories in SPI, follow [the separate SPI restore instructions](docs/lodestone/BACKUP.md#returning-to-stock) before returning to stock.

## Updating the SSB patch (optional)

USB, LSB and CW in HF mode need the SI4732 SSB patch from the radio's own stock firmware. Lodestone does not distribute it. Give the flasher your stock `.BTF` with `--ssb-from`, or use `MENU 0 9 6` (SSB patch) to see its state.

## Applying the SSB patch from your stock firmware

`tools/lodestone/flash-with-stock-patch.sh` puts the backup and the patch from your own stock file together. It checks the backup folder against its manifest, runs `tools/ssbpatch.py` on the stock file (the patch's size, record count and SHA-256, and whether it is the known patch from stock V0.18-V0.29), prints the exact `tools/flash.py` command with `--backup`, `--ssb-from` and `--dev-unsigned`, and runs it with `--dry-run`. It flashes only with `--yes`.

```sh
tools/lodestone/flash-with-stock-patch.sh lodestone-X.Y.Z-rx.ffw ../radio-backups/2026-11-29-myradio RT_950Pro_V0.29.BTF
tools/lodestone/flash-with-stock-patch.sh lodestone-X.Y.Z-rx.ffw ../radio-backups/2026-11-29-myradio RT_950Pro_V0.29.BTF --port PORT --yes
```

The patch is bundled into the image on your computer as it is flashed, and Lodestone moves it into the SPI flash at its first start. It is never copied into the repository or a release.

---

# Developer manual

## Repository layout

| Path | What |
| --- | --- |
| [`firmware/`](firmware) | The radio image: start-up and safe state, the hardware layer, pins, tasks |
| [`crates/ferrite-core`](crates/ferrite-core) | Logic tested on the PC: messages, frequencies, transmit checks, flash map, link protocol |
| [`crates/ferrite-ui`](crates/ferrite-ui) | Drawing layer and widgets |
| [`crates/ferrite-app`](crates/ferrite-app) | Screens and the UI state machine, shared by the firmware and the simulators; the terminal |
| [`crates/ferrite-radio`](crates/ferrite-radio) | Chip recipes: tuning, modes, squelch, transmit sequences |
| [`crates/ferrite-store`](crates/ferrite-store) | The external-flash store, safe against a power cut |
| [`drivers/`](drivers) | BK4829, SI4732, ST7789, W25Q, keypad and NMEA drivers |
| [`digimodes/`](digimodes) | AFSK, FX.25, APRS, DSC, SSTV and their DSP |
| [`reader/`](reader), [`restorer/`](restorer) | The read-only backup reader and the back-to-stock restorer |
| [`sim/`](sim), [`sim-web/`](sim-web) | The radio on the PC with the firmware's own code |
| [`web/`](web) | The browser channel page: a CHIRP CSV or a dump to a memory file, offline |
| [`tools/`](tools) | Packing and flashing, size and fast-flash checks, UI test runners |
| [`tools/lodestone/`](tools/lodestone) | Lodestone's release scripts and build container |
| [`docs/lodestone/`](docs/lodestone) | Plan, M0 baseline, source verification, references, screenshots |
| [`docs/upstream/`](docs/upstream) | Ferrite's own README, kept for reference |

Also: [UPSTREAM.md](UPSTREAM.md) (where the base came from), [CHANGES-LODESTONE.md](CHANGES-LODESTONE.md) (every Lodestone change), [DEVELOPING.md](DEVELOPING.md) (Ferrite's developer guide, which still applies), [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md).

Ferrite's code is Rust on Embassy for the AT32F403A. Each hardware item has one owning task (input sampler, DSP, radio, UI, storage, link, GPS); see DEVELOPING.md for the task table and its rules, among them: code that runs per sample or from interrupts must sit in the zero-wait part of flash (`tools/slowcheck.py` fails the build otherwise), and the code must never write calibration (SPI 0x00F000-0x00FFFF), the update area (0x300000 and up) or the MCU's option bytes.

`tools/slowcheck.py` checks that interrupt code never reaches slow flash. It tells apart local symbols that share a name but come from different codegen units, by address. The compiler's machine outliner stays off in the firmware build: its shared fragments would save flash, but the TX stack analyzer reads them as call cycles.

## Toolchain

- Rust nightly pinned in [rust-toolchain.toml](rust-toolchain.toml): `nightly-2026-12-05` (keeping frame pointers only in non-leaf functions on `thumbv7em-none-eabihf`), with `rust-src`, `llvm-tools` and `clippy`, and the targets `thumbv7em-none-eabihf` and `wasm32-unknown-unknown`.
- UI flash deduplication (Ferrite v0.9.13): banded regions in `ferrite-ui` pass drawing closures through `thunk::Draw` without per-closure `dyn` vtables (kept outside `canvas` so `memory.x` does not pull closures into fast flash), `Screen` derives `PartialEq` only under `cfg(test)` while runtime comparisons match variants or discriminants directly, and `Cursor` / `App::list_cue` take `&dyn Fn(u16) -> bool` so one cursor implementation is shared across every filtered list screen.
- UI readback helpers (Ferrite v0.9.13): `crates/ferrite-app/src/uistate.rs` emits the same byte-identical Link/Live View readback text with fewer call sites (`Desc::ln` out of line, `kns` for key=number runs, `kw` for enum words including Lodestone's `rad950`, and `sq` for space-prefixed quoted strings).
- cargo-nextest 0.9.151 and `just` 1.40.0 (the M0 baseline used these; Ubuntu's own `just` is too old for the justfile).
- ARM binutils (`arm-none-eabi-*`), git, rustup, Python 3 with the in-repo `.venv` from `tools/requirements.txt`.
- `just setup` installs the toolchain, cargo-nextest and the `.venv`, and says what is missing; `just doctor` compares installed versions to the pins and installs nothing.

## Building offline in Docker

The build container ([tools/lodestone/Dockerfile.build](tools/lodestone/Dockerfile.build): Ubuntu 24.04, build tools, ARM binutils, X11 and Wayland headers for the simulator, rustup, `just` 1.40.0) runs the release script. Build on your own machine so no hosted build minutes are spent:

```sh
docker build -f tools/lodestone/Dockerfile.build -t lodestone-build . && docker run --rm -v "$PWD":/work lodestone-build bash tools/lodestone/release-build.sh
```

[tools/lodestone/release-build.sh](tools/lodestone/release-build.sh) runs `just setup`, then `just test` and `just lint` (skip them with `--skip-tests`), then builds the receive and tx images with `just image` and writes `dist/lodestone-<version>/` with the `.btf` and `.ffw` of each, `BUILD-INFO.txt`, the licence files and `SHA256SUMS`. It requires `LODESTONE_VERSION` to be `X.Y.Z`. Files created by the container in `dist` and `target` belong to root.

## The just recipes

`just --list` shows them all. The ones Lodestone uses:

| Recipe | What it does |
| --- | --- |
| `just setup` | Make `.venv`, install the pinned toolchain and cargo-nextest, report optional parts |
| `just doctor` | Check installed versions against the pins |
| `just test` | Host tests (nextest), the drivers with all features, the tools' Python tests; log in `target/just/test.log` |
| `just lint` | Clippy with warnings as errors on the host crates, the radio build and the reader |
| `just image KIND` | Build an image: `receive`, `tx`, `tx-bench` or `reader`, into `target/*.btf` and `.ffw` |
| `just uitest` | The UI tests, on simulators in parallel by default |
| `just flash NAME` | Build a named radio's image and flash it with its backup |
| `just keys`, `just ui`, `just term` | Press keys, read the screen as text, or run terminal lines on a connected radio |

Run the simulator with the Cargo aliases below. The justfile also imports an optional `personal.just` (copy [personal.just.example](personal.just.example)) with the Ferrite maintainers' bench and signing recipes. Those need bench equipment and keys Lodestone does not have, and are not used here.

## The simulator

```sh
cargo sim       # render every screen to target/sim/*.png
cargo simw      # the radio in a window with a clickable front panel (-- --fresh starts at setup)
cargo simweb    # the simulator as wasm for a web page (sim-web/README.md)
```

The screenshots in this manual come from `cargo sim`, which renders 240 by 320 pixel screens with synthetic data. The simulator runs the firmware's own UI code but is not a radio: it does not model RF, and its KISS port is only a test buffer. `cargo simw` can open a pseudo-terminal or a TCP port as the radio's cable (see DEVELOPING.md). Nothing seen in the simulator counts as proof that a feature works on the radio.

### The web channels page

The page uses shared files under `third_party/`. From the repository root, run
`python3 -m http.server 8000 --bind 127.0.0.1` and open
`http://127.0.0.1:8000/web/channels/`. Stop the server with Ctrl+C when you finish.

Pick a CHIRP CSV export or a Lodestone dump. The page checks it against the same US amateur rules as
[`tools/lodestone/chirp-convert.py`](tools/lodestone/chirp-convert.py), lists every row it leaves out
with the reason, and downloads a memory file for the radio's `load`. Nothing leaves the browser.

The rules are shared with the converter: `web/channels/chirp.mjs` is the browser half of that tool,
and `web/channels/lines.mjs` is the radio's own `ch` and `zone` lines. `node --test
web/channels/*.test.mjs` runs both against the converter's frozen fixtures.

## Tests and lint

- `just test` for the host tests. In the M0 baseline run: all passing (6 slow), 24 skipped; the drivers, the Python tools and the web channel page's Node tests also passed.
- `just lint` for clippy (warnings are errors) on the host crates, the radio build (`cargo fw-clippy`) and the reader.
- `just uitest` (or `python3 tools/uitest.py --sim auto`) runs the on-radio UI tests against the simulator.
- `python3 -m unittest discover -s tools/lodestone/tests` runs the tests of Lodestone's backup, SSB patch and install scripts. They need no radio: a fake reader speaking the reader's protocol, synthetic backups and synthetic stock-like files with fake SSB records, scripted answers for the installer.
- `python3 tools/stackcheck.py` checks each firmware task's deepest call path against the remaining stack room and fails if `store::make`'s own frame exceeds 3 KB (the firmware store is initialized in place in its static rather than staged on the UI task's stack). `python3 -m unittest tools/tests/test_stackcheck.py` tests those limits against synthetic disassemblies.
- Before a commit, the full list is in DEVELOPING.md ("Before a commit").

## The flash and RAM budget

The radio reads display prompts from the text pack in SPI flash when it draws them. Install the matching `.ffw` update if the Checks page reports a missing pack. The menu numbers, calibration lock and power-on PTT warnings, update instructions and recovery messages remain in the radio firmware. The firmware stores common key names once. The hint bar and cable readback use the same labels, even when the pack is missing. Diagnostic messages also remain in the firmware.

Measured in M0 on the unmodified base ([docs/lodestone/m0/BASELINE.md](docs/lodestone/m0/BASELINE.md)); every later milestone must fit inside it:

| Region | Used | Limit | Free | Used |
| --- | --- | --- | --- | --- |
| Flash (text 818,960 + data 708) | 819,668 bytes | 1,036,288 bytes | 216,620 bytes (about 211 KiB) | 79.1% |
| RAM (data 708 + bss 65,552) | 66,260 bytes | 98,304 bytes | 32,044 bytes (about 31 KiB) | 67.4% |

After M1, merged with the KISS fixes (`cargo fw`, the same build as M0's measurement): flash 826,808 bytes (text 826,100 + data 708), 5,504 bytes more than master with the KISS fixes (821,304), leaving 209,480 bytes (79.8% used); RAM 68,604 bytes (data 708 + bss 67,896), the same as master with the KISS fixes (M1 adds none). The boot mark drawn in code replaced Ferrite's logo masks (which lived on the SPI flash) and its wordmark font (952 bytes of MCU flash, removed). The reader image is unchanged by M1.

Flash starts at 0x08003000, after the stock bootloader, with 1012 KiB. The size of the baseline images: `ferrite-tx.btf` 844,800 bytes and `ferrite-tx.ffw` 897,603 bytes. The two items most likely to press on the budget are the Codec 2 voice work (private builds only, measured first) and a real KISS transmit queue (the 8-frame queue added 1,636 bytes of flash and 2,344 bytes of RAM, measured on the KISS branch: flash 821,304 bytes, RAM 68,604 bytes).

## The release process

Releases are built on the maintainer's own machine, offline, to avoid spending hosted CI minutes, and then published. [tools/lodestone/release.sh](tools/lodestone/release.sh):

1. **Bump the version every release:** `tools/lodestone/release.sh bump [patch|minor|major]` (default patch). It needs a clean tree, raises `LODESTONE_VERSION` and the phone app's build number (`companion/VERSION-CODE`), appends a line to `CHANGES-LODESTONE.md` and commits.
2. Build with the Docker command above, adding the read-only mount of the owner's signing-key folder so the phone app is signed (see [Building the Companion app](#building-the-companion-app)). The folder then holds the firmware images, `LodestoneCompanion-<version>.apk`, `lodestone-install-tools-<version>.tar.gz`, `SHA256SUMS` and the notes' sources.
3. **Publish:** `tools/lodestone/release.sh publish dist/lodestone-<version>`. It refuses if the folder name does not match `LODESTONE_VERSION`, if the asset inventory or any checksum differs from `SHA256SUMS`, if the tree has uncommitted changes, or if the tag already exists. It tags `v<version>`, pushes the tag, and uploads the verified assets with the checksum manifest. Publishing requires Python 3.11 or later, Bash 4 or later, and `gh` signed in to an account with repository write access.

There is also a GitHub workflow, [.github/workflows/lodestone-release.yml](.github/workflows/lodestone-release.yml), that runs the same build script. It is **manual dispatch only**: it starts only when someone presses "Run workflow" in the Actions tab or runs `gh workflow run lodestone-release.yml -f previous_companion_code=N [-f publish=true]`, and never on a push, tag, pull request or schedule. To publish an existing `v<version>` tag, dispatch it on that tag with `--ref v<version>`. The `.github/workflows/ci.yml` workflow is manual too. Hosted Actions minutes are limited, so the usual path is the offline build, and pull requests are checked by the landing gate (`tools/lodestone/gate.sh full`, run on the maintainer's build host), not by hosted CI.

## Building the Companion app

In Companion, open **More > RTTY**, turn on **Listen** and allow microphone access. Play receiver audio near the phone. Use 45.45 baud with a 170 Hz shift (2125 Hz mark and 2295 Hz space). If the tones are reversed, stop listening, switch **Reverse** and listen again. The phone keeps up to 100 decoded lines in memory. It does not record the audio or transmit. Leaving the screen stops capture. See the RTTY check in [Bench tests](docs/lodestone/BENCH-TESTS.md).

The app is in `companion/`: Kotlin and Jetpack Compose, one Gradle module, minSdk 26, package `dev.lodestone.companion`. The code is split so each part can be tested alone:

| Folder (under `companion/app/src/main/java/dev/lodestone/companion/`) | What it holds |
| --- | --- |
| `protocol/` | The link frame (COBS, CRC-16), message and state records, KISS and AX.25, station, channel and SSTV helpers. Pure Kotlin, unit-tested. The wire format follows the firmware's `crates/ferrite-core/src/link.rs` and `docs/lodestone/m0/VERIFY-BASE.md`. |
| `transport/` | `RadioTransport` (the byte pipe), `BleTransport` (the real BT513 bridge: service 0xFFE0, characteristic 0xFFE1 write-without-response and notify, 20 byte writes, the optional 0xFF31 speed unlock), and `MockTransport` with `MockRadio`, a simulated radio that speaks the real protocols. The loopback tests use `LocalTransport`. Reconnecting closes the old socket and discards unread bytes from the previous connection. |
| `session/` | `RadioSession`: the handshake, requests and answers, events, keepalive, the KISS side. |
| `data/` | Settings, the encrypted token store, the repeater store (SQLite), CHIRP CSV import, the subset selector, and `MemoryFileEditor` (a Lodestone memory dump's rules and round trip). |
| `update/` | The in-app updater: the pure rules (`UpdateCore.kt`), HTTPS, the Android platform, and the state machine. |
| `ui/` | The screens. They are stateless functions of one `AppUiState`, so the screenshot test can draw any state. |

Everything runs against `MockTransport` in the tests and in the screenshots and is the app's **Demo mode**. Never connect to a radio from a test.

**Build and test offline, in Docker, on your build host** (Gradle is never run on a workstation):

    tools/lodestone/companion-build.sh            # unit tests + screenshot render, then the release APK
    tools/lodestone/companion-build.sh --skip-tests

It runs `tools/lodestone/companion-inner.sh` in a throwaway `eclipse-temurin:17-jdk` container (the Android SDK and Gradle are downloaded into a cache folder on first use) and writes `dist/lodestone-<version>/LodestoneCompanion-<version>.apk`, `COMPANION-BUILD.txt`, and the APK's line in `SHA256SUMS`. The unit tests re-render `docs/lodestone/screenshots/companion/` (Robolectric native graphics with Compose's screenshot capture, headless). Without the signing key the build still works and produces `-unsigned.apk`, and says so loudly; `--require-key` makes that a failure.

**Version.** `versionName` is `LODESTONE_VERSION`. `versionCode` is `companion/VERSION-CODE`, raised by `tools/lodestone/release.sh bump` along with the version. `tools/lodestone/companion-build.sh` fails when `versionCode` is not higher than the last released build's (it reads the newest GitHub release's `COMPANION-BUILD.txt` when `gh` can, and every other `dist/lodestone-*/` folder), because Android refuses to install a lower or equal build over an installed one.

### The signing key, and who runs what

The key is made **once, by the owner**, and kept outside the source in a folder with mode 700 (default: `lodestone-signing` in the owner's Documents folder) holding `lodestone-companion.jks` and `signing.properties` (storePassword, keyAlias, keyPassword). Gradle reads that folder from `LODESTONE_KEYSTORE_DIR` (else `keystore/` at the repository root); a release build is signed when the files are there and unsigned otherwise. Git ignores `keystore/`, `*.jks`, `*.keystore` and `signing.properties` everywhere. The offline build mounts the folder read-only into the container. No script, agent or CI job creates, reads aloud or uploads the key by itself; `tools/lodestone/signing-setup.sh` holds the owner's steps:

| Command (the owner runs it) | What it does |
| --- | --- |
| `signing-setup.sh create` | Makes the folder and a new RSA 4096 key valid for 30 years, with random passwords read from `/dev/urandom` and never printed. Refuses if a key is already there. Writes and prints only the public certificate SHA-256. |
| `signing-setup.sh install-local REPO` | Copies the two files into `REPO/keystore/` (mode 600) and the public fingerprint to `REPO/companion/SIGNING-CERT-SHA256`. **Commit that fingerprint file:** the build then refuses to produce an APK signed with any other key. |
| `signing-setup.sh install-x` | Prints the steps (add `--run` to run them) that copy the key to the build host and to the repository's checkout on X, never through git. Needs `LODESTONE_BUILD_HOST` and `LODESTONE_X_REPO`. |
| `signing-setup.sh push-ci` | Sets the GitHub secrets `LODESTONE_KEYSTORE_B64` and `LODESTONE_SIGNING_PROPERTIES` from the folder's files, through standard input. |

**Back the folder up.** Lose the key and installed apps can never be updated in place again.

### Releases include the app

`tools/lodestone/release-build.sh` builds the firmware images and, by default when the key is present, the app (`--with-companion` forces it, signed or not; `--no-companion` leaves it out), then packs `lodestone-install-tools-<version>.tar.gz` and lists every asset in `SHA256SUMS`. Run it in the build image with the key folder mounted read-only:

    docker build -f tools/lodestone/Dockerfile.build -t lodestone-build .
    docker run --rm -v "$PWD":/work -v "$HOME/Documents/lodestone-signing":/signing:ro -e LODESTONE_PREVIOUS_COMPANION_CODE lodestone-build bash tools/lodestone/release-build.sh

`tools/lodestone/release.sh publish` writes release notes for each verified asset and the checksum manifest. Publishing requires `LODESTONE_PREVIOUS_COMPANION_CODE`, `ANDROID_HOME` with Android Build Tools 34.0.0, and the committed public certificate fingerprint described above. Before staging any files, the publisher verifies the checksummed Companion APK against that fingerprint, checks the `dev.lodestone.companion` package name, and confirms that the APK's `versionCode` exceeds the previous release's. Firmware-only and unsigned builds remain available for local development. The manual `.github/workflows/lodestone-release.yml` workflow requires signing material. Enter the last published Companion APK's `versionCode` in `previous_companion_code`, including when running from a tag. Use `0` only for the first release. Missing or malformed values stop the workflow before signing.

## Contributing to this repository

- Every change adds one entry to [CHANGES-LODESTONE.md](CHANGES-LODESTONE.md), with the files it touches.
- Commits are authored as the repository owner; commit messages for AI-assisted work carry a co-author trailer.
- Do not use em dashes in documentation. Use commas, colons or parentheses.
- Do not claim a feature works on a radio from simulation alone.
- Never put secrets, radio backups, real callsigns' private traffic, real location logs or stock firmware binaries in the repository. Use synthetic data in tests and screenshots.
- Python exception handlers print the exception with a location prefix and call `traceback.print_exc()`.
- Builds and tests belong in throwaway containers.
- No live radio work (backup, flash, restore or keying a transmitter) without the owner's explicit decision.
- The Ferrite project's own contributing guide, contributor agreement, stewards list and AI assistant notes are kept in [docs/upstream/](docs/upstream/README.md) for reference; they are written for the Ferrite project, not for Lodestone.

Development uses AI coding agents working under the owner's review; the owner reviews, integrates and commits each milestone ([docs/lodestone/PLAN.md](docs/lodestone/PLAN.md)). For a successor taking over, see [docs/lodestone/HANDOFF.md](docs/lodestone/HANDOFF.md).

---

# Roadmap

From [docs/lodestone/PLAN.md](docs/lodestone/PLAN.md). M0 is done; M1 is built and simulator-tested, not yet tried on a radio.

- **M0 Base (done).** Build and test unmodified Ferrite v0.9.8 in Docker (tests, lint, simulator screenshots, the tx image), measure flash and RAM, verify the board, flash map, protected regions, modem and KISS path, Bluetooth profile and audio paths, and record every dependency's licence.
- **M1 Slots (built, in review).** Done: slot roles (`MENU 0 1 6 5`, Off by default), A large on home with roles on, the Lodestone name and mark, the power dial, Green phosphor and Amber. Still open: roles On by default after a hardware check, an S-meter dial on receive and a meter screen, a quick panel with tabs and favourites on 1 to 9, an "oldtimer" theme with an analog S-meter. Planned scope: an operating slot A with voice PTT and audio priority, a tracked slot B, an APRS slot C, a Monitor B function, a new home layout (A strongest, B as a tracking row, C as an APRS row), daylight and night palettes, tested at the radio's resolution in the simulator.
- **M2 Tracking (Simulated).** A spectrum and waterfall for slot B (`MENU 0 1 6 6`), a bounded hit history, consolidation of hits, CTCSS and DCS capture, multi-group scan, temporary skip, scratch memories and scan return; repeater matching from memories and offline imports, labelled observed, imported or inferred; offset candidates are receive-only until accepted. Verified in the simulator and offline container; never run on a radio.
- **M3 APRS.** Inbox and outbox, threads by callsign and SSID, duplicate removal, quick replies, keypad composition, acknowledgements and retries, saved messages; position and telemetry schedules showing enable state, fix age and next send; deferral when the channel is busy.
- **M4 SSTV.** A capture profile, timed capture metadata, a gallery, export, and a prepare-and-send path through the Android app, with a pause indication.
- **KISS TNC (kept in every build; fixes built and tested, Simulated).** A real transmit queue that reports when it is full, TXTAIL, leaving KISS with 0xFF, and reports of frames dropped for a busy channel or a refused key-up, all described in the KISS section. Tested on a host and in the app's tests; not yet tried on a radio.
- **M5 Packet.** Connected-mode AX.25 at 1200 baud (after the modem and KISS paths are verified), a BBS terminal, transcripts and shortcuts, tested against an independent test peer and a mock BBS.
- **M6 Winlink.** B2F over AX.25 with secure login, compression, message IDs and a persistent mailbox, with explicit send and receive, tested against a peer or captured fixtures. The Companion currently has offline codecs for message IDs, proposals and handshake lines. The handshake tests use synthetic greetings and station IDs. They do not establish a live session or send mail.
- **M7 Companion.** The Android app (native UI) with a Bluetooth transport checked against the radio's profile, a mock transport, all screens, and session handoff and ownership.
- **M8 Voice (experimental).** Buffered half-duplex FM voice through the phone, a codec evaluation, and transmit safety tested with injected failures. Gated on hardware.
- **M9 Data.** Backup with a manifest and coverage report, safe flashing with a dry run, restore and return to stock, CSV and CHIRP-compatible memory files, and exports.
- **M10 Handoff.** The final README, screenshots, credits, measured memory, verification tiers and a manual hardware acceptance procedure.

---

## Developer checks

Run `tools/lodestone/checks/run-all.sh` for the source checks. In a checkout the
runner uses Git's index to enumerate files. In a copied build tree or a mounted worktree whose Git metadata is unavailable, it scans the
source files present and reports that scope. It reports credential-like
filenames without opening them and reports content matches without printing
their values. It also checks the Required Notice, project credits, README
paths and commands, and PNG structure.

The Docker development build also measures the linked firmware. Release builds
check both firmware variants against
[limits.toml](tools/lodestone/checks/limits.toml), then verify every final file
against SHA256SUMS. The companion build reads its versionCode from the APK
before writing release metadata. For a build with the companion app, set
`LODESTONE_PREVIOUS_COMPANION_CODE` to the previous published APK's versionCode
from its COMPANION-BUILD.txt. Use 0 only for the first APK release. The manual
workflow takes that number as an input.

# Credits and licences

- **ft8_lib**, by Kārlis Goba (YL3JG), MIT, https://github.com/kgoba/ft8_lib, pinned at `9fec6ca39886edbf96f4f5e71edc76da5074e871`. Ported to Kotlin, receive path only. Sample WAVs and accompanying WSJT-X decode text from the pin are used as MIT test fixtures.
- **kissfft**, by Mark Borgerding, BSD-3-Clause, https://github.com/mborgerding/kissfft. Its FFT code as included in the ft8_lib pin informed the Kotlin FFT port.
- **WSJT-X** and [The FT4 and FT8 Communication Protocols](https://wsjt.sourceforge.io/FT4_FT8_QEX.pdf) are protocol references. No code from WSJT-X is copied or linked. Working-frequency examples follow the [WSJT-X User Guide](https://wsjtx.github.io/wsjtx/guide-full.html), frequency data only.

- **Ferrite** by Alex Harvey and contributors, https://github.com/FerriteFW/ferrite, https://ferritefw.dev/. Lodestone is built from Ferrite v0.9.8 (commit 54a1c627d1365f6b0ef0462e8081e4a4d0413a01), imported without Ferrite's history; see [UPSTREAM.md](UPSTREAM.md). Ferrite's own README is kept at [docs/upstream/FERRITE-README.md](docs/upstream/FERRITE-README.md). Lodestone is an unofficial build based on Ferrite and is not supported by the Ferrite project.
- **Ferrite safety fixes.** Lodestone includes selected fixes from Ferrite v0.9.9 (6dfee849f9b43fed4978e9ded2ab74854a9b57b1) and v0.9.10 (b5fd2a7baa71a3cea2b58ac99e045617849b8c73), by Alex Harvey and Ferrite contributors. The exact upstream changes are listed in [UPSTREAM.md](UPSTREAM.md).
- **Licence.** The firmware is under the PolyForm Noncommercial License 1.0.0, kept unchanged with its Required Notice in [LICENSE.md](LICENSE.md): "Required Notice: Copyright 2026 Alex Harvey (https://ferritefw.dev)". Use is noncommercial only. The Lodestone Companion app's own code is MIT, Copyright (c) 2026 billjr99 ([companion/LICENSE.md](companion/LICENSE.md)); the files ported into it and the bundled data keep their own licences, listed in [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md). The built app links PolyForm-licensed ported files, so the app as a whole stays noncommercial; only its MIT files are free for other use. Lodestone is a personal, noncommercial project.
- **Names and logo.** The names "Ferrite", "Ferrite Console" and "Ferrite Pocket" and the Ferrite logo belong to the Ferrite project ([TRADEMARKS.md](TRADEMARKS.md)). Lodestone uses its own name and no Ferrite logo: the logo's masks and its wordmark font were removed from the firmware and tools in M1. Screenshots and references to Ferrite here are for explaining where Lodestone comes from.
- **SPARK (firmware) and Spark Studio (desktop app) by SP3ARK, RadioGrid, https://site.radiogrid.online/spark**. SP3ARK develops these projects independently of Radtel. Their Morse practice concepts informed the original Lodestone implementation. They also provided the visual inspiration for Lodestone's screens (including RX diagnostics, Channel packs, Green LCD, and Custom hue themes) and for the Lodestone Companion app's screens (its visual hierarchy, waterfall operation, keypad favourites, radio view, live view and radar); no SPARK code is copied, and no SPARK images or assets are used. SPARK is closed source and publishes no licence; Lodestone's screens are original designs.
- **APRS digipeater protocol references.** [TAPR/ARRL AX.25 v2.2, July 1998](https://files.tapr.org/tech_docs/AX25/AX25.2.2.pdf) describes the AX.25 address and frame fields. Bob Bruninga's [New-N guidance](https://www.aprs.org/fix14439.html) and [WIDE1-1 fill-in guide](https://www.aprs.org/newN/WIDE1-1settings.txt) describe APRS digipeater path conventions. Lodestone uses these documents as protocol references and implements the rules in its existing APRS stack.
- **NIST radio stations WWV and WWVH.** The shortwave guide's built-in frequencies (WWV 2.5, 5, 10, 15, 20 and 25 MHz; WWVH 2.5, 5, 10 and 15 MHz) are taken from the NIST station pages: [Radio Station WWV](https://www.nist.gov/pml/time-and-frequency-division/time-distribution/radio-station-wwv) and [Radio Station WWVH](https://www.nist.gov/pml/time-and-frequency-division/time-distribution/radio-station-wwvh). The frequencies are facts; no NIST text or code is copied.
- **Amateur Radio on the International Space Station (ARISS).** The VHF packet profile uses ARISS's published frequency and packet operations guidance. [Contact the ISS](https://www.ariss.org/contact-the-iss.html)
- **Paul Turner G4IJE and Don Rotier K0HEO.** Their published PD modes specifications informed the PD120 encoder and timing tests. [The development of the PD modes](https://www.classicsstv.com/pdmodes.php) · [The PD120 mode](https://www.classicsstv.com/pd120.php)
- **JL Barber (N7CXI), *Proposal for SSTV Mode Specifications*, Dayton SSTV forum, 20 May 2000.** The VIS codes, the scan timings and the picture sizes of the received SSTV modes (Robot 36, Martin M1 and M2, Scottie S1, S2 and DX, PD50, PD90 and PD120) are taken from this paper. It is offered "for use or publication by anyone who finds them useful"; the numbers are facts, no paper text or code is copied. [The paper](http://barberdsp.com/files/Dayton%20Paper.pdf) (a mirror: <http://k183.bake-neko.net/densi/doc/DaytonPaper.pdf>)
- **Howard Hinnant's chrono-Compatible Low-Level Date Algorithms** (http://howardhinnant.github.io/date_algorithms.html, public domain): clean-room implementation of `days_from_civil` and `civil_from_days` in `crates/ferrite-core/src/gps.rs`.
- **CelesTrak** (https://celestrak.org/, Dr. T.S. Kelso). The Companion downloads the amateur group's orbital elements (`gp.php?GROUP=amateur`) when you tap Refresh; nothing from CelesTrak is bundled in the app. The unit tests keep one public download (`companion/app/src/test/resources/sat/amateur.json` and `amateur.tle`, 2026-12-05) as fixtures.
- **SatNOGS DB** (https://db.satnogs.org/) by the Libre Space Foundation and contributors, licensed **CC BY-SA 4.0** (https://creativecommons.org/licenses/by-sa/4.0/). The Companion downloads its transmitter list when you tap Refresh and keeps only the 2 m and 70 cm FM, APRS and beacon channels; the app shows this credit on the Satellites screen and in Settings, About. The unit tests keep a few transmitters, fields reduced, in `companion/app/src/test/resources/sat/satnogs-transmitters.json` (2026-12-05, CC BY-SA 4.0, Libre Space Foundation and SatNOGS DB contributors). Ferrite's own sample satellites already carried SatNOGS transponders under the same licence.
- **Skyfield** (https://rhodesmill.org/skyfield/, MIT) and the **sgp4** package (https://pypi.org/project/sgp4/, MIT, Vallado's SGP4) produced the Companion's reference numbers (`companion/app/src/test/resources/sat/gen_reference.py`, run in a container); neither is part of the app or the firmware.
- **Natural Earth** (https://www.naturalearthdata.com/, public domain, terms at https://www.naturalearthdata.com/about/terms-of-use/). The Companion map uses the 1:110m land, coastline, and admin-0 land borders (physical 5.1.0, physical 5.1.0, and cultural 5.1.1). SHA-256 lines for the inputs and the binaries are in companion/app/src/main/assets/basemap/SOURCE.txt. No Natural Earth code is copied. OpenStreetMap is not used.
- **OurAirports** (https://ourairports.com/data/, data dictionary at https://ourairports.com/help/data-dictionary.html, public domain: "All data is released to the Public Domain, and comes with no guarantee of accuracy or fitness for use."). The Companion ships a filtered offline extract of US airport frequencies (`companion/app/src/main/assets/airports/us-airport-freqs.bin`, built by `tools/lodestone/airports/build-airport-extract.py` from the pinned commit `21987acd95a115b5eed0238bf2a7efc07dbfd767` of `davidmegginson/ourairports-data`): identifiers, airport names, positions and the UNIC, A/D, APP, APP/DEP, CTAF, CTAF/UNICOM, AWOS and ASOS frequencies only. No description text and no `ourairports.com` URL ships in the app. The airport screen shows the credit and says the list can be wrong.
- **EiBi, Eike Bierwirth** (http://www.eibispace.de/, season file `sked-Xzz.csv` and `README.TXT`). The Companion's Shortwave schedule screen reads a season file the owner imports or downloads; no EiBi record, station or schedule ships in the app, and its unit tests use made-up lines. Conditions of use, quoted from his `README.TXT` section A: "All my frequency lists are free of cost, and any person is absolutely free to download, use, copy, or distribute these files or to use them within third-party software." His contact in the same section is `Eike.Bierwirth (at) yandex.com`. The download falls back to plain HTTP because the site's HTTPS certificate does not match its address; the screen says so.
- **NOAA Space Weather Prediction Center** (https://www.swpc.noaa.gov/). The HF outlook downloads its current observed solar flux, A index and K index from SWPC's public Geophysical Alert message (`wwv.txt`) when you tap Refresh; nothing from SWPC is bundled in the app. The unit tests keep one saved message in `companion/app/src/test/resources/outlook/wwv.txt`.
- **Nearby repeater source.** HearHam Live by Great Maps LLC offers its JSON download free for application use. The published terms do not grant an open-data redistribution license. Companion ships without provider records and keeps owner-imported CSV listings separate. [Publisher listing](https://hearham.com/repeaters) · [Terms](https://hearham.com/terms)
- **Privacy: nearby airports.** The Nearby airports screen asks the phone for one coarse location fix, once, when you tap it. That fix is used to sort the extract by distance; it is not stored on the phone (not written to disk or a log), not uploaded, and not sent to the radio. The permission is `ACCESS_COARSE_LOCATION` only, and nothing on that screen transmits.
- **Lodestone's mark** (the compass on the boot screen and in tools/promo/logo.svg) is original to Lodestone and drawn in code (crates/ferrite-ui/src/bootanim.rs).
- **nicFW950 by Marcus Dudley (nicsure)** is credited for the ideas behind multi-group scan, scan return and tone capture. It is a different project from the public RT-950 Pro Web Flasher (https://github.com/nicsure/RT-950-Pro-Web-Flasher).
- **Hiram** (https://hiramfirmware.org/), an independent, unofficial derivative of Ferrite for the RT-950 Pro under the same PolyForm Noncommercial License 1.0.0. Its source is public at commit `6847fb0d`. Lodestone credits it for the four planned ideas in M15 ([docs/lodestone/PLAN.md](docs/lodestone/PLAN.md)): a whole-flash backup with the factory calibration and SHA-256 checks before flashing, a receive-only startup frequency self-calibration, a Web Serial browser flasher, and receive-only RFI hunter and ionospheric Doppler (SID) monitor tools; and for the HF anti-clip gain controller behind card `lode-hiram-source-1223` item 3 (`crates/ferrite-core/src/rxagc.rs`), whose thresholds and behaviour are an independent idea-level port. No Hiram code, images or text are used; every implementation is written independently.
- **RadMod** is a source of ideas and evidence only (modulation and computer-control plans, the context-aware Modulation menu, bench-testing guidance, the SSB and AM transmit findings in [TODO.md](TODO.md)); no RadMod code, images, text or stock bytes are used. [RadMod project README](https://github.com/punk-kaos/Radmod) (no published licence identifier in the repository).
- **RAD-950** (`urad950`, https://github.com/RAD950-Mode/rad950) publishes a weak-signal digital mode specification and an embedded `no_std` decoder crate under the MIT Licence. The radio's vendored copy (`urad950` v0.1.13 at pinned commit `c010767c935d931556d5c74ce3ebbf06e629faf1`) was removed in size-cut slice 22; the Companion Kotlin port in `companion/app/src/main/java/dev/lodestone/companion/rad950/` still derives from it, so its MIT licence and copyright notice stay in [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md). [RAD-950 project README](https://github.com/RAD950-Mode/rad950), [pinned crate](https://github.com/RAD950-Mode/rad950/tree/c010767c935d931556d5c74ce3ebbf06e629faf1/crates/urad950), [MIT licence](https://github.com/RAD950-Mode/rad950/blob/c010767c935d931556d5c74ce3ebbf06e629faf1/LICENSE).
- **Hamlib** (`rigctl` model `1020`, Yaesu FT-817), https://hamlib.github.io/, https://github.com/Hamlib/Hamlib (GNU LGPL-2.1-or-later library / GNU GPL-2.0-or-later CLI tools; protocol reference commit `49d0aeb3d6c6f2dd78623f973e057869ee8fa374` (`Hamlib 5.0.0~git`, `FT-817 20241117.0`); also tested against packaged Debian/Ubuntu `libhamlib-utils 4.5.5-3.2build2`, `FT-817 20220419.0`). Used as a host/container test tool and protocol behaviour reference only; no Hamlib code is copied or linked into Lodestone.
- **KISS framing** is based on Mike Chepponis and Phil Karn, *The KISS TNC: A Simple Host-to-TNC Communications Protocol* (1987), https://www.ax25.net/kiss.aspx. The Companion uses a stricter escape rule and drops an entire frame containing an invalid escape.
- **Channel packs frequency sources** ([tools/lodestone/checks/credits.toml](tools/lodestone/checks/credits.toml); accessed 2026-12-03, frequency data only, no text copied):
  - **ARRL band plan** (https://www.arrl.org/band-plan, accessed 2026-12-03, rows: 10 Meters, 6 Meters, 2 Meters 146.52, 70 Centimeters 446.00; frequency data only, no text copied).
  - **ICAO Doc 9718 Vol II** (https://www.icao.int/safety/FSMP/Documents/Doc9718/Doc.9718%20Vol.%20II%202nd%20Edition%202022_corr000.pdf, 2nd ed. 2022, accessed 2026-12-03, row: Table 2-3; frequency data only, no text copied).
  - **FAA AIM Basic with Changes 1, 2, and 3** (https://www.faa.gov/air_traffic/publications/media/AIM_Basic_w_Chg_1_and_2_and_3_dtd_7-9-26_FINAL.pdf, dated 7-9-26 (effective 7/9/2026), accessed 2026-12-03, row: paragraph 4-1-11, TBL 4-1-2; frequency data only, no text copied).
  - **47 CFR 87.217** (https://www.ecfr.gov/on/2026-12-01/title-47/part-87/section-87.217, eCFR title 47 as of 12/01/2026, accessed 2026-12-03, row: 87.217(a)(2); frequency data only, no text copied).
  - **47 CFR 87.241** (https://www.ecfr.gov/on/2026-12-01/title-47/part-87/section-87.241, eCFR title 47 as of 12/01/2026, accessed 2026-12-03, row: 87.241(b); frequency data only, no text copied).
  - **47 CFR 80.313** (https://www.ecfr.gov/on/2026-12-01/title-47/part-80/section-80.313, eCFR title 47 as of 12/01/2026, accessed 2026-12-03, row: table row 243 MHz; frequency data only, no text copied).
  - **U.S. Coast Guard VHF channel page** (https://navcen.uscg.gov/us-vhf-channel-information, accessed 2026-12-03, row: U.S. VHF Channel Information, ship receive; frequency data only, no text copied).
  - **47 CFR 95.963** (https://www.ecfr.gov/on/2026-12-01/title-47/part-95/section-95.963, eCFR title 47 as of 12/01/2026, accessed 2026-12-03, row: 95.963 table, section order; frequency data only, no text copied).
  - **47 CFR 95.971** (https://www.ecfr.gov/on/2026-12-01/title-47/part-95/section-95.971, eCFR title 47 as of 12/01/2026, accessed 2026-12-03, row: 95.971(a); frequency data only, no text copied).
- **Radiosonde protocol facts** (receive-only). The radio's decoder and its tables were removed in size-cut slice 26; the companion app's M10 decoder uses the same facts. They come from [rs1729/RS](https://github.com/rs1729/RS) (GPL-3.0), the de-facto open reference for these sondes, used as facts only: the RS41 whitening mask and its phase, GF(2^8) `0x11D` with alpha 2, the interleaved RS(255,231) layout and its 24 roots from alpha^0, the CRC-16/CCITT-FALSE sub-block framing with its packet IDs and offsets, the DFM Manchester/header and [8,4] Hamming framing with its block sizes, and the M10 length/type bytes, 16-bit checksum and Trimble-style position offsets (`rs41/rs41.txt`, `dfm/dfm06.txt`, `m10/m10.c`). No rs1729 code or recording is copied and the algorithms are written
independently; the one published RS41 worked-example frame from `rs41.txt` (frame K1930293 no. 5910) is
reproduced as a factual test vector only, with credit to rs1729/RS, as decided on 2026-12-07. Each family is anchored on a published vector rather than on its own encoder: the RS41
worked frame in `rs41.txt` (serial, frame number, ECEF position and every sub-block CRC), the DFM [8,4]
generator matrix `G[8][4]` and the field offsets `bits2val(dat_bits, 32)` from `dfm06ptu.c`, and the M10
checksum's linear map from `m10ptu.c` (cross-checked against the implementation on every fixture). Other
fixtures are synthetic and each family has negative fixtures. The ECEF-to-geodetic step uses `libm`
(MIT/Apache-2.0, credited in THIRD-PARTY-LICENSES.md) for `sqrt`/`atan2` on a `no_std` target. Accessed 2026-12-06.
- **Ferrite SSB DSP.** The SSB transmit DSP in `digimodes/ussb` is ported from Ferrite's `js8_psk.rs` (commit `6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`), by Alex Harvey, under the PolyForm Noncommercial License 1.0.0. See [digimodes/ussb/README.md](digimodes/ussb/README.md) and [UPSTREAM.md](UPSTREAM.md).
- **Third-party crates and fonts** keep their own licences: see [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md), and the dependency inventory in [docs/lodestone/m0/REFERENCES.md](docs/lodestone/m0/REFERENCES.md).
