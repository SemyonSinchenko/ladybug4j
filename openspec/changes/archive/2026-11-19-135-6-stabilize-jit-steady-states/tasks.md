# Tasks

## 1. Attribution

- [x] 1.1 Run D1 (AWS, eight forks, OSR off, compilation logs); record the second cause in design.md.

## 2. Restructuring

- [x] 2.1 Restructure `HashTable$WorkerPartitions.appendEntries` and `Column.resolveDenseRanges` (D2) with result-equivalence tests.
- [x] 2.2 Add the JIT guard test (spec delta).

## 3. Gate

- [x] 3.1 Run the D3 gate on AWS with OSR on, under change 135.5.1's measurement (after 135.5.1 is archived); record the fork spreads and medians.
- [x] 3.2 Run `checkFormat`, `check`, `git diff --check`.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
