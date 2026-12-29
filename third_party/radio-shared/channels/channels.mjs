// SPDX-License-Identifier: MIT
// The shared channel file: one written format with a checked reader and writer, that a page or a tool for either
// radio reads the same way. Plain JavaScript, no packages, no network, no page, so Node can test it.
//
// The file is one self-describing object:
//   {"format":"radio-channels","version":1,
//    "zones":[{"name":..., "members":[channel ids]}],
//    "channels":[{"id","name","rxHz","txHz","mode","rxTone","txTone","power","scan","squelch","digital","extra"}]}
//
// rxHz and txHz are whole hertz; txHz null is receive only. A tone is null or {"type":"ctcss","tenthsHz"} or
// {"type":"dcs","code","inverted"}, the DCS code kept as three octal digits so a leading zero survives. `extra`
// is kept exactly as read, so each radio's own fields travel through.
//
// Nothing here rounds, shortens or drops a value silently: an unknown version, a duplicate id, a zone member that
// does not exist, or a frequency that is not a whole hertz is an error with the channel named.

export const FORMAT = "radio-channels";
export const VERSION = 1;

export const MODES = ["FM", "NFM", "AM", "WFM", "USB", "LSB", "CW", "DMR", "P25", "NXDN48", "NXDN96", "YSF", "M17", "DSTAR"];
export const POWER = ["radio", "low", "mid", "high"];

/// The default limits. A radio supplies its own: name length in characters and in UTF-8 bytes, channel and zone
/// counts, the modes it has and the bands it may transmit on. `maxNameBytes: 0` means no byte limit, `modes: null`
/// means every mode and `bands: []` allows nothing.
export const LIMITS = {
  format: FORMAT,
  version: VERSION,
  maxName: 20,
  maxNameBytes: 0,
  maxChannels: 2000,
  maxZones: 256,
  modes: MODES,
  bands: [],
};

/// The United States 2 m and 70 cm edges, included. An empty or missing list allows nothing.
export const US_2M_70CM = [
  { lowHz: 144_000_000, highHz: 148_000_000 },
  { lowHz: 420_000_000, highHz: 450_000_000 },
];

const TONE_TYPES = ["ctcss", "dcs"];
const DCS = /^[0-7]{3}$/;

const isObj = (v) => v !== null && typeof v === "object";
const isHz = (v) => typeof v === "number" && Number.isInteger(v) && v > 0;
// A name's length in UTF-8 bytes, which is what a radio's fixed-width field holds. TextEncoder is in every browser
// and in Node, so the module stays plain JavaScript with no package.
const utf8Bytes = (s) => new TextEncoder().encode(s).length;

/// Whole hertz from a decimal string, without floating point: "146.520000" is 146520000, never 146519999.9999.
/// A sixth decimal is the finest a hertz can hold, so a seventh is allowed only when it is zero: CHIRP writes six,
/// and a longer string with a significant digit is a value the format cannot carry, not a frequency to round.
export function hertz(text) {
  if (typeof text === "number" && Number.isInteger(text)) return text;
  const s = String(text ?? "").trim();
  if (!/^\d+(\.\d+)?$/.test(s)) return null;
  const [whole, frac = ""] = s.split(".");
  if (frac.length > 6 && /[1-9]/.test(frac.slice(6))) return null;
  const digits = (whole + frac.slice(0, 6)).replace(/^0+(?=\d)/, "");
  if (digits.length === 0) return 0;
  const scaled = BigInt(digits) * 10n ** BigInt(Math.max(0, 6 - frac.length));
  return Number(scaled);
}

/// Tenths of Hz from CHIRP's tone column, a decimal like "123.0" or "88.5". Whole numbers, not floats: 123.0 is
/// 1230, never 1229.9999. A hundredth is allowed only when it is zero, as in [`hertz`].
export function tenths(text) {
  const s = String(text ?? "").trim();
  if (!/^\d+(\.\d+)?$/.test(s)) return null;
  const [whole, frac = ""] = s.split(".");
  if (frac.length > 1 && /[1-9]/.test(frac.slice(1))) return null;
  const digits = (whole + frac.slice(0, 1)).replace(/^0+(?=\d)/, "");
  if (digits.length === 0) return 0;
  return Number(BigInt(digits) * 10n ** BigInt(Math.max(0, 1 - frac.length)));
}

