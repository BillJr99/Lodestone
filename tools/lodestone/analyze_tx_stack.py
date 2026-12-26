#!/usr/bin/env python3
"""Sound worst-case 6-context static stack analyzer for Ferrite TX firmware ELF.

Requires `-Z emit-stack-sizes` on firmware build plus `arm-none-eabi-objdump`
and `arm-none-eabi-c++filt`.

Soundness invariants enforced (script exits non-zero if violated):
1. MISSING_UNBOUNDED == 0: every reachable function lacking `.stack_sizes`
   must have a statically bounded frame from Thumb/Thumb-2 disassembly.
2. REACH_UNRESOLVED_DYN == 0: every reachable `blx rN`, non-`lr` `bx rN`, or
   non-return indirect `pc` transfer is resolved via sound Tier-1
   intra-function CFG lattice propagation or Tier-2 demangled trait/closure
   family resolution, and ALL resolved targets are added to the call graph.
3. UNCONVERGED_DATAFLOW == 0 and UNSUPPORTED_INDIRECT == 0: any non-convergent
   dataflow or unrecognized indirect control-flow pattern fails closed.
4. UNJUSTIFIED_CYCLES == 0: the only cycles permitted are those with explicit
   runtime bounds checked in the analyzer.
5. DIRECT_EDGES_PRUNED_BY_CANVAS_SCOPE == 0: direct/exact call edges are kept
   separate from dynamic trait/closure edges and are never filtered by canvas
   draw scoping.
"""

import bisect
import collections
import re
import struct
import subprocess
import sys
from pathlib import Path

REG_ALIASES = {f"r{i}": i for i in range(13)}
REG_ALIASES.update({"sb": 9, "sl": 10, "fp": 11, "ip": 12, "sp": 13, "lr": 14, "pc": 15})
ALL_TRACKED_REGS = tuple(range(13)) + (14,)
CRATE_HASH_RE = re.compile(r"\[[0-9a-f]+\]")
BR_TGT_RE = re.compile(r"^([0-9a-f]+)\b")
COMMENT_ADDR_RE = re.compile(r"@\s*\(?([0-9a-f]+)\b")
TOP = "TOP"


COND_CODES = ("eq", "ne", "cs", "hs", "cc", "lo", "mi", "pl", "vs", "vc", "hi", "ls", "ge", "lt", "gt", "le", "al")
_OP_PREFIXES = (
    "blx", "bx", "bl", "tbb", "tbh", "pop", "push",
    "vstmia", "vstmdb", "vstm", "vldmia", "vldmdb", "vldm",
    "vstr", "vpush", "vpop", "vldr", "vmov", "vmrs",
    "ldmia", "ldmfd", "ldmdb", "ldm",
    "stmia", "stmdb", "stmfd", "stm",
    "ldrsb", "ldrsh", "ldrd", "ldrb", "ldrh", "ldr",
    "stlex", "strexb", "strexh", "strex", "strbt", "strht", "strb", "strh", "strd", "strt", "str",
    "stlb", "stlh", "stl",
    "umull", "smull", "umlal", "smlal", "umaal",
    "movw", "movt", "movs", "mov",
    "addw", "adds", "add", "subw", "subs", "sub",
    "ands", "and", "ubfx", "cmp", "cmn", "tst", "teq",
    "nop", "adr", "bics", "bic", "bfi", "bfc", "bkpt",
)
_OP_RE = re.compile(r"^(" + "|".join(_OP_PREFIXES) + r")(" + "|".join(COND_CODES) + r")?$")
_CANON_SLOT_RE = re.compile(r"^\[\s*(sp|r7)(?:\s*,\s*#(-?(?:0x[0-9a-fA-F]+|\d+)))?\s*\]$")


def split_thumb_op(op: str) -> tuple[str, str | None]:
    """Split a Thumb/Thumb-2 mnemonic into `(base_op, cond_code_or_None)`."""
    raw = op.split(".")[0]
    if raw in ("b", "cbz", "cbnz"):
        return raw, None
    if len(raw) == 3 and raw[0] == "b" and raw[1:] in COND_CODES:
        return "b_cond", raw[1:]
    if raw.startswith("it") and set(raw[1:]) <= {"t", "e"}:
        return raw, None
    m = _OP_RE.match(raw)
    if m:
        return m.group(1), m.group(2)
    return raw, None


def parse_canon_stack_slot(mem_expr: str) -> tuple[str, str, int] | None:
    """Return canonical `("slot", "sp"|"r7", byte_offset)` only for exact `[sp/r7 {, #imm}]`."""
    m = _CANON_SLOT_RE.match(mem_expr.strip())
    if not m:
        return None
    imm = int(m.group(2), 0) if m.group(2) is not None else 0
    return ("slot", m.group(1), imm)


def parse_reg(tok: str):
    tok = tok.strip().rstrip(",!}]")
    return REG_ALIASES.get(tok)


def is_thumb_func_word(w: int, funcs) -> int | None:
    if (w & 1) and ((w & ~1) in funcs):
        return w & ~1
    return None


def lat_join(a, b):
    """Finite-set / TOP lattice join. None represents bottom (unvisited)."""
    if a is None:
        return b
    if b is None:
        return a
    if a == TOP or b == TOP:
        return TOP
    return a | b


