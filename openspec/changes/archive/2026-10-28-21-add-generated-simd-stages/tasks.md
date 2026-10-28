# Tasks

## 1. Feasibility, wiring, and region description

- [x] 1.1 Extend the spike with a Janino 3.1.12 class that uses raw `VectorSpecies`/`VectorMask` with `LongVector`/`IntVector` `compare`, `VectorMask.fromLong`, `indexInRange` tails, and `fromMemorySegment` little-endian loads, under the production flags. Record in design.md implementation notes which constructs Janino accepts and which need a `codegen.runtime.VectorOps` helper (design D6). Verify with a spike test that the compiled class equals a scalar loop on full, tail, and sliced segments.
- [x] 1.2 Add `janino` and `:expression`/`:function` dependencies to `:codegen`, and add `codegen → expression, function` to `main/src/test/resources/dependency-edges.json` (design D1). Verify that `DependencyScannerTest` and `ArchitectureMapTest` pass.
- [x] 1.3 Make `ExpressionStageRegion` carry its ordered filter/projection steps, filter row domains, and output scopes, built in `PhysicalMapper.expressionStages` (design D1). Verify with mapper tests that regions of the benchmark plans carry the same predicates and computed targets as their `Filter`/`Projection` operators, and that `PhysicalPlan.explain()` goldens are unchanged.
- [x] 1.4 Add the processor seam `RegionStage` and `StageBindings`, carry bindings in `ExecutionContext`, and make `Task.runWorker` substitute a bound region's local state for its operators (design D1). Verify with a processor test using a test `RegionStage` that delegates to scalar evaluators: results, per-operator profile rows, and cleanup equal the unbound run for 1 and 4 workers, and an empty binding changes nothing.

## 2. Stage IR and classification

- [x] 2.1 Implement `StageIR`, `StageIRBuilder`, validation, constant slots, and the canonical rendering (design D2), replacing the placeholder interface. Verify with unit tests: every benchmark region lowers; a type mismatch, a cross-domain unflat input, and a bad slot type fail validation before rendering; two regions differing only in literal values have equal canonical forms; within-step CSE never merges across filters.
- [x] 2.2 Implement `SpeciesPolicy` and `Capabilities.classify` (design D3, D9). Verify with table-driven tests over every implemented kernel descriptor under 128-, 256-, 512-bit and no-vector policies, the flat/`SCALAR_BATCH` rule, the synthetic side-effect descriptor, and an unknown encoding.
- [x] 2.3 Implement block/island partitioning with liveness, scratch materialization, working masks, and scalar-order placement of fallible nodes (design D4). Verify with unit tests on the island-between-blocks shape, a two-filter region with a fallible second filter, and a multi-domain region, checking the materialized set and that no value is materialized when a region is one block.

## 3. Rendering, compiling, and runtime

- [x] 3.1 Implement `StageFrame`, `StageConstants`, the `CompiledStage` ABI, and the `codegen.runtime` helpers (`VectorOps`, `StringOps`, `DateOps`) (design D5, D6). Verify with unit tests that frame refresh allocates nothing per batch, that `DateOps` raises the same exception and message as `DateCastKernel`, and that `StringOps` takes the path `StringKernelPolicy` decides.
- [x] 3.2 Implement the templates and renderer for comparisons, `INTERNAL_ID` comparisons, `AND`, `IS_NOT_NULL`, the string template, `TO_DATE`, selection dispatch, tails, and publication in scalar selection form (design D6). Verify that every template renders source without literal values or identifiers (including the hostile-literal case) and that each template compiles with Janino in a unit test.
- [x] 3.3 Implement `StageCompiler` with the source budget, method splitting, the filtering parent class loader, the generated-class field audit, and timing capture (design D7). Verify with tests for `SOURCE_BUDGET` fallback, a forbidden reference failing as `COMPILE_FAILED`, and the field audit rejecting a mutable static field.
- [x] 3.4 Implement `GeneratedRegionState`: worker-local scratch and outputs, per-batch frame refresh, publication, scalar per-operator counters, and the D12 counters, with idempotent close (design D5, D12). Verify with processor-level tests on all selection forms, flat and unflat predicates, flat projection results, conversion errors with no partial publication, cancellation, and leak checks, plus `AllocationBudget` tests for a filter, a projection, and the string template.
- [x] 3.5 Add the seeded differential suite comparing generated, scalar, and `RowReferenceEvaluator` results over the D14 matrix (types, null densities, all selection forms, flat/unflat, tails, slices, empty and multibyte strings, extreme values, first errors). Verify that it passes with a fixed seed set in Gradle `check` within a bounded time.

