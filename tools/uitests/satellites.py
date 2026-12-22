"""Satellite mode (chapter 28a: SAT-*): the pass page's keys, the alarm picker and the options, read by the
readback's `sat` and `pass` lines. The pass list and the pointing view moved to the phone (lode-slim-13), so
MENU 0 3 6 opens the pass page on the next pass and the phone's list chooses one. Needs satellites: the
simulator's sample (data.ferritefw.dev's fixture in its store, a fixed day when its clock isn't set); on the radio
the satellites Console or `:sat add` loaded (SAT-2).
"""
import time

from .core import test

MANY = ("--sats", "32")


def sat_line(u):
    return u["sat"] or {}


def open_pass(t):
    t.home()
    u = t.keys("MENU 0 3 6")
    t.eq(u.id, "SatPass", "MENU 0 3 6 opens the pass page (SAT-1)")
    return u


def ready(t):
    return t.wait(lambda u: sat_line(u).get("state") == "ready" and int(sat_line(u).get("passes", 0)) > 0, timeout=30,
                  what="the passes predicted")


@test("SAT-1", "SAT-14", pages=("SatPass", "Group"))
def satellite_mode_takes_and_gives_back(t):
    """MENU 0 3 6 opens the pass page with satellite mode running (both chips: watch and scans pause); BACK leaves
    it and normal receive comes back."""
    u = open_pass(t)
    t.eq(u.state.get("mode"), "sat", "satellite mode runs while the screen is open")
    u = t.keys("BACK")
    t.check(u.id != "SatPass", "BACK leaves", u.id)
    u = t.home()
    t.check(u.state.get("mode") != "sat", "satellite mode stopped at home", u.state.get("mode"))


@test("SAT-6", "SAT-22", pages=("SatPass", "SatOptions"), sim_args=MANY)
def pass_page_shows_the_next_pass_and_repredicts(t):
    """The pass page opens on the next pass the source holds; the options' Lowest pass predicts again without the
    lower ones (the `sat` line's `passes`), as the old list did."""
    u = open_pass(t)
    u = ready(t)
    t.check(int(sat_line(u)["passes"]) >= 30, "32 satellites' passes", sat_line(u))
    t.check(u["pass"] is not None, "the pass page shows a pass", u.text())
    u = t.press("MENU", long=True)
    t.eq(u.id, "SatOptions", "hold MENU: the satellite's options")
    u = t.keys("6 MENU")
    t.eq(u.num(6)["value"], "15°", "OK: 15°")
    u = t.keys("BACK")
    u = ready(t)
    t.check(int(sat_line(u)["passes"]) < 30, "15°: the lower passes gone", sat_line(u))
    u = t.press("MENU", long=True)
    u = t.keys("6 MENU MENU MENU MENU")
    t.eq(u.num(6)["value"], "10°", "round 20, 0, 5, 10: back to 10°")
    t.keys("BACK")


@test("SAT-12", "SAT-20", pages=("SatPass", "SatAlarm"))
def alarm_picker_default_and_last_choice(t):
    """# on the pass opens the alarm picker on 5 minutes; OK sets it (the `sat` line's alarm and the status bar's
    mark); the last choice is the next pass's default; Off clears it."""
    open_pass(t)
    ready(t)
    u = t.keys("HASH")
    t.eq(u.id, "SatAlarm", "# opens the picker")
    t.eq(sat_line(u).get("picker"), 3, "5 minutes to start (the third choice)")
    u = t.keys("UP")
    t.eq(sat_line(u).get("picker"), 2, "UP: 2 minutes")
    u = t.keys("MENU")
    t.eq(u.id, "SatPass", "OK sets it")
    t.eq(sat_line(u).get("alarm"), 2, "a 2-minute alarm")
    t.check("sat" in u.bar, "the status bar's satellite mark (SAT-20)", u.bar)
    u = t.keys("HASH")
    t.eq(sat_line(u).get("picker"), 2, "the last choice is the default")
    u = t.keys("BACK")
    u = t.keys("HASH")
    t.eq(sat_line(u).get("picker"), 2, "the pass with the alarm: its own lead")
    u = t.keys("DOWN DOWN DOWN")
    t.eq(sat_line(u).get("picker"), 5, "Off is the last choice")
    u = t.keys("MENU")
    t.eq(sat_line(u).get("alarm"), 0, "Off clears the alarm")
    t.check("sat" not in u.bar, "the mark goes with it", u.bar)


