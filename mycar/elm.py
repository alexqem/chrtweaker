"""Raw ELM327 driver over pyserial — no OBD libraries.

Why raw: cheap BT clones hang when libraries do aggressive init (baud probing
with \\x7F\\x7F, protocol auto-detect loops). This driver does ONE gentle init
and stays polite: echo off, spaces on (easy parsing), headers off, explicit
CAN protocol. Reads until the '>' prompt with a timeout, never probes.

Reply format with ATE0/ATS1/ATH0 on CAN 11bit:
    "41 0C 12 A7"  -> service echo 41, pid 0C, data bytes
Toyota custom PIDs (Mode 21): mycar/toyota.py — functional 7DF first, optional
physical 7E0 attempt for adapters with working ATSH.

ElmBase holds the transport-agnostic query layer shared with the BLE driver
(mycar/elm_ble.py); subclasses provide send()/close().
"""

import re
import threading
import time

try:
    import serial
except ImportError:  # BLE-only / bare Python environment (e.g. CI unit tests)
    serial = None

BAUD = 38400
PROMPT = b">"

# One gentle init, shared by both transports (cmd, settle seconds).
# ATZ needs a short reboot pause; the remaining AT commands wait for '>'
# directly and only pause briefly so cheap clones can flush their UART.
INIT_SEQUENCE = (
    ("ATZ", 1.2),
    ("ATE0", 0.3),
    ("ATL0", 0.2),
    ("ATS1", 0.2),
    ("ATH0", 0.2),
    ("ATSP6", 0.3),
)

# Replies meaning "asked, nothing useful came back"
NEGATIVE_MARKERS = (
    "UNABLE",
    "NO DATA",
    "?",
    "STOPPED",
    "CAN ERROR",
    "BUFFER FULL",
    "BUS ERROR",
    "FB ERROR",
    "DATA ERROR",
)

IGNITION_HINT = "Turn the ignition ON (two presses of START without brake)."
SEARCHING_EXTRA_TIMEOUT_S = 4.5


class ElmError(Exception):
    pass


def clean_reply(cmd: str, raw: str) -> str:
    """Normalize an ELM327 reply: drop NUL bytes, trailing '>' prompts, and command echo."""
    text = raw.replace("\x00", "").replace(">", "").strip()
    if not cmd:
        return text
    cmd_up = cmd.strip().upper()
    if text.upper().startswith(cmd_up):
        text = text[len(cmd_up):].lstrip(" \r\n")
    else:
        # Handle echo split onto its own first line with extra whitespace
        lines = text.splitlines()
        if lines and lines[0].strip().upper() == cmd_up:
            text = "\n".join(lines[1:]).strip()
    return text.strip()


def is_negative(reply: str | None) -> bool:
    """True if an ELM reply is empty or contains a known error/no-data marker."""
    if not reply or not reply.strip():
        return True
    up = reply.upper()
    return any(m in up for m in NEGATIVE_MARKERS)


