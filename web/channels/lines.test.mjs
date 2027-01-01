// Node tests for the Lodestone web channel adapter (web/channels/lines.mjs):
//   node --test web/channels/*.test.mjs
// (A bare directory fails the same way for tools/lodestone/webflash on this Node; the glob runs.)
// No radio, no network, no dependency. The fixtures are invented channels.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import assert from "node:assert/strict";
import { fromDump, toLines, judge, LIMITS, US_BANDS, CW_ONLY } from "./lines.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const dumpText = readFileSync(join(here, "fixtures", "dump.txt"), "utf8");
const dumpLines = dumpText.split("\n").filter((l) => l && !l.startsWith("#") && l !== "end");

test("a dump reads back to the same ch and zone lines", () => {
  const file = fromDump(dumpText);
  const { lines, skipped, locked } = toLines(file);
  assert.deepEqual(skipped, []);
  assert.deepEqual(locked, []);
  assert.deepEqual(lines, dumpLines);
});

test("the file carries zones, tones, splits and extras", () => {
  const file = fromDump(dumpText);
  assert.equal(file.format, "radio-channels");
  assert.equal(file.version, 1);
  assert.equal(file.zones.length, 2);
  assert.equal(file.zones[0].name, "Local repeaters");
  assert.deepEqual(file.zones[0].members, ["c1", "c4"]);
  const byId = Object.fromEntries(file.channels.map((c) => [c.id, c]));
  assert.equal(byId.c1.rxHz, 443475000);
  assert.equal(byId.c1.txHz, 448475000);
  assert.deepEqual(byId.c1.txTone, { type: "ctcss", tenthsHz: 1000 });
  assert.deepEqual(byId.c1.rxTone, { type: "ctcss", tenthsHz: 1000 });
  assert.deepEqual(byId.c2.txTone, { type: "ctcss", tenthsHz: 1000 });
  assert.equal(byId.c2.rxTone, null);
  assert.equal(byId.c3.txHz, null);
  assert.equal(byId.c4.txHz, 431125000);
  assert.deepEqual(byId.c4.txTone, { type: "dcs", code: "023", inverted: false });
  assert.deepEqual(byId.c5.txTone, { type: "dcs", code: "731", inverted: true });
  assert.equal(byId.c5.mode, "AM");
  assert.equal(byId.c5.extra.lodestone.mode, "NAM");
  assert.equal(byId.c6.extra.lodestone.unknown.join(" "), "custom=1");
});

test("a receive-only line keeps its offset words", () => {
  const line = 'ch 7 "Odd" 146.52000 offset=+0.60000 mode=FM tone=off power=low rxonly';
  const file = fromDump(`zone 1 "Z" scan=on shown=on distance=off resume=radio dwell=radio\n${line}\n`);
  const { lines } = toLines(file);
  assert.ok(lines.includes(line));
});

test("a bare offset or busy is refused, as on the radio", () => {
  assert.throws(() => fromDump('ch 1 "Bad" 146.52000 offset mode=FM tone=off power=low'), /needs a value/);
  assert.throws(() => fromDump('ch 1 "Bad" 146.52000 offset=simplex mode=FM tone=off power=low busy'), /needs a value/);
});

test("unknown channel words survive the round trip unchanged and in order", () => {
  const line = 'ch 7 "Odd" 146.52000 offset=simplex mode=FM tone=off power=low future=2 zzz=3';
  const file = fromDump(`zone 1 "Z" scan=on shown=on distance=off resume=radio dwell=radio\n${line}\n`);
  const { lines } = toLines(file);
  assert.ok(lines.includes(line));
});

test("a frequency off the 10 Hz grid is refused, not rounded", () => {
  assert.throws(() => fromDump('ch 1 "Bad" 146.520001 offset=simplex mode=FM tone=off power=low'), /10 Hz/);
});

test("a tone outside 60.0 to 260.0 Hz is refused", () => {
  assert.throws(() => fromDump('ch 1 "Bad" 146.52000 offset=simplex mode=FM tone=999.9 power=low'), /60/);
});

test("digital modes are left out only with a message naming the channel", () => {
  const file = {
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "DMR test", rxHz: 443475000, txHz: 448475000, mode: "DMR", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  };
  const { lines, skipped } = toLines(file);
  assert.deepEqual(lines, []);
  assert.equal(skipped.length, 1);
  assert.match(skipped[0], /c1.*no digital voice/);
});

