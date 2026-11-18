# Tasks

## 1. Count

- [x] 1.1 Add the per-execution shared-arena counters (D1); measure q03, q09, q21, q29 at SF0.1 and SF1 locally (counts, not times); record the driving quantity and call sites in design.md.
- [x] 1.2 Present D1 and the fix options to the maintainer; record the choice (D2).

## 2. Fix

- [x] 2.1 Implement the chosen fix with the invariant test (spec delta) and ownership tests (close order, failure, cancellation).

## 3. Gate

- [x] 3.1 Run the D3 gate on AWS; record the result in design.md.
- [x] 3.2 Run `checkFormat`, `check`, `git diff --check`.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
