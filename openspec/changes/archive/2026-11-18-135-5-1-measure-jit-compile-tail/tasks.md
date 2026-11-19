# Tasks

## 1. Runner

- [x] 1.1 Record compilation time per fork (warm-up, measured window) and the C2 count where available (D1); runner tests.
- [x] 1.2 End warm-up only on a stable and quiescent window; record the failing condition at the maximum; runner tests with a stub compile counter.
- [x] 1.3 Session kit: two CPUs for 1-worker cells (D2) — implemented for D3 (c), then dropped by the D3 decision; the kits' warm-up maximum rises to 60 s instead.

## 2. Evidence

- [x] 2.1 Run D3 on AWS; record the spreads, warm-up times and measured-window compile times in design.md.

## 3. Finish

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`.
- [x] 3.2 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
