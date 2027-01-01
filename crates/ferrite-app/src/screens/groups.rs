//! A settings group (MENU 0 n) and a third-level list (MENU 0 n m): one list widget for both (manual chapter
//! 11, MENU-3 to MENU-24; MenuGroup mock-up). The lists are data: [`GROUP_ITEMS`] and [`SUBS`] hold every item
//! of the manual's Appendix A with its value and help line. [`SETTINGS`] has each wired setting once: its path,
//! its field, how it shows and steps, and what the Radio task is told; [`wired`] (the live value), [`change`] (the
//! knob) and [`reset`] (#) work from it, with a short match for the settings that need more. The rest show their
//! default, read only, until their feature lands.
//!
//! Keys: ▲▼ move, the knob or ◀▶ change the highlighted value (MENU-16), OK opens a screen or list, a digit
//! picks its row and opens it (MENU-5: a path typed straight through lands where it would typed slowly), #
//! resets (MENU-18), BACK goes up keeping the place (MENU-24).

use super::nav::{self, Dest};
use super::setup::ExtendTx;
use super::shared::*;
use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::settings::*;
use crate::slot::Item;
use crate::{App, Screen, MENU_TIMEOUT_MS};
use ferrite_core::keys::Key;
use ferrite_core::msg::{CalState, Device, RadioCmd};
use ferrite_core::VERSION;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets::Row;
use ufmt::uwrite;

/// One item: name, value shown until it is wired (a list shows a summary) and help line, in one string as
/// "name|value|help". One string per item, not three: 8 bytes of table per item instead of 24 (about 3 KB). The
/// help line is in the text pack (UPD-22): the string holds its number (`txtc!`, two characters).
#[derive(Clone, Copy)]
pub struct Entry(&'static str);

impl Entry {
    fn parts(self) -> (&'static str, &'static str, &'static str) {
        let (name, rest) = self.0.split_once('|').unwrap_or((self.0, ""));
        let (value, help) = rest.split_once('|').unwrap_or((rest, ""));
        (name, value, help)
    }

    pub fn name(self) -> &'static str {
        self.parts().0
    }

    /// The value shown until the setting is wired (a list shows a summary).
    pub fn value(self) -> &'static str {
        // Repeated defaults use one byte. The label and value remain available without SPI.
        let value = self.parts().1;
        match value.as_bytes() {
            [n @ 1..=10] => crate::COMMON_DEFAULTS[*n as usize - 1],
            _ => value,
        }
    }

    /// The help line's text in the pack (MENU-15; UPD-22).
    pub fn help(self) -> Option<crate::text::Txt> {
        crate::text::code(self.parts().2)
    }
}

