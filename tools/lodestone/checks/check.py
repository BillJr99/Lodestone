#!/usr/bin/env python3
"""Offline release gates. Diagnostics identify files and rules, never matched text."""
import argparse
from datetime import date
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import runpy
import struct
import subprocess
import sys
import tomllib
from urllib.parse import unquote
import xml.etree.ElementTree as ET
import zlib


HERE = Path(__file__).resolve().parent
GENERATED = {".git", ".dockrun-out", ".gradle", ".venv", "__pycache__", "target", "dist", "out"}
KEY_NAME = re.compile(
    r"^(?:id_(?:rsa|dsa|ecdsa|ed25519)(?!\.pub$)|(?:credentials|client_secret|service.account)(?:[.-].*)?\.json|"
    r"signing\.properties|[^/]+\.(?:key|pem|p12|pfx|jks|keystore))$", re.I
)
SECRET = re.compile(
    rb"-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----|"
    rb"(?:AKIA|ASIA)[A-Z0-9]{16}|gh[opusr]_[A-Za-z0-9]{30,}|"
    rb"github_pat_[A-Za-z0-9_]{40,}|(?:sk-proj-|sk-ant-)[A-Za-z0-9_-]{30,}"
)
HOST = re.compile(r"\b(?:[a-z0-9-]+\.local|ec2-[\w.-]+\.amazonaws\.com)\b", re.I)
HOME = re.compile(r"(?<![\w./-])(?:/home/|/Users/|[A-Z]:\\Users\\)[\w.-]+", re.I)
BRAND = re.compile(r"(?:ferrite.*(?:logo|wordmark)|(?:logo|wordmark).*ferrite)", re.I)
ENV_MARKER = "." + "env"
LOCAL_ONLY = ("local-signing", "local-scripts")  # ignored folders of one checkout: never tracked, never opened


def files(root):
    """Return relative names and describe the inventory used."""
    marker = root / ".git"
    if marker.is_dir() or (marker.is_file() and subprocess.run(
        ["git", "rev-parse", "--git-dir"], cwd=root,
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    ).returncode == 0):
        result = subprocess.check_output(["git", "ls-files", "-z"], cwd=root)
        return sorted(set(os.fsdecode(result).split("\0")) - {""}), "Git index"
    paths = []
    for directory, dirs, names in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in GENERATED and not (Path(directory) == root and d in LOCAL_ONLY))
        paths.extend((Path(directory) / n).relative_to(root).as_posix() for n in names if n != ".git")
    return sorted(paths), "copied source tree"


def safe_file(root, name):
    path = root / name
    if path.is_symlink() or not path.resolve().is_relative_to(root):
        raise ValueError(f"{name} is a symlink or outside the source tree")
    return path


def protected_name(leaf):
    return bool(KEY_NAME.fullmatch(leaf)) or leaf.startswith(ENV_MARKER)


def private_patterns(root):
    """Read info/leak-patterns.txt from the clone's shared git folder, one regex per line.

    The file is never tracked, and neither its patterns nor the text they match are printed.
    Returns the patterns and a phrase that says whether they were used.
    """
    try:
        common = subprocess.check_output(["git", "rev-parse", "--git-common-dir"], cwd=root,
                                         stderr=subprocess.DEVNULL, text=True).strip()
        lines = (root / common / "info" / "leak-patterns.txt").read_text(encoding="utf-8").splitlines()
    except (OSError, subprocess.CalledProcessError):
        lines = []
    lines = [line.strip() for line in lines if line.strip()]
    if not lines:
        return [], "private patterns file missing or empty, private host names NOT checked"
    try:
        return [re.compile(line, re.I) for line in lines], f"{len(lines)} private patterns used"
    except re.error:
        raise ValueError("the private patterns file has a line that is not a valid regex") from None


def hygiene(root, names, private=()):
    findings = []
    blocked = set()
    for name in names:
        if PurePosixPath(name).parts[0].lower() in LOCAL_ONLY:
            findings.append(f"{name}: local-only folder must not be tracked")
            continue
        leaf = PurePosixPath(name).name
        if protected_name(leaf):
            blocked.add(name)
            if leaf != ENV_MARKER + ".example":
                findings.append(f"{name}: credential-like filename")
    if findings:
        return findings
    for name in names:
        if name in blocked:
            continue
        path = safe_file(root, name)
        if not path.is_file():
            continue
        data = path.read_bytes()
        if SECRET.search(data):
            findings.append(f"{name}: credential pattern")
        if private:
            text = data.decode("utf-8", "replace")
            if any(pattern.search(text) for pattern in private):
                findings.append(f"{name}: private pattern")
        if path.suffix.lower() == ".md":
            doc = data.decode("utf-8")
            for pattern, label in ((HOST, "machine hostname"), (HOME, "literal home path")):
                if pattern.search(doc):
                    findings.append(f"{name}: {label}")
            if chr(0x2014) in doc:
                findings.append(f"{name}: em dash")
    return findings


def trademark(root, names):
    issues = [f"{name}: Ferrite logo or wordmark asset" for name in names if
              Path(name).suffix.lower() in {".png", ".svg", ".webp", ".ico", ".jpg", ".jpeg", ".bmp", ".gif", ".bin", ".ttf", ".otf", ".woff", ".woff2"}
              and (BRAND.search(name) or name.startswith("assets/logo/"))]
    notice = "Required Notice: Copyright 2026 Alex Harvey (https://ferritefw.dev)"
    if notice not in safe_file(root, "LICENSE.md").read_text(encoding="utf-8").splitlines():
        issues.append("LICENSE.md: Required Notice missing or modified")
    readme = safe_file(root, "README.md").read_text(encoding="utf-8")
    if not all(re.search(pattern, readme, re.I) for pattern in (
        r"unofficial build", r"(?:built from|based on) Ferrite", r"not supported by (?:the )?Ferrite"
    )):
        issues.append("README.md: unofficial Ferrite build and support disclaimer required")
    return issues


REFERENCE = re.compile(r"(?<![\w/.-])((?:tools|docs|crates|companion|firmware|digimodes|drivers|sim|reader|restorer|\.github)/[\w./-]+)")
LINK = re.compile(r"(!?)\[[^\]\n]*\]\((?:<([^>]+)>|([^\s)]+))(?:\s+[\"'][^\n]*[\"'])?\)")
INLINE_PATH = re.compile(r"`((?:LODESTONE_VERSION|[\w-]+\.(?:md|sh|py|toml|yml)))`")
BUILTIN_CARGO = {"build", "test", "run", "clippy", "nextest", "check", "doc", "fmt", "install"}


