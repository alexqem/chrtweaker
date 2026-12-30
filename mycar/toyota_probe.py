"""Toyota Mode-09 identity, supported-PID bitmask scans, and extended ECU probes."""

from __future__ import annotations

import re

from mycar.toyota_dtc import marker_for

SUPPORTED_NAMES = {
    0x03: "fuel system status", 0x04: "load", 0x05: "coolant", 0x06: "STFT",
    0x07: "LTFT", 0x0B: "MAP", 0x0C: "rpm", 0x0D: "speed", 0x0E: "timing",
    0x0F: "IAT", 0x10: "MAF", 0x11: "throttle", 0x1F: "runtime",
    0x21: "distance with MIL", 0x23: "rail pressure (D-4T)", 0x2F: "fuel level",
    0x33: "baro", 0x3C: "catalyst temp B1S1", 0x42: "voltage", 0x45: "throttle rel",
    0x46: "ambient temp", 0x5C: "oil temp", 0x5D: "injection timing",
    0x5E: "fuel rate", 0xB4: "ATF/CVT temp (Toyota ext.)",
}

PROBE_MENU = [
    ("01B4", "ATF/CVT temperature (Mode-01 extension, functional 7DF — clone-friendly)"),
    ("21D9", "ATF/CVT temperature (JOBD JDM CAN, functional 7DF)"),
    ("2182", "Transmission fluid pan / post-converter temp"),
    ("21AA", "Engine oil temperature (JOBD)"),
    ("21F1", "Initial coolant / initial air temperature (JOBD)"),
    ("21F3", "Injection volume / injection timing (JOBD)"),
    ("210C", "RPM in Mode-21 form (JOBD CheckConnectionCommand)"),
]

INTERESTING = {
    "0B": "MAP",
    "23": "rail pressure (D-4T)",
    "5C": "oil temp",
    "B4": "ATF/CVT temp (Toyota ext.)",
}


def _parse_ecu_ascii(raw: str | None, *header_bytes: str) -> str | None:
    """Extract printable ASCII from a UDS (62 F1 90) or KWP (5A 88 01) reply."""
    if not raw:
        return None
    tokens = [t.upper() for t in raw.replace("\r", " ").replace("\n", " ").split()]
    h_upper = [h.upper() for h in header_bytes]
    match_idx = -1
    for i in range(len(tokens) - len(h_upper) + 1):
        if tokens[i:i + len(h_upper)] == h_upper:
            match_idx = i + len(h_upper)
            break
    if match_idx == -1:
        compact = "".join(h_upper)
        for i, tok in enumerate(tokens):
            if tok == compact:
                match_idx = i + 1
                break
    if match_idx == -1 or match_idx >= len(tokens):
        return None
    chars = []
    for tok in tokens[match_idx:]:
        try:
            b = int(tok, 16)
        except ValueError:
            continue
        if 0x20 <= b <= 0x7E:
            chars.append(chr(b))
    text = "".join(chars).strip()
    return text or None


def probe_ecu_versions(conn, physical: bool = False, hybrid: bool = False) -> dict[str, str]:
    """Read ECU part numbers via UDS 22F190 (with 3E00+1001) or KWP 1A8801."""
    if not physical:
        return {}
    addrs = ["7C0", "700", "750", "7C4", "7B0", "7A0", "780", "730"]
    if hybrid:
        addrs.extend(["7D2", "7E2"])
    versions: dict[str, str] = {}
    try:
        for hdr in addrs:
            conn.send(f"ATSH{hdr}")
            conn.send("3E00")
            conn.send("1001")
            r22 = conn.query_raw("22F190")
            ascii22 = _parse_ecu_ascii(r22, "62", "F1", "90")
            if ascii22:
                versions[hdr] = ascii22
                continue
            r1a = conn.query_raw("1A8801")
            ascii1a = _parse_ecu_ascii(r1a, "5A", "88", "01")
            if ascii1a:
                versions[hdr] = ascii1a
    finally:
        conn.send("ATSH7DF")
    return versions


