"""Field diagnostics for a BLE ELM327 adapter (vLinker FD+ and cheap clones) — READ ONLY.

Nothing here writes to any ECU: only AT commands, Mode 01 queries and Toyota
Mode 21 reads. Three steps, safe in any order:

  identity — adapter + GATT identity, battery voltage; works without the car
  matrix   — empirical physical-addressing (ATSH) probe; ignition ON required
  tweaks   — read the ON/OFF state of every switch tweak (dashboard's exact flow)

Usage:
  python -m mycar.fdcheck                 # all steps, primary BLE profile
  python -m mycar.fdcheck identity        # adapter only, car can be OFF
  python -m mycar.fdcheck matrix tweaks   # at the car, ignition ON
  python -m mycar.fdcheck --carista matrix   # same matrix via the Carista char

The report is saved to stats/fdcheck_<ts>.txt — paste it into the project chat.
Background and decision tree: docs/FD_FIELD_CHECK.md
"""

from __future__ import annotations

from datetime import datetime

from mycar.elm import NEGATIVE_MARKERS

STEPS = ("identity", "matrix", "tweaks")


def _classify(reply: str | None) -> str:
    r = (reply or "").strip()
    if not r:
        return "SILENT"
    u = r.upper()
    if "NO DATA" in u:
        return "NO DATA"
    if any(m in u for m in NEGATIVE_MARKERS):
        return "NEGATIVE"
    return "DATA"


def _one_line(reply: str | None, width: int = 60) -> str:
    r = " ".join((reply or "").strip().split())
    return (r[:width] + "…") if len(r) > width else r


def _connect(port: str | None, carista: bool, log=print):
    if carista:
        from mycar import config
        from mycar.elm import ElmError
        from mycar.elm_ble import ElmBLE, scan_ble

        addr = port or config.BLE_ADDRESS
        if not addr:
            addr = scan_ble()
        if not addr:
            raise ElmError("BLE adapter not found (plug it into the DLC3 or set MYCAR_BLE_ADDRESS)")
        log(f"BLE adapter (Carista char, forced): {addr}")
        # init_car=False: fdcheck steps handle a silent bus themselves
        # (matrix prints the ignition hint instead of failing the connect)
        return ElmBLE(addr, log=log, use_carista=True, init_car=False)
    from mycar import connection

    return connection.connect(port, False, log=log, elm_init_car=False)


# ---------------- step 1: identity (works without the car) ----------------

def identity(conn, L) -> None:
    L("== adapter identity ==")
    if getattr(conn, "profile_name", None):
        L(f"profile        : {conn.profile_name}")
    for cmd in ("ATI", "VTI", "ATRV", "ATDPN", "ATDP"):
        try:
            r = conn.send(cmd)
        except Exception as e:
            r = f"<ERR: {e}>"
        L(f"{cmd:<4}: {_one_line(r, 70)}")
    info = conn.gatt_device_info() if hasattr(conn, "gatt_device_info") else {}
    if info:
        for k, v in info.items():
            L(f"  gatt/{k:<12}: {v}")
    L("(ATRV is the OBD battery pin — roughly 12V with the car off, higher with engine running)")


# ---------------- step 2: ATSH matrix (ignition ON) ----------------

# rows: (label, cmds, index of the reply to classify, restore cmd or None)
# INFO_ROWS are adapter-side / stub-detector checks — not positive physical-addressing evidence
INFO_ROWS = {
    "baseline functional 7DF+010C",
    "protocol state (ATDPN/ATDP)",
    "ATSH stub check (7E8+0100)",
}
MATRIX_ROWS = [
    ("baseline functional 7DF+010C", ("ATSH 7DF", "010C"), 1, None),
    ("protocol state (ATDPN/ATDP)", ("ATDPN", "ATDP"), 1, None),
    ("ATSH stub check (7E8+0100)", ("ATSH 7E8", "0100"), 1, "ATSH 7DF"),
    ("physical 7C0+1001 (Meter)", ("ATSH 7C0", "1001"), 1, "ATSH 7DF"),
    ("physical 7E0+0100 (engine)", ("ATSH 7E0", "0100"), 1, "ATSH 7DF"),
    ("physical 7E0+010C (engine)", ("ATSH 7E0", "010C"), 1, "ATSH 7DF"),
    ("physical 7E1+0100 (TCM)", ("ATSH 7E1", "0100"), 1, "ATSH 7DF"),
    ("physical 7E1+21D9 (CVT temp)", ("ATSH 7E1", "21D9"), 1, "ATSH 7DF"),
    ("physical 7E2+0100 (3rd ECU)", ("ATSH 7E2", "0100"), 1, "ATSH 7DF"),
    ("ATH1: who answers physically", ("ATH1", "ATSH 7E0", "0100"), 2, "ATH0"),
    ("ATST FF (max timeout)", ("ATST FF", "ATSH 7E0", "0100"), 2, "ATST 00"),
    ("ATAT0 (adaptive timing off)", ("ATAT0", "ATSH 7E0", "0100"), 2, "ATAT1"),
    ("ATCRA (clear rx filter)", ("ATCRA", "ATSH 7E0", "0100"), 2, None),
    ("ATSP6 explicit (fixed protocol)", ("ATSP6", "ATDPN", "ATSH 7E0", "0100"), 3, None),
    ("ATCAF0 (auto formatting off)", ("ATCAF0", "ATSH 7E0", "0100"), 2, "ATCAF1"),
]


