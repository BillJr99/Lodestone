"""The TX stack analyzer fails the gate on any call cycle, so info.rs's thousands-comma helper must not call itself."""
import re
import unittest
from pathlib import Path

SRC = Path(__file__).resolve().parents[2] / "crates/ferrite-app/src/screens/info.rs"


class GroupedHasNoRecursion(unittest.TestCase):
    def test_grouped_does_not_call_itself(self):
        text = SRC.read_text(encoding="utf-8")
        m = re.search(r"fn grouped\([^)]*\)\s*\{(.*?)\n\}\n", text, re.S)
        self.assertIsNotNone(m, "fn grouped not found")
        self.assertNotRegex(m.group(1), r"\bgrouped\s*\(", "grouped recurses: the stack analyzer reports it as a cycle")


if __name__ == "__main__":
    unittest.main()
