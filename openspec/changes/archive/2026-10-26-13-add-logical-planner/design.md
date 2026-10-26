# Design

## Context

The previous stages leave this in place:
- Stage 12 delivers the immutable bound model:
  - `BoundRegularQuery` → `NormalizedSingleQuery` → `NormalizedQueryPart`;
  - `BoundMatchClause` with a `QueryGraphCollection` of `QueryGraph`s (nodes/rels in native order), one optional `BOOL` predicate, and a parser `MatchClauseType`;
  - `BoundProjectionBody` with group keys already extended by internal IDs, aggregates, order keys, and evaluated `SKIP`/`LIMIT`;
  - `BoundStatementResult`;
  - sealed `BoundExpression` records with equality by unique name;
  - `PropertyInfo.primaryKey` per table.
- The binder gates the input. The parser rejects `WITH`, `UNION`, `OPTIONAL MATCH`, recursive paths, and parameters. The binder merges consecutive `MATCH` clauses, prunes labels, and rejects aggregates outside the projection.
- `:planner` holds only the stage-02 markers `LogicalOperator` and `LogicalPlan`. Its allowed edges are `common, binder, catalog`. Task 1.1 adds `parser` and `function` (D8). It may not reach `storage`.
- Benchmark shapes:
  - one single-node query (20);
  - paths and branches;
  - one genuine 3-cycle (30: `c→creator`, `c→post→creator`);
  - query 22 is a tree.

Native facts were gathered from `ladybug` at `git show v0.21.1:` (`src/planner`, `src/include/planner`, `src/optimizer/optimizer.cpp`). Task 1.1 re-confirms them, and the paths go into the planner fixture manifest.

**Operators and schemas**
- `LogicalOperatorType` (`logical_operator.h`) is a `uint8_t` enum with implicit ordinals 0–61:
  - `ACCUMULATE`…`NOOP`(40), then `ORDER_BY`(41), `PARTITIONER`, `PACKED_EXTEND`(43), `PATH_PROPERTY_PROBE`, `PROJECTION`(45), `QUERY_PRIMARY_KEY_LOOKUP`, `REACHABLE_COUNT`, `RECURSIVE_EXTEND`, `REL_DEGREE_TABLE`, `SCAN_NODE_TABLE`(50), `SEMI_MASKER`, …, `UNWIND_DEDUPLICATE`(61).
  - Printed names equal enum names, except `DELETE` prints `DELETE_NODE` and `EXTENSION` prints `LOAD`.
- `ExtendDirection` is `FWD=0, BWD=1, BOTH=2`. `LogicalScanNodeTableType` is `SCAN=0, PRIMARY_KEY_SCAN=1, SECONDARY_INDEX_SCAN=2`.
- `FactorizationGroup` has `flat`, `singleState` (which implies flat), `cardinalityMultiplier`, and expressions. `Schema` has groups, a factorization tree (used only by packed extend), the name→group map, and `expressionsInScope`. Projections narrow the scope but keep the groups.

**Planning flow**
- `planSingleQuery`: `PropertyCollector` gathers all used properties per pattern; then `planQueryPart` runs reading clauses, then `planProjectionBody`.
- `planMatchClause` goes to `planQueryGraphCollection`:
  - conjuncts come from `splitOnAND`;
  - each conjunct is assigned to the first graph that can project it; variable-free conjuncts stay unassigned;
  - each graph is planned, the results are combined left to right with `appendCrossProduct`, and the leftover conjuncts become top filters.
- Within a graph, one `Filter` per conjunct is attached when the new subgraph first covers it (`getNewlyMatchedExprs`).

**Join-order DP (`plan_join_order.cpp`)**
- `SubqueryGraph` is two `bitset<64>`s. A level is the number of selected nodes plus rels. A rel scan selects only the rel bit, and its endpoints are implied.
- Base scans:
  - `planNodeScan` is `ScanNodeTable` with every collected property, plus level-1 filters;
  - `planRelScan` runs per allowed direction: an ID-only scan of the bound node, then `Extend` with the rel's properties.
