// The Lodestone web channel adapter: dump lines to and from the shared channel file.
//
// The radio's `dump` prints, and `load` accepts, `ch` and `zone` lines (the writer is `ch_line`
// and the reader is `field` in crates/ferrite-app/src/term/cmd.rs). This module converts those
// lines to and from the shared `radio-channels` file in third_party/radio-shared/channels.mjs,
// so the web page and the radio read the same channels. Plain JavaScript, no packages, no
// network, no radio, so Node can test it: `node --test web/channels/*.test.mjs`.
//
// Round trip: fromDump reads a dump's `ch` and `zone` lines; toLines writes them back byte for
// byte. Fields the shared file has no room for (step, squelch words beyond its number, flags,
// positions, zone tuning) travel in `extra.lodestone` and are written back unchanged. Comments,
// `set`, `preset`, `home` and `end` lines do not travel: the page uploads channels only.
//
// Digital modes (DMR, P25, NXDN, YSF, M17, D-STAR) are left out of the written lines, but only
// with one message per channel naming it: this radio has no digital voice. Transmit follows the
// US amateur bands and CW-only exclusions of tools/lodestone/chirp-convert.py: a channel whose
// ends sit in different US bands is left out with a message, and shared lockTx turns a transmit
// outside the allowed bands (including 144.0 to 144.1 MHz) receive-only, also with a message.
import {
  FORMAT,
  VERSION,
  check,
  lockTx,
} from "../../third_party/radio-shared/channels/channels.mjs";

// The radio's analog modes, in the order crates/ferrite-app/src/slot.rs lists them. NAM has no
// room in the shared file, so it travels as AM with extra.lodestone.mode set, and is written
// back as NAM.
const ANALOG = ["FM", "NFM", "AM", "USB", "LSB", "CW", "WFM", "NAM"];

// US amateur bands (FCC Part 97), copied exactly from tools/lodestone/chirp-convert.py in integer
// 10 Hz with both edges in. A converted channel needs its receive and transmit in the same one.
// Exported so the test can compare them with the converter's own lists (L1).
export const US_BANDS = [
  [180000, 200000], [350000, 400000], [700000, 730000],
  [1010000, 1015000], [1400000, 1435000], [1806800, 1816800], [2100000, 2145000],
  [2489000, 2499000], [2800000, 2970000], [5000000, 5400000], [14400000, 14800000],
  [22200000, 22500000], [42000000, 45000000], [90200000, 92800000], [124000000, 130000000],
];

// US sub-bands where FM has no privilege (CW only), copied exactly from the same converter in
// the same units. The check below keeps the converter's half-open edges.
export const CW_ONLY = [[5000000, 5010000], [14400000, 14410000]];

function bandOf(f10) {
  for (let i = 0; i < US_BANDS.length; i++) {
    if (US_BANDS[i][0] <= f10 && f10 <= US_BANDS[i][1]) return i;
  }
  return null;
}

// The US bands in whole hertz with the CW-only corners carved out, for shared lockTx: a
// transmit there goes receive-only instead of being written where the radio would refuse it.
function carvedBands() {
  const out = [];
  for (const [lo10, hi10] of US_BANDS) {
    let parts = [[lo10 * 10, hi10 * 10]];
    for (const [clo10, chi10] of CW_ONLY) {
      const clo = clo10 * 10, chi = chi10 * 10;
      parts = parts.flatMap(([lo, hi]) =>
        chi <= lo || clo > hi ? [[lo, hi]] : [[lo, clo - 1], [chi, hi]].filter(([a, b]) => a <= b));
    }
    for (const [lowHz, highHz] of parts) out.push({ lowHz, highHz });
  }
  return out;
}

/// This radio's own limits for the shared checker: 16-byte names, 4,000 channels, the 8 analog
/// modes, and the carved US bands for transmit.
export const LIMITS = {
  format: FORMAT,
  version: VERSION,
  maxName: 16,
  maxNameBytes: 16,
  maxChannels: 4000,
  maxZones: 512,
  modes: ANALOG.filter((m) => m !== "NAM"),
  bands: carvedBands(),
};

// ---------------------------------------------------------------------------
// Words
// ---------------------------------------------------------------------------

const encoder = new TextEncoder();

function bytes(s) {
  return encoder.encode(s).length;
}

// Control characters are never written to a line: a name or kept word carrying one is refused.
// Kept words also carry no space and no quote, so one word stays one word on the terminal.
const CONTROL = /[\x00-\x1f\x7f\u2028\u2029]/;

function cleanName(name, what) {
  if (CONTROL.test(name)) throw new Error(`${what}: the name holds a control character`);
}

function cleanWord(word, what) {
  if (CONTROL.test(word)) throw new Error(`${what}: ${word} holds a control character`);
  if (word.includes(" ") || word.includes("\t")) throw new Error(`${what}: ${word} holds a space`);
  if (word.includes('"')) throw new Error(`${what}: ${word} holds a quote`);
}

