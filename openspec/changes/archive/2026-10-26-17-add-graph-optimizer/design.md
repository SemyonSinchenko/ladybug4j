# Design

## Context

See `proposal.md` for motivation. The contract is in three spec deltas: `optimizer/graph-aware`, `storage/planner-statistics`, and `planner/optimizable-plan`.

**Current Ladybug4j state (stages 13–16):**
- `:optimizer` holds only the stage-02 markers `OptimizerPass` and `PassSequence`, both `PLACEHOLDER` support entries. Its allowed dependency edges are `common, binder, function, planner` (`main/src/test/resources/dependency-edges.json`). It may not reach `catalog` or `storage`.
- Stage 14 delivered everything a rewrite needs:
  - immutable plans with positional operator IDs;
  - `PlanRewrites.replace`/`transformUp` for copy-on-write rewrites;
  - `Factorization.strip`/`reconstruct`;
  - `PlanValidator.validate(plan, statement, Checkpoint)`;
  - `PlanEstimates`, `PlanCostModel`, `CostBasedRetention`;
  - `JoinOrderEnumerator.enumerate(statement, retention)`, `Planner.referenceGraphPlans` and `Planner.assemble`;
  - `SipInfo`/`SemiMasker`/`Accumulate`, top-k `OrderBy`, `PrimaryKeyScan` with planner-local `IndexAccessMode {NATIVE, REBUILT}`, and `PushedPredicate`.
- The planner annotates candidates: `PrimaryKeyLookupCandidate`, `PackedExtendCandidate`, `IntersectCandidate`, `SemiMaskCandidate`, `ExistenceCandidate` (queries 21–30), and `DirectCountCandidate` (no benchmark query).
- The test interpreter (`LogicalPlanInterpreter`, `InMemoryGraph`, `WorkCounters`) is package-private test code in `:main`. It evaluates eagerly over row lists.
- Storage exposes:
  - `NodeTable.cardinality()`;
  - `TableStatsMetadata(cardinality, hyperLogLogs)` with raw 64-byte registers that nothing decodes yet;
  - `RelTable.degree`/`count` from CSR headers;
  - `IndexDescriptor.effectiveMode` (`storage.IndexAccessMode {NATIVE, REBUILT, SCAN}`).
- No `Database` implementation exists in `:main` yet.

**Native facts at `v0.21.1`** (read with `git show v0.21.1:` and from `.build-cache/src-v0.21.1`; task 1.1 records each one with its path and line in a new optimizer fixture manifest):
- **Pass order** (`optimizer.cpp:288-395`):
  1. `RemoveFactorizationRewriter`
  2. `CorrelatedSubqueryUnnestSolver`
  3. `RemoveUnnecessaryJoinOptimizer`
  4. `UnwindDedupOptimizer`
  5. `CountRelTableOptimizer` (first run)
  6. `ForeignJoinPushDownOptimizer`
  7. `BoolFoldingOptimizer`
  8. `GroupKeyPredicatePushDownOptimizer`
  9. `FilterPushDownOptimizer`
  10. `ProjectionPushDownOptimizer`
  11. `OrderByPushDownOptimizer`
  12. `LimitPushDownOptimizer`
  13. `HashJoinSIPOptimizer` (only if `enableSemiMask`, default true)
  14. `TopKOptimizer`
  15. `CountRelTableOptimizer` (second run, degree top-k)
  16. `FactorizationRewriter`
  17. `AggKeyDependencyOptimizer`
  18. `RemoveUnnecessaryDistinctOptimizer`
  19. `RemoveUnnecessaryOrderByOptimizer`
  20. `CardinalityUpdater` (only for `EXPLAIN LOGICAL`)

  No native pass reports "changed".
