# Tasks

## 1. Implementation

- [x] 1.1 Lazy tail and bounded reset in `ValueVector`, with fill-on-exposure in every raw offset accessor.
- [x] 1.2 Tests: monotonic offsets for every window after single-row appends, entry writes per single-row append independent of capacity, every existing UTF-8 test.

## 2. Gate

- [x] 2.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result in design.md (design, Result).

## 3. Archive

- [x] 3.1 Archived without syncing the delta: the mechanism lost its gate and was reverted (design, Result).