function tone(v) {
  if (v === null) return null;
  if (!isObj(v)) return { bad: "a tone must be null or an object" };
  if (!TONE_TYPES.includes(v.type)) return { bad: "a tone type must be ctcss or dcs" };
  if (v.type === "ctcss") {
    if (!Number.isInteger(v.tenthsHz)) return { bad: "ctcss tenthsHz must be a whole number" };
    return { type: "ctcss", tenthsHz: v.tenthsHz };
  }
  if (typeof v.code !== "string" || !DCS.test(v.code)) return { bad: "dcs code must be three octal digits" };
  return { type: "dcs", code: v.code, inverted: v.inverted === true };
}

function checkTone(c, problems) {
  for (const key of ["rxTone", "txTone"]) {
    const t = c[key];
    if (t === null) continue;
    if (!isObj(t)) {
      problems.push({ channel: c.id ?? "-", field: key, message: `${key} must be null or an object` });
      continue;
    }
    if (!TONE_TYPES.includes(t.type)) {
      problems.push({ channel: c.id ?? "-", field: key, message: `${key} type must be ctcss or dcs` });
      continue;
    }
    if (t.type === "ctcss" && !Number.isInteger(t.tenthsHz)) {
      problems.push({ channel: c.id ?? "-", field: key, message: `${key} tenthsHz must be a whole number` });
    }
    if (t.type === "dcs" && (typeof t.code !== "string" || !DCS.test(t.code))) {
      problems.push({ channel: c.id ?? "-", field: key, message: `${key} code must be three octal digits` });
    }
  }
}

/// The problems in `file`, each `{channel, field, message}`. `limits` is a radio's own; the missing fields fall
/// back to [`LIMITS`].
export function check(file, limits = LIMITS) {
  const L = { ...LIMITS, ...(limits || {}) };
  const problems = [];
  if (!isObj(file)) return [{ channel: "-", field: "file", message: "not a channel file" }];
  if (file.format !== L.format) problems.push({ channel: "-", field: "format", message: `format must be ${L.format}` });
  if (file.version !== L.version) problems.push({ channel: "-", field: "version", message: `version must be ${L.version}` });
  const channels = Array.isArray(file.channels) ? file.channels : [];
  if (channels.length > L.maxChannels) problems.push({ channel: "-", field: "channels", message: `${channels.length} channels, the limit is ${L.maxChannels}` });
  const ids = new Set();
  for (const c of channels) {
    const at = isObj(c) && c.id ? String(c.id) : "-";
    if (!isObj(c)) {
      problems.push({ channel: at, field: "channel", message: "not an object" });
      continue;
    }
    if (typeof c.id !== "string" || !c.id) problems.push({ channel: at, field: "id", message: "id is required" });
    else if (ids.has(c.id)) problems.push({ channel: at, field: "id", message: `duplicate id ${c.id}` });
    else ids.add(c.id);
    if (typeof c.name !== "string" || !c.name) problems.push({ channel: at, field: "name", message: "name is required" });
    else if (L.maxName && c.name.length > L.maxName) problems.push({ channel: at, field: "name", message: `name is ${c.name.length} characters, the limit is ${L.maxName}` });
    else if (L.maxNameBytes && utf8Bytes(c.name) > L.maxNameBytes) problems.push({ channel: at, field: "name", message: `name is ${utf8Bytes(c.name)} bytes, the limit is ${L.maxNameBytes}` });
    if (!isHz(c.rxHz)) problems.push({ channel: at, field: "rxHz", message: "rxHz must be whole hertz" });
    if (c.txHz !== null && !isHz(c.txHz)) problems.push({ channel: at, field: "txHz", message: "txHz must be whole hertz or null" });
    if (!MODES.includes(c.mode) || (L.modes && !L.modes.includes(c.mode))) problems.push({ channel: at, field: "mode", message: `mode ${c.mode} is not allowed` });
    if (!POWER.includes(c.power)) problems.push({ channel: at, field: "power", message: `power ${c.power} must be radio, low, mid or high` });
    checkTone(c, problems);
    if (c.scan !== undefined && typeof c.scan !== "boolean") problems.push({ channel: at, field: "scan", message: "scan must be true or false" });
    if (c.squelch !== undefined && !Number.isInteger(c.squelch)) problems.push({ channel: at, field: "squelch", message: "squelch must be a whole number" });
  }
  const zones = Array.isArray(file.zones) ? file.zones : [];
  if (zones.length > L.maxZones) problems.push({ channel: "-", field: "zones", message: `${zones.length} zones, the limit is ${L.maxZones}` });
  for (const z of zones) {
    const at = isObj(z) && z.name ? String(z.name) : "-";
    if (!isObj(z)) {
      problems.push({ channel: at, field: "zone", message: "not an object" });
      continue;
    }
    if (typeof z.name !== "string" || !z.name) problems.push({ channel: at, field: "name", message: "zone name is required" });
    for (const m of Array.isArray(z.members) ? z.members : []) {
      if (!ids.has(m)) problems.push({ channel: at, field: "member", message: `zone member ${m} is not a channel` });
    }
  }
  return problems;
}