## 4. Cache, policy, and database integration

- [x] 4.1 Implement `StageCacheKey` and the bounded `StageCache` with single-flight compilation and a bounded wait (design D8). Verify with tests: a descriptor version change misses, forced hash collisions return the right stage, the size stays at capacity, concurrent misses compile once, a wait timeout falls back with `COMPILE_TIMEOUT`, and an evicted unused loader is reclaimed within a bounded GC loop.
- [x] 4.2 Add `CodegenOptions` to `DatabaseOptions` and the `CodegenBackend` with interpreted, eager, and tiered modes, per-statement bindings read once per execution, permanent per-statement fallback on compile failure, and verification mode with `LBJ-codegen-verification-mismatch` (design D10). Verify with `:main` tests for each mode, the tiered threshold scenario, concurrent tiered executions from two connections, a cross-connection cache hit, an injected compile failure, and a verification mismatch injected through a test stage.
- [x] 4.3 Implement `PreparedStatement.explainCodegen()` (design D11). Verify with golden tests for a benchmark query with string and date filters, an island-between-blocks query, and a fallback region, and that two warm-cache renderings are equal outside timing lines.

## 5. Vector key hashing

- [x] 5.1 Add the vector `INTERNAL_ID` path to `VectorHashFunctions.computeHash` with the single-table-ID fold and a policy switch defaulting to scalar (design D13). Verify with differential tests against the scalar hash for all selection forms, tails, slices, mixed and single table IDs, and nulls routed to scalar, an `AllocationBudget` test, and `HashJoinPipelineTest` passing with the switch on and off.

## 6. End-to-end acceptance and contracts

- [x] 6.1 Run `NativeOracleTest`, `HashJoinPipelineTest`, and `BenchmarkFragmentEquivalenceTest` in interpreted, eager, and verification modes with 1 and 4 workers. Verify that every result equals scalar and native, that every eligible benchmark region reports `GENERATED`, and that each ineligible region reports its fallback reason.
- [x] 6.2 Run one focused, bounded JMH smoke case per design D14 (two benchmark filters scalar vs generated, vector vs scalar ID hash) with the GC profiler. Record time and allocation per operation with the exact scope in design.md implementation notes, set `denseThreshold` and the D13 policy row from it, and do not present it as a benchmark conclusion.
- [x] 6.3 Update `CodegenContracts` (`StageIR` and `CompiledStage` implemented with their scopes, plus entries for any new public contract), `ProcessorContracts` for `RegionStage`/`StageBindings`, `OwnershipMetadataTest`, and the placeholder audit. Verify that `CodegenContractsTest`, `ProcessorContractsTest`, `OwnershipMetadataTest`, and `ProposalPlaceholderAuditTest` pass.

## 7. Documentation and gates

- [x] 7.1 Update `docs/architecture-map.md`, the README current-state text, `AGENTS.md`'s current-state paragraph, and regenerate `support-matrix.json` and `build-manifest.json`. Verify that `ArchitectureMapTest` and `SupportMatrixTest` pass.
- [x] 7.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check`, and `openspec validate 21-add-generated-simd-stages --strict`. Verify that all pass, and report that no full JMH suite, large fuzz budget, or AWS benchmark was run.

## Workflow follow-up

- Archive the change once review is satisfied, creating the `codegen/query-specific-simd` spec.
- Deliver the implementation, tests, archived documents, and regenerated matrices in one atomic commit from the host, and verify that the committed tree builds on its own.
