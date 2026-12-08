"""BLE ELM327 driver (bleak) — the transport iOS OBD-приложение uses on iOS.

There is no single "ELM327 BLE" GATT profile: Vgate alone shipped several
layouts across firmware revisions, and clones add more. So the driver binds
a *known profile table* in priority order and only then falls back to a
generic writable+notifiable pair:

  1. Vgate "IOS-Vlink"  18F0 / 2AF0 notify / 2AF1 write   (vLinker FD+/MS/MC+, iCar Pro BLE)
  2. classic clone      FFF0 / FFF1 notify / FFF2 write   (older ELM327 clones)
  3. Vgate/Carista UART E7810A71-… / BEF8D6C9-… dual-role (one char writes+notifies)

The vLinker FD+ advertises profiles 1 and 3 at once; profile 1 is the default,
`ElmBLE(..., use_carista=True)` forces profile 3 (field diagnostic: the two
characteristics can take different firmware paths inside the adapter).

Cheap clones have a broken macOS SPP profile but a healthy BLE side. This
class wraps bleak with a synchronous, RawELM-compatible interface so capture.py
works over either transport. The query layer is shared (mycar/elm.py
ElmBase); only the transport plumbing below is BLE-specific.

An asyncio event loop runs in a background thread; sync send() calls are
forwarded with run_coroutine_threadsafe.
"""

import asyncio
import threading
import time

from mycar.elm import ElmBase, ElmError, NEGATIVE_MARKERS, PROMPT  # noqa: F401 (re-export for connection.py)

# 128-bit UUID base for 16-bit GATT UUIDs (Bluetooth SIG)
_UUID_BASE = "-0000-1000-8000-00805f9b34fb"


def _u16(short: str) -> str:
    return f"0000{short}{_UUID_BASE}"


# (name, service, notify, write) — write == notify means one dual-role char
PROFILE_VGATE = ("vgate-18f0", _u16("18f0"), _u16("2af0"), _u16("2af1"))
PROFILE_CLONE = ("clone-fff0", _u16("fff0"), _u16("fff1"), _u16("fff2"))
PROFILE_CARISTA = (
    "vgate-carista",
    "e7810a71-73ae-499d-8c15-faa9aef0c3f2",
    "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
    "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
)
PROFILES = (PROFILE_CARISTA, PROFILE_VGATE, PROFILE_CLONE)
# legacy single constants (older imports/notes refer to the clone layout)
NOTIFY_CHAR = PROFILE_CLONE[2]
WRITE_CHAR = PROFILE_CLONE[3]
WRITE_NOTIFY_CHAR = NOTIFY_CHAR  # backwards-compatible alias

# services that can never be the ELM serial line
_SKIP_SERVICE_PREFIXES = (_u16("1800"), _u16("1801"), _u16("180a"))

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


def scan_ble(timeout: float = 6.0) -> str | None:
    """Find an OBD adapter advertising an ELM-style BLE service. Returns address."""
    try:
        from bleak import BleakScanner
    except ImportError:
        return None

    async def _scan():
        found = await BleakScanner.discover(timeout=timeout, return_adv=True)
        best = None
        for addr, (d, adv) in found.items():
            name = (adv.local_name or d.name or "").upper()
            uuids = " ".join(str(u).lower() for u in adv.service_uuids)
            if any(frag in uuids for frag in ("fff0", "18f0", "e7810a71")):
                # OBD/ELM-ish names preferred; an anonymous profile advertiser is a fallback
                score = 2 if any(k in name for k in ("OBD", "ELM", "VLINKER", "VGATE", "V-LINK", "CAR")) else 1
                if best is None or score > best[0]:
                    best = (score, addr)
        return best[1] if best else None

    try:
        return asyncio.run(_scan())
    except Exception:
        return None


def _can_write(c) -> bool:
    return bool({"write", "write-without-response"} & set(getattr(c, "properties", ())))


def _can_notify(c) -> bool:
    return bool({"notify", "indicate"} & set(getattr(c, "properties", ())))


def pick_chars(services, prefer_carista: bool = False) -> tuple[str, str, str]:
    """Bind the serial line: known profiles first, generic fallback last.

    Returns (notify_uuid, write_uuid, profile_name). Raises ConnectionError
    if nothing usable is found (services from bleak: .uuid, .characteristics,
    characteristic .properties is a set of strings).
    """
    ordered = PROFILES if prefer_carista else tuple(p for p in PROFILES if p is not PROFILE_CARISTA) + (PROFILE_CARISTA,)
    services = list(services)
    for name, svc_u, notify_u, write_u in ordered:
        for svc in services:
            if str(svc.uuid).lower() != svc_u:
                continue
            chars = {str(c.uuid).lower(): c for c in getattr(svc, "characteristics", [])}
            nc, wc = chars.get(notify_u), chars.get(write_u)
            if nc is not None and wc is not None and _can_notify(nc) and _can_write(wc):
                return notify_u, write_u, name
    # generic fallback: first service with a writable + a notifiable characteristic
    for svc in services:
        if str(svc.uuid).lower().startswith(_SKIP_SERVICE_PREFIXES):
            continue
        wc = next((c for c in getattr(svc, "characteristics", []) if _can_write(c)), None)
        nc = next((c for c in getattr(svc, "characteristics", []) if _can_notify(c)), None)
        if wc is not None and nc is not None:
            return str(nc.uuid).lower(), str(wc.uuid).lower(), f"generic:{str(svc.uuid).lower()[:8]}"
    raise ConnectionError("no writable+notifiable BLE characteristics (not an ELM327 serial line?)")


