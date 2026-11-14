# Tasks

## 1. Diagnosis

- [x] 1.1 Reproduce both slow modes on the laptop with JFR compiler events (D3); record the trap and inlining evidence in design.md.

## 2. Kernel loops (D1, D2)

- [x] 2.1 Allocate validity and selection bitmaps with 8 readable zero bytes past the last word; keep export lengths and tail-bit rules; add tests for owned, sliced and foreign bitmaps.
- [x] 2.2 Move the byte-wise tail of `Validity.loadWord` out of every dense loop; regenerate the kernels; run the generated-vs-scalar and kernel tests.
- [x] 2.3 Audit the helpers inlined into dense loops (D2) and fix every loop-internal rare branch; record the list in design.md.
- [x] 2.4 Fix the second mode if D3 attributes it; otherwise record the evidence and propose a follow-up to the maintainer.

## 3. Runner and guard (D4-D6)

- [x] 3.1 Add the JIT facts and the recompilation-storm flag to the worker, the result document, the help text and the native runner (null); regenerate the native samples; add tests.
- [x] 3.2 Sum context switches over every thread; add tests with a missing and a vanishing thread.
- [x] 3.3 Add the JIT stability guard test (D6), with a 120 s bound; show it fails on the 124.10 tree.
- [x] 3.4 Add the storm table to `checkpoint2.py report` and its self-test.

## 4. Gate (D7, at most 60 minutes on AWS)

- [x] 4.1 Add profile `gate-124-11` to `checkpoint2.py`, dry-run it on the laptop.
- [x] 4.2 Run `checkFormat`, `check` and `git diff --check`; run the gate on one instance from the maintainer; record the result in design.md.

## 5. Archive

- [x] 5.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced. The maintainer commits from the host.