/// Reads a channel file and refuses a bad one: the problems, if any, go in the thrown message with the channel and
/// field named.
export function parse(text) {
  let file;
  try {
    file = JSON.parse(text);
  } catch (e) {
    throw new Error(`not JSON: ${e.message}`);
  }
  if (!isObj(file)) {
    // JSON `null`, a number or a string parses fine and then means nothing: say so rather than opening an empty page.
    throw new Error(`not a channel file: the JSON is ${file === null ? "null" : typeof file}`);
  }
  if (!Array.isArray(file.channels)) {
    throw new Error("not a channel file: it has no channels list");
  }
  const problems = check(file);
  if (problems.length) throw new Error(problems.map((p) => `${p.channel}.${p.field}: ${p.message}`).join("\n"));
  return file;
}

/// Writes a channel file: two spaces, a trailing newline, and `extra` untouched.
export function serialize(file) {
  return JSON.stringify(file, null, 2) + "\n";
}

/// Whether `hz` is inside any band. The edges are included; an empty or missing list allows nothing.
export function txAllowed(hz, bands) {
  if (!Array.isArray(bands)) return false;
  return bands.some((b) => isObj(b) && hz >= b.lowHz && hz <= b.highHz);
}

/// Sets `txHz` to null on every channel outside `bands` and returns one message for each. The file is changed.
export function lockTx(file, bands) {
  const messages = [];
  for (const c of file.channels || []) {
    if (c.txHz === null) continue;
    if (txAllowed(c.txHz, bands)) continue;
    messages.push({ channel: c.id, field: "txHz", message: `${c.txHz} is outside the allowed bands; transmit off` });
    c.txHz = null;
  }
  return messages;
}

// ---------------------------------------------------------------------------
// CHIRP CSV
// ---------------------------------------------------------------------------

const CHIRP_COLUMNS = [
  "Location", "Name", "Frequency", "Duplex", "Offset", "Tone", "rToneFreq", "cToneFreq",
  "DtcsCode", "DtcsPolarity", "RxDtcsCode", "CrossMode", "Mode", "TStep", "Skip", "Power",
  "Comment", "URCALL", "RPT1CALL", "RPT2CALL", "DVCODE",
];

/// CHIRP's Mode column to the file's mode. A blank is CHIRP's FM. `DN` is CHIRP's name for DMR's DN (V/D) mode,
/// which this format has no mode for, so it is refused rather than written as DMR.
const CHIRP_MODE = {
  "": "FM", FM: "FM", NFM: "NFM", AM: "AM", WFM: "WFM", USB: "USB", LSB: "LSB", CW: "CW",
  DMR: "DMR", P25: "P25", NXDN: "NXDN96", NXDN4800: "NXDN48", NXDN9600: "NXDN96", YSF: "YSF", M17: "M17", DSTAR: "DSTAR",
};

/// CHIRP's Duplex column to the file's meaning: a blank is simplex, `-` and `+` shift the transmit by the Offset,
/// `split` takes the Offset column as the transmit itself, and `off` inhibits transmit. Anything else is refused.
const CHIRP_DUPLEX = ["", "-", "+", "split", "off"];

