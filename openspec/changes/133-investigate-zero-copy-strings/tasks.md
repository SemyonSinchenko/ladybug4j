# Tasks

## 1. Investigation

- [ ] 1.1 Inventory every consumer of string vectors (kernels, hash, sort keys, export, row buffers) and what each needs from the layout.
- [ ] 1.2 Prototype options A, B and C on the scan-filter-hash path (D1); JMH time, allocation and pin counts.
- [ ] 1.3 Lifetime analysis for the page-referencing options (D2), with tests of eviction and fingerprint failure on the prototype.

## 2. Decision

- [ ] 2.1 Record the decision (D3) and the follow-up scope; present it to the maintainer.

## 3. Archive

- [ ] 3.1 Remove prototype code that does not ship; regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
