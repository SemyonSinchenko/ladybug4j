# Tasks

## 1. Native facts and fixtures

- [x] 1.1 Re-read every native fact in design Context at `v0.21.1` with `git show v0.21.1:` (pass order, constants, cost and estimator formulas including `cardinality_t` rounding, HyperLogLog `count()`, SIP rules and targets, filter/projection/limit/top-k pushdown, count-rel-table conditions, `LogicalDistinct` skip/limit, `LogicalCountRelTable` printing). Record each one with path, line, and text in `fixtures/native-v47/optimizer/optimizer-fixture-manifest.json` `nativeFacts`. Record any correction in design.md. Verify that `python3 tools/generate-optimizer-fixtures.py --check` validates every cited line against the tag.
- [x] 1.2 Write `tools/generate-optimizer-fixtures.py`. It builds `fixtures/native-v47/optimizer/benchmark-small-db` with the released `lbug_cli` `v0.21.1` from the benchmark schema, seeded skewed data, and at most 8 MiB. It records the asset URL and SHA-256, row and edge counts, per-column native NDV (via `EXPLAIN LOGICAL` equality-filter cardinalities through `liblbug`/`ctypes`), and `Cardinality:` lines for the fixed small-query list. Every subprocess has a timeout. Verify that `--check` regenerates equal facts and that the fixture stays within its size budget.

## 2. Storage planner statistics

- [x] 2.1 Add `storage.HyperLogLog.estimate`, a port of native `count()`. It validates register length and range and fails with a format error naming the table and column. Verify with unit tests against the manifest's native NDVs and corrupt-register cases.
- [x] 2.2 Add `RelDirectionStatistics` (`numRows`, `numActiveBoundNodes`, `maxDegree`, `boundKeysUnique`), computed from batched CSR headers with per-node-group cancellation checks and no per-node allocation. Verify that the fixture tests match the manifest edge counts and full expansion, that the header-only page counters hold, and that an allocation-budget test passes.
- [x] 2.3 Add PK index availability from `IndexDescriptor.effectiveMode`, with the `SCAN` reason and without triggering a rebuild. Verify with a test on a rebuildable, unbuilt index: mode `REBUILT`, and the governor has no reservation.
- [x] 2.4 Add `StorageContracts` support entries for the statistics, and update `docs/architecture-map.md`. Verify that `ArchitectureMapTest` and the storage tests pass.

## 3. Planner additions

- [x] 3.1 Add `OptionalLong skip/limit` to `Distinct`, with the conditional explain line and `PLANNER_OUTPUT` rejection. Verify that the 30 stage-13 goldens are byte-identical and that new validator tests cover acceptance at rewrite checkpoints and rejection at planner output.
- [x] 3.2 Add the `CountRelTable` leaf record (direction not `BOTH`, single-state count group, native printing, transparent in `encodeJoin`), and add it to `REPRESENTABLE`. Verify the construction-failure and checkpoint tests.
- [x] 3.3 Extend the `:main` test interpreter: make streaming operators and the hash-join probe pull-based, stop `Limit` early, cap distinct by skip+limit, and evaluate `CountRelTable` from edges. Verify that `PlanEquivalenceTest`, `WorkCountersTest`, and the existing interpreter tests pass unchanged, and that a new test shows `Limit 1` over a multi-match probe expands fewer edges.

## 4. Optimizer skeleton, statistics snapshot, and estimator

- [x] 4.1 Give `OptimizerPass` and `PassSequence` bodies (design D3). Add `PassContext`, `OptimizerTrace`, `OptimizedPlan`, and `Optimizer.optimize(statement, Optional<PlannerStatistics>, snapshotId)` with the D3 checkpoints. Register all 20 native passes, all placeholders at first. Verify that a test pins the pass list against the manifest's native order and that every pass has one support entry.
- [x] 4.2 Add the `PlannerStatistics` records with `StatisticsSource`, the snapshot tag, and the D2 missing/stale handling. Add a test helper that derives statistics from an `InMemoryGraph`. Verify with tests for missing, stale, and partial (no HLL) statistics and their trace lines.
- [x] 4.3 Implement `CardinalityEstimator` (identity-cached, saturating, group multipliers in the cache) and `NativeCostModel`. Verify with hand-computed formula tests, saturation tests, and fixture tests that compare estimates with the manifest's native `Cardinality:` lines.
- [x] 4.4 Add `PlannerStatisticsCollector` in `:main`: lazy, cached per storage handle, mapping storage statistics to `PlannerStatistics`. Verify that a fixture test reproduces the manifest's counts, that collection runs once, and that leases, pins, and the governor are balanced on success, failure, and cancellation.

