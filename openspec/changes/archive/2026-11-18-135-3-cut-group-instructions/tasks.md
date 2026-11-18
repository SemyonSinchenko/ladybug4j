# Tasks

## 1. Steps

- [x] 1.1 Attribution on the current tree (design D1).
- [x] 1.2 Step 1, G1 (design D2.1): key words in the worker directory, word compare for calls without null keys, null-key mark; tests (every word-eligible key type, two-column keys, calls with and without nulls, growth, constant hash, a null-key entry ahead of an equal value, the mark across growth).
- [x] 1.3 Step 2, G3 and G2 (design D2.2): entry slots with `locateAll`, the seen bit set only when unset; aggregate tests against the existing oracles; allocation budgets unchanged.
- [x] 1.4 Instructions per input row of typed `group` in the kit (`instructions.py`, spec delta).

## 2. Gate

- [x] 2.1 Run the D3 gate per step on AWS; keep or revert; record the results (design D5).
- [x] 2.2 Run `checkFormat`, `check`, `git diff --check`.

## 3. Archive

- [x] 3.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