- `planLevel`:
  - levels up to `MAX_LEVEL_TO_PLAN_EXACTLY = 7` are planned exactly, by WCOJ (`leftLevel > 1`) and inner join;
  - above 7, planning falls back to a left-deep `planInnerJoin(1, level−1)`.
- `planInnerJoin` tries INL extend (one join node, one side a single rel) before hash join, and skips the hash join when INL succeeds. Packed INL is gated by `ENABLE_PACKED_PATH_EXTEND = false`.
- Caps: `SubgraphPlans::MAX_NUM_PLANS = 16` per factorization key and `DPLevel::MAX_NUM_SUBGRAPH = 128`.
  - Both are checked with `>` (so up to 17 and 129 fit).
  - Exceeding a cap sets `exceededPlanLimit`, which is only an error if no complete plan results.
- Best plan = the first with strictly lower cost. Ties depend on `unordered_map` order, so they are implementation-defined.

**Neighbour properties and cycles**
- `Extend` never scans neighbour node properties. They arrive through `HJ(b._ID){…E(b)…}{S(b)}`, which `RemoveUnnecessaryJoinOptimizer` later drops when `S(b)` has no properties.
- A cycle closes either by `HJ(a._ID,c._ID)` (a single-rel subgraph meeting two bound nodes) or by `Intersect` (`planWCOJoin`). It never closes by extend plus an ID-equality filter.

**Flatten rules**
- Native rules:
  - `Filter`, `Projection`, and `Limit` use FlattenAllButOne;
  - `Distinct` uses FlattenAll;
  - `OrderBy` uses FlattenAll when more than one group exists;
  - `Aggregate` uses FlattenAllButOne over its keys, plus all groups of `DISTINCT` aggregates except the unflat key group;
  - `HashJoin` flattens its probe keys when it has more than one key or a non-unique build;
  - `Intersect` flattens its probe and build keys;
  - `Extend` marks the bound group flat in the schema without emitting a `Flatten`.
- FlattenAllButOne keeps the first element of an `unordered_set` unflat (implementation-defined).
- The optimizer's first pass strips every `Flatten` and its later `FactorizationRewriter` re-inserts them, so planner flattens are costing artifacts.

**Projection body (`plan_projection.cpp`)**
- If there are aggregates: a projection of the aggregate inputs plus the keys (child-less aggregates skipped), then `Aggregate`.
- Then one of:
  - `Projection → Distinct → [Projection(project ∪ order keys) → OrderBy] → Projection`;
  - `[OrderBy] → Projection`;
  - `Projection`.
- `SKIP`/`LIMIT` adds `MultiplicityReducer → Limit`. An empty plan starts with `DummyScan`.

**Indexes, SIP, and optimizer-only operators**
- PK index scans are set by the optimizer (`FilterPushDownOptimizer::visitScanNodeTableReplace`), not by the planner.
- Optimizer-only: SIP semi-masks for hash joins, `CountRelTable`, `CountExtendChain`, `CountAntiEdgeChain`, `ReachableCount`, and `RelDegreeTable`.

**Printing**
- `LogicalOperator::toString` prints `TYPE[exprs]`. A single child goes on the next line at the same depth; several children get `CHILD:` at depth+1.
- `LogicalPlanUtil::encodeJoin` encodes only `HJ(keys){probe}{build}`, `I(node){…}…`, `CP(){…}{…}`, `E(nbr)`, `S(var)`/`IndexScan(var)`, and `Filter()`. Every other operator is transparent.

Corrections after re-reading every fact at `v0.21.1` (task 1.1; cited lines are in `fixtures/native-v47/planner/planner-fixture-manifest.json` `nativeFacts`, checked by `checkPlannerFixtures`):

- **`encodeJoin` prints renderings, not unique names.** `E(nbr->toString())`, `S(rawVariableName)`, and `HJ(...)` use `getExpressionsForPrinting`; a node-ID-only join prints its ID renderings sorted (`toStringOrdered`). Ladybug4j's encoding is therefore textually native. D6 is corrected accordingly: explain also uses renderings, and the operator ID and the unique name of each bound node give the stable identity.
- **Native leaves several orders to `unordered_set` iteration.** Ladybug4j fixes each of them:
  - which conjuncts are assigned to a graph → kept in conjunct order;
  - `appendFlattens` group order → ascending group position;
  - the FlattenAllButOne candidate → lowest position;
  - `PropertyCollector` (an `expression_set`) → first-use order, predicate before projection before order-by.
