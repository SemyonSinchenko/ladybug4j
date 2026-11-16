# Tasks

## 1. Investigation

- [x] 1.1 Inventory every consumer of string vectors (kernels, hash, sort keys, export, row buffers) and what each needs from the layout.
- [x] 1.2 Prototype options A, B and C on the scan-filter-hash path (D1): not built; the measured bounds (design E1, E2) put every option's gain below its cost, recorded in the decision.
- [x] 1.3 Lifetime analysis for the page-referencing options (D2): on paper only (design E3, Decision), no prototype to test.

## 2. Decision

- [x] 2.1 Record the decision (D3) and the follow-up scope; present it to the maintainer.

## 3. Archive

- [x] 3.1 Remove prototype code that does not ship; regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