test("a channel whose ends sit in different US bands is kept receive-only with a message", () => {
  const file = {
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "Cross", rxHz: 146520000, txHz: 443475000, mode: "FM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  };
  const { lines, skipped, locked } = toLines(file);
  assert.deepEqual(skipped, []);
  assert.equal(lines.length, 1);
  assert.match(lines[0], /rxonly/);
  assert.equal(locked.length, 1);
  assert.match(locked[0], /same US amateur band/);
});

test("a channel outside every US band is kept receive-only with a message", () => {
  const file = {
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "Weather", rxHz: 162550000, txHz: null, mode: "NFM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  };
  const { lines, skipped, locked } = toLines(file);
  assert.deepEqual(skipped, []);
  assert.equal(lines.length, 1);
  assert.match(lines[0], /rxonly/);
  assert.equal(locked.length, 1);
});

test("control characters are refused in names and kept words", () => {
  const ch = (o) => ({ id: "c1", name: "A", rxHz: 146520000, txHz: 146520000, mode: "NFM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null, ...o });
  const f = (...c) => ({ format: "radio-channels", version: 1, zones: [], channels: c });
  assert.throws(() => toLines(f(ch({ name: "A\nset 1 2" }))), /control/);
  assert.throws(() => toLines(f(ch({ name: "A\x7f" }))), /control/);
  assert.throws(() => toLines(f(ch({ name: "A\u2028" }))), /control/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { step: "5\nset 1 2" } } }))), /control/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { unknown: ['custom="1"'] } } }))), /quote/);
  assert.throws(() => fromDump('ch 1 "A\nset 1 2" 146.52000 offset=simplex mode=FM tone=off power=low'), /control|unterminated/);
  assert.throws(() => fromDump('ch 1 "A" 146.52000 offset=simplex mode=FM tone=off power=low step="25 kHz"'), /quote/);
});

test("kept words with known keys are refused", () => {
  const ch = (o) => ({ id: "c1", name: "A", rxHz: 146520000, txHz: null, mode: "NFM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null, ...o });
  const f = (...c) => ({ format: "radio-channels", version: 1, zones: [], channels: c });
  for (const w of ["rxonly=off", "power=high", "tx=155.00000", "MODE=FM", "skip"]) {
    assert.throws(() => toLines(f(ch({ extra: { lodestone: { unknown: [w] } } }))), /known/, w);
  }
});

test("kept words must match the terminal's grammar", () => {
  const ch = (o) => ({ id: "c1", name: "A", rxHz: 146520000, txHz: 146520000, mode: "NFM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null, ...o });
  const f = (...c) => ({ format: "radio-channels", version: 1, zones: [], channels: c });
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { step: "bogus" } } }))), /step/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { endtone: "bogus" } } }))), /endtone/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { tail: "bogus" } } }))), /tail/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { pos: "bogus" } } }))), /pos/);
  assert.throws(() => toLines(f(ch({ txHz: null, extra: { lodestone: { offset: "offset=bogus" } } }))), /offset/);
  assert.throws(() => toLines(f(ch({ txHz: null, extra: { lodestone: { offset: "offset=split", tx: "tx=bogus" } } }))), /tx/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { busy: "yes" } } }))), /busy/);
  assert.throws(() => toLines({ format: "radio-channels", version: 1, zones: [{ name: "Z", members: ["c1"], extra: { lodestone: { number: 1, words: ["frobnicate=1"] } } }], channels: [ch({})] }), /frobnicate/);
});

test("zone word numbers match the terminal's ranges", () => {
  const z = (words) => ({ format: "radio-channels", version: 1, zones: [{ name: "Z", members: [], extra: { lodestone: { number: 1, words } } }], channels: [] });
  // crates/ferrite-app/src/term/cmd.rs: secs() takes 1..=254 (dwell) or 1..=10 (resume) with
  // or without the s, and index() takes a channel number 1..=4000.
  for (const w of ["dwell=254", "dwell=254s", "dwell=1s", "resume=10", "resume=10s", "pri1=4000", "pri2=none"]) {
    assert.doesNotThrow(() => toLines(z([w])), w);
  }
  for (const w of ["dwell=255s", "dwell=300s", "dwell=1000s", "pri1=4001", "pri2=5000"]) {
    assert.throws(() => toLines(z([w])), new RegExp(w.split("=")[0]), w);
  }
});

