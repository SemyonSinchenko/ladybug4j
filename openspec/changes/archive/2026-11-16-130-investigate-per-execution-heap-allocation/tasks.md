# Tasks

## 1. Inventory

- [x] 1.1 Profile allocation for all LDBC queries at SF0.1 and SF1, 1 and 4 workers; record the per-site table in design.md.

## 2. Fixes

- [x] 2.1 Semi masks as governed off-heap bitmaps with the `Validity` word helpers; focused JMH against the heap mask; tests for masks across morsels, workers and cancellation.
- [x] 2.2 Reuse or remove the per-execution sites of the inventory (profiles, scan scratch, key state, page-sized buffers, region chunk zero-fill); tests.
- [x] 2.3 Add the per-execution heap budget to the allocation-budget tests (SF0.1 and SF1 fixtures of the same plan).

## 3. Gate

- [x] 3.1 Add the gate profile; dry-run it; run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
