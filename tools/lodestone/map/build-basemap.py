#!/usr/bin/env python3
"""Build a version-2 Lodestone basemap from Natural Earth GeoJSON.

Run by hand when the asset changes. A normal app build does not call this.
Polygon rings stay closed. A short-way difference of 0 is not split and is not
used as a divisor. Polylines are padded to four positions so the loader's
minimum ring length holds after a seam split. The script does not fill.
"""
import json
import struct
import sys
from pathlib import Path

MAX_POINTS = 200_000
MAX_RINGS = 10_000
KIND = {"land": 1, "coast": 0, "borders": 0, "poly": 1, "line": 0}
SOURCE = {"land": 1, "coast": 2, "borders": 3, "poly": 9, "line": 9}


def short_d(a, b):
    return ((b - a + 540.0) % 360.0) - 180.0


def crossing(a, b):
    """Split only when the short-way difference is not 0 and the raw gap exceeds 180."""
    d = short_d(a[0], b[0])
    raw = abs(b[0] - a[0])
    if abs(d) < 1e-9 or raw <= 180.0:
        return None
    sign = 1.0 if a[0] > 0 else -1.0
    lat_x = a[1] + (b[1] - a[1]) * ((sign * 180.0 - a[0]) / d)
    return (sign * 180.0, lat_x), (-sign * 180.0, lat_x)


def check_span(a, b, where):
    d = short_d(a[0], b[0])
    if abs(b[1] - a[1]) > 20.0 or abs(d) > 90.0:
        raise ValueError(f"{where}: segment spans {abs(b[1] - a[1]):.3f} deg lat or {abs(d):.3f} deg lon")


def closed(ring):
    return abs(ring[0][0] - ring[-1][0]) < 1e-9 and abs(ring[0][1] - ring[-1][1]) < 1e-9


def distinct_count(ring):
    body = ring[:-1] if closed(ring) else ring
    return len({(round(p[0], 7), round(p[1], 7)) for p in body})


def pad_line(line):
    """Keep the endpoints and insert colinear midpoints until the ring has four positions."""
    pts = list(line)
    guard = 0
    while len(pts) < 4:
        guard += 1
        if guard > 4:
            break
        a, b = pts[0], pts[1]
        pts.insert(1, ((a[0] + b[0]) / 2.0, (a[1] + b[1]) / 2.0))
    return pts


def split_open(coords, where):
    if len(coords) < 2:
        return []
    parts = [[tuple(coords[0])]]
    for a0, b0 in zip(coords, coords[1:]):
        a, b = tuple(a0), tuple(b0)
        check_span(a, b, where)
        hit = crossing(a, b)
        if hit is None:
            parts[-1].append(b)
        else:
            end_pt, start_pt = hit
            parts[-1].append(end_pt)
            parts.append([start_pt, b])
    return [pad_line(part) for part in parts if len(part) >= 2]


def split_closed(coords, where):
    if len(coords) < 4 or not closed(coords):
        return []
    if distinct_count(coords) < 3:
        return []
    pts = [tuple(p) for p in coords[:-1]]
    n = len(pts)
    splits = []
    for i in range(n):
        a = pts[i]
        b = pts[(i + 1) % n]
        check_span(a, b, where)
        hit = crossing(a, b)
        if hit:
            splits.append((i, hit[0], hit[1]))
    if not splits:
        return [list(coords)]
    if len(splits) % 2:
        raise ValueError(f"{where}: odd antimeridian crossings")
    chains = []
    for k, (i, _end, start_pt) in enumerate(splits):
        j, next_end, _next_start = splits[(k + 1) % len(splits)]
        chain = [start_pt]
        idx = (i + 1) % n
        guard = 0
        while True:
            chain.append(pts[idx])
            if idx == j:
                break
            idx = (idx + 1) % n
            guard += 1
            if guard > n + 2:
                raise ValueError(f"{where}: chain walk failed")
        chain.append(next_end)
        if chain[-1] != chain[0]:
            chain.append(chain[0])
        if len(chain) >= 4 and distinct_count(chain) >= 3:
            chains.append(chain)
    return chains


def pip(pt, ring):
    x, y = pt
    body = ring[:-1] if closed(ring) else ring
    inside = False
    n = len(body)
    for i in range(n):
        x1, y1 = body[i]
        x2, y2 = body[(i + 1) % n]
        if (y1 > y) != (y2 > y):
            xint = x1 + (y - y1) * (x2 - x1) / (y2 - y1)
            if x < xint:
                inside = not inside
    return inside


def sample_point(ring):
    body = ring[:-1] if closed(ring) else ring
    inner = [p for p in body if abs(abs(p[0]) - 180.0) > 1e-6]
    use = inner or body
    return (sum(p[0] for p in use) / len(use), sum(p[1] for p in use) / len(use))