- **Constants** (`constants.h:170-180`): `EQUALITY_PREDICATE_SELECTIVITY = 0.01`, `NON_EQUALITY_PREDICATE_SELECTIVITY = 0.1`, `BUILD_PENALTY = 2`, `SIP_RATIO = 5`. `MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP = 10000` (`acc_hash_join_optimizer.cpp:312`).
- **Cost** (`cost_model.cpp`):
  - A scan sets no cost; plan cost starts at 0.
  - Extend: `child.cost + child.card + outCard`.
  - Hash join: `probe.cost + build.cost + probe.card + outCard + BUILD_PENALTY × joinKeysFlatCard(build)`.
  - Intersect: `probe.cost + probe.card + Σ build.cost`.
  - Cross product: `probe.card + build.card`.
- **Cardinality** (`cardinality_estimator.cpp`):
  - Node domain is the sum of `TableStats` cardinalities.
  - A non-range PK scan estimates 1.
  - Filter: PK equality gives 1; other equality gives `card/NDV`, or `card × 0.01` without an NDV; anything else gives `card × 0.1`.
  - Extension rate is `Σ numRows / Σ bound cardinality`, capped at 1 when every rel table has unique bound keys.
  - An extend keeps its input cardinality and sets the neighbour group's multiplier to the rate.
  - Node-ID hash join: `probe × joinKeysFlatCard(build) / Π dom(key)`.
  - Intersect: `min(probe × 0.1, probe × Π build / Π dom)`.
  - Aggregate: `min(Π key domain, child)`.
- **Statistics:**
  - `TableStats` (cardinality, one `ColumnStats` per column, each an optional `HyperLogLog` with 64 registers) is persisted in `NodeGroupCollection::serialize` under `"stats"`.
  - Rel direction statistics (`numRows`, `numActiveBoundNodes`, `maxDegree`, `boundKeysUnique = maxDegree ≤ 1`) are computed by scanning CSR degrees (`planner_stats.cpp:21-38`) and are cached in memory by table change epoch. They are not persisted.
- **SIP:**
  - The planner sets `PROHIBIT_PROBE_TO_BUILD`/`PROHIBIT` by `SIP_RATIO` (`append_join.cpp:41-42, 121-123`).
  - `HashJoinSIPOptimizer` tries build-to-probe first, when the build has a filter or index scan or the probe card divided by 5 exceeds the build card. Otherwise it tries probe-to-build, when the probe qualifies and `probe.card < build.card`.
  - Targets are plain `SCAN` scans and `EXTEND_NBR_NODE` extends; index scans are skipped.
  - Intersect gets probe-to-build node-scan masks only.
- **Filter pushdown:**
  - Pushes through `FILTER`, `CROSS_PRODUCT`, `EXTEND`, and `SCAN_NODE_TABLE`, and re-appends filters ordered by estimated cardinality (`appendFiltersStatsAware`).
  - PK equality to a constant becomes `PRIMARY_KEY_SCAN` when a PK index exists.
  - Zone-map predicates come from `ColumnPredicateUtil::tryConvert`.
  - A literal false or null filter becomes `EmptyResult`.
- **Count:**
  - Basic `COUNT_REL_TABLE` requires `AGG → PROJECTION* → EXTEND → SCAN_NODE_TABLE`.
  - The direction is not `BOTH`, the rel has one label, and the count is `COUNT(*)` or `COUNT(rel._ID)`.
  - The node scan has no properties, and there is no filter.
- **Packed extend:**
  - `PACKED_EXTEND` is emitted only by the planner, and only when `enablePackedPathExtend` is set. Its default is `false` (`client_config.h:62`).
  - `csrSortedByDest` is set only by `ALTER … SORTED BY`, and the intersect planner never reads it.
- **`EXPLAIN LOGICAL`** runs `CardinalityUpdater` and prints `Cardinality: N` per operator (`plan_printer.cpp:185`). This is the estimator oracle.

