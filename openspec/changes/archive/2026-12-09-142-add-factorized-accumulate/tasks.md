## 1. Factorized table and collector

- [x] 1.1 `FactorizedTable`: the worker-local tuple buffer (flat payloads, then each list group's start and count as `INT64`) and one list buffer per unflat group, with the shape record that maps payloads to buffers and columns; close releases every buffer (design D1)
- [x] 1.2 `ResultCollector`: an accumulate with a factorized shape appends one tuple per input batch (lists once, the tuple row repeated per multiplicity and per payload-less group's count, nothing for a batch with an empty group); its shared state publishes and closes `FactorizedTable`s; it counts no `FLATTENED_ROWS`, one-group accumulates included (D1, D2, D5)
- [x] 1.3 `PhysicalMapper.accumulate`: build the shape when the payloads go to several output chunks, checking that each list chunk is fed by one unflat input group and the single-state chunk only by flat or single-state groups; `expressionsScan` maps its columns to tuple-buffer columns and rejects a list column as a planner invariant violation (D1, D4)
- [x] 1.4 Planner (D4, maintainer decision 2026-12-09): the logical `Accumulate` carries its flat expressions, `FlattenRules` flattens them with `FlattenAll`, and `Subqueries`/`Planner` build correlated accumulates with them; the `planner/optimizable-plan` round-trip scenario and its test

## 2. Scan

- [x] 2.1 `FactorizedTableScan`: the range dispenser keeps one cumulative count per worker table instead of per-range arrays; morsels of consecutive stored tuples holding about one vector of rows over a factorized table, one tuple per batch, the flat payloads into the single-state chunk and each list into its chunk, pieces of the chunk capacity through an odometer when a list is longer; the null row of an empty optional accumulate unchanged (D3)
- [x] 2.2 Support scope texts of `FACTORIZED_ACCUMULATE` and `FACTORIZED_TABLE_SCAN`, `describe()` texts; regenerate `support-matrix.json`, `build-manifest.json` and the affected goldens (D5, D6)

## 3. Tests

- [x] 3.1 Processor/pipeline tests: flat plus unflat and two unflat groups with 1 and 3 workers, multiplicity 2, empty groups, lists longer than the scan pipeline's chunks, one batch per stored tuple, zero flattened rows in the accumulate's profile
- [x] 3.2 Expressions scan over a factorized outer accumulate: the chained correlated optional legs of `OptionalMatchQueriesTest` and `GraphValueCompatibilityTest` (a list column is unreachable once the accumulate keeps its flat expressions; the mapper's check stays as an invariant)
- [x] 3.3 Allocation budget (`@Tag("allocation")`) of the factorized append and scan per extra batch; `FactorizedTable` in `HotMethodSizeArchitectureTest`
- [x] 3.4 Existing WITH, SIP and optional-leg tests stay green

## 4. Gates

- [x] 4.1 `checkFormat`, `check` (on AWS), `git diff --check`, `openspec validate`
- [x] 4.2 The change 47 compatibility check on SF0.1 (all 30 queries, q30 included) and LDBC q30 at SF0.1 and SF1 against the base tree and native in one AWS session; results recorded in this design
