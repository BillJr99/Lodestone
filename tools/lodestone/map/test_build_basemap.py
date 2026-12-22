#!/usr/bin/env python3
"""Seam tests for the real basemap builder. Run this file directly."""
import importlib.util
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("build_basemap", HERE / "build-basemap.py")
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def short_spans(ring):
    spans = []
    for a, b in zip(ring, ring[1:]):
        d_lat = abs(b[0] - a[0])
        d_lon = abs(MOD.short_d(a[1], b[1]))
        spans.append((d_lat, d_lon))
    return spans


class BuildBasemapTest(unittest.TestCase):
    def testLatitude10LineSplitsAtAntimeridian(self):
        parsed = MOD.parse_bin(MOD.build_layer(
            MOD.load_geojson(HERE / "fixtures/seam-line-lat10.geojson"), 0, 9))
        self.assertEqual(len(parsed["features"]), 2)
        east = next(f for f in parsed["features"] if any(p[1] > 179 for ring in f for p in ring))
        west = next(f for f in parsed["features"] if any(p[1] < -179 for ring in f for p in ring))
        self.assertTrue(any(abs(p[0] - 10) < 1e-6 and abs(p[1] - 180) < 1e-6 for p in east[0]))
        self.assertTrue(any(abs(p[0] - 10) < 1e-6 and abs(p[1] + 180) < 1e-6 for p in west[0]))
        for feature in parsed["features"]:
            for d_lat, d_lon in short_spans(feature[0]):
                self.assertLessEqual(d_lat, 20.0)
                self.assertLessEqual(d_lon, 20.0)

    def testLatitude10PolygonHoleKeepsPiecesWithOuter(self):
        parsed = MOD.parse_bin(MOD.build_layer(
            MOD.load_geojson(HERE / "fixtures/seam-polygon-hole-lat10.geojson"), 1, 9))
        self.assertEqual(len(parsed["features"]), 2)
        east = next(f for f in parsed["features"] if any(p[1] > 0 for p in f[0]))
        west = next(f for f in parsed["features"] if any(p[1] < 0 for p in f[0]))
        for feature in (east, west):
            self.assertEqual(len(feature), 2)
            self.assertEqual(feature[0][0], feature[0][-1])
            self.assertEqual(feature[1][0], feature[1][-1])
            self.assertTrue(all(-180.0 <= p[1] <= 180.0 for ring in feature for p in ring))
        def lonlat(ring):
            return [(lon, lat) for lat, lon in ring]

        self.assertTrue(MOD.pip((177.5, 10.0), lonlat(east[0])))
        self.assertTrue(MOD.pip((177.5, 10.0), lonlat(east[1])))
        self.assertFalse(MOD.pip((177.5, 10.0), lonlat(west[0])))
        self.assertTrue(MOD.pip((-177.5, 10.0), lonlat(west[0])))
        self.assertTrue(MOD.pip((-177.5, 10.0), lonlat(west[1])))

    def testPinnedLandPolarEdgeStaysOneClosedRing(self):
        parsed = MOD.parse_bin(MOD.build_layer(
            MOD.load_geojson(HERE / "fixtures/ne_110m_land.geojson"), 1, 1))
        feature = parsed["features"][7]
        self.assertEqual(len(feature), 1)
        ring = feature[0]
        self.assertEqual(len(ring), 559)
        self.assertEqual(ring[0], ring[-1])
        self.assertTrue(any(abs(lat + 90) < 1e-6 and abs(lon - 180) < 1e-6 for lat, lon in ring))
        self.assertTrue(any(abs(lat + 90) < 1e-6 and abs(lon + 180) < 1e-6 for lat, lon in ring))


if __name__ == "__main__":
    unittest.main()
