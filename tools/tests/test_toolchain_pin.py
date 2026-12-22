"""Verify the pinned Rust nightly toolchain and docs stay in sync (Ferrite 0.9.13 s11)."""

import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EXPECTED_CHANNEL = "nightly-2026-12-05"


class ToolchainPinTest(unittest.TestCase):
    def test_rust_toolchain_pins_expected_nightly(self) -> None:
        data = tomllib.loads((ROOT / "rust-toolchain.toml").read_text(encoding="utf-8"))
        tc = data["toolchain"]
        self.assertEqual(tc["channel"], EXPECTED_CHANNEL)
        self.assertIn("rust-src", tc["components"])
        self.assertIn("clippy", tc["components"])
        self.assertIn("thumbv7em-none-eabihf", tc["targets"])

    def test_readme_and_upstream_match_pinned_nightly(self) -> None:
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        upstream = (ROOT / "UPSTREAM.md").read_text(encoding="utf-8")
        self.assertIn(EXPECTED_CHANNEL, readme)
        self.assertIn(EXPECTED_CHANNEL, upstream)


if __name__ == "__main__":
    unittest.main()
