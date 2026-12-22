"""The physical walkthrough: what the person does with the radio, step by step.

Each step says what to do, what the radio should show, and what to do if it does not. The
installer prints the step before the point in the run where it applies, waits for Enter
('q' stops safely), and checks what a PC can check without opening the port. The sources
for every physical claim are cited in the step's comment and in docs/lodestone/FLASHING.md.
Claims no source confirms are marked "Not confirmed: check on the bench" and are listed in
docs/lodestone/FLASHING.md and in the bench checklist.

    python3 tools/lodestone/lodestone-install.py --walkthrough-only   # print all steps, touch nothing
"""
# The steps, in the order the installer runs them. Each entry is
# (id, title, lines, check) with check "ports" to list the serial ports seen.
# Numbering comes from the list length: "Radio step 2 of 9".
STEPS = [
    ("charge", "Charge the radio and know its power switch",
     ("  Put the radio on charge now and leave it there while you set up: a power cut in the middle of a",
      "  flash leaves the radio in its bootloader (docs/lodestone/BACKUP.md, \"Before you start\": charge",
      "  the battery and use a reliable programming cable). The flashing cable does not replace the",
      "  charger: whether the accessory jack charges the radio is Not confirmed: check on the bench.",
      "  Find the power switch (the volume knob) and the two small buttons on the case sides; which of",
      "  them matters is explained at the flash step."), None),

    ("cable", "Plug in the programming cable",
     ("  The cable is a Kenwood-style two-pin plug (3.5 mm jack) that goes into the socket under the",
      "  screwed cover on the radio's left side; the radio usually ships with one. It fits tightly and the",
      "  strain relief can foul the top cap: align it straight and do not force the screw (community reports).",
      "  Plug the USB end into this computer. The cable is a USB serial adapter; Windows usually needs its",
      "  CH340-family driver, Linux and macOS need none (community driver notes).",
      "  Close Radtel's CPS, CHIRP, Lodestone Companion, serial terminals and anything else that could hold",
      "  the port before you go on."), "ports"),

    ("port", "Let the installer list the ports and pick one",
     ("  The installer lists the serial ports it can see and asks which one is the radio. The cable is",
      "  usually /dev/ttyUSB0 or /dev/ttyACM0 on Linux, /dev/cu.usbserial-... on macOS, and a COM port on",
      "  Windows. Unplugging the cable and plugging it back while the list is on screen shows you which",
      "  name appears and disappears. The installer never opens a port by itself."),
     None),

    ("reader", "Let the installer load the backup reader (before the backup)",
     ("  Before the backup, the installer offers to load a small read-only reader image through the stock",
      "  bootloader. This overwrites the first pages of the stock application: the radio cannot be used",
      "  normally again until stock or Lodestone is flashed, so do this only when you mean to go on.",
      "  While the reader runs, the screen says \"Backing up your radio\" and shows the progress.",
      "  If the reader transfer fails: turn the radio off, hold the two bottom side buttons while turning",
      "  it back on (see the flash step), and run the reader load again from the start.",
      "  (docs/lodestone/BACKUP.md, \"Taking the backup\" and \"Recovering before the backup is complete\")"), None),

    ("backup", "While the backup runs, do not unplug",
     ("  The backup reads the radio's whole memory and checks it against its own checksums. Keep the cable",
      "  connected and the radio still until the installer prints that the backup verified. Unplugging",
      "  part way leaves a backup the installer will refuse to use.",
      "  How long this takes is Not confirmed: check on the bench (the tools print their progress)."), None),

    ("flash", "The flash itself: no keys needed",
     ("  You do not hold any key for the flash: at every power-on the stock bootloader listens for about a",
      "  fifth of a second for a start signal from the cable, and the flasher sends it (and first asks the",
      "  running firmware to restart). Radtel's own updater works the same way.",
      "  If the installer prints that it is waiting for the bootloader: turn the radio off, then on again",
      "  while it waits. If that still fails, the fallback from the flashing tools: hold the two bottom",
      "  side buttons while switching the radio on and keep them held until the transfer starts. Exactly",
      "  which case buttons those are is Not confirmed: check on the bench.",
      "  Keep the cable connected until the installer says the flash is done: unplugging part way through",
      "  an MCU write is the one way to leave the radio without a working application (the bootloader",
      "  itself is never overwritten). How long the flash takes is Not confirmed: check on the bench.",
      "  When it finishes, the radio restarts into Lodestone by itself."), None),

    ("after", "After the flash: wait for Lodestone's home screen",
     ("  The radio restarts on its own when the flash is done. Wait until Lodestone's home screen shows",
      "  before you go on. The cable may come back as a different port name after the restart; the",
      "  installer asks and keeps the old name unless you type c to choose again.",
      "  From here on it is safe to unplug the cable whenever the installer is not sending anything; if",
      "  you are uploading memory, leave it connected until the upload finishes."), None),

    ("upload", "The memory upload (Lodestone running)",
     ("  With Lodestone's home screen showing, the upload sends your channels, zones and settings line by line.",
      "  It stops at the first line the radio refuses (the line is printed); everything before it stayed applied.",
      "  Region and Callsign are not in the file, so set them again on the radio (0 9 4 and 0 8 6) after the upload."), None),

    ("recover", "If something failed: back to stock, step by step",
     ("  1. Leave the cable connected and the radio's battery charged.",
      "  2. From the verified backup folder, restore the stock recovery image (docs/lodestone/BACKUP.md,",
      "     \"Returning to stock\"): first the dry run, then the real flash after you type FLASH.",
      "  3. If the first reader transfer interrupted the backup, the limited bootstrap recovery in",
      "     BACKUP.md writes your original stock file back within its own bounds.",
      "  4. After the restore, the radio starts stock by itself; unplug the cable only once it does.",
      "  The recovery bundle (flash.bin, stock-restore.BTF and the rest) is what makes every failure here",
      "  recoverable: keep it outside this repository and keep a second copy offline."), None),
]


