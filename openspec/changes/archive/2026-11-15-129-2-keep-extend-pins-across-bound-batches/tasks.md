# Tasks

## 1. Window

- [x] 1.1 Keep the expansion's pins across consecutive bound batches of one CSR node group, at most 64; return them on a group change, the 64th batch, failure and close; tests for page reuse across bound batches, pin release on each bound, and the small-cache tests.

## 2. Gate

- [x] 2.1 Add `gate-129-2` to the kit; run `checkFormat`, `check` and `git diff --check`; run the gate; record the result.

## 3. Archive

- [x] 3.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