/// CHIRP's Skip column: blank scans, `S` skips. Anything else is refused.
const CHIRP_SKIP = ["", "S"];

/// CHIRP's CrossMode column, and the file's two tones it means. The arrow is which way the tone goes: `Tone->Tone`
/// both, `Tone->` transmit only, `->Tone` receive only, `DTCS->DTCS` a DCS code both ways.
const CHIRP_CROSS = ["", "Tone->Tone", "Tone->", "->Tone", "DTCS->", "->DTCS", "Tone->DTCS", "DTCS->Tone", "DTCS->DTCS"];

/// One row's refusal, with the row named: CHIRP counts rows from 1 and the header is row 1, so a data row is 2 or
/// more. The message names the column and the value, never a guessed meaning.
function bad(row, column, value, want) {
  throw new Error(`row ${row}: ${column} ${JSON.stringify(value)} is not ${want}`);
}

function csvRows(text) {
  const rows = [];
  let row = [], field = "", quoted = false, i = 0;
  const s = String(text).replace(/^\uFEFF/, "");
  for (; i < s.length; i++) {
    const c = s[i];
    if (quoted) {
      if (c === '"') {
        if (s[i + 1] === '"') { field += '"'; i++; } else quoted = false;
      } else field += c;
      continue;
    }
    if (c === '"') { quoted = true; continue; }
    if (c === ",") { row.push(field); field = ""; continue; }
    if (c === "\r") continue;
    if (c === "\n") { row.push(field); rows.push(row); row = []; field = ""; continue; }
    field += c;
  }
  if (field !== "" || row.length) { row.push(field); rows.push(row); }
  return rows;
}

function splitCsv(text) {
  const rows = csvRows(text).filter((r) => r.some((c) => c.trim() !== ""));
  if (!rows.length) return { head: [], rows: [] };
  const head = rows[0].map((h) => h.trim());
  const body = rows.slice(1).map((r) => Object.fromEntries(head.map((h, i) => [h, r[i] ?? ""])));
  return { head, rows: body };
}