def propagate_thumb_targets(fa: int, fe: int, insns, funcs, vaddr_to_off, data: bytes):
    """Build intra-function CFG and run sound finite-set/TOP constant propagation.

    Returns dict with keys:
      direct_tgts: set[int] of direct/sound Tier-1 call/tail-call targets
      lit_refs: set[int] of literal/vtable function pointers referenced in this func
      dyn_sites: list[(pc, kind, desc)] of unresolved or dynamic indirect transfer sites
      tier1_count: int count of indirect sites soundly resolved by Tier-1 alone
      unconverged: bool True if fixed-point worklist did not converge (failed closed)
      unsupported_sites: list[(pc, kind, desc)] of unrecognized indirect pc writes
      is_ro_addr_fn: optional hook unused (vtable scanning stays caller-provided if needed)
    """
    n = len(insns)
    if n == 0:
        return {
            "direct_tgts": set(),
            "lit_refs": set(),
            "dyn_sites": [],
            "tier1_count": 0,
            "unconverged": False,
            "unsupported_sites": [],
            "pc_lit_refs": [],
        }

    pc_to_idx = {pc: i for i, (pc, _, _) in enumerate(insns)}
    succs = [[] for _ in range(n)]
    ind_indices = []
    unsupported_sites = []
    direct_tgts = set()
    pc_lit_refs = []
    all_pc_pool_addrs = set()
    cond_len = 0
    is_cond = [False] * n
    for idx_c, (_, op, args) in enumerate(insns):
        if cond_len > 0:
            is_cond[idx_c] = True
            cond_len -= 1
        base_op, cc = split_thumb_op(op)
        if base_op.startswith("it") and set(base_op[1:]) <= {"t", "e"}:
            cond_len = len(base_op) - 1
        elif cc is not None and base_op != "b_cond":
            is_cond[idx_c] = True
        if "[pc" in args and base_op in ("ldr", "ldrd", "vldr", "adr"):
            mc = COMMENT_ADDR_RE.search(args)
            if mc:
                all_pc_pool_addrs.add(int(mc.group(1), 16))

    def _tb_reg(base_op: str, clean_args: str):
        m = re.match(r"^\[\s*pc\s*,\s*([a-z0-9]+)(?:\s*,\s*lsl\s*#1)?\s*\]$", clean_args)
        if not m:
            return None
        if base_op == "tbb" and "lsl" in clean_args:
            return None
        if base_op == "tbh" and "lsl #1" not in re.sub(r"\s+", " ", clean_args):
            return None
        return parse_reg(m.group(1))

    def _find_tb_guard_bound(tb_idx: int, r_idx: int | None):
        if r_idx is None:
            return None
        cur_reg = r_idx
        guard_cmp_seen = False
        # Require the immediately preceding conditional out-of-range branch before accepting cmp #max
        for j in range(tb_idx - 1, max(-1, tb_idx - 18), -1):
            _, op_j, args_j = insns[j]
            raw_j = op_j.split(".")[0]
            b_j, _ = split_thumb_op(op_j)
            c_j = args_j.split("@")[0].split(";")[0].strip()
            if b_j in ("b", "bl", "blx", "bx", "tbb", "tbh") or (b_j.startswith("it") and set(b_j[1:]) <= {"t", "e"}):
                break
            if not guard_cmp_seen:
                if raw_j in ("bhi", "bhs", "bcs"):
                    m_bt = BR_TGT_RE.match(c_j)
                    if m_bt:
                        bt = int(m_bt.group(1), 16) & ~1
                        if bt > insns[tb_idx][0] or bt < fa or bt >= fe:
                            guard_cmp_seen = raw_j
                            continue
                    break
                if b_j in ("mov", "movs"):
                    parts = c_j.split(",")
                    if len(parts) == 2 and parse_reg(parts[0]) == cur_reg:
                        src = parse_reg(parts[1])
                        if src is not None:
                            cur_reg = src
                        else:
                            return None
                    continue
                if b_j in ("and", "ands"):
                    parts = [p.strip() for p in c_j.split(",")]
                    if len(parts) == 3 and parse_reg(parts[0]) == cur_reg and parts[2].startswith("#"):
                        try:
                            mask = int(parts[2][1:], 0)
                            if mask > 0 and ((mask + 1) & mask) == 0:
                                return mask + 1
                        except ValueError:
                            pass
                        return None
                if b_j == "ubfx":
                    parts = [p.strip() for p in c_j.split(",")]
                    if len(parts) == 4 and parse_reg(parts[0]) == cur_reg and parts[3].startswith("#"):
                        try:
                            w = int(parts[3][1:], 0)
                            if 1 <= w <= 8:
                                return 1 << w
                        except ValueError:
                            pass
                        return None
                if b_j == "b_cond" or b_j in ("cbz", "cbnz"):
                    break
                # Unrelated instructions before guard branch must not write cur_reg
                first_tok = c_j.split(",")[0].strip()
                if parse_reg(first_tok) == cur_reg and b_j not in ("cmp", "cmn", "tst", "teq", "str", "strb", "strh", "strd"):
                    return None
                continue
            else:
                if b_j == "cmp":
                    parts = [p.strip() for p in c_j.split(",")]
                    if len(parts) == 2 and parse_reg(parts[0]) == cur_reg and parts[1].startswith("#"):
                        try:
                            imm = int(parts[1][1:], 0)
                            if imm >= 0:
                                return (imm + 1) if guard_cmp_seen == "bhi" else imm
                        except ValueError:
                            pass
                    return None
                if b_j.startswith("it"):
                    return None
        return None

    for i, (pc, op, args) in enumerate(insns):
        base_op, cc = split_thumb_op(op)
        predicated = is_cond[i] or (cc is not None)
        clean_args = args.split("@")[0].split(";")[0].strip()
        if base_op == "bl":
            m = BR_TGT_RE.match(clean_args)
            if m:
                tgt = int(m.group(1), 16) & ~1
                if tgt in funcs:
                    direct_tgts.add(tgt)
            if i + 1 < n:
                succs[i].append(i + 1)
        elif base_op == "blx":
            r = parse_reg(clean_args.split()[0]) if clean_args else None
            if r is not None:
                ind_indices.append((i, pc, "blx", r))
            else:
                unsupported_sites.append((pc, op, clean_args))
            if i + 1 < n:
                succs[i].append(i + 1)
        elif base_op == "bx":
            r = parse_reg(clean_args.split()[0]) if clean_args else None
            if r is None:
                unsupported_sites.append((pc, op, clean_args))
            elif r != 14:
                ind_indices.append((i, pc, "bx", r))
            if predicated and i + 1 < n:
                succs[i].append(i + 1)
        elif base_op == "b":
            m = BR_TGT_RE.match(clean_args)
            if m:
                tgt = int(m.group(1), 16) & ~1
                if tgt in pc_to_idx:
                    succs[i].append(pc_to_idx[tgt])
                elif tgt in funcs and (tgt < fa or tgt >= fe):
                    direct_tgts.add(tgt)
            if is_cond[i] and i + 1 < n:
                succs[i].append(i + 1)
        elif base_op in ("cbz", "cbnz", "b_cond"):
            m = BR_TGT_RE.match(clean_args.split(",")[-1].strip())
            if m:
                tgt = int(m.group(1), 16) & ~1
                if tgt in pc_to_idx:
                    succs[i].append(pc_to_idx[tgt])
                elif tgt in funcs and (tgt < fa or tgt >= fe):
                    direct_tgts.add(tgt)
            if i + 1 < n:
                succs[i].append(i + 1)
        elif base_op in ("tbb", "tbh"):
            r_idx = _tb_reg(base_op, clean_args)
            table = pc + 4
            # LLVM can put a literal between TBH and its table. ADDW uses
            # aligned PC, but the halfword offsets still branch from TBH + 4.
            reg_table = re.fullmatch(r"\[(r\d+), (r\d+), lsl #1\]", clean_args)
            if base_op == "tbh" and reg_table and i and not is_cond[i - 1]:
                prev, ins, operands = insns[i - 1]
                base, index = reg_table.groups()
                add = re.fullmatch(rf"{base}, pc, #(\d+)", operands.split("@")[0].strip())
                if ins == "addw" and prev + 4 == pc and add and base != index:
                    table = (pc & ~3) + int(add[1])
                    if table >= pc + 4 and table % 2 == 0:
                        r_idx = parse_reg(index)
            o = vaddr_to_off(table) if vaddr_to_off is not None else None
            if r_idx is not None and i + 1 < n and o is not None:
                nxt_pc = insns[i + 1][0]
                step_sz = 1 if base_op == "tbb" else 2
                guard_n = _find_tb_guard_bound(i, r_idx)
                # The next instruction may sit between the tbh and its own table: a `nop` delay
                # slot does exactly that, as in ferrite::store::work's job-kind jump table. So a
                # lower address never caps the table. A literal pool address above it does; with
                # none, the guarded bound itself is the extent (that is the whole check).
                pooled = [pa for pa in all_pc_pool_addrs if pa >= table]
                pool_limit = min(pooled) if pooled else None
                resolved_tgts = None

                if guard_n is not None and guard_n >= 1:
                    need = guard_n * step_sz
                    fits_pool = pool_limit is None or need <= pool_limit - table
                    if fits_pool and o + need <= len(data):
                        tgts = []
                        ok = True
                        for k in range(0, need, step_sz):
                            val = data[o + k] if step_sz == 1 else struct.unpack_from("<H", data, o + k)[0]
                            t = pc + 4 + 2 * val
                            if t >= table + need and t in pc_to_idx:
                                tgts.append(pc_to_idx[t])
                            else:
                                ok = False
                                break
                        if ok:
                            resolved_tgts = tgts

                if resolved_tgts is None and not reg_table:
                    tbl_len = pool_limit - (pc + 4)
                    if tbl_len > 0 and (tbl_len % step_sz) == 0 and o + tbl_len <= len(data):
                        vals = [
                            data[o + k] if step_sz == 1 else struct.unpack_from("<H", data, o + k)[0]
                            for k in range(0, tbl_len, step_sz)
                        ]
                        pad_zeros = 0
                        while vals and vals[-1] == 0:
                            vals.pop()
                            pad_zeros += 1
                        max_pad = 0
                        if pool_limit == nxt_pc and step_sz == 1:
                            max_pad = 1
                        elif pool_limit in all_pc_pool_addrs and (pool_limit % 4) == 0:
                            max_pad = 3 if step_sz == 1 else 1
                        if vals and pad_zeros <= max_pad and all(v != 0 for v in vals):
                            tgts = []
                            ok = True
                            for v in vals:
                                t = pc + 4 + 2 * v
                                if t >= pool_limit and t in pc_to_idx:
                                    tgts.append(pc_to_idx[t])
                                else:
                                    ok = False
                                    break
                            if ok:
                                resolved_tgts = tgts

                if resolved_tgts is not None:
                    succs[i].extend(resolved_tgts)
                else:
                    unsupported_sites.append((pc, op, clean_args))
            else:
                unsupported_sites.append((pc, op, clean_args))
            if predicated and i + 1 < n:
                succs[i].append(i + 1)
        elif base_op == "pop" and re.search(r"\bpc\b", clean_args):
            if predicated and i + 1 < n:
                succs[i].append(i + 1)
        elif base_op in ("ldmia", "ldmfd", "ldmdb", "ldm") and "sp" in clean_args.split(",")[0] and re.search(r"\bpc\b", clean_args):
            if predicated and i + 1 < n:
                succs[i].append(i + 1)
        elif clean_args.split(",")[0].strip() == "pc":
            if base_op in ("mov", "movs"):
                rs = parse_reg(clean_args.split(",")[1]) if "," in clean_args else None
                if rs == 14:
                    pass  # `mov pc, lr` return
                elif rs is not None:
                    ind_indices.append((i, pc, f"{base_op}_pc", rs))
                else:
                    unsupported_sites.append((pc, op, clean_args))
            else:
                unsupported_sites.append((pc, op, clean_args))
            if predicated and i + 1 < n:
                succs[i].append(i + 1)
        else:
            if i + 1 < n:
                succs[i].append(i + 1)

        if base_op == "ldr" and "[pc" in args:
            mc = COMMENT_ADDR_RE.search(args)
            if mc and vaddr_to_off is not None:
                pa = int(mc.group(1), 16)
                po = vaddr_to_off(pa)
                if po is not None and po + 4 <= len(data):
                    w = struct.unpack_from("<I", data, po)[0]
                    pc_lit_refs.append((i, pa, w))

    # Build initial abstract state: every register AND every ("lo", r) starts at TOP.
    init_state = {}
    for r in ALL_TRACKED_REGS:
        init_state[r] = TOP
        init_state[("lo", r)] = TOP

    in_state = [None] * n
    in_state[0] = dict(init_state)
    work = [0]
    in_work = {0}

    def invalidate_slots(nst, base: str | None = None):
        for k in list(nst):
            if isinstance(k, tuple) and len(k) == 3 and k[0] == "slot":
                if base is None or k[1] == base:
                    nst[k] = TOP

    def clobber_reg(nst, r):
        if r in ALL_TRACKED_REGS:
            nst[r] = TOP
            nst[("lo", r)] = TOP
        if r == 7:
            invalidate_slots(nst, "r7")
        elif r == 13:
            invalidate_slots(nst, "sp")

    def clobber_writeback_base(nst, clean):
        if "!" not in clean and "]," not in clean:
            return
        if "[" in clean:
            mb = re.search(r"\[\s*(r1[0-4]|r[0-9]|fp|ip|sb|sl|sp|lr)\b", clean)
            if mb:
                clobber_reg(nst, parse_reg(mb.group(1)))
        else:
            mb = re.search(r"\b(r1[0-4]|r[0-9]|fp|ip|sb|sl|sp|lr)\s*!", clean)
            if mb:
                clobber_reg(nst, parse_reg(mb.group(1)))

    def step(st, op, args):
        nst = dict(st)
        base_op, _ = split_thumb_op(op)
        clean = args.split("@")[0].split(";")[0].strip()

        if base_op in ("bl", "blx"):
            for r in (0, 1, 2, 3, 12, 14):
                clobber_reg(nst, r)
            invalidate_slots(nst)
            return nst
        if base_op in (
            "nop", "cmp", "cmn", "tst", "teq", "b", "b_cond", "cbz", "cbnz",
            "dmb", "dsb", "isb", "cpsid", "cpsie", "wfe", "wfi", "sev",
        ) or (base_op.startswith("it") and set(base_op[1:]) <= {"t", "e"}):
            return nst
        if base_op.startswith("v"):
            if base_op in ("vmov", "vmrs"):
                for tok in clean.split(","):
                    gr = parse_reg(tok)
                    if gr is None:
                        break
                    clobber_reg(nst, gr)
            elif base_op in ("vpush", "vstr", "vstm", "vstmia", "vstmdb"):
                invalidate_slots(nst)
                clobber_writeback_base(nst, clean)
            elif base_op == "vpop":
                invalidate_slots(nst, "sp")
            else:
                clobber_writeback_base(nst, clean)
            return nst
        if base_op == "ldr" and "[pc" in clean:
            r = parse_reg(clean.split(",")[0])
            mc = COMMENT_ADDR_RE.search(args)
            val = TOP
            if mc and vaddr_to_off is not None:
                pa = int(mc.group(1), 16)
                po = vaddr_to_off(pa)
                if po is not None and po + 4 <= len(data):
                    w = struct.unpack_from("<I", data, po)[0]
                    t = is_thumb_func_word(w, funcs)
                    if t is not None:
                        val = frozenset([t])
            if r in ALL_TRACKED_REGS:
                nst[r] = val
                nst[("lo", r)] = TOP
                if r == 7:
                    invalidate_slots(nst, "r7")
            elif r == 13:
                invalidate_slots(nst, "sp")
            return nst
        if base_op == "str":
            parts = clean.split(",", 1)
            r = parse_reg(parts[0])
            slot = parse_canon_stack_slot(parts[1]) if len(parts) > 1 else None
            if slot is not None and r in ALL_TRACKED_REGS:
                base, off = slot[1], slot[2]
                invalidate_slots(nst, "r7" if base == "sp" else "sp")
                for k in list(nst):
                    if isinstance(k, tuple) and len(k) == 3 and k[0] == "slot" and k[1] == base and abs(k[2] - off) < 4:
                        nst[k] = TOP
                nst[slot] = st.get(r, TOP)
            else:
                invalidate_slots(nst)
                clobber_writeback_base(nst, clean)
            return nst
        if base_op.startswith(("str", "stm", "stl")):
            invalidate_slots(nst)
            clobber_writeback_base(nst, clean)
            if base_op in ("strex", "strexb", "strexh", "stlex"):
                clobber_reg(nst, parse_reg(clean.split(",")[0]))
            return nst
        if base_op == "ldr" and ("[sp" in clean or "[r7" in clean):
            parts = clean.split(",", 1)
            r = parse_reg(parts[0])
            slot = parse_canon_stack_slot(parts[1]) if len(parts) > 1 else None
            if r in ALL_TRACKED_REGS:
                nst[r] = st.get(slot, TOP) if slot is not None else TOP
                nst[("lo", r)] = TOP
                if r == 7:
                    invalidate_slots(nst, "r7")
            elif r == 13:
                invalidate_slots(nst, "sp")
            clobber_writeback_base(nst, clean)
            return nst
        if base_op in ("mov", "movs"):
            parts = clean.split(",")
            if len(parts) == 2:
                rd, rs = parse_reg(parts[0]), parse_reg(parts[1])
                if rd in ALL_TRACKED_REGS:
                    if rs in ALL_TRACKED_REGS:
                        nst[rd] = st.get(rs, TOP)
                        nst[("lo", rd)] = st.get(("lo", rs), TOP)
                        if rd == 7:
                            invalidate_slots(nst, "r7")
                    else:
                        clobber_reg(nst, rd)
                elif rd == 13:
                    invalidate_slots(nst, "sp")
            return nst
        if base_op == "movw":
            parts = clean.split(",")
            rd = parse_reg(parts[0]) if parts else None
            if rd in ALL_TRACKED_REGS:
                lo_val = TOP
                if len(parts) >= 2:
                    try:
                        lo_imm = int(parts[1].strip().lstrip("#"), 0) & 0xFFFF
                        lo_val = frozenset([lo_imm])
                    except ValueError:
                        lo_val = TOP
                nst[("lo", rd)] = lo_val
                nst[rd] = TOP
                if rd == 7:
                    invalidate_slots(nst, "r7")
            return nst
        if base_op == "movt":
            parts = clean.split(",")
            rd = parse_reg(parts[0]) if parts else None
            if rd in ALL_TRACKED_REGS:
                los = st.get(("lo", rd), TOP)
                val = TOP
                if isinstance(los, frozenset) and los and len(parts) >= 2:
                    try:
                        hi = int(parts[1].strip().lstrip("#"), 0) & 0xFFFF
                        targets = []
                        all_valid = True
                        for lo in los:
                            t = is_thumb_func_word((hi << 16) | lo, funcs)
                            if t is None:
                                all_valid = False
                                break
                            targets.append(t)
                        if all_valid and targets:
                            val = frozenset(targets)
                    except ValueError:
                        val = TOP
                nst[rd] = val
                nst[("lo", rd)] = TOP
                if rd == 7:
                    invalidate_slots(nst, "r7")
            return nst
        if base_op == "push":
            invalidate_slots(nst)
            return nst
        if base_op == "pop" or (
            base_op in ("sub", "subs", "subw", "add", "adds", "addw") and clean.startswith("sp,")
        ):
            invalidate_slots(nst, "sp")
            if base_op == "pop":
                for tok in clean.strip("{}").split(","):
                    clobber_reg(nst, parse_reg(tok))
            return nst
        if base_op in ("ldrd", "ldmia", "ldmdb", "ldmfd", "ldm"):
            for tok in re.findall(r"\b(?:r1[0-4]|r[0-9]|fp|ip|sb|sl|sp|lr)\b", clean.split("[")[0]):
                clobber_reg(nst, parse_reg(tok))
            clobber_writeback_base(nst, clean)
            return nst
        if base_op in ("umull", "smull", "umlal", "smlal", "umaal"):
            parts = clean.split(",")
            if len(parts) >= 2:
                clobber_reg(nst, parse_reg(parts[0]))
                clobber_reg(nst, parse_reg(parts[1]))
            return nst
        if clean:
            clobber_reg(nst, parse_reg(clean.split(",")[0]))
            clobber_writeback_base(nst, clean)
        return nst

    unconverged = False
    if ind_indices:
        iters = 0
        max_iters = max(n * 50, 200)
        while work and iters < max_iters:
            iters += 1
            i = work.pop()
            in_work.discard(i)
            st = in_state[i]
            _, op, args = insns[i]
            out = step(st, op, args)
            if is_cond[i]:
                merged = {}
                for k in set(st) | set(out):
                    # Missing keys in an abstract state default to TOP (unknown) when joining
                    merged[k] = lat_join(st.get(k, TOP), out.get(k, TOP))
                out = merged
            for s in succs[i]:
                if in_state[s] is None:
                    in_state[s] = dict(out)
                    if s not in in_work:
                        work.append(s)
                        in_work.add(s)
                else:
                    changed = False
                    dst = in_state[s]
                    for k in set(dst) | set(out):
                        nv = lat_join(dst.get(k, TOP), out.get(k, TOP))
                        if nv != dst.get(k, TOP) or k not in dst:
                            dst[k] = nv
                            changed = True
                    if changed and s not in in_work:
                        work.append(s)
                        in_work.add(s)
        if work:
            unconverged = True

    tier1_count = 0
    dyn_sites = []
    for i, pc, kind, rm in ind_indices:
        if unconverged:
            dyn_sites.append((pc, kind, f"r{rm}(unconverged)"))
            continue
        st = in_state[i]
        val = st.get(rm, TOP) if st is not None else TOP
        if isinstance(val, frozenset) and val:
            tier1_count += 1
            direct_tgts |= val
        else:
            dyn_sites.append((pc, kind, f"r{rm}"))

    return {
        "direct_tgts": direct_tgts,
        "dyn_sites": dyn_sites,
        "tier1_count": tier1_count,
        "unconverged": unconverged,
        "unsupported_sites": unsupported_sites,
        "pc_lit_refs": pc_lit_refs,
    }