## 5. Join order and planner prohibitions

- [x] 5.1 Implement step 0: enumerate with `CostBasedRetention(NativeCostModel)`, choose the cheapest complete plan with first-enumerated tie-break, assemble through `Planner.assemble`, report truncation in the trace, and fall back to `referenceGraphPlans` without statistics. Verify that the query-2 start node flips with reversed statistics, the tie-break test, and the result-equivalence test.
- [x] 5.2 Implement step 0b, the `SIP_RATIO` prohibitions on hash joins and intersections. Verify with an estimate-driven unit test, and check that prohibited joins still pass the checkpoints.

## 6. Rewrite passes

- [x] 6.1 Implement the `RemoveFactorizationRewriter` and `FactorizationRewriter` positions over `Factorization`. Verify that the optimized plans round-trip through strip and reconstruct.
- [x] 6.2 Implement `BoolFoldingOptimizer` with three-valued folding and `EmptyResult` replacement. Verify the contradiction, tautology, and null cases with interpreter results.
- [x] 6.3 Implement `FilterPushDownOptimizer`: push through filter, cross product, and extend; order filters by estimate; choose PK scans by index mode and remove their candidates; attach zone-map hints per `tryConvert`. Verify the query-3 PK scan (`NATIVE`, `REBUILT`, and `SCAN` fallback), the query-4 hint, the query-21 filter order, and the no-hint cases.
- [x] 6.4 Implement `ProjectionPushDownOptimizer` for scan and extend properties and hash-join build payload. Verify that query 3 no longer reads `post.ID` and that property values read decrease.
- [x] 6.5 Implement `LimitPushDownOptimizer` (pass-through operators and the distinct cap, with an overflow check). Verify the query-5 distinct limit and its interpreter result.
- [x] 6.6 Implement `HashJoinSIPOptimizer` (build-to-probe, probe-to-build with accumulate, intersect probe-to-build, target rules, extension threshold, PK-scan exclusion, and trace reasons). Verify the query-1 masks, the prohibited-join and no-target cases, and that SIP versus no-SIP results match while probe work decreases.
- [x] 6.7 Implement `TopKOptimizer`. Verify queries 11, 17, and 19 (order-by limit 1 and the reference sequence) and the limit-without-count case.
- [x] 6.8 Implement `RemoveUnnecessaryJoinOptimizer`, `RemoveUnnecessaryDistinctOptimizer`, and `RemoveUnnecessaryOrderByOptimizer` with native conditions. Verify that the distinct is removed directly over a scan and kept for query 8, the bare-scan join drop, and the order-by removal under a keyless aggregate with its limit kept.
- [x] 6.9 Implement the basic `CountRelTableOptimizer` rewrite, with placeholder sub-rules reported in the trace. Verify the `knows` direct count, and that a filtered count is not rewritten.
- [x] 6.10 Implement `ExistenceRewriter` (design D6), including the non-null proof and the decline reason. Verify the query-30 shape and trace, the results of queries 21–30 with and without matches, the query-30 edge-expansion saving, and the nullable-count decline.
- [x] 6.11 Implement estimate attach on the final plan. Verify that every operator has an estimate line and that hand-computed final costs hold end to end for scan, extend, hash-join, intersect, cross-product, and limit plans.

## 7. Integration evidence and metadata

- [x] 7.1 Add the benchmark optimization tests in `:main`: all 30 queries optimize at `PHYSICAL_MAPPING` with fixture statistics; optimized and reference results agree on seeded graphs; output is deterministic under repeated and concurrent runs with a bounded executor and timeouts; the no-statistics join encoding equals the reference. Verify that the tests pass.
- [x] 7.2 Add the work-savings report test, with a reviewed golden of per-query counters and per-operator rows, and a recorded reason per regression in any total. Verify strict savings for queries 3, 21, 26, and 30, and that a perturbed golden fails.
- [x] 7.3 Update `OptimizerContracts` and `PlannerContracts`, the placeholder audit, `docs/architecture-map.md`, and the regenerated `support-matrix.json` and `build-manifest.json`, and check that the dependency-edge table is unchanged. Verify that `ProposalPlaceholderAuditTest`, `OwnershipMetadataTest`, `ArchitectureMapTest`, and `DependencyScannerTest` pass.
- [x] 7.4 Run the gates: `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`. Verify that all pass. Report that no SF1 or AWS benchmark was run.

## Workflow follow-up

- Archive the change once review is satisfied, syncing the three spec deltas.
- Deliver the implementation, fixtures with manifests, archived documents, and regenerated matrices in one atomic commit from the host, and verify that the committed tree builds on its own.