/// What a menu's help box says: the item's note, from the text pack (MENU-15, UPD-22: none without the pack), or
/// why the item is greyed (MENU-14).
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum Help {
    Note(Option<crate::text::Txt>),
    Why(&'static str),
}

impl Help {
    /// Its words (a note read from the pack: when drawn or sent, never per frame).
    pub(crate) fn load(self) -> crate::text::Text {
        match self {
            Help::Note(t) => t.map_or(crate::text::Text::EMPTY, crate::text::load),
            Help::Why(w) => crate::text::Text::from_bytes(w.as_bytes()),
        }
    }
}

/// SND-3: the beep volume (0 7 5 2), three DAC levels (decision 100).
const BEEP_VOLS: [&str; 3] = ["Low", "Mid", "High"];
/// A list's items as one string, each item ended by a NUL: one 8-byte slice per list instead of one per item
/// (about 1 KB). Each row stores the name, value and help reference.
#[derive(Clone, Copy)]
pub struct Items(&'static str);

impl Items {
    pub fn iter(self) -> ItemIter {
        ferrite_core::strtab::items(self.0).map(Entry)
    }

    pub fn len(self) -> usize {
        self.0.bytes().filter(|&b| b == 0).count()
    }

    pub fn is_empty(self) -> bool {
        self.0.is_empty()
    }

    pub fn get(self, i: usize) -> Option<Entry> {
        self.iter().nth(i)
    }

    /// Item `i` (an empty one past the end).
    pub fn at(self, i: usize) -> Entry {
        self.get(i).unwrap_or(Entry(""))
    }
}

pub type ItemIter = core::iter::Map<ferrite_core::strtab::Iter, fn(&'static str) -> Entry>;

impl IntoIterator for Items {
    type Item = Entry;
    type IntoIter = ItemIter;
    fn into_iter(self) -> ItemIter {
        self.iter()
    }
}

#[cfg(not(all(feature = "bringup", target_os = "none")))]
macro_rules! capture_row {
    () => { concat!("SSTV capture|", common!("Auto"), "|", txtc!("Capture only this mode. Auto follows each picture."), "\0") };
}
#[cfg(all(feature = "bringup", target_os = "none"))]
macro_rules! capture_row {
    () => { "" };
}

#[cfg(feature = "bench")]
macro_rules! log_row {
    () => { concat!("Cable log|", common!("Off"), "|", txtc!("Plain log on the cable at power on."), "\0") };
}
#[cfg(not(feature = "bench"))]
macro_rules! log_row {
    () => { "" };
}

const G1: Items = Items(concat!(
    "Watch|A+B|", txtc!("Which slots are heard besides the active one."), "\0",
    "Resume|5 s|", txtc!("When a stopped scan moves on."), "\0",
    "Priority check|Every 2 s|", txtc!("Look at the priority channels."), "\0",
    "Range presets|4 presets|", txtc!("Named ranges to scan."), "\0",
    "Skip list|", common!("Empty"), "|", txtc!("Frequencies * skipped in this scan."), "\0",
    "Dual scan|Off|", txtc!("VHF and UHF at once. Pauses Watch; more battery."), "\0",
    "Advanced||", txtc!("Pause time, direction, scan inputs, return to."), "\0",
));
const G2: Items = Items(concat!(
    "Browse||", txtc!("Zones, all channels, nearby, recent."), "\0",
    "Add repeater||", txtc!("Frequency, shift, tone, name."), "\0",
    "Zones||", txtc!("Name, scan options, priority channels."), "\0",
    "Channel shows|Name|", txtc!("Name, number or frequency on home."), "\0",
    "FM broadcast||", txtc!("Step, AGC, radio monitor, sleep timer."), "\0",
));
const G3: Items = Items(concat!(
    "Band scope|60 bars|", txtc!("Bars, step, speed, trigger, waterfall."), "\0",
    "Frequency counter||", txtc!("Find a nearby transmitter's frequency."), "\0",
    "HF mode||", txtc!("Below 64 MHz. Everything else pauses."), "\0",
    "Crossband repeater||", txtc!("Repeat one slot's band on another's."), "\0",
    "Tone search||", txtc!("Find the CTCSS or DCS in use."), "\0",
    "Satellites||", txtc!("Doppler and auto-track for FM satellites."), "\0",
    "SSTV||", txtc!("Receive and send pictures."), "\0",
));
const BRINGUP: bool = cfg!(all(feature = "bringup", target_os = "none"));

const G4: Items = Items(concat!(
    capture_row!(),
    "DTMF decode|", common!("On"), "|", txtc!("DTMF digits heard, on the slot's card."), "\0",
    "Popups|", common!("On"), "|", txtc!("A 3 s toast for each decode."), "\0",
    "Weather alerts|", common!("On"), "|", txtc!("SAME and your location codes."), "\0",
    "CW practice||", txtc!("Key Morse and read the decoded text."), "\0",
    "SSTV watch|", common!("Off"), "|", txtc!("Capture pictures with the screen closed."), "\0",
));
const G5: Items = Items(concat!(
    "Heard||", txtc!("Stations heard, newest first."), "\0",
    "Messages||", txtc!("Messages sent to you and by you."), "\0",
    "APRS mode|", common!("Off"), "|", txtc!("Off, Tracker (beacons only), On or KISS."), "\0",
    "Frequency|144.390|", txtc!("OK types it; # the region's."), "\0",
    "My station|SSID 9|", txtc!("SSID, symbol, comment, position."), "\0",
    "Beacon|", common!("Off"), "|", txtc!("When to beacon: manual, timed, smart."), "\0",
    "Digipeat|", common!("Off"), "|", txtc!("Relay others' packets."), "\0",
    // The KISS TNC (the mailbox beside it waits until it is built, decision 245).
    "KISS port|Bluetooth|", txtc!("Where 0 5 3's KISS goes: cable or Bluetooth."), "\0",
    "Advanced||", txtc!("Path, TX delay and level, FX.25."), "\0",
));
const G6: Items = Items(concat!(
    "GPS|", common!("Auto"), "|", txtc!("Off, Auto (when needed) or On."), "\0",
    "Position||", txtc!("Fix, satellites, position, grid."), "\0",
    "Coordinates|DDM|", txtc!("Decimal, DDM, DMS or grid square."), "\0",
    "Units|Metric|", txtc!("Distance, altitude and speed units."), "\0",
    "Time zone|UTC|", txtc!("The clock's offset from UTC."), "\0",
    "Clock|24 h|", txtc!("Clock, date, or set by hand."), "\0",
    "Waypoints||", txtc!("Marked places; go to one."), "\0",
    "GPS off during|Never|", txtc!("Turn the GPS off while receiving, transmitting or both."), "\0",
    "Fixed position|", common!("None"), "|", txtc!("Used when there is no fix."), "\0",
));
const G7: Items = Items(concat!(
    "Theme|Dark|", txtc!("Dark, daylight, night red, cyberpunk, LCD or custom."), "\0",
    "Layout|Watch|", txtc!("What home shows."), "\0",
    "Display|", common!("Bars"), "|", txtc!("S-meter, power-on message, boot screen, theme colour."), "\0",
    "Backlight|15 s|", txtc!("Timeout, brightness, wake."), "\0",
    "Sounds|Beep on|", txtc!("Key beep, volume, alert tones."), "\0",
    "LEDs|RX, TX, heartbeat|", txtc!("And a flash while the screen is dark."), "\0",
    "Power saving|", common!("Level 1"), "|", txtc!("Battery Save, Low Power Mode."), "\0",
    "Auto power off|", common!("Off"), "|", txtc!("Off after a time without key or signal."), "\0",
    "Menu timeout|30 s|", txtc!("An idle menu returns home."), "\0",
));
const G8: Items = Items(concat!(
    "Timeout|120 s|", txtc!("Transmit stops after this; a beep says so."), "\0",
    "VOX|", common!("Off"), "|", txtc!("Voice-operated transmit."), "\0",
    "Mic gain|8|", txtc!("The radio's mic and a speaker mic, each its own."), "\0",
    "End tone|", common!("Off"), "|", txtc!("A short tone as you let go of PTT."), "\0",
    "DTMF|", common!("100 ms"), "|", txtc!("Dialer, memories, timing."), "\0",
    "Callsign and ID|", common!("Empty"), "|", txtc!("Your callsign, and CW ID."), "\0",
    "Busy lockout default|", common!("Off"), "|", txtc!("For new channels and the VFO."), "\0",
    "Advanced||", txtc!("Subtone level, tail, Extend TX, Dry TX."), "\0",
));
const G9: Items = Items(concat!(
    "Keys and lock|Manual lock|", txtc!("Auto lock, shortcuts."), "\0",
    "Connections|BT off|", txtc!("Bluetooth, link status, cable port, CAT, remote keys."), "\0",
    "PIN and lock|", common!("Off"), "|", txtc!("PIN lock, channel-only mode, PIN."), "\0",
    "Region|Not set|", txtc!("Your amateur bands and defaults."), "\0",
    "Squelch|Chip|", txtc!("Decided by the chip as stock, or in software."), "\0",
    "SSB patch||", txtc!("USB, LSB and CW in HF mode."), "\0",
    "Setup and reset||", txtc!("Run setup again, reset settings."), "\0",
    "Advanced||", txtc!("Squelch, calibration, MCU clock."), "\0",
));
/// The nine groups' items (MENU 0 1 to MENU 0 9).
pub(crate) const GROUP_ITEMS: [Items; 9] = [G1, G2, G3, G4, G5, G6, G7, G8, G9];
/// Short names for the status bar (up to 10 characters).
const SHORT: [&str; 9] = ["Scan", "Channels", "Tools", "Decoders", "APRS", "GPS", "Display", "Transmit", "System"];

/// The third-level lists, by group and item.
pub(crate) const SUBS: [((u8, u8), Items); 23] = [
    ((1, 7), Items(concat!(
        "Pause time|", common!("1 min"), "|", txtc!("# on home pauses watch this long."), "\0",
        "Direction|Up|", txtc!("Scan up or down."), "\0",
        "Scan inputs|", common!("Off"), "|", txtc!("Also a channel's TX frequency."), "\0",
        "Return to|Last hit|", txtc!("Where a stopped scan returns."), "\0",
        "Slot roles|", common!("Off"), "|", txtc!("A voice and PTT, B tracked (SIDE1), C APRS."), "\0",
        "B Tracking||", txtc!("Slot B scope, scan hits and scratch memories."), "\0",
    ))),
    ((2, 5), Items(concat!(
        "Step|100 kHz|", txtc!("Tuning step."), "\0",
        "AGC|", common!("Auto"), "|", txtc!("Auto, or a fixed gain: 1 the most, 10 the least."), "\0",
        "Radio monitor|", common!("On"), "|", txtc!("A slot opening interrupts the broadcast."), "\0",
        "Sleep timer|", common!("Off"), "|", txtc!("End the broadcast after a time."), "\0",
    ))),
    ((3, 1), Items(concat!(
        "Bars|60|", txtc!("Bars across; span is bars x step."), "\0",
        "Step|25 kHz|", txtc!("Distance between bars."), "\0",
        "Sweep speed|10 ms|", txtc!("Time on each point."), "\0",
        "Trigger|", common!("Off"), "|", txtc!("Over the line: monitor or log."), "\0",
        "Waterfall row|", common!("Off"), "|", txtc!("History under the scope."), "\0",
        "Open band scope||", txtc!("Sweep around the active slot. Home: hold 1."), "\0",
    ))),
    ((4, 4), Items(concat!(
        "SAME|", common!("On"), "|", txtc!("Decode weather alerts."), "\0",
        "Location codes|", common!("None"), "|", txtc!("Up to 8 FIPS or CLC codes."), "\0",
    ))),
    ((5, 5), Items(concat!(
        "SSID|7 Handheld|", txtc!("0-15 after your callsign."), "\0",
        "Symbol|Person|", txtc!("Your map symbol."), "\0",
        "Comment|", common!("Empty"), "|", txtc!("Up to 40 characters."), "\0",
        "Position source|GPS|", txtc!("GPS, or always the fixed position."), "\0",
        "Fixed position|", common!("None"), "|", txtc!("Used without GPS."), "\0",
        "Ambiguity|Exact|", txtc!("Digits dropped from your position."), "\0",
        "Format|Uncompressed|", txtc!("Uncompressed, compressed (exact only), or Mic-E."), "\0",
        "Mic-E status|", common!("Off"), "|", txtc!("Status used when format is Mic-E."), "\0",
    ))),
    ((5, 6), Items(concat!(
        "Mode|", common!("Off"), "|", txtc!("Manual, timed or smart."), "\0",
        "After voice TX|", common!("Off"), "|", txtc!("Beacon after you talk."), "\0",
        "Power|Low|", txtc!("Beacon and message power."), "\0",
        "Telemetry|", common!("Off"), "|", txtc!("Battery, temperature, power in the comment."), "\0",
        "Text rate|All|", txtc!("How often timed beacons carry your beacon text."), "\0",
    ))),
    ((5, 7), Items(concat!(
        "Digipeat|", common!("Off"), "|", txtc!("Relay others' packets."), "\0",
        "Aliases|WIDE1-1|", txtc!("WIDE1-1, and your call if chosen."), "\0",
        "Wait|0 s|", txtc!("Delay before relaying, 0-5 s."), "\0",
        "Max path hops|2|", txtc!("Total used and remaining path hops in Full."), "\0",
        "Viscous|", common!("Off"), "|", txtc!("Cancel if another station relays during the wait."), "\0",
    ))),
    ((5, 9), Items(concat!(
        "Path|WIDE1-1,WIDE2-1|", txtc!("The digipeater path; most use WIDE1-1,WIDE2-1."), "\0",
        "Custom path|", common!("None"), "|", txtc!("Your own path, like WIDE2-2: OK types it."), "\0",
        "TX delay|", common!("300 ms"), "|", txtc!("Carrier before data."), "\0",
        "Deviation|Mid|", txtc!("How wide your packets swing; power is 0 5 6 3."), "\0",
        "FX.25 on TX|16 bytes|", txtc!("Error correction on what you send."), "\0",
        "Mute speaker|", common!("On"), "|", txtc!("Mute packets on the speaker."), "\0",
        "Shared VHF|APRS first|", txtc!("APRS first favours C; A·B first favours A and B."), "\0",
        "Decode log|", common!("Off"), "|", txtc!("Log packets heard with a bad checksum, to find misses."), "\0",
        "Auto reply|", common!("Off"), "|", txtc!("Reply while you're away: who, when and what. OK opens."), "\0",
    ))),
    ((6, 6), Items(concat!(
        "Clock|24 h, GPS|", txtc!("12 or 24 h, and GPS time."), "\0",
        "Date|--|", txtc!("Civil date from the selected clock (read-only)."), "\0",
        "Set by hand||", txtc!("OK types the date and time by hand."), "\0",
    ))),
    ((7, 3), Items(concat!(
        "S-meter|", common!("Bars"), "|", txtc!("Bars or dBm."), "\0",
        "Power-on text|Callsign|", txtc!("Off, callsign or text."), "\0",
        "Boot screen|Logo|", txtc!("Logo, or the owner card."), "\0",
        "Theme colour|Cyan|", txtc!("The Custom theme's hue: Cyan, Aqua, Jade, Mint and eight more."), "\0",
        "Peak hold|", common!("On"), "|", txtc!("The receive meter keeps a peak marker, 3 s, then decay."), "\0",
    ))),
    ((7, 4), Items(concat!(
        "Timeout|", common!("1 min"), "|", txtc!("Backlight off after this."), "\0",
        "Brightness|7|", txtc!("1-10; night red keeps its own."), "\0",
        "On transmit|", common!("On"), "|", txtc!("Light up while transmitting."), "\0",
        "Wake on|Keys and RX|", txtc!("What wakes the screen."), "\0",
        "Key light|With screen|", txtc!("Off, with the screen, on key press, always."), "\0",
    ))),
    ((7, 5), Items(concat!(
        "Key beep|", common!("On"), "|", txtc!("Beep on key presses."), "\0",
        "Beep volume|3|", txtc!("Low, mid or high."), "\0",
        "Alert tones|", common!("On"), "|", txtc!("Tones for alerts."), "\0",
        "Arrival tone|", common!("On"), "|", txtc!("A tone on reaching a waypoint."), "\0",
        "Message sound|Packet|", txtc!("Sound for a message to you."), "\0",
        "Message volume|Max|", txtc!("How loud the message sound is."), "\0",
        // SND-16: Lodestone's menu code is 0 7 5 7 (this list has no Talk permit or Permit volume rows, so the
        // item takes position 7); the path's last digit is the item's place.
        "RX noise gate|", common!("Off"), "|", txtc!("Off: no gate on received FM voice; less pumping, a little more hiss."), "\0",
    ))),
    ((7, 7), Items(concat!(
        "Battery Save|", common!("Level 1"), "|", txtc!("Receiver sleep: longer life, slower."), "\0",
        "Low Power Mode|", common!("Off"), "|", txtc!("One VFO, everything else off. SIDE1+SIDE2 hold: leave."), "\0",
        "Auto below|20 %|", txtc!("Auto turns it on below this battery."), "\0",
    ))),
    ((8, 2), Items(concat!(
        "VOX|", common!("Off"), "|", txtc!("Transmit when you talk."), "\0",
        "Level|5|", txtc!("Higher needs a louder voice: 1 keys easiest."), "\0",
        "Tail|2 s|", txtc!("Hang time after speech."), "\0",
    ))),
    // VOX-15, VOX-15.4: each mic's gain
    ((8, 3), Items(concat!(
        "Radio mic|8|", txtc!("Higher is louder on air: 1-12. 10-12 are for quiet mics."), "\0",
        "Speaker mic|9|", txtc!("A speaker mic's own gain: 1-12, higher is louder."), "\0",
    ))),
    ((8, 5), Items(concat!(
        "Dialer||", txtc!("Type and send DTMF."), "\0",
        "Memories||", txtc!("16 stored sequences."), "\0",
        "Speed|", common!("100 ms"), "|", txtc!("Each tone and each gap."), "\0",
        "Sidetone|", common!("On"), "|", txtc!("Hear the digits you send."), "\0",
        "Start delay|", common!("300 ms"), "|", txtc!("Wait after key-up so a repeater opens."), "\0",
    ))),
    ((8, 6), Items(concat!(
        "Callsign|", common!("Empty"), "|", txtc!("For APRS, CW ID, power-on message."), "\0",
        "CW ID|", common!("Off"), "|", txtc!("Send your callsign in CW."), "\0",
    ))),
    ((8, 8), Items(concat!(
        "Subtone level|Normal|", txtc!("CTCSS/DCS strength: raise for a deaf repeater."), "\0",
        "Tail removal|", common!("Off"), "|", txtc!("Receive, transmit or both."), "\0",
        "Phase|55 Hz|", txtc!("55 Hz or a phase shift."), "\0",
        "Extend TX|", common!("Off"), "|", txtc!("Transmit beyond the amateur bands."), "\0",
        "Dry TX|", common!("Off"), "|", txtc!("Key with no RF out: bench tests."), "\0",
        "TX high-pass|", common!("On"), "|", txtc!("The transmit 300 Hz high-pass."), "\0",
        "TX pre-emphasis|", common!("On"), "|", txtc!("The transmit pre-emphasis."), "\0",
        "RX high-pass|", common!("On"), "|", txtc!("The receive 300 Hz high-pass."), "\0",
        "RX de-emphasis|", common!("On"), "|", txtc!("The receive de-emphasis."), "\0",
    ))),
    ((9, 1), Items(concat!(
        "Auto lock|", common!("Off"), "|", txtc!("Lock the keys after a time."), "\0",
        "Shortcuts||", txtc!("What holding each digit on home does."), "\0",
    ))),
    ((9, 2), Items(concat!(
        "Bluetooth|", common!("Off"), "|", txtc!("The Bluetooth link to the web app."), "\0",
        "Link status||", txtc!("Cable and Bluetooth now."), "\0",
        "Cable port|", common!("Auto"), "|", txtc!("Auto, link or terminal; KISS is 0 5 8."), "\0",
        "CAT control|", common!("Off"), "|", txtc!("FT-817 CAT on cable or Bluetooth; off at boot."), "\0",
        "Remote keys|", common!("Off"), "|", txtc!("Let a cable or Bluetooth client press keys. Never transmits."), "\0",
        "Phone PTT|", common!("Off"), "|", txtc!("Hold to talk. Over Bluetooth only with the PIN lock on."), "\0",
    ))),
    ((9, 3), Items(concat!(
        "PIN lock|", common!("Off"), "|", txtc!("Ask for the PIN at power on, or unlock too."), "\0",
        "Channel-only mode|", common!("Off"), "|", txtc!("Hide VFO and editing."), "\0",
        "Change PIN|", common!("None"), "|", txtc!("Type a new PIN; the old one first."), "\0",
    ))),
    ((9, 7), Items(concat!(
        "Run setup again||", txtc!("The first-boot questions."), "\0",
        "Reset||", txtc!("Everything but calibration."), "\0",
    ))),
    ((9, 8), Items(concat!(
        "Advanced squelch||", txtc!("Thresholds per band."), "\0",
        "Calibration||", txtc!("The factory calibration, read only."), "\0",
        "MCU clock|Dynamic|", txtc!("Fast only while needed, or always."), "\0",
        // TERM-28: the cable log is in bench builds only; last, so the items above keep their numbers.
        log_row!(),
    ))),
];

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Group {
    /// MENU 0 g, and m for a third-level list (0: the group itself).
    pub g: u8,
    pub sub: u8,
    pub row: u8,
}

impl Group {
    pub fn items(self) -> Items {
        items(self.g, self.sub)
    }

    /// The highlighted item's path after MENU 0: g, m and (in a list) the item.
    fn path(self, row: u8) -> ([u8; 3], usize) {
        if self.sub == 0 { ([self.g, row + 1, 0], 2) } else { ([self.g, self.sub, row + 1], 3) }
    }

    fn set_row(self, app: &mut App, row: u8) {
        app.screen = Screen::Group(Group { row, ..self });
        if let Some(i) = memo(self.g, self.sub) {
            let b = &mut app.group_rows[i / 2];
            *b = if i % 2 == 0 { *b & 0xF0 | row & 0x0F } else { *b & 0x0F | row << 4 }; // MENU-24
        }
    }

    /// MENU-24: a group (or third-level list) opens on its last item.
    pub(crate) fn reopen(app: &App, g: u8, sub: u8) -> Self {
        let row = memo(g, sub).map_or(0, |i| app.group_rows[i / 2] >> (i % 2 * 4) & 0x0F);
        let n = items(g, sub).len() as u8;
        Group { g, sub, row: if row < n { row } else { 0 } }
    }
}

/// MENU-24: a group (or third-level list) just opened by plain menu navigation (MENU 0's digit or OK, a group's
/// row) goes to its remembered row; one opened to a setting (a shortcut) keeps that setting.
pub(crate) fn restore_row(app: &mut App) {
    if let Screen::Group(g) = app.screen {
        app.screen = Screen::Group(Group::reopen(app, g.g, g.sub));
    }
}

/// The nine groups and the third-level lists: where each keeps its last item (MENU-24).
pub(crate) const MEMO_BYTES: usize = (9 + SUBS.len()).div_ceil(2);

/// A group's (g 1-9, sub 0) or third-level list's place in [`App`]'s `group_rows`, in nibbles.
pub(crate) fn memo(g: u8, sub: u8) -> Option<usize> {
    match sub {
        0 => (1..=9).contains(&g).then(|| g as usize - 1),
        _ => SUBS.iter().position(|(p, _)| *p == (g, sub)).map(|i| 9 + i),
    }
}

/// The menu item at path `p` (MENU 0 g i, or MENU 0 g s i): its name, its shown value and its help line.
pub(crate) fn entry_of(p: &[u8]) -> Option<Entry> {
    match *p {
        [g, i] => items(g, 0).get((i as usize).checked_sub(1)?),
        [g, s, i] => items(g, s).get((i as usize).checked_sub(1)?),
        _ => None,
    }
}

pub(crate) fn items(g: u8, sub: u8) -> Items {
    if sub == 0 {
        return GROUP_ITEMS[(g as usize).clamp(1, 9) - 1];
    }
    SUBS.iter().find(|(p, _)| *p == (g, sub)).map_or(Items(""), |(_, l)| *l)
}

/// Why an item can't be used here, if it can't (MENU-14).
pub(crate) fn greyed(app: &App, p: &[u8]) -> Option<&'static str> {
    match p {
        [4, 4, ..] if !app.set.wx_region() => Some("US/CA only"), // WX-3
        [5, 5, 8] if app.aprs_cfg().position_format() == 1 => Some("Compressed reports carry no status"), // 0 5 5 8
        [5, 6, 1] if app.set.kiss_on() => app.kiss_holds_aprs(), // KISS-10 (0 5 3 stays open: it turns KISS off)
        [8, 8, 5] if !app.radio.tx_built => Some("not in this build"), // TX-48
        [8, 8, 5] if app.remote_in => Some("on the radio only"), // TX-48: never the link's (LINK-19)
        [9, 2, 4] | [9, 2, 5] | [9, 2, 6] if app.remote_in => Some("on the radio only"),
        _ => None,
    }
}

/// KISS-6.3 (ferrite#885): 0 5 3's and 0 5 8's help line while KISS waits for Bluetooth (on Bluetooth, Bluetooth
/// off), in place of the usual one: what to do. The menu and the quick page (MENU-34) both show it.
pub(crate) fn kiss_note(app: &App, p: &[u8]) -> Option<crate::text::Txt> {
    (matches!(p, [5, 3] | [5, 8]) && app.set.kiss_waits_bt()).then_some(txt!("KISS waits. Bluetooth is off: 0 9 2 1."))
}

/// What the Radio task is told after a setting changes (the knob, #, the terminal).
#[derive(Clone, Copy)]
enum Tell {
    Nothing,
    ScanTx,
    DualScan,
    BeepVol,
    Vox,
    MicGain,
    /// SND-15: the BK4829's voice filters (0 8 8 6 to 0 8 8 9), sent at start-up and when one changes.
    AudioFilters,
    TxTimeout,
    TxTones,
    SlotTones,
    BusyDefault,
    MsgVol,
    AprsMute,
    /// BCR-32, HF-35: the SI4732's receive settings.
    SiOpts,
}

/// How a setting in [`SETTINGS`] shows, steps and resets.
#[derive(Clone, Copy)]
enum Kind {
    /// Two values (Off/On, or the two names given): any knob step flips it.
    Flip(&'static [&'static str; 2]),
    /// One of a list's values, round and round.
    Pick(&'static ferrite_core::strtab::List),
    /// 0 to n - 1, round and round, shown by the function.
    Round(u8, fn(u8, &mut Buf<24>)),
    /// lo to hi in steps, stopping at the ends, shown by the function.
    Level(u8, u8, u8, fn(u8, &mut Buf<24>)),
    /// Shown, stepped and reset by name in [`wired`], [`change`] and [`reset`] (more than one field, a typed
    /// value, a store of its own, or a step of its own).
    Special,
}

/// One setting: its menu path (a 0 ends a two-number path; the terminal's `set` and `dump` take every one,
/// TERM-12, TERM-13), how it behaves, the `Settings` field it reads and writes as a number (a bool is 0 or 1),
/// and what the Radio task is told after a change. Its default is the field's value in `Settings::DEFAULT`.
#[derive(Clone, Copy)]
pub(crate) struct Setting {
    path: [u8; 3],
    kind: Kind,
    at: At,
    tell: Tell,
}

/// Where a [`Setting`]'s number lives in `Settings` (ferrite#470: an offset, not two closures a row).
#[derive(Clone, Copy)]
enum At {
    /// A `u8` field, at this offset ([`core::mem::offset_of!`]; `field!` checks its type).
    Byte(u16),
    /// A `bool` field, at this offset: read as 0 or 1, written as `v != 0`.
    Bool(u16),
    /// GPS-1: Off, Auto, On in menu order (stored 0, 2, 1: the old on/off byte reads as it was, GPS-1.4).
    Gps,
    /// A `Kind::Special` row: nothing here.
    None,
}

impl Setting {
    fn path(&self) -> &[u8] {
        &self.path[..if self.path[2] == 0 { 2 } else { 3 }]
    }

    /// The setting's number in `s` (a bool is 0 or 1).
    #[inline(never)]
    fn get(&self, s: &Settings) -> u8 {
        match self.at {
            // SAFETY: `field!` made the offset with `offset_of!` from a `u8` or `bool` field of `Settings`, so it
            // is in bounds and the byte there is initialized; a bool's byte is 0 or 1.
            At::Byte(o) | At::Bool(o) => unsafe { *(s as *const Settings as *const u8).add(o as usize) },
            At::Gps => crate::settings::GPS_ORDER.iter().position(|&m| m == s.gps).unwrap_or(1) as u8,
            At::None => 0,
        }
    }

    /// Sets the number (a bool: `v != 0`).
    #[inline(never)]
    fn set(&self, s: &mut Settings, v: u8) {
        let p = s as *mut Settings as *mut u8;
        match self.at {
            // SAFETY: as in `get`; a `u8` field takes any byte, a `bool` field only 0 or 1, as written here.
            At::Byte(o) => unsafe { *p.add(o as usize) = v },
            At::Bool(o) => unsafe { *p.add(o as usize) = (v != 0) as u8 },
            At::Gps => s.gps = crate::settings::GPS_ORDER[v as usize % 3],
            At::None => {}
        }
    }
}

/// A `Kind::Pick` of a list.
macro_rules! pick {
    ($l:expr) => {
        Kind::Pick(&$l)
    };
}

/// A `Setting` for a field: `field!(scan_tx: bool, ...)` or `field!(theme: u8, ...)`.
/// The field's type is checked (a `bool` or a `u8`, as written), so the offset is one byte of that type.
macro_rules! field {
    ($path:expr, $f:ident: bool, $kind:expr, $tell:ident) => {
        Setting { path: $path, kind: $kind, at: At::Bool(offset!($f: bool)), tell: Tell::$tell }
    };
    ($path:expr, $f:ident: u8, $kind:expr, $tell:ident) => {
        Setting { path: $path, kind: $kind, at: At::Byte(offset!($f: u8)), tell: Tell::$tell }
    };
    ($path:expr, special) => {
        Setting { path: $path, kind: Kind::Special, at: At::None, tell: Tell::Nothing }
    };
}

/// A `Settings` field's offset, once its type is checked as `$t`.
macro_rules! offset {
    ($f:ident: $t:ty) => {{
        const fn _is(s: &Settings) -> &$t {
            &s.$f
        }
        const _: () = assert!(core::mem::offset_of!(Settings, $f) <= u16::MAX as usize);
        core::mem::offset_of!(Settings, $f) as u16
    }};
}

/// Every value each setting can show, with its menu path (tests: the menus' widths).
#[cfg(test)]
pub(crate) fn all_values() -> std::vec::Vec<([u8; 3], std::vec::Vec<std::string::String>)> {
    let text = |b: &Buf<24>| std::string::String::from_utf8_lossy(b.as_bytes()).into_owned();
    SETTINGS
        .iter()
        .map(|st| {
            let v: std::vec::Vec<std::string::String> = match st.kind {
                Kind::Flip(l) => l.iter().map(|x| std::string::String::from(*x)).collect(),
                Kind::Pick(l) => l.iter().map(std::string::String::from).collect(),
                Kind::Round(n, f) => (0..n).map(|i| { let mut b = Buf::new(); f(i, &mut b); text(&b) }).collect(),
                Kind::Level(lo, hi, step, f) => (lo..=hi).step_by(step.max(1) as usize).map(|i| { let mut b = Buf::new(); f(i, &mut b); text(&b) }).collect(),
                _ => std::vec::Vec::new(),
            };
            (st.path, v)
        })
        .collect()
}

/// Every setting the menu changes, in menu order: what the terminal's `set` takes and `dump` writes (less those
/// that change only on the radio: PIN, region, Extend TX), and for most of them all the menu needs. A new
/// setting is one row here (and its field, default and place in `persist.rs`).
#[cfg_attr(target_os = "none", link_section = ".slow_rodata")]
static SETTINGS: [Setting; 108 + cfg!(feature = "bench") as usize - BRINGUP as usize] = [
    field!([1, 1, 0], special),
    field!([1, 2, 0], special),
    field!([1, 3, 0], scan_prio: u8, Kind::Round(SCAN_PRIOS, prio_text), Nothing),
    field!([1, 6, 0], dual_scan: bool, Kind::Flip(&ON_OFF), DualScan), // SCAN-30
    field!([1, 7, 1], pause_time: u8, pick!(crate::settings::PAUSE_TIME_NAMES), Nothing),
    field!([1, 7, 2], scan_down: bool, Kind::Flip(&["Up", "Down"]), Nothing),
    field!([1, 7, 3], scan_tx: bool, Kind::Flip(&ON_OFF), ScanTx),
    field!([1, 7, 4], scan_return_hit: bool, Kind::Flip(&["Start", "Last hit"]), Nothing),
    field!([1, 7, 5], roles: bool, Kind::Flip(&ON_OFF), Nothing), // Lodestone M1: slot roles
    field!([2, 4, 0], ch_display: u8, pick!(crate::settings::CHANNEL_DISPLAY), Nothing),
    field!([2, 5, 1], fm_step: u8, Kind::Round(FM_STEPS.len() as u8, fm_step_text), SiOpts),
    field!([2, 5, 2], fm_agc: u8, Kind::Round(crate::settings::AGC_MAX + 1, agc_text), SiOpts),
    field!([2, 5, 3], fm_monitor: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([2, 5, 4], fm_sleep: u8, Kind::Round(SLEEP_TIMES.len() as u8, sleep_text), Nothing),
    field!([3, 1, 1], scope_bars: u8, Kind::Round(SCOPE_BAR_COUNTS.len() as u8, bars_text), Nothing),
    field!([3, 1, 2], scope_step: u8, Kind::Round(crate::slot::STEPS.len() as u8, scope_step_text), Nothing),
    field!([3, 1, 3], special),
    field!([3, 1, 4], scope_trig: u8, pick!(SCOPE_TRIGGERS), Nothing),
    field!([3, 1, 5], scope_wf: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([4, 2, 0], dtmf_rx: bool, Kind::Flip(&ON_OFF), Nothing), // DEC-6
    field!([4, 3, 0], popups: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([4, 4, 1], same: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([4, 6, 0], sstv_watch: bool, Kind::Flip(&ON_OFF), Nothing),
    #[cfg(not(all(feature = "bringup", target_os = "none")))]
    field!([4, 1, 0], sstv_profile: u8, pick!(crate::sstv::PROFILE_NAMES), Nothing), // M4
    field!([5, 3, 0], special),
    field!([5, 4, 0], special), // MENU-31: typed as a frequency
    field!([5, 5, 1], special), // APRS-30
    field!([5, 5, 2], special), // APRS-47: the symbol
    field!([5, 5, 3], special), // APRS-50: the comment
    field!([5, 5, 4], special), // APRS-31
    field!([5, 5, 6], special), // APRS-51: ambiguity
    field!([5, 5, 7], special), // 0 5 5 7: the position format
    field!([5, 5, 8], special), // APRS-52: Mic-E status
    field!([5, 6, 1], special),
    field!([5, 6, 2], special),
    field!([5, 6, 3], special),
    field!([5, 6, 4], special), // APRS-54: telemetry
    field!([5, 6, 5], special), // APRS-50.1: the beacon text's rate
    field!([5, 7, 1], special),
    field!([5, 7, 2], special),
    field!([5, 7, 3], special),
    field!([5, 7, 4], special),
    field!([5, 7, 5], special),
    field!([5, 8, 0], special), // KISS-6.1: the port; KISS itself is 0 5 3's
    field!([5, 9, 1], special),
    field!([5, 9, 2], special),
    field!([5, 9, 3], special), // APRS-48: TX delay
    field!([5, 9, 4], special), // APRS-49: Deviation
    field!([5, 9, 5], special), // APRS-45
    field!([5, 9, 6], aprs_mute: bool, Kind::Flip(&ON_OFF), AprsMute), // APRS-2
    field!([5, 9, 7], aprs_share: u8, pick!(crate::settings::APRS_SHARE), Nothing), // WATCH-17.3
    field!([5, 9, 8], decode_log: bool, Kind::Flip(&ON_OFF), Nothing), // APRS-56
    field!([5, 9, 9], special), // APRS-57: auto reply's page
    // GPS-1: Off, Auto, On in menu order (stored 0, 2, 1: the old on/off byte reads as it was, GPS-1.4)
    Setting { path: [6, 1, 0], kind: pick!(crate::settings::GPS_MODES), at: At::Gps, tell: Tell::Nothing },
    field!([6, 3, 0], coord_fmt: u8, pick!(COORD_FORMATS), Nothing),
    field!([6, 4, 0], units: u8, pick!(UNITS), Nothing),
    field!([6, 5, 0], tz: u8, Kind::Round(TIME_ZONES.len() as u8, zone_text), Nothing),
    field!([6, 6, 1], special),
    field!([6, 8, 0], gps_rxtx: u8, pick!(GPS_RXTX), Nothing),
    field!([7, 1, 0], theme: u8, pick!(THEMES), Nothing),
    field!([7, 2, 0], layout: u8, pick!(LAYOUTS), Nothing),
    field!([7, 3, 1], smeter_dbm: bool, Kind::Flip(&["Bars", "dBm"]), Nothing),
    field!([7, 3, 5], peak_hold: bool, Kind::Flip(&["Off", "On"]), Nothing), // 0 7 3 5: the receive meter's peak marker
    field!([7, 3, 2], pon: u8, pick!(POWER_ON), Nothing),
    field!([7, 3, 3], boot_card: bool, Kind::Flip(&BOOT_SCREENS), Nothing),
    field!([7, 3, 4], theme_hue: u8, pick!(ferrite_ui::theme::HUES), Nothing),
    field!([7, 4, 1], backlight: u8, Kind::Round(BACKLIGHT_TIMES.len() as u8, backlight_text), Nothing),
    field!([7, 4, 2], special),
    field!([7, 4, 3], tx_light: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([7, 4, 4], wake_on: u8, pick!(WAKE_ON), Nothing),
    field!([7, 4, 5], keypad_light: u8, pick!(KEYPAD_LIGHTS), Nothing),
    field!([7, 5, 1], key_beep: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([7, 5, 2], beep_vol: u8, Kind::Level(1, 3, 1, beep_vol_text), BeepVol),
    field!([7, 5, 3], alert_tones: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([7, 5, 4], arrival_tone: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([7, 5, 5], special), // APRS-6.1
    field!([7, 5, 6], msg_vol: u8, pick!(ferrite_core::tonegen::CHIME_VOLUMES), MsgVol),
    field!([7, 5, 7], snd16_rx_gate: bool, Kind::Flip(&ON_OFF), AudioFilters), // SND-16,
    field!([7, 6, 0], leds: u8, pick!(LED_MODES), Nothing),
    field!([7, 7, 1], special),
    field!([7, 7, 2], special), // PWR-24: it acts (in or out) as it changes
    field!([7, 7, 3], lpm_below: u8, Kind::Level(10, 40, 10, pct_text), Nothing),
    field!([7, 8, 0], auto_off: u8, Kind::Round(AUTO_OFF_TIMES.len() as u8, auto_off_text), Nothing),
    field!([7, 9, 0], menu_timeout: u8, pick!(crate::settings::MENU_TIMEOUT_NAMES), Nothing),
    field!([8, 1, 0], tx_timeout: u8, Kind::Level(1, 20, 1, tx_timeout_text), TxTimeout),
    field!([8, 2, 1], vox: bool, Kind::Flip(&ON_OFF), Vox),
    field!([8, 2, 2], vox_level: u8, Kind::Level(1, 9, 1, vox_level_text), Vox),
    field!([8, 2, 3], vox_tail: u8, Kind::Round(VOX_TAILS.len() as u8, vox_tail_text), Vox),
    field!([8, 3, 1], mic_gain: u8, Kind::Level(1, ferrite_core::vox::MIC_MAX, 1, mic_gain_text), MicGain),
    field!([8, 3, 2], spk_gain: u8, Kind::Level(1, ferrite_core::vox::MIC_MAX, 1, mic_gain_text), MicGain), // VOX-15.4
    // SND-15, ported from Ferrite `41453360`: each voice filter on (stock's) or off.
    field!([8, 8, 6], snd15_tx_hpf: bool, Kind::Flip(&ON_OFF), AudioFilters), // SND-15
    field!([8, 8, 7], snd15_preemph: bool, Kind::Flip(&ON_OFF), AudioFilters),
    field!([8, 8, 8], snd15_rx_hpf: bool, Kind::Flip(&ON_OFF), AudioFilters),
    field!([8, 8, 9], snd15_deemph: bool, Kind::Flip(&ON_OFF), AudioFilters),
    field!([8, 4, 0], end_tone: u8, pick!(END_TONE_NAMES), SlotTones),
    // 50-200 ms in 10 ms steps (DTMF-3)
    field!([8, 5, 3], dtmf_ms: u8, Kind::Level(50, 200, 10, dtmf_ms_text), TxTones),
    field!([8, 5, 4], dtmf_sidetone: bool, Kind::Flip(&ON_OFF), TxTones),
    // 0-1000 ms in 50 ms steps (DTMF-3)
    field!([8, 5, 5], dtmf_delay: u8, Kind::Level(0, 100, 5, dtmf_delay_text), TxTones),
    field!([8, 6, 2], cw_id: u8, pick!(CW_ID_MODES), TxTones),
    field!([8, 7, 0], busy_default: bool, Kind::Flip(&ON_OFF), BusyDefault),
    field!([8, 8, 1], special),
    field!([8, 8, 2], tail_mode: u8, pick!(TAIL_MODES), SlotTones),
    field!([8, 8, 3], tail_phase: u8, pick!(TAIL_PHASES), TxTones),
    field!([9, 1, 1], auto_lock: u8, Kind::Round(AUTO_LOCK_TIMES.len() as u8, auto_lock_text), Nothing), // KEY-20
    field!([9, 2, 1], bt: bool, Kind::Flip(&ON_OFF), Nothing),
    field!([9, 2, 3], cable_port: u8, pick!(CABLE_PORTS), Nothing),
    field!([9, 5, 0], sq_soft: bool, Kind::Flip(&["Chip", "Software"]), Nothing), // SQL-18.3, SQL-18.7: Chip first, the default
    field!([9, 8, 3], mcu_fixed: bool, Kind::Flip(&["Dynamic", "Fixed"]), Nothing), // PWR-26.5
    #[cfg(feature = "bench")]
    field!([9, 8, 4], cable_log: bool, Kind::Flip(&ON_OFF), Nothing), // TERM-28: bench builds only
];

fn row(p: &[u8]) -> Option<&'static Setting> {
    SETTINGS.iter().find(|r| r.path() == p)
}

/// The settings the terminal's `set` takes and `dump` writes, in menu order (TERM-12, TERM-13).
pub(crate) fn settable() -> impl Iterator<Item = &'static [u8]> + Clone {
    SETTINGS.iter().map(|r| r.path())
}

/// VOX-10: what the knob shows (and the terminal and link say) when CW ID is turned on with no callsign.
pub(crate) const CW_ID_NO_CALL: &str = "set a callsign first";

/// Why the knob won't step this setting now, in the radio's own words (its toast), when it says so; the terminal's
/// `set` (and so the link's `CMD`) gives the same reason instead of a bare "one of".
pub(crate) fn refusal(app: &App, p: &[u8]) -> Option<&'static str> {
    match p {
        [8, 6, 2] if app.set.callsign.as_bytes().is_empty() => Some(CW_ID_NO_CALL), // VOX-10
        _ => None,
    }
}

/// Whether the terminal's `set` takes this path.
pub(crate) fn is_settable(p: &[u8]) -> bool {
    row(p).is_some()
}

fn tell(app: &mut App, t: Tell) {
    match t {
        Tell::Nothing => {}
        Tell::ScanTx => app.out.push(RadioCmd::ScanTx(app.set.scan_tx)),
        Tell::DualScan => app.out.push(RadioCmd::DualScan(app.set.dual_scan)),
        Tell::BeepVol => app.out.push(RadioCmd::BeepVol(app.set.beep_vol)),
        Tell::Vox => app.send_vox(),
        Tell::MicGain => app.out.push(app.set.mic_gains()),
        Tell::AudioFilters => app.out.push(RadioCmd::AudioFilters(app.set.audio_filters())),
        Tell::TxTimeout => app.out.push(RadioCmd::TxTimeout(app.set.tx_timeout_s() as u16)),
        Tell::TxTones => app.send_tx_tones(),
        Tell::SlotTones => app.send_slot_tones(),
        Tell::BusyDefault => app.set_busy_default(),
        // APRS-6.2: the sound at its new volume, to hear it
        Tell::AprsMute => app.aprs_mute_sync(),
        Tell::SiOpts => app.send_si_opts(),
        Tell::MsgVol => app.out.push(RadioCmd::Chime { sound: app.aprs_cfg().sound.max(1), level: app.set.msg_level() }),
    }
}

// The texts of the Round and Level settings.
fn prio_text(v: u8, b: &mut Buf<24>) {
    if v == 0 {
        b.set(b"Off");
    } else {
        let _ = uwrite!(b, "Every {} s", v);
    }
}

fn fm_step_text(v: u8, b: &mut Buf<24>) {
    b.set(FM_STEPS[v as usize % 3].1.as_bytes());
}

fn sleep_text(v: u8, b: &mut Buf<24>) {
    match SLEEP_TIMES[v as usize % SLEEP_TIMES.len()] {
        0 => b.set(b"Off"),
        m => {
            let _ = uwrite!(b, "{} min", m);
        }
    }
}

fn bars_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{}", SCOPE_BAR_COUNTS[v as usize % 4]);
}

fn scope_step_text(v: u8, b: &mut Buf<24>) {
    b.set(crate::slot::STEPS[v as usize % crate::slot::STEPS.len()].1.as_bytes());
}

fn zone_text(v: u8, b: &mut Buf<24>) {
    let mut t = Buf::<16>::new();
    tz_text(TIME_ZONES[v as usize % TIME_ZONES.len()], &mut t);
    b.set(t.as_bytes());
}

fn pct_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{} %", v);
}

fn backlight_text(v: u8, b: &mut Buf<24>) {
    secs(b, BACKLIGHT_TIMES[v as usize % BACKLIGHT_TIMES.len()] as u32, "Never");
}

fn auto_off_text(v: u8, b: &mut Buf<24>) {
    secs(b, AUTO_OFF_TIMES[v as usize % AUTO_OFF_TIMES.len()] as u32 * 60, "Off");
}

fn auto_lock_text(v: u8, b: &mut Buf<24>) {
    secs(b, AUTO_LOCK_TIMES[v as usize % AUTO_LOCK_TIMES.len()] as u32, "Off");
}

fn vox_tail_text(v: u8, b: &mut Buf<24>) {
    let t = VOX_TAILS[v as usize % VOX_TAILS.len()];
    if t.is_multiple_of(10) {
        let _ = uwrite!(b, "{} s", t / 10);
    } else {
        let _ = uwrite!(b, "{}.{} s", t / 10, t % 10);
    }
}

fn beep_vol_text(v: u8, b: &mut Buf<24>) {
    b.set(BEEP_VOLS[(v.clamp(1, 3) - 1) as usize % BEEP_VOLS.len()].as_bytes());
}

fn vox_level_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{}", v.clamp(1, 9));
}

/// VOX-15.3: Mic gain 1 to 12 (10 to 12 the pre-emphasis gain; the help line says they're for quiet mics).
fn mic_gain_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{}", v.clamp(1, ferrite_core::vox::MIC_MAX));
}

fn tx_timeout_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{} s", v.clamp(1, 20) as u16 * 30);
}

fn dtmf_ms_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{} ms", v.clamp(50, 200));
}

fn dtmf_delay_text(v: u8, b: &mut Buf<24>) {
    let _ = uwrite!(b, "{} ms", v.min(100) as u32 * 10);
}

/// The value of an APRS row (0 5 3, 0 5 4, 0 5 6, 0 5 7, 0 5 8), and whether it differs from its default.
fn aprs_row(app: &App, x: u8, b: &mut Buf<24>) -> bool {
    let s = &app.set;
    let pick = |b: &mut Buf<24>, l: &[&str], i: u8| b.set(l[i as usize % l.len()].as_bytes());
    match x {
        3 => {
            // APRS-29.2: Off, Tracker, On or KISS
            pick(b, &crate::settings::APRS_MODES, s.aprs_select());
            s.aprs_select() != 0
        }
        4 => {
            b.set(crate::slot::mhz3(app.aprs_freq()).as_bytes());
            app.aprs_cfg().f5k != 0
        }
        // APRS-24.1: the Beacon row of the APRS menu shows the mode too, as Digipeat's shows its own (it said "Off"
        // whatever the mode was: ferrite#101, a radio held by timed beacons with every row reading Off)
        6 => {
            app.beacon_mode_text(b);
            app.aprs_cfg().beacon != 0
        }
        7 => {
            let mode = app.digi_mode();
            pick(b, &crate::aprs::DIGI_MODES, mode);
            mode != 0
        }
        _ => {
            // KISS-6.1: the port 0 5 3's KISS uses
            pick(b, &crate::settings::KISS_VIA, s.kiss_port_kept() - 1);
            s.kiss_port_kept() != Settings::DEFAULT.kiss_via
        }
    }
}

/// The live value of a wired setting, and whether it differs from its default (MENU-12): the special cases by
/// name, the rest from [`SETTINGS`].
pub(crate) fn wired(app: &App, dev: &Device, p: &[u8], b: &mut Buf<24>) -> Option<bool> {
    if p.is_empty() || p == [6, 6, 2] {
        let now = app.sat_now();
        let show_date = if p.is_empty() {
            match dev.clock_min {
                None => {
                    b.set(b"Not set");
                    false
                }
                Some(_) => {
                    b.set(if app.clock_by_gps() { b"From GPS".as_slice() } else { b"Set by hand".as_slice() });
                    if now.is_some() {
                        b.push_byte(b',');
                        b.push_byte(b' ');
                    }
                    true
                }
            }
        } else {
            b.clear();
            if now.is_none() {
                b.set(b"--");
                false
            } else {
                true
            }
        };
        if show_date {
            if let Some(utc) = now {
                crate::gpsdata::push_local_date(b, utc, app.set.tz);
            }
        }
        return Some(false);
    }
    let s = &app.set;
    let pick = |b: &mut Buf<24>, l: &[&str], i: u8| b.set(l[i as usize % l.len()].as_bytes());
    let d = match p {
        [1, 1] => {
            pick(b, &WATCH_TEXT, app.watch);
            app.watch != 1
        }
        [1, 2] => {
            resume_text(b, s.scan_resume);
            s.scan_resume != Settings::DEFAULT.scan_resume
        }
        // APRS-31: the beacon's position source; 0 5 5 5 is 0 6 9's fixed position
        [5, 5, 4] => {
            b.set(if s.aprs_fixed { b"Fixed" } else { b"GPS" });
            s.aprs_fixed
        }
        [6, 9] | [5, 5, 5] => {
            if s.fixed_on {
                b.set(&super::lists::grid(s.fixed));
            } else {
                b.set(b"None");
            }
            s.fixed_on
        }
        [4, 4, 2] => {
            let n = s.same_codes.iter().filter(|&&c| c != 0).count();
            if n == 0 {
                b.set(b"None");
            } else {
                let _ = ufmt::uwrite!(b, "{} code{}", n, if n == 1 { "" } else { "s" });
            }
            n != 0
        }
        [6, 6] => return wired(app, dev, &[6, 6, 1], b),
        [6, 6, 1] => {
            pick(b, &CLOCKS, s.clock);
            if s.clock_gps {
                b.push(b", GPS");
            }
            s.clock != 0 || !s.clock_gps
        }
        [7, 3, 2] => {
            b.set(POWER_ON.at(s.pon as usize % POWER_ON.len()).as_bytes());
            if s.pon == 2 && !s.pon_text.is_empty() {
                b.set(s.pon_text.as_bytes());
            }
            s.pon != 1
        }
        [7, 7] | [7, 7, 1] => {
            let mut t = Buf::<16>::new();
            app.item_text(Item::BatterySave, true, &mut t);
            b.set(t.as_bytes());
            app.bsave != 1
        }
        [7, 7, 2] => {
            pick(b, &LPM_MODES, s.lpm);
            if s.lpm == 2 && app.low_power() {
                b.push(b": on");
            }
            s.lpm != crate::settings::Settings::DEFAULT.lpm // Auto (2) since Oct 21, 2026: it showed as changed
        }
        [8, 6] | [8, 6, 1] => {
            b.set(if s.callsign.is_empty() { b"Empty".as_slice() } else { s.callsign.as_bytes() });
            !s.callsign.is_empty()
        }
        [8, 8, 4] => {
            pick(b, &ON_OFF, s.extend_tx as u8);
            s.extend_tx
        }
        [8, 8, 5] => {
            pick(b, &ON_OFF, app.dry_tx() as u8);
            app.dry_tx()
        }
        [9, 2, 5] => {
            pick(b, &ON_OFF, s.remote_keys as u8);
            s.remote_keys
        }
        [9, 2, 6] => {
            pick(b, &ON_OFF, s.phone_ptt as u8);
            s.phone_ptt
        }
        [9, 4] => {
            b.set(s.region_name().as_bytes());
            false
        }
        [9, 6] => {
            b.set(if dev.selftest.ssb_patch { b"Installed".as_slice() } else { b"Not installed" });
            false
        }
        [9, 8] => {
            b.set(VERSION.as_bytes());
            false
        }
        [3, 1, 3] => {
            let d = s.scope_dwell.clamp(1, 100);
            let _ = uwrite!(b, "{}.{} ms", d / 10, d % 10);
            s.scope_dwell != 100
        }
        // APRS-24.1: the Beacon row of the APRS menu shows the mode too, as Digipeat's shows its own (it said "Off"
        // whatever the mode was: ferrite#101, a radio held by timed beacons with every row reading Off)
        // The APRS menu's rows (one arm, so the compiler makes no jump table of this match: the stack analyzer follows
        // only the table form it can read, and this one's base register depends on what the build hoists before it)
        [5, 3 | 4 | 6 | 7 | 8] | [5, 6 | 7, 1] => aprs_row(app, p[1], b),
        [5, 5, 1] => {
            // APRS-30: the number and its conventional name
            let n = app.aprs_cfg().ssid;
            let _ = uwrite!(b, "{} ", n);
            b.push(crate::aprs::SSID_NAMES[n as usize % 16].as_bytes());
            n != crate::aprs::SSID_DEFAULT
        }
        [5, 6, 3] => {
            pick(b, &crate::aprs::POWERS, app.aprs_cfg().power);
            app.aprs_cfg().power != 0
        }
        [5, 6, 2] => {
            pick(b, &ON_OFF, app.aprs_cfg().after_voice as u8);
            app.aprs_cfg().after_voice
        }
        [5, 6, 4] => {
            pick(b, &ON_OFF, app.aprs_cfg().telemetry as u8);
            app.aprs_cfg().telemetry
        }
        [5, 6, 5] => {
            pick(b, &crate::aprs::TEXT_EVERY, app.aprs_cfg().text_every);
            app.aprs_cfg().text_every != 0
        }
        // The group rows show their setting too (APRS-26).
        [5, 9, 1] => {
            b.set(app.aprs_cfg().path_name());
            app.aprs_cfg().path != crate::aprs::PATH_DEFAULT
        }
        [5, 9, 2] => {
            let c = app.aprs_cfg();
            b.set(if c.custom_text().is_empty() { b"None".as_slice() } else { c.custom_text() });
            !c.custom_text().is_empty()
        }
        // APRS-57: on or off; its settings are on its page
        [5, 9, 9] => {
            let on = app.aprs_cfg().reply_on();
            b.set(if on { b"On" } else { b"Off" });
            on
        }
        [5, 7, 4] => {
            let one = app.aprs_cfg().digi & crate::aprs::DIGI_CAP1 != 0;
            b.set(if one { b"1" } else { b"2" });
            one
        }
        [5, 7, 5] => {
            let viscous = app.aprs_cfg().digi & crate::aprs::DIGI_VISCOUS != 0;
            pick(b, &ON_OFF, viscous as u8);
            viscous
        }
        [5, 7, 2] => {
            pick(b, &crate::aprs::DIGI_ALIASES, app.aprs_cfg().digi_mycall() as u8);
            app.aprs_cfg().digi_mycall()
        }
        [5, 7, 3] => {
            let _ = uwrite!(b, "{} s", app.aprs_cfg().digi_wait_s());
            app.aprs_cfg().digi_wait_s() != 0
        }
        [7, 5, 5] => {
            pick(b, &ferrite_core::tonegen::CHIME_NAMES, app.aprs_cfg().sound);
            app.aprs_cfg().sound != ferrite_core::tonegen::CHIME_DEFAULT
        }
        [5, 5, 2] => {
            pick(b, &crate::aprs::SYMBOLS.map(|s| s.0), app.aprs_cfg().symbol);
            app.aprs_cfg().symbol != 0
        }
        // APRS-50: the comment, its start when long
        [5, 5, 3] => {
            let c = app.aprs_cfg();
            let t = c.comment_text();
            match t.len() {
                0 => b.set(b"Empty"),
                1..=18 => b.set(t),
                _ => {
                    b.set(&t[..15]);
                    b.push(b"...");
                }
            }
            !t.is_empty()
        }
        [5, 5, 6] => {
            pick(b, &crate::aprs::AMBIGUITY_NAMES, app.aprs_cfg().ambiguity);
            app.aprs_cfg().ambiguity != 0
        }
        [5, 5, 7] => {
            pick(b, &crate::aprs::POSITION_FORMAT_NAMES, app.aprs_cfg().position_format());
            app.aprs_cfg().position_format() != 0
        }
        [5, 5, 8] => {
            pick(b, &crate::aprs::MIC_E_NAMES, app.aprs_cfg().mic_e);
            app.aprs_cfg().mic_e != 0
        }
        [5, 9, 3] => {
            let _ = uwrite!(b, "{} ms", app.aprs_cfg().txdelay_10ms() as u16 * 10);
            app.aprs_cfg().txdelay_10ms() != crate::aprs::TXDELAY_DEFAULT
        }
        [5, 9, 4] => {
            pick(b, &crate::aprs::TX_LEVELS, app.aprs_cfg().tx_level);
            app.aprs_cfg().tx_level != 1
        }
        [5, 9, 5] => {
            pick(b, &crate::aprs::FX25_NAMES, app.aprs_cfg().fx25_index());
            app.aprs_cfg().fx25 != crate::aprs::FX25_DEFAULT
        }
        // A group's row shows its list's first setting.
        [7, 4] => return wired(app, dev, &[7, 4, 1], b),
        [8, 2] => return wired(app, dev, &[8, 2, 1], b),
        [8, 3] => return wired(app, dev, &[8, 3, 1], b), // VOX-15.4: the radio's mic, as before
        // MENU-12.1 (ferrite#135): these showed the table's text whatever the setting
        [3, 1] => return wired(app, dev, &[3, 1, 1], b),
        [4, 4] => return wired(app, dev, &[4, 4, 1], b),
        [7, 3] => return wired(app, dev, &[7, 3, 1], b),
        [7, 5] => return wired(app, dev, &[7, 5, 1], b),
        [8, 5] => return wired(app, dev, &[8, 5, 3], b), // Dialer and Memories have no value: the speed
        [7, 4, 2] => {
            let _ = uwrite!(b, "{}", s.brightness());
            let mut d = Settings::DEFAULT;
            d.theme = s.theme;
            s.brightness() != d.brightness()
        }
        [9, 1] => {
            let t = AUTO_LOCK_TIMES[s.auto_lock as usize % AUTO_LOCK_TIMES.len()] as u32;
            if t == 0 {
                b.set(b"Manual lock");
            } else {
                secs(b, t, "Off");
            }
            s.auto_lock != 0
        }
        [9, 2] => {
            match app.cat_port() {
                crate::cat::CatPort::Cable => {
                    b.set(b"CAT cable");
                    true
                }
                crate::cat::CatPort::Bt => {
                    b.set(b"CAT BT");
                    true
                }
                crate::cat::CatPort::Off => {
                    b.set(if dev.bt { b"BT connected".as_slice() } else if s.bt { b"BT on" } else { b"BT off" });
                    s.bt
                }
            }
        }
        [9, 2, 4] => {
            let c = app.cat_port();
            let label = crate::cat::CAT_PORTS[c as usize];
            b.clear();
            if c == crate::cat::CatPort::Off {
                b.set(label.as_bytes());
                false
            } else if dev.link.cat_rem_s > 0 {
                let _ = uwrite!(b, "{} {}s", label, dev.link.cat_rem_s);
                true
            } else {
                b.set(label.as_bytes());
                true
            }
        }
        [9, 8, 2] => {
            b.set(cal_text(dev.selftest.cal).as_bytes());
            false
        }
        // APRS-30: the address beacons send, callsign and 0 5 5 1's SSID (it said "-9" whatever the SSID)
        [5, 5] if !s.callsign.is_empty() => {
            b.set(app.aprs_call().as_bytes());
            false
        }
        [8, 8, 1] => {
            pick(b, &crate::settings::TONE_LEVELS, s.tone_level);
            s.tone_level != 1
        }
        [9, 3, 2] => {
            pick(b, &ON_OFF, s.chan_only as u8);
            s.chan_only
        }
        [9, 3] | [9, 3, 1] => {
            pick(b, &PIN_MODES, s.pin_mode);
            s.pin_mode != 0
        }
        [9, 3, 3] => {
            b.set(if s.pin_len > 0 { b"Set" } else { b"None" });
            s.pin_len > 0
        }
        [7, 3, 4] => {
            let hues = ferrite_ui::theme::HUES;
            b.set(hues.at(s.theme_hue as usize % hues.len()).as_bytes());
            s.theme_hue != 0
        }
        _ => {
            let r = row(p)?;
            let v = r.get(s);
            match r.kind {
                Kind::Flip(l) => pick(b, l, v),
                Kind::Pick(l) => b.set(l.at(v as usize % l.len()).as_bytes()),
                Kind::Round(_, text) | Kind::Level(_, _, _, text) => text(v, b),
                Kind::Special => return None,
            }
            v != r.get(&Settings::DEFAULT)
        }
    };
    Some(d)
}

/// Settings that arm or widen transmit: automatic beacons and APRS, After voice, the digipeater, KISS, VOX, Scan TX,
/// the region and Extend TX. A remote key never changes them ([`App::remote_tx_refused`]), and the terminal and the
/// link's `set` take them only to Off while Remote keys is off.
pub(crate) fn arms_tx(p: &[u8]) -> bool {
    matches!(p, [5, 6, 1] | [5, 6, 2] | [5, 3] | [5, 7, 1] | [5, 7, 2] | [5, 8] | [8, 2, 1] | [1, 7, 3] | [9, 4] | [8, 8, 4])
}

/// The knob or ◀▶ on a wired setting (MENU-16); false if it isn't changeable here. The special cases by name,
/// the rest from [`SETTINGS`].
pub(crate) fn change(app: &mut App, p: &[u8], d: i32) -> bool {
    if app.remote_in && arms_tx(p) {
        app.remote_tx_refused();
        return false;
    }
    let s = &mut app.set;
    match p {
        [1, 1] => app.change(Item::Watch, d),
        // 1-10 s, carrier drop, stop on hit (SCAN-5); the next scan takes it
        [1, 2] => s.scan_resume = 1 + cycle(s.scan_resume.clamp(1, 12) - 1, d, 12),
        [8, 8, 1] => {
            s.tone_level = (s.tone_level as i32 + d).clamp(0, 2) as u8;
            app.out.push(RadioCmd::ToneLevel(app.set.tone_level));
        }
        [7, 7] | [7, 7, 1] => app.change(Item::BatterySave, d),
        [7, 7, 2] => {
            // PWR-24.1: Off, Auto, On in turn (stored 0, 2, 1), so turning to Auto never passes On, which enters
            // the mode at once and leaves the menu.
            const ORDER: [u8; 3] = [0, 2, 1];
            let i = ORDER.iter().position(|&m| m == s.lpm).unwrap_or(0) as u8;
            app.set_lpm_mode(ORDER[cycle(i, d, LPM_MODES.len()) as usize]);
        }
        [6, 6, 1] => {
            // 24 h + GPS, 24 h, 12 h + GPS, 12 h
            let v = cycle(s.clock.min(1) * 2 + !s.clock_gps as u8, d, 4);
            (s.clock, s.clock_gps) = (v / 2, v.is_multiple_of(2));
        }
        [7, 1] => {
            if s.theme != crate::settings::NIGHT_RED {
                app.day_theme = s.theme; // HOME-17: the quick menu's PTT B comes back to it from night red
            }
            s.theme = cycle(s.theme, d, THEMES.len());
            app.day_theme &= !super::qmenu::DAY_STEP; // a theme picked here is the one in use, not PTT B's step
        }
        [9, 4] => {
            // In the lists' order (Canada first, then by name): the stored values stay as they were.
            s.region = if s.region == 0 {
                crate::settings::region_at(if d > 0 { 0 } else { REGION_LIST.len() as u8 - 1 })
            } else {
                crate::settings::region_at(cycle(crate::settings::region_row(s.region), d, REGION_LIST.len()))
            };
            app.region_start(); // VFO-25: off the US factory frequencies
            app.region_steps(); // VFO-18
        }
        // 0.1 ms steps up to 1 ms, then 1 ms steps to 10 ms (stock's dwell, the default).
        [3, 1, 3] => {
            let v = s.scope_dwell.clamp(1, 100) as i32;
            let step = if v + d > 10 && v >= 10 { 10 } else { 1 };
            s.scope_dwell = (v + d * step).clamp(1, 100) as u8;
        }
        [5, 3] => {
            let v = cycle(app.set.aprs_select(), d, crate::settings::APRS_MODES.len());
            app.set_aprs_select(v); // APRS-29.2
        }
        [5, 8] => {
            // KISS-6.1: the other port; KISS on moves to it
            let via = if app.set.kiss_port_kept() == 1 { 2 } else { 1 };
            app.set.kiss_via = via;
            if app.set.kiss_port != 0 {
                app.set.kiss_port = via;
            }
        }
        [5, 6, 1] => app.step_beacon(d),
        [5, 5, 1] => app.edit_aprs(d, |c, d| c.ssid = cycle(c.ssid, d, 16)),
        [5, 5, 4] => s.aprs_fixed = !s.aprs_fixed,
        [5, 6, 3] => app.edit_aprs(d, |c, d| c.power = cycle(c.power, d, 3)),
        [5, 6, 2] => app.edit_aprs(d, |c, _| c.after_voice = !c.after_voice),
        [5, 6, 4] => app.edit_aprs(d, |c, _| c.telemetry = !c.telemetry),
        [5, 6, 5] => app.edit_aprs(d, |c, d| c.text_every = cycle(c.text_every, d, 4)),
        [5, 9, 1] => app.edit_aprs(d, |c, d| c.path = c.path_step(d)),
        [5, 7, 1] => {
            let count = if app.full_digi_available() { 3 } else { 2 };
            let mode = cycle(app.digi_mode().min(count as u8 - 1), d, count);
            if mode == 2 {
                let next = app.aprs_cfg().digi | crate::aprs::DIGI_ON | crate::aprs::DIGI_FULL;
                if app.digi_mode() == 2 {
                    if !app.remote_in && app.full_digi_available() {
                        super::confirm::ask(app, super::confirm::Ask::FullDigi(next));
                    }
                } else {
                    app.local_digi_policy(next);
                }
            } else {
                app.set_digi_mode(mode);
            }
        }
        [5, 7, 2] => app.edit_aprs(d, |c, _| c.digi ^= crate::aprs::DIGI_MYCALL),
        [5, 7, 3] => app.edit_aprs(d, |c, d| {
            let min = (c.digi & crate::aprs::DIGI_VISCOUS != 0) as u8;
            let w = min + cycle(c.digi_wait_s().saturating_sub(min), d, (crate::aprs::DIGI_WAIT_MAX - min + 1) as usize);
            c.digi = c.digi & 0x8F | w << 4;
        }),
        [5, 7, 4] => app.local_digi_policy(app.aprs_cfg().digi ^ crate::aprs::DIGI_CAP1),
        [5, 7, 5] => app.local_digi_policy(app.aprs_cfg().digi ^ crate::aprs::DIGI_VISCOUS),
        [5, 4] => app.step_aprs_freq(d),
        [7, 5, 5] => {
            // APRS-6.1: each choice plays as it is picked
            app.edit_aprs(d, |c, d| c.sound = cycle(c.sound, d, ferrite_core::tonegen::CHIMES.len()));
            app.out.push(ferrite_core::msg::RadioCmd::Chime { sound: app.aprs.sound, level: app.set.msg_level() });
        }
        [5, 5, 2] => app.edit_aprs(d, |c, d| c.symbol = cycle(c.symbol, d, crate::aprs::SYMBOLS.len())),
        // APRS-51: Exact, then 1-4 digits dropped, stopping at the ends.
        // Compressed format cannot represent ambiguity; refuse to add ambiguity while compressed.
        [5, 5, 6] => app.edit_aprs(d, |c, d| {
            let next = (c.ambiguity as i32 + d).clamp(0, 4) as u8;
            if next != 0 && c.position_format() == 1 { return; } // compressed cannot carry ambiguity
            c.ambiguity = next;
        }),
        // 0 5 5 7: Uncompressed, Compressed, Mic-E. A step past a value it cannot take lands on the next it can:
        // compressed needs an exact position. Mic-E seeds a status when it has none, and leaving it keeps the
        // status dormant, so a walk of either row puts every value back where it started.
        [5, 5, 7] => app.edit_aprs(d, |c, d| {
            let mut v = c.position_format as i32;
            for _ in 0..3 {
                v = (v + d).clamp(0, 2);
                let nv = v as u8;
                if nv == 1 && !c.compressed_ok() { continue; } // compressed cannot carry ambiguity
                if nv == 2 && c.mic_e == 0 { c.mic_e = 1; } // Mic-E needs a status
                c.position_format = nv;
                break;
            }
        }),
        // APRS-52: Off, then the seven statuses, stopping at the ends; in Mic-E the status stays on (Off would
        // leave no status to send), so the format row is the way out. Compressed carries no status at all.
        [5, 5, 8] => app.edit_aprs(d, |c, d| {
            if c.position_format() == 1 { return; }
            let low = if c.position_format == crate::aprs::POS_FMT_MICE { 1 } else { 0 };
            c.mic_e = (c.mic_e as i32 + d).clamp(low, crate::aprs::MIC_E_NAMES.len() as i32 - 1) as u8;
        }),
        [5, 9, 3] => app.edit_aprs(d, |c, d| {
            c.txdelay = (c.txdelay_10ms() as i32 + d * 5).clamp(crate::aprs::TXDELAY_MIN as i32, crate::aprs::TXDELAY_MAX as i32) as u8;
        }),
        [5, 9, 4] => app.edit_aprs(d, |c, d| c.tx_level = (c.tx_level as i32 + d).clamp(0, 2) as u8),
        [5, 9, 5] => app.edit_aprs(d, |c, d| c.fx25 = crate::aprs::FX25_CHECKS[cycle(c.fx25_index(), d, crate::aprs::FX25_CHECKS.len()) as usize]),
        // APRS-57: the knob turns auto reply on and off; OK opens its page
        [5, 9, 9] => app.edit_aprs(d, |c, _| c.reply ^= 1),
        [7, 4, 2] => *s.brightness_mut() = (s.brightness() as i32 + d).clamp(1, 10) as u8, // DISP-16, DISP-23
        [8, 2] => return change(app, &[8, 2, 1], d),
        [8, 3] => return change(app, &[8, 3, 1], d),
        // VOX-10: CW ID needs a callsign
        [8, 6, 2] if s.callsign.as_bytes().is_empty() => app.show_toast(txtr!("CW ID").read().as_bytes(), CW_ID_NO_CALL.as_bytes(), false),
        [8, 8, 4] => set_extend(app, !app.set.extend_tx),
        // TX-48: the radio's own keys only, never the link's remote keys (also greyed for them).
        [8, 8, 5] if !app.remote_in => app.set_dry_tx(!app.dry_tx()),
        [8, 8, 5] => return false,
        [9, 2, 4] if !app.remote_in => {
            let next = crate::cat::CatPort::from_u8(cycle(app.cat_port() as u8, d, 3));
            if let Err(why) = app.set_cat_port(next) {
                app.show_toast(crate::text::load(txt!("CAT control")).as_bytes(), why.as_bytes(), false);
                return false;
            }
        }
        [9, 2, 4] => return false,
        [9, 2, 5] if !app.remote_in => s.remote_keys = !s.remote_keys, // the next tick lets go of keys and PTT (remote_tick)
        [9, 2, 5] => return false,
        [9, 2, 6] if !app.remote_in => s.phone_ptt = !s.phone_ptt,
        [9, 2, 6] => return false,
        [9, 3, 2] if !s.chan_only => app.set_chan_only(), // PIN-5: leaving is hold #
        [9, 3] | [9, 3, 1] => {
            let m = cycle(s.pin_mode, d, PIN_MODES.len());
            if m != 0 && s.pin_len == 0 {
                app.open(Dest::Pin); // a PIN first (PIN-1): the PIN screen sets it, then the lock
                app.screen = Screen::Pin(super::pin::Pin::set(m));
            } else if m == 0 && s.pin_mode != 0 {
                app.open(Dest::Pin); // turning the lock off: the PIN first (PIN-10)
                app.screen = Screen::Pin(super::pin::Pin::off());
            } else {
                s.pin_mode = m;
            }
        }
        _ => {
            let Some(r) = row(p) else { return false };
            if r.path == [7, 3, 4] {
                s.theme_hue = cycle(s.theme_hue, d, ferrite_ui::theme::HUES.len());
                return true;
            }
            let v = r.get(s);
            let v = match r.kind {
                Kind::Flip(_) => (v == 0) as u8,
                Kind::Pick(l) => cycle(v, d, l.len()),
                Kind::Round(n, _) => cycle(v, d, n as usize),
                Kind::Level(lo, hi, step, _) => (v.clamp(lo, hi) as i32 + d * step as i32).clamp(lo as i32, hi as i32) as u8,
                Kind::Special => return false,
            };
            r.set(s, v);
            tell(app, r.tell);
        }
    }
    true
}

/// # on a wired setting: its default (MENU-18). The special cases by name, the rest from [`SETTINGS`].
pub(crate) fn reset(app: &mut App, p: &[u8]) {
    if app.remote_in && arms_tx(p) {
        app.remote_tx_refused();
        return;
    }
    let d = Settings::DEFAULT;
    let s = &mut app.set;
    match p {
        [1, 1] => app.change(Item::Watch, 1 - app.watch as i32),
        [7, 7] | [7, 7, 1] => app.change(Item::BatterySave, 1 - app.bsave as i32),
        [7, 7, 2] => app.set_lpm_mode(d.lpm),
        [1, 2] => s.scan_resume = d.scan_resume,
        [8, 8, 1] => {
            s.tone_level = d.tone_level;
            app.out.push(RadioCmd::ToneLevel(d.tone_level));
        }
        [6, 9] | [5, 5, 5] => s.fixed_on = false,
        [5, 5, 4] => s.aprs_fixed = false,
        [6, 6, 1] => (s.clock, s.clock_gps) = (d.clock, d.clock_gps),
        [8, 8, 4] => s.extend_tx = false,
        [8, 8, 5] if !app.remote_in => app.set_dry_tx(false), // TX-48: # by the radio's own keys only
        [8, 8, 5] => {}
        [9, 2, 4] if !app.remote_in => app.clear_cat(),
        [9, 2, 4] => {}
        [9, 2, 5] if !app.remote_in => s.remote_keys = d.remote_keys,
        [9, 2, 5] => {}
        [9, 2, 6] if !app.remote_in => s.phone_ptt = d.phone_ptt,
        [9, 2, 6] => {}
        [3, 1, 3] => s.scope_dwell = d.scope_dwell,
        [5, 3] if s.aprs_select() != 0 => app.set_aprs_select(0),
        [5, 8] => {
            app.set.kiss_via = d.kiss_via;
            if app.set.kiss_port != 0 {
                app.set.kiss_port = d.kiss_via;
            }
        }
        [5, 6, 1] => app.edit_aprs(0, |c, _| c.beacon = 0),
        [5, 5, 1] => app.edit_aprs(0, |c, _| c.ssid = crate::aprs::SSID_DEFAULT),
        [5, 6, 3] => app.edit_aprs(0, |c, _| c.power = 0),
        [5, 6, 2] => app.edit_aprs(0, |c, _| c.after_voice = false),
        [5, 6, 4] => app.edit_aprs(0, |c, _| c.telemetry = false),
        [5, 6, 5] => app.edit_aprs(0, |c, _| c.text_every = 0),
        [5, 9, 1] => app.edit_aprs(0, |c, _| c.path = crate::aprs::PATH_DEFAULT),
        [5, 7, 1] => app.edit_aprs(0, |c, _| c.digi &= !(crate::aprs::DIGI_ON | crate::aprs::DIGI_FULL)),
        [5, 7, 2] => app.edit_aprs(0, |c, _| c.digi &= !crate::aprs::DIGI_MYCALL),
        [5, 7, 3] => app.edit_aprs(0, |c, _| c.digi = crate::aprs::normalize_digi(c.digi & 0x8F)),
        [5, 7, 4] => app.local_digi_policy(app.aprs_cfg().digi & !crate::aprs::DIGI_CAP1),
        [5, 7, 5] => app.local_digi_policy(app.aprs_cfg().digi & !crate::aprs::DIGI_VISCOUS),
        [5, 4] => app.edit_aprs(0, |c, _| c.f5k = 0),
        [7, 5, 5] => app.edit_aprs(0, |c, _| c.sound = ferrite_core::tonegen::CHIME_DEFAULT),
        [5, 5, 2] => app.edit_aprs(0, |c, _| c.symbol = 0),
        [5, 5, 3] => app.set_aprs_comment(b""),
        [5, 5, 6] => app.edit_aprs(0, |c, _| c.ambiguity = 0),
        [5, 5, 7] => app.edit_aprs(0, |c, _| c.position_format = 0), // the status is its own setting
        [5, 5, 8] => app.edit_aprs(0, |c, _| {
            c.mic_e = 0;
            if c.position_format == crate::aprs::POS_FMT_MICE { c.position_format = 0; } // Mic-E needs a status
        }),
        [5, 9, 3] => app.edit_aprs(0, |c, _| c.txdelay = crate::aprs::TXDELAY_DEFAULT),
        [5, 9, 4] => app.edit_aprs(0, |c, _| c.tx_level = 1),
        [5, 9, 5] => app.edit_aprs(0, |c, _| c.fx25 = crate::aprs::FX25_DEFAULT),
        [5, 9, 9] => app.edit_aprs(0, |c, _| c.reply &= !1), // APRS-57: off, the rest kept
        // # forgets the custom path; a path set to it goes back to the default (APRS-26)
        [5, 9, 2] => app.edit_aprs(0, |c, _| {
            if c.path == crate::aprs::PATH_CUSTOM {
                c.path = crate::aprs::PATH_DEFAULT;
            }
            c.custom = [0; crate::aprs::CUSTOM_LEN];
        }),
        [7, 4, 2] => {
            let night = s.theme == NIGHT_RED;
            *s.brightness_mut() = if night { d.brightness_night } else { d.brightness };
        }
        [8, 2] => reset(app, &[8, 2, 1]),
        [8, 3] => reset(app, &[8, 3, 1]),
        [7, 3, 4] => s.theme_hue = 0,
        _ => {
            if let Some(r) = row(p).filter(|r| !matches!(r.kind, Kind::Special)) {
                r.set(s, r.get(&d));
                tell(app, r.tell);
            }
        }
    }
}

/// "Auto", "12 dB".
pub(crate) fn agc_text(v: u8, b: &mut Buf<24>) {
    if v == 0 {
        b.set(b"Auto");
    } else {
        b.clear();
        // BCR-32, HF-35: a fixed gain index scaled to the chip's (FM 0-26, AM 0-37): 1 the most gain
        let _ = uwrite!(b, "Fixed {}", v.min(crate::settings::AGC_MAX));
    }
}

/// CAL-20.4: the check that locked transmit, and where for a curve check ("Power order: VHF 5, Mid").
pub(crate) fn cal_fault_text(f: ferrite_core::msg::CalFault, at: [u8; 3], b: &mut Buf<40>) {
    use ferrite_core::msg::CalFault::*;
    let row = ["UHF", "VHF", "200 MHz", "HF"][at[0] as usize % 4];
    let lvl = ["Low", "Mid", "High"][at[2] as usize % 3];
    b.clear();
    let _ = match f {
        None => uwrite!(b, "Passed"),
        PaCurve => uwrite!(b, "Power byte: {} {}, {}", row, at[1], lvl),
        LevelOrder => uwrite!(b, "Power order: {} {}", row, at[1]), // CAL-6.1: Low not below High
        Windows => uwrite!(b, "TX windows"),
        Trim => uwrite!(b, "Crystal trim"),
        ToneGain => uwrite!(b, "Sub-tone gain"),
        Unchecked => uwrite!(b, "Store not ready"),
    };
}

/// CAL-6.1: the band row a curve fault locks (the sector valid, that band only), if any.
pub(crate) fn band_locked(t: &ferrite_core::msg::SelfTest) -> Option<u8> {
    use ferrite_core::msg::CalFault::{LevelOrder, PaCurve};
    (t.cal == CalState::Ok && matches!(t.cal_fault, PaCurve | LevelOrder)).then_some(t.cal_at[0])
}

/// [`cal_text`], with CAL-20.4's "couldn't check" apart from a sector that changed.
pub(crate) fn cal_label(t: &ferrite_core::msg::SelfTest) -> &'static str {
    if t.cal == CalState::CrcMismatch && t.cal_fault == ferrite_core::msg::CalFault::Unchecked {
        return "Not checked: locked";
    }
    if let Some(row) = band_locked(t) {
        return ["UHF TX locked", "VHF TX locked", "200 MHz TX locked", "HF TX locked"][row as usize % 4]; // CAL-6.1
    }
    cal_text(t.cal)
}