**Corrections recorded by task 1.1** (each cited in `optimizer-fixture-manifest.json` `nativeFacts`; they override the bullets above where they disagree):
- **Rounding.** `cardinality_t` is `uint64_t`. A product with a `double` (extension rate, `0.01`, `0.1`) truncates toward zero when stored. Distinct-count and hash-join divisions are integer divisions. HyperLogLog `count()` rounds half away from zero (`llroundl`). This answers the open question.
- **Missing HyperLogLog.** A column without HyperLogLog reports 0 distinct values, which `atLeastOne` raises to 1, so an equality filter keeps its input cardinality. The `0.01` fallback applies only when no distinct count exists for the property: a multi-label property, a property the table lacks, or a table without statistics. D2's last paragraph is corrected accordingly.
- **Extension rate.** The numerator is the rel table's total row count (`getNumTotalRows`), not a degree sum. The denominator sums every table the bound node binds, including tables the relationship does not reach.
- **Planner-time estimates.** Native `LogicalExtend` flattens its bound group inside its own schema without changing cardinality. Ladybug4j makes that flatten an explicit operator, so during join-order selection that flatten passes its input cardinality through. Every other planner flatten multiplies by the group multiplier.
- **Final-plan estimates.** `FactorizationRewriter` recomputes every schema, which resets every group multiplier to 1. In `CardinalityUpdater`, an extend therefore estimates `rate × input`, a flatten keeps its input, and a flat key cardinality equals the build cardinality. A literal `LIMIT n` estimates `n`; at planning time a limit copies its child's cardinality (`logical_operator.cpp:165`). `COUNT_REL_TABLE` and leaves without an estimator rule keep the operator default of 1. Any other single-child operator keeps its child's estimate. Native's `LIST_CREATION` group-key rule (`cardinality_estimator.cpp:329`) is unreachable, because the binder rejects list creation.
- **Final-plan costs.** Native keeps only the planner-time plan cost (`logical_plan.h:35`); `CardinalityUpdater` recomputes no cost, and `EXPLAIN LOGICAL` prints only cardinalities. Ladybug4j's final-plan costs apply the native cost formulas to the final cardinalities, so each operator's printed cardinality and cost agree. This is a divergence; join order still uses planning-time costs.
- **Unnecessary distinct.** Native `RemoveUnnecessaryDistinctOptimizer` accepts a key that is the primary key of every bound table, which drops deduplication of colliding values over a multi-table scan. Ladybug4j applies the primary-key rule only to a single-table scan; internal-ID keys are unique on any scan. This is a divergence.
- **Probe-to-build extension targets.** Native `tryApplySemiMask` erases extensions below `MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP` from its candidate list, and its masker targets only the rest. A Ladybug4j `EXTEND_NBR_NODE` semi masker therefore names its target extensions, and target resolution respects those names.
- **Mid-pipeline estimates.** Native passes such as SIP and the re-applied filter order read the cardinalities that planning stored on surviving operators. Ladybug4j plans carry no mutable cardinalities, so these passes use planner-time estimates of the factorization reconstruction of the current plan. The formulas are the same; only operators that native passes create mid-pipeline can differ.
- **Filter pushdown.** Native pushes through `FILTER` and `CROSS_PRODUCT` and ends at `SCAN_NODE_TABLE`. At an `EXTEND` it only attaches column predicates to the extension's properties and re-applies the collected filters above it. Ladybug4j pushes filters below extensions, as the spec requires. That is a semantics-preserving divergence. Predicates are collected equalities first, then the others, each in top-down order (`PredicateSet::getAllPredicates`). They are re-applied by ascending estimate, first index on ties; without statistics they are applied in that order, the first lowest (`appendFilters`). Zone-map hints take conjuncts in the same order.
- **Projection pushdown.** Native does not prune scan properties. It prunes hash-join build payloads, accumulate and order-by inputs, and intersect builds, and it records whether an extension scans the neighbour ID. The scan and extension property pruning the spec requires is a Ladybug4j divergence.
- **Boolean folding.** Native treats null as false inside `AND` and `NOT`, which is not three-valued under `NOT`. When several conjuncts remain, it keeps only the first. Ladybug4j folds with three-valued logic over literal operands only.
- **Trivial nodes.** Native DP joins a property-free node through its scan, and `RemoveUnnecessaryJoinOptimizer` drops that join later. Ladybug4j's enumerator never does (stage-13 divergence), so complete-plan costs differ for graphs with trivial nodes. For example, for the fixture query `extend-unique`, native costs scan `c` → extend → join `pl` at 1700 and picks scan `pl` → extend → join `c` at 1350. Ladybug4j costs the first without the join at 800. The estimator parity tests therefore estimate native's chosen shape, found among the enumerated plans, rather than Ladybug4j's choice.
- **Fixture size.** A native primary-key hash index touches up to 256 sub-indexes of about 8 KiB each. A node table of about 1000 rows costs about 2 MB, and a few thousand rows per table cannot fit 8 MiB. The fixture holds 25–400 nodes per table and about 6,200 edges in 7.99 MB.
- **Distinct counts.** `CALL STATS_INFO('<table>')` reports the exact native HyperLogLog count per column. The manifest records those counts and cross-checks them against `EXPLAIN LOGICAL` equality-filter cardinalities, which only give `⌊card / NDV⌋`.