- **Rel scans run per extend direction.** A directed rel is scanned from its source (`FWD`) and from its destination (`BWD`) when its rel-group storage direction allows it (`storageDirectionCode` `0`=FWD, `1`=BWD, `2`=BOTH). An undirected rel scans both ways with direction `BOTH`.
  - The `_DIRECTION` variable is not materialized, because the bound model exposes only its name and no supported expression can read it.
  - `NodeLabelFilter` is emitted when a multi-table node binds tables the rel cannot reach, using `RelTableInfo` source/destination table IDs.
- **The DP subgraph target requires every node bit.** Every node therefore joins its own scan by hash join, including nodes without properties. The optimizer later removes those joins (`RemoveUnnecessaryJoinOptimizer`).
  - Ladybug4j treats a *trivial* node (no collected non-ID property) as covered by any selected rel that implies it, in both the reference rule and enumeration. It never joins a trivial node's scan.
  - Predicate placement uses the same coverage, so the DP and the reference plan agree.
- **INL extend continues only from a structurally sequential node.** In native, that node is either the root scan or bound by an `Extend`, reached through `Extend`/`Flatten`/`Filter`/`Projection` only, and native additionally requires a filter inside the chain.
  - Ladybug4j keeps the structural rule and drops the selectivity gate, which is a stage-14 heuristic.
  - After a hash join no further INL extend is possible, so the reference rule (D3) extends every tree rel first, then closes cycles, then joins neighbour properties in node order.
- **Retention is per subgraph with no cost.** Native keeps one plan per factorization key, replaced only by a strictly cheaper plan. Without a cost, `CanonicalRetention` keeps distinct plans in canonical order. It mirrors the native `>` checks: up to 17 plans per subgraph and 129 subgraphs per level. Rejected additions are counted as truncation.
- **Node and relationship values never reach the planner.** Native projects whole node and relationship values as structs (`RETURN p`), but the stage-12 binder already rejects them (`LBJ-binder-unsupported-types`), so the planner needs no check of its own. `COUNT(p)` is planned, because the binder rewrites it to `p._ID`.
- **An empty pattern still gets a plan.** A query graph whose node or relationship binds no table after label pruning is planned normally, and then `EmptyResult` is appended on top (`appendEmptyResult`).

See `proposal.md` for motivation and `specs/planner/logical-query/spec.md` for the contract.

## Goals / Non-Goals

**Goals:**
- One immutable, deterministic, validated logical plan per supported bound statement. It follows the native operator shapes and the native order of the projection body.
- An enumerated, bounded join-order space with a retention seam, so stage 14 can add cost without re-implementing enumeration.
- Physical alternatives as data on the plan, for stage 14 to select from.
- Semantic evidence, before any optimizer exists, that plan structure (joins, cycles, flattens, filters) preserves results.

**Non-Goals:**
- Cardinality, cost, statistics, and plan *selection* by cost (stage 14).
  - The planner's choice is a statistics-free reference rule, not native's cost-chosen plan.
  - Equality with native's chosen join order is not a contract, since native tie-breaks are implementation-defined anyway.
- Native planner heuristics that prune by selectivity are recorded but deferred to stage 14 as pruning policies: the `isNodeSequentialOnPlan` filter gate, `tryPlanQueryPrimaryKeyLookup`, `tryPlanPropertySeededChain`, `tryPreAggregateDistinctLeftChain`, and `SIP_RATIO`.
- Constructing optimizer-only operators (semi masker, count/degree/existence operators, index scan types, top-k). Their records exist so stage 14 can build them and explain can print them.
- Vectorized or real expression evaluation (stage 15). The row interpreter is test code.
- Native `EXPLAIN LOGICAL` box rendering and cardinality lines; the client `EXPLAIN` path waits for stage 19.

