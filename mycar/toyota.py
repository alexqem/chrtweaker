"""Toyota OBD-II helpers: payload parsing, ATF/CVT probes, multi-PID requests.

DTC helpers live in `mycar.toyota_dtc`; Mode-09 identity and ECU capability
probes live in `mycar.toyota_probe`. Everything is re-exported here so callers
can keep importing `from mycar import toyota`.
"""

from __future__ import annotations

import re

from mycar.toyota_dtc import (  # noqa: F401 (re-export facade)
    DATA_DIR,
    DTC_MODES,
    DtcSystem,
    ECU_NAMES,
    ObdMode,
    POSITIVE_RESPONSE_OFFSET,
    decode_dtc,
    dtc_lookup,
    load_dtc_db,
    marker_for,
    parse_dtc_block,
    parse_dtc_reply,
    read_dtc,
)
from mycar.toyota_probe import (  # noqa: F401 (re-export facade)
    INTERESTING,
    PROBE_MENU,
    SUPPORTED_NAMES,
    _parse_ecu_ascii,
    assemble_ecu,
    parse_mode09,
    parse_mode09_hex,
    parse_supported_pids,
    probe_ecu_versions,
    probe_extended_capabilities,
    probe_report,
    read_car_id,
    scan_supported,
    sweep_report,
)


def hex_tokens(reply: str) -> list[str]:
    """All 2-hex-digit byte tokens of an ELM reply (ATH0 world), uppercased."""
    return [
        t for t in re.split(r"[^0-9A-Fa-f]+", reply.upper())
        if len(t) == 2 and re.fullmatch(r"[0-9A-F]{2}", t)
    ]


def parse_full_payload(reply: str, marker: str) -> list[int] | None:
    """Bytes after the positive-response echo (e.g. marker '61D9')."""
    m = (marker[0:2], marker[2:4])
    toks = hex_tokens(reply)
    for i in range(len(toks) - 1):
        if toks[i] == m[0] and toks[i + 1] == m[1]:
            rest = toks[i + 2:]
            for j in range(len(rest) - 1):
                if rest[j] == m[0] and rest[j + 1] == m[1]:
                    rest = rest[:j]
                    break
            return [int(t, 16) for t in rest]
    return None


def decode_pid_value(
    payload, sbi, dl, *, mul=1.0, div=1.0, ofs=0.0, signed=False
) -> float:
    """Generic ByteSet decode: value = raw*MUL/DIV + OFS."""
    n = dl if dl else len(payload) - sbi
    n = min(n, 4)
    b = bytes(payload[sbi:sbi + n])
    raw = int.from_bytes(b, "big", signed=signed)
    return raw * mul / div + ofs


# ------------------------------------------- CVT / ATF temperature (Mode 21)

def _legacy_007(raw: int) -> float:
    return ((raw * 0.07 - 400) / 10 - 32) * 5 / 9


def _atf_variants(cmd: str) -> list[tuple[str, int, int, object]]:
    if cmd == "01B4":
        return [
            ("01B4 v.15 · SBI=0 DL=2 · raw/256-40", 0, 2, lambda r: r / 256 - 40),
            ("01B4 v.16 · SBI=0 DL=1 · raw-40", 0, 1, lambda r: r - 40),
        ]
    if cmd == "21D9":
        return [
            ("JOBD JDM CAN · SBI=4 DL=2 · raw/256-40", 4, 2, lambda r: r / 256 - 40),
            ("Vitz CVT · SBI=3 DL=1 · raw-40", 3, 1, lambda r: r - 40),
            ("JOBD var · SBI=0 DL=2 · raw/256-40", 0, 2, lambda r: r / 256 - 40),
            ("JOBD var · SBI=2 DL=2 · raw/256-40", 2, 2, lambda r: r / 256 - 40),
            ("JOBD var · SBI=6 DL=2 · raw/256-40", 6, 2, lambda r: r / 256 - 40),
        ]
    if cmd == "221627":
        return [("221627 TNGA UDS · SBI=0 DL=2 · raw/256-40", 0, 2, lambda r: r / 256 - 40)]
    return [
        ("2182 Pan · SBI=0 DL=2 · raw/256-40", 0, 2, lambda r: r / 256 - 40),
        ("2182 Post-Converter · SBI=2 DL=2 · raw/256-40", 2, 2, lambda r: r / 256 - 40),
        ("2182 obd2australia · SBI=0 DL=2 · 0.07F->C", 0, 2, _legacy_007),
    ]


