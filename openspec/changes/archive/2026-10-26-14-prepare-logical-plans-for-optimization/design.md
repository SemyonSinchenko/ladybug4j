# Design

## Context

See `proposal.md` (Why) for the motivation, and the two spec deltas for the contract. This section lists only the current state that shapes the approach.

**Current Ladybug4j state (stage 13):**
- `LogicalOperator` is a sealed interface with one record per emitted operator. Each canonical constructor derives its schema through `OperatorSchemas`, and the same call checks scope (`requireEvaluable`, `requireInScope`) and flatness (`requireFlattened`). `GroupDependencyAnalyzer.requireAtMostOneUnflat` also throws while a projection schema is derived.
- Flattens are inserted inline by `PlanBuilder.flattens(plan, groups)`. Callers include `PlanBuilder` (filter, extend, hash join, intersect) and `Planner.planProjectionBody` (aggregate, distinct, order-by, projection one expression at a time, limit). The per-operator rules live in `OperatorSchemas.*Flattens`.
- `PlanValidator` is package-private. Its whole-plan checks (coverage, conjuncts, result columns) run once in `Planner.plan` and in `JoinOrderEnumerator` for complete graph plans.
- `LogicalPlan` is a record `(root, result)` and computes pre-order operator IDs on demand.
- Retention gets `offer(List<LogicalOperator> retained, candidate)`. `CanonicalRetention` deduplicates with `List.contains`, a structural `equals` that costs O(tree) per retained plan.
- The DP shares subtree objects between plans, and possibly between both sides of one join (for example, a level-1 scan reused on the probe and build sides of a cycle join). Object identity is therefore not a unique position inside a plan.
- `LogicalPlanInterpreter`, `NaiveMatcher`, and `InMemoryGraph` are test code in `:main` (stage-13 D9). Stage 18 owns real evaluators.

**Native facts at `v0.21.1`** (task 1.1 re-reads them with `git show v0.21.1:` and records them in the planner fixture manifest):
- **Pass order.** `Optimizer::optimize` runs `RemoveFactorizationRewriter` first, then the rewrite passes (filter, projection, order-by, and limit push-down; `HashJoinSIPOptimizer`; `TopKOptimizer`; …), and later `FactorizationRewriter`.
- **SIP.**
  - `SIPInfo{position, dependency, direction}` is carried by `LogicalHashJoin` and `LogicalIntersect`.
  - `SemiMaskPosition`: `NONE=0, ON_BUILD=1, ON_PROBE=2, PROHIBIT_PROBE_TO_BUILD=3, PROHIBIT=4`. `SIPDependency`: `NONE=0, PROBE_DEPENDS_ON_BUILD=1, BUILD_DEPENDS_ON_PROBE=2`. `SIPDirection`: `NONE=0, PROBE_TO_BUILD=1, BUILD_TO_PROBE=2, FORCE_BUILD_TO_PROBE=3`.