pub(crate) fn cal_text(c: CalState) -> &'static str {
    match c {
        CalState::Unknown => "Not checked",
        CalState::Ok => "Valid",
        CalState::Blank => "Blank: TX locked",
        CalState::Invalid => "Invalid: TX locked",
        CalState::CrcMismatch => "Changed: TX locked",
    }
}

/// "15 s", "2 min", "1 h", or `zero` for 0.
fn secs(b: &mut Buf<24>, t: u32, zero: &str) {
    match t {
        0 => b.set(zero.as_bytes()),
        1..=59 => {
            let _ = uwrite!(b, "{} s", t);
        }
        60..=3599 => {
            let _ = uwrite!(b, "{} min", t / 60);
        }
        _ => {
            let _ = uwrite!(b, "{} h", t / 3600);
        }
    }
}

/// A resume rule's text (SCAN-5): "5 s", "Carrier drop", "Stop on hit".
pub(crate) fn resume_text(b: &mut Buf<24>, code: u8) {
    match code {
        11 => b.set(b"Carrier drop"),
        12 => b.set(b"Stop on hit"),
        c => {
            let _ = uwrite!(b, "{} s", c.clamp(1, 10));
        }
    }
}

fn cycle(v: u8, d: i32, n: usize) -> u8 {
    (v as i32 + d).rem_euclid(n as i32) as u8
}

