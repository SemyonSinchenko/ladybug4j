# Tasks

## 1. Analysis

- [x] 1.1 For q17, q29, q03 and q09: Ladybug4j `EXPLAIN` and profile against native `PROFILE` at SF0.1 and SF1; the scaling operator; native facts verified in the pinned source and recorded under `fixtures/native-v49/provenance/`.

## 2. Fixes

- [x] 2.1 One-row node lookup for `QUERY_PRIMARY_KEY_LOOKUP` (q17, q03; design D6); storage, conformance and operator tests (the plan is unchanged, so no golden changes).
- [x] 2.2 q29: no plan change (maintainer decision 2026-11-15, design D4).
- [x] 2.3 q03 is covered by 2.1; q09's secondary ART index scan goes to a new change (design D4).

## 3. Gate

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
