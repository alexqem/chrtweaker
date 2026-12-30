"""Pure, framework-free BLE GATT profile matching, scoring, and framing helpers.

Exact Python twin of Android's BleProfileMatcher.kt — zero bleak imports so
all matching, scoring, chunking, and probe-reply rules are fast and unit-testable.
"""

from __future__ import annotations

# 128-bit UUID base for 16-bit GATT UUIDs (Bluetooth SIG)
_UUID_BASE = "-0000-1000-8000-00805f9b34fb"


def _u16(short: str) -> str:
    return f"0000{short}{_UUID_BASE}"


# (name, service, notify, write) — write == notify means one dual-role char
PROFILE_VGATE = ("vgate-18f0", _u16("18f0"), _u16("2af0"), _u16("2af1"))
PROFILE_CLONE_SPLIT = ("clone-fff0", _u16("fff0"), _u16("fff1"), _u16("fff2"))
PROFILE_CLONE = PROFILE_CLONE_SPLIT  # backwards-compatible alias
PROFILE_CLONE_DUAL = ("clone-fff0-dual", _u16("fff0"), _u16("fff1"), _u16("fff1"))
PROFILE_HM10 = ("clone-ffe0", _u16("ffe0"), _u16("ffe1"), _u16("ffe1"))
PROFILE_CARISTA = (
    "vgate-carista",
    "e7810a71-73ae-499d-8c15-faa9aef0c3f2",
    "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
    "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
)
PROFILE_NORDIC = (
    "nordic-uart",
    "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
    "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
    "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
)

PROFILES = (
    PROFILE_CARISTA,
    PROFILE_VGATE,
    PROFILE_CLONE_SPLIT,
    PROFILE_CLONE_DUAL,
    PROFILE_HM10,
    PROFILE_NORDIC,
)

# Legacy single constants (older imports/notes refer to the clone layout)
NOTIFY_CHAR = PROFILE_CLONE_SPLIT[2]
WRITE_CHAR = PROFILE_CLONE_SPLIT[3]
WRITE_NOTIFY_CHAR = NOTIFY_CHAR  # backwards-compatible alias

# Standard Bluetooth SIG services that can never be an ELM327 serial bridge
_SKIP_SERVICE_PREFIXES = (
    _u16("1800"),  # Generic Access
    _u16("1801"),  # Generic Attribute
    _u16("180a"),  # Device Information
    _u16("180f"),  # Battery Service
)

# Scan matching tables
TARGET_UUID_FRAGMENTS = ("fff0", "18f0", "ffe0", "e7810a71", "6e400001")
ADAPTER_NAME_KEYWORDS = (
    "OBD",
    "ELM",
    "VLINKER",
    "VGATE",
    "V-LINK",
    "VIECAR",
    "VEEPEAK",
    "KONNWEI",
    "CARISTA",
    "IOS-VLINK",
    "JDY-08",
    "FIXD",
    "SCAN",
)

# Safe ATT payload chunk size for BLE 4.0 (default MTU 23 -> 20-byte ATT payload)
MAX_BLE_WRITE_CHUNK = 17

# GATT Device Information service — readable without the car (adapter only)
DEVINFO_SERVICE = _u16("180a")
DEVINFO_CHARS = {
    "2a24": "model",
    "2a25": "serial",
    "2a26": "fw_rev",
    "2a27": "hw_rev",
    "2a28": "sw_rev",
    "2a29": "manufacturer",
}


def score_ble_advertisement(name: str | None, service_uuids) -> int:
    """Rank a BLE scan advertisement for ELM327 likelihood (0 = ignore, 3 = best)."""
    up_name = (name or "").upper()
    uuids = " ".join(str(u).lower() for u in (service_uuids or ()))
    has_uuid = any(frag in uuids for frag in TARGET_UUID_FRAGMENTS)
    has_name = any(kw in up_name for kw in ADAPTER_NAME_KEYWORDS)
    if has_uuid and has_name:
        return 3
    if has_name:
        return 2
    if has_uuid:
        return 1
    return 0