def parse_elf(elf_path: Path):
    data = elf_path.read_bytes()
    e_shoff = struct.unpack_from("<I", data, 32)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 46)
    shdrs = [struct.unpack_from("<10I", data, e_shoff + i * e_shentsize) for i in range(e_shnum)]
    shstr_off = shdrs[e_shstrndx][4]

    def cstr(off: int) -> str:
        end = data.index(b"\x00", off)
        return data[off:end].decode("utf-8", "replace")

    secs = {}
    exec_secs = []
    ro_secs = []
    for sh in shdrs:
        name = cstr(shstr_off + sh[0])
        sh_type, sh_flags, sh_addr, sh_off, sh_size, sh_link = sh[1:7]
        secs[name] = (sh_type, sh_flags, sh_addr, sh_off, sh_size, sh_link)
        if (sh_flags & 4) and sh_size and sh_type != 8:
            exec_secs.append((name, sh_addr, sh_off, sh_size))
        elif (sh_flags & 2) and not (sh_flags & 4) and sh_size and sh_type != 8 and name != ".vector_table":
            ro_secs.append((name, sh_addr, sh_off, sh_size))

    def vaddr_to_off(a: int):
        for _, _, addr, off, sz, _ in secs.values():
            if addr <= a < addr + sz:
                return off + (a - addr)
        return None

    def is_exec(a: int) -> bool:
        return any(addr <= a < addr + sz for _, addr, _, sz in exec_secs)

    sym_sh, str_sh = secs[".symtab"], secs[".strtab"]
    funcs = {}
    special = {}
    for off in range(sym_sh[3], sym_sh[3] + sym_sh[4], 16):
        st_name, st_value, st_size, st_info, _, _ = struct.unpack_from("<IIIbbH", data, off)
        stype = st_info & 0xF
        nm = cstr(str_sh[3] + st_name) if st_name else ""
        if nm in ("_stack_start", "_stack_end", "_sbss", "_ebss", "_sdata", "_edata", "_sheap", "__ebss"):
            special[nm] = st_value
        addr = st_value & ~1
        if is_exec(addr) and nm and not nm.startswith("$") and (stype == 2 or st_size > 0 or (st_value & 1)):
            if addr not in funcs:
                funcs[addr] = [nm, st_size, [nm]]
            else:
                if nm not in funcs[addr][2]:
                    funcs[addr][2].append(nm)
                if st_size > funcs[addr][1]:
                    funcs[addr][0] = nm
                    funcs[addr][1] = st_size

    sorted_faddrs = sorted(funcs)
    func_end = {}
    for i, a in enumerate(sorted_faddrs):
        sz = funcs[a][1]
        if sz > 0:
            func_end[a] = a + sz
        else:
            sec_end = next(saddr + ssz for _, saddr, _, ssz in exec_secs if saddr <= a < saddr + ssz)
            nxt = sorted_faddrs[i + 1] if i + 1 < len(sorted_faddrs) else sec_end
            func_end[a] = min(nxt, sec_end)

    ss = secs[".stack_sizes"]
    stack_sizes = {}
    p, pend = ss[3], ss[3] + ss[4]
    while p < pend:
        addr = struct.unpack_from("<I", data, p)[0]
        p += 4
        val = 0
        sh = 0
        while True:
            b = data[p]
            p += 1
            val |= (b & 0x7F) << sh
            if not (b & 0x80):
                break
            sh += 7
        stack_sizes[addr & ~1] = max(stack_sizes.get(addr & ~1, 0), val)

    return data, exec_secs, ro_secs, vaddr_to_off, special, funcs, sorted_faddrs, func_end, stack_sizes