## Goals / Non-Goals

**Goals:**
- A deterministic optimizer whose plan choices follow native formulas, so plan differences from native trace back to statistics or recorded deviations, never to invented heuristics.
- Every benchmark-relevant native pass implemented; every other pass a visible placeholder.
- The query-30 early exit expressed with native operators only, so stages 19 and 22 need no new logical operator.

**Non-Goals:**
- Plan-text parity with native for all 30 queries. Native tie-breaks depend on hash order (stage-13 non-goal). Estimates are compared with native only for small queries whose shape is unambiguous.
- Costing property reads, flatten expansion, index rebuild startup, or blocking state (proposal, amended).
- `PACKED_EXTEND`, sorted-adjacency intersection, range or secondary index scans, `PATH`/`NODE_ID_LIST` masks, the probe-to-build limit variant, and degree/chain/reachable counts.
- Physical-execution counters. Stages 19 and 20 measure those.

## Decisions

### D1. Module placement and the statistics boundary

- **`:optimizer`** (edges unchanged):
  - `Optimizer` (entry point);
  - one class per implemented pass;
  - `CardinalityEstimator` and `NativeCostModel implements PlanCostModel`;
  - `PlannerStatistics`, an immutable record tree;
  - `OptimizerTrace`.
- **`:storage`**:
  - `HyperLogLog`, a port of the native register estimate;
  - `RelDirectionStatistics`, computed from CSR headers through the stage-09 degree helpers;
  - `PlannerTableStatistics`, which collects one table's statistics on demand.
- **`:main`**: `PlannerStatisticsCollector` translates storage statistics into the optimizer's `PlannerStatistics` for the tables a bound statement binds. It caches per-table results, so it is the single place that sees both modules. Until a `Database` exists, its owner is whoever opened the storage handles; tests open it from fixtures.

`PlannerStatistics` is keyed by catalog table ID and, for columns, by `PropertyInfo.propertyId`. Each table entry and each per-column `DistinctValues` entry carries `StatisticsSource {NATIVE, HEURISTIC}`; a column without HyperLogLog is an empty `HEURISTIC` entry. Index mode uses the planner's `IndexAccessMode` plus an explicit `SCAN` state with its reason, held in an optimizer record. The planner enum stays two-valued, because a `SCAN` mode is never recorded on a plan.

*Alternative:* a `StatisticsProvider` interface that the optimizer calls lazily during enumeration. Rejected: an immutable snapshot makes concurrent optimization deterministic and testable from tables, and lazy CSR scans inside DP would mix storage I/O into plan-time loops. *Alternative:* open an `optimizer → storage` edge. Rejected because native layering does not need it once `main` mediates, and the architecture tests encode that layering.

### D2. Snapshot tag and missing statistics