class ElmBase:
    """Transport-agnostic ELM327 query layer.

    Subclasses must provide send(cmd, wait=None, timeout=None) -> str and close().
    """

    supports_physical_atsh = True  # USB/WiFi yes; BLE adapters are verified empirically

    # ---------------- query ----------------

    def query_raw(self, cmd: str, timeout: float | None = None) -> str | None:
        """Raw PID query, header already correct. Returns reply text or None."""
        try:
            r = self.send(cmd, timeout=timeout) if timeout is not None else self.send(cmd)
        except TypeError:
            r = self.send(cmd)
        if is_negative(r):
            return None
        return r

    def query_mode01(self, pid: str, n_data: int) -> list[int] | None:
        """Standard Mode 01 query (header 7DF). Returns data bytes or None."""
        r = self.query_raw(f"01{pid}")
        if r is None:
            return None
        return self._payload(r, "41", pid, n_data)

    def query_multi(self, spec: list[tuple[str, int]]) -> dict[str, list[int]] | None:
        """Several Mode-01 PIDs in one CAN request (toyota.query_multi)."""
        from mycar import toyota
        return toyota.query_multi(self, spec)

    def query_cvt_and_raw(self) -> tuple[float | None, str | None]:
        """CVT/ATF temp + raw payload hex (toyota.probe_cvt, tries 01B4/21D9/2182/221627).

        Physical 7E0 addressing is attempted too when the transport can do it
        (probe_cvt restores 7DF afterwards).
        """
        from mycar import toyota
        return toyota.probe_cvt(self, physical=self.supports_physical_atsh)

    # ---------------- init ----------------

    def _send_init_cmd(self, cmd: str, wait: float) -> str:
        """Send one AT init command with a single STOPPED retry (cheap-clone safe)."""
        r = self.send(cmd, wait)
        if "STOPPED" in r.upper():
            time.sleep(0.25)
            r = self.send(cmd, wait)
        return r

    def init(self, car_check: bool = True):
        """Gentle shared init, then confirm the CAR answers (not just adapter)."""
        log = getattr(self, "_log", None)
        for at, w in INIT_SEQUENCE:
            r = self._send_init_cmd(at, w)
            if log:
                log(f"  elm init {at} -> {r[:40]!r}")
            # Flush stubborn echo / leftover ATZ boot banner on cheap clones
            if at == "ATE0":
                r2 = self._send_init_cmd("ATE0", 0.15)
                if log and r2 != r:
                    log(f"  elm init ATE0(2) -> {r2[:40]!r}")
        if car_check:
            self.init_probe()

    def init_probe(self):
        """Confirm the CAR answers (not just the adapter)."""
        probe_timeout = max(getattr(self, "timeout", 3.0), 7.5)
        r = self.query_raw("0100", timeout=probe_timeout)
        if r is None:
            # One retry for a waking CAN bus or cheap clone returning STOPPED/SEARCHING
            time.sleep(0.3)
            r = self.query_raw("0100", timeout=probe_timeout)
        if r is None or "UNABLE" in r.upper():
            raise ElmError(
                "Adapter answers, but the car does not (0100 -> UNABLE TO CONNECT).\n"
                + IGNITION_HINT
            )

    def detect_physical_atsh(self) -> bool | None:
        """Empirical ATSH capability test (bitmasks and 'OK' acks lie).

        Step 1 (stub detector): set TX header to 7E8 (the ECM's own response ID;
        no ECU listens for requests on 7E8) and send 0100. Cheap ELM327 clones
        ack ATSH with fake OK and still broadcast on 7DF, so the car answers
        '41 00 ...' — proving ATSH is a stub in 2 commands and sparing the clone
        from dozens of futile physical ECU probes.

        Step 2 (real target check): verify physical addressing works on either
        standard ECM (7E0+0100) or Toyota TNGA body/cluster ECUs (7C0/7C4+1001,
        needed on NGX10 where the gateway blocks physical 7E0).
        """
        log = getattr(self, "_log", print)
        try:
            # 1) Fake-ATSH stub check: 7E8 must NOT get a Mode-01 response
            self.send("ATSH 7E8")
            r_stub = self.send("0100")
            stub_compact = re.sub(r"[^0-9A-F]", "", r_stub.upper())
            if "4100" in stub_compact and not is_negative(r_stub):
                self.supports_physical_atsh = False
                log("  physical ATSH stub detected (ATSH 7E8+0100 answered via 7DF broadcast -> clone functional-only)")
                return False

            # 2) Standard CAN ECM physical check (7E0)
            self.send("ATSH 7E0")
            r_7e0 = self.send("0100")
            if not is_negative(r_7e0) and "41" in r_7e0.upper():
                self.supports_physical_atsh = True
                log("  physical ATSH 7E0+0100 -> works")
                return True

            # 3) Toyota TNGA gateway fallback (NGX10 blocks 7E0, answers 7C0 Meter / 7C4 HVAC)
            for hdr in ("7C0", "7C4"):
                self.send(f"ATSH {hdr}")
                r_sess = self.send("1001")
                compact = re.sub(r"[^0-9A-F]", "", r_sess.upper())
                if not is_negative(r_sess) and compact.startswith("50"):
                    self.supports_physical_atsh = True
                    log(f"  physical ATSH {hdr}+1001 -> works (TNGA gateway)")
                    return True

            self.supports_physical_atsh = False
            log("  physical ATSH 7E0/7C0/7C4 -> NO DATA (functional-only)")
            return False
        except Exception as e:
            log(f"  physical ATSH detection skipped: {e}")
            return None
        finally:
            try:
                self.send("ATSH 7DF")
            except Exception:
                pass

    # ---------------- parsing ----------------

    @staticmethod
    def _payload(reply: str, service: str, pid: str, n_data: int) -> list[int] | None:
        """Extract the data bytes from a reply like '41 0C 12 A7' (multi-line & compact ok)."""
        svc_u = service.upper()
        pid_u = pid.upper()
        for line in reply.splitlines():
            tokens = line.strip().upper().split()
            # allow BUS INIT / SEARCHING prefixes before the response
            while tokens and not re.fullmatch(r"[0-9A-F]{2}", tokens[0]):
                # Compact ATS0 line (e.g. '410C12A7') — split into 2-char hex pairs
                if len(tokens) == 1 and len(tokens[0]) >= 4 + 2 * n_data and len(tokens[0]) % 2 == 0 and re.fullmatch(r"[0-9A-F]+", tokens[0]):
                    tok = tokens[0]
                    tokens = [tok[i:i + 2] for i in range(0, len(tok), 2)]
                    break
                tokens.pop(0)
            if len(tokens) < 2 + n_data:
                continue
            if tokens[0] == svc_u and tokens[1] == pid_u:
                return [int(t, 16) for t in tokens[2:2 + n_data]]
        return None


