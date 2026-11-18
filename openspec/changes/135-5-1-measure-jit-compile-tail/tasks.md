# Tasks

## 1. Runner

- [ ] 1.1 Record compilation time per fork (warm-up, last window, measured window) and the C2 count where available (D1); runner tests.
- [ ] 1.2 End warm-up only on a stable and quiescent window; record the failing condition at the maximum; runner tests with a stub compile counter.
- [ ] 1.3 Session kit: two CPUs for 1-worker cells (D2); update the runner help and the kit's documentation of cells.

## 2. Evidence

- [ ] 2.1 Run D3 on AWS; record the spreads, warm-up times and measured-window compile times in design.md.

## 3. Finish

- [ ] 3.1 Run `checkFormat`, `check`, `git diff --check`.
- [ ] 3.2 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