`PlannerStatistics` carries a `long snapshotId`. `Optimizer.optimize(BoundStatement, Optional<PlannerStatistics>, long snapshotId)` treats a mismatched tag like absent statistics.

Without usable statistics:
- join order is `Planner.referenceGraphPlans`;
- no estimates are attached;
- the planner prohibitions and cardinality-based SIP rules are skipped, but the structural build-to-probe rule (build has a filter or index scan) still applies;
- PK scans are not chosen, because the index mode is unknown.

Every other rewrite runs. This keeps the no-statistics output close to stage-13 behaviour and avoids made-up constants.

When a table's statistics are present but one column has no HyperLogLog, native reports 0 distinct values, raised to 1 (task 1.1 correction), so an equality filter keeps its input cardinality. When no distinct count exists for a property at all, the native fallback `0.01` applies. Both are native behaviour. The missing-HyperLogLog case is a `HEURISTIC` distinct-value entry; the `0.01` fallback has no entry and is disclosed as an estimator heuristic trace line.

### D3. Pass representation

```java
interface OptimizerPass {           // existing stage-02 marker, now with a body
  String nativeName();
  PassStatus status();              // IMPLEMENTED, PARTIAL, or PLACEHOLDER
  LogicalOperator apply(LogicalOperator root, PassContext context);
}
```

- `PassContext` holds the bound statement, statistics, estimator, and trace sink.
- A pass is a `transformUp` rule with a `switch` on the record type. There is no visitor hierarchy, as stage-14 D2 intended.
- **Changed** means `result != root`. Copy-on-write already guarantees identity for untouched trees, so a pass needs no flag.
- `PassSequence` becomes the fixed `List<OptimizerPass>` in native order. A test pins it against the manifest's native order.
- Placeholder passes are singleton instances whose `apply` returns `root`. Each has a support entry `LBJ-optimizer-pass-<name>`.
- A pass whose support entry is `PARTIAL` reports `PARTIAL`. `OptimizerContracts.placeholderSubRules` lists its placeholder sub-rules, and the entry's scope ends with them. The second `CountRelTableOptimizer` run is a placeholder position of the same partial entry.

**Ladybug4j-only steps and their positions:**
1. **Join order (step 0).** Runs before pass 1. In native this happens inside the planner. Ladybug4j's planner is statistics-free, so the optimizer re-plans.
2. **Planner prohibitions (step 0b).** Run right after join order, for the same reason.
3. **`ExistenceRewriter`.** Runs after `TopKOptimizer` and before the second count run. The limit it inserts is then factorized by `FactorizationRewriter`, and SIP decisions have already been taken on the unlimited plan, as they would be for a user `LIMIT`.
4. **Estimate attach.** Runs after the last native pass. It replaces `CardinalityUpdater` and runs always, not only for explain.

Checkpoints:
- `FLATTEN_FREE` after the position right before `FactorizationRewriter`, the second `CountRelTableOptimizer` run, so that every pass before factorization reconstruction is checked;
- `FACTORIZED` after `FactorizationRewriter`;
- `PHYSICAL_MAPPING` at the end.

Checkpoints belong to positions of `PassSequence`, not to pass objects. A replaced pass keeps its position's checkpoint, and a pass inserted after a checkpointed position runs before that checkpoint. `replace(name, occurrence, pass)` addresses a native pass that runs twice; the name-only forms address its first run.

A failure is wrapped with the name of the last pass that changed the plan, keeping the original failure as its cause. A pass that changes the plan after estimate attach fails the same way, because its estimates would otherwise be dropped silently.

### D4. Estimator and cost model over immutable plans

`CardinalityEstimator.estimate(LogicalOperator)` computes `(cardinality, cost, groupMultipliers[])` bottom-up. It caches results in an `IdentityHashMap` scoped to one optimization, because DP candidates share subtree objects and the estimate of a subtree is position-independent. Group multipliers are held in the cache entry, not in `Schema`. Native mutates `FactorizationGroup` multipliers, but Ladybug4j schemas are immutable and multipliers are cost-only state.