def split_polygon(rings, where):
    if not rings:
        return []
    outers = split_closed(rings[0], where)
    if not outers:
        return []
    holes = []
    for h, hole in enumerate(rings[1:]):
        holes.extend(split_closed(hole, f"{where} hole {h}"))
    if len(outers) == 1:
        return [outers + holes]
    features = [[outer] for outer in outers]
    for hole in holes:
        placed = False
        candidates = [sample_point(hole)]
        body = hole[:-1] if closed(hole) else hole
        candidates.extend(p for p in body if abs(abs(p[0]) - 180.0) > 1e-6)
        for feat in features:
            if any(pip(pt, feat[0]) for pt in candidates):
                feat.append(hole)
                placed = True
                break
        if not placed:
            raise ValueError(f"{where}: hole piece is outside every outer ring")
    return features


def iter_geometry(geojson, kind):
    for fi, feat in enumerate(geojson["features"]):
        geom = feat["geometry"]
        where = f"feature {fi}"
        if kind == 1:
            if geom["type"] == "Polygon":
                polys = [geom["coordinates"]]
            elif geom["type"] == "MultiPolygon":
                polys = geom["coordinates"]
            else:
                raise ValueError(f"{where}: expected a polygon, got {geom['type']}")
            for pi, poly in enumerate(polys):
                for item in split_polygon(poly, f"{where} polygon {pi}"):
                    yield item
        else:
            if geom["type"] == "LineString":
                lines = [geom["coordinates"]]
            elif geom["type"] == "MultiLineString":
                lines = geom["coordinates"]
            else:
                raise ValueError(f"{where}: expected a line, got {geom['type']}")
            for line in lines:
                if len(line) < 2:
                    continue
                for part in split_open(line, where):
                    yield [part]


def encode(source, kind, features):
    feat_index = []
    ring_index = []
    points = []
    for feat in features:
        if kind == 1 and not feat:
            raise ValueError("polygon feature with no rings")
        feat_index.append(len(ring_index))
        for ring in feat:
            if len(ring) < 4:
                raise ValueError(f"ring has {len(ring)} points")
            ring_index.append(len(points))
            for lon, lat in ring:
                points.append((int(round(lat * 1e7)), int(round(norm_lon(lon) * 1e7))))
    fc, rc, pc = len(feat_index), len(ring_index), len(points)
    if pc > MAX_POINTS or rc > MAX_RINGS:
        raise ValueError(f"cap exceeded: {pc} points, {rc} rings")
    out = bytearray(b"LSBM")
    out += struct.pack("<6I", 2, source, kind, fc, rc, pc)
    if fc:
        out += struct.pack(f"<{fc}I", *feat_index)
    if rc:
        out += struct.pack(f"<{rc}I", *ring_index)
    for lat_i, lon_i in points:
        out += struct.pack("<ii", lat_i, lon_i)
    return bytes(out)


def norm_lon(lon):
    """Keep both 180 and -180. Only wrap values outside that closed range."""
    if -180.0 <= lon <= 180.0:
        return lon
    x = ((lon + 180.0) % 360.0) - 180.0
    if x == -180.0 and lon > 0:
        return 180.0
    return x


def build_layer(geojson, kind, source):
    features = list(iter_geometry(geojson, kind))
    return encode(source, kind, features)


def parse_bin(data):
    if data[:4] != b"LSBM":
        raise ValueError("bad magic")
    version, source, kind, fc, rc, pc = struct.unpack_from("<6I", data, 4)
    if version != 2:
        raise ValueError("bad version")
    off = 28
    feat = list(struct.unpack_from(f"<{fc}I", data, off)) if fc else []
    off += 4 * fc
    rings = list(struct.unpack_from(f"<{rc}I", data, off)) if rc else []
    off += 4 * rc
    points = []
    for _ in range(pc):
        lat_i, lon_i = struct.unpack_from("<ii", data, off)
        off += 8
        points.append((lat_i / 1e7, lon_i / 1e7))
    if off != len(data):
        raise ValueError("trailing bytes")
    feat_end = feat[1:] + [rc]
    ring_end = rings[1:] + [pc]
    features = []
    for a, b in zip(feat, feat_end):
        one = []
        for r in range(a, b):
            c, d = rings[r], ring_end[r]
            one.append(points[c:d])
        features.append(one)
    return {"source": source, "kind": kind, "features": features}


def load_geojson(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def main(argv):
    if len(argv) != 4 or argv[1] not in KIND:
        print("usage: build-basemap.py land|coast|borders|poly|line INPUT.geojson OUTPUT.bin", file=sys.stderr)
        return 2
    kind_name, src, dest = argv[1], argv[2], argv[3]
    data = build_layer(load_geojson(src), KIND[kind_name], SOURCE[kind_name])
    Path(dest).write_bytes(data)
    parsed = parse_bin(data)
    points = sum(len(ring) for feat in parsed["features"] for ring in feat)
    print(f"wrote {dest}: kind {parsed['kind']} features {len(parsed['features'])} points {points} bytes {len(data)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
