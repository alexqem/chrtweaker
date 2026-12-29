import unittest

from mycar import config, tweaks


class ProfilesAndTweaksTest(unittest.TestCase):
    def test_unknown_profile_falls_back_to_generic(self) -> None:
        key, prof = config.resolve_profile("unknown_model_xyz")
        self.assertEqual(key, "generic")
        self.assertFalse(prof["cvt_probe"])
        self.assertFalse(prof["verified"])

    def test_set_profile_warns_on_unknown_profile(self) -> None:
        prev = config.PROFILE_NAME
        try:
            with self.assertWarns(UserWarning):
                config.set_profile("2zfe")
            self.assertEqual(config.PROFILE_NAME, "generic")
        finally:
            config.set_profile(prev)

    def test_only_8nrfts_is_verified(self) -> None:
        verified = [k for k, v in config.PROFILES.items() if v["verified"]]
        self.assertEqual(verified, ["8nrfts"])

    def test_tweaks_loaded_from_shared_json(self) -> None:
        self.assertEqual(len(tweaks.TWEAKS), 17)
        abs_spec = tweaks.TWEAK_MAP["abs_inspection"]
        self.assertEqual(abs_spec.session_cmd, "1003")
        rev = tweaks.TWEAK_MAP["reverse_beep_cluster"]
        self.assertEqual(rev.ecu, "0x7C0")
        self.assertEqual(rev.read_cmd, "21AC")
        self.assertFalse(rev.verified)
        self.assertTrue(tweaks.TWEAK_MAP["auto_fold_mirrors"].verified)

    def test_cvt_221627_decode(self) -> None:
        from mycar import toyota

        self.assertIn("221627", toyota.CVT_CMDS)
        # (0x69 * 256 + 0x00) / 256 - 40 = 105 - 40 = 65.0 C
        val, cands = toyota.decode_atf("221627", [0x69, 0x00])
        self.assertEqual(val, 65.0)
        self.assertTrue(cands)

    def test_read_all_switches_states_and_unsupported(self) -> None:
        def fake_send(cmd: str) -> str:
            if cmd.startswith("ATSH"):
                return "OK"
            if cmd == "21A7":
                return "61 A7 01"
            if cmd == "21AC":
                return "7F 21 12"
            return f"61 {cmd[2:]} 00"

        res = tweaks.read_all_switches(elm_send_fn=fake_send)
        self.assertTrue(res["states"]["auto_fold_mirrors"])
        self.assertTrue(res["supported"]["auto_fold_mirrors"])
        self.assertFalse(res["supported"]["reverse_beep_cluster"])
        self.assertFalse(res["states"]["blink_hazards_lock"])

    def test_read_all_switches_sim_branch(self) -> None:
        expected_readable = sum(1 for t in tweaks.TWEAKS if t.read_cmd and t.kind in ("switch", "button"))
        res = tweaks.read_all_switches(is_sim=True)
        self.assertEqual(len(res["supported"]), expected_readable)
        self.assertEqual(expected_readable, 15)
        self.assertTrue(all(res["supported"].values()))
        self.assertTrue(res["states"]["auto_fold_mirrors"])
        self.assertIn("SIM | READ_ALL", res["logs"][0])

    def test_execute_tweak_restores_functional_header(self) -> None:
        sent: list[str] = []

        def fake_send(cmd: str) -> str:
            sent.append(cmd)
            if cmd.startswith("ATSH"):
                return "OK"
            if cmd == "1001":
                return "50 01"
            if cmd == "3BA701":
                return "7B A7"
            if cmd == "21A7":
                return "61 A7 01"
            return "NO DATA"

        res = tweaks.execute_tweak("auto_fold_mirrors", enabled=True, elm_send_fn=fake_send)
        self.assertTrue(res["ok"])
        self.assertEqual(sent[-1], "ATSH 7DF")

    def test_extended_probes_loaded_from_profiles_json(self) -> None:
        self.assertEqual(len(config.EXTENDED_PROBES), 21)
        self.assertTrue(all(not p["verified"] for p in config.EXTENDED_PROBES))

    def test_parse_ecu_ascii_22f190_and_1a8801(self) -> None:
        from mycar import toyota

        self.assertEqual(
            toyota._parse_ecu_ascii("62 F1 90 38 39 36 36 33 31 30 41", "62", "F1", "90"),
            "8966310A",
        )
        self.assertEqual(
            toyota._parse_ecu_ascii("5A 88 01 38 39 39 38 31", "5A", "88", "01"),
            "89981",
        )
        self.assertIsNone(toyota._parse_ecu_ascii(None, "62", "F1", "90"))

    def test_pids_loaded_from_shared_json_and_decoded(self) -> None:
        from mycar import sensors

        self.assertEqual(len(sensors.POLL), 16)
        self.assertEqual(len(sensors.PID_SPECS), 17)
        self.assertEqual(sensors.POLL[0], ("rpm", "0C", 2))
        self.assertEqual(sensors.COOLANT_PID, "05")
        self.assertAlmostEqual(sensors.decode("rpm", [0x0B, 0xB8]), 750.0)
        self.assertAlmostEqual(sensors.decode("coolant", [0x7E]), 86.0)
        self.assertAlmostEqual(sensors.decode("ltft", [0x6E]), -14.0625)
        self.assertAlmostEqual(sensors.decode("fuel_status", [0x02, 0x00]), 2.0)
        self.assertAlmostEqual(sensors.decode("voltage", [0x36, 0x4C]), 13.9)
        self.assertAlmostEqual(sensors.decode("cvt_temp", [0x69, 0x00]), 65.0)
        self.assertIsNone(sensors.decode("rpm", [0x0B]))


if __name__ == "__main__":
    unittest.main()
