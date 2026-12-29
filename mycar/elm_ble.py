"""BLE ELM327 driver (bleak) — compatible with cheap ELM327 clones and vLinker FD+.

There is no single "ELM327 BLE" GATT profile:
  - Vgate "IOS-Vlink"   18F0 / 2AF0 notify / 2AF1 write    (vLinker FD+/MS/MC+, iCar Pro BLE)
  - Dual-char clone     FFF0 / FFF1 notify / FFF2 write    (Viecar, Veepeak, some clones)
  - Single-char clone   FFF0 / FFF1 notify+write           (old cheap ELM327 BLE clones!)
  - HM-10 / JDY-08      FFE0 / FFE1 notify+write           (cheap serial-bridge clones)
  - Vgate/Carista UART  E7810A71-… / BEF8D6C9-… dual-role  (Carista / secondary FD+ path)
  - Nordic UART         6E400001-… / 6E400003 / 6E400002

Crucial cheap-clone rule: static characteristic binding breaks old clones that
either lack FFF2 or expose a dummy/non-UART FFF2 alongside a dual-role FFF1.
So the driver builds an ordered candidate list (known profiles first, generic
fallback last) and — whenever multiple candidates or write modes exist —
actively probes each candidate with ATI/ATZ until an adapter actually answers
with '>' or 'ELM'/'OK'.

All BLE writes are chunked to 17 bytes so commands never exceed the default
20-byte ATT payload on BLE 4.0 clones without requiring MTU negotiation.
"""

import asyncio
import threading
import time

from mycar.elm import (
    ElmBase,
    ElmError,
    NEGATIVE_MARKERS,  # noqa: F401 (re-export for callers)
    PROMPT,
    SEARCHING_EXTRA_TIMEOUT_S,
    clean_reply,
)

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
    """Rank a BLE scan advertisement for ELM327 likelihood (0 = ignore, 3 = best).

    Cheap ELM327 clones frequently omit FFF0/FFE0 from the advertisement packet
    and only advertise a name like 'OBDII', while unrelated gadgets ('Funcl AI')
    sometimes advertise FFF0 anonymously. Priority:
      3 = known OBD service UUID + OBD adapter name
      2 = OBD adapter name (even without advertised service UUIDs)
      1 = known OBD service UUID alone (fallback)
      0 = unrelated device
    """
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


def scan_ble(timeout: float = 6.0) -> str | None:
    """Find an OBD adapter over BLE (by service UUID or OBD adapter name). Returns address."""
    try:
        from bleak import BleakScanner
    except ImportError:
        return None

    async def _scan():
        found = await BleakScanner.discover(timeout=timeout, return_adv=True)
        best: tuple[int, int, str] | None = None
        for addr, (d, adv) in found.items():
            name = adv.local_name or d.name or ""
            score = score_ble_advertisement(name, getattr(adv, "service_uuids", ()))
            if score <= 0:
                continue
            rssi = getattr(adv, "rssi", None)
            rssi_val = rssi if isinstance(rssi, int) else -999
            cand = (score, rssi_val, addr)
            if best is None or cand[:2] > best[:2]:
                best = cand
        return best[2] if best else None

    try:
        return asyncio.run(_scan())
    except Exception:
        return None


def _props(c) -> set[str]:
    return {str(p).lower() for p in getattr(c, "properties", ())}


def _can_write(c) -> bool:
    return bool({"write", "write-without-response"} & _props(c))


def _can_notify(c) -> bool:
    return bool({"notify", "indicate"} & _props(c))


def _write_modes_for(c) -> tuple[bool, ...]:
    """Ordered `response=` booleans for bleak.write_gatt_char on characteristic `c`.

    Preserves bleak's default (response=True when 'write' is supported) first,
    and includes the alternate mode second when both properties are advertised
    so the live AT probe can fail over cleanly on picky clones.
    """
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
    """Return all viable (notify_uuid, write_uuid, profile_name, write_modes) pairs in priority order.

    Known profiles come first (including BOTH split FFF1/FFF2 and dual-role
    FFF1/FFF1 so old cheap clones without FFF2 or with a dead FFF2 always have
    a valid candidate). Generic custom services follow with all (notify, write)
    combinations (including dual-role single characteristics).
    """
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
        # Separate write/notify pairs first, then dual-role (c, c)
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