test("a stale NAM or priority never beats the shared field", () => {
  const ch = (o) => ({ id: "c1", name: "A", rxHz: 146520000, txHz: 146520000, mode: "FM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null, ...o });
  const f = (...c) => ({ format: "radio-channels", version: 1, zones: [], channels: c });
  const { lines } = toLines(f(ch({ extra: { lodestone: { mode: "NAM" } } })));
  assert.match(lines[0], /mode=FM/);
  const { lines: lines2 } = toLines(f(ch({ scan: false, extra: { lodestone: { priority: true } } })));
  assert.match(lines2[0], /skip/);
  assert.ok(!lines2[0].includes("priority"));
});

test("kept numbers are reserved first; bad ones are refused", () => {
  const ch = (o) => ({ id: "c1", name: "A", rxHz: 146520000, txHz: 146520000, mode: "NFM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null, ...o });
  const f = (...c) => ({ format: "radio-channels", version: 1, zones: [], channels: c });
  const { lines } = toLines(f(
    ch({ id: "new", name: "NEW" }),
    ch({ id: "old", name: "OLD", extra: { lodestone: { number: 1 } } }),
  ));
  assert.match(lines[0], /^ch 2 /);
  assert.match(lines[1], /^ch 1 /);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { number: 9999 } } }))), /9999/);
  assert.throws(() => toLines(f(ch({ extra: { lodestone: { number: 0 } } }))), /number/);
  assert.throws(() => toLines(f(
    ch({ id: "a", extra: { lodestone: { number: 3 } } }),
    ch({ id: "b", extra: { lodestone: { number: 3 } } }),
  )), /twice/);
  assert.throws(() => toLines({ format: "radio-channels", version: 1, zones: [{ name: "Z", members: [], extra: { lodestone: { number: 513 } } }], channels: [] }), /513/);
});

test("the band tables match tools/lodestone/chirp-convert.py", () => {
  const py = readFileSync(join(here, "..", "..", "tools", "lodestone", "chirp-convert.py"), "utf8");
  const table = (name) => {
    const m = new RegExp(`${name} = \\[(.*?)\\]`, "s").exec(py);
    assert.ok(m, name);
    return m[1].match(/[\d_]+/g).map((n) => Number(n.replace(/_/g, "")));
  };
  const pairs = (nums) => nums.reduce((rows, n, i) => (i % 2 ? rows[rows.length - 1].push(n) : rows.push([n])) && rows, []);
  assert.deepEqual(US_BANDS, pairs(table("US_BANDS")));
  assert.deepEqual(CW_ONLY, pairs(table("CW_ONLY")));
});

