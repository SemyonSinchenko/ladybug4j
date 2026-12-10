## 1. Functions

- [x] 1.1 `CONCAT` and `CONCAT_WS` over `ArgumentAccess`, binder casts and `concat_ws` checks (D1)
- [x] 1.2 `STRING_SPLIT` and aliases through `ListWriter.appendText` (D2)
- [x] 1.3 `LEVENSHTEIN` with `DistanceScratch` (D3)
- [x] 1.4 Descriptors, implementation codes, registry, contract text, version and fingerprints

## 2. Tests

- [x] 2.1 `ConcatSplitDistanceQueryTest`: native values and errors, columns in every mode with 1 and 4 workers
- [x] 2.2 `TextAllocationBudgetTest` for the four kernels
- [x] 2.3 Binder corpus entries captured from native

## 3. Gates

- [x] 3.1 Support matrix, build manifest, goldens, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