/// Extend TX: turning it on shows the warning first, once (SETUP-8, TX-2).
pub(crate) fn set_extend(app: &mut App, on: bool) {
    if on && app.remote_tx_refused() {
        return;
    }
    if on && !app.set.extend_warned {
        app.open(Dest::ExtendTx);
        app.screen = Screen::ExtendTx(ExtendTx);
    } else {
        app.set.extend_tx = on;
    }
}

impl View for Group {
    fn name(self) -> crate::text::Txt {
        txt!("Settings group")
    }

    fn mockup(self) -> Option<&'static str> {
        (self.sub == 0).then_some("MenuGroup.png")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        if self.sub == 0 {
            b.set(SHORT[(self.g as usize).clamp(1, 9) - 1].as_bytes());
        } else {
            // The list's own name, whole words that fit.
            let n = items(self.g, 0).get(self.sub as usize - 1).map_or("", |e| e.name()).as_bytes();
            let cut = if n.len() <= 10 { n.len() } else { n[..11].iter().rposition(|&c| c == b' ').unwrap_or(10) };
            b.set(&n[..cut]);
        }
    }

    fn timeout(self) -> Option<u32> {
        Some(MENU_TIMEOUT_MS)
    }

    fn key(self, app: &mut App, e: KeyEvent, _store: &impl ChannelStore) {
        use Press::*;
        let n = self.items().len() as u8;
        let (p, pl) = self.path(self.row);
        match (e.key, e.press) {
            (Key::Up, Short | Repeat) => self.set_row(app, (self.row + n - 1) % n),
            (Key::Down, Short | Repeat) => self.set_row(app, (self.row + 1) % n),
            (Key::Digit(d), Short) if d >= 1 && d <= n => {
                self.set_row(app, d - 1);
                let g = Group { row: d - 1, ..self };
                g.open(app, false);
            }
            (Key::Digit(_), Short) => app.toast_r(txtr!("No item"), txt!("with that number")),
            (Key::Menu, Short) => self.open(app, true),
            (Key::Hash, Short) => reset(app, &p[..pl]),
            (Key::Star, Short) => app.do_undo(),
            (Key::Exit, Short) => app.back(),
            _ => {}
        }
    }

    fn knob(self, app: &mut App, d: i32, _: &impl ChannelStore) {
        self.turn(app, d);
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        self.draw(app, lcd, cx);
    }

    fn hints(self, app: &App) -> HintList {
        if app.set_undo.is_some() || app.undo.is_some() {
            crate::hints!("Knob" "Change", "*" "Undo", "BACK" "Back").list() // MENU-22
        } else {
            crate::hints!("Knob" "Change", "OK" "Open", "BACK" "Back").list()
        }
    }
}

