# Design

## Context

See proposal.md for motivation and scope. Change 115 is archived (`archive/2026-11-08-115-add-with-clause`). Inspection on 2026-11-08 found the starting points below. Java paths are under each module's main package. Native paths are under `ladybug/` at `v0.22.1`, which is a modified fork: its `planOptionalMatch` differs from upstream Kùzu, so only the tag is evidence.

- **Parser.**
  - `Transformer.transformMatch` (`Transformer.java:217-230`) throws `UnsupportedSyntax.OPTIONAL_MATCH` (code 42, category CLAUSE, `UnsupportedSyntax.java:38`) and hard-codes `MatchClauseType.MATCH` (`:229`). Join hints are rejected at `:226-227`.
  - `MatchClauseType` already has `OPTIONAL_MATCH(1)`. The `MatchClause` Javadoc and `query/package-info.java:8` say the type is always `MATCH`.
  - The parser corpus pins `unsupported-optional-match` (`fixtures/native-v49/parser/corpus.yaml:492-496`), and `WithTransformTest.java:142` expects the rejection.
  - Native grammar: `oC_Match : ( OPTIONAL SP )? MATCH …` (`Cypher.g4:381`); transform at `transform_reading_clause.cpp:27-39`.
- **Binder.**
  - `BoundMatchClause` carries `MatchClauseType`.
  - `QueryBinder.mergeMatchClauses` (`QueryBinder.java:273-284`) merges every clause of a part, and `bindSingleQuery` emits one reading clause per part (`:178-189`). Native merges only when every reading clause of the part is a plain unhinted `MATCH` (`normalized_query_part_match_rewriter.cpp:11-42`).
  - Native label pruning skips optional clauses (`match_clause_pattern_label_rewriter.cpp:12-14`). Native `bindMatchClause` has no optional branch and no optional-specific error (`bind_match.cpp:61-76`).
  - `BoundExpression.nullable()` hard-codes node, relationship, path and internal ID as non-null (`BoundExpression.java:184,276,430,500-508`). `ExistenceRewriter.nonNull` (`ExistenceRewriter.java:113-130`) relies on that, "only because the planner rejects OPTIONAL MATCH".
- **Native planner.**
  - `planMatchClause` routes optional clauses to `planOptionalMatch` (`plan_read.cpp:47-49`, `plan_subquery.cpp:1874-2021`). Without a mark or hint:
    - **empty previous plan:** the graph with every predicate, then `appendOptionalAccumulate` (`append_accumulate.cpp:21-23`);
    - **no correlated expressions:** the standalone graph, then `appendOptionalCrossProduct` (`append_cross_product.cpp:16-40`);
    - **otherwise:** `SubqueryPredicatePullUpAnalyzer` (`:291-368`) and `CorrelatedOptionalLegDecision::decide` (`planner.h:56-89`).
  - The correlated expressions come from `getCorrelatedExprs` (`:237-251`).
  - The decision picks one strategy:
    - `PRIMARY_KEY_LOOKUP` (`:128-168`): ExpressionsScan, Distinct, Flatten, then a value-keyed `QueryPrimaryKeyLookup`;
    - `UNNEST_LEFT_JOIN`: a new context with `UNNEST_CORRELATED` scans (`plan_join_order.cpp:292-318`) and the analyzer's join conditions;
    - `CORRELATED`: a `REGULAR` accumulate of the correlated expressions on the probe side. The build side is `ExpressionsScan → Filter → Distinct` (`plan_join_order.cpp:320-356`), joined on `(e, e)` for every correlated expression.
  - Every correlated leg ends in `appendHashJoin(…, JoinType::LEFT, …)` with the previous plan as probe. No leg predicate is pulled above the join.
  - `tryUnnestCollectMembership` (`:377-390`) needs `COLLECT`, which Ladybug4j does not bind.
  - `LogicalHashJoin::requireFlatProbeKeys` is true for `LEFT` (`logical_hash_join.cpp:194-197`); build flattening keeps one key group unflat (`:24-31`).
