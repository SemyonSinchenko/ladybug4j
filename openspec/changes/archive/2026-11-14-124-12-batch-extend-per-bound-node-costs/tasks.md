# Tasks

## 1. Vectors (D1, D2)

- [x] 1.1 Track the written validity range and make `resetForReuse` proportional to it; tests for unwritten, partly written and full vectors, nullable and not.
- [x] 1.2 Make `view()` and `openWriteView` return refilled per-vector shells; tests for reuse, refill after mutation, nested views, and failed checks.

## 2. Extend (D3, D4)

- [x] 2.1 Check `OUTPUT_ROWS` accounting: already one multiplication per scope chunk over stored counts (D3); no change.
- [x] 2.2 Cut the per-call work of the flat extend path (D4 as revised): a one-position `init` without the walk and the sort, per-chunk checks once, and what the laptop profile of the degree-1 bucket attributes; record the shares in design.md.
- [x] 2.3 Keep optional-match null bound IDs, several relationship tables, semi-masks and multiplicity unchanged; run their existing tests.
- [x] 2.4 Record the multi-parent finding and the proposed follow-up in design.md (D4).

## 3. Evidence (D5)

- [x] 3.1 Allocation-budget tests: zero objects per bound node, a documented constant per batch, equal for full and one-row batches.
- [x] 3.2 Equivalence: the fan-out ladder queries at reduced size and the existing extend, LDBC-fragment and compatibility tests give unchanged results.

## 4. Gate (D6, at most 60 minutes on AWS)

- [x] 4.1 Add profile `gate-124-12` to `checkpoint2.py`; dry-run it on the laptop.
- [x] 4.2 Run `checkFormat`, `check` and `git diff --check`; run the gate on one instance from the maintainer; record the fit and the gaps in design.md.

## 5. Archive

- [x] 5.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced. The maintainer commits from the host.