@test("SAT-8", "SAT-11", pages=("SatPass",))
def pass_page_trim_and_duplex(t):
    """On a pass: ◀▶ trims the downlink 100 Hz a step (kept with the satellite), * switches full and half duplex."""
    open_pass(t)
    ready(t)
    u = t.ui()
    p = u["pass"] or {}
    trim, hd = int(p.get("trim", 0)), p.get("hd")
    u = t.keys("RIGHT")
    t.eq(int((u["pass"] or {}).get("trim", 0)), trim + 100, "▶ trims 100 Hz up")
    u = t.keys("LEFT")
    t.eq(int((u["pass"] or {}).get("trim", 0)), trim, "◀ back")
    u = t.keys("STAR")
    t.check((u["pass"] or {}).get("hd") != hd, "* switches full and half duplex", (hd, u["pass"]))
    u = t.keys("STAR")
    t.eq((u["pass"] or {}).get("hd"), hd, "* again: as it was")


@test("SAT-22", pages=("SatPass", "SatOptions"))
def options_page_per_satellite(t):
    """Hold MENU on a pass: the satellite's options (Doppler, uplink power Low to start, duplex, transponder,
    trim); OK on a row changes it, kept with the satellite (the pass line says so); BACK returns to the page."""
    open_pass(t)
    ready(t)
    u = t.press("MENU", long=True)
    t.eq(u.id, "SatOptions", "hold MENU: the satellite's options")
    t.eq(u.names()[:5], ["Doppler", "Uplink power", "Duplex", "Transponder", "Trim"], "the rows")
    t.eq(u.num(2)["value"], "Low", "the uplink at Low to start")
    u = t.keys("2 MENU")
    t.eq(u.num(2)["value"], "Mid", "OK: Mid")
    u = t.keys("1 MENU")
    t.eq(u.num(1)["value"], "70 cm only", "Doppler on the 70 cm side only")
    u = t.keys("BACK")
    t.eq(u.id, "SatPass", "BACK: the pass page")
    p = u["pass"] or {}
    t.eq((p.get("power"), p.get("uhf_only")), (1, 1), "kept with the satellite")
    u = t.press("MENU", long=True)
    u = t.keys("1 MENU 2 MENU MENU BACK")
    p = u["pass"] or {}
    t.eq((p.get("power"), p.get("uhf_only")), (0, 0), "back as they were")


def held(t, timeout=10):
    """`sat`'s passes once the store has mounted: until then it says No satellites (a slow start under a full
    parallel run used to fail here)."""
    end = time.time() + timeout
    while True:
        out = t.cmd("sat")
        if "#" in out or time.time() > end:
            return out
        time.sleep(0.2)


@test("SAT-2", "SAT-3", pages=("SatPass",))
def sat_command_lists_and_deletes(t):
    """`sat` lists the satellites held (place, name, catalogue number); `sat add` is the terminal's (pasting
    needs the terminal itself, not the link); `sat del N` deletes one and the pass page follows."""
    out = held(t)
    t.check("ISS #25544" in out and "SO-50 #27607" in out, "the sample's satellites", out)
    ok, why = t.cmd_err("sat add")
    t.check(not ok and "not over the link" in why, "sat add is refused over the link", why)
    n = sum(1 for ln in out.splitlines() if "#" in ln)
    out = t.cmd(f"sat del {n}")
    t.check("deleted" in out, "sat del", out)
    out = t.cmd("sat")
    t.eq(sum(1 for ln in out.splitlines() if "#" in ln), n - 1, "one fewer")
    u = open_pass(t)
    u = ready(t)
    t.eq(sat_line(u).get("all"), n - 1, "the pass page predicts the satellites held")


def options_up(t, u, where):
    t.eq(u.id, "SatOptions", f"hold MENU on {where}: the satellite's options (MENU-25, SAT-22)")
    t.eq(u.names()[-1:], ["Full menu"], "0: the full menu, as every options page")
    return t.keys("BACK")


@test("SAT-22", "MENU-25", pages=("SatPass", "SatAlarm", "SatOptions"), sim_args=MANY)
def hold_menu_opens_options_on_the_pass_page_and_picker(t):
    """Hold MENU opens the satellite's options from the pass page and the alarm picker (closing it); BACK returns
    to the page it came from."""
    u = open_pass(t)
    u = options_up(t, t.press("MENU", long=True), "the pass page")
    t.eq(u.id, "SatPass", "BACK: the pass page")
    u = t.keys("HASH")
    t.eq(u.id, "SatAlarm", "# the alarm picker")
    u = options_up(t, t.press("MENU", long=True), "the alarm picker")
    t.eq(u.id, "SatPass", "the picker closed")