// Every key the terminal's channel reader knows (crates/ferrite-app/src/term/cmd.rs FIELDS),
// lowercased, plus the line kinds: no word smuggled in through extra.unknown may use one, or it
// would undo the line written before it.
const KNOWN_KEYS = new Set([
  "name", "rx", "offset", "mode", "bw", "tone", "rxtone", "txtone", "power", "zone", "step",
  "squelch", "busy", "reverse", "skip", "aprs", "rxonly", "tx", "hidden", "priority", "endtone",
  "tail", "imported",
  "ch", "zone", "preset", "set", "home", "end",
]);

// The radio's step, end-tone and tail words (crates/ferrite-app/src/slot.rs STEPS without spaces,
// term/cmd.rs END_WORDS and TAIL_WORDS), and its zone keys (term/cmd.rs ZONE_KEYS).
const STEP_WORDS = new Set([
  "10Hz", "50Hz", "100Hz", "500Hz", "1kHz", "2.5kHz", "5kHz", "6.25kHz", "8.33kHz", "10kHz",
  "12.5kHz", "25kHz", "50kHz", "100kHz",
]);
const END_WORDS = new Set(["global", "off", "beep", "up", "down", "chirp", "quindar"]);
const TAIL_WORDS = new Set(["global", "off", "on"]);
const ZONE_KEYS = new Set(["scan", "shown", "distance", "resume", "dwell", "pri1", "pri2"]);

// A kept offset or tx word against the terminal's grammar: offset=simplex, a signed MHz below 100
// with 10 Hz exactness, or offset=split; tx= a frequency in 10 Hz steps.
function checkOffsetWord(word, what) {
  const m = /^offset=(.*)$/.exec(word);
  if (!m) throw new Error(`${what}: ${word} is not an offset word`);
  if (/^split$/i.test(m[1])) return;
  const o = parseOffset(m[1], what);
  void o;
}

function checkTxWord(word, what) {
  const m = /^tx=(.*)$/.exec(word);
  if (!m || freq10(m[1]) === null) throw new Error(`${what}: ${word} is not a transmit frequency in 10 Hz steps`);
}

// A kept position against the terminal's pos grammar: none, lat,lon in degrees within range, or
// a 4 or 6 character Maidenhead square.
function checkPosWord(word, what) {
  if (/^none$/i.test(word)) return;
  const deg = /^(-?\d{1,3}(?:\.\d{1,7})?),(-?\d{1,3}(?:\.\d{1,7})?)$/.exec(word);
  if (deg) {
    const lat = Math.abs(parseFloat(deg[1]));
    const lon = Math.abs(parseFloat(deg[2]));
    if (lat <= 90 && lon <= 180) return;
  }
  if (/^[A-Ra-r]{2}[0-9]{2}(?:[A-Xa-x]{2})?$/.test(word)) return;
  throw new Error(`${what}: ${word} is not lat,lon in degrees, a grid square, or none`);
}

function checkOnOffWord(word, what) {
  if (!/^(on|off)$/i.test(word)) throw new Error(`${what}: ${word} is not on or off`);
}

// A kept zone word: one of the terminal's zone keys, with a value in its grammar.
function checkZoneWord(word, what) {
  const eq = word.indexOf("=");
  if (eq < 0) throw new Error(`${what}: ${word} needs a value`);
  const key = word.slice(0, eq).toLowerCase();
  const val = word.slice(eq + 1);
  if (!ZONE_KEYS.has(key)) throw new Error(`${what}: zone has no field ${key}`);
  if (key === "scan" || key === "shown" || key === "distance") {
    checkOnOffWord(val, what);
  } else if (key === "resume") {
    if (!/^(radio|global|carrier|stop)$/i.test(val) && !secs(val, 10)) {
      throw new Error(`${what}: resume ${val} is not radio, 1s to 10s, carrier or stop`);
    }
  } else if (key === "dwell") {
    if (!/^radio$/i.test(val) && !secs(val, 254)) {
      throw new Error(`${what}: dwell ${val} is not radio, or 1s to 254s`);
    }
  } else if (!/^(none|[1-9][0-9]{0,4})$/i.test(val) || (val.toLowerCase() !== "none" && parseInt(val, 10) > 4000)) {
    throw new Error(`${what}: ${key} ${val} is not none, or a channel number from 1 to 4000`);
  }
}

// crates/ferrite-app/src/term/cmd.rs secs(): a plain number with an optional s, 1..max.
function secs(val, max) {
  const m = /^([1-9][0-9]*)s?$/i.exec(val);
  return m !== null && parseInt(m[1], 10) <= max;
}

// MHz text to integer 10 Hz units, exact: the converter's rule. A sixth decimal is allowed only
// when it is zero; anything finer is null, so a frequency off the 10 Hz grid is refused, never
// rounded.
function freq10(text) {
  const t = String(text ?? "").trim();
  if (!/^[0-9]+(\.[0-9]+)?$/.test(t)) return null;
  const [whole, frac = ""] = t.split(".");
  if (frac.length > 5 && /[1-9]/.test(frac.slice(5))) return null;
  return parseInt(whole, 10) * 100000 + parseInt(frac.slice(0, 5).padEnd(5, "0"), 10);
}

