# Tasks

## 1. Planning

- [x] 1.1 Secondary indexes in planner statistics; the filter push-down rewrite; the logical validator accepts `SECONDARY_INDEX_SCAN`; unit tests over in-memory tables and plan goldens.

## 2. Execution

- [x] 2.1 The `SecondaryIndexScan` operator and its mapping; native-equality tests on the LDBC regression set at SF0.1; allocation budget; support entry.

## 3. Gate

- [x] 3.1 Add `gate-129-3`; run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
