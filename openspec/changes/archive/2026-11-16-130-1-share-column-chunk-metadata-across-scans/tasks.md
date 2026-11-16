# Tasks

## 1. Shared metadata

- [x] 1.1 Split the immutable column-chunk metadata from the per-scan reader state; build it once per chunk per database; tests for concurrent first use, every column form, and failure paths.
- [x] 1.2 The second-open heap test and the same-rows test (design D3).

## 2. Gate

- [x] 2.1 Add the gate profile; run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 3. Archive

- [x] 3.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