// Integer 10 Hz units to "146.52000": MHz with five decimals, as the channel list shows it.
function mhz5(f10) {
  return `${Math.floor(f10 / 100000)}.${String(f10 % 100000).padStart(5, "0")}`;
}

// A terminal tone word to a shared tone, or null for off. CTCSS is 60.0 to 260.0 Hz exact to the
// tenth; DCS is D plus three octal digits with N or I, the N allowed off as the terminal reads it.
function parseTone(word, what) {
  const w = String(word ?? "");
  if (/^(off|none)$/i.test(w)) return null;
  const m = /^[dD]([0-7]{3})([nNiI])?$/.exec(w);
  if (m) return { type: "dcs", code: m[1], inverted: (m[2] ?? "n").toLowerCase() === "i" };
  const t = w.replace(/^[tT]/, "");
  if (!/^[0-9]+(\.[0-9]+)?$/.test(t)) throw new Error(`${what}: ${word} is not off, a CTCSS tone (100.0) or a DCS code (D023N)`);
  const [whole, frac = ""] = t.split(".");
  if (frac.length > 1 && /[1-9]/.test(frac.slice(1))) throw new Error(`${what}: ${word} is finer than a tenth of a hertz`);
  const tenths = parseInt(whole, 10) * 10 + parseInt(frac.slice(0, 1).padEnd(1, "0"), 10);
  if (tenths < 600 || tenths > 2600) throw new Error(`${what}: ${tenths / 10} Hz is outside 60.0 to 260.0 Hz`);
  return { type: "ctcss", tenthsHz: tenths };
}

// A shared tone to its terminal word: "off", "100.0", "D023N".
function toneWord(t) {
  if (t === null || t === undefined) return "off";
  if (t.type === "ctcss") return `${Math.floor(t.tenthsHz / 10)}.${t.tenthsHz % 10}`;
  return `D${t.code}${t.inverted ? "I" : "N"}`;
}

function sameTone(a, b) {
  if (a === null || a === undefined) return b === null || b === undefined;
  if (b === null || b === undefined) return false;
  if (a.type !== b.type) return false;
  return a.type === "ctcss" ? a.tenthsHz === b.tenthsHz : a.code === b.code && !!a.inverted === !!b.inverted;
}