ATF_PLAUSIBLE_C = (-40.0, 160.0)
CVT_CMDS = ("01B4", "21D9", "2182", "221627")


def decode_atf(cmd: str, payload: list[int]) -> tuple[float | None, list[tuple[str, float]]]:
    """All plausible (-40..160 °C) decode candidates for an ATF/CVT reply."""
    lo, hi = ATF_PLAUSIBLE_C
    cands = []
    for label, sbi, dl, fn in _atf_variants(cmd):
        if len(payload) < sbi + dl:
            continue
        raw = int.from_bytes(bytes(payload[sbi:sbi + dl]), "big")
        v = round(fn(raw), 1)
        if lo <= v <= hi:
            cands.append((label, v))
    return (cands[0][1] if cands else None), cands


def probe_cvt(conn, physical: bool = False) -> tuple[float | None, str | None]:
    """Best-effort CVT/ATF query (functional 7DF first, optional physical 7E0)."""
    order = list(CVT_CMDS)
    hint = getattr(conn, "_cvt_cmd", None)
    if hint in order:
        order.remove(hint)
        order.insert(0, hint)

    for cmd in order:
        r = conn.query_raw(cmd)
        payload = parse_full_payload(r, marker_for(cmd)) if r else None
        if payload:
            conn._cvt_cmd = cmd
            val, _ = decode_atf(cmd, payload)
            return val, bytes(payload).hex()

    if physical:
        try:
            if "OK" in (conn.send("ATSH7E0") or ""):
                for cmd in order:
                    r = conn.query_raw(cmd)
                    payload = parse_full_payload(r, marker_for(cmd)) if r else None
                    if payload:
                        conn._cvt_cmd = cmd
                        val, _ = decode_atf(cmd, payload)
                        return val, bytes(payload).hex()
        finally:
            conn.send("ATSH7DF")
    return None, None


# ----------------------------------------------- multi-request (Mode 01)

MAX_MULTI_PIDS = 6


def multi_groups(poll: list[tuple], size: int = MAX_MULTI_PIDS) -> list[list[tuple[str, int]]]:
    """[(name, pid, n), ...] -> groups of (pid, n) for query_multi()."""
    return [
        [(pid, n) for _, pid, n in poll[i:i + size]]
        for i in range(0, len(poll), size)
    ]


def query_multi(conn, spec: list[tuple[str, int]]) -> dict[str, list[int]] | None:
    """One CAN request for several Mode-01 PIDs: ['010C','010D'] -> '010C0D'."""
    cmd = "01" + "".join(pid for pid, _ in spec)
    r = conn.query_raw(cmd)
    if not r:
        return None
    return parse_multi(r, spec)


def parse_multi(reply: str, spec: list[tuple[str, int]]) -> dict[str, list[int]] | None:
    """Parse a multi-PID reply; tolerate line wraps and two ECUs answering."""
    toks = hex_tokens(reply)
    for i, t in enumerate(toks):
        if t != "41":
            continue
        pos, out, ok = i + 1, {}, True
        for pid, nd in spec:
            if pos >= len(toks) or toks[pos] != pid.upper():
                ok = False
                break
            pos += 1
            if pos + nd > len(toks):
                ok = False
                break
            out[pid] = [int(x, 16) for x in toks[pos:pos + nd]]
            pos += nd
        if ok and out:
            return out
    return None
