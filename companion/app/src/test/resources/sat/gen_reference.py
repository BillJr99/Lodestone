#!/usr/bin/env python3
# Copyright (c) 2026 William Mongan
# SPDX-License-Identifier: MIT
"""Reference numbers for the Companion's satellite tests (SatMathTest, SatPassTest).

Regenerate in a throwaway container (never needed for the build; the output is checked in):

    pip install sgp4==2.24 skyfield==1.53
    python3 gen_reference.py amateur.json > reference.json

Two independent references:

* `vallado`: the official SGP4 (Vallado's code, as the `sgp4` package ports it) for the verification satellite
  00005 from Vallado's SGP4-VER.TLE, WGS-72, at fixed minutes after epoch (position km, velocity km/s, TEME).
* `wgs84`: the same package with WGS-84 constants (what the radio's firmware uses) for CelesTrak elements in
  amateur.json, at fixed minutes after epoch.
* `passes`: Skyfield's `find_events` (rise and set at 0 degrees, culmination) over 24 hours for a few amateur
  satellites and two observers, with Skyfield's own time scales (built in, no download). Skyfield is a separate
  implementation of the frames and of event finding, so the Companion's predictor is checked against something
  that is not itself.
* `looks`: Skyfield's topocentric azimuth, elevation, range and range rate at fixed times.
"""
import json
import sys
from datetime import datetime, timezone

from sgp4.api import Satrec, WGS72, WGS84, jday
from skyfield.api import EarthSatellite, load, wgs84

L1 = "1 00005U 58002B   00179.78495062  .00000023  00000-0  28098-4 0  4753"
L2 = "2 00005  34.2682 348.7242 1859667 331.7664  19.3264 10.82419157413667"

SATS = [25544, 27607, 43017, 43678, 7530]
OBSERVERS = [("ottawa", 45.3, -75.7, 70.0), ("denver", 39.74, -104.99, 1609.0)]


def omm_satrec(o, grav):
    s = Satrec()
    ep = datetime.fromisoformat(o["EPOCH"]).replace(tzinfo=timezone.utc)
    jd, fr = jday(ep.year, ep.month, ep.day, ep.hour, ep.minute, ep.second + ep.microsecond * 1e-6)
    epoch_days = jd + fr - 2433281.5
    deg = 3.141592653589793 / 180.0
    s.sgp4init(grav, "i", o["NORAD_CAT_ID"] % 100000, epoch_days, o["BSTAR"], 0.0, 0.0,
               o["ECCENTRICITY"], o["ARG_OF_PERICENTER"] * deg, o["INCLINATION"] * deg, o["MEAN_ANOMALY"] * deg,
               o["MEAN_MOTION"] * 2 * 3.141592653589793 / 1440.0, o["RA_OF_ASC_NODE"] * deg)
    return s, ep


def main():
    omm = {o["NORAD_CAT_ID"]: o for o in json.load(open(sys.argv[1]))}
    out = {"vallado": [], "wgs84": [], "passes": [], "looks": []}
    v = Satrec.twoline2rv(L1, L2, WGS72)
    for m in [0.0, 360.0, 720.0, 1080.0, 1440.0, 2880.0]:
        e, r, vel = v.sgp4_tsince(m)
        assert e == 0
        out["vallado"].append({"min": m, "r": list(r), "v": list(vel)})
    for n in SATS:
        s, ep = omm_satrec(omm[n], WGS84)
        for m in [0.0, 90.0, 720.0, 1440.0]:
            e, r, vel = s.sgp4_tsince(m)
            assert e == 0
            out["wgs84"].append({"norad": n, "min": m, "r": list(r), "v": list(vel)})
    ts = load.timescale(builtin=True)
    t0unix = max(datetime.fromisoformat(omm[n]["EPOCH"]).replace(tzinfo=timezone.utc).timestamp() for n in SATS)
    t0unix = float(int(t0unix) // 3600 * 3600 + 3600)
    out["start"] = t0unix
    for name, lat, lon, alt in OBSERVERS:
        here = wgs84.latlon(lat, lon, elevation_m=alt)
        for n in SATS:
            o = omm[n]
            sat = EarthSatellite.from_omm(ts, o)
            t0 = ts.from_datetime(datetime.fromtimestamp(t0unix, timezone.utc))
            t1 = ts.from_datetime(datetime.fromtimestamp(t0unix + 86400, timezone.utc))
            times, events = sat.find_events(here, t0, t1, altitude_degrees=0.0)
            cur = {}
            for t, ev in zip(times, events):
                u = t.utc_datetime().timestamp()
                if ev == 0:
                    cur = {"observer": name, "lat": lat, "lon": lon, "alt": alt, "norad": n, "aos": u}
                elif ev == 1 and cur:
                    alt_deg, _, _ = (sat - here).at(t).altaz()
                    cur["tca"] = u
                    cur["max_el"] = alt_deg.degrees
                elif ev == 2 and cur and "tca" in cur:
                    cur["los"] = u
                    out["passes"].append(cur)
                    cur = {}
            for k in range(0, 86400, 3 * 3600):
                tt = ts.from_datetime(datetime.fromtimestamp(t0unix + k, timezone.utc))
                topo = (sat - here).at(tt)
                a, z, d, _, _, rr = topo.frame_latlon_and_rates(here)
                out["looks"].append({"observer": name, "lat": lat, "lon": lon, "alt": alt, "norad": n, "t": t0unix + k,
                                     "az": z.degrees, "el": a.degrees, "range": d.km, "rate": rr.km_per_s})
    json.dump(out, sys.stdout, indent=1)


if __name__ == "__main__":
    main()
