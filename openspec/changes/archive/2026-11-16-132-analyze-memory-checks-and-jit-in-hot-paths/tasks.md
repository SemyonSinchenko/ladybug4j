# Tasks

## 1. Analysis

- [x] 1.1 Focused JMH cases for the top loops of the 124.15 profiles; `perfasm` and `PrintInlining` per case; record which checks stay in each loop and why. Done with async-profiler leaf frames and `BitUnpackBenchmark` (design F1, X2); no `perfasm` (no hsdis on the host).
- [x] 1.2 Segment kinds per hot call site (native, heap, read-only, slices); megamorphic sites and per-access slices.
- [x] 1.3 JIT behaviour report per LDBC query (D3).
- [x] 1.4 Per-JVM slow modes: not named in this change; the bimodal medians are recorded as open (design F4).

## 2. Fixes

- [x] 2.1 Fix the loops the analysis justifies, each with its before/after record (D2) and a guard test where observable.

## 3. Gate

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result and the decision records in design.md.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