## Decisions

### D1. Operator model: one sealed interface, records per operator family

`LogicalOperator` becomes a sealed interface:
- `type()` (a `LogicalOperatorType` enum with native ordinals as `StableCode` and native print names);
- `children()`;
- `schema()`;
- `printExpressions()` (native `getExpressionsForPrinting`);
- `alternatives()` (D7).

There is one record per operator the planner emits:
- `ScanNodeTable`: node, table IDs, properties, and a scan type that is always `SCAN` here.
- `Extend`: bound and neighbour nodes, rel, `ExtendDirection`, rel properties, and `extendFromSource`.
- `Filter`: one conjunct.
- `Projection`.
- `Aggregate`: keys and aggregates.
- `Distinct`.
- `OrderBy`: keys and ascending flags.
- `MultiplicityReducer`.
- `Limit`: skip and limit.
- `Flatten`: group position.
- `HashJoin`: join node IDs and `JoinType.INNER`. Native `SipInfo` is not carried: the planner never sets it, and nothing before stage 14 reads it. Semi-mask eligibility is the `SemiMaskCandidate` annotation (D7), and stage 14 adds the SIP state together with the rewrite that sets it.
- `Intersect`: intersect node, key node IDs, and probe/build children.
- `CrossProduct`.
- `DummyScan`.
- `EmptyResult`.

No record is defined for an operator the planner never emits. `PACKED_EXTEND`, `SEMI_MASKER`, `COUNT_REL_TABLE`, `REL_DEGREE_TABLE`, `COUNT_EXTEND_CHAIN`, and `INDEX_LOOK_UP` stay enum constants. Stage 14 adds each record together with the rewrite that builds it (and, for the count operators, the output expression the binder never creates). Until then the plan carries `PackedExtendCandidate`, `SemiMaskCandidate`, `DirectCountCandidate`, and `ExistenceCandidate` annotations (D7). Primary-key access is the native `ScanNodeTableType.PRIMARY_KEY_SCAN` of a scan, not a separate operator. `EmptyResult` is the native leaf that replaces the plan of an empty query graph and keeps that plan's schema.

Each record carries the fields its native header defines for the benchmark subset, and no others. Every other `LogicalOperatorType` (writes, DDL, `UNWIND`, `UNION_ALL`, `RECURSIVE_EXTEND`, `TABLE_FUNCTION_CALL`, …) exists only as an enum constant. Producing it is a placeholder (D8).

Each record's canonical constructor recomputes its schema from its children with the native rule and rejects a mismatch, and runs the `PlanValidator` checks for its own node (D4). An operator therefore cannot exist with an expression outside its input scope.

*Alternative:* a generic `LogicalOperator(type, Map<String,Object> params)`. Rejected because it hides the typed fields that stage 14 rewrites against.

*Alternative:* port the native class hierarchy (`BaseLogicalExtend`, `LogicalSimple`, …). Rejected because it brings depth without behavior; sealed records and switches serve the visitor role.

### D2. Schema and factorization groups

- `Schema` (immutable record) holds:
  - an ordered list of `FactorizationGroup(List<BoundExpression> expressions, boolean flat, boolean singleState)`;
  - the set of in-scope unique names.
- Each operator computes its output schema from its children with a static per-operator rule that ports native `computeFactorizedSchema`.
- `GroupDependencyAnalyzer` ports `flatten_resolver.cpp` for the benchmark expression kinds: properties, internal IDs, scalar functions, aggregates, and node/rel patterns.
- The planner inserts an explicit `Flatten` before each operator for every group the native rule requires flat. This differs from native `Extend`, which flattens its bound group silently: Ladybug4j emits a `Flatten` there too, so every flat transition is visible in the plan. Stage 14 may remove and re-insert flattens, as native does.
- FlattenAllButOne keeps the dependent group with the lowest position unflat. Native leaves this choice to `unordered_set` iteration; the choice is recorded as a deliberate determinism decision.
- `cardinalityMultiplier` is omitted: it is a costing fact, and stage 14 adds it with statistics.

*Alternative:* track only a flat/unflat bit per expression. Rejected because the group is the factorization domain that later stages reason about.

