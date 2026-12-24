// SPDX-License-Identifier: MIT
// The shared channel file's tests. Plain Node, no packages, no network, no page.
// Every channel name here is invented.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname as _dn } from "node:path";
import {
  parse,
  serialize,
  check,
  hertz,
  tenths,
  fromChirpCsv,
  toChirpCsv,
  txAllowed,
  lockTx,
  US_2M_70CM,
  MODES,
  LIMITS,
} from "./channels.mjs";

const CH = (over = {}) => ({
  id: "c1",
  name: "Made Up",
  rxHz: 146_940_000,
  txHz: 146_340_000,
  mode: "NFM",
  rxTone: null,
  txTone: null,
  power: "high",
  scan: true,
  squelch: 1,
  digital: null,
  extra: null,
  ...over,
});

const file = (channels, zones = []) => ({
  format: "radio-channels",
  version: 1,
  zones,
  channels,
});

const GALENA = { maxName: 32, maxChannels: 512, maxZones: 64, modes: null, bands: US_2M_70CM };

/// A CHIRP CSV with the columns the reader uses, from rows of values.
const CSV = (rows, head = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,RxDtcsCode,CrossMode,Mode,TStep,Skip,Power") =>
  head + "\r\n" + rows.map((r) => (Array.isArray(r) ? r.join(",") : Object.values(r).join(","))).join("\r\n");

const row = (over = {}) => ({
  Location: "0",
  Name: "Made Up",
  Frequency: "146.940000",
  Duplex: "-",
  Offset: "0.600000",
  Tone: "",
  rToneFreq: "88.5",
  cToneFreq: "88.5",
  DtcsCode: "023",
  DtcsPolarity: "NN",
  RxDtcsCode: "023",
  CrossMode: "",
  Mode: "FM",
  TStep: "5.00",
  Skip: "",
  Power: "50W",
  ...over,
});

/// CHIRP's six Duplex values, in its own words.
const DUPLEX = ["", "-", "+", "split", "off", "mismatch"];

test("parse then serialize gives the same data", () => {
  const f = file(
    [
      CH(),
      CH({ id: "c2", name: "Comma, Name", rxHz: 146_520_000, txHz: null, mode: "FM", extra: { galena: { note: "kept" } } }),
    ],
    [{ name: "Home", members: ["c1", "c2"] }]
  );
  const text = serialize(f);
  assert.deepEqual(parse(text), f);
});

test("extra is kept exactly as read", () => {
  const f = file([CH({ extra: { galena: { note: "a" }, other: { chip: 1 } } })]);
  const back = parse(serialize(f));
  assert.deepEqual(back.channels[0].extra, { galena: { note: "a" }, other: { chip: 1 } });
});

test("an unknown version is an error naming the file", () => {
  assert.throws(() => parse(serialize({ ...file([]), version: 2 })), /version/);
  assert.throws(() => parse("{ not json"), /JSON|parse/);
});

test("a duplicate id is an error with the channel named", () => {
  const problems = check(file([CH(), CH({ name: "Second" })]), GALENA);
  assert.equal(problems.length, 1);
  assert.equal(problems[0].channel, "c1");
  assert.equal(problems[0].field, "id");
});

test("a zone member that does not exist is an error", () => {
  const problems = check(file([CH()], [{ name: "Home", members: ["c1", "nope"] }]), GALENA);
  assert.equal(problems.length, 1);
  assert.equal(problems[0].field, "member");
  assert.match(problems[0].message, /nope/);
});

test("a frequency that is not a whole hertz is an error", () => {
  assert.equal(check(file([CH({ rxHz: 146_940_000.5 })]), GALENA)[0].field, "rxHz");
  assert.equal(check(file([CH({ txHz: 146_340_000.5 })]), GALENA)[0].field, "txHz");
  assert.equal(check(file([CH({ txHz: null })]), GALENA).length, 0, "null is receive only");
});

test("the limits a radio supplies are enforced", () => {
  const short = { ...GALENA, maxName: 4 };
  assert.equal(check(file([CH({ name: "Too Long" })]), short)[0].field, "name");
  const narrow = { ...GALENA, modes: ["FM"] };
  assert.equal(check(file([CH({ mode: "DMR" })]), narrow)[0].field, "mode");
  const few = { ...GALENA, maxChannels: 1 };
  assert.equal(check(file([CH(), CH({ id: "c2" })]), few)[0].field, "channels");
});

test("the band edges are included and one hertz outside is refused", () => {
  for (const hz of [144_000_000, 148_000_000, 420_000_000, 450_000_000]) {
    assert.equal(txAllowed(hz, US_2M_70CM), true, `${hz} allowed`);
  }
  for (const hz of [143_999_999, 148_000_001, 419_999_999, 450_000_001]) {
    assert.equal(txAllowed(hz, US_2M_70CM), false, `${hz} refused`);
  }
  assert.equal(txAllowed(146_520_000, []), false, "an empty band list allows nothing");
  assert.equal(txAllowed(146_520_000, null), false, "a missing band list allows nothing");
});

test("lockTx nulls every other channel and reports each", () => {
  const f = file([CH(), CH({ id: "c2", txHz: 460_000_000 })], [{ name: "Home", members: ["c1", "c2"] }]);
  const messages = lockTx(f, [{ lowHz: 144_000_000, highHz: 148_000_000 }]);
  assert.equal(messages.length, 1);
  assert.equal(messages[0].channel, "c2");
  assert.equal(f.channels[1].txHz, null, "the out-of-band channel is receive only");
  assert.equal(f.channels[0].txHz, 146_340_000, "the in-band channel keeps its transmit");
});

test("CHIRP CSV out and in agree", () => {
  const f = file([
    CH({ name: "Made Up", rxHz: 145_612_500, txHz: 145_012_500, mode: "NFM", txTone: { type: "ctcss", tenthsHz: 1230 } }),
    CH({ id: "c2", name: "Second", rxHz: 438_200_000, txHz: 430_600_000, mode: "FM", rxTone: { type: "ctcss", tenthsHz: 885 }, txTone: { type: "ctcss", tenthsHz: 885 } }),
    CH({ id: "c3", name: "Third", rxHz: 145_712_500, txHz: 145_112_500, mode: "FM", txTone: { type: "dcs", code: "047", inverted: false }, rxTone: { type: "dcs", code: "047", inverted: true } }),
  ]);
  const csv = toChirpCsv(f);
  const back = fromChirpCsv(csv);
  assert.deepEqual(back.channels, f.channels);
});

test("CSV reads quoted commas, Windows line ends and a byte order mark", () => {
  const csv =
    "\uFEFFLocation,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,Mode\r\n" +
    '0,"Made, Up",146.940000,-,0.600000,Tone,100.0,88.5,023,NN,FM\r\n';
  const f = fromChirpCsv(csv);
  assert.equal(f.channels[0].name, "Made, Up");
  assert.equal(f.channels[0].rxHz, 146_940_000);
});

// ---- the six Duplex values, CHIRP's own meanings ----------------------------------------------

test("H1 Duplex off means transmit inhibited, and a receive-only row survives the round trip", () => {
  const f = fromChirpCsv(CSV([row({ Name: "Off", Frequency: "162.550000", Duplex: "off", Offset: "0.000000" })]));
  assert.equal(f.channels[0].txHz, null, "off is receive only");
  const back = fromChirpCsv(toChirpCsv(f));
  assert.equal(back.channels[0].txHz, null, "receive only comes back receive only");
});

test("H2 a blank Duplex is simplex and the Offset column is ignored", () => {
  const f = fromChirpCsv(CSV([row({ Name: "Blank", Frequency: "146.520000", Duplex: "", Offset: "0.600000" })]));
  assert.equal(f.channels[0].txHz, 146_520_000, "simplex transmits on the receive, not the offset");
});

test("H3 Duplex split: the Offset column is the transmit frequency itself", () => {
  const f = fromChirpCsv(CSV([row({ Name: "Split", Frequency: "146.520000", Duplex: "split", Offset: "147.000000" })]));
  assert.equal(f.channels[0].txHz, 147_000_000, "split's Offset is the transmit, not a shift");
});

test("H4 a frequency with more than six decimals is refused unless the extra digits are zero", () => {
  assert.equal(hertz("146.5200000"), 146_520_000, "a trailing zero is the same frequency");
  assert.equal(hertz("146.5200001"), null, "a seventh significant digit is not a whole hertz");
  assert.equal(tenths("123.00"), 1230, "a trailing zero is the same tone");
  assert.equal(tenths("123.01"), null, "a hundredth of a hertz is not a whole tenth");
  const f = fromChirpCsv(CSV([row({ Frequency: "146.5200000" })]));
  assert.equal(f.channels[0].rxHz, 146_520_000);
});

test("an unknown Duplex or Mode is an error naming the row, never a silent default", () => {
  assert.throws(() => fromChirpCsv(CSV([row({ Duplex: "sideways" })])), /row 2|Duplex/i);
  assert.throws(() => fromChirpCsv(CSV([row({ Mode: "DN" })])), /row 2|Mode/i);
  assert.throws(() => fromChirpCsv(CSV([row({ Mode: "NOAA" })])), /row 2|Mode/i);
  assert.throws(() => fromChirpCsv(CSV([row({ Skip: "X" })])), /row 2|Skip/i);
});

// ---- tones ----------------------------------------------------------------------------------

test("M1 TSQL uses cToneFreq, the tone to squelch on", () => {
  const f = fromChirpCsv(CSV([row({ Tone: "TSQL", rToneFreq: "100.0", cToneFreq: "123.0" })]));
  assert.deepEqual(f.channels[0].txTone, { type: "ctcss", tenthsHz: 1230 }, "cToneFreq is the tone both ways");
  assert.deepEqual(f.channels[0].rxTone, { type: "ctcss", tenthsHz: 1230 });
});

test("M2 Tone is transmit only: rToneFreq, and rxTone stays null", () => {
  const f = fromChirpCsv(CSV([row({ Tone: "Tone", rToneFreq: "123.0", cToneFreq: "88.5" })]));
  assert.deepEqual(f.channels[0].txTone, { type: "ctcss", tenthsHz: 1230 });
  assert.equal(f.channels[0].rxTone, null, "a Tone row has no receive tone, and 88.5 is not a guess");
});

test("M3 DtcsPolarity's first letter is the transmit, the second the receive, R inverts", () => {
  const f = fromChirpCsv(CSV([row({ Tone: "DTCS", DtcsCode: "047", DtcsPolarity: "NR" })]));
  assert.deepEqual(f.channels[0].txTone, { type: "dcs", code: "047", inverted: false });
  assert.deepEqual(f.channels[0].rxTone, { type: "dcs", code: "047", inverted: true }, "the second letter is the receive");
  const r = fromChirpCsv(CSV([row({ Tone: "DTCS", DtcsCode: "047", DtcsPolarity: "RN" })]));
  assert.deepEqual(r.channels[0].txTone, { type: "dcs", code: "047", inverted: true }, "the first letter is the transmit");
  assert.deepEqual(r.channels[0].rxTone, { type: "dcs", code: "047", inverted: false });
});

test("M5 CrossMode says which tone goes which way", () => {
  const head = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,RxDtcsCode,CrossMode,Mode,TStep,Skip,Power";
  const read = (cross) => fromChirpCsv(CSV([row({ Tone: "Cross", rToneFreq: "100.0", cToneFreq: "123.0", CrossMode: cross })], head)).channels[0];
  assert.deepEqual(read("Tone->Tone").txTone, { type: "ctcss", tenthsHz: 1000 });
  assert.deepEqual(read("Tone->Tone").rxTone, { type: "ctcss", tenthsHz: 1230 });
  assert.deepEqual(read("Tone->").txTone, { type: "ctcss", tenthsHz: 1000 });
  assert.equal(read("Tone->").rxTone, null);
  assert.equal(read("->Tone").txTone, null);
  assert.deepEqual(read("->Tone").rxTone, { type: "ctcss", tenthsHz: 1230 }, "receive only is ->Tone");
  assert.deepEqual(read("DTCS->").txTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(read("->DTCS").rxTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(read("Tone->DTCS").txTone, { type: "ctcss", tenthsHz: 1000 });
  assert.deepEqual(read("Tone->DTCS").rxTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(read("DTCS->Tone").txTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(read("DTCS->Tone").rxTone, { type: "ctcss", tenthsHz: 1230 });
  assert.deepEqual(read("DTCS->DTCS").txTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(read("DTCS->DTCS").rxTone, { type: "dcs", code: "023", inverted: false });
});

test("L1 simplex writes a blank Duplex and a split transmit writes split", () => {
  const simplex = toChirpCsv(file([CH({ rxHz: 146_520_000, txHz: 146_520_000 })]));
  const split = toChirpCsv(file([CH({ rxHz: 146_520_000, txHz: 216_520_001 })]));
  const minus = toChirpCsv(file([CH({ rxHz: 146_520_000, txHz: 145_400_000 })]));
  const only = toChirpCsv(file([CH({ rxHz: 162_550_000, txHz: null })]));
  const at = (csv, col) => csv.split("\r\n")[1].split(",")[col];
  assert.equal(at(simplex, 3), "", "simplex is a blank Duplex, never off");
  assert.equal(at(minus, 3), "-", "a lower transmit is -");
  assert.equal(at(split, 3), "split", "a transmit 70 MHz away is a split, as CHIRP's own rule has it");
  assert.equal(at(only, 3), "off", "receive only is off");
  assert.equal(at(split, 4), "216.520001", "split's Offset column is the transmit frequency");
});

test("the writer uses Cross whenever the two tones differ, and a receive tone alone is ->Tone", () => {
  const cross = toChirpCsv(file([CH({ rxTone: { type: "ctcss", tenthsHz: 1000 }, txTone: { type: "ctcss", tenthsHz: 1230 } })]));
  const only = toChirpCsv(file([CH({ rxTone: { type: "ctcss", tenthsHz: 1230 }, txTone: null })]));
  assert.equal(fromChirpCsv(cross).channels[0].rxTone.tenthsHz, 1000, "the two tones survive");
  assert.match(cross, /Tone->Tone/, "differing tones are Cross");
  assert.match(only, /->Tone/, "a receive tone with no transmit tone is ->Tone");
});

test("L2 a CSV row with a null or negative frequency is refused, not a channel", () => {
  assert.throws(() => fromChirpCsv(CSV([row({ Frequency: "" })])), /row 2|Frequency/i);
  assert.throws(() => fromChirpCsv(CSV([row({ Frequency: "0" })])), /row 2|Frequency/i);
  assert.throws(() => fromChirpCsv(CSV([row({ Frequency: "-146.520000" })])), /row 2|Frequency/i);
});

test("the round trip keeps every duplex x tone x polarity combination, and receive only", () => {
  const duplexes = ["", "-", "+", "split"];
  const tones = [null, { type: "ctcss", tenthsHz: 1230 }, { type: "dcs", code: "047", inverted: false }, { type: "dcs", code: "047", inverted: true }];
  const polarities = ["NN", "NR", "RN", "RR"];
  const rows = [];
  duplexes.forEach((duplex, d) => {
    tones.forEach((tone, t) => {
      polarities.forEach((pol, p) => {
        rows.push(row({
          Location: `${d}${t}${p}`,
          Name: `R${d}${t}${p}`,
          Frequency: "146.940000",
          Duplex: duplex,
          Offset: duplex === "split" ? "147.240000" : "0.600000",
          Tone: tone === null ? "" : tone.type === "dcs" ? "DTCS" : "TSQL",
          rToneFreq: tone?.type === "ctcss" ? "123.0" : "88.5",
          cToneFreq: tone?.type === "ctcss" ? "123.0" : "88.5",
          DtcsCode: tone?.type === "dcs" ? "047" : "023",
          DtcsPolarity: pol,
        }));
      });
    });
  });
  rows.push(row({ Name: "RxOnly", Frequency: "162.550000", Duplex: "off", Offset: "0.000000" }));
  const f = fromChirpCsv(CSV(rows));
  const back = fromChirpCsv(toChirpCsv(f));
  assert.equal(back.channels.length, rows.length);
  back.channels.forEach((c, i) => {
    const want = f.channels[i];
    assert.equal(c.rxHz, want.rxHz, `row ${i} receive`);
    assert.equal(c.txHz, want.txHz, `row ${i} transmit`);
    assert.deepEqual(c.txTone, want.txTone, `row ${i} transmit tone`);
    assert.deepEqual(c.rxTone, want.rxTone, `row ${i} receive tone`);
  });
  assert.equal(back.channels.at(-1).txHz, null, "the receive-only row stays receive only");
});

test("CSV modes map to the file's modes", () => {
  for (const [chirp, want] of [["FM", "FM"], ["NFM", "NFM"], ["AM", "AM"], ["WFM", "WFM"], ["USB", "USB"], ["LSB", "LSB"], ["CW", "CW"], ["DMR", "DMR"], ["P25", "P25"], ["NXDN", "NXDN96"], ["YSF", "YSF"], ["M17", "M17"], ["DSTAR", "DSTAR"]]) {
    const f = fromChirpCsv(CSV([row({ Mode: chirp })]));
    assert.equal(f.channels[0].mode, want, chirp);
  }
});

test("a frequency string becomes whole hertz, not a float", () => {
  const f = fromChirpCsv(CSV([row({ Frequency: "146.520000", Duplex: "-", Offset: "0.600000" })]));
  assert.equal(f.channels[0].rxHz, 146_520_000);
  assert.equal(f.channels[0].txHz, 145_920_000);
  assert.ok(Number.isInteger(f.channels[0].rxHz));
});

test("the fixture file reads and checks", async () => {
  const csv = readFileSync(new URL("./fixtures/chirp.csv", import.meta.url), "utf8");
  const f = fromChirpCsv(csv);
  assert.equal(f.channels.length, 5);
  assert.equal(check(f, { ...GALENA, modes: null }).length, 0);
  assert.equal(f.channels[0].txHz, 146_340_000, "-: the receive minus the offset");
  // The fixture's TSQL row carries its own tone (77.0 in both columns): a row whose cToneFreq is CHIRP's 88.5
  // placeholder is refused now, since reading it as "no tone" dropped a value silently.
  assert.deepEqual(f.channels[1].txTone, { type: "ctcss", tenthsHz: 770 });
  assert.deepEqual(f.channels[1].rxTone, { type: "ctcss", tenthsHz: 770 });
  assert.deepEqual(f.channels[2].txTone, { type: "dcs", code: "047", inverted: false });
  assert.deepEqual(f.channels[2].rxTone, { type: "dcs", code: "047", inverted: true }, "NR inverts the receive");
  assert.equal(f.channels[3].txHz, null, "Duplex off is receive only");
  assert.equal(f.channels[4].txHz, 144_200_000, "a blank Duplex is simplex, so the Offset column is ignored");
});

test("the default limits are exported", () => {
  assert.equal(LIMITS.format, "radio-channels");
  assert.equal(LIMITS.version, 1);
  assert.ok(LIMITS.modes.includes("M17"));
  assert.deepEqual(LIMITS.modes, MODES);
});

// ---- reviewed fixes (galena-web-reviews-1223, section 2) ----

const HEAD = toChirpCsv({ format: "radio-channels", version: 1, zones: [], channels: [] }).trim().split("\r\n")[0].split(",");

test("a split Duplex with a blank Offset is refused by its row, never a silent receive-only", () => {
  const csv = CSV([row({ Name: "Blank Split", Frequency: "146.520000", Duplex: "split", Offset: "" })]);
  assert.throws(() => fromChirpCsv(csv), /Offset/, "the row must be named in the error");
});

test("TSQL writes cToneFreq both ways, as CHIRP's TSQL column means", () => {
  // CHIRP's own CSV: a TSQL row carries the squelch tone in cToneFreq and a placeholder in rToneFreq.
  const f = fromChirpCsv(CSV([row({ Tone: "TSQL", rToneFreq: "88.5", cToneFreq: "123.0" })]));
  assert.equal(f.channels[0].rxTone.tenthsHz, 1_230);
  assert.equal(f.channels[0].txTone.tenthsHz, 1_230);
  // and the writer puts it back the same way
  const cols = Object.fromEntries(
    toChirpCsv(file([f.channels[0]])).trim().split("\r\n")[1].split(",").map((v, i) => [HEAD[i], v]));
  assert.ok(HEAD.includes("Tone"), "the writer's header was read");
  assert.equal(cols.Tone, "TSQL");
  assert.equal(cols.cToneFreq, "123.0");
  assert.equal(cols.rToneFreq, "123.0");
});

test("a receive tone alone writes Cross with ->Tone; one-sided DCS writes Cross; receive DCS writes RxDtcsCode", () => {
  const write = (c) => {
    const line = toChirpCsv(file([CH(c)])).trim().split("\r\n")[1];
    return Object.fromEntries(line.split(",").map((v, i) => [HEAD[i], v]));
  };
  const ctcss = { type: "ctcss", tenthsHz: 1_000 };
  const dcs = { type: "dcs", code: "023", inverted: false };

  const rxOnly = write({ txHz: null, rxTone: ctcss, txTone: null });
  assert.equal(rxOnly.Tone, "Cross", "a receive tone alone is a Cross row");
  assert.equal(rxOnly.CrossMode, "->Tone", "and its mode says the tone is received");

  const oneDcs = write({ txHz: 146_340_000, rxTone: null, txTone: dcs });
  assert.equal(oneDcs.Tone, "Cross", "a transmit-only DCS is a Cross row");
  assert.equal(oneDcs.CrossMode, "DTCS->", "and its mode says the code is sent only");

  const rxDcs = write({ txHz: 146_340_000, rxTone: dcs, txTone: null });
  assert.equal(rxDcs.Tone, "Cross", "a receive-only DCS is a Cross row");
  assert.equal(rxDcs.RxDtcsCode, "023", "its code is written to RxDtcsCode");
});

test("every pair of (none, CTCSS, DCS) on tx and rx round-trips to itself, and a null txHz stays null", () => {
  const ctcss = (hz) => ({ type: "ctcss", tenthsHz: hz });
  const dcs = (code, inverted = false) => ({ type: "dcs", code, inverted });
  const pairs = [
    [null, null],
    [ctcss(1_000), null], [null, ctcss(1_000)], [ctcss(1_000), ctcss(1_230)],
    [dcs("023"), null], [null, dcs("023")], [dcs("023"), dcs("047", true)],
    [ctcss(1_000), dcs("023")], [dcs("023"), ctcss(1_000)],
  ];
  for (const [txTone, rxTone] of pairs) {
    for (const txHz of [null, 146_340_000]) {
      const c = CH({ rxHz: 146_940_000, txHz, rxTone, txTone });
      const back = fromChirpCsv(toChirpCsv(file([c])));
      assert.equal(back.channels.length, 1, `${JSON.stringify(pairs)}/${txHz}: one channel comes back`);
      const r = back.channels[0];
      assert.deepEqual(r.rxTone, rxTone, `rxTone ${JSON.stringify(rxTone)} with tx ${JSON.stringify(txTone)}`);
      assert.deepEqual(r.txTone, txTone, `txTone ${JSON.stringify(txTone)} with rx ${JSON.stringify(rxTone)}`);
      assert.equal(r.txHz, txHz, "a receive-only channel stays receive-only");
    }
  }
});

// ---- reviewed lows (review-pi) ----

test("a TSQL row uses cToneFreq both ways and ignores rToneFreq", () => {
  // claude's check for 8bc49c0 replaced the earlier reading of this case: in CHIRP a TSQL row's cToneFreq IS the
  // tone, both ways, so 88.5 is a real CTCSS frequency rather than an empty column.
  const csv = CSV([row({ Name: "Placeholder", Tone: "TSQL", rToneFreq: "77.0", cToneFreq: "88.5" })]);
  const f = fromChirpCsv(csv);
  assert.deepEqual(f.channels[0].rxTone, { type: "ctcss", tenthsHz: 885 });
  assert.deepEqual(f.channels[0].txTone, { type: "ctcss", tenthsHz: 885 });
});

test("a TSQL row with an empty cToneFreq is refused", () => {
  const csv = CSV([row({ Name: "No Tone", Tone: "TSQL", cToneFreq: "" })]);
  assert.throws(() => fromChirpCsv(csv), /cToneFreq/);
});

test("L3 the digital shape agrees between FORMAT.md and check()", () => {
  const doc = readFileSync(new URL("./FORMAT.md", import.meta.url), "utf8");
  assert.match(doc, /unchecked|not checked|as the radio writes it/i,
               "FORMAT.md must say the digital block's contents are the radio's own and unchecked");
});

test("L2 shared-tests.sh searches more than one directory level", () => {
  const sh = readFileSync(new URL("../../tools/ci/shared-tests.sh", import.meta.url), "utf8");
  assert.match(sh, /shopt -s globstar|find /,
               "**/*.test.mjs needs globstar, or a test nested deeper is never run");
});

test("L4 the browser page test runs in CI rather than being skipped silently", () => {
  const yml = readFileSync(new URL("../../.github/workflows/ci.yml", import.meta.url), "utf8");
  assert.match(yml, /channels\.page\.test\.mjs/,
               "the page's wiring test must be part of GitHub Actions");
  assert.doesNotMatch(yml, /channel page skipped/,
                      "CI must not carry the gate's local skip line as its route");
});

// ---- claude check for 8bc49c0 ----

test("H1 a TSQL row whose cToneFreq is CHIRP's 88.5 placeholder means that tone both ways", () => {
  // In CHIRP a TSQL row uses cToneFreq both ways and ignores rToneFreq, so 88.5 there is the row's own tone.
  const csv = CSV([row({ Name: "Placeholder", Tone: "TSQL", rToneFreq: "77.0", cToneFreq: "88.5" })]);
  const f = fromChirpCsv(csv);
  assert.deepEqual(f.channels[0].rxTone, { type: "ctcss", tenthsHz: 885 });
  assert.deepEqual(f.channels[0].txTone, { type: "ctcss", tenthsHz: 885 });
});

test("H2 every mode in MODES round-trips to CHIRP and back", () => {
  for (const mode of MODES) {
    const c = CH({ mode });
    const back = fromChirpCsv(toChirpCsv(file([c]))).channels[0];
    assert.equal(back.mode, mode, `${mode} must come back as itself`);
  }
});

test("M3 a Power in watts is kept, never guessed into a level", () => {
  const file = fromChirpCsv(CSV([row({ Name: "Watts", Power: "5.0W" })]));
  assert.equal(file.channels[0].power, "radio");
  assert.deepEqual(file.channels[0].extra, { chirpPower: "5.0W" });
  assert.deepEqual(fromChirpCsv(toChirpCsv(file)).channels[0].extra, { chirpPower: "5.0W" }, "the text goes out and back");
  file.channels[0].power = "low";
  assert.equal(fromChirpCsv(toChirpCsv(file)).channels[0].power, "low", "a level chosen later wins");
});

test("M3 an empty Power reads as the radio's own", () => {
  const c = fromChirpCsv(CSV([row({ Name: "Empty", Power: "" })])).channels[0];
  assert.equal(c.power, "radio");
  assert.equal(c.extra, null);
});

test("H4 the page's module uses the shared format name and re-exports the shared rules", async () => {
  const mod = await import("../../tools/galena/channels.mjs");
  for (const name of ["checkChannels", "parseChannels", "serializeChannels"]) {
    assert.equal(typeof mod[name], "function", `${name} is re-exported from shared`);
  }
  const json = serialize(file([CH()]));
  // one format name: the page reads what the shared writer writes, and the shared reader reads what the page writes
  const shared = parse(json);
  assert.equal(shared.format, "radio-channels");
  assert.deepEqual(mod.parseChannels(json), shared, "the page parses the shared writer's output");
  // and a CHIRP import goes through the same rules the shared module uses
  const chirp = fromChirpCsv(toChirpCsv(file([CH({ mode: "NXDN96" })])));
  assert.doesNotThrow(() => mod.checkChannels(chirp), "the page accepts a file the shared importer produced");
});

test("L5 the page gives a clear message for a null file or one with no channels", async () => {
  const mod = await import("../../tools/galena/channels.mjs");
  assert.throws(() => mod.parseChannels("null"), /channels|channel file/,
                "JSON null must be explained, not opened as an empty page");
  assert.throws(() => mod.parseChannels(JSON.stringify({ format: "radio-channels", version: 1 })),
                /channels|channel file/,
                "a file with no channels list must say so");
});

test("L6 the gate runs the browser step only when CHANNELS_CI_IMAGE is set", () => {
  const gate = readFileSync(new URL("../../tools/ci/gate.sh", import.meta.url), "utf8");
  assert.match(gate, /runs in Actions/,
               "a host with no image should say the test runs in Actions rather than naming an unpullable default");
  assert.doesNotMatch(gate, /CHANNELS_CI_IMAGE:-mcr/,
                      "the image must be opt-in, since Actions is where the page test runs");
});