def matrix(conn, L) -> list[tuple[str, str, str]]:
    L("== ATSH matrix (physical addressing) ==")
    results: list[tuple[str, str, str]] = []
    for label, cmds, watch, restore in MATRIX_ROWS:
        watch_reply = None
        try:
            for i, cmd in enumerate(cmds):
                reply = conn.send(cmd)
                if i == watch:
                    watch_reply = reply
            cls = _classify(watch_reply)
        except Exception as e:
            watch_reply, cls = str(e), "ERROR"
        results.append((label, cls, _one_line(watch_reply)))
        L(f"  {label:<34} -> {cls:<8} | {_one_line(watch_reply, 58)}")
        if restore:
            try:
                conn.send(restore)
            except Exception:
                pass
    try:
        conn.send("ATSH 7DF")  # leave the default header for the next session
    except Exception:
        pass

    physical_ok = [
        label for label, cls, _ in results
        if cls == "DATA" and label not in INFO_ROWS
    ]
    L("-- verdict --")
    baseline = next((cls for label, cls, _ in results if label == "baseline functional 7DF+010C"), "SILENT")
    stub_cls = next((cls for label, cls, _ in results if label == "ATSH stub check (7E8+0100)"), "SILENT")
    if baseline != "DATA":
        L(f"baseline is {baseline}: the car does not answer at all — check ignition (two START presses without brake)")
    elif stub_cls == "DATA":
        L("ATSH is a FAKE STUB (7E8+0100 still returned data via 7DF broadcast): this clone supports Mode-01 telemetry only.")
    elif physical_ok:
        L(f"physical addressing WORKS under: {', '.join(physical_ok)}")
        L("=> bake the winning variation into the adapter init (see docs/FD_FIELD_CHECK.md)")
    else:
        L("functional requests pass, physical ones never answer on this transport.")
        L("=> retry with --carista (different firmware path inside the adapter);")
        L("   if it also fails — physical TX is swallowed by this profile, report back with the log.")
    return results


def reply_of(results: list[tuple[str, str, str]], label: str) -> str:
    for lbl, _cls, raw in results:
        if lbl == label:
            return raw
    return ""


# ---------------- step 3: tweak readback (dashboard's exact flow) ----------------

def tweaks(conn, L) -> None:
    from mycar import tweaks

    L("== tweak switch readback (read-only) ==")
    res = tweaks.read_all_switches(elm_send_fn=conn.send, is_sim=False)
    for line in res["logs"]:
        L(f"  {line}")
    supported = res["supported"]
    states = res["states"]
    n_ok = sum(1 for v in supported.values() if v)
    L(f"-- summary: {n_ok}/{len(supported)} switches answer --")
    for tid, ok in sorted(supported.items()):
        state = "ON" if states.get(tid) else "OFF"
        L(f"  {'SUPPORTED' if ok else 'UNSUPPORTED':<11} {state:<4} {tid}")


# ---------------- runner ----------------

def run(steps: list[str], port: str | None = None, carista: bool = False, log=print) -> None:
    from mycar import config

    lines: list[str] = []

    def L(s: str) -> None:
        lines.append(s)
        log(s)

    conn = _connect(port, carista, log=log)
    try:
        if "identity" in steps:
            identity(conn, L)
        if "matrix" in steps:
            matrix(conn, L)
        if "tweaks" in steps:
            tweaks(conn, L)
    finally:
        try:
            conn.close()
        except Exception:
            pass

    config.STATS_DIR.mkdir(parents=True, exist_ok=True)
    out = config.STATS_DIR / f"fdcheck_{datetime.now().strftime('%Y%m%d_%H%M%S')}.txt"
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    log(f"Saved: {out}")