def _is_elm_probe_reply(data: bytes) -> bool:
    """True if a raw BLE probe buffer shows a live ELM327 adapter response."""
    if not data:
        return False
    text = data.replace(b"\x00", b"").decode(errors="replace").upper()
    return ">" in text or "ELM" in text or "OK" in text


class ElmBLE(ElmBase):
    """Synchronous BLE ELM327 driver, same surface as RawELM."""

    supports_physical_atsh = False  # conservative default; verified empirically (detect_physical_atsh)

    def __init__(
        self,
        address: str,
        timeout: float = 3.0,
        log=print,
        use_carista: bool = False,
        init_car: bool = True,
        connect_attempts: int = 3,
        connect_timeout: float = 15.0,
    ):
        from bleak import BleakClient

        self.address = address
        self.timeout = timeout
        self.use_carista = use_carista
        self._notify_char = NOTIFY_CHAR
        self._write_char = NOTIFY_CHAR
        self._write_response: bool | None = None
        self.profile_name = "?"
        self._buf = bytearray()
        self._lock = threading.Lock()
        self._send_lock = threading.Lock()  # serialize transport: capture loop + dashboard endpoint share one link
        self._connected = False
        self._log = log
        self._client = None

        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(
            target=self._loop.run_forever,
            daemon=True,
            name="elm-ble",
        )
        self._thread.start()

        try:
            last_err = None
            attempts = max(1, connect_attempts)
            for attempt in range(1, attempts + 1):  # clones sometimes drop the first link
                self._client = BleakClient(
                    address,
                    timeout=connect_timeout,
                    disconnected_callback=self._on_drop,
                )
                try:
                    self._run(self._connect_async(), wait=connect_timeout + 15.0)
                    if self._connected:
                        break
                except Exception as e:
                    last_err = e
                    self._connected = False
                    try:
                        self._run(self._safe_disconnect_async(), wait=3.0)
                    except Exception:
                        pass
                    if attempt < attempts:
                        self._run(self._sleep_async(1.5), wait=5.0)
            if not self._connected:
                raise ConnectionError(f"BLE connect to {address} failed: {last_err}")

            resp_note = "default" if self._write_response is None else ("with-resp" if self._write_response else "no-resp")
            self._log(
                f"  BLE profile: {self.profile_name} "
                f"(notify {self._notify_char[:8]}, write {self._write_char[:8]}, {resp_note})"
            )
            self.init(car_check=init_car)  # same contract as RawELM: initialized on construction
        except Exception:
            self.close()
            raise

    async def _sleep_async(self, s: float):
        await asyncio.sleep(s)

    # ---------------- asyncio plumbing ----------------

    def _run(self, coro, wait=None):
        fut = asyncio.run_coroutine_threadsafe(coro, self._loop)
        return fut.result(wait or (self.timeout + 10))

    async def _safe_disconnect_async(self):
        client = self._client
        if client is None:
            return
        try:
            await client.disconnect()
        except Exception:
            pass

    async def _write_chunked_async(self, char_uuid: str, payload: bytes, response: bool | None) -> None:
        chunks = chunk_payload(payload, MAX_BLE_WRITE_CHUNK)
        for idx, chunk in enumerate(chunks):
            if response is None:
                await self._client.write_gatt_char(char_uuid, chunk)
            else:
                await self._client.write_gatt_char(char_uuid, chunk, response=response)
            if idx + 1 < len(chunks):
                await asyncio.sleep(0.02)

    async def _probe_candidate_async(
        self,
        notify_u: str,
        write_u: str,
        write_modes: tuple[bool, ...],
        on_notify,
    ) -> bool | None:
        """Test a (notify, write) pair with ATI / ATZ. Returns winning response bool, or None."""
        await self._client.start_notify(notify_u, on_notify)
        for use_resp in write_modes:
            for probe_cmd, wait_s in ((b"ATI\r", 0.7), (b"ATZ\r", 1.2)):
                with self._lock:
                    self._buf.clear()
                try:
                    await self._write_chunked_async(write_u, probe_cmd, use_resp)
                except Exception:
                    break  # this write mode is rejected by GATT; try next write mode
                deadline = time.monotonic() + wait_s
                while time.monotonic() < deadline:
                    with self._lock:
                        if _is_elm_probe_reply(bytes(self._buf)):
                            return use_resp
                    await asyncio.sleep(0.03)
        try:
            await self._client.stop_notify(notify_u)
        except Exception:
            pass
        return None

    async def _connect_async(self):
        def on_notify(_handle, data: bytearray):
            with self._lock:
                self._buf.extend(data)

        await self._client.connect()
        cands = candidate_chars(self._client.services, prefer_carista=self.use_carista)
        if not cands:
            raise ConnectionError("no writable+notifiable BLE characteristics (not an ELM327 serial line?)")

        # If only a single candidate and write mode exist, bind immediately.
        # Otherwise actively probe candidates (handles clones with dead FFF2 or dual-role FFF1).
        if len(cands) == 1 and len(cands[0][3]) == 1:
            notify_u, write_u, prof_name, write_modes = cands[0]
            await self._client.start_notify(notify_u, on_notify)
            self._notify_char = notify_u
            self._write_char = write_u
            self._write_response = write_modes[0]
            self.profile_name = prof_name
            self._connected = True
            return

        for notify_u, write_u, prof_name, write_modes in cands:
            try:
                winning_resp = await self._probe_candidate_async(notify_u, write_u, write_modes, on_notify)
            except Exception:
                continue
            if winning_resp is not None:
                self._notify_char = notify_u
                self._write_char = write_u
                self._write_response = winning_resp
                self.profile_name = prof_name
                self._connected = True
                return

        # Fallback: no candidate answered the quick probe — bind top candidate so full init() runs
        notify_u, write_u, prof_name, write_modes = cands[0]
        await self._client.start_notify(notify_u, on_notify)
        self._notify_char = notify_u
        self._write_char = write_u
        self._write_response = write_modes[0] if write_modes else None
        self.profile_name = prof_name
        self._connected = True

    def _on_drop(self, *_args):
        self._connected = False

    # ---------------- transport (ElmBase contract) ----------------

    def send(self, cmd: str, wait: float | None = None, timeout: float | None = None) -> str:
        """Write cmd (chunked to <=17B), collect notifications until the '>' prompt.

        `wait` is a settle pause AFTER the write (same semantics as RawELM —
        clones need a moment after ATZ etc.), not a write timeout.
        """
        eff_timeout = self.timeout if timeout is None else timeout
        with self._send_lock:  # one writer at a time: concurrent callers corrupt the exchange
            if not self._connected:
                raise ConnectionError("BLE link dropped")
            with self._lock:
                self._buf.clear()
            payload = cmd.encode("ascii") + b"\r"
            self._run(self._write_chunked_async(self._write_char, payload, self._write_response))
            if wait:
                time.sleep(wait)
            deadline = time.monotonic() + eff_timeout
            extended = False
            while time.monotonic() < deadline and self._connected:
                with self._lock:
                    if PROMPT in self._buf:
                        break
                    if not extended and b"SEARCHING" in bytes(self._buf).upper():
                        deadline = time.monotonic() + SEARCHING_EXTRA_TIMEOUT_S
                        extended = True
                time.sleep(0.02)
            with self._lock:
                raw = bytes(self._buf).replace(b"\x00", b"").decode(errors="replace")
        return clean_reply(cmd, raw)

    def gatt_device_info(self) -> dict[str, str]:
        """Device Information service (180A): model/fw/manufacturer — no car needed."""
        if not self._connected:
            return {}

        async def _read():
            out: dict[str, str] = {}
            for svc in getattr(self._client, "services", []) or []:
                if str(svc.uuid).lower() != DEVINFO_SERVICE:
                    continue
                for c in getattr(svc, "characteristics", []):
                    key = DEVINFO_CHARS.get(str(c.uuid).lower()[4:8])
                    if key and "read" in c.properties:
                        try:
                            raw = await self._client.read_gatt_char(c)
                            out[key] = raw.decode(errors="replace").strip("\x00 ")
                        except Exception:
                            pass
            return out

        try:
            return self._run(_read())
        except Exception:
            return {}

    def alive(self) -> bool:
        return self._connected

    def close(self):
        self._connected = False
        try:
            if self._loop.is_running():
                self._run(self._shutdown_async(), wait=3)
        except Exception:
            pass
        try:
            if self._loop.is_running():
                self._loop.call_soon_threadsafe(self._loop.stop)
        except Exception:
            pass

    async def _shutdown_async(self):
        if self._client is None:
            return
        try:
            await self._client.stop_notify(self._notify_char)
        except Exception:
            pass
        try:
            await self._client.disconnect()
        except Exception:
            pass
