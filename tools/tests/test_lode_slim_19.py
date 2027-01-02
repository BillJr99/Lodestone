#!/usr/bin/env python3
"""lode-slim-19: the radio drops the packs, Nearby bank and local zone screens.

Row 1.2 (SIZE-MAP.md): the radio keeps only the channel write guard. So the
screen-list test has two halves, and both must hold after the removal:

  * the removed rows are gone -- the packs and local zone menu rows, the
    Nearby bank row and its view, and the modules behind them;
  * the write guard still holds -- the ownership descriptor, the managed flag
    and the store's protection checks all stay (the reserve path itself goes:
    the bank screen was its only caller).

Before the removal the first half fails (the rows and modules are still
there); the second half already passes.
"""
import os
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def exists(rel):
    return os.path.exists(os.path.join(ROOT, rel))


def lines_with(text, token):
    """The numbered lines holding `token`, so a failure names the row and stays short."""
    return [(i + 1, l.strip()) for i, l in enumerate(text.splitlines()) if token in l]


def assert_absent(testcase, text, token, where):
    testcase.assertEqual(lines_with(text, token), [], f"{where} still has {token!r}")


APP = "crates/ferrite-app/src"
STORE = "crates/ferrite-store/src"


class RemovedScreensTest(unittest.TestCase):
    def test_packs_module_and_menu_row_are_gone(self):
        self.assertFalse(exists(f"{APP}/packs.rs"), "the packs table module is still there")
        self.assertFalse(exists(f"{APP}/screens/packs.rs"), "the packs screen module is still there")
        nav = read(f"{APP}/screens/nav.rs")
        assert_absent(self, nav, "Dest::Packs", "nav.rs")
        groups = read(f"{APP}/screens/groups.rs")
        assert_absent(self, groups, "Channel packs", "groups.rs")

    def test_local_zone_module_and_menu_row_are_gone(self):
        self.assertFalse(exists(f"{APP}/local.rs"), "the local zone module is still there")
        groups = read(f"{APP}/screens/groups.rs")
        assert_absent(self, groups, "Local zone", "groups.rs")
        lib = read(f"{APP}/lib.rs")
        assert_absent(self, lib, "crate::local::", "lib.rs")

    def test_nearby_bank_screen_path_is_gone(self):
        groups = read(f"{APP}/screens/groups.rs")
        assert_absent(self, groups, "Nearby bank", "groups.rs")
        browse = read(f"{APP}/screens/browse.rs")
        # Only the bank goes: `V_NEARBY`/`nearby_view` are the GPS-distance channel list (CHAN-15), not the bank.
        for token in ("V_MANAGED", "open_managed"):
            assert_absent(self, browse, token, "browse.rs")
        zones = read(f"{APP}/screens/zones.rs")
        # CHAN-29's Nearby row (nearest channel by position) stays; the local zone and its preview go.
        self.assertTrue("fn on_nearby" in zones, "the CHAN-29 Nearby row is gone")
        for token in ("preview_local", "LOCAL"):
            assert_absent(self, zones, token, "zones.rs")


class WriteGuardTest(unittest.TestCase):
    def test_ownership_descriptor_and_managed_flag_stay(self):
        app_nearby = read(f"{APP}/nearby.rs")
        for token in ("FLAG_MANAGED", "NearbyOwnership", "fn protects"):
            self.assertTrue(token in app_nearby, f"the write guard lost {token}")
        store_nearby = read(f"{STORE}/nearby.rs")
        self.assertTrue("fn ownership" in store_nearby, "the store's ownership reader is gone")

    def test_store_protections_and_tuned_exclusion_stay(self):
        store = read(f"{STORE}/store.rs")
        for token in ("nearby_protects(", "fn nearby_ownership", "fn nearby_apply"):
            self.assertTrue(token in store, f"the store's write guard lost {token}")
        chan = read(f"{APP}/chan.rs")
        self.assertTrue("fn nearby_protects" in chan, "the channel-store guard hook is gone")
        self.assertTrue("FLAG_MANAGED" in store, "the store no longer marks managed channels")
        lib = read(f"{APP}/lib.rs")
        self.assertTrue("fn nearby_index_free" in lib, "the App's managed-slot check is gone")
        self.assertTrue("fn managed_tuned" in lib, "the App's key-up exclusion is gone")


class SettingsLayoutTest(unittest.TestCase):
    def test_removed_local_setting_keeps_its_byte(self):
        persist = read(f"{APP}/persist.rs")
        self.assertTrue("aprs_share, spare_local, sat_min_el" in persist, "the saved settings lost the Local zone's spare byte")
        store = read(f"{STORE}/settings.rs")
        # 630 less the two RAD950 offset bytes lode-slim-22 removed from the end of the slots, after every other field;
        # S6 adds speaker gain, S7 adds one byte shared by five audio settings, M15 row 95 adds the ppm correction,
        # and SCAN-30 adds Dual scan after it (the flag byte was full).
        self.assertTrue("pub const SAVE_LEN: usize = 632;" in store, "the save length changed, shifting older records")


if __name__ == "__main__":
    unittest.main()
