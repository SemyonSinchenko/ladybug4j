# Tasks

## 1. Attribution and decision

- [x] 1.1 Per-operator cost per bound node above the extend against native `PROFILE` (D1); record the table.
- [x] 1.2 Choose model A or B (D2); for B, present the scope to the maintainer before 2.1.

## 2. Implementation

- [x] 2.1 Implement the chosen model; unit tests over in-memory tables, plan goldens, native equality on the LDBC, typed and fan-out sets, allocation budgets.

## 3. Gate

- [x] 3.1 Run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
