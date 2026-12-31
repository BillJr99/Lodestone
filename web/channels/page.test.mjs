// Node tests for the web channels page logic (web/channels/page.mjs):
//   node --test web/channels/*.test.mjs
// The page test imports a frozen CHIRP CSV, checks the report, and exercises the download path with
// a stub document and URL. No radio, no network, no dependency.
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import assert from "node:assert/strict";
import { looksLikeChirp, processText, download } from "./page.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const fixture = (name) => readFileSync(join(here, "fixtures", name), "utf8");

test("a CHIRP CSV is detected, converted, reported and downloaded", async () => {
  const csv = fixture("chirp-generic.csv");
  assert.equal(looksLikeChirp(csv), true);
  const r = processText(csv, "chirp-generic.csv");
  assert.equal(r.kind, "chirp");
  assert.equal(r.lines[0], 'ch 1 "Simplex Test" 146.52000 offset=simplex mode=FM tone=off');
  assert.equal(r.accepted, 6);
  assert.equal(r.skipped, 5);
  assert.ok(r.report.some((line) => line.includes("skipped (") && line.includes("outside the same US amateur band")));

  const made = [];
  const anchor = (tag) => ({
    tag, href: "", download: "", clicked: false,
    click() { this.clicked = true; },
  });
  const doc = {
    createElement: anchor,
    body: { appendChild: (el) => made.push(el), removeChild: () => {} },
  };
  const url = { createObjectURL: () => "blob:channels", revokeObjectURL: () => {} };
  const blob = download("lodestone-channels.txt", r.text, doc, url);
  assert.equal(made.length, 1);
  assert.equal(made[0].tag, "a");
  assert.equal(made[0].download, "lodestone-channels.txt");
  assert.equal(made[0].href, "blob:channels");
  assert.equal(made[0].clicked, true);
  assert.equal(await blob.text(), r.text);
});

test("a CHIRP CSV with quoted header names is detected and converted", () => {
  const csv = '"Location","Name","Frequency","Duplex","Offset","Tone","rToneFreq","cToneFreq",'
    + '"DtcsCode","DtcsPolarity","RxDtcsCode","CrossMode","Mode","TStep","Skip","Power","Comment"\n'
    + '"0","Quoted Header","146.52000","","","","127.3","","","","","","FM","5.0","",""\n';
  assert.equal(looksLikeChirp(csv), true);
  const r = processText(csv, "quoted.csv");
  assert.equal(r.kind, "chirp");
  assert.equal(r.lines.length, 1);
  assert.equal(r.lines[0], 'ch 1 "Quoted Header" 146.52000 offset=simplex mode=FM tone=off');
});

test("a Lodestone dump is detected and round trips through the radio's own lines", () => {
  const dump = fixture("dump.txt");
  assert.equal(looksLikeChirp(dump), false);
  const r = processText(dump, "dump.txt");
  assert.equal(r.kind, "dump");
  assert.equal(r.lines.length, 8);
  assert.equal(r.skipped, 0);
  assert.equal(r.report.length, 0);
  const dumped = r.text.trim().split("\n").filter((l) => l && !l.startsWith("#"));
  const original = dump.split("\n").filter((l) => l && !l.startsWith("#") && l !== "end");
  assert.deepEqual(dumped, original);
});

test("a dump with a mode the radio has no name for is refused, not dropped", () => {
  const dump = 'ch 1 "DMR" 443.47500 offset=-5.00000 mode=DMR tone=off power=low\n';
  assert.throws(() => processText(dump, "dump.txt"), /mode DMR/);
});

test("a broken file is reported, not downloaded", () => {
  assert.throws(() => processText("Name,Frequency\nA,146.52000\n"), /no Location column/);
  assert.throws(() => processText('ch 1 "Bad" 146.520001 offset=simplex mode=FM tone=off power=low\nend\n'), /10 Hz/);
});

test("the page shows a plain serving sentence when its module does not load", () => {
  const html = readFileSync(join(here, "index.html"), "utf8");
  assert.match(html, /id="fallback"/);
  assert.match(html, /repository root/);
  assert.match(html, /python3 -m http\.server 8000 --bind 127\.0\.0\.1/);
  assert.match(html, /127\.0\.0\.1:8000\/web\/channels\//);
  assert.match(html, /getElementById\("fallback"\)/);
  assert.match(html, /fallback\.hidden = true/);
});

test("no file in web/channels holds an http or https address", () => {
  for (const name of readdirSync(here)) {
    if (!name.endsWith(".mjs") && !name.endsWith(".html")) continue;
    const text = readFileSync(join(here, name), "utf8");
    assert.ok(!/https?:\/\//.test(text), `${name} names an outside address`);
  }
});