- **Ladybug4j planner.**
  - `Planner.supportedQuery` (`Planner.java:158-171`), `planMatchClause` (`:344-352`) and `PlanValidator.requireSupportedKind` (`:324-334`) reject optional matches, `LEFT` joins and non-`REGULAR` accumulates through `LBJ-planner-unsupported-plans`.
  - `JoinType` and `AccumulateType` have every native value.
  - `LogicalOperator.CrossProduct` has no accumulate type (`LogicalOperator.java:1210`).
  - `EXPRESSIONS_SCAN` exists only as a type that `requireSupported` rejects as "subqueries" (`Planner.java:474`).
  - `OperatorSchemas.requireFlatProbeKeys` already covers `LEFT` (`:110-116`).
  - `PlanPrinter` does not print the join type (`:52-60,218-219`).
  - Change 115's ID-only carried scans and `rectifyDomain` (115 I6) are the native `UNNEST_CORRELATED` base scans.
- **Optimizer.**
  - `CorrelatedSubqueryUnnestSolver` is a placeholder (`PassSequence.java:43`).
  - Native passes check `LEFT` at these points:
    - `RemoveUnnecessaryJoin` never prunes `LEFT` and uses `canBeNull` (`remove_unnecessary_join_optimizer.cpp:32-141`);
    - group-key push-down enters a left join's probe only (`:165-179`, already ported);
    - limit push-down stops at a non-`INNER` join (`:91-100`);
    - projection push-down prunes `LEFT` payloads and skips non-`REGULAR` accumulates (`:86-125`);
    - SIP skips acc hash joins (`acc_hash_join_optimizer.cpp:511-513`), gives build-to-probe only to `INNER` (`:480-482`), and lets probe-to-build reach `LEFT` (`:403-450`), except the limit variant (`:437`).
  - Native filter push-down rewrites a cross product without checking its accumulate type (`filter_push_down_optimizer.cpp:100-164`).
  - Ladybug4j's `HashJoinSipOptimizer` declines every non-`INNER` join (`:120-123`).
- **Processor.**
  - `PhysicalMapper.rejectHashJoin` (`:168-200`) rejects non-`INNER` joins with `LBJ-processor-hash-join`. `rejectAccumulate` (`:819-822`) rejects non-`REGULAR` accumulates with `LBJ-processor-accumulate-factorized`. A cross product is always rejected (`:144`).
  - `HashJoinProbe.FlatKeyState` (`:573-754`) skips empty chains and null keys (`:644-698`). The shared `HashTable` reports `NO_ENTRY` (`:100,695-740`).
  - `INTERNAL_ID` layouts have no validity bitmap (`VectorLayout.java:147-172`); payload layouts come from `VectorLayouts.of`. `TableColumnGather.writeFlat` writes nulls only into nullable layouts (`:109-162`).
  - Native: `getLeftJoinResult` (`hash_join_probe.cpp:125-136`) emits one row with `setAsSingleNullEntry` payloads per miss. A null flat probe key and an empty table both reach that path (`join_hash_table.cpp:30-42,177-184`). An `OPTIONAL_` result collector appends one all-null row over an empty table (`result_collector.cpp:87-110`). `mapExpressionsScan` scans the outer accumulate's table (`map_expressions_scan.cpp:14-40`), and a rel scan skips a null bound node (`scan_multi_rel_tables.cpp:172`, `rel_table.cpp:499`). The pattern evaluator nulls a whole node value when its `_ID` is null (`pattern_evaluator.cpp:15-30`).
- **Fixtures.**
  - `tools/generate-csr-scan-fixtures.py --database graph-values-db` has `P` with 2,500 rows, `KNOWS` only from `i % 7 == 0` (`:1467-1475`) and `LIKES` for `i < 200` step 5. Most rows therefore null-extend.
  - The binder corpus has no optional entries.
  - LSQB q7 (`benchmark/harness/workload/lsqb/q7.cypher`) has two correlated optional legs and fails today in the parser.

## Goals / Non-Goals

**Goals:**
- `OPTIONAL MATCH` with native binding, normalization and nullability.
- The native plan for the first-clause, unnested and correlated strategies.
- A left ID hash join with native null extension; an optional accumulate; an expressions scan over the outer accumulate.
- Every optimizer pass correct over these shapes.
- LSQB q7's shape executes.

