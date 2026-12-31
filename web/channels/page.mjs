// The web channels page logic: pick apart a CHIRP CSV or a Lodestone dump, check it, and hand the
// memory file to the browser as a download. Nothing leaves the page: no network, no packages.
//
// The CHIRP half is chirp.mjs, written fresh from tools/lodestone/chirp-convert.py. The dump half
// is lines.mjs, the radio's own `ch` and `zone` lines. Both report every row they leave out, so the
// page can list the reasons instead of dropping rows silently.

import { convert } from "./chirp.mjs";
import { fromDump, toLines } from "./lines.mjs";

/// Whether the text is a CHIRP CSV export: its first line is a comma-separated header with a
/// Frequency column. A dump line has no comma, so the two never mix; a CSV missing a column is left
/// for convert to refuse by name.
export function looksLikeChirp(text) {
  const first = String(text ?? "").replace(/^\uFEFF/, "").split(/\r?\n/, 1)[0] || "";
  if (!first.includes(",")) return false;
  return first.split(",").map((s) => s.trim().toLowerCase()).includes("frequency");
}

/// A Lodestone dump's `ch` and `zone` lines, checked against the radio's own limits and the US bands.
export function processDump(text) {
  return toLines(fromDump(text));
}

/// The whole page in one call: detect the input, convert it, and return what the page shows and
/// downloads. `report` names every skipped or receive-only row; `text` is the memory file.
export function processText(text, sourceName) {
  if (looksLikeChirp(text)) {
    const r = convert(text, { sourceName });
    return {
      kind: "chirp",
      lines: r.lines,
      text: r.text,
      report: r.report,
      skipped: r.skipped,
      accepted: r.accepted,
    };
  }
  const r = processDump(text);
  return {
    kind: "dump",
    lines: r.lines,
    text: `# Lodestone memory file from web/channels (${sourceName})\n${r.lines.join("\n")}\n`,
    report: [...r.skipped, ...r.locked],
    skipped: r.skipped.length,
    accepted: r.lines.length,
  };
}

/// Hand `text` to the browser as `filename`. `doc` and `url` are injected so the Node test can
/// check the anchor and the blob; the page passes nothing and uses the globals.
export function download(filename, text, doc = globalThis.document, url = globalThis.URL) {
  const blob = new Blob([text], { type: "text/plain" });
  const href = url.createObjectURL(blob);
  const a = doc.createElement("a");
  a.href = href;
  a.download = filename;
  doc.body.appendChild(a);
  a.click();
  doc.body.removeChild(a);
  url.revokeObjectURL(href);
  return blob;
}
