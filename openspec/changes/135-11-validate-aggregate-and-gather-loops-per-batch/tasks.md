# Tasks

## 1. Analysis

- [ ] 1.1 Design: per-value checks of `offerAll`/`offer*` and `writeStringWindow`/`commitUtf8`, from the change 135.10 profiles and a local `perfasm` or JIT log of one typed `medium` aggregation and q19; the batch-level replacement for each; which spec takes the gather requirement.

## 2. Aggregate update

- [ ] 2.1 Per-batch resolution of entry columns and regions, word-wise validity, one bounds and session check; raw index loops with per-type methods; branch-free no-null path.
- [ ] 2.2 Differential tests against the row reference (nulls, all-null, empty, sliced, misaligned, multiplicity above one); allocation-budget test; JIT guard entry.

## 3. String payload gather

- [ ] 3.1 Window-level sizing, bulk copies and one offset commit per window; zeroing only of unwritten bytes.
- [ ] 3.2 Tests for nulls, empty strings, long strings, window boundaries and growth; allocation-budget test.

## 4. Gate and finish

- [ ] 4.1 Instructions per input value before and after; AWS gate with the change 135.10 kit (typed `medium` aggregation, LDBC SF0.1 and SF1, against native); record in design.md.
- [ ] 4.2 Spec deltas; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
