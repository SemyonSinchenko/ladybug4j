# Tasks

## 1. Evidence

- [x] 1.1 Per-fork medians in the runner result; per-fork JIT tier of the hot methods, GC and safepoint time, and CPU for the measured window.
- [x] 1.2 Slow against fast fork of the bimodal queries: one cause named and fixed (F2); the slow modes persist and the rest stays open (design, Gate).

## 2. Fix

- [x] 2.1 Fix the cause, or record why it stays.

## 3. Gate

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result in design.md.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
