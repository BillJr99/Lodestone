// Node tests for the Lodestone web CHIRP adapter (web/channels/chirp.mjs):
//   node --test web/channels/*.test.mjs
// The frozen vectors are the fixtures and expected lines of tools/lodestone/tests/test_chirp_convert.py,
// copied into web/channels/fixtures. No radio, no network, no dependency.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import assert from "node:assert/strict";
import { convert, ConvertError, freq10, mhz5 } from "./chirp.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const fixture = (name) => readFileSync(join(here, "fixtures", name), "utf8");

const GENERIC_LINES = [
  'ch 1 "Simplex Test" 146.52000 offset=simplex mode=FM tone=off',
  'ch 2 "Two Meter Rptr" 146.88000 offset=-0.60000 mode=FM tone=88.5',
  'ch 3 "UHF Repeater" 446.50000 offset=-5.00000 mode=NFM txtone=123.0 rxtone=off',
  'ch 4 "Split DCS" 434.50000 offset=split tx=433.00000 mode=FM txtone=D023N rxtone=D023I',
  'ch 5 "Cross T2D" 146.61000 offset=-0.60000 mode=FM txtone=100.0 rxtone=D023N',
  'ch 6 "Skip Flag" 446.00000 offset=simplex mode=FM tone=off skip',
];

const LOWERCASE_LINES = [
  'ch 1 "Lower Case" 145.23000 offset=-0.60000 mode=FM tone=74.2',
  'ch 2 "tiny name" 446.00000 offset=simplex mode=FM tone=off',
];

const REAL_DEFAULT_LINES = [
  'ch 1 "Default Fill" 146.52000 offset=simplex mode=FM tone=off',
  'ch 2 "RX Only" 146.94000 offset=simplex mode=FM tone=off rxonly',
  'ch 3 "Two Meter Rptr" 146.88000 offset=-0.60000 mode=FM tone=88.5',
  'ch 4 "Cross R Tone" 146.61000 offset=-0.60000 mode=FM txtone=off rxtone=100.0',
  'ch 5 "Cross R DCS" 146.64000 offset=-0.60000 mode=FM txtone=off rxtone=D047N',
  'ch 6 "Cross T DCS" 146.67000 offset=-0.60000 mode=FM txtone=D054N rxtone=off',
  'ch 7 "Cross T Tone" 146.70000 offset=-0.60000 mode=FM txtone=110.9 rxtone=off',
  'ch 8 "Cross D2T" 146.73000 offset=-0.60000 mode=FM txtone=D067N rxtone=123.0',
  'ch 9 "DCS Same" 446.00000 offset=simplex mode=FM txtone=D067N rxtone=D067I',
  'ch 10 "Priority" 146.76000 offset=simplex mode=FM tone=off priority',
  'ch 11 "Short DCS" 446.02500 offset=simplex mode=FM tone=D023N',
  'ch 12 "n code" 446.05000 offset=simplex mode=FM tone=off',
];

const HEADER = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity," +
  "RxDtcsCode,CrossMode,Mode,TStep,Skip,Power,Comment";

test("the generic fixture converts to the exact ch lines", () => {
  const { text, lines, report, skipped, accepted } = convert(fixture("chirp-generic.csv"), {
    sourceName: "chirp-generic.csv",
  });
  assert.deepEqual(lines, GENERIC_LINES);
  assert.equal(text.split("\n")[0],
    "# Lodestone memory file converted from a CHIRP CSV export by web/channels");
  assert.ok(text.split("\n")[1].startsWith("# Source: chirp-generic.csv."));
  assert.equal(report[report.length - 1], "6 channel(s) converted from channel 1, 5 row(s) skipped");
  assert.equal(skipped, 5);
  assert.equal(accepted, 6);
  assert.equal(report.filter((r) => r.includes("skipped (")).length, 5);
});

test("the lowercase variant without trailing columns", () => {
  const { lines, report } = convert(fixture("chirp-lowercase.csv"));
  assert.deepEqual(lines, LOWERCASE_LINES);
  assert.equal(report[report.length - 1], "2 channel(s) converted from channel 1, 0 row(s) skipped");
});

test("the CHIRP default-filled fixture", () => {
  const { lines, report } = convert(fixture("chirp-real-defaults.csv"), {
    sourceName: "chirp-real-defaults.csv",
  });
  assert.deepEqual(lines, REAL_DEFAULT_LINES);
  assert.ok(report.some((r) => r.includes("12 channel(s) converted from channel 1, 7 row(s) skipped")));
  const reasons = report.join("; ");
  for (const why of [
    "HF channels must be simplex",
    "outside 64-1000 MHz",
    "FM below 18 MHz",
    "outside the same US amateur band",
    "CW-only sub-band",
    "Tone mode 'TSQL-R' not understood",
    "Duplex + without a usable Offset",
  ]) {
    assert.ok(reasons.includes(why), why);
  }
  assert.ok(reasons.includes("name altered ('Ünïcode名' -> 'n code')"));
  assert.equal(report.filter((r) => r.includes("skipped (")).length, 7);
});