- **Build-to-probe SIP** (`tryBuildToProbeHJSIP`) sets `ON_BUILD`/`BUILD_DEPENDS_ON_PROBE`/`BUILD_TO_PROBE`. Semi maskers are chained on the build root, one per target kind and join node ID; their targets are scans (`SCAN_NODE`) or neighbour extends (`EXTEND_NBR_NODE`) of that node on the probe side.
- **Probe-to-build SIP** sets `ON_PROBE`/`PROBE_DEPENDS_ON_BUILD`/`PROBE_TO_BUILD`. Maskers are chained on the probe root, the probe child is wrapped in `LogicalAccumulate(REGULAR)`, and the targets are on the build side. Intersect SIP is always this form.
- **Semi masker.** `LogicalSemiMasker(keyType, targetType, key, nodeTableIDs, child)` copies its child's schema and holds raw target pointers. `SemiMaskKeyType`: `NODE=0, PATH=1, NODE_ID_LIST=2`.
- **Top-k.** `LogicalOrderBy` has optional `skipNum`/`limitNum`; `isTopK()` means a limit is present. `TopKOptimizer` folds `Limit` over `MultiplicityReducer` over `[Projection]` over `OrderBy` into the order-by and returns the projection or order-by. Printing is `keys + " "`, then `"SKIP n"`, then `"LIMIT m"`, with no separator between them.
- **Primary-key scan.** It is not a separate operator. `FilterPushDownOptimizer::visitScanNodeTableReplace` *pops* the single-table PK equality conjunct, sets `scanType = PRIMARY_KEY_SCAN`, and attaches `PrimaryKeyScanInfo(rhs)`. The constant is required, and the rewrite needs a PK index. Range PK scans (ART only) and `SECONDARY_INDEX_SCAN` exist. `encodeJoin` prints `IndexScan` for both index types. `QUERY_PRIMARY_KEY_LOOKUP` is a subquery-only operator (`plan_subquery.cpp`) and is not used here.
- **Pushed predicates.** `setPropertyPredicates(vector<ColumnPredicateSet>)` exists on `LogicalScanNodeTable` and on `LogicalExtend`, one set per property. `ColumnPredicateUtil::tryConvert` accepts `column <cmp> literal` (reversed when the literal is on the left) and `IS NULL`/`IS NOT NULL`. They are zone-map hints: `finishPushDown` still appends every predicate as a filter.
- **Retention.** `SubgraphPlans::addPlan` encodes a plan by the flatness of each selected node's group (`encodePlan`). It keeps one plan per code, replaces it only when the new plan's cost is `<` (strictly), and refuses a new plan when `plans.size() > MAX_NUM_PLANS (16)`. Cost and cardinality are `uint64`.
- **Join type.** `JoinType`: `INNER=0, LEFT=1, MARK=2, COUNT=3`. `LEFT` and `MARK` carry a mark expression.

**Corrections found by task 1.1** (recorded in the manifest facts):
- **Retention cap.** Native `addPlan` returns `false` for *every* offer once `plans.size() > MAX_NUM_PLANS`, including a strictly cheaper plan for a known key, not only for a new key. `CostBasedRetention` follows native: with 17 keys kept, every further candidate is rejected and counted as truncation.
- **Probe-to-build limit push.** When a literal `LIMIT` sits above the join through a projection/multiplicity-reducer tail and the build side is unique per key, native `tryProbeToBuildHJSIP` inserts `Limit` over `MultiplicityReducer` between the `Accumulate` and the masker chain. This stage does not represent that variant: a masker under `ON_PROBE` must be reached from the accumulate through maskers only, so the pushed-limit shape fails target resolution. The stage that ports the SIP pass adds it with its own fact.
- **Mask targets.** Native never targets an index scan (`getScanNodeCandidates` skips non-`SCAN` scans), so `SemiMaskTargets.resolve` skips `PRIMARY_KEY_SCAN` scans too.
- **Planner-set SIP prohibitions.** Native's planner, not only the optimizer, writes SIP positions. `appendHashJoin` sets `PROHIBIT_PROBE_TO_BUILD` when the probe cardinality exceeds the build's by `SIP_RATIO` (`append_join.cpp:42`), and `appendIntersect` sets `PROHIBIT` on the same condition (`append_join.cpp:123`). These two forms, with dependency and direction `NONE`, are planner output. The Ladybug4j planner has no cardinalities yet and still emits `NONE`. A hash-join `PROHIBIT` comes from filter push-down and stays rewrite-only.
- **Flattens above SIP roots.** `FactorizationRewriter` runs after `HashJoinSIPOptimizer` and appends a join's probe/build flattens above whatever is at that child, so a factorized SIP plan has `Flatten` operators between the join and its masker chain or accumulate (for example, `INTERSECT → FLATTEN → ACCUMULATE → SEMI_MASKER`). SIP placement and target resolution skip those flattens.
- **Skip-only limits.** `TopKOptimizer::visitLimitReplace` leaves a `Limit` without a limit count alone (`top_k_optimizer.cpp:36`), so an order-by never carries a skip without a limit.