**Non-Goals:** the proposal's list. Also excluded:
- value-keyed joins and the value-keyed primary-key lookup (P1, P2);
- the cross-product operator (P3);
- recursive relationships and named paths in optional legs (P4);
- marks and MERGE;
- new kernels or benchmark gates.

## Decisions

### D1. Parser

`transformMatch` sets `OPTIONAL_MATCH` when `ctx.OPTIONAL()` is present. Hinted clauses of either type keep the hint rejection.
- `UnsupportedSyntax.OPTIONAL_MATCH` is removed and code 42 retired. `ParserContractsTest` checks that the code stays unused, and its count becomes 44.
- The corpus entry `unsupported-optional-match` becomes accepted shape entries: first clause, after a match, chained, inside a WITH part, with WHERE, and with an inline property.
- The `MatchClause` and `package-info` Javadoc are corrected.

### D2. Binder

- **Normalization.** `mergeMatchClauses` merges only when every reading clause of the part is `MATCH`. Otherwise the part keeps one `BoundMatchClause` per clause, each with its own predicate. `NormalizedQueryPart` already holds a list.
- **Label pruning** skips optional clauses. `republishPatterns` still visits them, so references carry the final state.
- **Nullability.** A node or relationship expression records whether it was first bound by an optional clause; reuse keeps the original. Its `nullable()`, its internal ID and its value follow that flag, and properties are nullable already. Native has no binder nullability, so types and messages are unchanged. Only Ladybug4j's column nullability and the existence proof read the flag. A carried expression keeps it through `WithProjectionRewriter`. A later plain `MATCH` of the variable keeps it too, which is conservative but correct.
- **Exclusions.** A recursive relationship or named path in an optional clause fails with `LBJ-binder-unsupported-patterns` after its children bind (P4).

### D3. Planner

`planMatchClause` dispatches `OPTIONAL_MATCH` to a port of `planOptionalMatch` without mark or hint:
- **First clause.** Plan the graph with all predicates, then `Accumulate(OPTIONAL_)`, whose schema makes the accumulated expressions nullable.
- **Uncorrelated.** Plan the standalone graph, then `CrossProduct` with a new `accumulateType` field set to `OPTIONAL_`. The planner's existing cross products are `REGULAR`. Mapping keeps the change 146 placeholder (P3).
- **Correlated.** Port `getCorrelatedExprs`, `SubqueryPredicatePullUpAnalyzer` (routable constant equalities, `EQUALS` over an inner `PROPERTY`, node-ID join conditions), the `innerSelective` and cross-variable gates, and `findCorrelatedPrimaryKeyLookupKey` as an eligibility test only. Then:
  - `PRIMARY_KEY_LOOKUP` fails through `UnsupportedPlans` naming "optional match primary-key lookup" (P1);
  - `UNNEST_LEFT_JOIN` plans the leg in a new context with the non-correlated predicates. Correlated nodes use 115's ID-only scans (a full scan under a constant predicate), with `rectifyDomain` capping at the previous plan's estimate. The analyzer's join conditions are the keys;
  - `CORRELATED` wraps the previous plan in `Accumulate(REGULAR)` of the correlated expressions. A new `ExpressionsScan` record (expressions, schema with one flat group, cardinality) is the base plan of the correlated nodes' subgraph. It has the newly matched filters and a `Distinct` on the correlated expressions, as `planCorrelatedExpressionsScan`. The keys are `(e, e)`.
- **Join.** `PlanBuilder.hashJoin(…, LEFT)`, probe = previous plan. Build expressions added to the probe scope become nullable.
- **Native quirks.** An all-correlated relationship-free component is skipped, and planning falls back to a cross product when nothing can host the expressions scan (`plan_join_order.cpp:102-127,189-197`). These are ported as native has them.
- **Validation.** `PlanValidator` accepts `LEFT` joins and unmarked `OPTIONAL_` accumulates. The planner-output checkpoint accepts accumulates only in the two optional positions, and an expressions scan only in a correlated leg's build side. Marks, `MARK` and `COUNT` stay rejected.
- **EXPLAIN** prints the join type for non-`INNER` joins in native's form, read from a native `EXPLAIN` capture. `INNER` output is unchanged.

