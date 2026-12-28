# The shared channel file

One written format for a radio's channels, so a page or a tool for either radio reads the same file. The rules are
in [`channels.mjs`](channels.mjs); this is the written form and the reasons for it.

## The file

A JSON object, UTF-8, two-space indent and a trailing newline:

```json
{
  "format": "radio-channels",
  "version": 1,
  "zones": [
    { "name": "Home", "members": ["c1", "c2"] }
  ],
  "channels": [
    {
      "id": "c1",
      "name": "Made Up A",
      "rxHz": 146940000,
      "txHz": 146340000,
      "mode": "NFM",
      "rxTone": null,
      "txTone": null,
      "power": "high",
      "scan": true,
      "squelch": 1,
      "digital": null,
      "extra": null
    }
  ]
}
```

## Fields

| Field | Meaning |
|---|---|
| `format` | Always `radio-channels`. A file with another value is refused. |
| `version` | `1`. An unknown version is refused, not guessed at. |
| `zones` | A list of `{name, members}`. A member that is not a channel id is refused. |
| `channels` | The channel list. |
| `id` | A string, unique in the file. A duplicate is refused with the id named. |
| `name` | A string. A radio may limit its length; the limit is passed in, not fixed here. |
| `rxHz` | Receive frequency in whole hertz. |
| `txHz` | Transmit frequency in whole hertz, or `null` for receive only. |
| `mode` | One of `FM`, `NFM`, `AM`, `WFM`, `USB`, `LSB`, `CW`, `DMR`, `P25`, `NXDN48`, `NXDN96`, `YSF`, `M17`, `DSTAR`. |
| `rxTone`, `txTone` | `null`, or `{"type":"ctcss","tenthsHz":1230}`, or `{"type":"dcs","code":"047","inverted":false}`. The DCS code is three octal digits kept as text so a leading zero survives. |
| `power` | `radio`, `low`, `mid` or `high`. A CHIRP CSV row with another value, such as `5.0W`, reads as `radio` with the text kept in `extra.chirpPower`, because which level it means depends on the radio; it is written back while the power stays `radio`. No unknown value is guessed into a level. |
| `scan` | `true` or `false`: the channel is in the scan. |
| `squelch` | A whole number. |
| `digital` | `null`, or `{colorCode, slot, talkGroup, group}` for a digital mode. Its contents are the radio's own and are **not checked**: each radio fills it differently and `check` only requires the object shape it is given, so treat these fields as carried through untouched. |
| `extra` | Kept exactly as read. Each radio's own fields go here and are never rewritten. |

## Limits

`check(file, limits)` returns a list of `{channel, field, message}` and writes nothing. `limits` is a radio's own:
`maxName` (characters), `maxNameBytes` (UTF-8 bytes; `0` means no byte limit), `maxChannels`, `maxZones`, `modes`
(a list, or `null` for every mode) and `bands` (the transmit ranges it has). The defaults allow no transmit band, so
a caller must supply one. A radio whose name field is a fixed number of bytes sets both limits, because a name can
fit the character count and still overflow the bytes: `Café Zürich 12` is 14 characters and 16 bytes.

`txAllowed(hz, bands)` is whether a frequency is inside any band, edges included. An empty or missing list allows
nothing. `US_2M_70CM` is 144 to 148 MHz and 420 to 450 MHz.

`lockTx(file, bands)` sets `txHz` to `null` on every channel outside the bands and returns one message for each,
naming the channel. It changes the file in place.

## Refusals

An unknown `format` or `version`, a duplicate `id`, a missing name, a frequency that is not a whole hertz, a mode or
power outside the list, a zone member that is not a channel, and a channel or zone count over the limit are all
refused. `parse(text)` throws with every problem named as `channel.field: message`; `check(file, limits)` returns the
same list without throwing.

Nothing is rounded, shortened or dropped silently. A frequency from CHIRP's `"146.520000"` is read with whole
numbers, so it is exactly 146520000 and never 146519999.9999.

## CHIRP CSV

`fromChirpCsv(text)` and `toChirpCsv(file)` read and write CHIRP's columns, as CHIRP defines them:

- `Frequency` is the receive in MHz. `Duplex` is blank (simplex: the transmit is the receive and `Offset` is
  ignored), `-` or `+` (the transmit is the receive minus or plus `Offset`), `split` (`Offset` is the absolute
  transmit frequency, so a blank there is refused rather than read as simplex) or `off` (transmit inhibited, so `txHz` is null).
- `Tone` is blank (no tone), `Tone` (a CTCSS to send; `rToneFreq`), `TSQL` (one CTCSS both ways; `cToneFreq`),
  `DTCS` (a DCS code both ways) or `Cross` (one side only, or the two sides differ, and `CrossMode` says which way).
  `rToneFreq` is the tone to send and `cToneFreq` the tone to squelch on, in tenths of Hz as a decimal (`123.0` is
  1230). A one-sided tone is always a `Cross` row: `Tone->` to send it, `->Tone` to receive it, so nothing reads a
  receive-only channel back as one that transmits. A `TSQL` row carries its tone in `cToneFreq`, and the writer puts
  that same tone in both columns rather than leaving CHIRP's `88.5` behind. A `TSQL` row's `cToneFreq` is the tone
  **both ways** and `rToneFreq` is ignored, so `88.5` there is a real CTCSS frequency; an empty `cToneFreq` is
  refused.
- `DtcsCode` is the three octal digits and `RxDtcsCode` the receive code for a `Cross` row. `DtcsPolarity` is two
  letters, the transmit first: `N` normal, `R` reversed. `CrossMode` is `Tone->Tone`, `Tone->`, `->Tone`, `DTCS->`,
  `->DTCS`, `Tone->DTCS`, `DTCS->Tone` or `DTCS->DTCS`, the left side the transmit and the right the receive.
- `Mode` maps to the file's modes. `DN` is CHIRP's name for YSF's DN (V/D) mode, which this format has no mode for,
  so it is refused rather than written as DMR. An unknown `Mode`, `Duplex`, `Tone`, `CrossMode` or `Skip` value is
  refused with the row named.
- A frequency with more than six decimals is read only when the extra digits are zero; a tone with more than one is
  read only when the extra digit is zero.
- The writer emits Windows line ends, a blank `Duplex` for simplex, `split` with the transmit in `Offset` when the
  two are more than 70 MHz apart (CHIRP's own rule), and a `Cross` row whenever the two tones differ.
- Quoted commas, Windows line ends and a byte order mark are read.

## Who may use it

MIT. See [the license](../LICENSE). The tests use invented channels only; no real callsign, repeater or host.
