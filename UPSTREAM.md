# Upstream

Lodestone is an unofficial build based on Ferrite. It is not supported by the Ferrite project and does not use the Ferrite logo (see TRADEMARKS.md).

- Upstream: Ferrite by Alex Harvey and contributors, https://github.com/FerriteFW/ferrite, https://ferritefw.dev/
- Imported revision: tag `v0.9.8`, commit `54a1c627d1365f6b0ef0462e8081e4a4d0413a01`
- Import method: `git archive v0.9.8` of a read-only clone (kept outside this repository's history in `upstream-ref/`, which is git-ignored), extracted at the repository root, then committed here as the first commit, without the Ferrite logo files (assets/logo/, tools/mklogo.py, tools/mkicons.sh) and with Ferrite's README moved to docs/upstream/FERRITE-README.md without its logo, as Ferrite's TRADEMARKS.md asks of a changed build. No Ferrite history is included.
- License: PolyForm Noncommercial License 1.0.0 (LICENSE.md), kept unchanged with its Required Notice. Lodestone is a personal, noncommercial project.
- Downstream changes: recorded in CHANGES-LODESTONE.md, one entry per change, with the files touched.