Single-part and WITH plans, every benchmark golden and every reference plan must stay byte-identical.

### D4. Optimizer

- **`CorrelatedSubqueryUnnestSolver`** is ported as native: it finds acc hash joins (probe child is an accumulate), sets `BUILD_DEPENDS_ON_PROBE`/`PROBE_TO_BUILD`, links build-side expressions scans to the accumulate by operator identity, and recurses into the probe with the outer accumulate. The link is a field the mapper resolves; the plan stays a tree.
- **SIP.** `HashJoinSipOptimizer` skips acc hash joins. Build-to-probe applies to `INNER` only. Probe-to-build follows native for `INNER` and `LEFT`, and its limit variant needs `INNER`. The 115 position barrier stays.
- **Null awareness.**
  - `RemoveUnnecessaryJoinOptimizer` ports `canBeNull` (build column of an unmarked `LEFT` join, or of an `OPTIONAL_` accumulate or cross product).
  - Projection push-down prunes `LEFT` payloads, keeps the expressions an expressions scan reads in its accumulate, and skips `OPTIONAL_` accumulates.
  - `ExistenceRewriter` reads nullability, not node kinds.
  - Limit push-down already stops at non-`INNER` joins.
- **Filter push-down** treats an `OPTIONAL_` cross product as a barrier (P5).
- **Factorization.** `FlattenRules` gets native's `LEFT` build rule: flatten every build group except one key group. The probe rule already exists.
- **Audit**, as 115 did. Every prefix of the native sequence, completed by factorization, returns the unoptimized plan's interpreter result. The plans include first-clause, unnested, correlated, chained, a WITH between optional legs, an aggregate over null-extended rows, and a limit above a left join, over seeded graphs, with and without statistics. A defect becomes an I-note and a fix.

### D5. Processor

- **Mapping.** `rejectHashJoin` accepts `LEFT` with internal-ID keys and still rejects `MARK`, `COUNT` and value keys. `rejectAccumulate` accepts unmarked `OPTIONAL_`. `ExpressionsScan` maps to a `FactorizedTableScan` over the linked accumulate's table. A `LEFT` join with an unflat probe key is a `PlannerInvariantException`.
- **Left probe.** `FlatKeyState` gains a left mode, chosen once at mapping. When a probe tuple's chain yields no match, when its key is null, or when the table is empty, it emits one row: probe columns as they are, and every payload written null. The no-match decision uses `NO_ENTRY`, so the table is unchanged. Matches keep the one-match-per-batch emission. Counters add null-extended rows. The unflat state is unreachable for `LEFT`.
- **Nullable payloads.** `VectorLayouts.of` gives a left join's payload columns nullable layouts, including `INTERNAL_ID`, from the schema's nullability. `TableColumnGather` gets a null-row write per form. A node or relationship value column is nulled as a whole, not field by field. A list payload group restored unflat is set to one null entry, as native's `setAsSingleNullEntry` does.
- **Optional accumulate.** The accumulate's finalize appends one all-null tuple when the merged table is empty. It does this once, after every worker, so the result does not depend on worker count. The scan is unchanged.
- **Expressions scan.**
  - The accumulate's table gets a second reader. Each reader retains its own lease of the table, and the table is released when the last scan closes.
  - The pipeline order is the accumulate sink, then the build pipeline starting at the expressions scan, then the probe pipeline starting at the accumulate's scan. It comes from `BUILD_DEPENDS_ON_PROBE` in the existing dependency builder; a cycle stays an invariant failure.
- **Null bound nodes.**
  - CSR extend skips a selected row whose bound internal ID is null; its batch validation checks for nulls once per batch.
  - A distinct over a nullable internal ID groups the null once, under the shared table's null-key policy.
  - An inner probe already never matches a null key.
- **Allocation.** The left probe's matched and null-extended paths, and the expressions scan, get `ThreadMXBean` steady-state tests.

### D6. Evidence