test("each skip reason once", () => {
  const rows = [
    "0,OK Simplex,446.00000,,,,,127.3,,,,,FM,5.0,,,",
    "1,Airband RX,123.45000,,,,,127.3,,,,,FM,5.0,,,",
    "2,Cross Band,145.50000,split,435.00000,,,,,NN,,DTCS->DTCS,FM,5.0,,,",
    "3,Too Wide,146.55000,,,,,,,,,,WFM,200.0,,,",
    "4,Digital,446.10000,,,,,,,,,,DV,5.0,,,",
    "5,Odd Digits,146.520001,,,,,,,,,,FM,5.0,,,",
    "6,Loud Tone,446.00000,,,Tone,300.0,,,,,,FM,5.0,,,",
    "7,Octal Eight,446.00000,,,DTCS,,,088,NN,,DTCS->DTCS,FM,5.0,,,",
    "8,Odd Tone Word,446.00000,,,TSQLX,,,,,,,FM,5.0,,,",
    ",No Location,146.52000,,,,,127.3,,,,,FM,5.0,,,",
    "9,No Frequency,,,,,,,,,,,,,,,",
  ];
  const { lines, report } = convert(HEADER + "\n" + rows.join("\n") + "\n");
  assert.deepEqual(lines, ['ch 1 "OK Simplex" 446.00000 offset=simplex mode=FM tone=off']);
  const reasons = report.join("; ");
  for (const why of [
    "outside the same US amateur band",
    "is not FM or NFM",
    "not exact to 10 Hz",
    "CTCSS tone missing or unsupported",
    "not three octal digits",
    "Tone mode 'TSQLX' not understood",
    "no Location",
    "Frequency missing",
  ]) {
    assert.ok(reasons.includes(why), why);
  }
  assert.equal(report.filter((r) => r.includes("skipped (")).length, 10);
});

test("a name is truncated to sixteen printable bytes and quoted", () => {
  const csv = HEADER + "\n" + '1,A"b\\cd efghijklmnopq,146.52000,,,,,127.3,,,,,FM,5.0,,,\n';
  const { lines } = convert(csv);
  assert.equal(lines[0],
    'ch 1 "A\\"b\\\\cd efghijklm" 146.52000 offset=simplex mode=FM tone=off');
});

test("start numbers and the four thousand limit", () => {
  const two = HEADER + "\n" + "1,A,146.52000,,,,,127.3,,,,,FM,5.0,,,\n" +
    "2,B,446.00000,,,,,127.3,,,,,FM,5.0,,,\n";
  const { lines, report } = convert(two, { start: 3999 });
  assert.ok(lines[0].startsWith("ch 3999 "));
  assert.equal(report[report.length - 1], "2 channel(s) converted from channel 3999, 0 row(s) skipped");
  assert.throws(() => convert(two, { start: 4000 }), ConvertError);
  assert.throws(() => convert(two, { start: 0 }), ConvertError);
});

test("unusable files are refused whole", () => {
  assert.throws(() => convert(fixture("chirp-generic.csv").replace("Frequency", "Frequencia")),
    /no Frequency column/);
  assert.throws(() => convert("Name,Frequency\nA,146.52000\n"), /no Location column/);
  assert.throws(() => convert("Location,Frequency,Frequency\n1,146.52000,146.52000\n"),
    /duplicate column/);
  assert.throws(() => convert(""), /empty/);
});

test("a huge field is refused, not a traceback", () => {
  assert.throws(() => convert(HEADER + "\n1,\"" + "x".repeat(200000) + "\",146.52000\n"),
    /could not be parsed/);
});

test("an unclosed quote in a later row keeps the valid rows and lists the broken one", () => {
  const csv = HEADER + "\n"
    + "1,Good One,146.52000,,,,,127.3,,,,,FM,5.0,,,\n"
    + "2,Good Two,446.00000,,,,,127.3,,,,,FM,5.0,,,\n"
    + "3,\"unclosed,146.52000,,,,,127.3,,,,,FM,5.0,,,\n";
  const { lines, report } = convert(csv);
  assert.equal(lines.length, 2);
  assert.equal(lines[0], 'ch 1 "Good One" 146.52000 offset=simplex mode=FM tone=off');
  assert.equal(lines[1], 'ch 2 "Good Two" 446.00000 offset=simplex mode=FM tone=off');
  assert.equal(report.filter((r) => r.includes("skipped (")).length, 1);
  assert.ok(report.some((r) => r.includes("Frequency missing") || r.includes("no Location")));
});

test("frequencies stay integer tenth Hz", () => {
  assert.equal(freq10("146.52000"), 14652000);
  assert.equal(freq10("146.520000"), 14652000);
  assert.equal(freq10("146.520001"), null);
  assert.equal(freq10("abc"), null);
  assert.equal(freq10(""), null);
  assert.equal(mhz5(14652000), "146.52000");
});