/// Reads CHIRP's CSV into a channel file, and runs [`check`] on the result so a row that reads into a bad channel
/// is refused rather than written. A row's columns, as CHIRP defines them:
///
/// - `Frequency` is the receive; `Duplex` is blank (simplex), `-`, `+`, `split` or `off`; `Offset` is in MHz and
///   is the shift for `-` and `+`, the transmit itself for `split`, and ignored for blank and `off`.
/// - `Tone` is blank, `Tone` (a CTCSS to send), `TSQL` (a CTCSS to squelch on, which CHIRP writes as the tone
///   both ways), `DTCS` (a DCS code) or `Cross` (the two tones differ, and `CrossMode` says which way).
/// - `rToneFreq` is the tone to send and `cToneFreq` the tone to squelch on. A `Tone` row's receive tone is the
///   column default `88.5` when it carries no tone, and 88.5 Hz is itself a real CTCSS tone.
/// - `DtcsCode` is the three octal digits and `DtcsPolarity` two letters, the transmit first: `N` normal, `R`
///   inverted. `RxDtcsCode` is a separate receive code, which this format has no field for, so it is read only
///   when `CrossMode` names a receive DCS.
export function fromChirpCsv(text) {
  const { rows } = splitCsv(text);
  const channels = rows.map((r, i) => {
    const at = i + 2; // CHIRP counts the header as row 1
    const rxHz = hertz(r.Frequency);
    if (rxHz === null || rxHz <= 0) bad(at, "Frequency", r.Frequency, "a positive frequency");
    const duplex = String(r.Duplex ?? "").trim().toLowerCase();
    if (!CHIRP_DUPLEX.includes(duplex)) bad(at, "Duplex", r.Duplex, `one of ${CHIRP_DUPLEX.map((d) => d || "blank").join(", ")}`);
    const offset = hertz(r.Offset);
    if (duplex === "-" || duplex === "+") {
      if (offset === null) bad(at, "Offset", r.Offset, "a frequency for a - or + Duplex");
    } else if (duplex === "split" && offset === null) {
      // a split's Offset IS the transmit: blank is not simplex, and reading it as one would silently make the
      // channel receive-only (reviewed finding, galena-web-reviews-1223)
      bad(at, "Offset", r.Offset, "the transmit frequency itself for a split Duplex");
    } else if (offset !== null && offset <= 0 && duplex === "split") {
      bad(at, "Offset", r.Offset, "a positive frequency for a split Duplex");
    }
    let txHz = rxHz;
    if (duplex === "-") txHz = rxHz - offset;
    else if (duplex === "+") txHz = rxHz + offset;
    else if (duplex === "split") txHz = offset ?? null;
    else if (duplex === "off") txHz = null;
    if (txHz !== null && txHz <= 0) bad(at, "Offset", r.Offset, `a shift that keeps the transmit positive (receive ${rxHz})`);
    const mode = CHIRP_MODE[String(r.Mode ?? "").trim().toUpperCase()];
    if (mode === undefined) bad(at, "Mode", r.Mode, `one of ${Object.keys(CHIRP_MODE).filter((m) => m).join(", ")}`);
    const skip = String(r.Skip ?? "").trim().toUpperCase();
    if (!CHIRP_SKIP.includes(skip)) bad(at, "Skip", r.Skip, "blank or S");
    const cross = String(r.CrossMode ?? "").trim();
    if (!CHIRP_CROSS.includes(cross)) bad(at, "CrossMode", r.CrossMode, `one of ${CHIRP_CROSS.map((c) => c || "blank").join(", ")}`);
    const kind = String(r.Tone ?? "").trim().toLowerCase();
    const dcs = String(r.DtcsCode ?? "").trim();
    const rxDcs = String(r.RxDtcsCode ?? "").trim();
    const pol = String(r.DtcsPolarity ?? "").trim().toUpperCase();
    if (pol && !/^[NR]{2}$/.test(pol)) bad(at, "DtcsPolarity", r.DtcsPolarity, "two letters, N or R");
    const [txInv, rxInv] = pol ? [pol[0] === "R", pol[1] === "R"] : [false, false];
    const code = (v) => (DCS.test(v) ? v : null);
    let rxTone = null, txTone = null;
    if (kind === "tone") {
      const t = tenths(r.rToneFreq);
      if (t === null) bad(at, "rToneFreq", r.rToneFreq, "a tone in tenths of Hz");
      txTone = { type: "ctcss", tenthsHz: t };
    } else if (kind === "tsql") {
      const c = tenths(r.cToneFreq);
      if (c === null) bad(at, "cToneFreq", r.cToneFreq, "a tone in tenths of Hz");
      // CHIRP's TSQL row uses cToneFreq BOTH ways and ignores rToneFreq, so 88.5 here is the row's own tone (a real
      // CTCSS frequency), not an empty column. An empty cToneFreq is caught above.
      rxTone = { type: "ctcss", tenthsHz: c };
      txTone = { type: "ctcss", tenthsHz: c };
    } else if (kind === "dtcs") {
      const c = code(dcs);
      if (c === null) bad(at, "DtcsCode", r.DtcsCode, "three octal digits");
      txTone = { type: "dcs", code: c, inverted: txInv };
      rxTone = { type: "dcs", code: c, inverted: rxInv };
    } else if (kind === "cross") {
      // The arrow's two words name each side's kind, so `Tone->DTCS` sends CTCSS and squelches on DCS.
      // A DCS side reads DtcsCode, or RxDtcsCode for a receive side; a CTCSS side reads rToneFreq or cToneFreq.
      const txKind = cross.startsWith("DTCS") ? "dcs" : "ctcss";
      const rxKind = cross.endsWith("DTCS") ? "dcs" : "ctcss";
      const txCode = txKind === "dcs" ? code(dcs) : null;
      const rxCode = rxKind === "dcs" ? code(rxDcs) ?? code(dcs) : null;
      if (txKind === "dcs" && txCode === null) bad(at, "DtcsCode", r.DtcsCode, "three octal digits");
      if (rxKind === "dcs" && rxCode === null) bad(at, "RxDtcsCode", r.RxDtcsCode, "three octal digits");
      if (cross.startsWith("Tone")) {
        const t = tenths(r.rToneFreq);
        if (t === null) bad(at, "rToneFreq", r.rToneFreq, "a tone in tenths of Hz");
        txTone = { type: "ctcss", tenthsHz: t };
      } else if (txKind === "dcs") {
        txTone = { type: "dcs", code: txCode, inverted: txInv };
      }
      if (cross.endsWith("Tone")) {
        const c2 = tenths(r.cToneFreq);
        if (c2 === null) bad(at, "cToneFreq", r.cToneFreq, "a tone in tenths of Hz");
        rxTone = { type: "ctcss", tenthsHz: c2 };
      } else if (rxKind === "dcs") {
        rxTone = { type: "dcs", code: rxCode, inverted: rxInv };
      }
    } else if (kind !== "") {
      bad(at, "Tone", r.Tone, "blank, Tone, TSQL, DTCS or Cross");
    }
    const power = String(r.Power ?? "").trim();
    const c = {
      id: `c${i + 1}`,
      name: String(r.Name ?? `Channel ${i + 1}`).trim(),
      rxHz,
      txHz,
      mode,
      rxTone,
      txTone,
      power: POWER_CHIRP[power.toUpperCase()] ?? "radio",
      scan: skip !== "S",
      squelch: 1,
      digital: null,
      // CHIRP writes watts ("5.0W") for many radios. Which level that is depends on the radio, so the text is
      // kept instead of guessed, and toChirpCsv writes it back.
      extra: power === "" || Object.hasOwn(POWER_CHIRP, power.toUpperCase()) ? null : { chirpPower: power },
    };
    const problems = check({ format: FORMAT, version: VERSION, zones: [], channels: [c] });
    if (problems.length) throw new Error(`row ${at}: ${problems.map((p) => `${p.field}: ${p.message}`).join("; ")}`);
    return c;
  });
  return { format: FORMAT, version: VERSION, zones: [], channels };
}