- **Binder corpus.** Add bound entries (native column names, types and order) for first clause, after a match, chained, WHERE, inline property, a WITH between legs, and node values. Add error entries for a scope error inside an optional WHERE, and a variable from a dropped part. Regenerate with `tools/generate-binder-fixtures.py` (released `liblbug`).
- **Captures.** Extend `--database graph-values-db` with no schema change:
  - first clause empty and non-empty;
  - after a match, with KNOWS mostly missing;
  - WHERE in the leg;
  - an unnested leg (constant-filtered correlated node);
  - chained legs;
  - a WITH between legs;
  - a later `MATCH` over an optional variable;
  - `COUNT(*)` and `COUNT(b)` over null-extended rows;
  - null node values;
  - an LSQB q7-shaped query (two optional legs, `count(*)`).

  Record native `EXPLAIN` for each planner scenario, to confirm the strategy, in `fixtures/native-v49/provenance/optional-match-native-facts.md`, with the native facts this change relies on. `GraphValueCompatibilityTest` and the Python `test_graph_values.py` compare them as multisets.
- **Unit tests.** In-memory sources with hand-derived expectations, plan tests for every planner scenario, 1 and 3 workers, interpreted, eager and adaptive.

LSQB q7 itself runs on the maintainer's AWS matrix; locally only its graph-values-shaped capture runs. No performance claim and no new kernel, so no gate or kernel decision record.

## Risks / Trade-offs

