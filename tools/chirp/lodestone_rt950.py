# SPDX-License-Identifier: MIT
"""CHIRP driver for a Lodestone RT-950 memory file (file only).

The file is the text ``tools/loadch.py`` uploads: ``zone`` and ``ch`` lines with
``#`` comments, ending in ``end``. Opening it and saving without an edit writes
the same bytes. Editing a channel replaces that one ``ch`` line; every other
line, including the ``set``, ``preset`` and ``home`` lines and every comment,
is carried through verbatim.

Lodestone reuses CHIRP's memory CSV field names where they mean the same thing.
The terminal's own rules decide what may be written: frequencies must lie in
the same US amateur band on receive and transmit, HF channels below 64 MHz
must be simplex, and a transmit outside 64-1000 MHz is refused. Those checks
are imported from ``tools/lodestone/chirp-convert.py`` so there is one rule
set, not a second copy here.

Licence note: this module is MIT, like the rest of this repository's tools. It
imports CHIRP (GPL-3.0-or-later) at run time, which is allowed for a separate
tool; no CHIRP, Ferrite or RADTEL driver code is copied. The format facts come
from this repository's ``src/chans.h``, ``crates/ferrite-app/src/chan.rs``,
``term/cmd.rs`` and ``loadch.py``.
"""

import os
import re
import shlex
import sys

from chirp import chirp_common, directory, errors

_HERE = os.path.dirname(os.path.abspath(__file__))
_TOOLS = os.path.dirname(_HERE)
if _TOOLS not in sys.path:
    sys.path.insert(0, _TOOLS)
try:
    import importlib.util
    _cc_path = os.path.join(_TOOLS, "lodestone", "chirp-convert.py")
    _spec = importlib.util.spec_from_file_location("lode_chirp_convert", _cc_path)
    cc = importlib.util.module_from_spec(_spec)
    _spec.loader.exec_module(cc)
except (ImportError, OSError):  # running outside the repository
    cc = None

LINE_KINDS = ("set", "zone", "preset", "ch", "home")
CHANNEL_KEYS = {
    "name", "rx", "offset", "mode", "bw", "tone", "rxtone", "txtone",
    "power", "zone", "step", "squelch", "busy", "reverse", "skip", "aprs",
    "rxonly", "tx", "hidden", "priority", "endtone", "tail", "imported",
}
MODES = ["FM", "NFM", "AM", "USB", "LSB", "CW", "WFM", "NAM"]
POWERS = ["low", "mid", "high"]
# crates/ferrite-app/src/screens/hf.rs:60 and chan.rs:16, freq.rs:32: the radio's own receive range.
SSB_TOP = 3_000_000
RX_RANGES = ((15_000, 6_400_000), (1_800_000, 63_000_000), (75_600_000, 130_000_000))
DCS_RE = re.compile(r"^D([0-7]{1,3})([NI])$")


class LodestoneError(Exception):
    pass


def _freq_mhz(text):
    """A MHz word to integer 10 Hz units, or None (the converter's exact rule)."""
    return cc.freq10(text) if cc else None


def _rx_ok(f10):
    """Whether the radio receives a channel frequency (chan.rs rx_ok, freq.rs RX_RANGES)."""
    return f10 is not None and any(lo <= f10 <= hi for lo, hi in RX_RANGES)


def _tone_word_to_hz(word):
    """A terminal tone word to (kind, hertz, inverted) or None."""
    w = word.strip()
    if w in ("off", "none"):
        return None
    m = DCS_RE.match(w)
    if m:
        # CHIRP's number is the three digits themselves (D023N is 23, not octal 19).
        return ("dtcs", int(m.group(1)), m.group(2) == "I")
    try:
        return ("tone", float(w), False)
    except ValueError:
        return None


class _Channel:
    def __init__(self, number, items):
        self.number = number          # 0-based
        self.items = items            # ordered tokens after 'ch <n>'


class _Zone:
    def __init__(self, number, name, items):
        self.number = number
        self.name = name
        self.items = items