## Goals / Non-Goals

**Goals:**
- Stage 17 can express every native pass that the benchmark needs as a plain function `LogicalOperator → LogicalOperator` over immutable records, in native order, with validation only at checkpoints.
- Each benchmark-relevant optimizer decision has a typed home in the plan: SIP, masks, accumulate, top-k, PK scan, pushed predicates, and estimates.
- The stage-13 goldens and enumeration results stay byte-identical.

**Non-Goals:**
- A visitor framework, a mutable plan graph, or memo/e-graph structures.
- Ports of native rewrite passes. Strip and reconstruction are the exception: the proposal's round-trip acceptance requires them, and they reuse the planner's existing flatten rules.
- Range PK scans, secondary index scans, `PATH`/`NODE_ID_LIST` masks, `FORCE_BUILD_TO_PROBE`, outer and mark joins, and optional accumulate. Each is representable as an enum value only and fails through the unsupported-plan entry.

## Decisions

### D1. Construction derives; checkpoints enforce

`OperatorSchemas` is split into two kinds of methods:
- **Derivation** (`scan`, `extend`, `filter`, `projection`, …) computes the native schema and never calls `requireEvaluable`, `requireInScope`, or `requireFlattened`.
  - Projection derivation drops `requireAtMostOneUnflat` and uses `leadingGroup`, already the lowest-position rule.
  - An out-of-scope expression in a projection is placed as native `computeFactorizedSchema` would place it: as a dependent-free expression in a new single-state group. The checkpoint then reports it.
- **Checks** (`requireEvaluable`, `requireInScope`, the `*Flattens` rules) are called only from `PlanValidator`.

Record constructors keep only the structural checks that derivation itself needs:
- non-null fields;
- non-empty key lists;
- arity (intersect builds equal to key count);
- extension endpoints matching the relationship;
- an existing flatten group position;
- an extension's neighbour and an intersection node that the input does not already bind, because deriving would rebind an in-scope expression;
- `requireOwnProperties` and `requireNotInternalId`;
- a supplied schema that differs from the derived one.

"Flatten of an already-flat group" moves to the validator, because it can appear mid-rewrite.

`PlanValidator` becomes public, with `enum Checkpoint { FLATTEN_FREE, PLANNER_OUTPUT, FACTORIZED, PHYSICAL_MAPPING }` and `validate(LogicalPlan, BoundStatement, Checkpoint)`. Every checkpoint runs a per-operator walk (scope, arity, the D6 field rules) and the existing whole-plan checks (coverage, conjuncts, result columns). The checkpoints differ as follows:

| Checkpoint | Flatness | Flatten present | Optimizer-only shape | Unsupported kinds |
|---|---|---|---|---|
| `FLATTEN_FREE` | not checked | rejected | allowed | rejected |
| `PLANNER_OUTPUT` | checked | allowed | rejected | rejected |
| `FACTORIZED` | checked | allowed | allowed | rejected |
| `PHYSICAL_MAPPING` | checked | allowed | allowed | rejected |

SIP placement and mask-target resolution run at every checkpoint that admits maskers, as the spec requires a masker without a target to fail everywhere. `PHYSICAL_MAPPING` therefore applies the `FACTORIZED` rules in this stage; it is the name callers use before mapping.

The planner-output checkpoint is what `Planner.plan` and plan assembly (D5) run. The enumerator runs the graph-level subset at `PLANNER_OUTPUT`. Violations carry the checkpoint name and the operator ID.

Unsupported kinds (non-`INNER` joins, non-`REGULAR` accumulate, `PATH`/`NODE_ID_LIST` keys, non-scan/extend mask targets, range or secondary scans) throw `UnsupportedFeatureException` through `UnsupportedPlans`, not `PlannerInvariantException`. They are unsupported features, not bugs.

*Alternative:* keep the checks in constructors behind a "lenient" flag. Rejected, because it adds hidden mode state to every record and still cannot build native intermediate plans without threading the flag through every rewrite.

