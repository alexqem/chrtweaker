"""Poll list & SAE J1979 decoders — loaded from shared android/app/src/main/assets/pids.json.

Single source of truth shared between Python (mycar) and Android (Sensors.kt).
Order of `poll: true` entries in pids.json defines CSV column order.

CVT fluid temp is Toyota-custom (01B4 / 21D9 / 2182 / 221627) — handled
separately in capture via conn.query_cvt_and_raw(); its raw payload goes to
the `cvt_raw` debug column (decode variants: mycar/toyota.py).
"""

from __future__ import annotations

import json
from dataclasses import dataclass

from mycar.config import ASSETS_DIR


@dataclass(frozen=True)
class PidSpec:
    name: str
    pid: str
    bytes: int
    raw_bytes: int
    pre_offset: float
    mul: float
    div: float
    offset: float
    unit: str = ""
    ecu: str = "0x7DF"
    poll: bool = True


def _load_pids() -> list[PidSpec]:
    pids_path = ASSETS_DIR / "pids.json"
    if not pids_path.exists():
        raise FileNotFoundError(
            f"Missing {pids_path}. Run from repo root; shared JSON lives in android/app/src/main/assets/"
        )
    raw = json.loads(pids_path.read_text(encoding="utf-8"))
    return [
        PidSpec(
            name=item["name"],
            pid=item["pid"].upper(),
            bytes=int(item["bytes"]),
            raw_bytes=int(item.get("raw_bytes", item["bytes"])),
            pre_offset=float(item.get("pre_offset", 0.0)),
            mul=float(item.get("mul", 1.0)),
            div=float(item.get("div", 1.0)),
            offset=float(item.get("offset", 0.0)),
            unit=str(item.get("unit", "")),
            ecu=str(item.get("ecu", "0x7DF")),
            poll=bool(item.get("poll", True)),
        )
        for item in raw
    ]


PID_SPECS: list[PidSpec] = _load_pids()
PID_MAP: dict[str, PidSpec] = {p.name: p for p in PID_SPECS}

# (column, pid, expected DATA bytes — not counting the 41 xx service echo)
POLL: list[tuple[str, str, int]] = [
    (p.name, p.pid, p.bytes) for p in PID_SPECS if p.poll
]

COLUMNS = ["ts"] + [n for n, _, _ in POLL] + ["cvt_temp", "cvt_raw"]

# non-numeric sample columns: raw hex debug payloads, never float-parsed
TEXT_COLUMNS = frozenset({"cvt_raw"})

# first coolant probe (session mode decision) — derived from POLL, not duplicated
COOLANT_PID, COOLANT_N = next((p, n) for name, p, n in POLL if name == "coolant")


# ---------------- decoders (SAE J1979) ----------------

def decode(name: str, data: list[int] | None) -> float | None:
    """Decode raw data bytes of a Mode 01 PID to engineering units."""
    if not data:
        return None
    spec = PID_MAP.get(name)
    if spec is None or len(data) < spec.raw_bytes:
        return None
    if spec.raw_bytes == 2:
        raw = data[0] * 256 + data[1]
    else:
        raw = data[0]
    return float((raw + spec.pre_offset) * spec.mul / spec.div + spec.offset)
