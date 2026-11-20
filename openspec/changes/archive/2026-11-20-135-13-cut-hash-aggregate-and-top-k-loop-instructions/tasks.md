# Tasks

## 1. Analysis

- [x] 1.1 Per-row work of top-k, aggregation (after change 135.11), grouping, distinct and the hash-join probe on typed `medium` from the change 135.11 gate's profiles; design D1 lists the causes per operation with their shares. Instructions per input row, Ladybug4j and native, measured with the gate (3.1).
- [x] 1.2 Design D2: the changes per operation, and what stays unchanged with the reason (taken autonomously under the maintainer's 2026-11-19 authorization; the maintainer may narrow them).

## 2. Loops

- [x] 2.1 Top-k: a per-batch boundary pre-filter over the leading fixed-width key, comparing the normalized value as one word before any key is encoded; the record filter decides ties. Floating order-key normalization made branch-free (design D2).
- [x] 2.2 Grouping: grouped `MIN`/`MAX` per state area over the fixed-width types; positions filled per selection form for the aggregate worker and the order-by sink. The hash table's locate and compare stay as they are (design D2).
- [x] 2.3 Hash-join probe: not in any top frame (design D1); recorded, no change.
- [x] 2.4 Tests per operation: pre-filter property test, per-area differential test, `fillPositions` test, allocation budgets, `HotLoopJitTest` entries; each new test mutation-checked.

## 3. Gate and finish

- [x] 3.1 Instructions per input row before and after; AWS gate with the change 135.10 kit (typed `medium` and `large`, LDBC SF0.1 and SF1, against native); record in design.md.
- [x] 3.2 Spec deltas; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