### D2. Copy-on-write through `withChildren`

Each record implements `LogicalOperator withChildren(List<LogicalOperator> children)`. It returns `this` when every child is identical (`==`). Otherwise it calls the canonical constructor with `schema = null`, so the schema is re-derived. A small package-level utility `PlanRewrites` provides:
- `replaceChild(operator, index, child)`;
- `replace(LogicalPlan plan, int operatorId, LogicalOperator replacement)`. It walks the pre-order path to the ID and rebuilds only that path with `withChildren`. Replacement is positional because one object may occur at several positions (Context).
- `transformUp(LogicalOperator root, UnaryOperator<LogicalOperator> rule)`. Post-order: children first, then `rule` on the rebuilt node. A subtree whose rule returns the same instance is reused. This is the native `visitXReplace` shape, with a `switch` inside `rule` instead of a visitor hierarchy.

Rebuilding a path re-derives O(depth) schemas. Plans have at most a few dozen operators, which is plan-time cost bounded by plan size.

*Alternative:* a mutable operator graph with `setChild`, as native does. Rejected, because it breaks the immutability and sharing that the enumerator and concurrent planning rely on.

### D3. Operator IDs and estimates on `LogicalPlan`

`LogicalPlan` becomes a final class with accessors `root()` and `result()`, so callers do not change, plus `estimates()`. Its constructor computes the pre-order operator array once. It also builds an `IdentityHashMap<LogicalOperator, int[]>` of positions.
- `operator(int id)` always resolves.
- `operatorId(LogicalOperator)` resolves only a single-occurrence operator and otherwise throws, naming the positions.
- `equals` and `hashCode` cover `root` and `result` only. The record form is dropped because a record cannot exclude a component from equality without surprising overrides.

`PlanEstimates` is an immutable side table. It holds two `long[]` arrays indexed by operator ID, cardinality and cost, with `-1` meaning "no estimate", and is sized to the plan. `LogicalPlan.withEstimates(PlanEstimates)` returns a plan with the same root and rejects a size mismatch. `PlanEstimates.Builder.set(id, cardinality, cost)` rejects IDs out of range and negative values. Values are non-negative `long`s, mirroring native `uint64`. A stage-17 estimator saturates at `Long.MAX_VALUE`, and this stage does not compute any.

Estimates are bound to one plan instance. A rewrite produces a new `LogicalPlan` with no estimates, and stage 17 re-estimates it. Estimates are never carried across positions.

### D4. Retention with fingerprints and a cost seam

`SubgraphPlanRetention.offer` changes to `offer(RetainedPlans retained, Candidate candidate)`:
- `Candidate(LogicalOperator plan, int fingerprint, long factorizationKey)` is built once per offered plan by the enumerator.
  - `fingerprint` is the plan's structural `hashCode()`, computed once.
  - `factorizationKey` is native `encodePlan`: bit `i` is the flatness of the group of the `i`-th selected node in query-graph order. The 64-variable limit makes a `long` sufficient.
- `RetainedPlans` holds parallel lists of plans, fingerprints, keys, and costs. It offers `containsDuplicate(candidate)`, which compares fingerprints and calls `equals` only on a fingerprint match.

`CanonicalRetention` keeps its stage-13 behaviour (per-root-kind cap, canonical order), but deduplicates through `RetainedPlans`. The enumeration tests then pin identical plan lists and truncation counts.

`CostBasedRetention(PlanCostModel model)` implements native `addPlan`:
- reject every candidate when `keys > MAX_NUM_PLANS` (Context corrections);
- otherwise add a new key;
- for a known key, replace the plan only when `model.cost(candidate) < retained cost`.

`PlanCostModel` is a one-method interface, `long cost(LogicalOperator plan)`. It is a real boundary: tests use a table-driven model now, and stage 17 provides the estimator. The model is called exactly once per candidate.

The enumerator's complete-plan collection uses the same fingerprint dedupe instead of `List.contains`.