/// The value a setting shows, as a hash (MENU-22's undo compares it).
fn shown(app: &App, p: &[u8]) -> u32 {
    let mut b = Buf::<24>::new();
    let _ = wired(app, &Device::default(), p, &mut b);
    Mix::new().h(&b.as_bytes()).get()
}

/// MENU-22: steps the setting back the other way until it shows what it did before the run of changes (a
/// toggle flips back, a list walks back); bounded, so a value that can't come back stops trying.
pub(crate) fn undo_setting(app: &mut App, u: &crate::SetUndo) {
    let p = u.path();
    for _ in 0..64 {
        if shown(app, p) == u.was || !change(app, p, -u.direction()) {
            break;
        }
    }
}

impl Group {
    /// The knob or ◀▶: change the highlighted value, or say why it can't.
    fn turn(self, app: &mut App, d: i32) {
        let (p, pl) = self.path(self.row);
        turn_path(app, &p[..pl], self.items().at(self.row as usize).name(), d);
    }

    /// Row `i` as drawn: its name, the value it shows, the changed-from-default dot and whether it is greyed
    /// (MENU-14: a greyed row not selected shows why instead of its value). The UI readback reads it too (LINK-19).
    pub(crate) fn row(self, app: &App, dev: &Device, store: &impl ChannelStore, i: u8) -> (&'static str, Buf<24>, bool, bool) {
        let e = self.items().at(i as usize);
        let (p, pl) = self.path(i);
        let mut v = Buf::<24>::new();
        let dot = match wired(app, dev, &p[..pl], &mut v) {
            Some(d) => d,
            None => {
                match &p[..pl] {
                    [2, 1] => {
                        let _ = uwrite!(v, "{} channels", store.count());
                    }
                    // SCAN-27 (ferrite#83): the presets there are; the table's "4 presets" was a placeholder
                    [1, 4] => match store.data().presets() {
                        0 => v.set(b"None"),
                        1 => v.set(b"1 preset"),
                        n => {
                            let _ = uwrite!(v, "{} presets", n);
                        }
                    },
                    // MENU-12.1 (ferrite#135): the scan's skips, not the table's "Empty"
                    [1, 5] => match store.data().skips() {
                        0 => v.set(b"Empty"),
                        n => {
                            let _ = uwrite!(v, "{} skipped", n);
                        }
                    },
                    [5, 5] => v.set(b"no callsign"),
                    _ => v.set(e.value().as_bytes()),
                }
                false
            }
        };
        let grey = greyed(app, &p[..pl]);
        if let (Some(why), true) = (grey, i != self.row) {
            v.set(why.as_bytes()); // MENU-14: greyed items say why
        }
        (e.name(), v, dot, grey.is_some())
    }