### D3. Reference planner: deterministic, statistics-free, native-shaped

`Planner.plan(BoundStatement)` is static and public and keeps all per-call state in locals, so concurrent calls share nothing mutable. `PropertyCollector` gathers every property used, per node/rel unique name, in first-use order over predicate then projection.

Each `QueryGraph` is planned by `QueryGraphPlanner` with this reference rule:

1. **Start.** Scan the first node in query-graph order with all its collected non-ID properties. Apply the conjuncts it covers.
2. **Extend.** Repeatedly take the first relationship, in query-graph order, with exactly one endpoint bound. Emit `Extend` from that endpoint (`FWD` if it is the source, `BWD` if it is the destination, `BOTH` for undirected rels), with the rel's properties. Every bound endpoint is the root scan or extend-bound, so the native structural sequential rule holds.
3. **Close cycles.** Each remaining relationship, in rel order, has both endpoints bound. It is planned as the native single-rel subgraph: build `ScanNodeTable(src, ID only) → Extend(rel) → [rel filters]`, joined by `HashJoin(src._ID, dst._ID)`. That two-key join is the explicit cycle constraint required by the proposal.
4. **Neighbour properties.** Each non-trivial node other than the start, in node order, joins its properties through `HashJoin(nbr._ID)` with build `ScanNodeTable(nbr) → [its conjuncts]`. This is the native shape. A trivial neighbour gets no join, because its ID comes from the extend. Native DP would join `S(nbr)` there and have the optimizer remove it; Ladybug4j omits that no-op join up front, a documented shape divergence alongside the explicit flatten of D2.
5. **Filters.** After every step, attach one `Filter` per conjunct newly covered, in native conjunct order, using the subgraph coverage of the Context corrections.

Collection graphs combine through `CrossProduct` left to right. Then the leftover conjuncts are applied as filters (variable-free and cross-graph ones). The projection body follows the native sequence listed in Context.

*Alternative:* run the D5 enumerator and pick its first plan. Rejected because the reference must be explainable by a short rule and stable even when enumeration limits change. Instead, a test asserts that the reference join order is a member of the enumerated space.

*Alternative:* close cycles by extending to a fresh alias and filtering on ID equality. Rejected because native never does this, and it would add a binder-unknown expression.

### D4. Plan validator

The package-private `PlanValidator` runs while records are constructed and again over the finished plan. It checks:
- every consumed expression is in input scope;
- the required groups are flat;
- children match the operator's arity;
- every query-graph rel is extended exactly once;
- every query-graph node is bound exactly once. A node scanned again on the build side of a hash join or intersection keyed on its internal ID is the same binding, so neighbour-property and cycle-closing builds are legal. Any other second binding is rejected, including one hidden from the schema by a narrowing projection;
- every join and intersection build binds its key nodes;
- every conjunct is applied exactly once;
- the final output operator lists exactly the result columns' expressions, in result order. It sits below only `Limit`, `MultiplicityReducer`, and `Flatten`, and is the final `Projection`, or the `Distinct` that ends an unordered `DISTINCT` body.

A violation throws `PlannerInvariantException`, an internal error that is never shown as a user diagnostic. Enumerated alternatives pass through the same validator.

### D5. Join-order enumeration with a retention seam

`JoinOrderEnumerator` (public) ports the native DP structure:
- `SubqueryGraph` uses two `long` bitsets, which is sufficient for the native limit of 64 variables;
- level = selected nodes + rels, with rel-implied endpoints;
- base node scans and per-direction rel scans;
- `planLevelExactly` up to level 7: INL extend when there is one join node and one side is a single rel, otherwise hash join on the shared node IDs (multi-key when a rel meets two bound nodes), plus WCOJ `Intersect` for level > 1 with the native candidate grouping;
- the left-deep approximate path above level 7.