### D5. Public plan assembly

`Planner.assemble(BoundStatement statement, List<LogicalOperator> graphPlans)` is public:
1. It requires one plan per query graph in collection order. Each is validated with the existing `validateGraphPlan` against the conjuncts that native assigns to that graph (`graphBuilders`).
2. It combines them with `CrossProduct`, left to right.
3. It applies the leftover conjuncts as filters.
4. It plans the projection body (the current private `planProjectionBody`).
5. It validates at `PLANNER_OUTPUT`.

An `EmptyResult` is valid only as the whole plan of a query graph that binds no table (native `QueryGraph::isEmpty`). Graph-plan validation rejects it anywhere else. Whole-plan validation maps each `EmptyResult` to the graph whose first node it holds in scope, requires that graph to be empty, and leaves that graph's nodes, relationships, and assigned conjuncts out of the coverage and conjunct checks.

`Planner.plan` becomes `assemble(statement, referenceGraphPlans(statement))`; `referenceGraphPlans` is public so an optimizer can compare alternatives with the reference. The structural-equality test against the reference path is therefore trivially true for the reference input and meaningful for alternatives. A graph that binds no table keeps its `EmptyResult` handling inside the per-graph plan, so assembly does not special-case it.

### D6. New operators and fields

All of these are records in the same sealed interface, with native names and `StableCode` enums.

- **SIP on joins.** `SipInfo(SemiMaskPosition position, SipDependency dependency, SipDirection direction)` with `SipInfo.NONE`. It is added to `HashJoin` and `Intersect` as a component that defaults to `NONE` in the convenience constructors. `PLANNER_OUTPUT` admits `NONE` and the native planner prohibitions (Context corrections); every other form is rewrite-only.
- **Join type.** `HashJoin` accepts every `JoinType`. The constructor no longer rejects non-`INNER`; validation rejects it as unsupported. No mark expression is added: no supported construct produces one, and the stage that adds outer/mark joins defines it.
- **`SemiMasker(SemiMaskKeyType keyType, SemiMaskTargetType targetType, PropertyExpression key, List<Long> nodeTableIds, LogicalOperator child)`.** Its schema is the child's.
  - **Target resolution.** `SemiMaskTargets.resolve(LogicalPlan, int maskerId)` replaces native raw pointers. The owning join is the nearest ancestor `HashJoin`/`Intersect`, reached through a chain of maskers (and an `Accumulate` for `ON_PROBE`) from that join's build or probe root. The targets are, in the opposite subtree, every `ScanNodeTable` of the key node (`SCAN_NODE`) or every `Extend` whose neighbour is the key node (`EXTEND_NBR_NODE`).
  - **Validation.** A masker must sit at such a root, its join's SIP position must match the side, its key must be one of the join's node IDs, and target resolution must be non-empty.
  - **Why structural.** Rewrites rebuild objects, so pointers or IDs would go stale. Structure is what the native passes establish anyway.
- **`Accumulate(AccumulateType type, LogicalOperator child)`.** Only `REGULAR` is supported and there is no mark. The schema is the child's in-scope expressions, re-grouped by the native `SinkOperatorUtil::recomputeSchema`, ported into `OperatorSchemas.accumulate`. Its `flatExprs` is empty for SIP use, so it never requires flattening.
- **`OrderBy`.** It gains `OptionalLong skip` and `OptionalLong limit`, the binder-evaluated counts like `Limit`, with native printing. Validation requires the native top-k shape around it: when a limit is present, no `Limit` may remain directly above, through `[Projection]`. A skip without a limit is rejected at every checkpoint.
- **`ScanNodeTable`.**
  - It gains `Optional<PrimaryKeyScan> primaryKeyScan` and `List<PushedPredicate> pushedPredicates`. `PrimaryKeyScan(PropertyExpression key, BoundExpression value, IndexAccessMode mode)` has `IndexAccessMode { NATIVE, REBUILT }`. The value is typed as any bound expression so that a non-constant value is representable and rejected by validation, as the spec's non-constant scenario requires.
  - `scanType` is `PRIMARY_KEY_SCAN` exactly when `primaryKeyScan` is present. `SECONDARY_INDEX_SCAN` is representable as a type but rejected as unsupported.
  - `IndexAccessMode` is planner-local because `:planner` must not see `storage`. Stage 19's mapper must confirm that storage offers the recorded mode and fail otherwise.
  - Validation requires: a single table ID; `key` is the node's own `PropertyInfo.primaryKey` property; a non-null literal; and no `PrimaryKeyLookupCandidate` left in `alternatives`.
  - The conjunct check counts `EQUALS(key, value)` (either operand order) as applied by the scan.
