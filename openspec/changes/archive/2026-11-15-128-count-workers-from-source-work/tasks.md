# Tasks

## 1. Rule

- [x] 1.1 Report exact work from the counted sources; replace the morsel term with `ceil(work / W)`; tests for both morsel regimes, count-less sources and the root hand-off size.
- [x] 1.2 Replace the allowlist entry with `scheduler.rowsPerWorker`; tests.

## 2. Gate

- [x] 2.1 Add `gate-128` to the kit; dry-run it.
- [x] 2.2 Run `checkFormat`, `check` and `git diff --check`; run the gate; set W; record it in design.md.

## 3. Archive

- [x] 3.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