Planner flattens are costed as native `appendFlattenIfNecessary` does: the cardinality is multiplied by the flattened group's multiplier. This applies only during join-order selection. Estimates on the final plan are recomputed on the reconstructed plan, as `CardinalityUpdater` does. Costs on the final plan apply the cost formulas to those final cardinalities (task 1.1 correction "Final-plan costs").

Arithmetic is in `double`, rounded and saturated to `long` at each operator, matching native `cardinality_t` multiplication helpers. Task 1.1 records the exact native rounding, and the estimator follows it. A hash-join or intersection quotient whose numerator or denominator product overflows is computed exactly and then saturated, so saturating the product first never shrinks the quotient. Every estimate is at least 1, except a final literal `LIMIT 0`, which native `CardinalityUpdater::visitLimit` sets to its count.

`NativeCostModel.cost(plan)` returns the cached cost. It is passed to `CostBasedRetention`, so DP retention and the final choice use one model.

Complete-plan choice:
- The cheapest plan wins.
- On ties, the first plan in `EnumeratedPlans.plans()` order wins. That order is deterministic (stage 13).

### D5. Pass-by-pass scope

| Native pass | This stage |
|---|---|
| RemoveFactorizationRewriter | `Factorization.strip` |
| CorrelatedSubqueryUnnestSolver | placeholder (no subqueries are planned) |
| RemoveUnnecessaryJoinOptimizer | implemented (native conditions, build side first; requires an inner join and a plain scan, where native skips only mark and left joins and sees only plain scans at its position) |
| UnwindDedupOptimizer | placeholder (no `UNWIND`/`MERGE`) |
| CountRelTableOptimizer #1 | basic `COUNT_REL_TABLE` only, from a plain scan without pushed predicates; the other variants are placeholder sub-rules reported in the trace |
| ForeignJoinPushDownOptimizer | placeholder |
| BoolFoldingOptimizer | implemented |
| GroupKeyPredicatePushDownOptimizer | placeholder (no `WITH … WHERE` over aggregates is planned) |
| FilterPushDownOptimizer | implemented without the cross-product-to-hash-join conversion, PK range scans, and secondary scans; cross products keep their filters, which preserves results |
| ProjectionPushDownOptimizer | implemented for scan/extend properties and hash-join build payload |
| OrderByPushDownOptimizer | placeholder (foreign-only) |
| LimitPushDownOptimizer | implemented: pass-through operators (projection, multiplicity reducer, accumulate) and the distinct cap; an overflowing skip + limit is declined with a trace reason |
| HashJoinSIPOptimizer | implemented for hash joins and intersections, without the probe-to-build limit variant (stage-14 correction) |
| TopKOptimizer | implemented |
| CountRelTableOptimizer #2 | placeholder (degree top-k) |
| FactorizationRewriter | `Factorization.reconstruct` |
| AggKeyDependencyOptimizer | placeholder (an `Aggregate` has no dependent-key field yet; the benchmark keys have no dependency) |
| RemoveUnnecessaryDistinctOptimizer | implemented |
| RemoveUnnecessaryOrderByOptimizer | implemented |
| CardinalityUpdater | replaced by estimate attach |

Native passes that set SIP (`CorrelatedSubqueryUnnestSolver`) are not reachable, because the planner rejects subqueries first.

Filter pushdown moves conjuncts but never creates expressions. A PK scan reuses the bound equality's operands. Zone-map hints reuse the bound conjunct (stage-14 D6).

### D6. Existence through native operators

This rewrite is a Ladybug4j divergence: native `v0.21.1` has no existence rewrite. It is placed under `Aggregate` as:

```
Aggregate[keyless, COUNT(...)] → Limit(1) → MultiplicityReducer → <original input>
```

**Why it is correct.** With a counted expression that is `*` or non-null on every row, a count over at most one row is 0 exactly when the original input is empty. The only consumer is `count > 0` (`ExistenceCandidate`), so the result is unchanged. `COUNT(DISTINCT x)` needs no special case.