@directory.register
class LodestoneRT950Radio(chirp_common.FileBackedRadio):
    """A Lodestone RT-950 memory file."""

    VENDOR = "Lodestone"
    MODEL = "RT-950"
    FILE_EXTENSION = "txt"

    @classmethod
    def match_model(cls, filedata, filename):
        if not filename.lower().endswith(".txt"):
            return False
        head = bytes(filedata[:4096])
        return b"\nch " in head or head.startswith(b"ch ") or \
            b"Ferrite dump" in head

    def __init__(self, pipe=None):
        chirp_common.FileBackedRadio.__init__(self, None)
        self._text = ""
        self._lines = []
        self._channels = {}
        self._zones = {}
        self._zone_of = {}
        self._touched = set()
        self._zone_touched = set()
        self._staged = set()
        self._erased_raw = set()
        self._eol = "\n"
        self._dirty = False
        if isinstance(pipe, (str, bytes)) or hasattr(pipe, "read"):
            self.load(pipe)

    # ---- file -----------------------------------------------------------

    def load(self, filename):
        try:
            with open(filename, "rb") as f:
                data = f.read()
        except OSError as exc:
            raise errors.RadioError("cannot read %s: %s" % (filename, exc))
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            raise errors.RadioError(
                "%s is not UTF-8 text: re-save the memory export as text" %
                filename)
        self._load_text(text)
        self._filename = filename

    def _load_text(self, text):
        raw_lines = text.splitlines(keepends=True)
        if not raw_lines:
            raise errors.RadioError("the file is empty")
        seen_kind = False
        last_content = max((i for i, l in enumerate(raw_lines, 1) if l.strip()), default=0)
        for i, line in enumerate(raw_lines, 1):
            s = line.strip()
            if not s:
                continue
            if s.startswith("#"):
                m = re.search(r"#\s*Ferrite dump v(\d+)", s)
                if m and int(m.group(1)) != 1:
                    raise errors.RadioError(
                        "file version v%s is newer than this driver reads (v1)"
                        % m.group(1))
                continue
            words = s.split(None, 1)
            kind = words[0].lower()
            if kind not in LINE_KINDS and kind != "end":
                raise errors.RadioError(
                    "line %d: %r is not a Lodestone memory-file line" %
                    (i, s[:30]))
            if kind == "end":
                if i != last_content:
                    raise errors.RadioError(
                        "line %d: 'end' is followed by more lines" % i)
                break
            if kind not in LINE_KINDS:
                raise errors.RadioError("line %d: unknown line %r" % (i, kind))
            seen_kind = True
        else:
            raise errors.RadioError(
                "the file ends without 'end': it looks cut short")
        if not seen_kind:
            raise errors.RadioError("the file holds no zone, ch or home line")

        self._text = text
        self._lines = raw_lines
        self._eol = "\r\n" if "\r\n" in text else "\n"
        self._channels = {}
        self._zones = {}
        self._zone_of = {}
        self._touched = set()
        self._zone_touched = set()
        self._staged = set()
        self._erased_raw = set()
        self._dirty = False
        for idx, line in enumerate(raw_lines):
            s = line.strip()
            if not s or s.startswith("#"):
                continue
            try:
                toks = shlex.split(s)
            except ValueError as exc:
                raise errors.RadioError("line %d: %s" % (idx + 1, exc))
            if not toks:
                continue
            kind = toks[0].lower()
            if kind == "ch":
                if len(toks) < 4 or not toks[1].isdigit():
                    raise errors.RadioError(
                        "line %d: 'ch' needs a number, a name and a "
                        "receive frequency" % (idx + 1))
                num = int(toks[1]) - 1
                if not 0 <= num < 4000:
                    raise errors.RadioError(
                        "line %d: channel %d is outside 1 to 4000" %
                        (idx + 1, num + 1))
                self._channels[num] = _Channel(num, toks[2:])
                self._zone_of[num] = self._parse_zone_number(toks[2:])
            elif kind == "zone":
                if len(toks) < 3 or not toks[1].isdigit():
                    raise errors.RadioError(
                        "line %d: 'zone' needs a number and a name" % (idx + 1))
                num = int(toks[1]) - 1
                self._zones[num] = _Zone(num, toks[2], toks[3:])
        if not self._channels:
            raise errors.RadioError("the file holds no channels")

    def save(self, filename):
        text = self._render()
        data = text.encode("utf-8")
        tmp = filename + ".tmp"
        with open(tmp, "wb") as f:
            f.write(data)
        os.replace(tmp, filename)

    @staticmethod
    def _ending(raw):
        return "\r\n" if raw.endswith("\r\n") else ("\n" if raw.endswith("\n") else "")

    def _zone_only_line(self, raw, number):
        """Change just the zone word of an otherwise untouched raw line."""
        ending = self._ending(raw)
        body = raw[:len(raw) - len(ending)] if ending else raw
        zone = self._zone_of.get(number)
        word = "zone=%d" % (zone + 1) if zone is not None and zone in self._zones else "zone=none"
        # Only the real field, never a quoted name such as "Net zone=1".
        parts = re.split(r'("(?:[^"\\]|\\.)*")', body)
        replaced = False
        for i in range(0, len(parts), 2):
            parts[i], n = re.subn(r"zone=(?:[0-9]+|none)", word, parts[i], count=1)
            if n:
                replaced = True
                break
        changed = "".join(parts)
        if not replaced:
            changed = body + " " + word
        return changed + ending

    def _render(self):
        if not self._dirty and self._text:
            return self._text
        out = []
        for raw in self._lines:
            s = raw.strip()
            if s and not s.startswith("#"):
                toks = shlex.split(s)
                if toks and toks[0].lower() == "ch" and len(toks) > 1 and \
                        toks[1].isdigit():
                    number = int(toks[1]) - 1
                    if s in self._erased_raw:
                        continue
                    if number in self._touched:
                        ch = self._channels[number]
                        items = self._sync_zone(ch.items,
                                               self._zone_of.get(number))
                        out.append("ch %d %s%s" % (number + 1,
                                                  " ".join(items),
                                                  self._ending(raw)))
                        continue
                    if number in self._zone_touched:
                        out.append(self._zone_only_line(raw, number))
                        continue
            out.append(raw)
        staged = sorted(n for n in self._channels if n in self._staged)
        if staged:
            while out and out[-1].strip() == "":
                out.pop()
            end_at = next((i for i, l in enumerate(out)
                           if l.strip().lower() == "end"), len(out))
            for n in staged:
                ch = self._channels[n]
                items = self._sync_zone(ch.items, self._zone_of.get(n))
                out.insert(end_at, "ch %d %s%s" % (n + 1, " ".join(items),
                                                   self._eol))
        self._lines = out
        self._staged.clear()
        return "".join(out)

    # ---- features -------------------------------------------------------

    def get_features(self):
        rf = chirp_common.RadioFeatures()
        rf.has_bank = True
        rf.has_bank_names = bool(self._zones)
        rf.has_name = True
        rf.valid_name_length = 16
        rf.valid_characters = chirp_common.CHARSET_ASCII
        rf.has_mode = True
        rf.valid_modes = MODES
        rf.has_offset = True
        rf.valid_duplexes = ["", "+", "-", "split", "off"]
        rf.has_cross = True
        rf.has_ctone = True
        rf.has_rx_dtcs = True
        rf.has_dtcs = True
        rf.valid_tmodes = ["", "Tone", "TSQL", "DTCS", "Cross"]
        rf.valid_cross_modes = [
            "Tone->Tone", "Tone->DTCS", "DTCS->Tone", "DTCS->DTCS",
            "->Tone", "Tone->", "->DTCS", "DTCS->",
        ]
        rf.valid_tones = tuple(chirp_common.TONES)
        rf.valid_dtcs_codes = tuple(chirp_common.ALL_DTCS_CODES)
        rf.has_dtcs_polarity = True
        rf.valid_dtcs_pols = ["NN", "NR", "RN", "RR"]
        rf.valid_power_levels = [
            chirp_common.PowerLevel("Low"),
            chirp_common.PowerLevel("Mid"),
            chirp_common.PowerLevel("High"),
        ]
        # CHIRP's valid_bands are hertz and describe what the radio receives (not only the
        # amateur bands the upload rules use), so an airband receive channel validates too.
        rf.valid_bands = [(lo * 10, hi * 10) for lo, hi in RX_RANGES]
        rf.valid_skips = ["", "S", "P"]
        rf.memory_bounds = (0, 3999)
        rf.can_delete = True
        rf.has_settings = False
        rf.has_comment = False
        return rf

    # ---- channels -------------------------------------------------------

    def _channel_items(self, number):
        ch = self._channels.get(number)
        return list(ch.items) if ch else None

    def _parse_zone_number(self, items):
        for t in items:
            if t.startswith("zone=") and t[5:].isdigit():
                return int(t[5:]) - 1
        return None

    def _sync_zone(self, items, zone):
        kept = [t for t in items[2:]
                 if not (t.startswith("zone=") or t == "zone=none")]
        if zone is not None and zone in self._zones:
            kept.append("zone=%d" % (zone + 1))
        return items[:2] + kept

    def _get_items(self, items):
        name = ""
        rx = None
        vals = {}
        # The tokens after the name and receive, in order: (key, value) for `key=value`,
        # (flag, None) for a bare flag. The order matters for skip/priority, which exclude
        # each other (term/cmd.rs field's `flag`).
        order = []
        i = 0
        while i < len(items):
            t = items[i]
            if i == 0:
                name = t
            elif i == 1:
                rx = t
            elif "=" in t:
                k, v = t.split("=", 1)
                vals[k] = v
                order.append((k, v))
            else:
                order.append((t, None))
            i += 1
        return name, rx, vals, order

    @staticmethod
    def _flag_on(word):
        """term/cmd.rs on_off(): a bare flag is on; a value is off only for `off`/`no`."""
        return word is None or str(word).strip().lower() not in ("off", "no")

    def get_memory(self, number):
        if number not in self._channels:
            mem = chirp_common.Memory(number)
            mem.empty = True
            return mem
        items = self._channels[number].items
        name, rx, vals, order = self._get_items(items)
        mem = chirp_common.Memory(number)
        mem.name = name
        mem.freq = (_freq_mhz(rx) or 0) * 10
        duplex = vals.get("offset", "simplex")
        tx = None
        if duplex == "simplex":
            mem.duplex = ""
            mem.offset = 0
        elif duplex == "split":
            mem.duplex = "split"
            mem.offset = (_freq_mhz(vals.get("tx", "")) or 0) * 10
        else:
            sign = duplex[0]
            mem.duplex = sign
            mem.offset = (_freq_mhz(duplex[1:]) or 0) * 10
        rx_only = False
        skip = ""
        for k, v in order:
            on = self._flag_on(v)
            if k == "rxonly":
                rx_only = on
            elif k == "skip":
                skip = "S" if on else ("" if skip == "S" else skip)
            elif k == "priority":
                skip = "P" if on else ("" if skip == "P" else skip)
        if rx_only:
            mem.duplex = "off"
            mem.offset = 0
        mem.mode = vals.get("mode", "FM")
        mem.power = {"low": chirp_common.PowerLevel("Low"),
                     "mid": chirp_common.PowerLevel("Mid"),
                     "high": chirp_common.PowerLevel("High")}.get(
                         vals.get("power", ""), None)
        mem.skip = skip
        tx_w = vals.get("txtone", vals.get("tone", "off"))
        rx_w = vals.get("rxtone", vals.get("tone", "off"))
        self._apply_tones(mem, tx_w, rx_w)
        mem.immutable = []
        return mem

    def _apply_tones(self, mem, tx_w, rx_w):
        """CHIRP's convention: Tone is transmit only; TSQL and DTCS are both directions;
        a single receive side or a split pair is Cross. `tone=` in the file means both."""
        tx = _tone_word_to_hz(tx_w)
        rx = _tone_word_to_hz(rx_w)
        # CHIRP's own defaults are 88.5/88.5, so an absent side is left alone and the
        # row writer below only reads the side the cross mode names.
        # Leave CHIRP's own default DCS code alone; the row writer only reads the side
        # the mode names, so an untouched code can never be written by mistake.
        mem.tmode = ""
        if tx is None and rx is None:
            return
        mem.dtcs_polarity = "%s%s" % (
            "R" if (tx and tx[0] == "dtcs" and tx[2]) else "N",
            "R" if (rx and rx[0] == "dtcs" and rx[2]) else "N")
        if tx and rx and tx == rx:
            if tx[0] == "dtcs":
                mem.tmode = "DTCS"
                mem.dtcs = tx[1]
            else:
                mem.tmode = "TSQL"
                mem.ctone = rx[1]
            return
        left = "DTCS" if tx and tx[0] == "dtcs" else ("Tone" if tx else "")
        right = "DTCS" if rx and rx[0] == "dtcs" else ("Tone" if rx else "")
        if tx and not rx and tx[0] != "dtcs":
            mem.tmode = "Tone"
            mem.rtone = tx[1]
            return
        if rx and not tx and rx[0] != "dtcs":
            mem.tmode = "Cross"
            mem.cross_mode = "->Tone"
            mem.ctone = rx[1]
            return
        mem.tmode = "Cross"
        mem.cross_mode = "%s->%s" % (left, right)
        if tx:
            if tx[0] == "dtcs":
                mem.dtcs = tx[1]
            else:
                mem.rtone = tx[1]
        if rx:
            if rx[0] == "dtcs":
                mem.rx_dtcs = rx[1]
            else:
                mem.ctone = rx[1]

    def _memory_row(self, mem):
        """A CHIRP memory as a row for the shared converter's rules."""
        if mem.freq <= 0:
            return None
        duplex = mem.duplex
        row = {
            "Location": str(mem.number + 1),
            "Name": mem.name or "",
            "Frequency": _hz_mhz(mem.freq),
            "Duplex": duplex,
            "Offset": _hz_mhz(mem.offset) if duplex in ("+", "-", "split") else "",
            "Mode": mem.mode,
            "Skip": mem.skip if mem.skip in ("S", "P") else "",
            "Tone": "", "rToneFreq": "", "cToneFreq": "",
            "DtcsCode": "", "RxDtcsCode": "", "DtcsPolarity": "NN",
            "CrossMode": "",
        }
        if mem.tmode == "Tone":
            row["Tone"] = "Tone"
            row["rToneFreq"] = "%.1f" % (mem.rtone or 0)
        elif mem.tmode == "TSQL":
            row["Tone"] = "TSQL"
            row["cToneFreq"] = "%.1f" % (mem.ctone or 0)
        elif mem.tmode == "DTCS":
            row["Tone"] = "DTCS"
            row["DtcsCode"] = "%03d" % (mem.dtcs or 0)
            row["DtcsPolarity"] = mem.dtcs_polarity
        elif mem.tmode == "Cross":
            row["Tone"] = "Cross"
            row["CrossMode"] = mem.cross_mode
            tx_kind, rx_kind = (part.strip() for part in mem.cross_mode.split("->", 1))
            if tx_kind == "Tone" and mem.rtone:
                row["rToneFreq"] = "%.1f" % mem.rtone
            if rx_kind == "Tone" and mem.ctone:
                row["cToneFreq"] = "%.1f" % mem.ctone
            if tx_kind == "DTCS" and mem.dtcs:
                row["DtcsCode"] = "%03d" % mem.dtcs
            if rx_kind == "DTCS" and mem.rx_dtcs:
                row["RxDtcsCode"] = "%03d" % mem.rx_dtcs
            row["DtcsPolarity"] = mem.dtcs_polarity
        return row

    def set_memory(self, mem):
        _check_channel(mem.number)
        if mem.empty:
            self.erase_memory(mem.number)
            return
        row = self._memory_row(mem)
        if row is None:
            raise errors.InvalidValueError("channel %d has no receive "
                                            "frequency" % (mem.number + 1))
        name, name_orig = cc.clean_name(mem.name)
        rx = cc.freq10(_hz_mhz(mem.freq))
        duplex = mem.duplex
        tx = rx
        split = False
        rx_only = duplex == "off"
        if duplex == "split":
            tx = int(mem.offset) // 10
            split = True
        elif duplex == "+":
            tx = rx + int(mem.offset) // 10
        elif duplex == "-":
            tx = rx - int(mem.offset) // 10
        elif duplex in ("", "off"):
            tx = rx
        else:
            raise errors.InvalidValueError(
                "duplex %r is not one this file writes" % duplex)
        if rx is None or not _rx_ok(rx):
            raise errors.InvalidValueError(
                "receive frequency %s is outside the radio's receiving range"
                % _hz_mhz(mem.freq))
        # A receive-only channel never widens transmit: only its receive range is checked.
        if not rx_only:
            brx = cc.band_of(rx)
            btx = cc.band_of(tx)
            if brx is None or btx is None or brx != btx:
                raise errors.InvalidValueError(
                    "receive or transmit frequency outside the same US amateur "
                    "band")
        mode = (mem.mode or "").upper()
        if mode not in MODES:
            raise errors.InvalidValueError(
                "mode %r is not one this file writes" % mem.mode)
        if rx < cc.HF_TOP:
            # crates/ferrite-app/src/screens/hf.rs:398 channel_mode_ok: AM anywhere,
            # USB/LSB/CW below 30 MHz, FM/NFM from 18 MHz; every HF channel is simplex.
            ok = (mode == "AM" or
                  mode in ("USB", "LSB", "CW") and rx < SSB_TOP or
                  mode in ("FM", "NFM") and rx >= cc.FM_LO)
            if not ok:
                raise errors.InvalidValueError(
                    "mode %r is not accepted on an HF channel at %s" %
                    (mem.mode, _hz_mhz(mem.freq)))
            if tx != rx:
                raise errors.InvalidValueError(
                    "HF channels must be simplex below 64 MHz")
        if not rx_only and any(lo <= tx < hi for lo, hi in cc.CW_ONLY):
            raise errors.InvalidValueError(
                "transmit frequency in a CW-only sub-band: no FM privilege "
                "there")
        if (not rx_only and (split or tx != rx)) and \
                not cc.TX_LO <= tx < cc.TX_HI:
            raise errors.InvalidValueError(
                "transmit frequency outside 64-1000 MHz: the radio refuses it")
        t = cc.tones(row)
        if isinstance(t, str):
            raise errors.InvalidValueError(t)
        txtone, rxtone = t
        # PowerLevel is falsey at 0 dBm, so test for None rather than relying on bool().
        power_level = "" if mem.power is None else str(mem.power)
        power = {"Low": "low", "Mid": "mid", "High": "high"}.get(power_level, "low")
        skip = "skip" if mem.skip == "S" else (
            "priority" if mem.skip == "P" else None)
        fields = [
            '"%s"' % name.replace("\\", "\\\\").replace('"', '\\"'),
            cc.mhz5(rx),
        ]
        if split:
            fields += ["offset=split", "tx=%s" % cc.mhz5(tx)]
        elif tx == rx:
            fields.append("offset=simplex")
        else:
            d = tx - rx
            fields.append("offset=%s%s" % ("+" if d > 0 else "-",
                                           cc.mhz5(abs(d))))
        fields.append("mode=%s" % mode)
        if txtone == rxtone:
            fields.append("tone=%s" % txtone)
        else:
            fields += ["txtone=%s" % txtone, "rxtone=%s" % rxtone]
        fields.append("power=%s" % power)
        if skip:
            fields.append(skip)
        if rx_only:
            fields.append("rxonly")
        items = self._channel_items(mem.number)
        is_new = items is None
        if is_new:
            items = list(fields)
        else:
            items = self._replace_fields(items, fields)
        self._channels[mem.number] = _Channel(mem.number, items)
        if mem.number not in self._zone_of:
            self._zone_of[mem.number] = None
        if is_new:
            self._staged.add(mem.number)
        self._touched.add(mem.number)
        self._dirty = True

    REPLACE_KEYS = {"offset", "tx", "mode", "tone", "txtone", "rxtone",
                    "power", "skip", "priority", "rxonly"}

    def _replace_fields(self, old_items, fields):
        """Rewrite the modeled positionals and fields; every other token survives."""
        kept = [t for t in old_items[2:]
                if t.split("=", 1)[0] not in self.REPLACE_KEYS]
        return fields + kept

    def erase_memory(self, number):
        _check_channel(number)
        if number in self._channels:
            kept = []
            skipped = set()
            for raw in self._lines:
                s = raw.strip()
                try:
                    toks = shlex.split(s)
                except ValueError:
                    toks = []
                if toks and toks[0].lower() == "ch" and len(toks) > 1 and \
                        toks[1].isdigit() and int(toks[1]) - 1 == number:
                    skipped.add(s)
                    continue
                kept.append(raw)
            self._lines = kept
            self._erased_raw -= skipped
            del self._channels[number]
            self._zone_of.pop(number, None)
            self._staged.discard(number)
            self._touched.discard(number)
            self._zone_touched.discard(number)
            self._dirty = True



    # ---- banks ---------------------------------------------------------

    def get_bank_model(self):
        return LodestoneBankModel(self)

    def get_mapping_models(self):
        return [self.get_bank_model()] if self._zones else []

    # ---- serial -------------------------------------------------------------

    def sync_in(self):
        raise errors.RadioError("not supported yet")

    def sync_out(self):
        raise errors.RadioError("not supported yet")