    /// The help box: the highlighted item's path ("MENU 0 7 1") and help line (or why it is greyed).
    pub(crate) fn help(self, app: &App) -> (Buf<20>, Help) {
        let (p, pl) = self.path(self.row);
        let mut path = Buf::<20>::new();
        path.push(b"MENU 0");
        for x in &p[..pl] {
            let _ = uwrite!(path, " {}", x);
        }
        let h = match greyed(app, &p[..pl]) {
            None if p[..pl] == [5, 7, 1] && !app.full_digi_available() => Help::Why("Full: not in this build"),
            None if p[..pl] == [5, 7, 1] && app.digi_mode() == 2 => {
                if app.full_digi_armed() { Help::Why("Full: armed") }
                else { Help::Why("Full: not armed") }
            }
            Some(why) => Help::Why(why),
            None => Help::Note(kiss_note(app, &p[..pl]).or_else(|| self.items().get(self.row as usize).and_then(|e| e.help()))),
        };
        (path, h)
    }

    fn draw(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        app.new_page(lcd, Mix::new().h(&self.g).h(&self.sub).get());
        for i in 0..self.items().len() {
            let (name, v, dot, grey) = self.row(app, cx.dev, cx.store, i as u8);
            let r = Row { num: Some(i as u8 + 1), name: name.as_bytes(), value: v.as_bytes(), dot, selected: i as u8 == self.row, grey };
            app.menu_row(lcd, i, 23 + 25 * i as i32, 25, &r);
        }
        let (path, help) = self.help(app);
        app.help_note(lcd, 252, 44, help, path.as_bytes());
    }

