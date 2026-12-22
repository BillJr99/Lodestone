// Node tests for the browser flasher's first slice (tools/lodestone/webflash/ffw.mjs):
//   node --test tools/lodestone/webflash/
// No radio, no network, no dependency. The fixtures were made by tools/ffw.py and the expected frames by
// tools/flash.py (frame/wire_blocks/send_image's steps), so the golden bytes are the PC flasher's own.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import assert from "node:assert/strict";
import { parseFfw, sha256Hex, checkSums, framesFor } from "./ffw.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const fixture = (name) => readFileSync(join(here, "fixtures", name));
const ffwBytes = fixture("synthetic.ffw");
const sumsText = fixture("SHA256SUMS").toString("utf8");
const golden = JSON.parse(fixture("frames.json").toString("utf8"));
const { manifest, entries, signed } = parseFfw(ffwBytes);
const firmware = entries.get("firmware.btf");
const unhex = (hex) => new Uint8Array(hex.match(/../g).map((b) => parseInt(b, 16)));
const encoder = new TextEncoder();

// A minimal stored zip: local headers only, which is all parseFfw reads. `spec` sets flags or the
// compressed/uncompressed sizes for a malformed-entry test.
function storedZip(entries) {
  const parts = [];
  for (const [name, data, spec = {}] of entries) {
    const header = new Uint8Array(30);
    const v = new DataView(header.buffer);
    v.setUint32(0, 0x04034B50, true);
    v.setUint16(6, spec.flags ?? 0, true);
    v.setUint16(8, 0, true);
    v.setUint32(18, spec.size ?? data.length, true);
    v.setUint32(22, spec.uncompSize ?? data.length, true);
    v.setUint16(26, name.length, true);
    parts.push(header, encoder.encode(name), data);
  }
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) { out.set(p, at); at += p.length; }
  return out;
}

test("sha256Hex matches the standard SHA-256 vectors", async () => {
  assert.equal(await sha256Hex(new Uint8Array(0)),
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  assert.equal(await sha256Hex(new TextEncoder().encode("abc")),
    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
});

test("sha256Hex matches Python's hashlib for the fixture", async () => {
  const line = sumsText.split(/\r?\n/).find((l) => l.endsWith("synthetic.ffw"));
  assert.equal(await sha256Hex(ffwBytes), line.split(/\s+/)[0]);
  assert.equal(await sha256Hex(firmware), golden.firmwareSha256);
});

test("parseFfw reads the manifest and every entry", () => {
  assert.equal(manifest.format, "ferrite-update-1");
  assert.equal(manifest.build, "abc1234");
  assert.equal(manifest.version, "0.9.0");
  assert.equal(signed, false);
  assert.equal(firmware.length, 11264);
  assert.deepEqual([...entries.keys()].sort(), ["firmware.btf", "manifest.json", "spi/logo.bin", "spi/text-en.bin"]);
});

test("the manifest's SHA-256 matches every entry", async () => {
  for (const f of manifest.files) {
    assert.equal(await sha256Hex(entries.get(f.file)), f.sha256, f.file);
  }
});

test("checkSums takes the matching SHA256SUMS line", async () => {
  assert.deepEqual(await checkSums("synthetic.ffw", ffwBytes, sumsText), []);
  assert.deepEqual(await checkSums("download/synthetic.ffw", ffwBytes, sumsText), []);
});

test("checkSums refuses a wrong line", async () => {
  const bad = sumsText.replace(await sha256Hex(ffwBytes), "0".repeat(64));
  const problems = await checkSums("synthetic.ffw", ffwBytes, bad);
  assert.equal(problems.length, 1);
  assert.match(problems[0], /corrupted or tampered/);
  assert.equal((await checkSums("missing.ffw", ffwBytes, sumsText)).length, 1);
});

test("framesFor matches tools/flash.py byte for byte", () => {
  const frames = framesFor(firmware);
  assert.deepEqual(frames, golden.frames.map(unhex));
  assert.equal(frames.length, 15);
  for (const f of frames) {
    assert.equal(f[0], 0xAA);
    assert.equal(f[f.length - 1], 0x55);
  }
});

test("framesFor zero-pads the last block like tools/flash.py", () => {
  const frames = framesFor(firmware.subarray(0, firmware.length - 100));
  assert.deepEqual(frames, golden.framesTruncated.map(unhex));
  const last = frames[frames.length - 2];
  assert.equal(last.length, 9 + 1024);
  assert.ok(last.subarray(6 + 924, 6 + 1024).every((b) => b === 0));
});

test("framesFor refuses transfers the bootloader cannot take", () => {
  assert.throws(() => framesFor(new Uint8Array(10)), /application range/);
  assert.throws(() => framesFor(new Uint8Array(971777)), /application range/);
});

test("parseFfw refuses a file that is not a .ffw", () => {
  assert.throws(() => parseFfw(new Uint8Array([1, 2, 3, 4])), /not a \.ffw/);
});

test("parseFfw refuses a truncated .ffw", () => {
  const zip = storedZip([["manifest.json", encoder.encode('{"format":"ferrite-update-1"}')],
    ["firmware.btf", new Uint8Array(2000)]]);
  assert.throws(() => parseFfw(zip.subarray(0, zip.length - 1000)), /truncated/);
  assert.throws(() => parseFfw(ffwBytes.subarray(0, ffwBytes.length - 300)), /truncated/);
});

test("parseFfw refuses a partial local header after an entry", () => {
  // 744 leaves ten bytes of the firmware.btf header; 12137 leaves ten bytes of spi/logo.bin's.
  assert.throws(() => parseFfw(ffwBytes.subarray(0, 744)), /truncated/);
  assert.throws(() => parseFfw(ffwBytes.subarray(0, 12137)), /truncated/);
});

test("parseFfw refuses a duplicate entry", () => {
  const zip = storedZip([["manifest.json", encoder.encode('{"format":"ferrite-update-1"}')],
    ["manifest.json", encoder.encode("{}")]]);
  assert.throws(() => parseFfw(zip), /duplicate/i);
});

test("parseFfw refuses a streamed entry with a data descriptor", () => {
  const zip = storedZip([["manifest.json", encoder.encode("{}"), { flags: 0x08 }]]);
  assert.throws(() => parseFfw(zip), /descriptor|streamed/i);
});

test("parseFfw refuses a stored size that does not match", () => {
  const zip = storedZip([["manifest.json", encoder.encode("{}"), { uncompSize: 99 }]]);
  assert.throws(() => parseFfw(zip), /size|uncompressed/i);
});