- [Nullable `INTERNAL_ID` layouts could leak into inner paths and change their speed or allocation] → nullability is decided from the plan per column. Only left-join payloads, `OPTIONAL_` accumulate columns and expressions-scan outputs become nullable, and every existing allocation test and golden must stay unchanged.
- [The expressions scan gives the accumulate's table two readers, a new ownership shape] → per-reader leases, a close-order test (either reader first), and cancellation of the build pipeline while the accumulate scan is unstarted.
- [The binder's nullability flag drifts from native, which has none] → it changes no type or message; the binder corpus pins column types.
- [Native's correlated strategy is chosen by fork-specific gates that later tags may change] → the port follows `v0.22.1` only, and native `EXPLAIN` captures pin the chosen strategy per scenario.
- [Common queries with a property-correlated WHERE fail at mapping] → a deterministic diagnostic before side effects; P2 asks for an owner.
- **Plan findings for the gate:**
  - **P1:** a leg native plans as a primary-key lookup fails through `LBJ-planner-unsupported-plans`. Ladybug4j's `QueryPrimaryKeyLookup` resolves internal IDs, while native's probes the index by a value expression. Such a leg is always property-correlated, so it would also need P2's value keys. Alternative: fall back to `CORRELATED`, as native does when its optimizer is disabled. That gives the same results with a non-native plan.
  - **P2:** joins on non-internal-ID keys keep failing at mapping with `LBJ-processor-hash-join`. They come from correlated legs over an outer property (`WHERE b.x > a.x`) and from cross-variable unnested legs. No change in the order table owns value-keyed joins, and change 117 will need them for correlated `EXISTS` and `COUNT` predicates. Recommendation: the maintainer assigns a value-keyed hash-join change before 117. The shared hash table (change 36) already hashes and compares those key types.
  - **P3:** an uncorrelated optional leg plans the native `OPTIONAL_` cross product and fails at mapping with `LBJ-processor-cross-product`. Change 146 must then map the optional cross product as well; recommend adding that to 146's scope.
  - **P4:** recursive relationships and named paths in optional legs fail while binding. Native always plans them `CORRELATED`, and returns a non-null empty path for an unmatched named path (`cast.test:1407-1409`). Neither is specified for the recursive runtime of changes 110-114.
  - **P5:** filter push-down stops at an `OPTIONAL_` cross product, where native code would push into it and could rewrite it as an `INNER` join. If a capture shows native doing that on a reachable query, it is a native defect handled as 115 I10 was. Since the cross product is not mapped in this change, no result depends on it yet.

## Open Questions

- The exact native `EXPLAIN` text of a `LEFT` join and an expressions scan is read from the capture in task 3.4. It changes only printer strings.

## Implementation notes

- **I1.** Gate decisions of 2026-11-08: P1–P5 accepted as written.
  - P1: a primary-key lookup leg fails through `LBJ-planner-unsupported-plans`.
  - P2: value-keyed joins keep failing at mapping with `LBJ-processor-hash-join`; the maintainer will place a value-keyed hash-join change before 117.
  - P3: an uncorrelated leg keeps the cross-product placeholder, and change 146 takes the optional cross product.
  - P4: recursive relationships and named paths in optional legs fail with `LBJ-binder-unsupported-patterns`.
  - P5: filter push-down stops at an `OPTIONAL_` cross product, and native's behaviour is checked by capture.
- **I2.** Planner model.
  - **Value keys.** `LogicalOperator.HashJoin` gains `valueConditions`, a list of `JoinCondition` pairs, empty for every join except an optional leg correlated through a non-ID expression. `conditions()` lists value conditions first, then node IDs, which is native's order for both strategies. Without them, the P2 legs could not be represented at all: `HashJoin` accepted only internal-ID keys.
  - **Optional cross product.** `CrossProduct` gains an `accumulateType` (`REGULAR` for every existing producer).
  - **Expressions scan.** A new `ExpressionsScan` record. Its link to the outer accumulate is not stored: `CorrelatedScans.link` derives it the way the native solver does. A left join whose probe, below flattens, is an accumulate is the link point. The validator, the reference interpreter and the mapper all use it.
  - **Marks.** A logical `Accumulate` has no mark, so the planner delta's "Marked accumulate" scenario holds by construction and has no test.
- **I3.** Planning inputs per clause. `Planner.matchPlannings` computes each match clause's carried IDs and optional leg from the schema of the plan before it, built incrementally from the reference plans of the earlier clauses. The scope does not depend on join order, so every join order agrees.
  - A plain `MATCH` after an optional clause in the same part correlates every node ID in scope. Before this change, carried IDs came only from the previous part's projection; at a part boundary the two rules give the same set.
  - The join-order step now enumerates and rectifies clause by clause (`enumerateClause`, `clausePrefix`), so an optional leg's correlated domains and its expressions-scan estimate use the chosen plan before it. The estimator records the outer cardinality of each correlated expression (`rectifyCorrelated`); with none recorded, the expressions scan estimates 1. Its trace line reads `clause N:` where it read `part N:`.
- **I4.** Native `EXPLAIN LOGICAL` on the graph-values fixture agrees with the strategy each planner scenario chooses:
  - first clause: an accumulate;
  - uncorrelated: an optional cross product;
  - a constant-filtered correlated node: unnested, a single left join;
  - an outer property in the WHERE: correlated, with an expressions scan, a distinct and a filter in the leg;
  - two chained legs: two accumulates and two expressions scans;
  - `b.id = a.id`: native's expressions-scan primary-key lookup, which P1 rejects.

  Native `EXPLAIN` never prints a join type, so `PlanPrinter` adds a Ladybug4j line, `join: LEFT`, for non-inner joins, and `accumulate: OPTIONAL_` for optional accumulates and cross products. Inner plans print as before.
- **I5.** Optimizer.
  - **Solver.** `CorrelatedSubqueryUnnestSolver` sets `BUILD_DEPENDS_ON_PROBE`/`PROBE_TO_BUILD` and keeps the semi-mask position, so a planner prohibition survives. `PlanValidator` accepts that SIP only on a correlated leg (`isSolvedCorrelatedLeg`), because it places no semi masker.
  - **SIP.** `HashJoinSipOptimizer` skips correlated legs. It gives build-to-probe SIP to `INNER` only, and native probe-to-build SIP to `INNER` and `LEFT`. Rebuilt joins keep their value conditions.
  - **Join removal.** `RemoveUnnecessaryJoinOptimizer` ports `canBeNull`/`keptSideKeysCanBeNull`.
  - **Projection push-down** keeps every condition's keys, including build-side value keys, and leaves an `OPTIONAL_` accumulate's subtree alone (native `visitAccumulate`).
  - **Filter push-down** restarts below an `OPTIONAL_` cross product (P5).
  - **Existence rewrite.** `ExistenceRewriter` treats any property of an optional variable as nullable.
  - **No change needed.** The left-join build flatten rule already held: `hashJoinBuildFlattens` is native's join-type-independent "flatten all but one key group". Limit push-down already stopped at non-inner joins.
  - **Audit.** `OptionalMatchOptimizerTest.everyPassPreservesResultsOnOptionalPlans` runs every prefix of the native sequence, completed by factorization, plus the full sequence with statistics, over 12 optional plans and 16 (respectively 4) seeded graphs. It found no pass defect.
  - **Reference interpreter.** `LogicalPlanInterpreter` gained left joins, optional accumulates and cross products, and expressions scans over a shared accumulate table.
  - **Mark-join stand-in.** `RewritePassesTest`'s "non-inner join declines SIP" stand-in is now a mark join.
- **I6.** Execution.
  - **Left probe.** `HashJoinProbe.FlatKeyState` gains a left mode, fixed at mapping. It tracks whether the current probe tuple is still open and whether it matched. A tuple without a match emits one batch whose payloads are written null; that covers a null key, an empty table, and an exhausted chain. The table is unchanged.
  - **Nullable output.** Only the left probe's internal-ID output vectors switch to nullable. Scalar layouts and node-value structs already carry validity, so a node or relationship value is null as a whole.
  - **List payloads.** Left builds can carry list payload groups (the build-side rule flattens all but one key group, not every non-key group), so a miss resets each list group to one null entry, as native `setAsSingleNullEntry` does.
  - **Counters.** Null-extended batches count as output, selected and flattened rows, not as matches; no new profile metric was added.
  - **Nullable collector columns.** `ResultCollector` takes per-column internal-ID nullability from the expressions (`PhysicalMapper.collector`), so an accumulate over null-extended rows keeps its nulls.
  - **Accumulated-table scan.** `FactorizedTableScan` gains a column subset and a null row when empty. The optional accumulate's scan yields one all-null row when no worker accumulated any, decided once through the shared row ranges, so the result does not depend on worker count. An expressions scan is a second `FactorizedTableScan` over the linked accumulate's collector, reading only its expressions' columns. `RowBuffer.copyRows` skips columns without a target vector.
  - **Pipelines.** The collector's shared state owns the table until the execution closes, so both readers lease nothing more. Drafts are memoized per sink, so the build pipeline simply depends on the collector pipeline; native instead re-parents the collector onto the join (`mapSIPJoin`).
  - **Null bound nodes.** `ScanRelTable` skips a null bound node, one check per input tuple, since the bound group is flat.
  - **Correlated legs under statistics.** The first execution run showed the join-order step choosing a leg plan without the expressions scan: correlated nodes were marked trivial, so a relationship scan "covered" them, and the leg's filter then read an outer property out of scope. Two changes follow native: expressions-scan nodes are never trivial, and a relationship scan with one correlated endpoint is anchored on it (`PlanBuilder.relScanDirections`, native `planRelScan`). Native applies the same anchoring to the carried nodes of a plain `MATCH`; that is left unchanged here, so WITH plans keep their goldens.
  - **Evidence.** `LeftHashJoinTest` (null extension, empty build, null keys, many matches, alternating, multiplicity, two-key partial match, the unflat-probe-key invariant; both table variants, one and the default partition count, 1 and 3 workers). `HashJoinTest.nullOfEveryPayloadForm` and `leftProbeAllocationBudget`. `OptionalMatchQueriesTest` (14 queries, hand-derived, interpreted/eager/adaptive × 1/3 workers, plus cancellation, memory denial and evaluation error at baseline).
- **I7.** Evidence and a defect the captures found.
  - **Captures.** `--database graph-values-db` adds 11 `optional-*` captures, generated with the released `lbug` v0.22.1. After regeneration the existing captures' expected rows are byte-identical; only raw shell logs and database bytes changed. `GraphValueCompatibilityTest` and the Python `test_graph_values.py` compare them as multisets. `fixtures/native-v49/provenance/optional-match-native-facts.md` records the native facts, and the generator's `--check` and `tools/verify-provenance.py` pass. Native confirms the first-clause null row (`1,0`), whole-null node values, and 2,858 rows for `optional-count`.
  - **Defect.** The first comparison of `optional-chained` returned 62 rows where native and a hand derivation give 60. A correlated leg's distinct over a nullable internal ID kept its null group, but the aggregate scan wrote that key into a non-nullable `INTERNAL_ID` vector, so the null became node offset 0:0, and person 0 joined twice. `VectorLayouts.of(BoundExpression)` now gives nullable internal-ID layouts to nullable expressions for aggregate, distinct and order-by payloads and outputs and for hash-join build payloads. `OptionalMatchQueriesTest.chainedLegsKeepTheNullGroupNull` pins it on the in-memory graph.
  - **Binder corpus.** 13 entries (2 errors, 9 bound, 2 unsupported) are regenerated with the released `liblbug`. All 499 entries agree, and no new native template appeared.
  - **Coverage notes.** The optimizer scenario "Left join with a small probe side" is checked against the reference interpreter for a fixed seed that gets probe-to-build SIP and one that declines it, not on the runtime with 3 workers. The pipeline-runtime scenario "Null outer node ID" holds by its outcome: the expressions scan emits the null, its distinct keeps one null group, the inner join of the leg drops it, and the left join null-extends the outer row. No extension ever starts from the expressions scan, because nothing extends from it (native `tryPlanINLJoin`).
- **I8.** Support claims, regenerated with `make support-matrix build-manifest`:
  - parser `Parser` (WITH parts and OPTIONAL MATCH);
  - binder `Binder`, `NormalizedQueryPart` and `BoundMatchClause`;
  - planner `Planner`, `JoinType` (INNER and LEFT), `AccumulateType` (REGULAR and unmarked OPTIONAL_), and the new `JoinCondition` and `CorrelatedScans` entries;
  - optimizer `CorrelatedSubqueryUnnestSolver` (implemented), `RemoveUnnecessaryJoinOptimizer`, `ProjectionPushDownOptimizer`, `FilterPushDownOptimizer` and `HashJoinSIPOptimizer`;
  - processor `HashJoin` (left joins on internal-ID keys), `FactorizedAccumulate` (unmarked optional accumulates map), `FactorizedTableScan` and `ScanRelTable`.

  `docs/not-for-humans/architecture-map.md` gains the two planner rows and updated scopes, as `ArchitectureMapTest` requires. The `UnsupportedSyntax.OPTIONAL_MATCH` entry is gone, and the placeholder audit now uses a mark join for "subqueries", adds the optional-match primary-key lookup row, and a count join for non-inner joins.
- **I9.** Verification follow-up of 2026-11-09.
  - **Defect.** A correlated leg whose only correlation is an outer property (`MATCH (a) OPTIONAL MATCH (b) WHERE b.ID > a.ID`) crashed the planner: no query graph hosted the expressions scan, so the left join's build side lacked its key. `Planner.planQueryGraphCollection` now ports native's fallback (`plan_join_order.cpp:182-189`): `Distinct(ExpressionsScan)` becomes the last cross-product input of the leg. The leg still fails at mapping on its value key (P2), which `OptionalMatchQueriesTest.nonIdKeyRejected` pins.
  - **Marks.** A logical accumulate has no mark, so the planner and pipeline-runtime deltas now state that a marked accumulate is unrepresentable, not rejected (`PhysicalMappingTest.accumulateCarriesNoMark`).
  - **Nullability.** `Schema` has no nullability. The binder's optional flag makes every expression an `OPTIONAL_` accumulate or a left join's build side adds nullable; `OptionalMatchPlanningTest.optionalAccumulateExpressionsAreNullable` and `leftJoinBuildPayloadsAreNullable` pin it over the planned optional queries, so `OperatorSchemas` needs no change, contrary to task 3.1's wording.
  - **Two readers.** `AccumulateTableReadersTest` pins I6's ownership: either reader may close first, the other still reads the table, and counters return to zero only at execution close; a cancel in the build pipeline before the accumulate scan starts leaves the baseline.
  - **Pipeline shape.** The expressions-scan pipeline ends in the leg's distinct, the left build ends a later pipeline, and the probe pipeline depends on the collector and the left build directly and on the expressions-scan pipeline transitively.
  - **Captures** also run through `Connection` with 1 and 3 workers, in Java and Python.
  - **Payload pruning.** Accepted 2026-11-09: projection push-down prunes a left join's unused property payloads and keeps node internal IDs, as for every join (native would also drop the unused `b._ID`). The optimizer delta says so; `OptionalMatchOptimizerTest.unusedOptionalPayloadPruned` asserts it.