    /// OK (or its digit) on the highlighted row: its screen, its list, or (OK only) a toggle.
    fn open(self, app: &mut App, ok: bool) {
        let (p, pl) = self.path(self.row);
        open_path(app, &p[..pl], self.items().at(self.row as usize).name(), ok);
    }
}

/// The knob or ◀▶ on setting `p` (named `name` in a toast): change it, or say why it can't. A menu row and a quick
/// page's cell (MENU-34) both turn this way.
pub(crate) fn turn_path(app: &mut App, p: &[u8], name: &str, d: i32) {
    if let Some(why) = greyed(app, p) {
        app.show_toast(name.as_bytes(), why.as_bytes(), false);
    } else {
        // MENU-22: a radio-wide setting changed here offers "* Undo" (the slot's own items keep theirs).
        let was = shown(app, p);
        // Dry TX (TX-48) and volatile CAT control (0 9 2 4) are not saved settings: no undo either.
        if change(app, p, d) && !matches!(p, [1, 1] | [7, 7] | [7, 7, 1] | [7, 7, 2] | [8, 8, 5] | [9, 2, 4] | [9, 2, 5] | [9, 2, 6]) && shown(app, p) != was {
            app.keep_set_undo(p, d, was);
        }
    }
}

/// OK (or its digit) on setting `p`: its screen, its list, or (OK only) a toggle. A menu row and a quick page's
/// cell (MENU-34) both open this way.
pub(crate) fn open_path(app: &mut App, p: &[u8], name: &str, ok: bool) {
    if let Some(why) = greyed(app, p) {
        return app.show_toast(name.as_bytes(), why.as_bytes(), false);
    }
    match p {
        [5, 7, 1] if ok && app.digi_mode() == 2 => {
            if !app.remote_in && app.full_digi_available() {
                super::confirm::ask(app, super::confirm::Ask::FullDigi(app.aprs_cfg().digi));
            }
        }
        [8, 6, 1] => {
            super::setup::callsign(app);
        }
        // OK on Text edits it (16 characters); the knob still picks off, callsign or text.
        [7, 3, 2] if ok && app.set.pon == 2 => {
            app.text = Buf::from(app.set.pon_text.as_bytes());
            app.open(Dest::Text(super::text::TextFor::PowerOn));
        }
        // OK types the clock (GPS-23) or the custom path (APRS-26); the knob still changes 0 6 6's format.
        [6, 6] => {
            app.open(Dest::Sub(6, 6));
            restore_row(app);
        }
        [6, 6, 2] => {}
        [6, 6, 3] if ok => {
            app.text = Buf::new();
            app.open(Dest::Text(super::text::TextFor::Clock));
        }
        [5, 9, 2] => {
            app.text = Buf::from(app.aprs_custom_path());
            app.open(Dest::Text(super::text::TextFor::AprsPath));
        }
        // APRS-50: the comment in the message editor (40 characters, multi-tap or predictive)
        [5, 5, 3] => {
            app.text.clear();
            app.open_screen(crate::Screen::Compose(super::msgs::Compose::comment_edit()));
        }
        // MENU-31: a frequency setting opens the frequency entry box; the knob still steps it.
        [5, 4] => super::entry::open_setting(app, super::entry::FreqSet::Aprs),
        _ => {
            if let Some(d) = nav::menu0(p) {
                app.open(d);
                restore_row(app); // MENU-24: a third-level list on its last item
            } else if ok && !change(app, p, 1) {
                let mut b = Buf::<20>::new();
                b.push(b"MENU 0");
                for x in p {
                    let _ = uwrite!(b, " {}", x);
                }
                app.show_toast(b.as_bytes(), crate::text::load(txt!("setting comes next")).as_bytes(), false);
            }
        }
    }
}

