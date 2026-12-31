# Tasks

- [x] 1. Warm-in: `MeasuredStageTap` and `AdaptiveRegionState` keep each path's first timed batch out
  of the path choice and time each path's second batch.
- [x] 2. Decay once per morsel: `PathChoice.endMorsel()` decays both paths at every morsel end of a
  tap or region, also when the boundary flush is empty (fix after the session B gate: q2 lock-in);
  `add(path, nanos, units)` only accumulates.
- [x] 3. Tests: warm-in, per-morsel decay; exploring-morsel counts updated.
- [x] 4. AWS gate (stacked session B) and its result in this design (failed: q2 lock-in, cause found).
- [x] 4a. AWS rerun of the 411-18 cells with the fix (types filters, q2, LSQB/LDBC regression):
  q2 and the regression pass; i8/u8 stay with draft 446.
- [ ] 5. Full gates (`checkFormat`, `check`, `slowCheck`) and archive.