def valid_png(data):
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        return False
    offset = 8
    compressed = bytearray()
    width = height = channels = depth = 0
    interlace = 0
    palette = False
    while offset + 12 <= len(data):
        length, kind = struct.unpack_from(">I4s", data, offset)
        end = offset + 8 + length
        if end + 4 > len(data):
            return False
        chunk = data[offset + 8:end]
        if zlib.crc32(kind + chunk) != struct.unpack_from(">I", data, end)[0]:
            return False
        if offset == 8 and kind != b"IHDR":
            return False
        if kind == b"IHDR":
            if offset != 8 or length != 13:
                return False
            width, height, depth, colour, compression, filtering, interlace = struct.unpack(">IIBBBBB", chunk)
            channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}.get(colour, 0)
            allowed_depths = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
            if not width or not height or not channels or depth not in allowed_depths[colour] or compression or filtering or interlace > 1:
                return False
        if kind == b"PLTE":
            if palette or compressed or colour in (0, 4) or length % 3 or not 3 <= length <= 768:
                return False
            palette = True
        if kind == b"IDAT":
            if colour == 3 and not palette:
                return False
            compressed.extend(chunk)
        offset = end + 4
        if kind == b"IEND":
            if length or offset != len(data) or not compressed:
                return False
            passes = [(0, 0, 1, 1)]
            if interlace:
                passes = [(0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4),
                          (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2)]
            rows = []
            for x, y, dx, dy in passes:
                w = (width - x + dx - 1) // dx
                h = (height - y + dy - 1) // dy
                if w > 0 and h > 0:
                    rows.append(((w * channels * depth + 7) // 8 + 1, h))
            expected = sum(size * count for size, count in rows)
            if expected > 32 * 1024 * 1024:
                return False
            try:
                decoder = zlib.decompressobj()
                pixels = decoder.decompress(compressed, expected + 1)
            except zlib.error:
                return False
            if not decoder.eof or decoder.unused_data or len(pixels) != expected:
                return False
            cursor = 0
            for size, count in rows:
                if any(pixels[i] > 4 for i in range(cursor, cursor + size * count, size)):
                    return False
                cursor += size * count
            return True
    return False


def readme_integrity(root, names):
    tracked = set(names)
    dirs = {p.as_posix() for name in names for p in PurePosixPath(name).parents}
    readme = safe_file(root, "README.md").read_text(encoding="utf-8")
    paths = set(REFERENCE.findall(readme)) | set(INLINE_PATH.findall(readme))
    images = set()
    for image, quoted, bare in LINK.findall(readme):
        address = quoted or bare
        if address.startswith(("#", "//")) or re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", address):
            continue
        path = unquote(address.split("#", 1)[0])
        paths.add(path)
        if image:
            images.add(path)
    issues = []
    for path in sorted(paths):
        normalized = PurePosixPath(path.rstrip("/.")).as_posix()
        if normalized not in tracked | dirs or not (root / normalized).exists():
            issues.append(f"{path}: README path missing")
    for path in sorted(images):
        if path in tracked and not valid_png(safe_file(root, path).read_bytes()):
            issues.append(f"{path}: README image is not a valid PNG")
    recipes = set(re.findall(r"^([a-z][\w-]*)(?:\s[^:\n]*)?:", (root / "justfile").read_text(), re.M))
    aliases = tomllib.loads((root / ".cargo/config.toml").read_text()).get("alias", {})
    for command, available in (("just", recipes), ("cargo", set(aliases) | BUILTIN_CARGO)):
        used = set(re.findall(r"(?:`|^|[;&|]\s*)"+command+r" ([a-z][\w-]*)", readme, re.M))
        issues += [f"{command} {name}: README command missing" for name in sorted(used - available)]
    credits_body = readme.partition("# Credits and licences")[2]
    if not all(re.search(r"\b" + credit + r"\b", credits_body, re.I)
               for credit in ("Ferrite", "SPARK")):
        issues.append("README.md: Credits must name Ferrite and SPARK")
    if "crates/ferrite-app/src/screens/rxdiag.rs" in tracked:
        if not all(re.search(r"\b" + credit + r"\b", credits_body, re.I)
                   for credit in ("RX diagnostics", "SP3ARK", "SPARK")):
            issues.append("README.md: Credits must name RX diagnostics, SPARK, and SP3ARK")
    if "crates/ferrite-app/src/packs.rs" in tracked or "tools/lodestone/checks/credits.toml" in tracked:
        issues += credits_toml_check(root, tracked)
    issues += vendored_credits(root, tracked, credits_body)
    issues += natural_earth_credit(root, credits_body)
    issues += satellite_data_credit(root, tracked, credits_body)
    return issues, f"{len(paths)} paths, {len(images)} PNGs, recipes, aliases and credits"


PACK_CREDIT_USE = "frequency data only, no text copied"


def credits_toml_check(root, tracked):
    """Validate tools/lodestone/checks/credits.toml schema and dates when channel packs are present."""
    rel = "tools/lodestone/checks/credits.toml"
    if rel not in tracked or not (root / rel).is_file():
        return [f"{rel}: missing"]
    try:
        doc = tomllib.loads(safe_file(root, rel).read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as error:
        return [f"{rel}: {error}"]
    sources = doc.get("source")
    if not isinstance(sources, list) or not sources:
        return [f"{rel}: missing [[source]] entries"]
    issues = []
    for idx, src in enumerate(sources, 1):
        if not isinstance(src, dict):
            issues.append(f"{rel}: source[{idx}] must be a table")
            continue
        for key in ("name", "url", "row"):
            val = src.get(key)
            if not isinstance(val, str) or not val.strip():
                issues.append(f"{rel}: source[{idx}] missing or empty {key}")
        if not isinstance(src.get("edition"), str):
            issues.append(f"{rel}: source[{idx}] missing edition key")
        if src.get("use") != PACK_CREDIT_USE:
            issues.append(f"{rel}: source[{idx}] use must be {PACK_CREDIT_USE!r}")
        accessed = src.get("accessed")
        if not isinstance(accessed, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", accessed):
            issues.append(f"{rel}: source[{idx}] missing or invalid accessed date")
        else:
            try:
                date.fromisoformat(accessed)
            except ValueError:
                issues.append(f"{rel}: source[{idx}] invalid accessed date {accessed!r}")
        if any(isinstance(src.get(k), str) and "pmr446" in src[k].lower() for k in ("name", "url", "row")):
            issues.append(f"{rel}: source[{idx}] must not include PMR446")
    return issues


PARENT_COMMIT = "1c5b596f83c9de582072da9efa813970993a7a12"
PARENT_SPEAKER_EXPRS = {
    "bcast.rs": ["(slot_heard || si_heard) && !self.muted"],
    "beep.rs": ["true", "false", "true", "false", "true", "false"],
    "cmd.rs": ["false"],
    "counter.rs": ["false", "false"],
    "crossband.rs": ["false", "false", "spk"],
    "hf.rs": ["false", "ok.is_ok() && !self.muted", "ok && !self.muted", "!self.muted"],
    "sat.rs": ["false", "false", "hear", "false"],
    "scope.rs": ["false"],
    "tune.rs": ["self.si_heard && !self.muted"],
    "tx.rs": ["false", "sending && heard"],
}
PARENT_BCAST_AUDIO_EXPRS = {
    "scope.rs": ["false", "heard", "false"],
    "tick.rs": ["false", "audio_chip.is_some()"],
}
EXPECTED_SPEAKER_WHYS = {
    "bcast.rs": [("Why::Bcast", "Why::Slot(", "Why::Off")],
    "cmd.rs": ["Why::Off"],
    "counter.rs": ["Why::Off", "Why::Off"],
    "crossband.rs": ["Why::Off", "Why::Off", "Why::Xb"],
    "hf.rs": ["Why::Off", "Why::Hf", "Why::Hf", "Why::Hf"],
    "sat.rs": ["Why::Off", "Why::Off", "Why::Sat", "Why::Off"],
    "scope.rs": ["Why::Off"],
    "tune.rs": ["Why::Bcast"],
    "tx.rs": ["Why::Off", "Why::Tx"],
}
EXPECTED_SPEAKER_AMP_WHYS = {
    "crossband.rs": ["Why::Xb"],
    "sat.rs": ["Why::Sat"],
}
MAPPED_WHY_RE = re.compile(r"\bWhy::(?:Off|Slot\(|Bcast|Beep|Hf|Xb|Sat|Tx)\b")


def _check_mapped_why(why_arg, expected):
    """Return None if `why_arg` matches the exact expected `Why` mapping, else an error detail."""
    found = set(MAPPED_WHY_RE.findall(why_arg))
    if isinstance(expected, tuple):
        missing = [tok for tok in expected if tok not in why_arg]
        extra = sorted(found - set(expected))
        if missing or extra:
            return f"{why_arg!r} missing {missing} or unexpected {extra}"
        return None
    if expected == "Why::Off":
        if why_arg.strip() != "Why::Off":
            return f"{why_arg!r} != 'Why::Off'"
        return None
    extra = sorted(found - {expected, "Why::Off"})
    if expected not in why_arg or extra:
        return f"{why_arg!r} must use {expected} (got unexpected {extra})"
    return None


def _extract_calls(src, prefix, skip_fn_def=False):
    """Return balanced argument strings for every call matching `prefix` (`foo(`)."""
    out = []
    pos = 0
    while True:
        idx = src.find(prefix, pos)
        if idx < 0:
            break
        if idx > 0 and (src[idx - 1].isalnum() or src[idx - 1] == "_"):
            pos = idx + len(prefix)
            continue
        if skip_fn_def and src[max(0, idx - 10):idx].rstrip().endswith("fn"):
            pos = idx + len(prefix)
            continue
        start = idx + len(prefix)
        i = start
        depth = 1
        while i < len(src) and depth > 0:
            c = src[i]
            if c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
            i += 1
        if depth == 0:
            out.append((idx, src[start:i - 1]))
        pos = start
    return out


def _split_top_args(arg_str):
    """Split top-level comma-separated arguments respecting parentheses/braces/brackets."""
    parts = []
    cur = []
    depth = 0
    for c in arg_str:
        if c in "({[":
            depth += 1
        elif c in ")}]":
            depth -= 1
        elif c == "," and depth == 0:
            parts.append(" ".join("".join(cur).split()))
            cur = []
            continue
        cur.append(c)
    parts.append(" ".join("".join(cur).split()))
    return parts


def _read_parent_radio(root, fname, parent_reader):
    rel = f"firmware/src/tasks/radio/{fname}"
    if parent_reader is not None:
        return parent_reader(rel)
    if (root / ".git").exists():
        res = subprocess.run(
            ["git", "-C", str(root), "show", f"{PARENT_COMMIT}:{rel}"],
            capture_output=True, text=True,
        )
        if res.returncode == 0:
            return res.stdout
    return None


def _rxdiag_files_text(root, names):
    """Read relevant tracked `.rs` files under `firmware/` and `crates/` safely."""
    texts = {}
    for name in names:
        if (name.startswith("firmware/") or name.startswith("crates/")) and name.endswith(".rs"):
            p = safe_file(root, name)
            if p.is_file():
                texts[name] = p.read_text(encoding="utf-8")
    return texts


def rxdiag_firmware_checks(root, names, parent_reader=None):
    """Verify RX route atomic publication, speaker mapping, and reader confinement rules."""
    tracked = set(names)
    if "crates/ferrite-core/src/rxroute.rs" not in tracked:
        return [], "rxroute not present"
    texts = _rxdiag_files_text(root, names)
    issues = []
    radio_dir = "firmware/src/tasks/radio/"

    def get(rel):
        return texts.get(rel, "")

    tick = get(radio_dir + "tick.rs")
    tx = get(radio_dir + "tx.rs")
    mod = get(radio_dir + "mod.rs")
    scope = get(radio_dir + "scope.rs")
    xb = get(radio_dir + "crossband.rs")
    cmd = get(radio_dir + "cmd.rs")
    tune = get(radio_dir + "tune.rs")
    beep = get(radio_dir + "beep.rs")
    sat = get(radio_dir + "sat.rs")
    hf = get(radio_dir + "hf.rs")
    ui = get("firmware/src/tasks/ui.rs")
    msg = get("crates/ferrite-core/src/msg.rs")

    # 1. Writer call sites in radio task.
    for tok in ("self.route.begin()", ".sample(", ".withdraw(", ".tone(", ".noise("):
        if tok not in tick:
            issues.append(f"{radio_dir}tick.rs: missing {tok}")
    if ".sample(" not in scope:
        issues.append(f"{radio_dir}scope.rs: missing .sample(")
    if ".sample(" not in xb:
        issues.append(f"{radio_dir}crossband.rs: missing .sample(")
    if ".withdraw(" not in cmd:
        issues.append(f"{radio_dir}cmd.rs: missing .withdraw(")
    if ".withdraw(" not in tune:
        issues.append(f"{radio_dir}tune.rs: missing .withdraw(")

    # 2. mod.rs command begin, send_if_modified store, and forbidden forms.
    command = re.search(r"Either4::First\(c\)\s*=>\s*\{(.*?)r\.cmd\(c\)", mod, re.S)
    plain = command and re.fullmatch(r"\s*r\.route_begin\(\);\s*", command.group(1))
    # TX plan metadata does not retune. DigiKey needs the preceding RX epoch to validate
    # its one-use permit, then invalidates the route before taking the transmit path.
    # Nearby lease checks and releases only arbitrate with Storage. They never change the receive route.
    digi = command and re.search(
        r"if !matches!\(c, RadioCmd::DigiKey \{ \.\. \} \| RadioCmd::TxPlan \{ \.\. \}"
        r"(?:\s*\| RadioCmd::NearbyCheck \{ \.\. \} \| RadioCmd::NearbyRelease\(_\))?\)\s*"
        r"\{\s*r\.route_begin\(\);\s*\}\s*$", command.group(1),
    )
    if not plain and not digi:
        issues.append(f"{radio_dir}mod.rs: missing route_begin() before r.cmd()")
    if digi and not re.search(
        r"fn digi_key\([^)]*\)\s*\{.*?self\.route_begin\(\);\s*self\.digi_tx = [^;]*;\s*self\.transmit\(",
        tx, re.S,
    ):
        issues.append(f"{radio_dir}tx.rs: DigiKey must invalidate the receive route before transmit")
    if "let snap" in mod:
        issues.append(f"{radio_dir}mod.rs: forbidden `let snap`")
    send_blk = re.search(r"live\.send_if_modified\s*\(\|[^|]+\|\s*\{(.*?)\n\s*\}\);", mod, re.S)
    if not send_blk:
        issues.append(f"{radio_dir}mod.rs: missing live.send_if_modified block")
    else:
        body = send_blk.group(1)
        if "ROUTE.store" not in body or "r.route.into_word()" not in body:
            issues.append(f"{radio_dir}mod.rs: send_if_modified must store r.route.into_word() to ROUTE")
        if "*v = Some(r.live)" not in body or "r.live.into_word" in mod:
            issues.append(f"{radio_dir}mod.rs: send_if_modified must store r.live only (no into_word on r.live)")
    boot_m = re.search(r"let live = LIVE\.sender\(\);\s*\n\s*live\.send\(r\.live\);", mod)
    if not boot_m or mod.count("ROUTE.store") != 1:
        issues.append(f"{radio_dir}mod.rs: ROUTE.store must appear only once in send_if_modified (not at boot)")

    # 3. amp_only & SPEAKER_ON & keyed AMP_EN[1] removal.
    amp_hdr = re.search(r"fn amp_only\b[^{]*\{", tune)
    amp_body = ""
    if amp_hdr:
        i = amp_hdr.end()
        d = 1
        while i < len(tune) and d > 0:
            if tune[i] == "{":
                d += 1
            elif tune[i] == "}":
                d -= 1
            i += 1
        amp_body = tune[amp_hdr.end():i - 1] if d == 0 else ""
    if not amp_body or "SPEAKER_ON.store" not in amp_body:
        issues.append(f"{radio_dir}tune.rs: amp_only must store SPEAKER_ON")
    if "AMP_EN[1].write" in sat:
        issues.append(f"{radio_dir}sat.rs: raw AMP_EN[1].write left (use speaker_amp)")
    if "AMP_EN[1].write" in xb:
        issues.append(f"{radio_dir}crossband.rs: raw AMP_EN[1].write left (use speaker_amp)")
    if "self.speaker_amp(" not in sat or "self.speaker_amp(" not in xb:
        issues.append("sat.rs and crossband.rs: must call self.speaker_amp(")
    if re.search(r"(?<!self\.)\bspeaker\(", beep) or "self.speaker(" in beep:
        issues.append(f"{radio_dir}beep.rs: speaker( left in beep.rs (use self.amp_only)")

    # 4. speaker_calls_unchanged, bcast_audio heard parity, & speaker_why_mapped across every radio file.
    for fname, baked in PARENT_SPEAKER_EXPRS.items():
        cur_src = get(radio_dir + fname)
        if not cur_src:
            continue
        parent_src = _read_parent_radio(root, fname, parent_reader)
        if parent_src is not None:
            expected_exprs = [" ".join(a.split()) for _, a in _extract_calls(parent_src, "speaker(", skip_fn_def=True)]
        else:
            expected_exprs = baked

        if fname == "beep.rs":
            amp_calls = [" ".join(a.split()) for _, a in _extract_calls(cur_src, "self.amp_only(")]
            if amp_calls != expected_exprs:
                issues.append(f"{radio_dir}beep.rs: amp_only calls {amp_calls} != parent speaker calls {expected_exprs}")
            continue

        spk_calls = _extract_calls(cur_src, "self.speaker(")
        actual_exprs = []
        expected_whys = EXPECTED_SPEAKER_WHYS.get(fname, [])
        for idx, (_, arg_str) in enumerate(spk_calls):
            parts = _split_top_args(arg_str)
            if len(parts) != 2:
                issues.append(f"{radio_dir}{fname}: self.speaker must take (EXPR, WHY)")
                continue
            expr, why = parts
            actual_exprs.append(expr)
            if idx < len(expected_whys):
                err = _check_mapped_why(why, expected_whys[idx])
                if err:
                    issues.append(f"{radio_dir}{fname}: speaker#{idx} {err}")
            elif not MAPPED_WHY_RE.search(why):
                issues.append(f"{radio_dir}{fname}: speaker why {why!r} is not a mapped Why variant")
        if actual_exprs != expected_exprs:
            issues.append(f"{radio_dir}{fname}: speaker_calls_unchanged mismatch {actual_exprs} != {expected_exprs}")

        amp_whys = EXPECTED_SPEAKER_AMP_WHYS.get(fname, [])
        for idx, (_, arg_str) in enumerate(_extract_calls(cur_src, "self.speaker_amp(")):
            parts = _split_top_args(arg_str)
            if len(parts) != 2:
                issues.append(f"{radio_dir}{fname}: speaker_amp must take (EXPR, WHY)")
                continue
            if idx < len(amp_whys):
                err = _check_mapped_why(parts[1], amp_whys[idx])
                if err:
                    issues.append(f"{radio_dir}{fname}: speaker_amp#{idx} {err}")
            elif not MAPPED_WHY_RE.search(parts[1]):
                issues.append(f"{radio_dir}{fname}: speaker_amp missing mapped Why variant")

    for fname, baked_heard in PARENT_BCAST_AUDIO_EXPRS.items():
        cur_src = get(radio_dir + fname)
        if not cur_src:
            continue
        parent_src = _read_parent_radio(root, fname, parent_reader)
        if parent_src is not None:
            expected_heard = []
            for _, arg_str in _extract_calls(parent_src, "self.bcast_audio("):
                p = _split_top_args(arg_str)
                if len(p) >= 2:
                    expected_heard.append(p[1])
        else:
            expected_heard = baked_heard
        actual_heard = []
        for _, arg_str in _extract_calls(cur_src, "self.bcast_audio("):
            parts = _split_top_args(arg_str)
            if len(parts) != 3:
                issues.append(f"{radio_dir}{fname}: bcast_audio must take (now, heard, slot)")
                continue
            actual_heard.append(parts[1])
        if actual_heard != expected_heard:
            issues.append(f"{radio_dir}{fname}: bcast_audio heard mismatch {actual_heard} != {expected_heard}")

    # 5. LiveAll / SlotLive guard & ROUTE confinement.
    live_blk = re.search(r"pub struct (?:LiveAll|SlotLive)\s*\{.*?\}", msg, re.S)
    for m in re.finditer(r"pub struct (?:LiveAll|SlotLive)\s*\{(.*?)\}", msg, re.S):
        for fld in ("spk", "valid", "tone", "noise"):
            if re.search(rf"\bpub\s+{fld}\b", m.group(1)):
                issues.append(f"crates/ferrite-core/src/msg.rs: LiveAll/SlotLive must not add {fld}")
    if "ROUTE.store" in hf or "chan::ROUTE" in hf:
        issues.append(f"{radio_dir}hf.rs: must not store ROUTE")
    for rel, src in texts.items():
        if rel not in (f"{radio_dir}tune.rs", f"{radio_dir}mod.rs") and re.search(r"\bROUTE\.store", src):
            issues.append(f"{rel}: unexpected ROUTE.store outside route_begin / send_if_modified")
        if rel != "firmware/src/tasks/ui.rs" and (re.search(r"\bROUTE\.load", src) or (rel.startswith("crates/ferrite-app/") and "ROUTE" in src and "RX_ROUTE" not in src)):
            issues.append(f"{rel}: ROUTE must be read only by firmware/src/tasks/ui.rs")
    levels_blk = re.search(r"match select4\(.*?levels_only\(&live\).*?\n\s*\}", ui, re.S)
    if levels_blk and "ROUTE" in levels_blk.group(0):
        issues.append("firmware/src/tasks/ui.rs: levels_only loop must not mention ROUTE")

    return issues, "rxroute writer, speaker map, and ROUTE confinement"


def vendored_credits(root, tracked, credits_body):
    """Require every vendored non-workspace-licence crate to keep its licence and README credit."""
    issues = []
    third_party = None
    if "THIRD-PARTY-LICENSES.md" in tracked and (root / "THIRD-PARTY-LICENSES.md").is_file():
        third_party = safe_file(root, "THIRD-PARTY-LICENSES.md").read_text(encoding="utf-8")
    for name in sorted(tracked):
        if name == "Cargo.toml" or not name.endswith("/Cargo.toml"):
            continue
        manifest_path = safe_file(root, name)
        if not manifest_path.is_file():
            continue
        pkg = tomllib.loads(manifest_path.read_text(encoding="utf-8")).get("package", {})
        lic = pkg.get("license")
        if not isinstance(lic, str) or lic == "PolyForm-Noncommercial-1.0.0":
            continue
        crate_name = pkg.get("name", name)
        pkg_dir = PurePosixPath(name).parent
        lic_files = sorted(
            n for n in tracked
            if PurePosixPath(n).parent == pkg_dir
            and PurePosixPath(n).name.upper().startswith(("LICENSE", "LICENCE", "COPYING"))
            and (root / n).is_file()
        )
        if not lic_files:
            issues.append(f"{pkg_dir}: vendored crate {crate_name} missing LICENSE file")
            continue
        lic_text = safe_file(root, lic_files[0]).read_text(encoding="utf-8", errors="replace")
        if crate_name not in credits_body or lic not in credits_body:
            issues.append(f"README.md: Credits missing {crate_name} or {lic}")
        repo = pkg.get("repository", "")
        if repo and repo.rstrip("/") not in credits_body:
            issues.append(f"README.md: Credits missing {repo}")
        if third_party is not None:
            if crate_name not in third_party:
                issues.append(f"THIRD-PARTY-LICENSES.md: missing {crate_name}")
            for line in lic_text.splitlines():
                if line.strip().startswith("Copyright ") and line.strip() not in third_party:
                    issues.append(f"THIRD-PARTY-LICENSES.md: missing copyright notice for {crate_name}")
                    break
    if any(name.startswith("companion/app/src/main/java/dev/lodestone/companion/rad950/") for name in tracked):
        if third_party is None:
            issues.append("THIRD-PARTY-LICENSES.md: missing (the Companion's rad950 port derives from urad950)")
        elif "urad950" not in third_party:
            issues.append("THIRD-PARTY-LICENSES.md: missing urad950 (the Companion's rad950 port derives from it)")
        elif "Copyright (c) 2026 RAD950-Mode Contributors" not in third_party:
            issues.append("THIRD-PARTY-LICENSES.md: missing the urad950 copyright notice")
    return issues


def firmware_budget(elf, limits, measure=subprocess.check_output, min_free=0, *, stack=False, stack_elf=None):
    # GNU size counts initialized data in both flash and RAM and zero-initialized
    # allocations, including .uninit, in RAM. Debug sections are excluded.
    report = measure(["arm-none-eabi-size", "--format=berkeley", str(elf)], text=True)
    rows = report.splitlines()
    if len(rows) != 2 or not re.match(r"\s*text\s+data\s+bss\s+", rows[0]):
        raise ValueError(f"{elf.name}: unexpected ELF size report")
    values = rows[1].split()
    if len(values) < 6 or not all(value.isdecimal() for value in values[:4]):
        raise ValueError(f"{elf.name}: invalid ELF size report")
    text, data, bss, total = map(int, values[:4])
    if not text or total != text + data + bss:
        raise ValueError(f"{elf.name}: inconsistent ELF size report")
    flash = text + data
    ram = data + bss
    flash_max = limits["flash_bytes"] * limits["flash_percent"] // 100
    ram_max = limits["ram_bytes"] - limits["reader_stack_bytes"]
    ram_free = ram_max - ram
    fits = flash <= flash_max and ram <= ram_max and ram_free >= min_free
    evidence = (f"{elf.name}: flash {flash}/{flash_max} B ({flash_max - flash} B free), "
                f"RAM {ram}/{ram_max} B ({ram_free} B free), stack reserve {limits['reader_stack_bytes']} B")
    used = {"flash": flash, "RAM": ram}
    if stack or stack_elf is not None:
        # The analyzer fails if it cannot bound a reachable frame or call.
        report = measure([sys.executable, str(HERE.parent / "analyze_tx_stack.py"), str(stack_elf or elf)], text=True)
        match = re.search(r"TOTAL GUARDED \(8B-aligned exc frames\): +(\d+) B +"
                          r"\(margin (-?\d+) B vs (\d+) B\)", report)
        if not match:
            raise ValueError(f"{elf.name}: missing guarded stack bound")
        bound, margin, span = map(int, match.groups())
        if span - bound != margin or not span or not bound:
            raise ValueError(f"{elf.name}: inconsistent guarded stack bound")
        fits = fits and margin >= max(0, min_free)
        evidence += f", stack {bound}/{span} B ({margin} B free)"
        used["stack"] = bound

    # The gate invokes this once per build with the same ELF name, ferrite.
    baseline = tomllib.loads((HERE / "baseline.toml").read_text())
    for image in ("rx", "tx"):
        delta = ", ".join(f"{name} {value - baseline[image][name.lower()]:+d} B" for name, value in used.items())
        evidence += f" | {image.upper()} delta {delta}"
    return evidence, fits


def verified_assets(dist):
    expected = {}
    for line in safe_file(dist.resolve(), "SHA256SUMS").read_text(encoding="ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64}) [ *]([^/\\]+)", line)
        if not match or match[2] in expected or match[2] == "SHA256SUMS":
            raise ValueError("malformed or duplicate SHA256SUMS entry")
        expected[match[2]] = match[1]
    entries = {p.name: p for p in dist.iterdir() if p.name != "SHA256SUMS"}
    if not expected or expected.keys() != entries.keys():
        raise ValueError("SHA256SUMS does not exactly cover the dist directory")
    for name, asset in sorted(entries.items()):
        if asset.is_symlink() or not asset.is_file() or protected_name(name):
            raise ValueError(f"{name}: invalid release asset")
        with asset.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != expected[name]:
                raise ValueError(f"{name}: SHA-256 mismatch")
    return entries


SIGNING_PACKAGE = "dev.lodestone.companion"
BUILD_TOOLS_VERSION = "34.0.0"


def _repo_file(root, relative, label):
    path = root / relative
    try:
        return path.read_text(encoding="utf-8")
    except OSError as error:
        raise ValueError(f"{label} is missing or unreadable ({relative})") from error


def _signer_digest(certs_text):
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest:\s*([0-9A-Fa-f:]+)\s*$", certs_text, re.M)
    if len(digests) != 1:
        raise ValueError("expected exactly one signer certificate in apksigner output")
    digest = digests[0].replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("signer certificate digest is not 64 hex digits")
    return digest


def _badging_package(badging_text):
    lines = [line for line in badging_text.splitlines() if line.startswith("package: ")]
    if len(lines) != 1:
        raise ValueError("expected exactly one package line in aapt badging output")
    found = {}
    for field in ("name", "versionCode", "versionName"):
        values = re.findall(rf"\b{field}='([^']*)'", lines[0])
        if len(values) != 1:
            raise ValueError(f"aapt badging package line must carry exactly one {field}")
        found[field] = values[0]
    if not re.fullmatch(r"[0-9]+", found["versionCode"]):
        raise ValueError("aapt badging versionCode is not an integer")
    return found["name"], found["versionCode"], found["versionName"]


def signed_apk_info(apk):
    """(certificate digest, package, versionCode, versionName) for a signed APK, from the SDK tools.

    The digest is lowercase hex with any separators removed. Any missing tool, failed run, or
    unparsable output is a ValueError: verification fails closed and never falls back.
    """
    home = os.environ.get("ANDROID_HOME", "").strip()
    if not home:
        raise ValueError("ANDROID_HOME is not set: cannot verify the signed companion APK")
    tools = Path(home) / "build-tools" / BUILD_TOOLS_VERSION
    apksigner, aapt = tools / "apksigner", tools / "aapt"
    for tool in (apksigner, aapt):
        if not tool.is_file() or not os.access(tool, os.X_OK):
            raise ValueError(f"{tool} is missing or not executable: cannot verify the signed companion APK")
    def run(tool, *tool_args):
        try:
            return subprocess.run([str(tool), *tool_args, str(apk)], capture_output=True, text=True, timeout=180)
        except (OSError, subprocess.SubprocessError) as error:
            raise ValueError(f"{tool.name} could not run: {error}") from error
    certs = run(apksigner, "verify", "--print-certs")
    if certs.returncode != 0:
        raise ValueError("apksigner verification failed for the companion APK")
    badging = run(aapt, "dump", "badging")
    if badging.returncode != 0:
        raise ValueError("aapt dump badging failed for the companion APK")
    package, code, version_name = _badging_package(badging.stdout)
    return _signer_digest(certs.stdout), package, code, version_name


def release_assets(dist, previous_code, strict=False, root=None, signed_info=None):
    """Verify a dist directory against SHA256SUMS, and (only when strict) its signed companion APK.

    The default mode is the long-standing build-time check: a firmware-only dist passes, and a dist
    with an APK passes on its COMPANION-BUILD.txt versionCode alone. Strict mode is for the official
    publish path only: on top of the checksums it requires exactly one checksummed, signed
    LodestoneCompanion-<version>.apk whose certificate matches the committed public pin
    (companion/SIGNING-CERT-SHA256), whose package, versionName and versionCode (from the APK itself,
    via the SDK tools) match this tree, and whose versionCode increased over previous_code. The
    checksummed COMPANION-BUILD.txt is required and its fields must agree with the verified APK.
    `signed_info` is the verifier seam (tests pass a fake callable; shipping code uses
    signed_apk_info); it is only consulted in strict mode.
    """
    entries = verified_assets(dist)
    apks = [name for name in entries if name.endswith(".apk")]
    if not strict:
        if not apks and "COMPANION-BUILD.txt" not in entries:
            return f"{len(entries)} SHA-256 checks, no companion APK"
        if len(apks) != 1 or "COMPANION-BUILD.txt" not in entries:
            raise ValueError("expected one companion APK and its metadata")
        codes = re.findall(r"^versionCode=([0-9]+)$", entries["COMPANION-BUILD.txt"].read_text(), re.M)
        if not previous_code or not re.fullmatch(r"0|[1-9][0-9]*", previous_code):
            raise ValueError("supply the previous release's versionCode (0 only for the first APK release)")
        if len(codes) != 1 or int(codes[0]) <= int(previous_code):
            raise ValueError("companion versionCode did not increase")
        return f"{len(entries)} SHA-256 checks, companion versionCode {codes[0]} > {previous_code}"

    if not previous_code or not re.fullmatch(r"0|[1-9][0-9]*", previous_code):
        raise ValueError("supply the previous release's versionCode (0 only for the first APK release)")
    root = Path(root) if root is not None else HERE.parents[2]
    version = _repo_file(root, "LODESTONE_VERSION", "LODESTONE_VERSION").strip()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("LODESTONE_VERSION is not X.Y.Z")
    expected_apk = f"LodestoneCompanion-{version}.apk"
    if apks != [expected_apk]:
        raise ValueError(f"expected exactly one signed companion APK named {expected_apk}")
    if "COMPANION-BUILD.txt" not in entries:
        raise ValueError("expected checksummed COMPANION-BUILD.txt for the companion APK")
    pin = re.sub(r"\s+", "", _repo_file(root, "companion/SIGNING-CERT-SHA256", "the signing certificate pin")).lower()
    if not re.fullmatch(r"[0-9a-f]{64}", pin):
        raise ValueError("companion/SIGNING-CERT-SHA256 must be 64 hex digits (the public certificate fingerprint)")
    code_text = _repo_file(root, "companion/VERSION-CODE", "companion/VERSION-CODE").strip()
    if not re.fullmatch(r"[0-9]+", code_text):
        raise ValueError("companion/VERSION-CODE is not an integer")
    digest, package, apk_code, version_name = (signed_info or signed_apk_info)(entries[expected_apk])
    digest = re.sub(r"[^0-9a-f]", "", str(digest).lower())
    if digest != pin:
        raise ValueError("companion APK signer does not match companion/SIGNING-CERT-SHA256")
    if package != SIGNING_PACKAGE:
        raise ValueError(f"companion APK package is {package!r}, expected {SIGNING_PACKAGE!r}")
    if version_name != version:
        raise ValueError("companion APK versionName does not match LODESTONE_VERSION")
    if not re.fullmatch(r"[0-9]+", str(apk_code)):
        raise ValueError("companion APK versionCode is not an integer")
    if int(apk_code) != int(code_text):
        raise ValueError("companion APK versionCode does not match companion/VERSION-CODE")
    if int(apk_code) <= int(previous_code):
        raise ValueError("companion versionCode did not increase")
    metadata = entries["COMPANION-BUILD.txt"].read_text(encoding="utf-8")
    if re.findall(r"^signed=(.*)$", metadata, re.M) != ["yes"]:
        raise ValueError("COMPANION-BUILD.txt must say signed=yes exactly once")
    if re.findall(r"^versionName=(.*)$", metadata, re.M) != [version_name]:
        raise ValueError("COMPANION-BUILD.txt versionName does not match the companion APK")
    codes = re.findall(r"^versionCode=(.*)$", metadata, re.M)
    if len(codes) != 1 or not re.fullmatch(r"[0-9]+", codes[0]) or int(codes[0]) != int(apk_code):
        raise ValueError("COMPANION-BUILD.txt versionCode does not match the companion APK")
    return (f"{len(entries)} SHA-256 checks, signed companion {package} versionCode {apk_code} "
            f"> {previous_code}, certificate pin verified")


BASEMAP_DIR = "companion/app/src/main/assets/basemap"
NATURAL_EARTH_TERMS = "https://www.naturalearthdata.com/about/terms-of-use/"
PINNED_INPUTS = {
    "ne_110m_land.geojson": "9e0729ee253ca7d7a5c4ae9395fb1902264c5377c52e224d13dd85010e2835d9",
    "ne_110m_coastline.geojson": "851f581ff5ffb844deed8ae1a9ce22e3c4bb3d74fa342cadb5d8e39b41ae7c3c",
    "ne_110m_admin_0_boundary_lines_land.geojson": "d42479fd79552cca4eec7f85fcdca717a790d29ff06be7676f1af0568c6d3f7c",
}
BASEMAP_BINS = ("land.bin", "coast.bin", "borders.bin")
MAP_INPUT_URL = "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/v5.1.2/geojson/"
FIXTURE_DIR = "tools/lodestone/map/fixtures"
MAP_BUDGET = 600 * 1024
MAP_FILES = (
    "companion/app/src/main/java/dev/lodestone/companion/ui/MapScreen.kt",
    "companion/app/src/main/java/dev/lodestone/companion/data/Basemap.kt",
    "companion/app/src/main/java/dev/lodestone/companion/ui/MapProjection.kt",
)
TILE_NEEDLES = ("tile.openstreetmap.org", "{z}/{x}/{y}")


SAT_CATALOG = "companion/app/src/main/java/dev/lodestone/companion/sat/SatCatalog.kt"


def satellite_data_credit(root, tracked, credits_body):
    """The Companion's satellite data: CelesTrak, and SatNOGS DB with its CC BY-SA 4.0 licence, once the code ships."""
    if SAT_CATALOG not in tracked and not (root / SAT_CATALOG).is_file():
        return []
    needed = (r"\bCelesTrak\b", r"\bSatNOGS DB\b", r"CC BY-SA 4\.0")
    if not all(re.search(n, credits_body) for n in needed):
        return ["README.md: Credits must name CelesTrak, SatNOGS DB and CC BY-SA 4.0 (Companion satellites)"]
    return []


def natural_earth_credit(root, credits_body):
    """Natural Earth is required only once the basemap credit file ships."""
    if not (root / BASEMAP_DIR / "SOURCE.txt").is_file():
        return []
    if not re.search(r"\bNatural Earth\b", credits_body):
        return ["README.md: Credits must name Natural Earth"]
    return []


def _sha_lines(text, label):
    found = []
    prefix = label + ":"
    for raw in text.splitlines():
        line = raw.strip()
        if not line.startswith(prefix):
            continue
        parts = line[len(prefix):].split()
        if len(parts) != 2 or not re.fullmatch(r"[0-9a-f]{64}", parts[0]):
            raise ValueError(f"malformed {label} line")
        found.append((parts[1], parts[0]))
    return found


def _source_text(root):
    path = root / BASEMAP_DIR / "SOURCE.txt"
    if not path.is_file():
        raise ValueError("SOURCE.txt missing")
    return path.read_text(encoding="utf-8")


def map_asset_has_credit(root):
    """SOURCE.txt names Natural Earth, and its SHA-256 lines match the bytes on disk."""
    issues = []
    try:
        text = _source_text(root)
    except (OSError, ValueError) as error:
        return [str(error)]
    if "Natural Earth" not in text:
        issues.append("SOURCE.txt: missing Natural Earth")
    if NATURAL_EARTH_TERMS not in text:
        issues.append("SOURCE.txt: missing terms URL")
    if "1:110m" not in text:
        issues.append("SOURCE.txt: missing 1:110m")
    if "public domain" not in text:
        issues.append("SOURCE.txt: missing public domain")
    if "UNVERIFIED" not in text:
        issues.append("SOURCE.txt: missing UNVERIFIED mirror note")
    for version in ("5.1.0", "5.1.1"):
        if version not in text:
            issues.append(f"SOURCE.txt: missing version {version}")
    for name in PINNED_INPUTS:
        if MAP_INPUT_URL + name not in text:
            issues.append(f"SOURCE.txt: missing input URL for {name}")
    try:
        inputs = _sha_lines(text, "Input SHA-256")
        binaries = _sha_lines(text, "Binary SHA-256")
    except ValueError as error:
        return issues + [str(error)]
    got_inputs = dict(inputs)
    if got_inputs != PINNED_INPUTS or len(inputs) != len(PINNED_INPUTS):
        issues.append("SOURCE.txt: input SHA-256 lines do not match the pinned hashes")
    got_bins = dict(binaries)
    if set(got_bins) != set(BASEMAP_BINS) or len(binaries) != len(BASEMAP_BINS):
        issues.append("SOURCE.txt: binary SHA-256 lines must name land.bin, coast.bin, borders.bin")
    for name, digest in got_bins.items():
        path = root / BASEMAP_DIR / name
        if not path.is_file():
            issues.append(f"{name}: missing binary")
            continue
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            issues.append(f"{name}: SHA-256 does not match SOURCE.txt")
    for name, digest in PINNED_INPUTS.items():
        pin = root / FIXTURE_DIR / name
        if not pin.is_file():
            continue
        if hashlib.sha256(pin.read_bytes()).hexdigest() != digest:
            issues.append(f"{name}: pin SHA-256 does not match SOURCE.txt")
    return issues


def map_asset_within_budget(root):
    total = 0
    issues = []
    for name in BASEMAP_BINS:
        path = root / BASEMAP_DIR / name
        if not path.is_file():
            issues.append(f"{name}: missing binary")
            continue
        total += path.stat().st_size
    if issues:
        return issues
    if total > MAP_BUDGET:
        return [f"basemap {total} bytes exceeds 600 KB"]
    return []


def map_input_hashes(root):
    try:
        inputs = dict(_sha_lines(_source_text(root), "Input SHA-256"))
    except (OSError, ValueError) as error:
        return [str(error)]
    if inputs != PINNED_INPUTS:
        return ["SOURCE.txt: input hashes are not the pinned Natural Earth values"]
    return []


def no_tile_urls(root):
    base = root / "companion/app/src"
    if not base.is_dir():
        return []
    issues = []
    for directory, dirs, names in os.walk(base):
        dirs[:] = sorted(d for d in dirs if d not in GENERATED)
        for name in sorted(names):
            path = Path(directory) / name
            if path.is_symlink() or not path.is_file():
                continue
            text = path.read_bytes().decode("utf-8", "ignore")
            for needle in TILE_NEEDLES:
                if needle in text:
                    rel = path.relative_to(root).as_posix()
                    issues.append(f"{rel}: tile URL")
                    break
    return issues


FT8_PIN = "9fec6ca39886edbf96f4f5e71edc76da5074e871"
FT8_MIT_COPYRIGHT = "Copyright (c) 2018 Kārlis Goba"
FT8_BSD_COPYRIGHT = "Copyright (c) 2003-2010, Mark Borgerding. All rights reserved."
COMPANION_PACKAGE = Path("companion/app/src/main/java/dev/lodestone/companion")
FT8_PORT_FILES = {
    "Constants.kt", "Crc.kt", "Decode.kt", "Fft.kt", "Ft8Decoder.kt", "Ldpc.kt",
    "Message.kt", "Monitor.kt", "Text.kt",
}
FT8_PERMISSIONS = {
    "BLUETOOTH", "BLUETOOTH_ADMIN", "ACCESS_FINE_LOCATION", "BLUETOOTH_SCAN",
    "BLUETOOTH_CONNECT", "INTERNET", "ACCESS_NETWORK_STATE", "REQUEST_INSTALL_PACKAGES", "RECORD_AUDIO",
    "ACCESS_COARSE_LOCATION",  # Nearby airports foreground fix.
    "POST_NOTIFICATIONS",  # Message notifications with quick reply (Android 13 and later asks once).
}
FT8_BLOCKED_IDENTIFIERS = re.compile(
    r"\b(?:AppViewModel|AudioTrack|SoundPool|MediaPlayer|ToneGenerator|MODIFY_AUDIO_SETTINGS|"
    r"RadioSession|RadioTransport|ft8_encode|ft4_encode|ftx_message_encode|synth_gfsk|PTT)\b"
)
FT8_BLOCKED_PACKAGES = re.compile(
    r"\b(?:dev\s*\.\s*lodestone\s*\.\s*companion\s*\.\s*(?:transport|session|protocol)"
    r"|android\s*\.\s*(?:bluetooth|hardware\s*\.\s*usb)|javax?\s*\.\s*net"
    r"|java\s*\.\s*lang\s*\.\s*reflect|kotlin\s*\.\s*reflect\s*\.\s*full)"
    r"(?:\s*\.|\b)"
)
FT8_UI_PACKAGE = re.compile(r"\bdev\s*\.\s*lodestone\s*\.\s*companion\s*\.\s*ui\b")


def kotlin_code_only(text):
    """Blank Kotlin comments and literals while keeping the original line offsets.

    String templates are Kotlin code: the expression inside ${...} is kept, so a dependency named
    there is still visible to the receive-only scan, and a literal nested inside it is blanked again.
    """
    result = list(text)
    stack = [("code", 0)]
    index = 0

    def blank(start, stop):
        for position in range(start, stop):
            if result[position] != "\n":
                result[position] = " "

    def skip_block_comment(position):
        nesting = 1
        while position < len(text) and nesting:
            if text.startswith("/*", position):
                nesting += 1
                position += 2
            elif text.startswith("*/", position):
                nesting -= 1
                position += 2
            else:
                position += 1
        return position

    while index < len(text):
        mode, depth = stack[-1]
        if mode == "code":
            if text.startswith("//", index):
                newline = text.find("\n", index)
                end = len(text) if newline < 0 else newline
                blank(index, end)
                index = end
            elif text.startswith("/*", index):
                end = skip_block_comment(index + 2)
                blank(index, end)
                index = end
            elif text.startswith('"""', index):
                blank(index, index + 3)
                stack.append(("raw", 0))
                index += 3
            elif text[index] == '"':
                blank(index, index + 1)
                stack.append(("string", 0))
                index += 1
            elif text[index] == "'":
                blank(index, index + 1)
                stack.append(("char", 0))
                index += 1
            elif text[index] == "{":
                stack[-1] = ("code", depth + 1)
                index += 1
            elif text[index] == "}":
                if depth == 0 and len(stack) > 1:
                    blank(index, index + 1)
                    stack.pop()
                elif depth > 0:
                    stack[-1] = ("code", depth - 1)
                index += 1
            else:
                index += 1
            continue
        if mode in ("string", "raw"):
            if mode == "string" and text[index] == "\\":
                end = min(len(text), index + 2)
                blank(index, end)
                index = end
            elif mode == "raw" and text.startswith('"""', index):
                blank(index, index + 3)
                stack.pop()
                index += 3
            elif mode == "string" and text[index] == '"':
                blank(index, index + 1)
                stack.pop()
                index += 1
            elif text.startswith("${", index):
                blank(index, index + 2)
                stack.append(("code", 0))
                index += 2
            elif text[index] == "$":
                end = index + 1
                while end < len(text) and (text[end].isalnum() or text[end] == "_"):
                    end += 1
                blank(index, end)
                index = end
            else:
                blank(index, index + 1)
                index += 1
            continue
        if text[index] == "\\":
            end = min(len(text), index + 2)
            blank(index, end)
            index = end
        elif text[index] == "'":
            blank(index, index + 1)
            stack.pop()
            index += 1
        else:
            blank(index, index + 1)
            index += 1
    return "".join(result)


def ft8_credits(root):
    licenses = root / "THIRD-PARTY-LICENSES.md"
    readme = root / "README.md"
    readme_text = readme.read_text(encoding="utf-8").partition("# Credits and licences")[2]
    license_text = licenses.read_text(encoding="utf-8")
    issues = []
    if not all(value in readme_text for value in ("ft8_lib", FT8_PIN, "MIT", "kissfft", "BSD-3-Clause")):
        issues.append("README.md: missing pinned ft8_lib and kissfft credits")
    if not all(value in license_text for value in (FT8_MIT_COPYRIGHT, FT8_BSD_COPYRIGHT)):
        issues.append("THIRD-PARTY-LICENSES.md: missing FT8 decoder copyrights")
    for directory in (root / COMPANION_PACKAGE / "ft8", root / (APP_TEST + "ft8")):
        for path in directory.rglob("*.kt"):
            lines = path.read_text(encoding="utf-8").splitlines()
            port = "Ported from" in "\n".join(lines)
            if port or path.name in APP_FT8_PORT_FILES:
                copyright_line = FT8_BSD_COPYRIGHT if path.name == "Fft.kt" else FT8_MIT_COPYRIGHT
                license_id = "BSD-3-Clause" if path.name == "Fft.kt" else "MIT"
                if not (len(lines) >= 3 and lines[0] == "// " + copyright_line and lines[1] == "// SPDX-License-Identifier: " + license_id
                        and "9fec6ca" in lines[2]):
                    issues.append(f"{path.relative_to(root)}: missing pinned port notice")
    return issues


def ft8_receive_only(root):
    package = root / COMPANION_PACKAGE
    decoder = package / "ft8"
    issues = []
    if (root / "companion").exists() and not decoder.is_dir():
        issues.append(f"{COMPANION_PACKAGE / 'ft8'}: ft8 package missing")
    for path in [*decoder.rglob("*.kt"), *(package / "ui").glob("Ft8*.kt")]:
        code = kotlin_code_only(path.read_text(encoding="utf-8"))
        disallowed = (
            FT8_BLOCKED_IDENTIFIERS.search(code)
            or FT8_BLOCKED_PACKAGES.search(code)
            or re.search(r"\bClass\s*\.\s*forName\b", code)
            or (path.is_relative_to(decoder) and FT8_UI_PACKAGE.search(code))
        )
        if disallowed:
            line = code.count("\n", 0, disallowed.start()) + 1
            issues.append(f"{path.relative_to(root)}:{line}: prohibited FT8 dependency")
    for name in ("transport", "session", "protocol"):
        for path in (package / name).rglob("*.kt"):
            code = kotlin_code_only(path.read_text(encoding="utf-8"))
            if re.search(r"\bdev\s*\.\s*lodestone\s*\.\s*companion\s*\.\s*ft8\b", code):
                issues.append(f"{path.relative_to(root)}: radio code depends on FT8")

    manifest = root / "companion/app/src/main/AndroidManifest.xml"
    if manifest.is_file():
        try:
            doc = ET.parse(manifest)
        except ET.ParseError:
            return issues + [f"{manifest.relative_to(root)}: invalid XML"]
        allowed = {"android.permission." + name for name in FT8_PERMISSIONS}
        android_name = "{http://schemas.android.com/apk/res/android}name"
        if any(elem.get(android_name) not in allowed for elem in doc.iter() if elem.tag.startswith("uses-permission")):
            issues.append(f"{manifest.relative_to(root)}: unexpected Android permission")
        if next(doc.iter("service"), None) is not None:
            issues.append(f"{manifest.relative_to(root)}: service declaration")
    return issues


APP_MIT_COPYRIGHT = "Copyright (c) 2026 William Mongan"
POLYFORM_SPDX = "PolyForm-Noncommercial-1.0.0"
URAD950_MIT_COPYRIGHT = "Copyright (c) 2026 RAD950-Mode Contributors"
APP_MAIN = "companion/app/src/main/java/dev/lodestone/companion/"
APP_TEST = "companion/app/src/test/java/dev/lodestone/companion/"
APP_CODE_SUFFIXES = {".kt", ".kts", ".xml", ".java", ".py", ".sh"}
APP_POLYFORM_FILES = {
    "acars/AcarsDecoder.kt", "pocsag/PocsagDecoder.kt", "protocol/SatPointing.kt",
    "sat/Look.kt", "sat/Sgp4.kt", "sat/SatWire.kt", "protocol/VtScreen.kt",
    "session/Ax25Session.kt", "protocol/SettingsRecords.kt", "protocol/SettingsKeep.kt",
    "transport/MockRadio.kt", "sonde/RadiosondeDecoder.kt", "protocol/SettingsWizard.kt",
    "session/RadioSession.kt", "ui/SatPointingView.kt",
}
APP_POLYFORM_TEST_FILES = {"protocol/SettingsWizardLinkTest.kt"}
APP_RAD950_PORT_FILES = {"Rad950Decoder.kt", "Rad950Dsp.kt", "Rad950Frame.kt", "Rad950Ldpc.kt"}
APP_FT8_PORT_FILES = FT8_PORT_FILES | {"Ft8Encoder.kt", "LdpcGeneratorFixture.kt"}
APP_ORIGINS = Path("tools/lodestone/checks/app-origins.toml")
UPSTREAM_REF = re.compile(r"\b(?:crates|digimodes)/[\w./-]+")


def _app_pkg(rel):
    for prefix in (APP_MAIN, APP_TEST):
        if prefix in rel:
            return rel.split(prefix, 1)[1]
    return None


def app_licence_class(rel):
    """'ft8', 'rad950', 'polyform' or 'mit' for a companion code file."""
    name = PurePosixPath(rel).name
    pkg = _app_pkg(rel)
    if pkg is not None and (pkg in APP_POLYFORM_FILES or pkg in APP_POLYFORM_TEST_FILES):
        return "polyform"
    if "/rad950/" in rel and name in APP_RAD950_PORT_FILES:
        return "rad950"
    if "/ft8/" in rel and name in APP_FT8_PORT_FILES:
        return "ft8"
    return "mit"


def app_origins(root):
    """Every companion code file that cites a crates/ or digimodes/ path has a reviewed table row.

    The row's verdict must agree with the file's SPDX header and the shipped companion/LICENSE.md
    list. A new port that cites an upstream path and claims MIT without a row fails here, so a
    silent licence change cannot pass (card lode-app-mit-1227).
    """
    table_path = root / APP_ORIGINS
    if not table_path.is_file():
        return [f"{APP_ORIGINS}: missing"]
    try:
        rows = tomllib.loads(table_path.read_text(encoding="utf-8")).get("file", [])
    except tomllib.TOMLDecodeError as error:
        return [f"{APP_ORIGINS}: {error}"]
    table = {}
    issues = []
    for row in rows:
        rel = row.get("path")
        if not isinstance(rel, str) or not rel:
            issues.append(f"{APP_ORIGINS}: a file row has no path")
            continue
        rel_path = Path(rel)
        if rel_path.is_absolute() or ".." in rel_path.parts or "\\" in rel:
            issues.append(f"{APP_ORIGINS}: {rel} must be a relative path inside the repository")
            continue
        if rel in table:
            issues.append(f"{APP_ORIGINS}: duplicate row for {rel}")
            continue
        table[rel] = row.get("verdict")
        path = root / rel
        if not path.is_file():
            issues.append(f"{APP_ORIGINS}: {rel} is not in the tree")
        elif row.get("verdict") != app_licence_class(rel):
            issues.append(f"{APP_ORIGINS}: {rel} says {row.get('verdict')}, "
                          f"the header and list say {app_licence_class(rel)}")
    companion = root / "companion"
    if companion.is_dir():
        for path in sorted(companion.rglob("*")):
            if not path.is_file() or "build" in path.parts or path.suffix not in APP_CODE_SUFFIXES:
                continue
            rel = path.relative_to(root).as_posix()
            if rel in table:
                continue
            if UPSTREAM_REF.search(path.read_text(encoding="utf-8", errors="replace")):
                issues.append(f"{rel}: cites an upstream path but has no {APP_ORIGINS} row")
    return issues


def app_licences(root):
    """Every companion code file carries the SPDX line its origin earns, and the licence texts agree.

    Own code is MIT; files ported from Ferrite stay PolyForm Noncommercial; the ft8 and urad950 ports
    keep their upstream notices. A file whose header disagrees with this table fails here.
    """
    issues = app_origins(root)
    lic = root / "companion" / "LICENSE.md"
    if not lic.is_file():
        return ["companion/LICENSE.md: missing"]
    text = lic.read_text(encoding="utf-8")
    for wanted, why in ((APP_MIT_COPYRIGHT, "the MIT copyright"), ("MIT License", "the MIT text"),
                        ("PolyForm Noncommercial License 1.0.0", "the PolyForm exception"),
                        ("THIRD-PARTY-LICENSES.md", "the third-party pointer")):
        if wanted not in text:
            issues.append(f"companion/LICENSE.md: missing {why}")
    listed = [APP_MAIN + name for name in sorted(APP_POLYFORM_FILES)]
    listed += [APP_TEST + name for name in sorted(APP_POLYFORM_TEST_FILES)]
    listed += [APP_MAIN + f"rad950/{name}" for name in sorted(APP_RAD950_PORT_FILES)]
    listed += [APP_MAIN + f"ft8/{name}" for name in sorted(APP_FT8_PORT_FILES - {"LdpcGeneratorFixture.kt"})]
    listed += [APP_TEST + "ft8/LdpcGeneratorFixture.kt"]
    bullets = set(re.findall(r"^- (\S+\.(?:kt|kts|xml|java|py|sh))$", text, re.M))
    for rel in sorted(set(listed) - bullets):
        issues.append(f"companion/LICENSE.md: exact list misses {rel}")
    for rel in sorted(bullets - set(listed)):
        issues.append(f"companion/LICENSE.md: exact list has unexpected {rel}")
    notice = root / "NOTICE"
    if notice.is_file():
        body = notice.read_text(encoding="utf-8")
        for wanted, why in (("companion/LICENSE.md", "the Companion licence pointer"),
                            ("PolyForm Noncommercial License 1.0.0", "the firmware licence")):
            if wanted not in body:
                issues.append(f"NOTICE: missing {why}")
    readme = root / "README.md"
    if readme.is_file():
        body = readme.read_text(encoding="utf-8")
        for wanted, why in (("Companion app's own code is MIT", "the Companion MIT licence"),
                            ("companion/LICENSE.md", "the Companion licence pointer")):
            if wanted not in body:
                issues.append(f"README.md: missing {why}")
    third = root / "THIRD-PARTY-LICENSES.md"
    if third.is_file() and "## Lodestone Companion app" not in third.read_text(encoding="utf-8"):
        issues.append("THIRD-PARTY-LICENSES.md: missing the Lodestone Companion app section")
    companion = root / "companion"
    if not companion.is_dir():
        return issues + ["companion/: missing"]
    for path in sorted(companion.rglob("*")):
        if not path.is_file() or "build" in path.parts or path.suffix not in APP_CODE_SUFFIXES:
            continue
        rel = path.relative_to(root).as_posix()
        kind = app_licence_class(rel)
        if kind == "ft8":
            continue  # ft8_credits pins these headers
        head = "\n".join(path.read_text(encoding="utf-8").splitlines()[:3])
        if kind == "rad950":
            for wanted in ("SPDX-License-Identifier: MIT", "Copyright (c) 2018 Kārlis Goba",
                           URAD950_MIT_COPYRIGHT):
                if wanted not in head:
                    issues.append(f"{rel}: rad950 header misses {wanted!r}")
        elif kind == "polyform":
            if f"SPDX-License-Identifier: {POLYFORM_SPDX}" not in head:
                issues.append(f"{rel}: PolyForm port header misses {POLYFORM_SPDX}")
            if "Ferrite" not in head:
                issues.append(f"{rel}: PolyForm port header does not name Ferrite")
        else:
            for wanted in ("SPDX-License-Identifier: MIT", APP_MIT_COPYRIGHT):
                if wanted not in head:
                    issues.append(f"{rel}: MIT header misses {wanted!r}")
    return issues


def map_touches_no_transmit(root):
    """The map path must not mention a transmit opcode, PTT, or key(."""
    issues = []
    for name in MAP_FILES:
        path = root / name
        if not path.is_file():
            issues.append(f"{name}: missing")
            continue
        text = path.read_text(encoding="utf-8")
        if "0x80" in text or "PTT" in text or "key(" in text:
            issues.append(f"{name}: transmit reference")
    return issues


REPORT_FILES = (
    "companion/app/src/main/java/dev/lodestone/companion/protocol/LogRecords.kt",
    "companion/app/src/main/java/dev/lodestone/companion/session/Diagnostics.kt",
    "companion/app/src/main/java/dev/lodestone/companion/ui/ReportScreen.kt",
)
REPORT_CAVEAT = "Notes are scrubbed for obvious callsigns and coordinates. The scrub is best effort. Leftover free text can survive."


def report_touches_no_transmit(root):
    """The report path must not mention a transmit opcode, PTT, or key(."""
    issues = []
    for name in REPORT_FILES:
        path = root / name
        if not path.is_file():
            issues.append(f"{name}: missing")
            continue
        text = path.read_text(encoding="utf-8")
        if "0x80" in text or "PTT" in text or "key(" in text:
            issues.append(f"{name}: transmit reference")
    return issues


def readme_leftover_free_text(root):
    text = safe_file(root, "README.md").read_text(encoding="utf-8")
    if REPORT_CAVEAT not in text:
        return ["README.md: missing leftover free text caveat"]
    return []


WARNING_PHRASES = ("untested", "do not use it on a real radio", "at your own risk", "no warranty", "liability", "transmit")
WARNING_UI = "companion/app/src/main/java/dev/lodestone/companion/ui/"


# These carry the app's sentence word for word; in a document it must be within the first 12 lines.
WARNING_SAME = ("docs/lodestone/FLASHING.md", "docs/lodestone/BACKUP.md", "docs/lodestone/USER-GUIDE.md",
                "docs/lodestone/BENCH-TESTS.md", "tools/lodestone/webflash/README.md", "tools/lodestone/release.sh",
                "tools/linktest/index.html", "tools/webble/index.html")


def untested_warning(root):
    """The untested warning must open the README and stay in the app, installer, flashing docs, pages and release notes."""
    def text(name):
        return safe_file(root, name).read_text(encoding="utf-8")

    issues = []
    installer = re.search(r"^UNTESTED_WARNING = \((.*?)\)$", text("tools/lodestone/lodestone-install.py"), re.S | re.M)
    app = re.search(r'const val UNTESTED_WARNING =\s*"([^"]*)"', text(WARNING_UI + "Components.kt"))
    places = {
        "README.md (first 25 lines)": "\n".join(text("README.md").splitlines()[:25]),
        "Components.kt": app.group(1) if app else "",
        "lodestone-install.py": re.sub(r'"\s+"', "", installer.group(1)) if installer else "",
    }
    for place, found in places.items():
        issues += [f"{place}: untested warning must say '{p}'" for p in WARNING_PHRASES
                   if p not in found.replace("*", "").lower()]
    for name in WARNING_SAME:
        found = text(name)
        if name.endswith(".md"):
            found = "\n".join(found.splitlines()[:12])
        if not app or app.group(1) not in found:
            issues.append(f"{name}: untested warning is missing")
    for name, use in ((WARNING_UI + "Screens.kt", "Banner(UNTESTED_WARNING"),
                      (WARNING_UI + "MoreScreens.kt", "Banner(UNTESTED_WARNING"),
                      ("tools/lodestone/lodestone-install.py", "self.say(UNTESTED_WARNING)")):
        if use not in text(name):
            issues.append(f"{name}: untested warning is not shown")
    return issues


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=["source", "size", "release", "publish-list"])
    parser.add_argument("--elf", type=Path, action="append", default=[])
    parser.add_argument("--min-free", type=int, default=0)
    stack = parser.add_mutually_exclusive_group()
    stack.add_argument("--stack", action="store_true",
                       help="size: analyze guarded stack use for ELFs built with -Z emit-stack-sizes")
    stack.add_argument("--stack-elf", type=Path,
                       help="size: analyze a matching instrumented build separately from the release ELF")
    parser.add_argument("--dist", type=Path)
    parser.add_argument("--previous-code")
    parser.add_argument("--strict-signed", action="store_true",
                        help="release phase only: also require the checksummed signed companion APK "
                             "(exact name, package and versionCode; signer pinned by "
                             "companion/SIGNING-CERT-SHA256, verified with the SDK tools)")
    args = parser.parse_args()
    root = HERE.parents[2]
    success = True

    def check(name, operation):
        nonlocal success
        try:
            issues, evidence = operation()
        except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
            issues, evidence = [str(error).replace("\n", " ")], ""
        if issues:
            success = False
            print(f"FAIL {name} | " + "; ".join(issues))
        else:
            print(f"PASS {name} | {evidence}")

    if args.phase == "source":
        names, scope = files(root)

        def clean():
            private, note = private_patterns(root)
            return hygiene(root, names, private), f"{len(names)} names and eligible contents ({scope}); {note}"

        check("hygiene", clean)
        if success:
            check("trademark", lambda: (trademark(root, names), "asset names, Required Notice and disclaimer"))
            check("README integrity", lambda: readme_integrity(root, names))
            check("untested warning", lambda: (untested_warning(root), "README, app, installer, flashing docs, pages and release notes carry it"))
            check("report transmit", lambda: (report_touches_no_transmit(root), "report files have no transmit reference"))
            check("report caveat", lambda: (readme_leftover_free_text(root), "README names leftover free text"))
            check("RX route checks", lambda: rxdiag_firmware_checks(root, names))
            check("map credit", lambda: (map_asset_has_credit(root), "Natural Earth SOURCE.txt"))
            check("map budget", lambda: (map_asset_within_budget(root), "basemap under 600 KB"))
            check("map inputs", lambda: (map_input_hashes(root), "pinned Natural Earth hashes"))
            check("map tiles", lambda: (no_tile_urls(root), "no tile URL in the app"))
            check("map transmit", lambda: (map_touches_no_transmit(root), "map files have no transmit reference"))
            check("Live View keypad codes", lambda: runpy.run_path(str(HERE / "keycodes.py"))["check"](root))
            check("screenshots", lambda: runpy.run_path(str(HERE / "screenshots.py"))["check"](root))
            check("FT8 credits", lambda: (ft8_credits(root), "pinned MIT and BSD-3-Clause ports"))
            check("FT8 receive only", lambda: (ft8_receive_only(root), "receive-only package boundaries"))
            check("app licences", lambda: (app_licences(root), "every Companion code file's SPDX header matches its origin"))
    elif args.phase == "size":
        if not args.elf:
            parser.error("size requires --elf")
        limits = tomllib.loads((HERE / "limits.toml").read_text())
        if args.stack_elf and len(args.elf) != 1:
            parser.error("--stack-elf requires exactly one release ELF")
        for elf in args.elf:
            def budget(elf=elf):
                evidence, fits = firmware_budget(elf, limits, min_free=args.min_free, stack=args.stack,
                                                 stack_elf=args.stack_elf)
                return ([] if fits else [evidence], evidence)
            check("firmware budget", budget)
    else:
        if args.dist is None:
            parser.error("release requires --dist")
        if args.phase == "publish-list":
            try:
                for name in sorted([*verified_assets(args.dist), "SHA256SUMS"]):
                    print(name)
            except (OSError, ValueError) as error:
                parser.exit(1, f"release: {error}\n")
            return 0
        check("release assets", lambda: ([], release_assets(args.dist, args.previous_code, strict=args.strict_signed)))
    return 0 if success else 1


if __name__ == "__main__":
    raise SystemExit(main())
