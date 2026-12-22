"""lode-slim-11: vt100 is off in the firmware default, on in bench/bringup,
and the simulator enables it. Parses the Cargo feature lists directly so
the claim in README/CHANGES cannot drift from the manifests."""
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def feature_list(manifest, name):
    text = open(os.path.join(ROOT, manifest), encoding="utf-8").read()
    m = re.search(rf'^{re.escape(name)} = \[(.*?)\]', text, re.M | re.S)
    if not m:
        return []
    return re.findall(r'"([^"]+)"', m.group(1))


class Slim11FeatureTest(unittest.TestCase):
    def test_vt100_not_in_firmware_default(self):
        default = feature_list("firmware/Cargo.toml", "default")
        for feature in ("vt100", "ferrite-app/vt100", "bench-core", "bench", "bringup", "tx-bench"):
            self.assertNotIn(feature, default)

    def test_vt100_in_firmware_bench(self):
        manifest = "firmware/Cargo.toml"
        self.assertIn("ferrite-app/vt100", feature_list(manifest, "bench-core"))
        for name in ("bench", "bringup"):
            features = feature_list(manifest, name)
            self.assertIn("bench-core", features)
            self.assertNotIn("ferrite-app/vt100", features)
        # tx-bench has the bench commands; its slim-image feature leaves the pages out of that one image.
        self.assertIn("bench-core", feature_list(manifest, "tx-bench"))
        self.assertIn("ferrite-app/slim-image", feature_list(manifest, "tx-bench"))

    def test_ferrite_app_default_keeps_vt100_for_host_tests(self):
        self.assertIn("vt100", feature_list("crates/ferrite-app/Cargo.toml", "default"))
        self.assertIn("line-cmds", feature_list("crates/ferrite-app/Cargo.toml", "default"))

    def test_simulator_enables_vt100(self):
        text = open(os.path.join(ROOT, "sim/Cargo.toml"), encoding="utf-8").read()
        self.assertIn('"vt100"', text)


if __name__ == "__main__":
    unittest.main()
