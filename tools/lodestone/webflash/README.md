# Lodestone web flash (first slice)

> [!CAUTION]
> UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.

The first slice of a no-install browser flasher: a plain JavaScript module that reads a Lodestone `.ffw`,
checks it against a release `SHA256SUMS` with Web Crypto SHA-256, and builds the same bootloader write frames
`tools/flash.py` sends. No network, no dependency, no serial I/O and no page; the Web Serial page over the
K-plug USB cable (Chrome or Edge) comes in a later slice.

Ideas only, credited to the Hiram firmware (https://hiramfirmware.org/); no Hiram code, text or images are
copied. Nothing here talks to a radio and nothing here transmits.

## Use

```js
import { parseFfw, sha256Hex, checkSums, framesFor } from "./ffw.mjs";

const bytes = new Uint8Array(await file.arrayBuffer());
const { manifest, entries, signed } = parseFfw(bytes);      // stored zip: manifest.json first
const problems = await checkSums(file.name, bytes, sumsText); // [] when the SHA256SUMS line matches
const frames = framesFor(entries.get("firmware.btf"));       // HELLO, model, count, data..., END
```

`framesFor(image)` takes the `.ffw`'s `firmware.btf` bytes and returns the frames in `tools/flash.py`
`send_image`'s order, byte for byte: `AA cmd seq(2) len(2) data CRC16-XMODEM 55`, 1 KB blocks with the last
zero-padded, the count sent as `blocks - 1`. It refuses a transfer past the 970,752-byte MCU application
limit. `sha256Hex` uses `globalThis.crypto.subtle`, so it runs in a secure browser context and in Node.

## Backup first stays required

This slice only reads and checks; it writes nothing. A real flash still needs a verified same-radio recovery
bundle, as `tools/flash.py` and `tools/lodestone/lodestone-install.py` require. The browser page must keep
that rule: no backup, no write.

## Tests

```
node --test tools/lodestone/webflash/
```

The fixtures under `fixtures/` were made by `tools/ffw.py`; the expected frames were made by `tools/flash.py`
itself, so the test compares against the PC flasher's bytes. On Node 22 the directory argument is a glob,
so name the file or use `node --test tools/lodestone/webflash/*.test.mjs`.
