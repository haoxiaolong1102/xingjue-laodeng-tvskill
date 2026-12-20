import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location(
    "bridge_build", Path(__file__).resolve().parents[1] / "tools/libretv-bridge/build.py")
bridge = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(bridge)


class PrivateSourceConfiguration(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "sources.json"

    def load(self, config):
        self.path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        return bridge.load_sources(self.path)

    def test_default_contains_no_sources(self):
        self.assertEqual(bridge.load_sources(None), {"sources": []})

    def test_private_utf8_and_stable_key_survive(self):
        source = {"name": "自有片库", "url": "https://video.example.com:8443/api.php/provide/vod/",
                  "enabled": True, "isAdult": False, "marcoKey": "old-source_1"}
        self.assertEqual(self.load({"sources": [source]}), {"sources": [source]})

    def test_invalid_shapes_are_rejected(self):
        for config in ([], {}, {"sources": {}}, {"sources": [None]}, {"sources": [{}]}):
            with self.subTest(config=config), self.assertRaises(ValueError):
                self.load(config)

    def test_url_validation_does_not_echo_credentials(self):
        for url in ("http://video.example.com/vod", "https://person:private-secret@video.example.com/vod",
                    "https://video.example.com:0/vod", "https://video.example.com:65536/vod",
                    "https://video.example.com/vod#fragment", "https://video.example.com/space here",
                    "file:///tmp/config", "https://[invalid/vod"):
            with self.subTest(url=url), self.assertRaises(ValueError) as caught:
                self.load({"sources": [{"name": "fixture", "url": url}]})
            self.assertNotIn("private-secret", str(caught.exception))

    def test_boolean_flags_are_not_strings_or_numbers(self):
        for value in ("false", 1, None):
            for field in ("enabled", "isAdult"):
                with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                    self.load({"sources": [{"name": "fixture", "url": "https://video.example.com/vod", field: value}]})

    def test_keys_are_stable_simple_ids(self):
        for key in ("", "line\nbreak", "a" * 121, 1):
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.load({"sources": [{"name": "fixture", "url": "https://video.example.com/vod", "marcoKey": key}]})

    def test_source_count_is_bounded(self):
        with self.assertRaises(ValueError):
            self.load({"sources": [{"name": "fixture", "url": "https://video.example.com/vod"}] * 9})

    def test_oversized_or_invalid_json_is_rejected(self):
        for text in ("x" * (512 * 1024 + 1), "{not-json"):
            self.path.write_text(text)
            with self.assertRaises(ValueError):
                bridge.load_sources(self.path)


if __name__ == "__main__":
    unittest.main()
