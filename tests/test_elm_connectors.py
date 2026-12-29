import asyncio
import threading
import unittest
from types import SimpleNamespace

from mycar.elm import ElmBase, RawELM, clean_reply, is_negative
from mycar.elm_ble import (
    ElmBLE,
    MAX_BLE_WRITE_CHUNK,
    PROFILE_CARISTA,
    PROFILE_CLONE_DUAL,
    PROFILE_CLONE_SPLIT,
    PROFILE_HM10,
    PROFILE_NORDIC,
    PROFILE_VGATE,
    _u16,
    candidate_chars,
    chunk_payload,
    pick_chars,
    score_ble_advertisement,
)


def _char(uuid: str, props: set[str]):
    return SimpleNamespace(uuid=uuid, properties=props)


def _svc(uuid: str, chars):
    return SimpleNamespace(uuid=uuid, characteristics=chars)


class FakeElmTransport(ElmBase):
    def __init__(self, responder):
        self._responder = responder
        self.sent: list[str] = []
        self._log = lambda _msg: None
        self.timeout = 1.0

    def send(self, cmd: str, wait=None, timeout=None) -> str:
        self.sent.append(cmd)
        return self._responder(cmd)

    def close(self):
        pass


class ElmConnectorsTest(unittest.TestCase):
    def test_cheap_clone_single_fff1_dual_role_beats_decoy_service(self) -> None:
        # Old cheap ELM327 clone: FFF0 has ONLY FFF1 (notify+write), no FFF2.
        # Even if a vendor/battery service appears earlier, clone-fff0-dual must win.
        services = [
            _svc(_u16("180f"), [_char(_u16("2a19"), {"notify", "write"})]),
            _svc(_u16("ae00"), [_char(_u16("ae01"), {"notify", "write"})]),
            _svc(_u16("fff0"), [_char(_u16("fff1"), {"notify", "write", "write-without-response"})]),
        ]
        notify_u, write_u, profile = pick_chars(services)
        self.assertEqual(profile, "clone-fff0-dual")
        self.assertEqual(notify_u, PROFILE_CLONE_DUAL[2])
        self.assertEqual(write_u, PROFILE_CLONE_DUAL[3])

    def test_cheap_clone_with_both_fff1_and_fff2_lists_both_candidates(self) -> None:
        # Clones that expose both FFF1 (notify+write) and FFF2 (write) get BOTH
        # candidates so live probing can fall back from a dead FFF2 to FFF1.
        services = [
            _svc(
                _u16("fff0"),
                [
                    _char(_u16("fff1"), {"notify", "write-without-response"}),
                    _char(_u16("fff2"), {"write-without-response"}),
                ],
            )
        ]
        cands = candidate_chars(services)
        profiles = [c[2] for c in cands]
        self.assertEqual(profiles[:2], ["clone-fff0", "clone-fff0-dual"])

    def test_live_probe_falls_back_from_dead_fff2_to_live_fff1(self) -> None:
        # Simulate a cheap clone where FFF2 accepts GATT writes silently while FFF1 answers ATZ/ATI.
        fff1 = PROFILE_CLONE_DUAL[2]
        fff2 = PROFILE_CLONE_SPLIT[3]
        services = [
            _svc(
                _u16("fff0"),
                [
                    _char(fff1, {"notify", "write-without-response"}),
                    _char(fff2, {"write-without-response"}),
                ],
            )
        ]

        class FakeBleakClient:
            def __init__(self):
                self.services = services
                self._cb = None

            async def connect(self):
                return True

            async def start_notify(self, _uuid, cb):
                self._cb = cb

            async def stop_notify(self, _uuid):
                self._cb = None

            async def write_gatt_char(self, uuid, data, response=None):
                # Only FFF1 is wired to the ELM UART; FFF2 is dead!
                if uuid == fff1 and self._cb is not None:
                    self._cb(0, bytearray(b"\x00ELM327 v1.5\r\r>"))

        # Instantiate ElmBLE without running __init__ (no real BLE hardware)
        ble = ElmBLE.__new__(ElmBLE)
        ble.use_carista = False
        ble._buf = bytearray()
        ble._lock = threading.Lock()
        ble._send_lock = threading.Lock()
        ble._connected = False
        ble._client = FakeBleakClient()

        asyncio.run(ble._connect_async())
        self.assertTrue(ble._connected)
        self.assertEqual(ble.profile_name, "clone-fff0-dual")
        self.assertEqual(ble._notify_char, fff1)
        self.assertEqual(ble._write_char, fff1)
        self.assertEqual(ble._write_response, False)

    def test_vlinker_fd_and_hm10_and_nordic_profiles(self) -> None:
        vlinker_svcs = [
            _svc(_u16("180a"), [_char(_u16("2a24"), {"read"})]),
            _svc(_u16("18f0"), [_char(_u16("2af0"), {"notify"}), _char(_u16("2af1"), {"write"})]),
            _svc(PROFILE_CARISTA[1], [_char(PROFILE_CARISTA[2], {"notify", "write"})]),
        ]
        self.assertEqual(pick_chars(vlinker_svcs)[2], "vgate-18f0")
        self.assertEqual(pick_chars(vlinker_svcs, prefer_carista=True)[2], "vgate-carista")

        hm10_svcs = [_svc(_u16("ffe0"), [_char(_u16("ffe1"), {"notify", "write-without-response"})])]
        self.assertEqual(pick_chars(hm10_svcs)[2], "clone-ffe0")

        nordic_svcs = [
            _svc(
                PROFILE_NORDIC[1],
                [
                    _char(PROFILE_NORDIC[2], {"notify"}),
                    _char(PROFILE_NORDIC[3], {"write"}),
                ],
            )
        ]
        self.assertEqual(pick_chars(nordic_svcs)[2], "nordic-uart")

    def test_scan_ble_scoring_handles_nameless_uuids_and_uuidless_clones(self) -> None:
        self.assertEqual(score_ble_advertisement("OBDII", [_u16("fff0")]), 3)
        self.assertEqual(score_ble_advertisement("OBDII", []), 2)
        self.assertEqual(score_ble_advertisement("IOS-Vlink", [_u16("18f0")]), 3)
        self.assertEqual(score_ble_advertisement("JDY-08", []), 2)
        self.assertEqual(score_ble_advertisement("Funcl AI", [_u16("fff0")]), 1)
        self.assertEqual(score_ble_advertisement("Car Audio", []), 0)
        self.assertGreater(
            score_ble_advertisement("OBDII", []),
            score_ble_advertisement("Funcl AI", [_u16("fff0")]),
        )

    def test_chunk_payload_splits_at_17_bytes(self) -> None:
        short = b"010C\r"
        self.assertEqual(chunk_payload(short), [short])

        long_cmd = b"010C0D055C0F3310040607\r"
        chunks = chunk_payload(long_cmd)
        self.assertEqual(b"".join(chunks), long_cmd)
        self.assertTrue(all(len(c) <= MAX_BLE_WRITE_CHUNK for c in chunks))
        self.assertEqual(len(chunks), 2)

    def test_clean_reply_and_negative_markers_and_compact_payload(self) -> None:
        self.assertEqual(clean_reply("0105", "\x000105\r\n41 05 7E\r\r>"), "41 05 7E")
        self.assertTrue(is_negative("BUFFER FULL"))
        self.assertTrue(is_negative("STOPPED"))
        self.assertFalse(is_negative("41 05 7E"))
        # Compact ATS0 reply fallback
        self.assertEqual(ElmBase._payload("41057E", "41", "05", 1), [0x7E])
        self.assertEqual(ElmBase._payload("SEARCHING...\n41 0C 0B B8", "41", "0C", 2), [0x0B, 0xB8])

    def test_detect_physical_atsh_catches_cheap_clone_stub(self) -> None:
        # Cheap clone ignores ATSH 7E8 and still broadcasts 7DF -> 41 00 comes back!
        def clone_responder(cmd: str) -> str:
            if cmd.startswith("ATSH"):
                return "OK"
            if cmd == "0100":
                return "41 00 BE 3E A8 13"
            return "NO DATA"

        conn = FakeElmTransport(clone_responder)
        self.assertFalse(conn.detect_physical_atsh())
        self.assertFalse(conn.supports_physical_atsh)
        self.assertEqual(conn.sent[-1], "ATSH 7DF")
        # Must stop right after stub check without probing 7E0/7C0
        self.assertEqual(conn.sent, ["ATSH 7E8", "0100", "ATSH 7DF"])

    def test_detect_physical_atsh_recognizes_tnga_vlinker_via_7c0(self) -> None:
        # vLinker FD+ on Toyota NGX10: 7E8 -> NO DATA, 7E0 -> NO DATA (gateway), 7C0+1001 -> 50 01!
        hdr = {"v": "7DF"}

        def vlinker_ngx10(cmd: str) -> str:
            if cmd.startswith("ATSH "):
                hdr["v"] = cmd.split()[1]
                return "OK"
            if hdr["v"] == "7C0" and cmd == "1001":
                return "50 01"
            return "NO DATA"

        conn = FakeElmTransport(vlinker_ngx10)
        self.assertTrue(conn.detect_physical_atsh())
        self.assertTrue(conn.supports_physical_atsh)
        self.assertEqual(conn.sent[-1], "ATSH 7DF")

    def test_raw_elm_close_does_not_deadlock(self) -> None:
        class FakeSerial:
            def __init__(self):
                self.is_open = True
                self.written: list[bytes] = []

            def write(self, data: bytes):
                self.written.append(data)

            def flush(self):
                pass

            def close(self):
                self.is_open = False

        elm = RawELM.__new__(RawELM)
        elm._lock = threading.RLock()
        elm.s = FakeSerial()
        elm.close()
        self.assertFalse(elm.alive())
        self.assertEqual(elm.s.written, [b"ATZ\r"])


if __name__ == "__main__":
    unittest.main()