- **`PushedPredicate(PropertyExpression property, BoundExpression conjunct)`.** It is on `ScanNodeTable` and `Extend`; the native `LogicalExtend` has the same field.
  - Validation requires the property to be one of the operator's own scanned properties. The conjunct must be a comparison between that property and a literal, or `IS NULL`/`IS NOT NULL` of it. A filter elsewhere in the plan must apply the same conjunct (unique name).
  - Pushed predicates do not count toward the exactly-once conjunct check.
  - Ladybug4j stores the bound conjunct instead of a storage `ColumnPredicate`. Conversion to zone-map form belongs to the storage scan (stage 16/19), and the planner cannot depend on `storage`.
- **Supported operator set.** `Planner.requireSupported` keeps its stage-13 meaning, the operators the planner emits. A second set, `PlanValidator.REPRESENTABLE`, adds `SEMI_MASKER` and `ACCUMULATE` for rewrites. `construct(ACCUMULATE)` no longer maps to "subqueries".

### D7. Explain additions

Each operator block keeps its current lines (header, `schema:`, `alternatives:`). It then appends, only when set and in this fixed order:
- `sip: position=… dependency=… direction=…`;
- `scan: PRIMARY_KEY_SCAN(<key unique name>=<value>) mode=…`;
- `predicates: <property unique name>: <conjunct render>; …`;
- `estimate: cardinality=… cost=…`.

The order-by expression text is the native one. `encodeJoin` prints `IndexScan(var)` for a non-`SCAN` scan and stays transparent for `SemiMasker` and `Accumulate`, as native's default branch is. Because every new line is conditional, the 30 stage-13 goldens must not change. Any golden diff is a defect in this stage.

### D8. Factorization strip and reconstruction

`Factorization.strip(LogicalOperator)` removes every `Flatten` with `transformUp`.

`Factorization.reconstruct(LogicalOperator)` rebuilds bottom-up. For each operator over its already-reconstructed children, it applies the same rule the planner applied when it built that operator:
- **Filter:** `filterFlattens`.
- **Projection:** for each expression in order, `projectionFlattens` against the progressively flattened child.
- **Aggregate, distinct, order-by, limit:** their own rules.
- **Extend:** the bound group (`extendFlattens`).
- **Hash join:** the probe rules first, then the build rules.
- **Intersect:** the key groups on the probe and builds.
- **SemiMasker, Accumulate, MultiplicityReducer, NodeLabelFilter, scans, CrossProduct:** none.

The flattens are inserted through `PlanBuilder.flattens`, which keeps ascending group order. Reconstruction then calls `withChildren`.

To guarantee that `reconstruct(strip(p)) == p` for planner output, the planner and `reconstruct` share one per-operator table: `FlattenRules.childFlattens(operator, childIndex, childSchema)`. `PlanBuilder` and `planProjectionBody` call it instead of the individual `OperatorSchemas.*Flattens` calls. Projection is the only rule that interleaves flattens per expression. `FlattenRules` exposes that rule as a loop, and both callers use the loop.

This is the planner's flatten rule set packaged for reuse, not a port of native `FactorizationRewriter`. Stage 17 wraps `strip`/`reconstruct` as the native `RemoveFactorizationRewriter`/`FactorizationRewriter` positions in its pass list, and may diverge only with a recorded native fact.

