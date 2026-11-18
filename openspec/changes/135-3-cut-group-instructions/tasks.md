# Tasks

## 1. Steps

- [ ] 1.1 G1 key compare: per-batch variant, has-nulls flag, inlinable per-type methods; tests (equality semantics for every key type, nulls, multi-column keys) and an allocation budget.
- [ ] 1.2 G2 aggregate update: inlinable per-type updates, the multiplicity-1 no-null batch variant; tests against the scalar oracle.
- [ ] 1.3 G3 entries as primitive offsets; tests.
- [ ] 1.4 Instructions per input row in the kit (spec delta).

## 2. Gate

- [ ] 2.1 Run the D1 gate per step on AWS; keep or revert; record the results.
- [ ] 2.2 Run `checkFormat`, `check`, `git diff --check`.

## 3. Archive

- [ ] 3.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
