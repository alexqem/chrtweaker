"""Toyota C-HR NGX10 (2016-2020) ECU tweaks & service actions.

Single source of truth for Body (0x750), Combination Meter (0x7C0),
HVAC (0x7C4), ABS (0x7B0), and CVT/TCM (0x7E1) customizations.
"""

from __future__ import annotations

import json
import time
from dataclasses import asdict, dataclass
from datetime import datetime
from typing import Callable, Optional

from mycar.config import ASSETS_DIR
from mycar.elm import NEGATIVE_MARKERS as _ELM_NEGATIVE_MARKERS

# Toyota proprietary Mode 21 (21xx reads / 3B writes) answers only inside a
# diagnostic session: NGX10 field evidence 2026-12-08 — Meter 7C0 / HVAC 7C4
# reply physically after "1001" and stay silent without it
# (docs/FD_FIELD_CHECK.md). Session times out on its own once requests stop;
# no explicit close needed (and 3E00 keep-alive is rejected here anyway).
DEFAULT_SESSION_CMD = "1001"
_NEGATIVE_MARKERS = ("7F", "ERROR") + _ELM_NEGATIVE_MARKERS


def _is_negative(reply: str | None) -> bool:
    r = (reply or "").strip().upper()
    return not r or any(m in r for m in _NEGATIVE_MARKERS)


def _session_opened(reply: str | None) -> bool:
    """Positive 1001 reply starts with 0x50 ('50 01 …' with spaces, '5001…' without)."""
    r = (reply or "").strip().upper().replace(" ", "")
    return r.startswith("50") and not r.startswith("7F")


@dataclass(frozen=True)
class TweakSpec:
    id: str
    title: str
    description: str
    ecu: str
    protocol: str
    kind: str  # "switch" (readable/writable) or "button" (one-shot / multi-value)
    read_cmd: Optional[str]
    write_on_cmd: str
    write_off_cmd: Optional[str] = None
    requires_vlinker: bool = True
    session_cmd: Optional[str] = None
    verified: bool = True
    title_en: Optional[str] = None
    title_ja: Optional[str] = None
    description_en: Optional[str] = None
    description_ja: Optional[str] = None


def _load_tweaks() -> list[TweakSpec]:
    tweaks_path = ASSETS_DIR / "tweaks.json"
    if not tweaks_path.exists():
        raise FileNotFoundError(
            f"Missing {tweaks_path}. Run from repo root; shared JSON lives in android/app/src/main/assets/"
        )
    raw = json.loads(tweaks_path.read_text(encoding="utf-8"))
    return [
        TweakSpec(
            id=item["id"],
            title=item["title"],
            description=item["description"],
            ecu=item["ecu"],
            protocol=item["protocol"],
            kind=item["kind"],
            read_cmd=item.get("read_cmd"),
            write_on_cmd=item["write_on_cmd"],
            write_off_cmd=item.get("write_off_cmd"),
            requires_vlinker=bool(item.get("requires_vlinker", True)),
            session_cmd=item.get("session_cmd"),
            verified=bool(item.get("verified", True)),
            title_en=item.get("title_en"),
            title_ja=item.get("title_ja"),
            description_en=item.get("description_en"),
            description_ja=item.get("description_ja"),
        )
        for item in raw
    ]


TWEAKS: list[TweakSpec] = _load_tweaks()

TWEAK_MAP: dict[str, TweakSpec] = {t.id: t for t in TWEAKS}


def list_tweaks() -> list[dict]:
    return [asdict(t) for t in TWEAKS]


def _parse_read_byte(read_cmd: str, raw_reply: str) -> Optional[str]:
    if _is_negative(raw_reply):
        return None
    if len(read_cmd) < 4:
        return None
    svc = f"{int(read_cmd[:2], 16) + 0x40:02X}"
    pid = read_cmd[2:4].upper()
    tokens = raw_reply.replace("\r", " ").replace("\n", " ").split()
    tokens = [t.upper() for t in tokens]
    for i, tok in enumerate(tokens):
        if tok == svc and i + 2 < len(tokens) and tokens[i + 1] == pid:
            try:
                return f"{int(tokens[i + 2], 16):02X}"
            except ValueError:
                pass
        if tok == f"{svc}{pid}" and i + 1 < len(tokens):
            try:
                return f"{int(tokens[i + 1], 16):02X}"
            except ValueError:
                pass
    return None


