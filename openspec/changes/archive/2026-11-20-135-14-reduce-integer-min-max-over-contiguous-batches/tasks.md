# Tasks

## 1. Reduction

- [x] 1.1 `offerAll` over `INT8`-`UINT64`: a branch-free batch extreme, one replace-if-better step per batch; contiguous no-null rows loop over the row range.
- [x] 1.2 Differential test against single-row updates over every integer width, signed and unsigned, extremes and ascending values, contiguous, single-row and gapped null-free batches (the nullable path keeps change 135.11's test); mutation-checked.

## 2. Gate and finish

- [x] 2.1 AWS gate: typed `medium` against native with the change 135.10 kit; record in design.md.
- [x] 2.2 Spec delta; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