**Non-null proof.**
- The expression is an internal ID.
- Or it is a property whose every `PropertyInfo` has `exists && primaryKey`.
- Or binder nullability says non-null.

Otherwise the rewrite declines with a trace reason. It never synthesizes an `IS NOT NULL` filter, because the optimizer creates no bound expressions.

**Why this shape.** It uses only native operators that stages 19 and 22 already map. A native-style `Limit` shared counter gives the early exit, and stage 22's existence sink can recognise the shape without a new logical operator. Stage 22 still owns cancellation-safe global early completion.

*Alternative:* a new `EXISTENCE` logical operator. Rejected because it adds a non-native operator to the plan vocabulary for something native operators express exactly.

### D7. Planner-module additions

These additions belong to the `planner/optimizable-plan` delta:
- **`Distinct`.** Gains `OptionalLong skip, limit`. Explain prints a separate `limit: skip=… limit=…` line only when set. `PLANNER_OUTPUT` rejects them. `FlattenRules` is unchanged.
- **`CountRelTable` record.** A leaf with relationship table IDs, bound-node table IDs, bound node, direction, and count expression. Its schema is one single-state group. `encodeJoin` treats it as transparent. `PlanValidator.REPRESENTABLE` adds `COUNT_REL_TABLE`.

The interpreter gains semantics for both:
- the distinct cap stops after `skip + limit` groups;
- the count is computed from `InMemoryGraph` edges.

### D8. Interpreter laziness for early-exit evidence

`LogicalPlanInterpreter` becomes pull-based for streaming operators:
- scan, extend, filter, projection, flatten, multiplicity reducer, limit, and hash-join *probe* return iterators;
- blocking operators (hash-join build, accumulate, aggregate, order-by) materialize;
- distinct streams, emitting each group when first seen, so its cap stops pulling early.

`Limit` stops pulling after its count. The work counters then reflect early exit, which the query-30 savings scenario needs. Results are unchanged, which the existing equivalence tests already pin.

*Alternative:* assert only the plan shape for early exit. Rejected because the proposal requires counter evidence.

### D9. Statistics collection in storage

- **`HyperLogLog.estimate(byte[] registers)`.** Ports the native `count()` (P=6, M=64, native bias correction and small-range rule), as recorded in task 1.1. It validates the register length (64) and the register range before use.
- **`RelDirectionStatistics.compute(RelTable, RelDirection, ReadSnapshot)`.** Walks node offsets in node-group batches using the stage-16 batched header decode. It accumulates `numRows`, `numActiveBoundNodes`, and `maxDegree` in worker-local primitives. It allocates nothing per node, holds no lease after return, checks scope closure before opening the scan state, and checks cancellation per node group.
- **`PlannerStatisticsCollector` (`:main`).** Computes per-table statistics lazily on first request and caches them for the life of the storage handles. A closed scope is reported as cancellation right after the lock is taken, before any table is read. Statistics are immutable after publication, and the database is read-only, so the epoch never changes within a handle. A call's statistics reach the cache only after every table it needs is collected. Collection is serialized by a lock waited for at most `DEFAULT_LOCK_WAIT` (2 minutes): `IllegalStateException` on timeout, `CancellationException` on interrupt. The `snapshotId` folds the database ID with the header's catalog page range, metadata page range, and data-file page count, which a `v0.21.1` checkpoint rewrites. Each step applies the SplitMix64 finalizer, so compensating changes to two fields do not collide as they would under a linear fold. PK mode comes from `IndexDescriptor.effectiveMode` without triggering a rebuild.

### D10. Fixtures

`tools/generate-optimizer-fixtures.py` builds `fixtures/native-v47/optimizer/benchmark-small-db` with the released `lbug_cli` `v0.21.1`:
- the benchmark schema (`benchmark/harness/workload/schema-generation/schema.cypher`);
- a fixed seed and skewed data, 25–400 nodes per table and about 6,200 edges, with a size budget of at most 8 MiB (task 1.1 correction).

