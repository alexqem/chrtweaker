"""Toyota DTC decoding, CAN reply parsing, and local Toyota-first code lookup."""

from __future__ import annotations

import json
import re
from enum import IntEnum, StrEnum
from pathlib import Path

DATA_DIR = Path(__file__).parent / "data"
POSITIVE_RESPONSE_OFFSET = 0x40


class ObdMode(IntEnum):
    """SAE J1979 / Toyota modes this project touches."""
    LIVE_DATA = 0x01
    FREEZE_FRAME = 0x02
    STORED_DTC = 0x03
    CLEAR_DTC = 0x04
    PENDING_DTC = 0x07
    VEHICLE_INFO = 0x09
    PERMANENT_DTC = 0x0A
    TOYOTA_EXT = 0x21


class DtcSystem(StrEnum):
    """First letter of a DTC code (two-bit prefix)."""
    POWERTRAIN = "P"
    CHASSIS = "C"
    BODY = "B"
    NETWORK = "U"


ECU_NAMES = {
    "7E8": "Engine (ECM)",
    "7E9": "Transmission (TCM)",
    "7B8": "ABS",
    "788": "SRS/Airbag",
    "7C8": "Dashboard",
    "758": "Gateway",
    "7CC": "Climate",
    "7A9": "EMPS (power steering)",
    "799": "Radar cruise",
    "798": "Radar cruise",
    "72E": "Start/stop",
}

_DTC_SYSTEMS = (
    DtcSystem.POWERTRAIN,
    DtcSystem.CHASSIS,
    DtcSystem.BODY,
    DtcSystem.NETWORK,
)

DTC_MODES = (
    f"{ObdMode.STORED_DTC:02X}",
    f"{ObdMode.PENDING_DTC:02X}",
    f"{ObdMode.PERMANENT_DTC:02X}",
)


def marker_for(cmd: str) -> str:
    """Positive-response echo for a request: '01B4'->'41B4', '21D9'->'61D9', '03'->'43'."""
    return f"{int(cmd[:2], 16) + POSITIVE_RESPONSE_OFFSET:02X}" + cmd[2:]


def decode_dtc(pair: tuple[int, int] | bytes) -> str:
    """2 raw bytes -> 'P0133'."""
    b0, b1 = pair[0], pair[1]
    return (
        f"{_DTC_SYSTEMS[(b0 >> 6) & 0b11]}"
        f"{(b0 >> 4) & 0b11}{b0 & 0xF:X}{(b1 >> 4) & 0xF:X}{b1 & 0xF:X}"
    )


def _pairs_from_bytes(b: list[int]) -> list[tuple[int, int]]:
    out = []
    for i in range(0, len(b) - 1, 2):
        p = (b[i], b[i + 1])
        if p not in ((0x00, 0x00), (0xAA, 0xAA)):
            out.append(p)
    return out


def parse_dtc_block(tokens: list[str]) -> list[tuple[int, int]]:
    """Byte tokens after '43'/'47'/'4A' -> DTC byte pairs (CAN count-first with fallback)."""
    b = [int(t, 16) for t in tokens if re.fullmatch(r"[0-9A-F]{2}", t)]
    if not b:
        return []
    count = b[0]
    if 1 <= count <= 8 and len(b) >= 1 + 2 * count:
        ps = [(b[1 + 2 * i], b[2 + 2 * i]) for i in range(count)]
        return [p for p in ps if p not in ((0x00, 0x00), (0xAA, 0xAA))]
    return _pairs_from_bytes(b[1:] if len(b) % 2 else b)


def parse_dtc_reply(reply: str, marker: str = "43") -> list[tuple[str | None, str]]:
    """Full ELM reply (ATH1: '7E8 43 01 33 ...') -> [(ecu_header, 'P0133'), ...]."""
    result: list[tuple[str | None, str]] = []
    ecu = None
    block: list[str] | None = None
    block_ecu = None
    for line in reply.splitlines():
        toks = [t.upper() for t in re.split(r"[^0-9A-Fa-f]+", line) if t]
        toks = [t for t in toks if re.fullmatch(r"[0-9A-F]{2,4}", t)]
        if not toks:
            continue
        i = 0
        if re.fullmatch(r"[0-9A-F]{3,4}", toks[0]) and len(toks) > 1:
            ecu = toks[0][-3:]
            i = 1
        rest = toks[i:]
        if marker in rest:
            j = rest.index(marker)
            if block:
                result += [(block_ecu, decode_dtc(p)) for p in parse_dtc_block(block)]
            block, block_ecu = rest[j + 1:], ecu
        elif block is not None:
            block += rest
    if block:
        result += [(block_ecu, decode_dtc(p)) for p in parse_dtc_block(block)]
    return result


_DTC_DB: dict[str, dict] | None = None


def load_dtc_db() -> dict[str, dict]:
    """code -> {'toyota':..., 'generic':..., 'ru':...} (lazy, ~0.6 MB)."""
    global _DTC_DB
    if _DTC_DB is None:
        raw = json.loads((DATA_DIR / "toyota_dtc.json").read_text(encoding="utf-8"))
        _DTC_DB = {e["code"]: e for e in raw}
    return _DTC_DB


def dtc_lookup(code: str) -> dict | None:
    """Lookup with Toyota-priority: Toyota text wins over generic."""
    e = load_dtc_db().get(code.upper())
    if not e:
        return None
    return {
        "text": e.get("toyota") or e.get("generic") or "",
        "generic_text": e.get("generic") if e.get("toyota") else "",
        "ru": e.get("ru"),
    }


def read_dtc(conn) -> dict[str, list[str]]:
    """Stored/pending/permanent codes (Mode 03/07/0A) at session end. Never raises."""
    out: dict[str, list[str]] = {}
    for mode in DTC_MODES:
        try:
            r = conn.query_raw(mode)
            if not r or "NO DATA" in r.upper():
                out[mode] = []
                continue
            out[mode] = [f"{ecu}: {code}" for ecu, code in parse_dtc_reply(r, marker_for(mode))]
        except Exception:
            out[mode] = []
    return out