def read_all_switches(
    elm_send_fn: Optional[Callable[[str], str]] = None,
    is_sim: bool = False,
) -> dict:
    """Read current ON/OFF state and ECU support for all switch/button tweaks with read_cmd."""
    states: dict[str, bool] = {}
    supported: dict[str, bool] = {}
    logs: list[str] = []
    ts = datetime.now().strftime("%H:%M:%S")
    switches = [t for t in TWEAKS if t.read_cmd and t.kind in ("switch", "button")]
    if is_sim:
        for spec in switches:
            supported[spec.id] = True
            states[spec.id] = spec.id in ("auto_fold_mirrors", "eco_indicator")
        logs.append(f"[{ts}] SIM | READ_ALL switches={len(switches)}")
        return {"states": states, "supported": supported, "logs": logs}

    if elm_send_fn is None:
        return {"states": states, "supported": supported, "logs": [f"[{ts}] OFFLINE | no ELM connection"]}

    current_hdr = None
    session_open = False
    try:
        for spec in switches:
            hdr = spec.ecu.replace("0x", "")
            if current_hdr != hdr:
                elm_send_fn(f"ATSH {hdr}")
                current_hdr = hdr
                session_open = False
            raw = (elm_send_fn(spec.read_cmd) or "").strip()
            byte_hex = _parse_read_byte(spec.read_cmd, raw)
            sessioned = False
            if byte_hex is None and not session_open:
                # bare read missed: open the diagnostic session and retry once
                sess_raw = (elm_send_fn(spec.session_cmd or DEFAULT_SESSION_CMD) or "").strip()
                if _session_opened(sess_raw):
                    session_open = True
                    raw = (elm_send_fn(spec.read_cmd) or "").strip()
                    byte_hex = _parse_read_byte(spec.read_cmd, raw)
                    sessioned = True
                else:
                    logs.append(f"[{ts}] SESSION MISS | {spec.id} | {spec.read_cmd} -> {sess_raw}")
            if byte_hex is not None:
                is_on = byte_hex == spec.write_on_cmd[-2:].upper()
                supported[spec.id] = True
                states[spec.id] = is_on
                tag = "READ+SESSION" if sessioned else "READ"
                logs.append(f"[{ts}] {tag} | {spec.id} | {spec.read_cmd} -> {byte_hex} ({'ON' if is_on else 'OFF'})")
            else:
                supported[spec.id] = False
                logs.append(f"[{ts}] UNSUPPORTED | {spec.id} | {spec.read_cmd} -> {raw}")
    finally:
        try:
            elm_send_fn("ATSH 7DF")
        except Exception:
            pass
    return {"states": states, "supported": supported, "logs": logs}


def execute_tweak(
    tweak_id: str,
    enabled: bool = True,
    elm_send_fn: Optional[Callable[[str], str]] = None,
) -> dict:
    spec = TWEAK_MAP.get(tweak_id)
    ts = datetime.now().strftime("%H:%M:%S")
    if spec is None:
        return {
            "ok": False,
            "tweak_id": tweak_id,
            "message": f"Unknown tweak: {tweak_id}",
            "log_line": f"[{ts}] ERROR unknown tweak '{tweak_id}'",
        }

    cmd = spec.write_on_cmd if enabled or spec.write_off_cmd is None else spec.write_off_cmd
    header_cmd = f"ATSH {spec.ecu.replace('0x', '')}"

    if elm_send_fn is None:
        # Offline / simulator mode: return deterministic mock positive response
        pos_resp = f"{hex(int(cmd[:2], 16) + 0x40)[2:].upper()}{cmd[2:4]}"
        log_line = (
            f"[{ts}] SIM | {spec.protocol} | {header_cmd} -> OK | "
            f"TX: {cmd} | RX: {pos_resp}"
        )
        return {
            "ok": True,
            "tweak_id": spec.id,
            "ecu": spec.ecu,
            "protocol": spec.protocol,
            "command": f"{header_cmd} ; {cmd}",
            "response": pos_resp,
            "message": f"{spec.title}: applied (simulator)",
            "log_line": log_line,
        }

    last_exc = None
    try:
        for attempt in range(2):
            try:
                elm_send_fn(header_cmd)
                sess_raw = (elm_send_fn(spec.session_cmd or DEFAULT_SESSION_CMD) or "").strip()
                raw_resp = (elm_send_fn(cmd) or "").strip()
                is_err = _is_negative(raw_resp)
                ok = bool(raw_resp) and not is_err  # empty reply to a CAN write is a failure, not success
                if ok or attempt == 1:
                    readback = None
                    if ok and spec.read_cmd:
                        # read-after-write: show the ECU's actual state (bitmasks lie)
                        rb_raw = (elm_send_fn(spec.read_cmd) or "").strip()
                        readback = _parse_read_byte(spec.read_cmd, rb_raw)
                    sess_note = f" | SESSION: {sess_raw[:12]}" if _is_negative(sess_raw) else ""
                    rb_note = f" | READBACK: {readback}" if readback else ""
                    log_line = (
                        f"[{ts}] {'OK' if ok else 'FAIL'} | {spec.protocol} | {header_cmd} | "
                        f"TX: {cmd} | RX: {raw_resp}{rb_note}{sess_note}"
                    )
                    return {
                        "ok": ok,
                        "tweak_id": spec.id,
                        "ecu": spec.ecu,
                        "protocol": spec.protocol,
                        "command": f"{header_cmd} ; {cmd}",
                        "response": raw_resp,
                        "message": f"{spec.title}: {'выполнено' if ok else 'ошибка (' + raw_resp + ')'}",
                        "log_line": log_line,
                    }
            except Exception as exc:
                last_exc = exc
            time.sleep(0.25)
    finally:
        # Never leave the adapter stuck on a physical ECU header (breaks Mode-01 telemetry)
        try:
            elm_send_fn("ATSH 7DF")
        except Exception:
            pass

    log_line = f"[{ts}] EXC | {spec.protocol} | {header_cmd} | TX: {cmd} | ERR: {last_exc}"
    return {
        "ok": False,
        "tweak_id": spec.id,
        "ecu": spec.ecu,
        "protocol": spec.protocol,
        "command": f"{header_cmd} ; {cmd}",
        "response": str(last_exc),
        "message": f"{spec.title}: error ({last_exc})",
        "log_line": log_line,
    }