/// CHIRP's tone columns from a file's two tones. `rToneFreq` is the tone to send and `cToneFreq` the tone to
/// squelch on, so a file's txTone fills the first and its rxTone the second. A row with one tone is `Tone`
/// (transmit only) or `->Tone` (receive only); two equal CTCSS tones are `TSQL`; a DCS code is `DTCS`, or a Cross
/// mode when the two sides differ. A column with no tone keeps CHIRP's own `88.5` default, because CHIRP
/// writes that value for every row and its reader takes a blank as a missing number.
function toneToChirp(tx, rx) {
  const base = { Tone: "", rToneFreq: "88.5", cToneFreq: "88.5", DtcsCode: "023", DtcsPolarity: "NN", RxDtcsCode: "", CrossMode: "" };
  const ctcss = (t) => (t?.tenthsHz / 10).toFixed(1);
  if (!tx && !rx) return base;
  // a DCS code on either side is a DTCS row, or a Cross mode when the two sides are different tones
  if (tx?.type === "dcs" || rx?.type === "dcs") {
    const tInv = tx?.type === "dcs" && tx.inverted;
    const rInv = rx?.type === "dcs" && rx.inverted;
    // One DCS code both ways is a DTCS row; the two letters are the transmit then the receive, so a code whose
    // receive is inverted writes `NR`. A DCS code on one side only, or the two sides different, is a Cross row.
    if (tx?.type === "dcs" && rx?.type === "dcs" && tx.code === rx.code) {
      return { ...base, Tone: "DTCS", DtcsCode: tx.code, DtcsPolarity: `${tInv ? "R" : "N"}${rInv ? "R" : "N"}` };
    }
    // a transmit-only DCS is a Cross row whose mode says the code is sent only: a `DTCS` row would claim the radio
    // squelches on it too, which it does not (reviewed finding, galena-web-reviews-1223)
    if (tx?.type === "dcs" && !rx) return { ...base, Tone: "Cross", CrossMode: "DTCS->", DtcsCode: tx.code, DtcsPolarity: `${tInv ? "R" : "N"}N` };
    if (rx?.type === "dcs" && !tx) return { ...base, Tone: "Cross", CrossMode: "->DTCS", RxDtcsCode: rx.code, DtcsPolarity: `N${rInv ? "R" : "N"}` };
    return {
      ...base,
      Tone: "Cross",
      CrossMode: `${tx?.type === "dcs" ? "DTCS" : "Tone"}->${rx?.type === "dcs" ? "DTCS" : "Tone"}`,
      rToneFreq: tx?.type === "ctcss" ? ctcss(tx) : "88.5",
      cToneFreq: rx?.type === "ctcss" ? ctcss(rx) : "88.5",
      // both codes are written when they differ: RxDtcsCode is the receive side's code, and leaving it blank makes a
      // reader take the transmit code for the receive too (reviewed finding, galena-web-reviews-1223)
      DtcsCode: tx?.type === "dcs" ? tx.code : "023",
      RxDtcsCode: rx?.type === "dcs" ? rx.code : "",
      DtcsPolarity: `${tInv ? "R" : "N"}${rInv ? "R" : "N"}`,
    };
  }
  const same = tx && rx && tx.tenthsHz === rx.tenthsHz;
  if (same) return { ...base, Tone: "TSQL", rToneFreq: ctcss(tx), cToneFreq: ctcss(rx) };
  // a tone on one side only is a Cross row whose mode names that side; `Tone` alone would mean transmit only, which
  // for a receive-only channel would be read back as a transmitted tone (reviewed finding, galena-web-reviews-1223)
  if (tx && !rx) return { ...base, Tone: "Cross", CrossMode: "Tone->", rToneFreq: ctcss(tx), cToneFreq: "88.5" };
  if (!tx && rx) return { ...base, Tone: "Cross", CrossMode: "->Tone", rToneFreq: "88.5", cToneFreq: ctcss(rx) };
  return { ...base, Tone: "Cross", CrossMode: "Tone->Tone", rToneFreq: ctcss(tx), cToneFreq: ctcss(rx) };
}