class ElmBLE(ElmBase):
    """Synchronous BLE ELM327 driver, same surface as RawELM."""

    supports_physical_atsh = False  # conservative default; detected empirically (detect_physical_atsh)

    def __init__(self, address: str, timeout: float = 3.0, log=print, use_carista: bool = False,
                 init_car: bool = True):
        from bleak import BleakClient

        self.address = address
        self.timeout = timeout
        self.use_carista = use_carista
        self._notify_char = NOTIFY_CHAR
        self._write_char = NOTIFY_CHAR
        self.profile_name = "?"
        self._buf = bytearray()
        self._lock = threading.Lock()
        self._send_lock = threading.Lock()  # serialize transport: capture loop + dashboard endpoint share one link
        self._connected = False
        self._log = log

        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(target=self._loop.run_forever,
                                        daemon=True, name="elm-ble")
        self._thread.start()

        self._client = BleakClient(address, timeout=15.0, disconnected_callback=self._on_drop)
        last_err = None
        for attempt in range(1, 4):  # clones sometimes drop the first link
            try:
                self._run(self._connect_async())
                if self._connected:
                    break
            except Exception as e:
                last_err = e
                self._run(self._sleep_async(2.0))
        if not self._connected:
            raise ConnectionError(f"BLE connect to {address} failed: {last_err}")

        self._log(f"  BLE profile: {self.profile_name} (notify {self._notify_char[:8]}, write {self._write_char[:8]})")
        self.init(car_check=init_car)  # same contract as RawELM: initialized on construction

    async def _sleep_async(self, s: float):
        await asyncio.sleep(s)

    # ---------------- asyncio plumbing ----------------

    def _run(self, coro, wait=None):
        fut = asyncio.run_coroutine_threadsafe(coro, self._loop)
        return fut.result(wait or (self.timeout + 10))

    async def _connect_async(self):
        def on_notify(_handle, data: bytearray):
            with self._lock:
                self._buf.extend(data)

        await self._client.connect()
        self._notify_char, self._write_char, self.profile_name = pick_chars(
            self._client.services, prefer_carista=self.use_carista)
        await self._client.start_notify(self._notify_char, on_notify)
        self._connected = True

    def _on_drop(self, *_args):
        self._connected = False

    # ---------------- transport (ElmBase contract) ----------------

    def send(self, cmd: str, wait: float | None = None) -> str:
        """Write cmd, collect notifications until the '>' prompt.

        `wait` is a settle pause AFTER the write (same semantics as RawELM —
        clones need a moment after ATZ etc.), not a write timeout.
        """
        if not self._connected:
            raise ConnectionError("BLE link dropped")
        with self._send_lock:  # one writer at a time: concurrent callers corrupt the exchange
            with self._lock:
                self._buf.clear()
            self._run(self._client.write_gatt_char(self._write_char, cmd.encode() + b"\r"))
            if wait:
                time.sleep(wait)
            deadline = time.monotonic() + self.timeout
            while time.monotonic() < deadline and self._connected:
                with self._lock:
                    if PROMPT in self._buf:
                        break
                time.sleep(0.02)
            with self._lock:
                out = bytes(self._buf).decode(errors="replace").strip()
        if out.upper().startswith(cmd.upper()):  # strip echo if ATE0 failed
            out = out[len(cmd):]
        return out.strip()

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

    def detect_physical_atsh(self) -> bool | None:
        """Empirical ATSH capability test (bitmasks lie, empirical wins).

        Sends a physical-addressed 0100 (ATSH 7E0). Needs the car answering
        functionally first (ignition ON) — call after init_probe succeeded.
        Updates self.supports_physical_atsh and returns it; None = test skipped.
        """
        try:
            self.send("ATSH 7E0")
            r = self.send("0100")
            ok = bool(r) and not any(m in r.upper() for m in NEGATIVE_MARKERS)
            self.supports_physical_atsh = ok
            self._log(f"  physical ATSH 7E0+0100 -> {'works' if ok else 'NO DATA (functional-only adapter mode?)'}")
            return ok
        except Exception as e:
            self._log(f"  physical ATSH detection skipped: {e}")
            return None
        finally:
            try:
                self.send("ATSH 7DF")
            except Exception:
                pass

    def init(self, car_check: bool = True):
        """Shared gentle init, with per-AT logging (BLE latency is visible).

        car_check=False skips the "car answers 0100" probe — for adapter-only
        work (fdcheck identity) where the car may be off.
        """
        from mycar.elm import INIT_SEQUENCE
        for at, w in INIT_SEQUENCE:
            r = self.send(at, w)
            self._log(f"  elm init {at} -> {r[:40]!r}")
        if car_check:
            super().init_probe()

    def alive(self) -> bool:
        return self._connected

    def close(self):
        try:
            self._run(self._shutdown_async(), wait=3)
        except Exception:
            pass
        self._loop.call_soon_threadsafe(self._loop.stop)

    async def _shutdown_async(self):
        try:
            await self._client.stop_notify(self._notify_char)
        except Exception:
            pass
        try:
            await self._client.disconnect()
        except Exception:
            pass
