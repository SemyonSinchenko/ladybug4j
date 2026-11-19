# Tasks

## 1. Analysis

- [ ] 1.1 Instructions per input row, Ladybug4j and native, for top-k, aggregation (after change 135.11), grouping, distinct and the hash-join probe on typed `medium`; per-row work from `perfasm` or JIT logs; design D1 lists the causes per operation with their shares.
- [ ] 1.2 Design: the changes per operation and their targets (the maintainer accepts or narrows them).

## 2. Loops

- [ ] 2.1 Top-k: per-batch key normalization into a reused buffer, a per-batch heap-bound filter, word-wise fixed-width comparison.
- [ ] 2.2 Grouping and distinct: one per-batch loop hashing, locating and comparing fixed-width key words.
- [ ] 2.3 Hash-join probe: the same where 1.1 shows a per-row cost above native's; otherwise recorded.
- [ ] 2.4 Tests per operation: differential against the row reference, allocation budget, `HotLoopJitTest` entries.

## 3. Gate and finish

- [ ] 3.1 Instructions per input row before and after; AWS gate with the change 135.10 kit (typed `medium` and `large`, LDBC SF0.1 and SF1, against native); record in design.md.
- [ ] 3.2 Spec deltas; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