#[cfg(test)]
mod shape_tests {
    use super::*;

    /// MENU-16, MENU-18 (ferrite#470): a row's offset reads and writes its own field: the menu's value is the
    /// field's, a change changes that field alone, and a bool reads back as 0 or 1.
    #[test]
    fn setting_rows_read_and_write_their_own_field() {
        let d = Settings::DEFAULT;
        assert_eq!(row(&[7, 1]).unwrap().get(&d), d.theme);
        assert_eq!(row(&[1, 7, 3]).unwrap().get(&d), d.scan_tx as u8);
        for r in SETTINGS.iter().filter(|r| !matches!(r.kind, Kind::Special)) {
            for v in [1u8, 0, 2] {
                let mut s = Settings::DEFAULT;
                r.set(&mut s, v);
                let want = match r.at {
                    At::Bool(_) => (v != 0) as u8,
                    _ => v,
                };
                assert_eq!(r.get(&s), want, "{:?} set to {v}", r.path());
                r.set(&mut s, r.get(&d));
                assert!(s == d, "{:?}: only its own field changed", r.path());
            }
        }
        let mut s = Settings::DEFAULT;
        row(&[1, 7, 3]).unwrap().set(&mut s, 7);
        assert!(s.scan_tx);
        row(&[7, 1]).unwrap().set(&mut s, 2);
        assert_eq!(s.theme, 2);
        row(&[6, 1]).unwrap().set(&mut s, 0);
        assert_eq!(s.gps, crate::settings::GPS_ORDER[0]);
    }

    /// MENU-32: a group's Advanced row is its last, and opens a list (no deeper levels below it).
    #[test]
    fn advanced_is_the_last_row() {
        for (g, rows) in GROUP_ITEMS.iter().enumerate() {
            let g = g as u8 + 1;
            for (i, e) in rows.iter().enumerate() {
                if e.name() == "Advanced" {
                    assert_eq!(i + 1, rows.len(), "group {g}: Advanced is the last row");
                    assert!(!items(g, i as u8 + 1).is_empty(), "group {g}: Advanced opens a list");
                }
            }
        }
        for g in [1u8, 5, 8, 9] {
            assert_eq!(GROUP_ITEMS[g as usize - 1].iter().last().unwrap().name(), "Advanced", "group {g}");
        }
    }

    /// MENU-3: at most 9 items per list, every list on one screen, and a group's third level is the deepest
    /// (MENU 0 g s i): sub-lists hang only off a group's own rows and have no sub-lists of their own.
    #[test]
    fn menu_shape() {
        for (g, items) in GROUP_ITEMS.iter().enumerate() {
            assert!(!items.is_empty() && items.len() <= 9, "group {} has {} items", g + 1, items.len());
        }
        for ((g, s), items) in SUBS {
            assert!((1..=9).contains(&g) && (1..=9).contains(&s), "sub-list ({g}, {s})");
            assert!(s as usize <= GROUP_ITEMS[g as usize - 1].len(), "({g}, {s}) hangs off a row its group has");
            assert!(!items.is_empty() && items.len() <= 9, "({g}, {s}) has {} items", items.len());
        }
        // SETTINGS: every path is a menu item, once.
        for (i, r) in SETTINGS.iter().enumerate() {
            let p = r.path();
            let list = items(p[0], if p.len() == 3 { p[1] } else { 0 });
            assert!(p.last().is_some_and(|&x| x >= 1 && x as usize <= list.len()), "{p:?} is not a menu item");
            assert!(SETTINGS[..i].iter().all(|q| q.path() != p), "{p:?} twice");
        }
        // Each item is "name|value|help": three parts, a name always.
        for e in GROUP_ITEMS.iter().copied().chain(SUBS.iter().map(|x| x.1)).flatten() {
            assert!(e.0.matches('|').count() == 2 && !e.name().is_empty(), "item {:?}", e.0);
            assert!(e.help().is_some(), "missing help code for {}", e.name());
        }
    }
}

/// The menu lists become NUL-separated string tables read through `ferrite_core::strtab` (Ferrite v0.9.13
/// f038b165, 7e72037d). Every row's name and shown value must read back exactly as it does now: the golden
/// below is every Lodestone menu row, so the conversion cannot drop, rename or reword one.
#[cfg(test)]
mod golden_tests {
    use super::*;

    /// Each row as "name|value", one row per line.
    fn rows(list: Items) -> std::string::String {
        let mut out = std::string::String::new();
        for (i, e) in list.iter().enumerate() {
            if i > 0 {
                out.push('\n');
            }
            out.push_str(e.name());
            out.push('|');
            out.push_str(e.value());
        }
        out
    }

    /// MENU 0 g: the nine groups' rows, in order.
    const GROUPS: [&str; 9] = [
        "Watch|A+B\n\
         Resume|5 s\n\
         Priority check|Every 2 s\n\
         Range presets|4 presets\n\
         Skip list|Empty\n\
         Dual scan|Off\n\
         Advanced|",
        "Browse|\n\
         Add repeater|\n\
         Zones|\n\
         Channel shows|Name\n\
         FM broadcast|",
        "Band scope|60 bars\n\
         Frequency counter|\n\
         HF mode|\n\
         Crossband repeater|\n\
         Tone search|\n\
         Satellites|\n\
         SSTV|",
        "SSTV capture|Auto\n\
         DTMF decode|On\n\
         Popups|On\n\
         Weather alerts|On\n\
         CW practice|\n\
         SSTV watch|Off",
        "Heard|\n\
         Messages|\n\
         APRS mode|Off\n\
         Frequency|144.390\n\
         My station|SSID 9\n\
         Beacon|Off\n\
         Digipeat|Off\n\
         KISS port|Bluetooth\n\
         Advanced|",
        "GPS|Auto\n\
         Position|\n\
         Coordinates|DDM\n\
         Units|Metric\n\
         Time zone|UTC\n\
         Clock|24 h\n\
         Waypoints|\n\
         GPS off during|Never\n\
         Fixed position|None",
        "Theme|Dark\n\
         Layout|Watch\n\
         Display|Bars\n\
         Backlight|15 s\n\
         Sounds|Beep on\n\
         LEDs|RX, TX, heartbeat\n\
         Power saving|Level 1\n\
         Auto power off|Off\n\
         Menu timeout|30 s",
        "Timeout|120 s\n\
         VOX|Off\n\
         Mic gain|8\n\
         End tone|Off\n\
         DTMF|100 ms\n\
         Callsign and ID|Empty\n\
         Busy lockout default|Off\n\
         Advanced|",
        "Keys and lock|Manual lock\n\
         Connections|BT off\n\
         PIN and lock|Off\n\
         Region|Not set\n\
         Squelch|Chip\n\
         SSB patch|\n\
         Setup and reset|\n\
         Advanced|",
    ];

    /// The 22 third-level lists, in [`SUBS`]'s order.
    const SUBS_TEXT: [&str; 23] = [
        "Pause time|1 min\n\
         Direction|Up\n\
         Scan inputs|Off\n\
         Return to|Last hit\n\
         Slot roles|Off\n\
         B Tracking|",
        "Step|100 kHz\n\
         AGC|Auto\n\
         Radio monitor|On\n\
         Sleep timer|Off",
        "Bars|60\n\
         Step|25 kHz\n\
         Sweep speed|10 ms\n\
         Trigger|Off\n\
         Waterfall row|Off\n\
         Open band scope|",
        "SAME|On\n\
         Location codes|None",
        "SSID|7 Handheld\n\
         Symbol|Person\n\
         Comment|Empty\n\
         Position source|GPS\n\
         Fixed position|None\n\
         Ambiguity|Exact\n\
         Format|Uncompressed\n\
         Mic-E status|Off",
        "Mode|Off\n\
         After voice TX|Off\n\
         Power|Low\n\
         Telemetry|Off\n\
         Text rate|All",
        "Digipeat|Off\n\
         Aliases|WIDE1-1\n\
         Wait|0 s\n\
         Max path hops|2\n\
         Viscous|Off",
        "Path|WIDE1-1,WIDE2-1\n\
         Custom path|None\n\
         TX delay|300 ms\n\
         Deviation|Mid\n\
         FX.25 on TX|16 bytes\n\
         Mute speaker|On\n\
         Shared VHF|APRS first\n\
         Decode log|Off\n\
         Auto reply|Off",
        "Clock|24 h, GPS\n\
         Date|--\n\
         Set by hand|",
        "S-meter|Bars\n\
         Power-on text|Callsign\n\
         Boot screen|Logo\n\
         Theme colour|Cyan\n\
         Peak hold|On",
        "Timeout|1 min\n\
         Brightness|7\n\
         On transmit|On\n\
         Wake on|Keys and RX\n\
         Key light|With screen",
        "Key beep|On\n\
         Beep volume|3\n\
         Alert tones|On\n\
         Arrival tone|On\n\
         Message sound|Packet\n\
         Message volume|Max\n\
         RX noise gate|Off",
        "Battery Save|Level 1\n\
         Low Power Mode|Off\n\
         Auto below|20 %",
        "VOX|Off\n\
         Level|5\n\
         Tail|2 s",
        "Radio mic|8\n\
         Speaker mic|9",
        "Dialer|\n\
         Memories|\n\
         Speed|100 ms\n\
         Sidetone|On\n\
         Start delay|300 ms",
        "Callsign|Empty\n\
         CW ID|Off",
        "Subtone level|Normal\n\
         Tail removal|Off\n\
         Phase|55 Hz\n\
         Extend TX|Off\n\
         Dry TX|Off\n\
         TX high-pass|On\n\
         TX pre-emphasis|On\n\
         RX high-pass|On\n\
         RX de-emphasis|On",
        "Auto lock|Off\n\
         Shortcuts|",
        "Bluetooth|Off\n\
         Link status|\n\
         Cable port|Auto\n\
         CAT control|Off\n\
         Remote keys|Off\n\
         Phone PTT|Off",
        "PIN lock|Off\n\
         Channel-only mode|Off\n\
         Change PIN|None",
        "Run setup again|\n\
         Reset|",
        "Advanced squelch|\n\
         Calibration|\n\
         MCU clock|Dynamic",
    ];

    #[test]
    fn every_menu_row_text_is_unchanged() {
        for (g, want) in GROUPS.iter().enumerate() {
            assert_eq!(rows(GROUP_ITEMS[g]), *want, "MENU 0 {}", g + 1);
        }
        for (i, (p, list)) in SUBS.iter().enumerate() {
            let mut want = std::string::String::from(SUBS_TEXT[i]);
            if *p == (9, 8) && cfg!(feature = "bench") {
                want.push_str("\nCable log|Off");
            }
            assert_eq!(rows(*list), want, "MENU 0 {} {}", p.0, p.1);
        }
    }
}
