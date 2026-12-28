"""Check the plain terminal feature in firmware, host tests and the simulator."""
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def feature_list(manifest, name):
    with open(os.path.join(ROOT, manifest), encoding="utf-8") as f:
        text = f.read()
    m = re.search(rf'^{re.escape(name)} = \[(.*?)\]', text, re.M | re.S)
    if not m:
        return []
    return re.findall(r'"([^"]+)"', m.group(1))


class Slim11FeatureTest(unittest.TestCase):
    def test_vt100_not_in_firmware_default(self):
        default = feature_list("firmware/Cargo.toml", "default")
        for feature in ("vt100", "ferrite-app/vt100", "bench-core", "bench", "bringup", "tx-bench"):
            self.assertNotIn(feature, default)

    def test_bench_commands_without_pages(self):
        manifest = "firmware/Cargo.toml"
        self.assertIn("line-cmds", feature_list(manifest, "bench-core"))
        for name in ("bench", "bringup", "tx-bench"):
            self.assertIn("bench-core", feature_list(manifest, name))
        for path in (manifest, "crates/ferrite-app/Cargo.toml", "sim/Cargo.toml"):
            with open(os.path.join(ROOT, path), encoding="utf-8") as f:
                text = f.read()
            self.assertNotIn("vt100", text)
            self.assertIn('"line-cmds"', text)
        self.assertIn("line-cmds", feature_list("crates/ferrite-app/Cargo.toml", "default"))


if __name__ == "__main__":
    unittest.main()