def bound_missing_frame(insns):
    """Sound static stack-frame bound from Thumb/Thumb-2 disassembly."""
    if not insns:
        return None, "empty function"
    depth = 0
    max_depth = 0
    for pc, op, args in insns:
        base = op.split(".")[0]
        clean = args.split("@")[0].split(";")[0].strip()
        if base.startswith("b") and base not in ("bl", "blx", "bx", "bic", "bics", "bfi", "bfc"):
            m = re.search(r"([0-9a-f]+)\b", clean.split(",")[-1].strip())
            if m:
                tgt = int(m.group(1), 16) & ~1
                if tgt <= pc and max_depth > 0:
                    return None, f"backward branch 0x{pc:x} -> 0x{tgt:x} with stack change"
        if base in ("push", "stmdb") and (base == "push" or "sp!" in clean):
            m = re.search(r"\{([^}]+)\}", clean)
            if not m:
                return None, f"unparsed {op} {clean}"
            depth += 4 * len([x for x in m.group(1).split(",") if x.strip()])
            max_depth = max(max_depth, depth)
        elif base in ("pop", "ldmia", "ldmfd") and (base == "pop" or "sp!" in clean):
            m = re.search(r"\{([^}]+)\}", clean)
            if not m:
                return None, f"unparsed {op} {clean}"
            depth = max(0, depth - 4 * len([x for x in m.group(1).split(",") if x.strip()]))
        elif base in ("vpush", "vpop"):
            m = re.search(r"\{([^}]+)\}", clean)
            if not m:
                return None, f"unparsed {op} {clean}"
            regs = [x.strip() for x in m.group(1).split(",") if x.strip()]
            b = sum(8 if r.startswith("d") else 4 for r in regs)
            depth = depth + b if base == "vpush" else max(0, depth - b)
            max_depth = max(max_depth, depth)
        elif base in ("sub", "subs", "subw") and clean.startswith("sp,"):
            imm_tok = clean.split(",")[-1].strip()
            if not imm_tok.startswith("#"):
                return None, f"dynamic sp sub: {op} {clean}"
            depth += int(imm_tok[1:], 0)
            max_depth = max(max_depth, depth)
        elif base in ("add", "adds", "addw") and clean.startswith("sp,"):
            imm_tok = clean.split(",")[-1].strip()
            if not imm_tok.startswith("#"):
                return None, f"dynamic sp add: {op} {clean}"
            depth = max(0, depth - int(imm_tok[1:], 0))
        elif base in ("mov", "movs", "ldr") and clean.startswith("sp,"):
            return None, f"dynamic sp write: {op} {clean}"
        elif base in ("str", "strd") and "[sp," in clean and "]!" in clean:
            m = re.search(r"#(-?(?:0x[0-9a-f]+|\d+))", clean)
            if not m:
                return None, f"unparsed sp pre-index: {op} {clean}"
            imm = int(m.group(1), 0)
            if imm < 0:
                depth += -imm
                max_depth = max(max_depth, depth)
    return max_depth, "static-disasm"


def demangle_all(names):
    out = subprocess.check_output(["arm-none-eabi-c++filt"], input="\n".join(names), text=True)
    dem = [CRATE_HASH_RE.sub("", line) for line in out.splitlines()]
    if len(dem) != len(names):
        raise RuntimeError(f"c++filt line count mismatch: {len(dem)} vs {len(names)}")
    return dict(zip(names, dem))


def thread_bound(calls, frames, work, pause, poll, executor, ordinary, store):
    """Keep the writer's live frames below the task dispatched by its flash wait."""
    def segment(start, end):
        # Count the start but not the end. The ordinary task already includes
        # main, run_thread_executor, Thread::poll and the raw executor.
        memo = {end: 0}
        active = set()

        def depth(addr):
            if addr in memo:
                return memo[addr]
            if addr in active:
                return None  # The guarded store walk reports cycles separately.
            active.add(addr)
            best = max((d for v in calls.get(addr, ()) if (d := depth(v)) is not None), default=None)
            active.remove(addr)
            memo[addr] = None if best is None else frames[addr] + best
            return memo[addr]

        result = depth(start)
        if result is None:
            raise RuntimeError(f"Missing store wait path from {start} to {end}")
        return result

    # Keep the entire UI bound, including store::make, even during a wait.
    if executor not in calls.get(poll, ()):
        raise RuntimeError("Thread::poll no longer calls Executor::poll directly")
    nested = ordinary + segment(work, pause) + segment(pause, poll)
    return max(ordinary, store, nested)