/// The file's mode name to CHIRP's column value, for the modes CHIRP spells differently. Without this the writer
/// emits our own name and the reader refuses it, so those modes never round-trip.
const MODE_TO_CHIRP = { NXDN48: "NXDN4800", NXDN96: "NXDN9600" };

const CHIRP_POWER = { radio: "50W", low: "L", mid: "M", high: "H" };
const POWER_CHIRP = { "50W": "radio", L: "low", M: "mid", H: "high", LOW: "low", MID: "mid", HIGH: "high" };

const esc = (v) => {
  const s = String(v ?? "");
  return s.includes(",") || s.includes('"') || s.includes("\n") ? `"${s.replace(/"/g, '""')}"` : s;
};

/// Writes a channel file as CHIRP's CSV. The columns are CHIRP's and the line ends are Windows. `Duplex` is `off`
/// for a receive-only channel, blank for simplex, `-` or `+` for a shift and `split` for a transmit far from the
/// receive; `Offset` is the shift for `-` and `+` and the transmit itself for `split`.
export function toChirpCsv(file) {
  const rows = [CHIRP_COLUMNS.join(",")];
  (file.channels || []).forEach((c, i) => {
    const t = toneToChirp(c.txTone, c.rxTone);
    const shift = c.txHz === null ? 0 : (c.txHz - c.rxHz) / 1e6;
    // CHIRP's own split_to_offset: a transmit more than 70 MHz from the receive is a split, with the transmit
    // itself in the Offset column; anything nearer is a `+` or `-` shift.
    const split = c.txHz !== null && Math.abs(shift) > 70;
    const duplex = c.txHz === null ? "off" : split ? "split" : shift < 0.0 ? "-" : shift > 0.0 ? "+" : "";
    const offset = c.txHz === null ? 0 : split ? (c.txHz / 1e6) : Math.abs(shift);
    rows.push([
      i + 1,
      c.name,
      (c.rxHz / 1e6).toFixed(6),
      duplex,
      offset.toFixed(6),
      t.Tone,
      t.rToneFreq,
      t.cToneFreq,
      t.DtcsCode,
      t.DtcsPolarity,
      t.RxDtcsCode ?? "",
      t.CrossMode,
      MODE_TO_CHIRP[c.mode] ?? c.mode,
      "5.00",
      c.scan ? "" : "S",
      (c.power === "radio" && c.extra?.chirpPower) || CHIRP_POWER[c.power] || "50W",
      "",
      "",
      "",
      "",
      "",
    ].map(esc).join(","));
  });
  return rows.join("\r\n") + "\r\n";
}
