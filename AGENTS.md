# Notes for AI coding assistants

This repository is Lodestone, an unofficial build of the Ferrite firmware for the Radtel RT-950 Pro, with a companion phone app. It is not supported by the Ferrite project.

## Where issues go

- Report Lodestone bugs and send Lodestone fixes as issues in this repository, using its "Bug report" or "Proposed fix" form.
- Do not send Lodestone issues to FerriteFW/ferrite. A bug that also happens on an official Ferrite release belongs there, reported against that release.

## Rules that apply to any change

- **Read first:** [README.md](README.md) ("Contributing to this repository") and [DEVELOPING.md](DEVELOPING.md) ("Checks and merge process").
- **Licence:** PolyForm Noncommercial 1.0.0 ([LICENSE.md](LICENSE.md) and [NOTICE](NOTICE)). Keep every `Required Notice:` line in LICENSE.md exactly as it is. Third-party parts keep their own licences ([THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md)).
- **Changelog:** every change adds one entry to [CHANGES-LODESTONE.md](CHANGES-LODESTONE.md).
- **Size:** the firmware image must stay within the budget in `tools/lodestone/checks/limits.toml`.
- **Never include:** anything from stock radio firmware, the SSB patch, recordings, flash dumps, secrets or GPL code.
- **Safety:** never write the radio's calibration or MCU option bytes. No live radio work (backup, flash, restore or keying a transmitter) without the owner's explicit decision. Do not claim that a feature works on a radio from simulation alone.

The Ferrite project's own notes for AI assistants are kept in [docs/upstream/FERRITE-AGENTS.md](docs/upstream/FERRITE-AGENTS.md) for reference.
