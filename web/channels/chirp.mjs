// The Lodestone web CHIRP adapter: a CHIRP CSV export to a Lodestone memory file.
//
// This is the browser half of tools/lodestone/chirp-convert.py, written fresh from that tool's
// documented rules: the same US amateur bands, the same FM/NFM-only and HF-simplex refusals, the
// same 10 Hz exactness, CTCSS and DCS limits, and the same skip reasons. A row that cannot become
// a channel the radio accepts is reported with its reason and left out; nothing is rounded, clipped
// or dropped without a message. The page shows the report and downloads the memory file.
//
// Plain JavaScript, no packages, no network, no radio: Node tests it with
//   node --test web/channels/*.test.mjs
// The US band tables come from lines.mjs, which takes them from the shared channel file and checks
// them against chirp-convert.py, so the page and the converter cannot drift apart.

import { US_BANDS, CW_ONLY } from "./lines.mjs";

const MAX_CHANNELS = 4000;
const NAME_MAX = 16;
// What the radio itself refuses (chirp-convert.py): HF channels are below 64 MHz, their FM starts at
// 18 MHz and they must be simplex; a TX apart from RX stays in 64-1000 MHz.
const HF_TOP = 6_400_000;
const FM_LO = 1_800_000;
const TX_LO = 6_400_000;
const TX_HI = 100_000_000;
// Python's csv field limit, so a huge field is a refusal and not a traceback.
const FIELD_MAX = 131_072;

export class ConvertError extends Error {}

/// MHz text to integer 10 Hz units, exact: null when parsing cannot land on a whole 10 Hz step.
/// Digits beyond the fifth decimal must be zeros (146.520000 is exact; 146.520001 is not).
export function freq10(text) {
  const t = String(text ?? "").trim();
  if (!/^[0-9]+(?:\.[0-9]+)?$/.test(t)) return null;
  const [whole, frac = ""] = t.split(".");
  if (frac.length > 5 && /[1-9]/.test(frac.slice(5))) return null;
  return parseInt(whole, 10) * 100_000 + parseInt(frac.slice(0, 5).padEnd(5, "0"), 10);
}

/// Integer 10 Hz units to "146.52000": MHz with five decimals, as the channel list shows it.
export function mhz5(f10) {
  return `${Math.floor(f10 / 100_000)}.${String(f10 % 100_000).padStart(5, "0")}`;
}

function bandOf(f10) {
  for (let i = 0; i < US_BANDS.length; i++) {
    if (US_BANDS[i][0] <= f10 && f10 <= US_BANDS[i][1]) return i;
  }
  return null;
}

/// A CHIRP CTCSS frequency string to tenths of a hertz: null when unrepresentable on the radio.
function ctcss(text) {
  const t = String(text ?? "").trim();
  if (!/^[0-9]+(?:\.[0-9])?$/.test(t)) return null;
  const [whole, frac = ""] = t.split(".");
  const v = parseInt(whole, 10) * 10 + parseInt(frac || "0", 10);
  return v >= 600 && v <= 2600 ? v : null;
}

function ctcssWord(tenths) {
  return tenths === 0 ? "off" : `${Math.floor(tenths / 10)}.${tenths % 10}`;
}

/// A CHIRP DCS code (decimal-looking, read as three octal digits) to the terminal's D023N word.
/// One or two digits are zero-padded: a spreadsheet that dropped the leading zero of 023 is exact.
function dcsWord(codeText, inverted) {
  const t = String(codeText ?? "").trim();
  if (!/^[0-7]{1,3}$/.test(t)) return null;
  return `D${t.padStart(3, "0")}${inverted ? "I" : "N"}`;
}

/// One direction of tone signalling as a terminal tone word, or null for a form this tool refuses.
function toneSide(kind, ctcssText, dcsText, inverted) {
  if (kind === "") return "off";
  if (kind === "Tone") {
    const v = ctcss(ctcssText);
    return v === null ? null : ctcssWord(v);
  }
  if (kind === "DTCS") return dcsWord(dcsText, inverted);
  return null;
}