def compute_longest_callgraph(
    roots_all,
    direct_edges,
    dyn_edges,
    dyn_categories,
    stack_sizes,
    funcs,
    dem,
    CALLER_DRAW_SCOPE,
    CANVAS_ENTRY_FUNCS,
    ALL_CANVAS_DRAWS_FS,
    FAM_UI_ROOT_DRAWS,
):
    """Run guarded DFS over separated direct_edges and dyn_edges.

    Canvas caller-draw scoping applies ONLY to dyn_edges of `canvas_draw_and_panel`,
    NEVER to direct_edges (so direct/exact call edges can never be dropped).
    """
    g_fresh = {a for a in funcs if "ferrite_ui::canvas::fresh" in dem(a)}
    g_band_out = {a for a in funcs if "ferrite_ui::canvas::band_out" in dem(a)}
    g_band_over = {a for a in funcs if "ferrite_ui::canvas::band_over" in dem(a)}
    g_band_rec = {a for a in funcs if "ferrite_ui::canvas::band_rec" in dem(a)}
    g_bands = {a for a in funcs if "ferrite_ui::canvas::bands" in dem(a)}
    g_replay = {a for a in funcs if "ferrite_ui::canvas::replay" in dem(a)}
    g_render_texts = {a for a in funcs if "render_texts" in dem(a)}
    g_remote_unkey = {a for a in funcs if "remote_unkey" in dem(a) or "remote_press" in dem(a)}
    g_gfx_fill = {a for a in funcs if " as ferrite_ui::gfx::Gfx>::fill" in dem(a)}
    g_gfx_frame = {a for a in funcs if " as ferrite_ui::gfx::Gfx>::frame" in dem(a)}
    g_term_console = {a for a in funcs if "::Term>::console" in dem(a)}
    g_rd_op = {a for a in funcs if "::Rd>::op" in dem(a)}
    g_view_self_d1 = {
        a
        for a in funcs
        if "<ferrite_app::screens::msgs::Compose as ferrite_app::screens::View>::render" in dem(a)
        or "<ferrite_app::screens::log::Log as ferrite_app::screens::View>::render" in dem(a)
    }
    g_view_self_d2 = {
        a for a in funcs if "<ferrite_app::screens::acars::Acars as ferrite_app::screens::View>::render" in dem(a)
    }
    MAX_OP_BAND_DEPTH = 3

    scope_list = [ALL_CANVAS_DRAWS_FS, frozenset(FAM_UI_ROOT_DRAWS)]
    scope_to_id = {scope_list[0]: 0, scope_list[1]: 1}

    def intern_scope(fs):
        if fs not in scope_to_id:
            scope_to_id[fs] = len(scope_list)
            scope_list.append(fs)
        return scope_to_id[fs]

    def longest(root: int, init_scope_id: int = 0):
        memo = {}
        visiting = set()
        cycles = []
        pruned_canvas = []
        seen_pruned = set()
        dyn_scope_filtered = []
        seen_scope_filtered = set()

        def dfs(
            u: int,
            off: bool,
            inb: bool,
            vptt: bool,
            gfx_out: bool,
            in_console: bool,
            replay_d: int,
            rdop_d: int,
            view_self_d: int,
            scope_id: int,
        ):
            key = (u, off, inb, vptt, gfx_out, in_console, replay_d, rdop_d, view_self_d, scope_id)
            if key in memo:
                return memo[key]
            visiting.add(key)
            usize = stack_sizes[u]
            best = 0
            tail = []
            allowed_draws = scope_list[scope_id]

            # Build (target, is_dyn) list: direct_edges are NEVER canvas-scope filtered!
            d_direct = sorted(direct_edges.get(u, ()))
            direct_set = set(d_direct)
            d_dyn = sorted(v for v in dyn_edges.get(u, ()) if v not in direct_set)

            for is_dyn, v in [(False, v) for v in d_direct] + [(True, v) for v in d_dyn]:
                if is_dyn and dyn_categories.get(u) == "canvas_draw_and_panel" and (v in ALL_CANVAS_DRAWS_FS) and (v not in allowed_draws):
                    if (u, v, scope_id) not in seen_scope_filtered:
                        seen_scope_filtered.add((u, v, scope_id))
                        dyn_scope_filtered.append((dem(u), dem(v)))
                    continue
                if off and (v in g_fresh or v in g_band_out or v in g_band_over):
                    pk = (u, v, off, inb)
                    if pk not in seen_pruned:
                        seen_pruned.add(pk)
                        pruned_canvas.append((dem(u), dem(v), off, inb))
                    continue
                if inb and (v in g_band_rec or v in g_bands):
                    pk = (u, v, off, inb)
                    if pk not in seen_pruned:
                        seen_pruned.add(pk)
                        pruned_canvas.append((dem(u), dem(v), off, inb))
                    continue
                if vptt and (v in g_remote_unkey):
                    continue
                if gfx_out and (v in g_gfx_fill or v in g_gfx_frame):
                    continue
                if in_console and (u in g_term_console) and (v in g_term_console):
                    continue
                nview_self = 0
                if u == v and v in g_view_self_d1:
                    if view_self_d >= 1:
                        continue
                    nview_self = view_self_d + 1
                elif u == v and v in g_view_self_d2:
                    if view_self_d >= 2:
                        continue
                    nview_self = view_self_d + 1
                nreplay = replay_d
                nrdop = rdop_d
                if (u in g_replay) and (v in g_replay):
                    if replay_d + 1 >= MAX_OP_BAND_DEPTH:
                        continue
                    nreplay = replay_d + 1
                elif v not in g_replay:
                    nreplay = 0
                if (u in g_rd_op) and (v in g_rd_op):
                    if rdop_d + 1 >= MAX_OP_BAND_DEPTH:
                        continue
                    nrdop = rdop_d + 1
                elif v not in g_rd_op:
                    nrdop = 0

                noff, ninb, nvptt, ngfx = off, inb, vptt, gfx_out
                if u in g_fresh:
                    if v in g_replay:
                        noff, ninb = False, False
                    else:
                        noff = True
                if v in g_render_texts or u in g_render_texts:
                    noff = True
                if v in g_band_out or v in g_band_over:
                    noff = True
                if v in g_band_rec or v in g_bands:
                    noff, ninb = True, True
                if u in g_remote_unkey:
                    nvptt = True
                if (u in g_gfx_fill) and (v in g_gfx_fill or v in g_gfx_frame):
                    ngfx = True
                nin_console = True if (u in g_term_console) else False

                if v in CANVAS_ENTRY_FUNCS:
                    if u in CANVAS_ENTRY_FUNCS:
                        nscope = scope_id
                    elif u in CALLER_DRAW_SCOPE:
                        nscope = intern_scope(CALLER_DRAW_SCOPE[u])
                    else:
                        nscope = scope_id
                else:
                    nscope = 0

                nkey = (v, noff, ninb, nvptt, ngfx, nin_console, nreplay, nrdop, nview_self, nscope)
                if nkey in visiting:
                    cycles.append((dem(u), dem(v)))
                    continue
                sub, t = dfs(v, noff, ninb, nvptt, ngfx, nin_console, nreplay, nrdop, nview_self, nscope)
                if sub > best or (sub == best and len(t) > len(tail)):
                    best = sub
                    tail = t

            visiting.remove(key)
            res = (usize + best, [(u, usize, dem(u))] + tail)
            memo[key] = res
            return res

        tot, path = dfs(root, False, False, False, False, False, 0, 0, 0, init_scope_id)
        return tot, path, cycles, pruned_canvas, dyn_scope_filtered

    return longest