Retention is the seam. A `SubgraphPlanRetention` interface decides which plans each subgraph keeps, up to the native caps.
- Stage 13 ships `CanonicalRetention`. It keeps distinct plans in canonical enumeration order:
  - subgraphs and neighbours are visited in unsigned bitset order (relationship bits, then node bits), and per subgraph pair INL comes before hash join (probe/build, then flipped) and intersection;
  - the native cap of 17 plans (`> MAX_NUM_PLANS`) applies per root join kind (the operator type below the top filters and flattens). Without costs, a cap per subgraph let early hash-join variants crowd out every intersection, and the query-30 intersection closure was never retained;
  - level caps follow native: a level holding more than 128 subgraphs rejects every further plan;
  - rejected candidates are counted per level as truncation.
- The DP table is seeded with the reference plan's steps (each step is a native DP transition: a base scan, an INL extension, a single-rel join, a node-property join). The reference plan is therefore the first canonical plan of every subgraph it passes through and always a member of the enumerated space, whatever the truncation elsewhere.
- Stage 14 adds a cost-based retention with native "strictly cheaper" semantics.
- This is a genuine boundary with two implementations, not speculative configurability.

`JoinOrderEnumerator.enumerate(BoundStatement, SubgraphPlanRetention)` returns one `EnumeratedPlans` record per query graph: the complete plans in canonical order plus truncation counts per level. A plan is complete when it selects every relationship and covers every node (trivial nodes count as covered when implied, per the Context corrections). Every complete plan passes `PlanValidator`. A graph with no complete plan raises `PlannerException` with the native enumeration-limit message (or the native "Unable to construct a complete plan" message).

The native WCOJ step lists the probe subgraph again among the previous subgraphs of its newly matched predicates, so a predicate on a build relationship would be applied twice. Ladybug4j lists each relationship's subgraph instead, whose build plan already applied it.

The native pruning heuristics (sequential-seed gate, packed-extend flag) are not applied. They change which legal plans are kept, which is a stage-14 cost decision.

### D6. Stable IDs and explain

- **Operator IDs** are pre-order positions in the finished tree (root = 0), computed on demand by `LogicalPlan`. They depend only on structure.
- **Expression IDs** are binder unique names. The planner creates no new expressions; aggregate outputs, keys, and closing-join keys all reuse bound expressions.
- `LogicalPlan` (record: root, `BoundStatementResult`) offers:
  - `explain()`: native `toString(depth)` layout, prefixed with `#id`. Each operator line is followed by its schema (groups with flat/single-state flags and in-scope unique names) and its alternatives, so expressions are identified by unique name even where native renderings collide (for example, anonymous nodes);
  - `encodeJoin()`: the native `LogicalPlanUtil::encodeJoin` form with native renderings (see the Context corrections).
- Goldens live in `main/src/test/resources/golden/planner/benchmark/qNN.logical` and are regenerated only with `-Dladybug4j.updateGoldens=true`, as for the binder.

### D7. Physical alternatives

`alternatives()` returns an immutable list of `PhysicalAlternative` candidate records (a sealed family). The operator's own form (node scan, extend, hash join, aggregate) is always the default and is not listed:
- `PrimaryKeyLookupCandidate(property, literal)` on a `ScanNodeTable` when all of these hold:
  - the node binds exactly one table;
  - a conjunct is `EQUALS(prop, literal)` or `EQUALS(literal, prop)` with `PropertyInfo.primaryKey`;
  - the literal is non-null.

  Whether the index is `NATIVE`, `REBUILT`, or `SCAN` is unknown here (`:planner` cannot see `storage.IndexDescriptor`); stage 14 resolves it.
- `PackedExtendCandidate` on every directed `Extend`. The packed form is always legal logically; stage 14 decides its use.
- `IntersectCandidate(intersect node ID)` on two-key cycle joins.
- `SemiMaskCandidate(node ID)` on each hash join whose build side is a node-ID scan.
- On `Aggregate`:
  - `ExistenceCandidate` when the aggregate has no keys, one `COUNT`/`COUNT_STAR`, and its only consumer is `GREATER_THAN(agg, 0)`;
  - `DirectCountCandidate` when there are no keys, `COUNT_STAR`/`COUNT` of an internal ID, and no filter below.

The planner emits only candidates, never chosen forms. Explain lists them so goldens pin their presence.

