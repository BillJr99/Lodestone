// Node tests for the Lodestone web channel adapter (web/channels/lines.mjs):
//   node --test "web/channels/*.test.mjs"
// (A bare directory fails the same way for tools/lodestone/webflash on this Node; the glob runs.)
// No radio, no network, no dependency. The fixtures are invented channels.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import assert from "node:assert/strict";
import { fromDump, toLines, judge, LIMITS } from "./lines.mjs";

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

test("a channel whose ends sit in different US bands is left out with a message", () => {
  const file = {
    format: "radio-channels", version: 1, zones: [],
    channels: [
      { id: "c1", name: "Cross", rxHz: 146520000, txHz: 443475000, mode: "FM", rxTone: null, txTone: null, power: "low", scan: true, squelch: 4, digital: null, extra: null },
    ],
  };
  const { lines, skipped } = toLines(file);
  assert.deepEqual(lines, []);
  assert.equal(skipped.length, 1);
  assert.match(skipped[0], /same US amateur band/);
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
  assert.equal(LIMITS.maxChannels, 4000);
  assert.equal(LIMITS.maxZones, 512);
  assert.ok(LIMITS.modes.includes("NAM") === false);
  assert.ok(LIMITS.modes.includes("DMR") === false);
  assert.ok(Array.isArray(LIMITS.bands) && LIMITS.bands.length > 0);
});
