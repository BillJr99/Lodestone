"""tools/slowcheck.py tells apart local symbols that share a name (machine outliner, Dec 17, 2026)."""

import importlib.util
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("slowcheck", ROOT / "tools" / "slowcheck.py")
slowcheck = importlib.util.module_from_spec(spec)
spec.loader.exec_module(slowcheck)

LISTING = """
08026658 <OUTLINED_FUNCTION_341>:
 8026658:\tb.w\t80aae84 <ferrite_app::screens::shared::Mix::b>

08029568 <OUTLINED_FUNCTION_341>:
 8029568:\tbx\tlr

080aae84 <ferrite_app::screens::shared::Mix::b>:
 80aae84:\tbx\tlr
"""


class IdentityTest(unittest.TestCase):
    def test_a_repeated_local_name_gets_its_address(self) -> None:
        ident = slowcheck.identities(LISTING)
        self.assertEqual(ident[0x08026658], "OUTLINED_FUNCTION_341@08026658")
        self.assertEqual(ident[0x08029568], "OUTLINED_FUNCTION_341@08029568")

    def test_a_unique_name_stays_as_it_is(self) -> None:
        self.assertEqual(slowcheck.identities(LISTING)[0x080AAE84], "ferrite_app::screens::shared::Mix::b")


if __name__ == "__main__":
    unittest.main()
