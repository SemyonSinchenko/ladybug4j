# Tasks

## 1. Vectors (D1, D2)

- [ ] 1.1 Track the written validity range and make `resetForReuse` proportional to it; tests for unwritten, partly written and full vectors, nullable and not.
- [ ] 1.2 Make `view()` and `openWriteView` return refilled per-vector shells; tests for reuse, refill after mutation, nested views, and failed checks.

## 2. Extend (D3, D4)

- [ ] 2.1 Make `OUTPUT_ROWS` accounting constant-time for single-domain chunks; test both paths equal.
- [ ] 2.2 Feed `RelTableScanState.init` the whole unflat bound selection, grouped by bound table, without flattening; keep the flat path.
- [ ] 2.3 Handle optional-match null bound IDs, several relationship tables, semi-masks and multiplicity; add tests for each.
- [ ] 2.4 Audit consumers of packed descriptors for one-parent assumptions; add many-parent tests for filter, projection, aggregate, hash-join probe and limit.

## 3. Evidence (D5)

- [ ] 3.1 Allocation-budget tests: zero objects per bound node, a documented constant per batch, equal for full and one-row batches.
- [ ] 3.2 Flattened-equivalence tests over typed extend, the fan-out ladder queries at reduced size, and LDBC fragments.

## 4. Gate (D6, at most 60 minutes on AWS)

- [ ] 4.1 Add profile `gate-124-12` to `checkpoint2.py`; dry-run it on the laptop.
- [ ] 4.2 Run `checkFormat`, `check` and `git diff --check`; run the gate on one instance from the maintainer; record the fit and the gaps in design.md.

## 5. Archive

- [ ] 5.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced. The maintainer commits from the host.
