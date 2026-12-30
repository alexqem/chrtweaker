"""Guards for i18n dictionary parity, web static bundle integrity, and <=450 LOC ceiling."""

import json
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MAX_LOC = 450


def _collect_keys(obj, prefix=""):
    keys = set()
    if isinstance(obj, dict):
        for k, v in obj.items():
            full = f"{prefix}.{k}" if prefix else k
            keys.add(full)
            keys |= _collect_keys(v, full)
    return keys


class TestI18nAndBundles(unittest.TestCase):
    def test_web_i18n_dictionary_parity(self):
        i18n_path = ROOT / "mycar" / "web" / "i18n.json"
        self.assertTrue(i18n_path.exists(), "mycar/web/i18n.json missing")
        data = json.loads(i18n_path.read_text(encoding="utf-8"))
        self.assertEqual(set(data.keys()), {"ru", "en", "ja"})
        ru_keys = _collect_keys(data["ru"])
        for lang in ("en", "ja"):
            self.assertEqual(ru_keys, _collect_keys(data[lang]), f"Key mismatch in web i18n '{lang}'")
            self.assertEqual(len(data["ru"]["stats"]), len(data[lang]["stats"]))
            self.assertEqual(len(data["ru"]["charts"]), len(data[lang]["charts"]))

    def test_web_static_assets_exist_and_referenced(self):
        html = (ROOT / "mycar" / "dashboard.html").read_text(encoding="utf-8")
        for asset in ("dashboard.css", "dashboard.js", "tweaks_hud.js"):
            self.assertIn(f"/static/{asset}", html)
            self.assertTrue((ROOT / "mycar" / "web" / asset).exists(), f"Missing mycar/web/{asset}")
        self.assertIn("__NORMS_JSON__", html)
        self.assertIn("__I18N_JSON__", html)
        self.assertIn("__PROFILE_LABEL__", html)

    def test_android_strings_parity_and_formatters(self):
        res = ROOT / "android" / "app" / "src" / "main" / "res"
        langs = {
            "ru": res / "values" / "strings.xml",
            "en": res / "values-en" / "strings.xml",
            "ja": res / "values-ja" / "strings.xml",
        }
        parsed = {}
        for code, path in langs.items():
            root = ET.parse(path).getroot()
            parsed[code] = {el.attrib["name"]: (el.text or "") for el in root.findall("string")}
        fmt_re = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%]")
        for lang in ("en", "ja"):
            self.assertEqual(set(parsed["ru"]), set(parsed[lang]), f"strings.xml key mismatch for {lang}")
            for key, ru_val in parsed["ru"].items():
                self.assertEqual(
                    fmt_re.findall(ru_val),
                    fmt_re.findall(parsed[lang][key]),
                    f"Format specifier mismatch on '{key}' ({lang})",
                )

    def test_source_files_respect_max_loc_ceiling(self):
        roots = [ROOT / "mycar", ROOT / "tests", ROOT / "android" / "app" / "src"]
        exts = {".py", ".kt", ".html", ".js", ".css"}
        oversized = []
        for base in roots:
            for path in base.rglob("*"):
                if path.is_file() and path.suffix in exts:
                    lines = len(path.read_text(encoding="utf-8").splitlines())
                    if lines > MAX_LOC:
                        oversized.append(f"{path.relative_to(ROOT)} ({lines} lines)")
        self.assertEqual(oversized, [], f"Files exceeding {MAX_LOC} LOC: {oversized}")


if __name__ == "__main__":
    unittest.main()