class RawELM(ElmBase):
    """Minimal serial/TCP ELM327 driver. One instance = one capture session."""

    def __init__(self, port: str, baud: int = BAUD, timeout: float = 4.0, init_car: bool = True, log=None):
        self._lock = threading.RLock()  # reentrant: capture thread, dashboard probes, and close()
        self._log = log
        if serial is None:
            raise ElmError("pyserial is not installed — install pyserial for USB/WiFi serial transports")
        try:
            self.s = serial.Serial(port, baud, timeout=0.25, write_timeout=3.0)
        except serial.SerialException as e:
            raise ElmError(f"cannot open {port}: {e}") from e
        self.timeout = timeout
        try:
            self.init(car_check=init_car)
        except Exception:
            self.close()
            raise

    # ---------------- low level ----------------

    def _read_until_prompt(self, timeout: float) -> str:
        deadline = time.monotonic() + timeout
        extended = False
        buf = b""
        while time.monotonic() < deadline:
            chunk = self.s.read(256)
            if chunk:
                buf += chunk
                if PROMPT in buf:
                    break
            elif not extended and b"SEARCHING" in buf.upper():
                deadline = time.monotonic() + SEARCHING_EXTRA_TIMEOUT_S
                extended = True
        return buf.replace(b"\x00", b"").decode(errors="replace").strip()

    def send(self, cmd: str, wait: float | None = None, timeout: float | None = None) -> str:
        """Send an AT command or PID request; return cleaned reply text."""
        eff_timeout = self.timeout if timeout is None else timeout
        with self._lock:
            self.s.reset_input_buffer()
            self.s.write(cmd.encode("ascii") + b"\r")
            self.s.flush()
            if wait:
                time.sleep(wait)  # give cheap clones a moment (BT/UART latency)
            reply = self._read_until_prompt(eff_timeout)
        return clean_reply(cmd, reply)

    def alive(self) -> bool:
        return bool(getattr(self, "s", None) and self.s.is_open)

    def close(self):
        try:
            with self._lock:
                if getattr(self, "s", None) and self.s.is_open:
                    try:
                        self.s.write(b"ATZ\r")  # clean reset: adapter forgets the session
                        self.s.flush()
                    except Exception:
                        pass
                    self.s.close()
        except Exception:
            pass


# ---------------- decoders (SAE J1979) ----------------
# Toyota Mode-21 decoders live in mycar/toyota.py (Car Scanner catalog).