### D8. Unsupported constructs

`PlannerContracts` gains one placeholder entry, `LBJ-planner-unsupported-plans` (public type `UnsupportedPlans`, like the binder's `Unsupported*` boundaries). Every construct below fails through it, with the construct as the feature detail:
- optional match;
- recursive and shortest paths;
- subqueries;
- `UNWIND`;
- `UNION`;
- table functions;
- DDL;
- write plans.

One boundary is used instead of one class per construct, because the constructs share a single failure contract.

`LBJ-planner-logical-operator` and `-logical-plan` become implemented entries. `Planner.plan` checks the statement kind and clauses first and throws before building anything.

The bound model's public signatures carry parser enums (`ExpressionType`, `MatchClauseType`, `SourceSpan`) and function records (`FunctionOverload`), so planner bytecode cannot avoid them. Native `src/planner` includes `function/` headers (7 files) and `parser/` headers (`logical_drop.h`) at the tag, so the edge table gains `planner → parser, function` (task 1.1 correction) instead of a binder wrapper layer. `storage` stays forbidden. Only optional match is reachable from a bound statement today, and only through a hand-built statement, since the parser rejects `OPTIONAL MATCH`. The other constructs are exercised by `ProposalPlaceholderAuditTest` through their documented callable path, `Planner.requireSupported(LogicalOperatorType)`, which throws for every operator type the planner cannot emit, naming the construct that would need it.

### D9. Test row interpreter and naive oracle (test code in `:main`)

Semantic tests need the catalog fixture and `function.scalar`, so they live in `:main`, as the binder acceptance tests did.
- `InMemoryGraph` is a deterministic seeded graph over the benchmark schema. It has a few rows per table, nulls in nullable properties, empty tables, and planted matches for each query's constants, including a self-reply cycle.
- `LogicalPlanInterpreter` executes logical operators row-at-a-time over maps keyed by unique name. It honors bag semantics, `DISTINCT`, order, and limit, and evaluates scalar expressions with `function.scalar`.
- `NaiveMatcher` evaluates the bound statement directly: every assignment of nodes and rels consistent with the query graph, then the predicate, then the projection body.

Each benchmark query is compared with the oracle at two levels:
- the reference plan's full statement result: bags as multisets, and `ORDER BY … LIMIT` as sequences, with fixtures chosen so ties cannot change the top-k;
- every enumerated alternative's match bindings (one row of node and rel IDs per match, compared as a multiset) against the oracle's pattern matches. An alternative is a plan of the query graph only (`EnumeratedPlans`), and the projection body above it is identical for every join order, so this binding level is where alternatives can differ.

Neither class is in `src/main`, so stage 15 keeps sole ownership of evaluators.

## Risks / Trade-offs

- [The reference plan differs from native's chosen plan] → The reference plan is not a performance or parity claim. Stage 14 chooses by cost; native choice is itself tie-order dependent. Shapes and operator names stay native.
- [Explicit `Flatten` after `Extend` diverges from native silent flattening] → The divergence is documented. It is visible in explain, and stage 14 owns factorization rewriting, as native's optimizer does.
- [Canonical retention truncates large graphs arbitrarily] → Truncation is reported per level and pinned per benchmark query. The reference plan is seeded first, so it is always retained, and the per-kind cap keeps every join kind represented. Stage 14 replaces retention with cost.
- [Join enumeration may grow large for query 7 (9 variables)] → The native approximate path above level 7 and the caps bound it. A test pins plan counts per benchmark graph.
- [Row-interpreter fixtures may miss a semantic bug] → Planted matches per query, null and empty cases, a cycle and no-cycle pair, and seeded variations. Native differential validation follows in stage 19.
- [Native facts were read at HEAD-adjacent paths] → Task 1.1 re-reads every fact with `git show v0.21.1:` and records it in the manifest.

## Migration Plan

Not applicable. The stage-02 `LogicalOperator`/`LogicalPlan` markers are replaced in place. Support entries, `docs/architecture-map.md`, `ProposalPlaceholderAuditTest`, `OwnershipMetadataTest`, and the support matrix are updated in the same change.