def _check_channel(number):
    """Refuse a channel number outside the file's 1 to 4000 range."""
    try:
        n = int(number)
    except (TypeError, ValueError):
        raise errors.InvalidMemoryLocation(number)
    if n < 0 or n >= 4000:
        raise errors.InvalidMemoryLocation(number)


class LodestoneBankModel(chirp_common.BankModel):
    def __init__(self, radio):
        self._radio = radio

    def get_num_mappings(self):
        return len(self._radio._zones)

    def get_mappings(self):
        return [chirp_common.Bank(self, z.number, z.name)
                for z in sorted(self._radio._zones.values(),
                                key=lambda z: z.number)]

    def get_mapping_memories(self, bank):
        nums = [n for n, z in self._radio._zone_of.items()
                if z == bank.get_index()]
        return [self._radio.get_memory(n) for n in sorted(nums)]

    def get_memory_mappings(self, memory):
        z = self._radio._zone_of.get(memory.number)
        if z is None or z not in self._radio._zones:
            return []
        return [chirp_common.Bank(self, z, self._radio._zones[z].name)]

    def add_memory_to_mapping(self, memory, bank):
        _check_channel(memory.number)
        self._radio._zone_of[memory.number] = bank.get_index()
        self._radio._zone_touched.add(memory.number)
        self._radio._dirty = True

    def remove_memory_from_mapping(self, memory, bank):
        if self._radio._zone_of.get(memory.number) == bank.get_index():
            self._radio._zone_of[memory.number] = None
            self._radio._zone_touched.add(memory.number)
            self._radio._dirty = True

    def get_mapping_index(self, memory, mapping):
        return 0 if self._radio._zone_of.get(memory.number) == \
            mapping.get_index() else None

    def set_mapping_index(self, memory, mapping, index):
        self._radio._zone_of[memory.number] = mapping.get_index()
        self._radio._zone_touched.add(memory.number)
        self._radio._dirty = True


def _hz_mhz(hz):
    """Hertz to the CSV's five-decimal MHz text."""
    f10 = int(hz) // 10
    return "%d.%05d" % (f10 // 100000, f10 % 100000)
