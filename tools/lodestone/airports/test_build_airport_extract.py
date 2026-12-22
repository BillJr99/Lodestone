#!/usr/bin/env python3
"""Tests for build-airport-extract.py. No network and no git checkout needed.

Run: python3 -m unittest tools/lodestone/airports/test_build_airport_extract.py
"""
import csv
import importlib.util
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("build_airport_extract", HERE / "build-airport-extract.py")
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)

PIN = "21987acd95a115b5eed0238bf2a7efc07dbfd767"

AIRPORT_COLUMNS = [
    "id", "ident", "type", "name", "latitude_deg", "longitude_deg", "elevation_ft",
    "continent", "iso_country", "iso_region", "municipality", "scheduled_service",
    "icao_code", "iata_code", "gps_code", "local_code", "home_link", "wikipedia_link",
    "keywords",
]
FREQ_COLUMNS = ["id", "airport_ref", "airport_ident", "type", "description", "frequency_mhz"]


def airport(ident, name="Test Field", lat=40.0, lon=-75.0, kind="small_airport", country="US"):
    return {
        "ident": ident, "type": kind, "name": name, "latitude_deg": str(lat),
        "longitude_deg": str(lon), "iso_country": country,
    }


def freq(ident, kind, mhz, description="ignored prose"):
    return {"airport_ident": ident, "type": kind, "frequency_mhz": str(mhz), "description": description}


class Fixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def write_csv(self, name, columns, rows):
        path = self.dir / name
        with open(path, "w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=columns)
            writer.writeheader()
            for row in rows:
                writer.writerow({key: row.get(key, "") for key in columns})
        return path

    def build(self, airports, freqs):
        self.write_csv("airports.csv", AIRPORT_COLUMNS, airports)
        path = self.write_csv("airport-frequencies.csv", FREQ_COLUMNS, freqs)
        for row in airports:
            self.assertIn(row["iso_country"], ("US", "CA"))
        table = MOD.read_us_airports(self.dir / "airports.csv")
        return MOD.build(table, path)


class FilterTests(Fixture):
    def kinds(self, freqs):
        histogram, records = self.build([airport("KAAA")], freqs)
        return [record[5] for record in records]

    def test_keeps_exact_types_case_insensitive(self):
        rows = [
            freq("KAAA", "UNIC", 122.7),
            freq("KAAA", "unic", 122.75),
            freq("KAAA", "A/D", 119.1),
            freq("KAAA", "APP", 120.2),
            freq("KAAA", "app/dep", 121.3),
            freq("KAAA", "CTAF", 122.8),
            freq("KAAA", "Ctaf/Unicom", 122.9),
        ]
        # Records come back sorted by frequency, then ident, then kind index.
        self.assertEqual(
            self.kinds(rows),
            ["A/D", "APP", "APP/DEP", "UNIC", "UNIC", "CTAF", "CTAF/UNICOM"],
        )

    def test_keeps_awos_asos_and_variants(self):
        rows = [
            freq("KAAA", "AWOS", 118.0),
            freq("KAAA", "ASOS", 118.1),
            freq("KAAA", "AWOS-3", 118.2),
            freq("KAAA", "WX ASOS", 118.3),
            freq("KAAA", "awos", 118.4),
            freq("KAAA", "asos", 118.5),
            # Literal rule order: contains ASOS first, else contains AWOS.
            freq("KAAA", "ATIS/AWOS", 128.0),
        ]
        self.assertEqual(
            self.kinds(rows),
            ["AWOS", "ASOS", "AWOS", "ASOS", "AWOS", "ASOS", "AWOS"],
        )

    def test_description_is_not_a_keep_rule(self):
        _, records = self.build([airport("KAAA")], [freq("KAAA", "TWR", 118.0, "AWOS ASOS CTAF")])
        self.assertEqual(records, [])

    def test_drops_other_types(self):
        rows = [
            freq("KAAA", "ATIS", 128.2),
            freq("KAAA", "TWR", 118.1),
            freq("KAAA", "ATF", 122.9),
            freq("KAAA", "GND", 121.7),
            freq("KAAA", "ARR", 119.0),
            freq("KAAA", "DEP", 119.1),
            freq("KAAA", "UNICOM", 122.95),
            freq("KAAA", "CTAF/UNICOM:", 122.8),
            freq("KAAA", "ukn", 121.5),
            freq("KAAA", "", 121.6),
        ]
        self.assertEqual(self.kinds(rows), [])

    def test_drops_closed_and_heliport_airports(self):
        airports = [
            airport("KCLS", kind="closed"),
            airport("KHEL", kind="heliport"),
            airport("KSML", kind="small_airport"),
            airport("KSEA", kind="seaplane_base"),
        ]
        rows = [freq(ident, "CTAF", 122.8) for ident in ("KCLS", "KHEL", "KSML", "KSEA")]
        _, records = self.build(airports, rows)
        self.assertEqual([record[0] for record in records], ["KSEA", "KSML"])

    def test_airport_type_compare_is_case_insensitive(self):
        airports = [airport("KCLS", kind="Closed"), airport("KHEL", kind="Heliport")]
        rows = [freq("KCLS", "CTAF", 122.8), freq("KHEL", "CTAF", 122.9)]
        _, records = self.build(airports, rows)
        self.assertEqual(records, [])

    def test_drops_non_us_airports(self):
        airports = [airport("CYYZ", country="CA")]
        rows = [freq("CYYZ", "CTAF", 118.7)]
        histogram, records = self.build(airports, rows)
        self.assertEqual(records, [])
        self.assertEqual(histogram, {})

    def test_drops_rows_with_no_matching_airport(self):
        _, records = self.build([airport("KAAA")], [freq("KZZZ", "CTAF", 122.8)])
        self.assertEqual(records, [])

    def test_band_and_parse_rules(self):
        rows = [
            freq("KAAA", "CTAF", 108.0),
            freq("KAAA", "CTAF", 136.9975),
            freq("KAAA", "CTAF", 107.9999),
            freq("KAAA", "CTAF", 137.0),
            freq("KAAA", "CTAF", 255.3),
            freq("KAAA", "CTAF", ""),
            freq("KAAA", "CTAF", "abc"),
        ]
        _, records = self.build([airport("KAAA")], rows)
        self.assertEqual([record[4] for record in records], [10800000, 13699750])


class HistogramTests(Fixture):
    def test_counts_every_us_type_including_dropped_and_closed(self):
        airports = [airport("KAAA"), airport("KCLS", kind="closed"), airport("CYYZ", country="CA")]
        rows = [
            freq("KAAA", "CTAF", 122.8),
            freq("KAAA", "TWR", 118.1),
            freq("KCLS", "ATIS", 128.2),
            freq("CYYZ", "CTAF", 118.7),
        ]
        histogram, records = self.build(airports, rows)
        self.assertEqual(histogram, {"CTAF": 1, "TWR": 1, "ATIS": 1})
        self.assertEqual(len(records), 1)

    def test_encoding_order_and_header_text(self):
        histogram = {"UNIC": 3, "APP": 2, "A/D": 5, "WX ASOS": 1}
        data = MOD.encode(PIN, histogram, [])
        parsed_pin, parsed_hist, parsed_records = MOD.parse_asset(data)
        self.assertEqual(parsed_pin, PIN)
        self.assertEqual(parsed_records, [])
        order = sorted(histogram, key=lambda t: t.encode("utf-8"))
        self.assertEqual(list(parsed_hist), order)
        self.assertEqual([parsed_hist[t] for t in order], [histogram[t] for t in order])
        text = MOD.header_text(PIN, histogram)
        lines = text.splitlines()
        self.assertEqual(lines[0], "commit " + PIN)
        self.assertEqual(lines[1:], [f"{t}\t{histogram[t]}" for t in order])


class RecordTests(Fixture):
    def test_records_sorted_by_ident_then_frequency_then_kind(self):
        airports = [airport("KZZZ"), airport("KAAA"), airport("KMMM")]
        rows = [
            freq("KZZZ", "CTAF", 122.8),
            freq("KAAA", "CTAF", 122.9),
            freq("KAAA", "CTAF", 122.8),
            freq("KAAA", "UNIC", 122.8),
            freq("KMMM", "AWOS", 118.0),
        ]
        _, records = self.build(airports, rows)
        self.assertEqual(
            [(r[0], r[4], r[5]) for r in records],
            [
                ("KAAA", 12280000, "UNIC"),
                ("KAAA", 12280000, "CTAF"),
                ("KAAA", 12290000, "CTAF"),
                ("KMMM", 11800000, "AWOS"),
                ("KZZZ", 12280000, "CTAF"),
            ],
        )

    def test_round_trip_with_non_ascii_name_and_signed_coordinates(self):
        records = [
            ("0CD5", "Piñon Canyon Airport", 37.5, -104.25, 12280000, "CTAF"),
            ("KAAA", "Montezuma Coöp Airport", -1.0, 179.9999999, 10800000, "ASOS"),
        ]
        histogram = {"CTAF": 1, "ASOS": 1}
        data = MOD.encode(PIN, histogram, records)
        parsed_pin, parsed_hist, parsed_records = MOD.parse_asset(data)
        self.assertEqual(parsed_pin, PIN)
        self.assertEqual(parsed_hist, histogram)
        self.assertEqual(parsed_records, records)

    def test_freq10_rounds_half_up(self):
        self.assertEqual(MOD.freq10(122.8), 12280000)
        self.assertEqual(MOD.freq10(122.899995), 12290000)
        self.assertEqual(MOD.freq10(122.899994), 12289999)
        self.assertEqual(MOD.freq10(108.0), 10800000)

    def test_rejects_non_ascii_ident(self):
        self.write_csv("airports.csv", AIRPORT_COLUMNS, [airport("KÄÄ")])
        with self.assertRaises(ValueError):
            MOD.read_us_airports(self.dir / "airports.csv")


class CapAndPinTests(Fixture):
    def outputs(self):
        return self.dir / "out" / "asset.bin", self.dir / "out" / "header.txt"

    def test_byte_cap_refuses_and_writes_nothing(self):
        records = [("KAAA", "Test Field", 40.0, -75.0, 12280000, "CTAF")]
        asset, header = self.outputs()
        size = len(MOD.encode(PIN, {}, records))
        with self.assertRaises(ValueError):
            MOD.write_outputs(PIN, {}, records, asset, header, max_bytes=size - 1)
        self.assertFalse(asset.exists())
        self.assertFalse(header.exists())

    def test_at_cap_writes_both_files(self):
        records = [("KAAA", "Test Field", 40.0, -75.0, 12280000, "CTAF")]
        asset, header = self.outputs()
        size = len(MOD.encode(PIN, {"CTAF": 1}, records))
        written = MOD.write_outputs(PIN, {"CTAF": 1}, records, asset, header, max_bytes=size)
        self.assertEqual(written, size)
        self.assertEqual(asset.stat().st_size, size)
        self.assertTrue(header.read_text(encoding="utf-8").startswith("commit " + PIN))
        parsed_pin, parsed_hist, parsed_records = MOD.parse_asset(asset.read_bytes())
        self.assertEqual((parsed_pin, parsed_hist, parsed_records), (PIN, {"CTAF": 1}, records))

    def test_default_cap_is_one_mebibyte(self):
        self.assertEqual(MOD.MAX_BYTES, 1_048_576)

    def test_pin_validation(self):
        MOD.check_pin(PIN, PIN)
        with self.assertRaises(ValueError):
            MOD.check_pin("0" * 40, PIN)
        with self.assertRaises(ValueError):
            MOD.check_pin(PIN, PIN.upper())
        with self.assertRaises(ValueError):
            MOD.check_pin(PIN, PIN[:39] + "g")
        with self.assertRaises(ValueError):
            MOD.check_pin(PIN, PIN[:39])

    def test_usage_error_returns_two(self):
        self.assertEqual(MOD.main(["build-airport-extract.py"]), 2)


if __name__ == "__main__":
    unittest.main()