/// The (tx, rx) tone words for one CHIRP row, or a skip reason string.
function tones(row) {
  const tone = String(row.Tone || "").trim();
  const pol = String(row.DtcsPolarity || "NN").trim().toUpperCase();
  if (pol.length !== 2 || [...pol].some((c) => c !== "N" && c !== "R")) {
    return "DtcsPolarity is not two of N/R";
  }
  const txInv = pol[0] === "R";
  const rxInv = pol[1] === "R";
  if (tone === "") return ["off", "off"];
  if (tone === "Tone") {
    const tx = toneSide("Tone", row.rToneFreq, null, false);
    return tx ? [tx, "off"] : "TX CTCSS tone missing or unsupported";
  }
  if (tone === "TSQL") {
    const both = toneSide("Tone", row.cToneFreq, null, false);
    return both ? [both, both] : "CTCSS tone missing or unsupported";
  }
  if (tone === "DTCS") {
    const tx = toneSide("DTCS", null, row.DtcsCode, txInv);
    const rx = toneSide("DTCS", null, row.DtcsCode, rxInv);
    return tx && rx ? [tx, rx] : "DCS code missing or not three octal digits";
  }
  if (tone === "Cross") {
    const cross = String(row.CrossMode || "").trim();
    const arrow = cross.indexOf("->");
    if (arrow < 0) return `CrossMode '${cross}' not understood`;
    const txKind = cross.slice(0, arrow).trim();
    const rxKind = cross.slice(arrow + 2).trim();
    const tx = toneSide(txKind, row.rToneFreq, row.DtcsCode, txInv);
    const rx = toneSide(rxKind, row.cToneFreq, row.RxDtcsCode || row.DtcsCode, rxInv);
    return tx && rx ? [tx, rx] : `CrossMode '${cross}' tones missing or unsupported`;
  }
  return `Tone mode '${tone}' not understood`;
}

/// Printable ASCII, at most the radio's 16 name bytes; returns [cleaned, original] so the caller can
/// report an altered name instead of changing it silently.
function cleanName(text) {
  const orig = String(text ?? "").trim().replace(/\s+/g, " ");
  const out = [...orig].map((c) => (c.charCodeAt(0) >= 32 && c.charCodeAt(0) <= 126 ? c : " "))
    .join("").split(/\s+/).filter(Boolean).join(" ").slice(0, NAME_MAX).trimEnd();
  return [out, orig];
}