test("transmit in the 50.0 to 50.1 MHz CW-only corner goes receive-only", () => {
  const mk = (txHz) => ({
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "Six", rxHz: 50050000, txHz, mode: "FM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  });
  const inside = toLines(mk(50050000));
  assert.match(inside.lines[0], /rxonly/);
  assert.equal(inside.locked.length, 1);
  const edge = toLines(mk(50100000));
  assert.ok(!edge.lines[0].includes("rxonly"));
  assert.deepEqual(edge.locked, []);
});

test("transmit in the 144.0 to 144.1 MHz CW-only corner goes receive-only", () => {
  const mk = (txHz) => ({
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "Edge", rxHz: 144050000, txHz, mode: "FM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  });
  const inside = toLines(mk(144050000));
  assert.match(inside.lines[0], /rxonly/);
  assert.equal(inside.locked.length, 1);
  const edge = toLines(mk(144100000));
  assert.ok(!edge.lines[0].includes("rxonly"));
  assert.deepEqual(edge.locked, []);
});

test("a name longer than 16 bytes is refused", () => {
  const long = "A name far too long";
  assert.throws(() => fromDump(`ch 1 "${long}" 146.52000 offset=simplex mode=FM tone=off power=low`), /16 bytes/);
});

test("multibyte names obey the shared byte limit", () => {
  const make = (name) => ({ format: "radio-channels", version: 1, zones: [], channels: [
    { id: "c1", name, rxHz: 146520000, txHz: null, mode: "FM", rxTone: null, txTone: null,
      power: "low", scan: true, squelch: 4, digital: null, extra: null },
  ] });
  assert.doesNotThrow(() => toLines(make("é".repeat(8))));
  assert.throws(() => toLines(make("é".repeat(9))), /18 bytes, the limit is 16/);
  assert.throws(() => toLines(make("あ".repeat(10))), /30 bytes, the limit is 16/);
  const zone = make("ok");
  zone.zones = [{ name: "é".repeat(9), members: ["c1"], extra: null }];
  assert.throws(() => toLines(zone), /zone .*name is not within 16 bytes/);
});

test("judge takes only the terminal's own acceptances", () => {
  assert.equal(judge("ch 1 ...", "Channel 1 saved"), null);
  assert.equal(judge("zone 2 ...", "Zone 2 unchanged"), null);
  assert.match(judge("ch 1 ...", ""), /no reply/);
  assert.match(judge("ch 1 ...", "invalid"), /refusal/);
  assert.match(judge("ch 1 ...", "Channel 1 saved\nextra"), /not the terminal's acceptance/);
  assert.match(judge("ch 1 ...", "ok"), /not the terminal's acceptance/);
});

test("LIMITS names this radio's own bounds", () => {
  assert.equal(LIMITS.format, "radio-channels");
  assert.equal(LIMITS.maxName, 16);
  assert.equal(LIMITS.maxNameBytes, 16);
  assert.equal(LIMITS.maxChannels, 4000);
  assert.equal(LIMITS.maxZones, 512);
  assert.ok(LIMITS.modes.includes("NAM") === false);
  assert.ok(LIMITS.modes.includes("DMR") === false);
  assert.ok(Array.isArray(LIMITS.bands) && LIMITS.bands.length > 0);
});

// 200 hostile files: control characters in names and kept words, known keys smuggled into
// unknown, cross-band and CW-corner transmits, digital modes, bad numbers, bad tones. Either
// toLines refuses, or every line it writes is control-free and re-reads with no transmit the
// file did not allow. Deterministic: a seeded counter, not the clock.
test("200 hostile files write nothing the file did not allow", () => {
  const CONTROL = /[\x00-\x1f\x7f\u2028\u2029]/;
  const bands = LIMITS.bands;
  const inBands = (hz) => bands.some((b) => hz >= b.lowHz && hz <= b.highHz);
  const hostile = [
    "A\nset 1 2", "A\x7f", "A\u2028", "A\x7fB", "ok",
  ];
  const words = ["custom=1", "rxonly=off", "power=high", "tx=1", "skip", 'q="x"', "a b", "step=25kHz"];
  let seed = 20261224;
  const next = (n) => (seed = (seed * 1103515245 + 12345) & 0x7fffffff) % n;
  const pick = (arr) => arr[next(arr.length)];
  let refused = 0;
  let written = 0;
  for (let i = 0; i < 200; i++) {
    const txPick = next(5);
    const txHz = txPick === 0 ? 146520000 : txPick === 1 ? 443475000 : txPick === 2 ? 144050000 : txPick === 3 ? 162550000 : null;
    const channels = [{
      id: `c${i}`, name: pick(hostile), rxHz: pick([146520000, 443475000, 162550000, 146520001]), txHz,
      mode: pick(["FM", "NFM", "DMR", "NAM", "bogus"]), rxTone: null, txTone: null,
      power: pick(["low", "bogus"]), scan: next(2) === 0, squelch: pick([4, 7, 10, 99]),
      digital: null,
      extra: { lodestone: { unknown: [pick(words)] } },
    }];
    const file = { format: "radio-channels", version: 1, zones: [], channels };
    let out;
    try {
      out = toLines(file);
    } catch {
      refused++;
      continue;
    }
    written++;
    for (const line of out.lines) {
      assert.ok(!CONTROL.test(line), `control character in ${JSON.stringify(line)}`);
    }
    void inBands;
    const back = fromDump(out.lines.join("\n"));
    const src = channels[0];
    for (const c of back.channels) {
      if (c.txHz === null) continue;
      assert.ok(src.txHz !== null && src.txHz === c.txHz, `${c.id}: transmit ${c.txHz} the file did not allow`);
    }
  }
  assert.ok(refused > 50, `only ${refused} refused`);
  assert.ok(written > 20, `only ${written} written`);
});
