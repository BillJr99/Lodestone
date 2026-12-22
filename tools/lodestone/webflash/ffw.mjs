// Lodestone browser flasher, first slice: read a Lodestone .ffw, check it against SHA256SUMS with Web Crypto
// SHA-256, and build the bootloader write frames tools/flash.py sends. Plain JavaScript, no network, no dependency.
// The browser page (Web Serial over the K-plug cable) comes later; this module has no serial I/O.
//
// Ideas only, credited to the Hiram firmware (https://hiramfirmware.org/); no Hiram code, text or images are copied.
// Backup-first stays required: a real flash still needs the verified recovery bundle tools/flash.py and
// tools/lodestone/lodestone-install.py demand. No RF: nothing here keys a radio or touches a transmit path.

const APP_MAX = 970752;                              // tools/lodestone/checks/limits.toml flash_bytes
const BLOCK = 0x400;                                 // tools/btf.py BLOCK (the bootloader's 1 KB block)
const MODEL_OFF = 0x3E0;                             // tools/btf.py MODEL_OFF (the 32-byte model tag payload)
const CMD_HELLO = 0x0A, CMD_MODEL = 0x02, CMD_COUNT = 0x04, CMD_DATA = 0x03, CMD_END = 0x45;

export async function sha256Hex(bytes) {
  const digest = await globalThis.crypto.subtle.digest("SHA-256", bytes);
  let hex = "";
  for (const b of new Uint8Array(digest)) hex += b.toString(16).padStart(2, "0");
  return hex;
}

// A .ffw is a stored (uncompressed) zip: manifest.json first, then manifest.minisig, firmware.btf and spi/ parts.
// Only local file headers are read, which is all tools/ffw.py writes and any zip reader can open.
export function parseFfw(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const entries = new Map();
  let pos = 0;
  let first = true;
  while (pos + 30 <= bytes.length && view.getUint32(pos, true) === 0x04034B50) {
    const flags = view.getUint16(pos + 6, true);
    const method = view.getUint16(pos + 8, true);
    const size = view.getUint32(pos + 18, true);
    const uncompSize = view.getUint32(pos + 22, true);
    const nameLen = view.getUint16(pos + 26, true);
    const extraLen = view.getUint16(pos + 28, true);
    const name = new TextDecoder().decode(bytes.subarray(pos + 30, pos + 30 + nameLen));
    if (first && (name !== "manifest.json" || method !== 0)) {
      throw new Error("not a .ffw file: its first entry must be manifest.json, stored");
    }
    if (flags & 0x08) throw new Error(`${name}: a streamed entry (data descriptor) is not read here`);
    if (method !== 0) throw new Error(`${name}: a .ffw entry is stored, not compressed (method ${method})`);
    if (size === 0xFFFFFFFF || uncompSize === 0xFFFFFFFF) {
      throw new Error(`${name}: zip64 entries are not read here`);
    }
    if (size !== uncompSize) {
      throw new Error(`${name}: a stored entry's sizes differ (${size} compressed, ${uncompSize} uncompressed)`);
    }
    if (entries.has(name)) throw new Error(`duplicate .ffw entry ${name}`);
    const at = pos + 30 + nameLen + extraLen;
    if (at + size > bytes.length) {
      throw new Error(`${name}: the entry is truncated (needs ${size} bytes at ${at}, file has ${bytes.length - at})`);
    }
    entries.set(name, bytes.subarray(at, at + size));
    pos = at + size;
    first = false;
  }
  if (pos + 4 <= bytes.length && view.getUint32(pos, true) === 0x04034B50) {
    throw new Error(`not a complete .ffw file: the local header at ${pos} is truncated `
      + `(${bytes.length - pos} bytes)`);
  }
  if (first) throw new Error("not a .ffw file (not a zip)");
  const manifest = JSON.parse(new TextDecoder().decode(entries.get("manifest.json")));
  return { manifest, entries, signed: entries.has("manifest.minisig") };
}

// `sumsText` is sha256sum's format (`<hex>  <file>` or `<hex> *<file>`), as in a release SHA256SUMS. Empty: good.
export async function checkSums(name, bytes, sumsText) {
  const base = name.split(/[\\/]/).pop();
  for (const line of sumsText.split(/\r?\n/)) {
    const m = line.trim().match(/^([0-9a-fA-F]{64})\s+\*?(.+)$/);
    if (!m || (m[2] !== name && m[2] !== base)) continue;
    const got = await sha256Hex(bytes);
    if (got !== m[1].toLowerCase()) {
      return [`${base}: its SHA-256 is ${got.slice(0, 16)}..., but the checksum file says `
        + `${m[1].toLowerCase().slice(0, 16)}...: a corrupted or tampered download`];
    }
    return [];
  }
  return [`no SHA-256 line for ${base} in the checksum file`];
}

// The frames tools/flash.py sends for a .ffw's firmware.btf: HELLO, the model tag, the block count, one frame per
// 1 KB block (the last zero-padded), then END. Same order, same CRC16-XMODEM, same bytes.
export function framesFor(image) {
  const count = Math.ceil(image.length / BLOCK);
  if (count < 3 || (count - 1) * BLOCK > APP_MAX) {
    throw new Error("the padded transfer would exceed the allowed MCU application range");
  }
  const blocks = [];
  for (let i = 0; i < count; i++) {
    const block = new Uint8Array(BLOCK);
    block.set(image.subarray(i * BLOCK, (i + 1) * BLOCK));
    blocks.push(block);
  }
  const frames = [
    frame(CMD_HELLO, 0, new Uint8Array(0)),
    frame(CMD_MODEL, 0, image.subarray(MODEL_OFF, MODEL_OFF + 32)),
    frame(CMD_COUNT, 0, new Uint8Array([(count - 1) >> 8, (count - 1) & 0xFF])),
  ];
  for (let seq = 0; seq < blocks.length; seq++) frames.push(frame(CMD_DATA, seq, blocks[seq]));
  frames.push(frame(CMD_END, 0, new Uint8Array(0)));
  return frames;
}

// tools/flash.py frame(): AA cmd seq(2) len(2) data CRC16-XMODEM(cmd..data, big-endian) 55.
function frame(cmd, seq, data) {
  const body = new Uint8Array(5 + data.length);
  body[0] = cmd;
  body[1] = seq >> 8;
  body[2] = seq & 0xFF;
  body[3] = data.length >> 8;
  body[4] = data.length & 0xFF;
  body.set(data, 5);
  const crc = crc16(body);
  const out = new Uint8Array(9 + data.length);
  out[0] = 0xAA;
  out.set(body, 1);
  out[6 + data.length] = crc >> 8;
  out[7 + data.length] = crc & 0xFF;
  out[8 + data.length] = 0x55;
  return out;
}

function crc16(data) {
  let c = 0;
  for (const x of data) {
    c ^= x << 8;
    for (let i = 0; i < 8; i++) c = c & 0x8000 ? ((c << 1) ^ 0x1021) & 0xFFFF : (c << 1) & 0xFFFF;
  }
  return c;
}