It then uses `liblbug` through `ctypes`, because exact query text matters, to record native facts in `optimizer-fixture-manifest.json`:
- row and edge counts, and per-direction active bound nodes and maximum degree;
- per-column native NDV from `CALL STATS_INFO`, cross-checked against `EXPLAIN LOGICAL` cardinalities of single-table equality filters (`⌊card/NDV⌋`);
- `Cardinality:` lines for a fixed list of small queries: a single scan, scan+filter (equality and range), a primary-key lookup, one extend (plain and unique bound keys), one node-ID hash join, one aggregate, one direct relationship count, a cross product, a literal limit, a two-hop extension chain with hash joins, and an intersection. Intersection builds are compared order-independently, because native orders them by hash.

The manifest also records both asset URLs and SHA-256s, and the native facts of the Context section with path and line. `--check` re-cites every line at the tag and reruns the oracle on a scratch copy of the committed database; `--refresh-facts` re-reads the facts from the committed database without rebuilding it; `--check-offline`, which the Gradle `check` runs, verifies the manifest, hash, size budget, and coverage without the checkout or the oracle.

Estimator tests compare against those cardinalities. Interpreter tests do not use this database; they use seeded `InMemoryGraph`s with statistics derived from the same graph by a test helper. That helper is the D2 snapshot built from in-memory counts.

### D11. Support metadata and explain

- `OptimizerContracts` replaces its two placeholders with:
  - an implemented `Optimizer` entry;
  - `PassSequence`;
  - one entry per native pass with its status;
  - `PlannerStatistics`.
- `StorageContracts` gains the statistics entries.
- `support-matrix.json`, `build-manifest.json`, `docs/architecture-map.md`, and the placeholder audit are updated in the same change.
- `OptimizedPlan(LogicalPlan plan, OptimizerTrace trace)` is the return type. `trace.render()` prints one line per pass (`<n> <NativeName> IMPLEMENTED|PARTIAL|PLACEHOLDER changed|unchanged`), followed by indented reason lines. The plan's explain is the stage-14 explain with estimates.

## Risks / Trade-offs

- [Native estimator parity depends on rounding and order details that are easy to miss.] → Task 1.1 records exact formulas with line references, and the estimator tests compare with native `EXPLAIN LOGICAL` cardinalities on a real fixture. Any mismatch stops the task and is recorded as a fact, not tuned away.
- [Cost-optimal plans can do more interpreter work on tiny seeded graphs than the reference plan.] → The savings report is a reviewed golden with a recorded reason per regression. Strict savings are asserted only where a rewrite, not a cost choice, removes work (queries 3, 21, 26, 30).
- [Statistics collection scans CSR headers per relationship table, which is O(nodes) at SF1.] → It is lazy per bound table, cached per handle, reads headers only, and is checked for cancellation. Its cost is reported, and no full SF1 run is done locally.
- [The existence rewrite relies on non-null proof.] → It declines unless the proof holds, and tests include a nullable counted property.
- [The probe-to-build limit variant and placeholder passes leave native savings unused.] → Each is listed in support output and the trace, and none changes results.
- [Re-planning in the optimizer duplicates work the native planner does inline.] → Plan-time cost is bounded by enumeration limits (`MAX_LEVEL_TO_PLAN_EXACTLY = 7`, 16 keys, 128 subgraphs), and estimates are cached by identity.
- [`snapshotId` staleness is trivial while everything is read-only.] → It still gates use, so the later write path inherits a correct seam without migration code.

## Migration Plan

Not applicable. Callers and tests are updated in the same change:
- `OptimizerPass`/`PassSequence` gain bodies;
- `Distinct` gains components, and its convenience constructor keeps the stage-13 signature;
- the interpreter's public test API is unchanged.

## Open Questions

None. Task 1.1 resolved the `cardinality_t` rounding question: products with doubles truncate, divisions are integer divisions.