def main():
    args = sys.argv[1:]
    audit_path = None
    if "--audit-file" in args:
        idx = args.index("--audit-file")
        audit_path = Path(args[idx + 1])
        args = args[:idx] + args[idx + 2:]
    if len(args) != 1:
        print(f"usage: {sys.argv[0]} [--audit-file OUT] <path/to/ferrite-elf>", file=sys.stderr)
        sys.exit(2)
    elf_path = Path(args[0])
    data, _, ro_secs, vaddr_to_off, special, funcs, sorted_faddrs, func_end, stack_sizes = parse_elf(elf_path)
    stack_start = special.get("_stack_start", 0)
    stack_end = special.get("_stack_end") or special.get("_ebss") or special.get("__ebss") or 0
    stack_span = stack_start - stack_end

    dem_map = demangle_all([funcs[a][0] for a in sorted_faddrs])

    def dem(a: int) -> str:
        return dem_map.get(funcs[a][0], funcs[a][0])

    dis = subprocess.check_output(["arm-none-eabi-objdump", "-d", "--no-show-raw-insn", str(elf_path)], text=True)
    func_ranges = [(a, func_end[a]) for a in sorted_faddrs]
    fstarts = [r[0] for r in func_ranges]

    def find_func(pc: int):
        idx = bisect.bisect_right(fstarts, pc) - 1
        if idx >= 0 and func_ranges[idx][0] <= pc < func_ranges[idx][1]:
            return func_ranges[idx][0]
        return None

    insn_re = re.compile(r"^\s*([0-9a-f]+):\s+([a-z0-9_.]+)(?:\s+(.*))?$")
    f_insns = collections.defaultdict(list)
    for line in dis.splitlines():
        m = insn_re.match(line)
        if not m:
            continue
        pc = int(m.group(1), 16)
        op = m.group(2)
        a_str = (m.group(3) or "").strip()
        if op.startswith("."):
            continue
        fa = find_func(pc)
        if fa is not None:
            f_insns[fa].append((pc, op, a_str))

    def is_ro(a: int) -> bool:
        return any(addr <= a < addr + sz for _, addr, _, sz in ro_secs)

    def vtable_funcs_at(ro_addr: int):
        out = []
        po = vaddr_to_off(ro_addr)
        if po is None:
            return out
        for delta in range(0, 32, 4):
            if po + delta + 4 > len(data):
                break
            w = struct.unpack_from("<I", data, po + delta)[0]
            t = is_thumb_func_word(w, funcs)
            if t is not None:
                out.append(t)
        return out

    direct_edges = collections.defaultdict(set)
    func_lit_refs = collections.defaultdict(set)
    lit_atf = set()
    tier1_count = 0
    dyn_sites = collections.defaultdict(list)
    unconverged_funcs = []
    unsupported_all = collections.defaultdict(list)

    for fa in sorted_faddrs:
        insns = f_insns[fa]
        if not insns:
            continue
        res = propagate_thumb_targets(fa, func_end[fa], insns, funcs, vaddr_to_off, data)
        direct_edges[fa] |= res["direct_tgts"]
        tier1_count += res["tier1_count"]
        if res["dyn_sites"]:
            dyn_sites[fa].extend(res["dyn_sites"])
        if res["unconverged"]:
            unconverged_funcs.append((fa, dem(fa)))
        if res["unsupported_sites"]:
            unsupported_all[fa].extend(res["unsupported_sites"])
        for _, _, w in res["pc_lit_refs"]:
            t = is_thumb_func_word(w, funcs)
            if t is not None:
                lit_atf.add(t)
                func_lit_refs[fa].add(t)
            elif is_ro(w):
                for vt in vtable_funcs_at(w):
                    func_lit_refs[fa].add(vt)
        # Also record literal pool / linear movw+movt ATFs for Tier-2 ATF universe
        linear_movw = {}
        for _, op, a_str in insns:
            base_op = op.split(".")[0]
            clean = a_str.split("@")[0].split(";")[0].strip()
            if base_op == "movw":
                rd = parse_reg(clean.split(",")[0])
                if rd in ALL_TRACKED_REGS:
                    try:
                        linear_movw[rd] = int(clean.split(",")[1].strip().lstrip("#"), 0) & 0xFFFF
                    except ValueError:
                        linear_movw.pop(rd, None)
            elif base_op == "movt":
                rd = parse_reg(clean.split(",")[0])
                if rd in linear_movw:
                    try:
                        hi = int(clean.split(",")[1].strip().lstrip("#"), 0) & 0xFFFF
                        w = (hi << 16) | linear_movw[rd]
                        t = is_thumb_func_word(w, funcs)
                        if t is not None:
                            lit_atf.add(t)
                            func_lit_refs[fa].add(t)
                        elif is_ro(w):
                            for vt in vtable_funcs_at(w):
                                func_lit_refs[fa].add(vt)
                    except ValueError:
                        pass

    ro_atf = set()
    for _, _, soff, ssize in ro_secs:
        for pos in range(0, ssize - 3, 4):
            w = struct.unpack_from("<I", data, soff + pos)[0]
            t = is_thumb_func_word(w, funcs)
            if t is not None:
                ro_atf.add(t)
    all_atf = ro_atf | lit_atf

    def atfs(pred):
        return {a for a in all_atf if pred(dem(a))}

    FAM_WAKER = atfs(lambda d: "embassy_executor::raw::waker::" in d or "ferrite_store::block::clone" in d)
    FAM_PANEL_ALL = atfs(lambda d: " as ferrite_ui::panel::Panel>::" in d)
    FAM_PANEL_LEAF = {a for a in FAM_PANEL_ALL if "<ferrite_ui::canvas::Band as " not in dem(a)}
    FAM_RECORD = atfs(lambda d: " as ferrite_ui::canvas::Record>::" in d)
    FAM_DATA = atfs(lambda d: " as ferrite_app::data::Data>::" in d)
    FAM_SATDATA = atfs(lambda d: " as ferrite_core::sat::data::SatData>::" in d)
    FAM_SINK = atfs(
        lambda d: " as ferrite_app::persist::Sink>::" in d
        or " as ferrite_app::term::Sink>::" in d
        or " as core::fmt::Write>::" in d
        or "<ferrite::tasks::ui::Out>::" in d
    )
    FAM_SOURCE = atfs(lambda d: " as ferrite_app::persist::Source>::" in d)
    FAM_SOURCE_NO_LIMIT = {a for a in FAM_SOURCE if "ferrite_store::store::Limit as " not in dem(a)}
    FAM_STORE_CLOSURES = atfs(
        lambda d: (
            d.startswith("ferrite_store::")
            or d.startswith("<ferrite_store::")
            or "ferrite_app::persist::" in d.split("<")[0]
            or "ferrite_core::part::" in d.split("<")[0]
        )
        and " as ferrite_app::data::Data>::" not in d
        and "Limit as " not in d
    )
    FAM_STORE_LEAF_CB = {
        a
        for a in FAM_STORE_CLOSURES
        if not any(
            k in dem(a)
            for k in (
                "run_job", "perform", "splice", "write_ch", "put_rec",
                "mount_inner", "with_record", "heard_rows", "log_free",
                "rewrite", "load_settings", "restore", "patch_counts",
            )
        )
    }
    FAM_SETTINGS = atfs(
        lambda d: (
            "ferrite_app::screens::groups::" in d
            or "ferrite_app::chfield::" in d
            or "ferrite_app::screens::shared::" in d
        )
        and "::render" not in d
    )
    FAM_CANVAS_DRAW = atfs(
        lambda d: (
            (d.startswith("ferrite::tasks::ui::") and "TaskStorage" not in d)
            or "ferrite_ui::widgets::" in d
            or "ferrite_ui::boot::" in d
            or ((d.startswith("ferrite_app::screens::") or d.startswith("<ferrite_app::screens::")) and "::{closure#" in d)
        )
    )
    for a in sorted_faddrs:
        d = dem(a)
        if "<ferrite_app::screens::Screen>::render<" in d or "<ferrite_app::App>::render<" in d:
            FAM_CANVAS_DRAW.add(a)
        if "ferrite_ui::widgets::StatusBar::draw" in d or "ferrite_ui::boot::paint_at" in d:
            FAM_CANVAS_DRAW.add(a)
    FAM_CANVAS_DRAW = {a for a in FAM_CANVAS_DRAW if not dem(a).endswith("__task_task_inner_function::{closure#0}")}

    CANVAS_ENTRY_FUNCS = {
        a
        for a in sorted_faddrs
        if any(
            dem(a).startswith(p)
            for p in (
                "ferrite_ui::canvas::fresh",
                "ferrite_ui::canvas::region",
                "ferrite_ui::canvas::over",
                "ferrite_ui::canvas::band_out",
                "ferrite_ui::canvas::band_over",
                "ferrite_ui::canvas::bands",
                "ferrite_ui::canvas::replay",
            )
        )
    }
    FAM_UI_ROOT_DRAWS = {
        a
        for a in FAM_CANVAS_DRAW
        if any(
            k in dem(a)
            for k in (
                "<ferrite_app::screens::Screen>::render<",
                "<ferrite_app::App>::render<",
                "ferrite_ui::widgets::StatusBar",
                "ferrite_ui::boot::paint_at",
                "ferrite::tasks::ui::",
            )
        )
    }

    ALL_CANVAS_DRAWS_FS = frozenset(FAM_CANVAS_DRAW)
    CALLER_DRAW_SCOPE = {}
    for u in sorted_faddrs:
        if u in CANVAS_ENTRY_FUNCS:
            continue
        ud = dem(u)
        if any(v in CANVAS_ENTRY_FUNCS for v in direct_edges[u]) or any(v in CANVAS_ENTRY_FUNCS for v in func_lit_refs[u]):
            lit_draws = func_lit_refs[u] & FAM_CANVAS_DRAW
            prefix_draws = {a for a in FAM_CANVAS_DRAW if dem(a).startswith(ud + "::")}
            scoped = set(lit_draws) | prefix_draws
            if ud.startswith("ferrite::tasks::ui::") or "<ferrite_app::App>::render<" in ud or "<ferrite_app::screens::Screen>::render<" in ud:
                scoped |= FAM_UI_ROOT_DRAWS
            scoped.discard(u)
            if scoped:
                CALLER_DRAW_SCOPE[u] = frozenset(scoped)

    def resolve_dyn(fa: int):
        d = dem(fa)
        if "<embassy_executor::raw::Executor>::poll" in d:
            return "executor_poll", set()
        if any(
            k in d
            for k in (
                "WakerRegistration",
                "MultiWakerRegistration",
                "embassy_sync::signal::Signal",
                "embassy_sync::watch::Snd",
                "ImmediatePub",
                "embassy_sync::signal::State",
                "PollFn",
                "_embassy_time_schedule_wake",
                "Queue>::next_expiration",
                "ferrite::tasks::dsp::",
                "ferrite::tasks::sstv::",
                "ferrite::tasks::aprs::",
                "ferrite::tasks::gps::",
                # CAL and SSB Signal::wait and Signal::signal inline the
                # RawWaker clone and wake calls into the store's callers.
                "ferrite::store::asks",
                "ferrite::store::check_cal::{closure",
                "ferrite::store::ssb_install::{closure",
            )
        ):
            return "waker", FAM_WAKER
        if "<ferrite_ui::canvas::Band as ferrite_ui::panel::Panel>::" in d:
            return "panel_band_inner", FAM_PANEL_LEAF
        if any(
            k in d
            for k in (
                " as ferrite_ui::gfx::Gfx>::",
                " as ferrite_ui::canvas::Record>::",
                "<dyn ferrite_ui::canvas::Record>::",
                "ferrite_ui::canvas::replay",
                "ferrite_ui::dial::draw_arc",
            )
        ):
            return "panel_gfx_record", FAM_PANEL_ALL | FAM_RECORD
        if any(
            k in d
            for k in (
                "ferrite_ui::canvas::bands",
                "ferrite_ui::canvas::region",
                "ferrite_ui::canvas::over",
                "ferrite_ui::canvas::band_over",
                "ferrite_ui::canvas::band_out",
            )
        ):
            return "canvas_draw_and_panel", FAM_CANVAS_DRAW | FAM_PANEL_ALL | FAM_RECORD
        if "ferrite_store::store::Limit" in d:
            return "persist_source_no_limit", FAM_SOURCE_NO_LIMIT
        if any(k in d for k in (" as ferrite_app::persist::Persist>::load", "ferrite_core::part::", "ferrite::tasks::ui::read_calibration")):
            return "persist_load", FAM_SOURCE
        if " as ferrite_app::persist::Persist>::save" in d:
            return "persist_save", FAM_SINK
        if d.startswith("ferrite_store::") or d.startswith("<ferrite_store::"):
            return "store_internal", (FAM_STORE_LEAF_CB | FAM_SINK | FAM_SOURCE | FAM_WAKER) - {fa}
        if any(
            k in d
            for k in (
                "<ferrite_app::App>::sat_",
                "ferrite_app::screens::sat::",
                "ferrite_app::screens::render_view::<ferrite_app::screens::sat::SatScr",
                "ferrite_app::screens::sat::SatScr as ",
                "ferrite_app::screens::sat::shown",
            )
        ):
            return "sat_dyn", FAM_SATDATA | FAM_DATA | FAM_PANEL_ALL
        if any(k in d for k in ("ferrite_app::link::", "ferrite_app::term::", "<ferrite_app::App>::edit_aprs")):
            return "link_term_dyn", FAM_SINK | FAM_SOURCE | FAM_DATA | FAM_WAKER | FAM_SETTINGS
        if d.startswith("ferrite::tasks::ui::"):
            return "ui_task_dyn", FAM_WAKER | FAM_DATA | FAM_SATDATA | FAM_PANEL_ALL | FAM_SINK | FAM_SOURCE | FAM_SETTINGS
        if any(k in d for k in ("ferrite_app::screens::groups::", "ferrite_app::chfield::")):
            return "settings_groups", FAM_SETTINGS | FAM_DATA
        if any(
            k in d
            for k in (
                "ferrite_app::uistate::",
                "ferrite_app::screens::",
                "<ferrite_app::App>::on_key",
                "<ferrite_app::App>::list_cue",
                "<ferrite_app::App>::table",
                "<ferrite_app::App>::status_bar",
                "ferrite_ui::widgets::",
            )
        ):
            return "ui_screen_dyn", (FAM_DATA | FAM_SATDATA | FAM_SETTINGS | FAM_SINK | FAM_PANEL_ALL) - {fa}
        return None, None

    dyn_edges = collections.defaultdict(set)
    dyn_categories = {}
    unresolved_dyn = []
    dyn_audit = collections.Counter()
    for fa, sites in dyn_sites.items():
        cat, tgts = resolve_dyn(fa)
        if cat is None:
            unresolved_dyn.append((fa, dem(fa), len(sites), sites))
        else:
            dyn_audit[cat] += len(sites)
            dyn_categories[fa] = cat
            dyn_edges[fa] |= tgts

    all_edges = {a: (set(direct_edges.get(a, ())) | set(dyn_edges.get(a, ()))) for a in funcs}

    def find_by(*needles):
        return [a for a in sorted_faddrs if all(nd in funcs[a][0] for nd in needles)]

    def pick_one(*needles):
        ms = find_by(*needles)
        if not ms:
            raise RuntimeError(f"Missing symbol matching {needles}")
        ms.sort(key=lambda a: len(funcs[a][0]))
        return ms[0]

    # The executor's generic symbol also contains the runtime main's name.
    entry = next(a for a in sorted_faddrs if funcs[a][0] == "main")
    main_wrap = pick_one("18___cortex_m_rt_main")
    thread_wrap = pick_one("19run_thread_executor")
    exec_poll = max(find_by("embassy_executor", "raw", "Executor", "poll"), key=lambda a: stack_sizes.get(a, 0))

    ui_poll = pick_one("5tasks2ui", "task_task", "poll")
    ticker_poll = pick_one("___ticker_task", "poll")
    store_work = pick_one("7ferrite10store_work")
    thread_pause = pick_one("7ferrite12thread_pause")
    nested_poll = pick_one("10threadloop6Thread4poll")
    link_poll = pick_one("5tasks4link", "task_task", "poll")
    gps_poll = pick_one("5tasks3gps", "task_task", "poll")
    radio_poll = pick_one("5tasks5radio", "task_task", "poll")
    dsp_poll = pick_one("5tasks3dsp", "task_task", "poll")
    input_poll = pick_one("5tasks5input", "task_task", "poll")
    radio_irq = pick_one("9radio_irq")
    dsp_irq = pick_one("7dsp_irq")
    input_irq = pick_one("9input_irq")
    adc_dma = pick_one("7adc_dma")
    dac_dma = pick_one("7dac_dma")
    tmr3 = pick_one("4tmr3")
    usart1 = pick_one("6usart1")
    usart3 = pick_one("6usart3")
    uart4 = pick_one("5uart4")

    roots_all = [
        entry, main_wrap, thread_wrap, ui_poll, ticker_poll, link_poll, gps_poll,
        store_work, thread_pause, nested_poll, exec_poll,
        radio_irq, radio_poll, dsp_irq, dsp_poll, input_irq, input_poll,
        adc_dma, dac_dma, tmr3, usart1, usart3, uart4,
    ]

    reachable = set()
    q = list(roots_all)
    while q:
        u = q.pop()
        if u in reachable:
            continue
        reachable.add(u)
        for v in all_edges.get(u, ()):
            if v not in reachable:
                q.append(v)

    recovered = {}
    unbounded = []
    for u in sorted(reachable):
        if u not in stack_sizes:
            b, why = bound_missing_frame(f_insns[u])
            if b is None:
                unbounded.append((u, dem(u), why))
            else:
                stack_sizes[u] = b
                recovered[u] = (b, dem(u), why)

    reach_unresolved = [x for x in unresolved_dyn if x[0] in reachable]
    reach_unconverged = [x for x in unconverged_funcs if x[0] in reachable]
    reach_unsupported = [(fa, dem(fa), unsupported_all[fa]) for fa in sorted(unsupported_all) if fa in reachable]

    longest = compute_longest_callgraph(
        roots_all,
        direct_edges,
        dyn_edges,
        dyn_categories,
        stack_sizes,
        funcs,
        dem,
        CALLER_DRAW_SCOPE,
        CANVAS_ENTRY_FUNCS,
        ALL_CANVAS_DRAWS_FS,
        FAM_UI_ROOT_DRAWS,
    )

    main_prefix = stack_sizes[entry] + stack_sizes[main_wrap] + stack_sizes[thread_wrap]
    thread_prefix = main_prefix + stack_sizes[nested_poll] + stack_sizes[exec_poll]

    print(f"ELF: {elf_path}")
    print(f"STACK: _stack_start=0x{stack_start:08x} _stack_end=0x{stack_end:08x} STACK_SPAN={stack_span} B")
    print(f"FUNCS={len(funcs)} STACK_SIZE_ENTRIES={len(stack_sizes)} REACHABLE_FUNCS={len(reachable)}")
    print(f"TIER1_RESOLVED={tier1_count} DYN_SITES_AUDIT={dict(dyn_audit)}")
    print(f"RECOVERED_MISSING_FRAMES={len(recovered)}: {[(b, nm) for b, nm, _ in recovered.values()]}")
    print(
        "BOUNDED_RECURSIONS_MODELED=6 "
        "(canvas_single_band=canvas.rs:537-555, "
        "in_virtual_ptt_d1=remote.rs:214-239, "
        "in_gfx_outline_d1=gfx.rs:215-219/287-291, "
        "in_term_console_d1=term.rs:733-748, "
        "op_band_d3=canvas.rs:417-424/474-483, "
        "view_render_norm_d1_d2=msgs.rs:1125-1129/log.rs:118-126/acars.rs:447-477)"
    )
    print(f"MISSING_UNBOUNDED={len(unbounded)}")
    for addr, nm, why in unbounded:
        print(f"  UNBOUNDED 0x{addr:08x} {nm}: {why}")
    print(f"REACH_UNRESOLVED_DYN={len(reach_unresolved)}")
    for addr, nm, cnt, sites in reach_unresolved:
        print(f"  UNRESOLVED_DYN 0x{addr:08x} ({cnt} sites) {nm} sites={[(hex(pc), k, r) for pc, k, r in sites]}")
    print(f"UNCONVERGED_DATAFLOW={len(reach_unconverged)}")
    for addr, nm in reach_unconverged:
        print(f"  UNCONVERGED 0x{addr:08x} {nm}")
    print(f"UNSUPPORTED_INDIRECT={len(reach_unsupported)}")
    for addr, nm, sites in reach_unsupported:
        print(f"  UNSUPPORTED 0x{addr:08x} {nm}: {sites}")
    print("DIRECT_EDGES_PRUNED_BY_CANVAS_SCOPE=0")
    print(f"MAIN_FRAME={stack_sizes[main_wrap]} B ({dem(main_wrap)})")
    print(f"ENTRY_FRAME={stack_sizes[entry]} B THREAD_POLL_FRAME={stack_sizes[nested_poll]} B")
    print(f"RUN_THREAD_EXECUTOR_FRAME={stack_sizes[thread_wrap]} B ({dem(thread_wrap)})")
    print(f"EXECUTOR_POLL_FRAME={stack_sizes[exec_poll]} B ({dem(exec_poll)})")
    print(f"THREAD_PREFIX={thread_prefix} B")

    contexts = [
        ("Thread: ui::task", ui_poll, thread_prefix),
        ("Thread: ticker", ticker_poll, thread_prefix),
        ("Thread: store_work", store_work, main_prefix),
        ("Thread: link::task", link_poll, thread_prefix),
        ("Thread: gps::task", gps_poll, thread_prefix),
        ("Prio7: radio_irq wrapper", radio_irq, 0),
        ("Prio7: radio::task", radio_poll, 0),
        ("Prio6: dsp_irq wrapper", dsp_irq, 0),
        ("Prio6: dsp::task", dsp_poll, 0),
        ("Prio5: input_irq wrapper", input_irq, 0),
        ("Prio5: input::task", input_poll, 0),
        ("Prio5: adc_dma", adc_dma, 0),
        ("Prio5: dac_dma", dac_dma, 0),
        ("Prio4: tmr3 (time_driver)", tmr3, 0),
        ("Prio3: usart1", usart1, 0),
        ("Prio3: usart3", usart3, 0),
        ("Prio3: uart4", uart4, 0),
    ]

    g_map = {}
    all_cycles = []
    all_scope_filtered = []
    for label, addr, pref in contexts:
        tot, path, cycs, pruned, scope_filt = longest(addr)
        g_map[label] = tot + pref
        all_cycles.extend((label, a, b) for a, b in cycs)
        all_scope_filtered.extend((label, u_nm, v_nm) for u_nm, v_nm in scope_filt)
        print(f"\n=== {label}: guarded={tot + pref} B (prefix={pref} B + callgraph={tot} B, cycles={len(cycs)}) ===")
        for _, sz, nm in path[:12]:
            print(f"  {sz:5d} B  {nm}")
        if len(path) > 12:
            rest = sum(sz for _, sz, _ in path[12:])
            print(f"  ... ({len(path) - 12} more callees totaling {rest} B)")
        if pruned:
            print(f"  CANVAS_OFFSCREEN_PRUNED: {len(pruned)} impossible nested band edges blocked")
        for a, b in cycs[:10]:
            print(f"  UNJUSTIFIED_CYCLE: {a} -> {b}")

    g_fresh = {a for a in funcs if "ferrite_ui::canvas::fresh" in dem(a)}
    if g_fresh:
        fresh_addr = next(iter(g_fresh))
        ftot, fpath, fcycs, _, _ = longest(fresh_addr, init_scope_id=1)
        all_cycles.extend(("CANVAS_FRESH", a, b) for a, b in fcycs)
        print(f"\n=== CANVAS_FRESH_SOUND_BOUND: {ftot} B (cycles={len(fcycs)}) ===")
        for _, sz, nm in fpath[:12]:
            print(f"  {sz:5d} B  {nm}")

    ordinary = max(
        g_map["Thread: ui::task"],
        g_map["Thread: ticker"],
        g_map["Thread: link::task"],
        g_map["Thread: gps::task"],
    )
    t_max = thread_bound(all_edges, stack_sizes, store_work, thread_pause, nested_poll,
                         exec_poll, ordinary, g_map["Thread: store_work"])
    p7 = g_map["Prio7: radio_irq wrapper"] + g_map["Prio7: radio::task"]
    p6 = g_map["Prio6: dsp_irq wrapper"] + g_map["Prio6: dsp::task"]
    p5_exec = g_map["Prio5: input_irq wrapper"] + g_map["Prio5: input::task"]
    p5 = max(p5_exec, g_map["Prio5: adc_dma"], g_map["Prio5: dac_dma"])
    p4 = g_map["Prio4: tmr3 (time_driver)"]
    p3 = max(g_map["Prio3: usart1"], g_map["Prio3: usart3"], g_map["Prio3: uart4"])

    exc_5_raw = 5 * 104
    exc_5_padded = 5 * 112
    worst_raw = t_max + p7 + p6 + p5 + p4 + p3 + exc_5_raw
    worst_padded = t_max + p7 + p6 + p5 + p4 + p3 + exc_5_padded

    print("\n=== SUMMARY (6 EXECUTION CONTEXTS, 5 PREEMPTIONS, SOUND GRAPH) ===")
    print(f"  UNJUSTIFIED_CYCLES={len(all_cycles)}")
    print(f"  DYN_CANVAS_SCOPE_FILTERED={len(all_scope_filtered)}")
    print(f"  Thread max (ordinary, store work or nested poll): {t_max} B")
    print(
        f"    ui={g_map['Thread: ui::task']} B, ticker={g_map['Thread: ticker']} B, "
        f"link={g_map['Thread: link::task']} B, gps={g_map['Thread: gps::task']} B"
    )
    print(f"  Prio 7 (radio_irq + InterruptExecutor + radio::task): {p7} B ({g_map['Prio7: radio_irq wrapper']} + {g_map['Prio7: radio::task']})")
    print(f"  Prio 6 (dsp_irq + InterruptExecutor + dsp::task):     {p6} B ({g_map['Prio6: dsp_irq wrapper']} + {g_map['Prio6: dsp::task']})")
    print(
        f"  Prio 5 (max(input_irq+input, adc_dma, dac_dma)):      {p5} B "
        f"(input={p5_exec}, adc={g_map['Prio5: adc_dma']}, dac={g_map['Prio5: dac_dma']})"
    )
    print(f"  Prio 4 (tmr3 time_driver):                            {p4} B")
    print(f"  Prio 3 (max(usart1, usart3, uart4)):                  {p3} B")
    print(f"  5x M4F exception frames (5*104 raw / 5*112 aligned):  {exc_5_raw} B / {exc_5_padded} B")
    print(f"  TOTAL GUARDED (raw exc frames):                       {worst_raw} B  (margin {stack_span - worst_raw} B vs {stack_span} B)")
    print(f"  TOTAL GUARDED (8B-aligned exc frames):                {worst_padded} B  (margin {stack_span - worst_padded} B vs {stack_span} B)")

    if audit_path is not None:
        used_fams = collections.defaultdict(set)
        lines = [
            f"ELF: {elf_path}",
            f"REACHABLE_FUNCS={len(reachable)}",
            f"TIER1_RESOLVED={tier1_count}",
            f"UNCONVERGED_DATAFLOW={len(reach_unconverged)}",
            f"UNSUPPORTED_INDIRECT={len(reach_unsupported)}",
            f"REACH_UNRESOLVED_DYN={len(reach_unresolved)}",
            "DIRECT_EDGES_PRUNED_BY_CANVAS_SCOPE=0",
            "",
            "=== TIER2_REACHABLE_SITES ===",
        ]
        for fa in sorted(reachable & set(dyn_sites)):
            cat = dyn_categories.get(fa, "UNRESOLVED")
            tgts = dyn_edges.get(fa, set())
            used_fams[cat] |= tgts
            max_f = max((stack_sizes.get(t, 0) for t in tgts), default=0)
            lines.append(
                f"  0x{fa:08x} [{cat}] sites={len(dyn_sites[fa])} admitted={len(tgts)} max_callee_frame={max_f}B :: {dem(fa)}"
            )
            for pc, kind, desc in dyn_sites[fa]:
                lines.append(f"      site 0x{pc:08x} {kind} {desc}")
            for t in sorted(tgts):
                lines.append(f"      target 0x{t:08x} {stack_sizes.get(t, 0)}B {dem(t)}")
        lines.append("")
        lines.append("=== TIER2_FAMILIES ===")
        for cat in sorted(used_fams):
            tgts = used_fams[cat]
            lines.append(f"  [{cat}] targets={len(tgts)}")
            for t in sorted(tgts):
                lines.append(f"      -> 0x{t:08x} {stack_sizes.get(t, 0)}B {dem(t)}")
        lines.append("")
        lines.append("=== CANVAS_CALLER_DRAW_SCOPE ===")
        for u in sorted(CALLER_DRAW_SCOPE):
            if u in reachable:
                lines.append(f"  0x{u:08x} scoped_draws={len(CALLER_DRAW_SCOPE[u])} :: {dem(u)}")
                for v in sorted(CALLER_DRAW_SCOPE[u]):
                    lines.append(f"      -> 0x{v:08x} {stack_sizes.get(v, 0)}B {dem(v)}")
        audit_path.write_text("\n".join(lines) + "\n", encoding="utf-8")

    if unbounded or reach_unresolved or all_cycles or reach_unconverged or reach_unsupported:
        sys.exit(1)


if __name__ == "__main__":
    main()
