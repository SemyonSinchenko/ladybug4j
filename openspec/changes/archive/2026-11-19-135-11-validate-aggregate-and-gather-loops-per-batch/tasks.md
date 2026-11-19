# Tasks

## 1. Analysis

- [x] 1.1 Design: per-value checks of `offerAll`/`offer*` and `writeStringWindow`/`commitUtf8`, from the change 135.10 profiles and a local `perfasm` or JIT log of one typed `medium` aggregation and q19; the batch-level replacement for each; which spec takes the gather requirement.

## 2. Aggregate update

- [x] 2.1 One-entry `MIN`/`MAX` and floating `SUM`/`AVG`: entry state read once per batch into locals, the single-row step applied in row order, one write; argument read through local segment copies (also integer `SUM`); per-bit validity kept (design D2).
- [x] 2.2 Differential tests (batched against single-row updates over several batches: nulls, NaN, signed zeros, ties, long strings, sparse positions, multiplicity above one), mutation-checked; allocation-budget test now covers the string batch path; JIT guard not extended (design D3).

## 3. String payload gather

- [x] 3.1 Chunk segments looked up once per run of refs; unmatched rows' offsets in call-free loops; `commitUtf8` on a local segment; zeroing not in the gather (design D1).
- [x] 3.2 Tests for nulls, empty strings, long strings, chunk runs and unmatched rows before, between and after matches, mutation-checked; allocation-budget test.

## 4. Gate and finish

- [x] 4.1 Instructions per input value before and after (not measured; profiles instead, design Results); AWS gate with the change 135.10 kit (typed `medium` aggregation, LDBC SF0.1 and SF1, against native); record in design.md.
- [x] 4.2 Spec deltas; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