// A name between quotes, with `"` and `\` escaped, as the terminal writes it.
function quoteName(name) {
  return `"${name.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
}

// One dump line to words: bare words and quoted names with the terminal's two escapes. Anything
// else after a backslash is refused: the radio never writes it.
function tokenize(line) {
  const toks = [];
  let i = 0;
  while (i < line.length) {
    while (line[i] === " " || line[i] === "\t") i++;
    if (i >= line.length) break;
    if (line[i] === '"') {
      let s = "";
      let j = i + 1;
      let closed = false;
      while (j < line.length) {
        if (line[j] === "\\" && j + 1 < line.length && (line[j + 1] === '"' || line[j + 1] === "\\")) {
          s += line[j + 1];
          j += 2;
        } else if (line[j] === '"') {
          closed = true;
          j++;
          break;
        } else if (line[j] === "\\") {
          throw new Error(`bad escape in ${line}`);
        } else {
          s += line[j];
          j++;
        }
      }
      if (!closed) throw new Error(`unterminated name in ${line}`);
      toks.push({ text: s, quoted: true });
      i = j;
    } else {
      let j = i;
      while (j < line.length && line[j] !== " " && line[j] !== "\t") j++;
      toks.push({ text: line.slice(i, j), quoted: false });
      i = j;
    }
  }
  return toks;
}

// ---------------------------------------------------------------------------
// Dump to file
// ---------------------------------------------------------------------------

function checkNum(text, what, max, line) {
  const n = /^[0-9]+$/.test(text) ? parseInt(text, 10) : NaN;
  if (!Number.isInteger(n) || n < 1 || n > max) throw new Error(`${what} in ${line}`);
  return n;
}

// An on or off word to a boolean, bare meaning on, as the terminal's flags read it.
function onOff(word, what, line) {
  if (word === null) return true;
  if (/^on$/i.test(word)) return true;
  if (/^off$/i.test(word)) return false;
  throw new Error(`${what} in ${line}: on or off`);
}

function parseOffset(word, line) {
  if (/^(simplex|0)$/i.test(word)) return 0;
  const m = /^([+-]?)([0-9]+(\.[0-9]+)?)$/.exec(word);
  if (!m) throw new Error(`offset in ${line}: simplex, or MHz with a sign, e.g. +5 or -0.6`);
  const f = freq10(m[2]);
  if (f === null || f >= 10000000) throw new Error(`offset in ${line}: simplex, or MHz with a sign, e.g. +5 or -0.6`);
  return m[1] === "-" ? -f : f;
}

// One `ch` line to a shared channel. Words the file has no field for keep their raw text in
// extra.lodestone, in line order, and toLines writes them back unchanged.
function parseCh(line) {
  const toks = tokenize(line);
  if (toks.length < 4 || toks[1].quoted || toks[3].quoted) throw new Error(`not a channel line: ${line}`);
  const number = checkNum(toks[1].text, "a channel number from 1 to 4000", 4000, line);
  const name = toks[2].text;
  cleanName(name, `ch ${number}`);
  if (bytes(name) > LIMITS.maxNameBytes) throw new Error(`ch ${number}: the name is ${bytes(name)} bytes, the limit is ${LIMITS.maxNameBytes} bytes`);
  const rx10 = freq10(toks[3].text);
  if (rx10 === null) throw new Error(`ch ${number}: ${toks[3].text} is not a frequency in 10 Hz steps`);
  const c = {
    id: `c${number}`,
    name,
    rxHz: rx10 * 10,
    txHz: rx10 * 10,
    mode: "NFM",
    rxTone: null,
    txTone: null,
    power: "radio",
    scan: true,
    squelch: 4,
    digital: null,
    extra: null,
  };
  const keep = { number };
  let offset10 = 0;
  let offsetRaw = null;
  let split = false;
  let tx10 = null;
  let txRaw = null;
  let scanState = 0;
  let zone = null;
  for (const t of toks.slice(4)) {
    const eq = t.text.indexOf("=");
    const key = (eq < 0 ? t.text : t.text.slice(0, eq)).toLowerCase();
    const val = eq < 0 ? null : t.text.slice(eq + 1);
    const need = () => {
      if (val === null) throw new Error(`ch ${number}: ${key} needs a value, e.g. ${key}=...`);
      return val;
    };
    switch (key) {
      case "offset":
        offsetRaw = t.text;
        cleanWord(offsetRaw, `ch ${number} offset`);
        if (/^split$/i.test(need())) {
          if (!split) {
            split = true;
            offset10 = 0;
          }
        } else {
          offset10 = parseOffset(val, line);
          split = false;
        }
        break;
      case "tx":
        split = true;
        txRaw = t.text;
        cleanWord(txRaw, `ch ${number} tx`);
        tx10 = freq10(need());
        if (tx10 === null) throw new Error(`ch ${number}: tx ${val} is not a frequency in 10 Hz steps`);
        break;
      case "mode": {
        const at = ANALOG.findIndex((m) => m.toLowerCase() === need().toLowerCase());
        if (at < 0) throw new Error(`ch ${number}: mode ${val} is not one of ${ANALOG.join(", ")}`);
        if (ANALOG[at] === "NAM") {
          c.mode = "AM";
          keep.mode = "NAM";
        } else {
          c.mode = ANALOG[at];
        }
        break;
      }
      case "bw": {
        // Older dumps only: FM and NFM follow the word, AM stays AM. Never written back.
        const narrow = /^(narrow|1)$/i.test(need());
        if (!/^(wide|narrow|0|1)$/i.test(val)) throw new Error(`ch ${number}: bw ${val} is not wide or narrow`);
        if (c.mode === "FM" || c.mode === "NFM") c.mode = narrow ? "NFM" : "FM";
        break;
      }
      case "tone": {
        const tone = parseTone(need(), `ch ${number} tone`);
        c.txTone = tone;
        c.rxTone = tone;
        break;
      }
      case "rxtone":
        c.rxTone = parseTone(need(), `ch ${number} rxtone`);
        break;
      case "txtone":
        c.txTone = parseTone(need(), `ch ${number} txtone`);
        break;
      case "power": {
        const at = ["low", "mid", "high"].findIndex((p) => p === need().toLowerCase());
        if (at < 0) throw new Error(`ch ${number}: power ${val} is not low, mid or high`);
        c.power = ["low", "mid", "high"][at];
        break;
      }
      case "zone":
        zone = /^none$/i.test(need()) ? null : checkNum(val, `zone (1 to 512, or none)`, 512, line);
        break;
      case "squelch":
        if (/^global$/i.test(need())) {
          c.squelch = 10;
        } else if (/^[0-9]$/.test(val)) {
          c.squelch = parseInt(val, 10);
        } else {
          throw new Error(`ch ${number}: squelch ${val} is not global, or 0 to 9`);
        }
        break;
      case "busy":
        // The terminal needs a value here: a bare busy is refused, as on the radio.
        keep.busy = "on";
        if (!onOff(need(), `ch ${number} busy`, line)) delete keep.busy;
        break;
      case "endtone":
        keep.endtone = need();
        cleanWord(keep.endtone, `ch ${number} endtone`);
        break;
      case "tail":
        keep.tail = need();
        cleanWord(keep.tail, `ch ${number} tail`);
        break;
      case "step":
        keep.step = need();
        cleanWord(keep.step, `ch ${number} step`);
        break;
      case "pos":
        keep.pos = need();
        cleanWord(keep.pos, `ch ${number} pos`);
        break;
      case "reverse":
        if (onOff(val, `ch ${number} reverse`, line)) keep.reverse = true;
        break;
      case "aprs":
        if (onOff(val, `ch ${number} aprs`, line)) keep.aprs = true;
        break;
      case "hidden":
        if (onOff(val, `ch ${number} hidden`, line)) keep.hidden = true;
        break;
      case "imported":
        if (onOff(val, `ch ${number} imported`, line)) keep.imported = true;
        break;
      case "skip":
        if (onOff(val, `ch ${number} skip`, line)) scanState = 1;
        else if (scanState === 1) scanState = 0;
        break;
      case "priority":
        if (onOff(val, `ch ${number} priority`, line)) scanState = 2;
        else if (scanState === 2) scanState = 0;
        break;
      case "rxonly":
        if (onOff(val, `ch ${number} rxonly`, line)) c.txHz = null;
        break;
      default:
        cleanWord(t.text, `ch ${number}`);
        keep.unknown = keep.unknown ?? [];
        keep.unknown.push(t.text);
        break;
    }
  }
  if (c.txHz !== null) {
    if (split) {
      if (tx10 === null) throw new Error(`ch ${number}: offset=split needs a transmit frequency in tx=`);
      keep.split = true;
      c.txHz = tx10 * 10;
    } else {
      c.txHz = (rx10 + offset10) * 10;
      if (c.txHz <= 0) throw new Error(`ch ${number}: the shift puts the transmit below zero`);
    }
  } else {
    // Receive-only: the offset words carry no transmit, but they are kept so the line reads back.
    if (offsetRaw !== null) keep.offset = offsetRaw;
    if (txRaw !== null) keep.tx = txRaw;
  }
  if (scanState === 1) c.scan = false;
  else if (scanState === 2) keep.priority = true;
  c.extra = { lodestone: keep };
  return { channel: c, zone };
}

// One `zone` line to a shared zone. Every word after the name is kept raw and in line order,
// and toLines writes them back the same way.
function parseZone(line) {
  const toks = tokenize(line);
  if (toks.length < 3 || toks[1].quoted || !toks[2].quoted) throw new Error(`not a zone line: ${line}`);
  const number = checkNum(toks[1].text, "a zone number from 1 to 512", 512, line);
  cleanName(toks[2].text, `zone ${number}`);
  if (bytes(toks[2].text) > 16) throw new Error(`zone ${number}: the name is ${bytes(toks[2].text)} bytes, the limit is 16 bytes`);
  const words = toks.slice(3).map((t) => t.text);
  for (const w of words) {
    cleanWord(w, `zone ${number}`);
    checkZoneWord(w, `zone ${number}`);
  }
  return {
    zone: { name: toks[2].text, members: [], extra: { lodestone: { number, words } } },
    number,
  };
}

/// A dump's `ch` and `zone` lines to a shared channel file. Comments, blank lines, `end`, `set`,
/// `preset` and `home` lines do not travel. Anything malformed throws with the line named.
export function fromDump(text) {
  const zones = [];
  const channels = [];
  const zoneByNumber = new Map();
  const seenChannels = new Set();
  const pending = [];
  for (const raw of String(text ?? "").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#") || line === "end") continue;
    const kind = line.split(/\s+/, 1)[0].toLowerCase();
    if (kind === "zone") {
      const { zone, number } = parseZone(line);
      if (zoneByNumber.has(number)) throw new Error(`zone ${number} is defined twice`);
      zoneByNumber.set(number, zone);
      zones.push(zone);
    } else if (kind === "ch") {
      const { channel, zone } = parseCh(line);
      const n = channel.extra.lodestone.number;
      if (seenChannels.has(n)) throw new Error(`ch ${n} is defined twice`);
      seenChannels.add(n);
      channels.push(channel);
      pending.push({ channel, zone });
    } else if (kind !== "set" && kind !== "preset" && kind !== "home") {
      throw new Error(`not a dump line: ${line}`);
    }
  }
  for (const { channel, zone } of pending) {
    if (zone === null) continue;
    const z = zoneByNumber.get(zone);
    if (!z) throw new Error(`${channel.id}: zone ${zone} has no zone line`);
    z.members.push(channel.id);
  }
  return { format: FORMAT, version: VERSION, zones, channels };
}

// ---------------------------------------------------------------------------
// File to lines
// ---------------------------------------------------------------------------

function extraOf(c) {
  return (c.extra !== null && typeof c.extra === "object" && c.extra.lodestone !== null &&
    typeof c.extra.lodestone === "object" ? c.extra.lodestone : {});
}

function checkToneValue(t, what, id) {
  if (t === null || t === undefined) return;
  if (t.type === "ctcss") {
    if (!Number.isInteger(t.tenthsHz) || t.tenthsHz < 600 || t.tenthsHz > 2600) {
      throw new Error(`${id}: ${what} ${t.tenthsHz} is outside 60.0 to 260.0 Hz`);
    }
  } else if (t.type !== "dcs" || typeof t.code !== "string") {
    throw new Error(`${id}: ${what} is not a tone`);
  }
}

// Channel and zone numbers: every kept number is reserved first, so a new entry never pushes a
// dump's channel off its number and `load` never overwrites the wrong slot. A kept number above
// the radio's own count, below 1, or used twice is refused, not written. The rest take the first
// free number in file order.
function assignNumbers(channels, zones) {
  const takenCh = new Set();
  const takenZone = new Set();
  const chNum = new Map();
  const zoneNum = new Map();
  for (const c of channels) {
    const n = extraOf(c).number;
    if (n !== undefined) {
      if (!Number.isInteger(n) || n < 1 || n > 4000) {
        throw new Error(`${c.id ?? "-"}: kept channel number ${n} is not 1 to 4000`);
      }
      if (takenCh.has(n)) throw new Error(`${c.id ?? "-"}: channel number ${n} is used twice`);
      takenCh.add(n);
      chNum.set(c.id, n);
    }
  }
  for (const z of zones) {
    const keep = (z.extra !== null && typeof z.extra === "object" && z.extra.lodestone !== null &&
      typeof z.extra.lodestone === "object" ? z.extra.lodestone : {});
    const n = keep.number;
    if (n !== undefined) {
      if (!Number.isInteger(n) || n < 1 || n > 512) {
        throw new Error(`zone ${z.name ?? "-"}: kept zone number ${n} is not 1 to 512`);
      }
      if (takenZone.has(n)) throw new Error(`zone ${z.name ?? "-"}: zone number ${n} is used twice`);
      takenZone.add(n);
      zoneNum.set(z, n);
    }
  }
  let chNext = 1;
  for (const c of channels) {
    if (chNum.has(c.id)) continue;
    while (takenCh.has(chNext)) chNext++;
    takenCh.add(chNext);
    chNum.set(c.id, chNext++);
  }
  let zoneNext = 1;
  for (const z of zones) {
    if (zoneNum.has(z)) continue;
    while (takenZone.has(zoneNext)) zoneNext++;
    takenZone.add(zoneNext);
    zoneNum.set(z, zoneNext++);
  }
  return { chNum, zoneNum };
}

/// A shared channel file to the terminal lines `load` accepts: `ch` lines in file order, then
/// `zone` lines in file order. Digital modes and channels straddling two US bands are left out,
/// each with one message naming the channel in `skipped`. Channels whose transmit falls outside
/// the carved bands go receive-only through shared lockTx, each named in `locked`. Anything the
/// shared checker or this radio's own limits refuse throws with the channel named.
export function toLines(file) {
  const skipped = [];
  const channels = [];
  for (const c of (file !== null && typeof file === "object" && Array.isArray(file.channels) ? file.channels : [])) {
    if (!ANALOG.includes(c.mode)) {
      skipped.push(`${c.id}: mode ${c.mode}: this radio has no digital voice, left out`);
      continue;
    }
    const cp = structuredClone(c);
    if (cp.mode === "NAM") {
      cp.mode = "AM";
      cp.extra = cp.extra !== null && typeof cp.extra === "object" ? cp.extra : {};
      cp.extra.lodestone = cp.extra.lodestone !== null && typeof cp.extra.lodestone === "object" ? cp.extra.lodestone : {};
      cp.extra.lodestone.mode = "NAM";
    }
    if (cp.mode === undefined) cp.mode = "NFM";
    if (cp.power === undefined) cp.power = "radio";
    if (cp.scan === undefined) cp.scan = true;
    if (cp.squelch === undefined) cp.squelch = 4;
    channels.push(cp);
  }
  const zones = Array.isArray(file.zones) ? file.zones : [];
  const analogIds = new Set(channels.map((c) => c.id));
  const zonesForCheck = zones.map((z) => ({
    ...z,
    members: (Array.isArray(z.members) ? z.members : []).filter((m) => analogIds.has(m)),
  }));
  const problems = check({ format: file.format, version: file.version, zones: zonesForCheck, channels }, LIMITS);
  if (problems.length) {
    throw new Error(problems.map((p) => `${p.channel}.${p.field}: ${p.message}`).join("\n"));
  }
  const { chNum, zoneNum } = assignNumbers(channels, zones);
  const memberZone = new Map();
  for (const z of zones) {
    for (const m of (Array.isArray(z.members) ? z.members : [])) {
      if (!memberZone.has(m)) memberZone.set(m, z);
    }
  }
  const lines = [];
  const lockedEarly = [];
  for (const c of channels) {
    const at = c.id ?? "-";
    if (typeof c.name !== "string" || bytes(c.name) > LIMITS.maxNameBytes) {
      throw new Error(`${at}: the name is not within ${LIMITS.maxNameBytes} bytes`);
    }
    if (!Number.isInteger(c.rxHz) || c.rxHz <= 0 || c.rxHz % 10 !== 0) {
      throw new Error(`${at}: rxHz ${c.rxHz} is not a frequency in 10 Hz steps`);
    }
    if (c.txHz !== null && (!Number.isInteger(c.txHz) || c.txHz <= 0 || c.txHz % 10 !== 0)) {
      throw new Error(`${at}: txHz ${c.txHz} is not a frequency in 10 Hz steps`);
    }
    if (c.squelch !== undefined && !(Number.isInteger(c.squelch) && ((c.squelch >= 0 && c.squelch <= 9) || c.squelch === 10))) {
      throw new Error(`${at}: squelch ${c.squelch} is not global, or 0 to 9`);
    }
    checkToneValue(c.rxTone, "rxTone", at);
    checkToneValue(c.txTone, "txTone", at);
    // Nothing analog is left out: a transmit with no US band privilege goes receive-only with
    // a message naming the channel, through lockTx below for the band edges and here for a pair
    // whose ends sit in different bands.
    if (c.txHz !== null) {
      const rx10 = c.rxHz / 10;
      const tx10 = c.txHz / 10;
      const brx = bandOf(rx10);
      const btx = bandOf(tx10);
      if (brx === null || btx === null || brx !== btx) {
        c.txHz = null;
        lockedEarly.push(`${at}: receive ${c.rxHz} and transmit ${tx10 * 10} are outside the same US amateur band; transmit off`);
      }
    } else if (bandOf(c.rxHz / 10) === null) {
      lockedEarly.push(`${at}: receive ${c.rxHz} is outside the US amateur bands; kept receive-only`);
    }
    lines.push({ c, n: chNum.get(c.id) });
  }
  // A CW-only transmit corner, or one outside every band, goes receive-only here through shared
  // lockTx, which names each channel it touches.
  const kept = lines.map(({ c }) => c);
  const locked = [
    ...lockedEarly,
    ...lockTx({ channels: kept }, LIMITS.bands).map((m) => `${m.channel}: ${m.message}`),
  ];
  // Zones first, then channels: the radio's own `dump` order, and `load` needs each zone to
  // exist before a channel joins it.
  const out = [];
  for (const z of zones) {
    const keep = (z.extra !== null && typeof z.extra === "object" && z.extra.lodestone !== null &&
      typeof z.extra.lodestone === "object" ? z.extra.lodestone : {});
    if (typeof z.name !== "string" || bytes(z.name) > LIMITS.maxNameBytes) {
      throw new Error(`zone ${z.name}: the name is not within ${LIMITS.maxNameBytes} bytes`);
    }
    cleanName(z.name, `zone ${zoneNum.get(z)}`);
    const words = (Array.isArray(keep.words) ? keep.words : []);
    for (const w of words) {
      cleanWord(w, `zone ${z.name}`);
      checkZoneWord(w, `zone ${z.name}`);
    }
    const parts = [`zone ${zoneNum.get(z)}`, quoteName(z.name)];
    for (const w of words) parts.push(w);
    const text = parts.join(" ");
    if (bytes(text) > 255) throw new Error(`zone ${z.name}: the line is ${bytes(text)} bytes, the limit is 255 bytes`);
    if (CONTROL.test(text)) throw new Error(`zone ${z.name}: the line holds a control character`);
    out.push(text);
  }
  for (const { c, n } of lines) {
    const keep = extraOf(c);
    const at = c.id ?? "-";
    cleanName(c.name, at);
    // A stale NAM never beats the shared field: only a channel that is AM now reads back as NAM.
    const modeWord = keep.mode === "NAM" && c.mode === "AM" ? "NAM" : c.mode;
    // No smuggled word may use a key the terminal knows: it would undo the line before it.
    for (const w of (Array.isArray(keep.unknown) ? keep.unknown : [])) {
      cleanWord(w, `${at}`);
      const key = w.slice(0, w.indexOf("=") < 0 ? w.length : w.indexOf("=")).toLowerCase();
      if (KNOWN_KEYS.has(key)) throw new Error(`${at}: kept word ${w} uses a known key`);
    }
    if (keep.step !== undefined) {
      cleanWord(keep.step, `${at} step`);
      if (!STEP_WORDS.has(keep.step)) throw new Error(`${at}: step ${keep.step} is not a radio step word`);
    }
    if (keep.endtone !== undefined) {
      cleanWord(keep.endtone, `${at} endtone`);
      if (!END_WORDS.has(keep.endtone.toLowerCase())) throw new Error(`${at}: endtone ${keep.endtone} is not a radio end tone`);
    }
    if (keep.tail !== undefined) {
      cleanWord(keep.tail, `${at} tail`);
      if (!TAIL_WORDS.has(keep.tail.toLowerCase())) throw new Error(`${at}: tail ${keep.tail} is not a radio tail word`);
    }
    if (keep.pos !== undefined) {
      cleanWord(keep.pos, `${at} pos`);
      checkPosWord(keep.pos, `${at} pos`);
    }
    if (keep.offset !== undefined) {
      cleanWord(keep.offset, `${at} offset`);
      checkOffsetWord(keep.offset, `${at}`);
    }
    if (keep.tx !== undefined) {
      cleanWord(keep.tx, `${at} tx`);
      checkTxWord(keep.tx, `${at}`);
    }
    if (keep.busy !== undefined && keep.busy !== "on") throw new Error(`${at}: busy ${keep.busy} is not on`);
    const parts = [`ch ${n}`, quoteName(c.name), mhz5(c.rxHz / 10)];
    if (c.txHz === null) {
      parts.push(typeof keep.offset === "string" ? keep.offset : "offset=simplex");
      if (keep.offset === "offset=split" && typeof keep.tx === "string") parts.push(keep.tx);
    } else if (keep.split) {
      parts.push("offset=split", `tx=${mhz5(c.txHz / 10)}`);
    } else if (c.txHz === c.rxHz) {
      parts.push("offset=simplex");
    } else {
      const d = c.txHz - c.rxHz;
      parts.push(`offset=${d < 0 ? "-" : "+"}${mhz5(Math.abs(d) / 10)}`);
    }
    parts.push(`mode=${modeWord}`);
    if (sameTone(c.txTone, c.rxTone)) parts.push(`tone=${toneWord(c.txTone ?? null)}`);
    else parts.push(`txtone=${toneWord(c.txTone ?? null)}`, `rxtone=${toneWord(c.rxTone ?? null)}`);
    if (c.power !== "radio") parts.push(`power=${c.power}`);
    const z = memberZone.get(c.id);
    if (z) parts.push(`zone=${zoneNum.get(z)}`);
    if (keep.step !== undefined) parts.push(`step=${keep.step}`);
    if (c.squelch !== undefined && c.squelch !== 4) {
      parts.push(c.squelch === 10 ? "squelch=global" : `squelch=${c.squelch}`);
    }
    if (keep.busy === "on") parts.push("busy=on");
    if (keep.endtone !== undefined) parts.push(`endtone=${keep.endtone}`);
    if (keep.tail !== undefined) parts.push(`tail=${keep.tail}`);
    if (keep.reverse === true) parts.push("reverse");
    // The shared scan field wins: a channel that does not scan reads back skipped, never priority.
    if (c.scan === false) parts.push("skip");
    if (keep.aprs === true) parts.push("aprs");
    if (c.txHz === null) parts.push("rxonly");
    if (keep.hidden === true) parts.push("hidden");
    if (keep.priority === true && c.scan !== false) parts.push("priority");
    if (keep.imported === true) parts.push("imported");
    for (const w of (Array.isArray(keep.unknown) ? keep.unknown : [])) parts.push(w);
    if (keep.pos !== undefined) parts.push(`pos=${keep.pos}`);
    const text = parts.join(" ");
    if (bytes(text) > 255) throw new Error(`${c.id}: the line is ${bytes(text)} bytes, the limit is 255 bytes`);
    if (CONTROL.test(text)) throw new Error(`${c.id}: the line holds a control character`);
    // The line reads back through the terminal's own reader: a difference in transmit, power or
    // receive-only from the channel throws instead of writing a line that undoes it.
    const back = parseCh(text);
    if (back.channel.txHz !== c.txHz) {
      throw new Error(`${c.id}: the line reads back transmit ${back.channel.txHz}, not ${c.txHz}`);
    }
    if (back.channel.power !== c.power) {
      throw new Error(`${c.id}: the line reads back power ${back.channel.power}, not ${c.power}`);
    }
    out.push(text);
  }
  return { lines: out, skipped, locked };
}

// ---------------------------------------------------------------------------
// Replies
// ---------------------------------------------------------------------------

// The terminal's refusals, copied from tools/loadch.py: anything reading like one counts as one.
const REFUSAL = /invalid|can't|no such|refus|not changed|doesn't exist|not in this build|text pack|full or busy/i;

// What the terminal answers when it applies a line, copied from the same file.
const KIND_OK = {
  ch: /^Channel \d+ (saved|deleted)( \(no name\))?/,
  zone: /^Zone \d+ (saved|unchanged)/,
  preset: /^Preset \d+ (saved|unchanged)/,
  home: /^(Home channel: \d+|No home channel)/,
  set: /^0(?: \d+)+ [^:\n]+: .*$/,
};

/// Null when `reply` clearly accepts `line`, else why it counts as refused. Fail closed: an empty
/// reply, a refusal phrase, a reply in another shape, or more than one line is a refusal.
export function judge(line, reply) {
  const out = String(reply ?? "").trim();
  if (!out) return "the radio sent no reply, which is not an acceptance";
  const kind = String(line ?? "").split(/\s+/, 1)[0];
  if (REFUSAL.test(out)) return `the radio's reply reads as a refusal: ${out}`;
  const ok = KIND_OK[kind];
  const first = out.split("\n")[0].trim();
  if (!ok || !ok.test(first) || out.split("\n").length !== 1) {
    return `the radio's reply is not the terminal's acceptance of a \`${kind}\` line: ${out.slice(0, 80)}`;
  }
  return null;
}