### D9. Interpreter work counters and new semantics (test code in `:main`)

`LogicalPlanInterpreter.run(LogicalPlan, InMemoryGraph)` returns rows plus a `WorkCounters` record: `long[] rowsPerOperator` indexed by operator ID, `propertyValuesRead`, `edgesExpanded`, and `flattenedRows`.
- **Rows per operator:** every row an operator emits.
- **Property values read:** per emitted scan or extend row, the number of properties it scans. A PK scan emits only matching rows; the index probe itself reads no property values.
- **Edges expanded:** relationship edges an `Extend` visits after semi-mask pruning.
- **Flattened rows:** rows passing through a `Flatten`. The row interpreter is flat, so this counts the rows a flatten would expose.

New semantics:
- **Semi masks.** For a join with SIP, the interpreter evaluates the side with the maskers first, collects each masker's key IDs, and evaluates the other side with the masks applied at the resolved targets: scans skip unmasked nodes, and extends skip edges to unmasked neighbours. This follows native dependency order.
- **Pushed predicates** are ignored for row production and counters. Zone maps skip whole chunks, so crediting row-level savings would overstate them, and the filter above still applies.
- **Top-k:** order, then skip, then limit.
- **Accumulate:** identity.
- **Non-`INNER` joins:** rejected; validation already rejects them.

The interpreter stays in `:main` test sources, as in stage-13 D9. Stage 17's acceptance tests that use these counters therefore also live in `:main` tests. Turning the interpreter into a published test fixture is not needed yet.

### D10. Support metadata

- `PlannerContracts` gains implemented entries for `PlanValidator`/checkpoints, `PlanRewrites`, `PlanEstimates`, `PlanCostModel`/`CostBasedRetention`, `Factorization`, and the new records (`SemiMasker`, `Accumulate`).
- Unsupported kinds go through the existing `LBJ-planner-unsupported-plans` entry, with the kind as the detail.
- `support-matrix.json`, `build-manifest.json`, `docs/architecture-map.md`, `ProposalPlaceholderAuditTest`, and `OwnershipMetadataTest` are updated in the same change.

## Risks / Trade-offs

- [Moving checks out of constructors lets invalid intermediate plans exist longer.] → Every public producer runs a checkpoint: `Planner.plan`, `assemble`, the enumerator, and, in stage 17, the optimizer. A negative test per check proves it fires at every checkpoint where it applies, and an architecture test asserts that `OperatorSchemas` derivation methods call no `require*` method.
- [Shared subtree objects make identity ambiguous.] → IDs are positional, rewrites are positional, `operatorId(op)` fails loudly on ambiguity, and mask targets are structural.
- [`reconstruct(strip(p))` drifts from planner output when someone adds a flatten site.] → There is one `FlattenRules` table for both. The round-trip test covers all 30 reference plans and every enumerated alternative.
- [The fingerprint dedupe changes enumeration results.] → `equals` still decides on a fingerprint match, and a test pins the stage-13 plan lists and truncation counts.
- [Structural mask targets diverge from native when a rewrite moves a target scan.] → Every checkpoint that admits maskers re-resolves targets and fails when none remain. Stage 17 must re-run SIP after moving scans, as native runs SIP after the operators that manipulate hash joins.
- [`IndexAccessMode` recorded at plan time goes stale if storage changes.] → The mapper re-checks the mode (stage 19). Plans are per query and are not cached across snapshots in this prototype.
- [Interpreter counters are logical, not physical.] → They are documented as reference measurements. Stage 17 reports them as such, and physical counters arrive in stages 19–20.

## Migration Plan

Not applicable beyond updating callers in the same change. `LogicalPlan` changes from a record to a class with the same accessors. `HashJoin`, `Intersect`, `OrderBy`, `ScanNodeTable`, and `Extend` gain components, and their convenience constructors keep the stage-13 signatures with default values. `SubgraphPlanRetention.offer` changes signature, and its tests are updated.
