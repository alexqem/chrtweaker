"""BLE ELM327 driver (bleak) — compatible with cheap ELM327 clones and vLinker FD+.

Profile selection, scoring, and 17-byte chunking live in `mycar.ble_profiles`
(re-exported here for backwards compatibility). This module only handles the
bleak asyncio transport, live AT-probe binding, and thread-safe `send()`.
"""

from __future__ import annotations

import asyncio
import threading
import time

from mycar.ble_profiles import (  # noqa: F401 (re-export public profile API)
    ADAPTER_NAME_KEYWORDS,
    DEVINFO_CHARS,
    DEVINFO_SERVICE,
    MAX_BLE_WRITE_CHUNK,
    NOTIFY_CHAR,
    PROFILES,
    PROFILE_CARISTA,
    PROFILE_CLONE,
    PROFILE_CLONE_DUAL,
    PROFILE_CLONE_SPLIT,
    PROFILE_HM10,
    PROFILE_NORDIC,
    PROFILE_VGATE,
    TARGET_UUID_FRAGMENTS,
    WRITE_CHAR,
    WRITE_NOTIFY_CHAR,
    _u16,
    candidate_chars,
    chunk_payload,
    is_elm_probe_reply as _is_elm_probe_reply,
    pick_chars,
    score_ble_advertisement,
)
from mycar.elm import (
    ElmBase,
    ElmError,  # noqa: F401 (re-export for connection.py)
    NEGATIVE_MARKERS,  # noqa: F401
    PROMPT,
    SEARCHING_EXTRA_TIMEOUT_S,
    clean_reply,
)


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
        self._send_lock = threading.Lock()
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
            for attempt in range(1, attempts + 1):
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
            self.init(car_check=init_car)
        except Exception:
            self.close()
            raise

    async def _sleep_async(self, s: float):
        await asyncio.sleep(s)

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
                    break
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

        if len(cands) == 1 and len(cands[0][3]) == 1:
            notify_u, write_u, prof_name, write_modes = cands[0]
            await self._client.start_notify(notify_u, on_notify)
            self._notify_char, self._write_char = notify_u, write_u
            self._write_response, self.profile_name = write_modes[0], prof_name
            self._connected = True
            return

        for notify_u, write_u, prof_name, write_modes in cands:
            try:
                winning_resp = await self._probe_candidate_async(notify_u, write_u, write_modes, on_notify)
            except Exception:
                continue
            if winning_resp is not None:
                self._notify_char, self._write_char = notify_u, write_u
                self._write_response, self.profile_name = winning_resp, prof_name
                self._connected = True
                return

        notify_u, write_u, prof_name, write_modes = cands[0]
        await self._client.start_notify(notify_u, on_notify)
        self._notify_char, self._write_char = notify_u, write_u
        self._write_response = write_modes[0] if write_modes else None
        self.profile_name = prof_name
        self._connected = True

    def _on_drop(self, *_args):
        self._connected = False

    def send(self, cmd: str, wait: float | None = None, timeout: float | None = None) -> str:
        """Write cmd (chunked to <=17B), collect notifications until the '>' prompt."""
        eff_timeout = self.timeout if timeout is None else timeout
        with self._send_lock:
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