function quoteName(name) {
  return `"${name.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
}

/// One CHIRP row (an object by column name) to a fields object, or a skip-reason string.
function convertRow(row) {
  const empty = Object.values(row).every((v) => String(v ?? "").trim() === "");
  if (empty) return "empty row";
  if (!String(row.Location || "").trim()) return "no Location";
  const rx = freq10(row.Frequency);
  if (rx === null) return "Frequency missing or not exact to 10 Hz";
  const duplex = String(row.Duplex || "").trim();
  const offset = String(row.Offset || "").trim() ? freq10(row.Offset) : null;
  let tx;
  let split = false;
  let rxOnly = false;
  if (duplex === "") {
    tx = rx;
  } else if (duplex === "off") {
    // CHIRP's TX-inhibited memory: the terminal's rxonly flag, never a transmit-enabled simplex row.
    tx = rx;
    rxOnly = true;
  } else if (duplex === "+" || duplex === "-") {
    if (offset === null || offset <= 0) return `Duplex ${duplex} without a usable Offset`;
    tx = duplex === "+" ? rx + offset : rx - offset;
  } else if (duplex === "split") {
    if (offset === null) return "split without a transmit frequency in Offset";
    tx = offset;
    split = true;
  } else {
    return `Duplex '${duplex}' not understood`;
  }
  const brx = bandOf(rx);
  const btx = bandOf(tx);
  if (brx === null || btx === null || brx !== btx) {
    return "receive or transmit frequency outside the same US amateur band";
  }
  const mode = String(row.Mode || "").trim().toUpperCase();
  if (mode !== "FM" && mode !== "NFM") return `mode '${mode || "(blank)"}' is not FM or NFM`;
  if (!rxOnly && CW_ONLY.some(([lo, hi]) => lo <= tx && tx < hi)) {
    return "transmit frequency in a CW-only sub-band: no FM privilege there";
  }
  if (rx < HF_TOP) {
    if (rx < FM_LO) return "FM below 18 MHz: the radio refuses FM there";
    if (tx !== rx) return "HF channels must be simplex: the radio refuses offsets and splits below 64 MHz";
  } else if ((split || tx !== rx) && !(TX_LO <= tx && tx < TX_HI)) {
    return "transmit frequency outside 64-1000 MHz: the radio refuses it";
  }
  const t = tones(row);
  if (typeof t === "string") return t;
  const [name, nameOrig] = cleanName(row.Name);
  const skipWord = String(row.Skip || "").trim().toUpperCase();
  if (skipWord && skipWord !== "S" && skipWord !== "P") return `Skip '${skipWord}' is not S or P`;
  return {
    rx, tx, split, mode, rxOnly,
    txtone: t[0], rxtone: t[1],
    name, nameOrig: name === nameOrig ? null : nameOrig,
    skip: skipWord === "S", priority: skipWord === "P",
  };
}

/// A fields object to the terminal's `ch` line, in chirp-convert.py's exact shape.
function chLine(num, f) {
  const parts = [`ch ${num} ${quoteName(f.name)} ${mhz5(f.rx)}`];
  if (f.split) {
    parts.push("offset=split", `tx=${mhz5(f.tx)}`);
  } else if (f.tx === f.rx) {
    parts.push("offset=simplex");
  } else {
    const d = f.tx - f.rx;
    parts.push(`offset=${d > 0 ? "+" : "-"}${mhz5(Math.abs(d))}`);
  }
  parts.push(`mode=${f.mode}`);
  if (f.txtone === f.rxtone) parts.push(`tone=${f.txtone}`);
  else parts.push(`txtone=${f.txtone}`, `rxtone=${f.rxtone}`);
  if (f.skip) parts.push("skip");
  if (f.rxOnly) parts.push("rxonly");
  if (f.priority) parts.push("priority");
  return parts.join(" ");
}

/// The first row's fields, by the same rules as [`parseCsv`]. A quoted header name such as
/// `"Frequency"` comes back without its quotes, so a quoted header is recognised.
export function csvHeader(text) {
  const s = String(text ?? "").replace(/^\uFEFF/, "");
  let field = "";
  let fieldStarted = false;
  let inQuotes = false;
  const fields = [];
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (inQuotes) {
      if (c === '"') {
        if (s[i + 1] === '"') { field += '"'; i++; } else inQuotes = false;
      } else field += c;
      continue;
    }
    if (c === ",") { fields.push(field); field = ""; fieldStarted = false; continue; }
    if (c === "\n" || c === "\r") break;
    if (c === '"' && !fieldStarted) { inQuotes = true; fieldStarted = true; continue; }
    field += c;
    fieldStarted = true;
  }
  fields.push(field);
  return fields;
}

/// CHIRP's generic CSV to rows of fields. Quoted fields, doubled quotes, CRLF and a UTF-8 BOM are
/// handled; a field over FIELD_MAX is a refusal, as Python's csv raises. An unclosed quote takes the
/// rest of the file as its field, as Python's csv does, so the rows before it still convert and the
/// broken row is reported.
function parseCsv(text) {
  const rows = [];
  let row = [];
  let field = "";
  let inQuotes = false;
  let fieldStarted = false;
  const pushField = () => { row.push(field); field = ""; fieldStarted = false; };
  const pushRow = () => { pushField(); rows.push(row); row = []; };
  const s = String(text).replace(/^\uFEFF/, "");
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (inQuotes) {
      if (c === '"') {
        if (s[i + 1] === '"') { field += '"'; i++; } else inQuotes = false;
      } else {
        field += c;
      }
      if (field.length > FIELD_MAX) throw new ConvertError("the CSV could not be parsed (a field is larger than the limit)");
      continue;
    }
    if (c === ",") { pushField(); continue; }
    if (c === "\n") { pushRow(); continue; }
    if (c === "\r") {
      if (s[i + 1] === "\n") i++;
      pushRow();
      continue;
    }
    if (c === '"' && !fieldStarted) { inQuotes = true; fieldStarted = true; continue; }
    field += c;
    fieldStarted = true;
    if (field.length > FIELD_MAX) throw new ConvertError("the CSV could not be parsed (a field is larger than the limit)");
  }
  if (fieldStarted || field !== "" || row.length) pushRow();
  return rows;
}

const KNOWN = [
  "Location", "Name", "Frequency", "Duplex", "Offset", "Tone", "rToneFreq", "cToneFreq",
  "DtcsCode", "DtcsPolarity", "RxDtcsCode", "CrossMode", "Mode", "Skip",
];

/// CHIRP CSV text to the memory file the radio's `load` accepts, plus the report the page shows.
/// `text` is the whole CSV (a UTF-8 BOM is allowed); `start` is the first channel number.
/// Returns { text, lines, report, skipped, accepted }: `text` is the downloadable file (two comment
/// lines then the `ch` lines), `lines` is the `ch` lines alone, `report` names every skipped row and
/// every altered name. Throws ConvertError when nothing may be written.
export function convert(text, opts = {}) {
  const start = opts.start ?? 1;
  const sourceName = opts.sourceName ?? "CHIRP CSV";
  if (!(start >= 1 && start <= MAX_CHANNELS)) {
    throw new ConvertError(`--start ${start} is outside 1 to ${MAX_CHANNELS}`);
  }
  let rows;
  try {
    rows = parseCsv(text);
  } catch (e) {
    if (e instanceof ConvertError) throw e;
    throw new ConvertError(`the CSV could not be parsed (${e.message})`);
  }
  if (!rows.length) throw new ConvertError("the file is empty");
  const header = rows[0].map((h) => h.trim());
  const lowered = header.map((h) => h.toLowerCase());
  const nonEmpty = lowered.filter((h) => h);
  if (new Set(nonEmpty).size !== nonEmpty.length) {
    throw new ConvertError("the header row has a duplicate column name");
  }
  const index = new Map();
  lowered.forEach((h, i) => { if (h && !index.has(h)) index.set(h, i); });
  if (!index.has("frequency")) {
    throw new ConvertError("no Frequency column: not a CHIRP CSV export this tool reads");
  }
  if (!index.has("location")) {
    throw new ConvertError("no Location column: not a CHIRP CSV export this tool reads");
  }
  const out = [
    "# Lodestone memory file converted from a CHIRP CSV export by web/channels",
    `# Source: ${sourceName}. US amateur bands only; skipped rows are listed by the page, not here.`,
  ];
  const report = [];
  const notes = [];
  let accepted = 0;
  let skipped = 0;
  for (let r = 1; r < rows.length; r++) {
    const raw = rows[r];
    if (!raw.some((c) => String(c).trim() !== "")) continue;
    const row = {};
    for (const key of KNOWN) {
      const i = index.get(key.toLowerCase());
      row[key] = i === undefined ? "" : (raw[i] ?? "");
    }
    const got = convertRow(row);
    const no = r + 1;
    if (typeof got === "string") {
      report.push(`line ${no}: skipped (${got})`);
      skipped++;
      continue;
    }
    const num = start + accepted;
    if (num > MAX_CHANNELS) {
      throw new ConvertError(`more accepted rows than channels from --start ${start} (channel ${MAX_CHANNELS} is the last)`);
    }
    out.push(chLine(num, got));
    accepted++;
    if (got.nameOrig) notes.push(`line ${no}: name altered ('${got.nameOrig}' -> '${got.name}')`);
  }
  if (!accepted) {
    throw new ConvertError("no row converted; nothing written. " + report.slice(0, 5).join("; "));
  }
  report.push(...notes);
  report.push(`${accepted} channel(s) converted from channel ${start}, ${skipped} row(s) skipped`);
  return { text: out.join("\n") + "\n", lines: out.slice(2), report, skipped, accepted };
}