def _props(c) -> set[str]:
    return {str(p).lower() for p in getattr(c, "properties", ())}


def _can_write(c) -> bool:
    return bool({"write", "write-without-response"} & _props(c))


def _can_notify(c) -> bool:
    return bool({"notify", "indicate"} & _props(c))


def _write_modes_for(c) -> tuple[bool, ...]:
    """Ordered `response=` booleans for bleak.write_gatt_char on characteristic `c`."""
    p = _props(c)
    has_resp = "write" in p
    has_no_resp = "write-without-response" in p
    if has_resp and has_no_resp:
        return (True, False)
    if has_resp:
        return (True,)
    if has_no_resp:
        return (False,)
    return (False,)


def chunk_payload(data: bytes, max_chunk: int = MAX_BLE_WRITE_CHUNK) -> list[bytes]:
    """Split a BLE write payload into MTU-safe chunks (<= 17 bytes by default)."""
    if max_chunk <= 0 or len(data) <= max_chunk:
        return [data]
    return [data[i:i + max_chunk] for i in range(0, len(data), max_chunk)]


def candidate_chars(
    services,
    prefer_carista: bool = False,
) -> list[tuple[str, str, str, tuple[bool, ...]]]:
    """Return all viable (notify_uuid, write_uuid, profile_name, write_modes) pairs in priority order."""
    ordered = (
        PROFILES
        if prefer_carista
        else tuple(p for p in PROFILES if p is not PROFILE_CARISTA) + (PROFILE_CARISTA,)
    )
    services = list(services or ())
    out: list[tuple[str, str, str, tuple[bool, ...]]] = []
    seen: set[tuple[str, str]] = set()

    def _add(notify_u: str, write_u: str, name: str, wc) -> None:
        key = (notify_u, write_u)
        if key not in seen:
            seen.add(key)
            out.append((notify_u, write_u, name, _write_modes_for(wc)))

    # 1. Known profiles in priority order
    for name, svc_u, notify_u, write_u in ordered:
        for svc in services:
            if str(svc.uuid).lower() != svc_u:
                continue
            chars = {str(c.uuid).lower(): c for c in getattr(svc, "characteristics", [])}
            nc, wc = chars.get(notify_u), chars.get(write_u)
            if nc is not None and wc is not None and _can_notify(nc) and _can_write(wc):
                _add(notify_u, write_u, name, wc)

    # 2. Generic fallback: all (notify, write) pairs in non-standard services
    for svc in services:
        svc_u = str(svc.uuid).lower()
        if svc_u.startswith(_SKIP_SERVICE_PREFIXES):
            continue
        chars = list(getattr(svc, "characteristics", []))
        notifiables = [c for c in chars if _can_notify(c)]
        writables = [c for c in chars if _can_write(c)]
        if not notifiables or not writables:
            continue
        for nc in notifiables:
            for wc in writables:
                if nc is not wc:
                    _add(str(nc.uuid).lower(), str(wc.uuid).lower(), f"generic:{svc_u[:8]}", wc)
        for nc in notifiables:
            if nc in writables:
                _add(str(nc.uuid).lower(), str(nc.uuid).lower(), f"generic:{svc_u[:8]}-dual", nc)

    return out


def pick_chars(services, prefer_carista: bool = False) -> tuple[str, str, str]:
    """Bind the top-priority serial line (pure helper; ElmBLE probes all candidates live)."""
    cands = candidate_chars(services, prefer_carista=prefer_carista)
    if not cands:
        raise ConnectionError("no writable+notifiable BLE characteristics (not an ELM327 serial line?)")
    notify_u, write_u, name, _ = cands[0]
    return notify_u, write_u, name


def is_elm_probe_reply(data: bytes) -> bool:
    """True if a raw BLE probe buffer shows a live ELM327 adapter response."""
    if not data:
        return False
    text = data.replace(b"\x00", b"").decode(errors="replace").upper()
    return ">" in text or "ELM" in text or "OK" in text