def check_ports(say, ports):
    """The cable check: list the serial ports seen (through the given listing callable), never open one."""
    found = ports()
    if found:
        say("  Serial ports seen now: " + ", ".join(found))
        return True
    for line in ("  No serial ports are visible yet. Check: the USB end is in the computer, the cable is fully home in",
                 "  the radio's socket, and the CH340 driver is installed (Windows). Unplug and replug the USB end, then",
                 "  press Enter again to re-check, or q to stop."):
        say(line)
    return False


def title(n):
    return f"Radio step {n + 1} of {len(STEPS)}: {STEPS[n][1]}"


def print_all(say=print):
    """--walkthrough-only: the whole procedure, numbered, with no questions and no port touched."""
    say("The flashing walkthrough, printed whole. Nothing here runs a command, asks a question or opens a port:")
    say("")
    for n, (sid, t, lines, _check) in enumerate(STEPS):
        say(title(n))
        for line in lines:
            say(line)
        say("")
    say("(--walkthrough-only: this was the whole procedure. Nothing was run, no port was opened, the radio was not touched.)")


class Walker:
    """Prints the steps at the right points of an install run and waits for Enter between them."""

    def __init__(self, installer):
        self.inst = installer
        self.done = set()
        self.printed = 0

    def _wait(self, q):
        """One walkthrough pause. Uses pause() when the installer was given one (tests), else stdin;
        never the installer's scripted ask() stream."""
        if getattr(self.inst, "pause", None) is not None:
            return self.inst.pause(q).strip()
        try:
            return self.inst.ask_raw(q).strip()
        except EOFError:
            return ""

    def show(self, sid):
        """Print step `sid` with no pause and no check (used where the run is already stopping)."""
        ids = [s[0] for s in STEPS]
        if sid not in ids:
            raise ValueError(f"unknown walkthrough step {sid!r}")
        n = ids.index(sid)
        _sid, _t, lines, _check = STEPS[n]
        self.inst.say("")
        self.inst.say(title(n))
        for line in lines:
            self.inst.say(line)
        self.printed += 1

    def run(self, sid, stop_note="nothing more was done"):
        """Print step `sid` (once), wait for Enter ('q' stops the installer), run its check.

        With --dry-run or --walkthrough-only the steps print but nothing waits and no check runs."""
        ids = [s[0] for s in STEPS]
        if sid not in ids:
            raise ValueError(f"unknown walkthrough step {sid!r}")
        if sid in self.done:
            return
        self.done.add(sid)
        n = ids.index(sid)
        _sid, _t, lines, check = STEPS[n]
        self.show(sid)
        if getattr(self.inst.a, "walkthrough_only", False):
            return
        if self.inst.dry:
            self.inst.say("  (dry run: no port is opened and nothing is checked.)")
            return
        while True:
            if self._wait("Press Enter to go on, or q to stop here: ") != "q":
                break
            raise self.inst.Stop(f"stopped at '{STEPS[n][1]}': {stop_note}")
        if check == "ports":
            while not check_ports(self.inst.say, self.inst.ports):
                if self._wait("Press Enter to check again, or q to stop here: ") == "q":
                    raise self.inst.Stop(f"stopped at '{STEPS[n][1]}': {stop_note}")