def probe_extended_capabilities(conn, physical: bool = False, hybrid: bool = False) -> dict[str, str]:
    """Probe extended ECU PIDs from shared profiles.json when physical ATSH works."""
    if not physical:
        return {}
    from mycar import config

    found: dict[str, str] = {}
    by_hdr: dict[str, list[dict]] = {}
    for p in config.EXTENDED_PROBES:
        if p.get("hybrid_only") and not hybrid:
            continue
        by_hdr.setdefault(p["header"], []).append(p)

    try:
        for hdr, probes in by_hdr.items():
            conn.send(f"ATSH{hdr}")
            for p in probes:
                note = "verified" if p.get("verified") else "platform-twin candidate, not verified on NGX10"
                r = conn.query_raw(p["cmd"])
                if r:
                    found[f"{hdr}:{p['cmd']}"] = f"{p['name']} ({note})={r.strip()}"
    finally:
        conn.send("ATSH7DF")
    return found


def parse_supported_pids(data, base_pid: int = 0) -> list[int]:
    """4-byte bitmask -> PIDs it declares. Bit 0 (MSB of byte 0) = base+1."""
    supported = []
    for i in range(32):
        if (data[i // 8] >> (7 - i % 8)) & 1:
            supported.append(base_pid + i + 1)
    return supported


def scan_supported(conn, max_blocks: int = 7) -> list[int]:
    """Walk the 0100/0120/0140/... bitmask chain (functional, no ATSH)."""
    from mycar.toyota import parse_full_payload

    out: list[int] = []
    base = 0x00
    for _ in range(max_blocks):
        r = conn.query_raw(f"01{base:02X}")
        payload = parse_full_payload(r, marker_for(f"01{base:02X}")) if r else None
        if not payload or len(payload) < 4:
            break
        pids = parse_supported_pids(payload[:4], base)
        out += pids
        if base + 0x20 not in pids:
            break
        base += 0x20
    return out


def assemble_ecu(reply: str) -> dict[str, list[int]]:
    """ATH1 reply -> {ecu_header: message bytes}, ISO-TP reassembled PER ECU."""
    frames: list[tuple[str, int, list[int]]] = []
    for line in reply.replace("\r", "\n").split("\n"):
        toks = [t for t in re.split(r"[^0-9A-Fa-f]+", line.upper()) if t]
        if not toks:
            continue
        if len(toks[0]) == 3:
            try:
                pci = int(toks[1], 16)
                data = [int(t, 16) for t in toks[2:]]
            except (IndexError, ValueError):
                continue
            frames.append((toks[0], pci, data))
        else:
            try:
                frames.append(("", 0, [int(t, 16) for t in toks]))
            except ValueError:
                continue

    out: dict[str, list[int]] = {}
    buf: dict[str, list[int]] = {}
    want: dict[str, int] = {}
    for hdr, pci, data in frames:
        if not hdr:
            out.setdefault("", []).extend(data)
            continue
        kind = pci >> 4
        if kind == 0:
            out[hdr] = data[: pci & 0x0F]
            want.pop(hdr, None)
            buf.pop(hdr, None)
        elif kind == 1:
            want[hdr] = ((pci & 0x0F) << 8) | (data[0] if data else 0)
            buf[hdr] = data[1:]
        elif kind == 2 and hdr in want:
            buf[hdr] += data
            if len(buf[hdr]) >= want[hdr]:
                out[hdr] = buf[hdr][: want.pop(hdr)]
                buf.pop(hdr, None)
    return out


def _mode09_payload(msg: list[int] | None, pid: str) -> list[int] | None:
    if not msg:
        return None
    m = marker_for("09" + pid)
    mark = (int(m[0:2], 16), int(m[2:4], 16))
    for i in range(len(msg) - 1):
        if msg[i] == mark[0] and msg[i + 1] == mark[1]:
            return msg[i + 2:]
    return None


def parse_mode09(reply: str, pid: str = "02", ecu: str | None = None) -> str | None:
    """Mode 09 reply -> ASCII string (count/instance byte + ASCII)."""
    streams = assemble_ecu(reply)
    payload = _mode09_payload(streams.get(ecu) if ecu else next(iter(streams.values()), None), pid)
    if not payload:
        return None
    s = "".join(chr(x) for x in payload[1:] if 0x20 <= x <= 0x7E).strip()
    return s or None


def parse_mode09_hex(reply: str, pid: str = "06", ecu: str | None = None) -> str | None:
    """Mode 09 reply -> hex data string (CVN 0906 is binary, not ASCII)."""
    streams = assemble_ecu(reply)
    payload = _mode09_payload(streams.get(ecu) if ecu else next(iter(streams.values()), None), pid)
    if not payload or len(payload) < 2:
        return None
    return bytes(payload[1:]).hex().upper() or None


def read_car_id(conn) -> dict:
    """VIN / CalID / CVN / ECU name (Mode 09) — per-ECU, functional, safe."""
    out: dict = {}
    try:
        conn.send("ATH1", wait=0.2)
    except Exception:
        pass
    try:
        for key, pid in (("vin", "02"), ("calid", "04"), ("cvn", "06"), ("ecu_name", "0A")):
            try:
                r = conn.query_raw("09" + pid)
                parse = parse_mode09_hex if key == "cvn" else parse_mode09
                main = parse(r or "", pid, ecu="7E8") or parse(r or "", pid)
                out[key] = main
                tcm = parse(r or "", pid, ecu="7E9")
                if tcm and tcm != main:
                    out[key + "_tcm"] = tcm
            except Exception:
                out[key] = None
    finally:
        try:
            conn.send("ATH0", wait=0.2)
        except Exception:
            pass
    return out


def sweep_report(conn) -> str:
    """Empirical Mode-01 sweep 00..FF + raw Mode 09 (ATH1, per-ECU)."""
    lines = ["## Empirical sweep: Mode-01 00..FF (answering PIDs)", ""]
    try:
        conn.send("ATH1", wait=0.3)
    except Exception:
        pass
    try:
        hits, misses = [], set()
        for pid in range(0x00, 0x100):
            cmd = f"01{pid:02X}"
            try:
                r = (conn.query_raw(cmd) or "").strip()
            except Exception as e:
                r = f"<error: {e}>"
            up = r.upper()
            if "41" in up and "NO DATA" not in up:
                hits.append((cmd, r))
            else:
                misses.add(pid)
        for cmd, r in hits:
            lines.append(f"### {cmd}\n{r}")
        dead = [
            f"0x{p:02X} {INTERESTING[f'{p:02X}']}"
            for p in sorted(misses) if f"{p:02X}" in INTERESTING
        ]
        lines += [
            "", f"hits: {len(hits)} of 256",
            f"NOT answering (of interesting): {', '.join(dead) or '—'}", "",
            "## Mode 09 raw (identity / CVN / performance counters)",
        ]
        for cmd in ("0900", "0902", "0904", "0906", "0908", "090A"):
            lines += [f"### {cmd}", (conn.query_raw(cmd) or "(no data)").strip()]
        return "\n".join(lines)
    finally:
        try:
            conn.send("ATH0", wait=0.3)
        except Exception:
            pass


def probe_report(conn, sweep: bool = False) -> str:
    """Run car identity, supported-PID scan, and Mode-21/Mode-01 probe menu."""
    from mycar.toyota import CVT_CMDS, decode_atf, parse_full_payload

    lines = ["# mycar probe — Toyota experiment menu", "", "## Car identity (Mode 09)"]
    for key, val in read_car_id(conn).items():
        lines.append(f"{key}: {val if val else '(no data)'}")
    lines += ["", "## Supported Mode-01 PIDs (0100 bitmask chain)"]
    pids = scan_supported(conn)
    if pids:
        for p in pids:
            name = SUPPORTED_NAMES.get(p, "")
            lines.append(f"  0x{p:02X}" + (f"  {name}" if name else ""))
        missing = [
            f"0x{p:02X} {SUPPORTED_NAMES.get(p, '')}"
            for p in SUPPORTED_NAMES if p not in pids and p in (0x0B, 0xB4, 0x23, 0x5C)
        ]
        if missing:
            lines.append(f"  not supported (of interesting): {', '.join(missing)}")
    else:
        lines.append("  (no bitmask answers)")
    lines.append("")

    if sweep:
        lines += [sweep_report(conn), ""]

    lines.append("## Toyota Mode-21 / Mode-01 menu (raw replies + decode candidates)")
    try:
        conn.send("ATH1")
        for cmd, about in PROBE_MENU:
            r = conn.query_raw(cmd)
            lines += [f"### {cmd} — {about}", f"reply: {r if r else '(no data / not supported)'}"]
            if r:
                payload = parse_full_payload(r, marker_for(cmd))
                if payload is None:
                    lines.append(f"payload: <response marker {marker_for(cmd)} not found>")
                elif cmd in CVT_CMDS:
                    val, cands = decode_atf(cmd, payload)
                    lines += [f"payload bytes: {bytes(payload).hex()}", f"primary decode: {val}"]
                    for label, v in cands:
                        lines.append(f"  candidate {label} = {v}")
                else:
                    lines.append(f"payload bytes: {bytes(payload).hex()}")
            lines.append("")
    finally:
        try:
            conn.send("ATH0")
        except Exception:
            pass
    return "\n".join(lines)
