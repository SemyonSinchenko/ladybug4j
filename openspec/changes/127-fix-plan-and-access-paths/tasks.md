# Tasks

## 1. Analysis

- [ ] 1.1 For q17, q29, q03 and q09: Ladybug4j `EXPLAIN` and profile against native `PROFILE` at SF0.1 and SF1; the scaling operator; native facts verified in the pinned source and recorded under `fixtures/native-v49/provenance/`.

## 2. Fixes

- [ ] 2.1 Neighbour property reads by offset (q17); plan golden and unit tests.
- [ ] 2.2 Selective-side extension (q29); plan golden and unit tests.
- [ ] 2.3 Fixes for q03 and q09 as the analysis finds them.

## 3. Gate

- [ ] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [ ] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
