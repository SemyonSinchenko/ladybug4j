# Tasks

## 1. Analysis

- [ ] 1.1 Focused JMH cases for the top loops of the 124.15 profiles; `perfasm` and `PrintInlining` per case; record which checks stay in each loop and why.
- [ ] 1.2 Segment kinds per hot call site (native, heap, read-only, slices); megamorphic sites and per-access slices.
- [ ] 1.3 JIT behaviour report per LDBC query (D3).
- [ ] 1.4 Per-JVM slow modes: compare slow and fast forks of the bimodal queries (LDBC SF1 one worker, typed `es-extend`) until the cause is named.

## 2. Fixes

- [ ] 2.1 Fix the loops the analysis justifies, each with its before/after record (D2) and a guard test where observable.

## 3. Gate

- [ ] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result and the decision records in design.md.

## 4. Archive

- [ ] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
