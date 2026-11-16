# Tasks

## 1. Decision

- [x] 1.1 The maintainer answers change 131 D6's fingerprint-check question; record it in design.md (D1: opt-in exclusive reads).
- [x] 1.2 The `exclusiveReads` option: a reference-counted shared lock per database, the fallback without it; tests for both modes, concurrent queries, fallback, and release on failure and cancellation.
- [x] 1.3 Maintainer follow-up: validate once per query in every mode; remove the checks before each batch and before end of stream; update the support-matrix scope and the tests that pinned mid-stream failure.

## 2. Reuse

- [x] 2.1 Pooled worker result sets (design D3): implemented, measured on AWS (1.037 slower on minimums), and removed on the maintainer's decision.
- [x] 2.3 Targeted cuts (design D3): no second zeroing of region members; growable aggregate-scan entries; pending-artifact siblings derived once.
- [x] 2.2 The fixed-cost budget test: dropped with the pool (design D3); the gate measures fixed cost.

## 3. Gate

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result (design D4). `check` passes except the pre-existing `checkDatasetManifest`; `:main:test` alone takes about 8 of its 10 minutes and exceeds them under full-check load.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
