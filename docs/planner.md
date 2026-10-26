# Logical planner

The planner turns one bound read-only statement into its unoptimized, native-shaped logical plan:
query graphs become node scans, relationship extensions, and node-ID joins; the `RETURN` body
becomes projection, aggregate, distinct, order-by, multiplicity-reducer, and limit operators in the
native order of Ladybug `v0.21.1`. Every operator carries its factorization schema and the
physical alternatives the optimizer may choose from. The planner reads no statistics, touches no
storage, and allocates no native memory.

Every `cypher` example below is checked by `PlannerDocExamplesTest` against the benchmark schema
catalog fixture. The HTML comment after an example states the outcome: `plan` with the native join
encoding of the plan, or `unsupported` with the stable diagnostic.

## Entry points

```java
LogicalPlan plan = Planner.plan(bound);              // the deterministic reference plan
String text = plan.explain();                        // operators, schemas, alternatives
String joins = plan.encodeJoin();                    // native LogicalPlanUtil::encodeJoin form
List<EnumeratedPlans> alternatives =
    JoinOrderEnumerator.enumerate(bound, new CanonicalRetention());
```

- `Planner.plan(BoundStatement)` is static and keeps all state in locals; repeated and concurrent
  calls on one bound statement return structurally equal plans with identical explain text.
- A `LogicalPlan` is the root `LogicalOperator` plus the bound result columns. `operators()`
  lists the operators in pre-order; an operator's index is its stable ID (root = 0, probe before
  build), independent of Java object identity. `operator(id)` resolves every ID; `operatorId(op)`
  resolves only an object that occupies one position, since plans share subtrees. An optional
  `PlanEstimates` side table holds a cardinality and cost per ID and never affects equality.
- Expressions are the binder's bound expressions, identified by their native unique names; the
  planner creates none.
- `PlannerInvariantException` signals a planner defect (an operator consuming an expression outside
  its input scope, an unflattened required group, an uncovered pattern); it is never a user
  diagnostic. `PlannerException` carries native planning messages with their prefix.

## Operators and schemas

`LogicalOperator` is a sealed interface with one record per emitted native operator:
`ScanNodeTable`, `Extend`, `NodeLabelFilter`, `Flatten`, `Filter`, `Projection`, `Aggregate`,
`Distinct`, `OrderBy`, `MultiplicityReducer`, `Limit`, `HashJoin`, `Intersect`, `CrossProduct`,
`DummyScan`, and `EmptyResult`, plus the rewrite-only `SemiMasker` and `Accumulate`.
`LogicalOperatorType` lists all 62 native operator types with their native ordinals and print
names; producing any other type is unsupported.

Each record derives its `Schema` with the native `computeFactorizedSchema` rule: an ordered list of
`FactorizationGroup`s (expressions, flat, single-state) plus the in-scope expressions with their
group positions. A projection narrows the scope without deleting groups. Construction rejects only
structurally malformed operators (a missing flatten group, keyless distinct or join, mismatched
extension endpoints). Scope and required flatness are checked by `PlanValidator` at named
checkpoints, so the flatten-free intermediate plan of native `Optimizer::optimize` is
constructible. `withChildren` rebuilds a record over new children and re-derives its schema;
`PlanRewrites` replaces one position or transforms bottom-up, rebuilding only the changed path.

The flatten rules follow native `flatten_resolver.cpp`: filters, projections, and limits keep one
unflat group (FlattenAllButOne), distinct flattens all dependent groups, order-by flattens its keys
when the input has more than one group, aggregates flatten distinct inputs outside the unflat key
group, multi-key hash joins flatten their probe keys, and intersections flatten their key groups.
One table (`FlattenRules`) serves the planner, the validator, and `Factorization.reconstruct`, so
stripping every flatten and reconstructing returns every planner-produced plan unchanged.

## Reference plan

Each connected query graph is planned by one deterministic, statistics-free rule:

1. scan the first node with its collected properties;
2. extend the first relationship with exactly one bound endpoint, repeatedly (`FWD` from the
   source, `BWD` from the destination, `BOTH` for undirected relationships);
3. join each remaining relationship as its native single-relationship scan; a relationship whose
   endpoints are both bound closes a cycle with a two-key node-ID hash join;
4. join each other node that has collected properties through its own node scan;

with each `WHERE` conjunct filtered where its variables are first covered, in native conjunct
order. Disconnected graphs combine by cross product, left first; variable-free and cross-graph
conjuncts filter above it.

```cypher
MATCH (p:Person)<-[:postHasCreator]-(post:Post)
WHERE p.firstName = "Lei" AND p.lastName = "Zhang" AND post.content CONTAINS "Zulu"
RETURN post.ID
```
<!-- expect: plan HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)} -->

```cypher
MATCH (c:Comment)-[:commentHasCreator]->(creator:Person),
      (c)-[:replyOfPost]->(post:Post)-[:postHasCreator]->(creator)
RETURN COUNT(DISTINCT c.ID) > 0 AS has_self_reply
```
<!-- expect: plan HJ(c._ID,creator._ID){E(creator)E(post)S(c)}{E(creator)S(c)} -->

```cypher
MATCH (a:Person), (t:Tag) WHERE a.ID = t.ID RETURN a.ID
```
<!-- expect: plan Filter()CP(){S(a)}{S(t)} -->

```cypher
RETURN 1 < 2
```
<!-- expect: plan  -->

The projection body follows native `planProjectionBody`: a projection of the aggregate inputs and
grouping keys, then the aggregate; then `Projection → Distinct → [Projection → OrderBy →
Projection]`, `[Projection → OrderBy] → Projection`, or `Projection`; then `MultiplicityReducer →
Limit` for `SKIP`/`LIMIT`. A statement without a reading clause starts from a dummy scan, and a
query graph that binds no table is replaced by an empty result with the same schema.

## Physical alternatives

Operators record legal physical forms without choosing one (`alternatives()`):

- `PrimaryKeyLookupCandidate` on a single-table node scan with a primary-key equality to a
  non-null constant; whether the index is native, rebuilt, or absent is decided after planning;
- `PackedExtendCandidate` on every directed extension;
- `IntersectCandidate` on a cycle-closing hash join;
- `SemiMaskCandidate` on a hash join whose build side is a node scan;
- `ExistenceCandidate` on a keyless count consumed only as `> 0`, and `DirectCountCandidate` on a
  keyless row or internal-ID count over an unfiltered pattern.

Planner scans always have type `SCAN`; the full aggregate is always planned. Rewrites may set
fields the planner never sets, and the planner-output checkpoint rejects them: a chosen
`PRIMARY_KEY_SCAN` (`PrimaryKeyScan`, recording a `NATIVE` or `REBUILT` index) replaces its
candidate and its equality filter; `PushedPredicate`s on scans and extensions are zone-map hints
that a filter still applies; an `OrderBy` with a fused limit is native top-k and replaces the
`Limit` above it; and `SipInfo` with `SemiMasker`/`Accumulate` operators passes join keys sideways.
Explain prints these as `sip:`, `scan:`, `predicates:`, and `estimate:` lines only when set.

## Join-order alternatives

`JoinOrderEnumerator` ports the native DP of `plan_join_order.cpp`: base node scans and
per-storage-direction relationship scans, exact levels up to 7 (index-nested-loop extension, node-ID
hash joins, worst-case optimal intersection), and the left-deep approximation above. Plans per
subgraph are kept by a `SubgraphPlanRetention`; the statistics-free `CanonicalRetention` keeps
distinct plans in canonical bitset order, at most 17 per root join kind, and a level stops
accepting subgraphs above 128, as native does. `CostBasedRetention` follows native
`SubgraphPlans::addPlan` with a supplied `PlanCostModel`: one plan per factorization key, replaced
only by a strictly cheaper plan. `Planner.assemble` completes a statement from one chosen plan per
query graph with the same projection body as `Planner.plan`. Every rejected candidate is counted in
`EnumeratedPlans.truncatedPerLevel()`. The table is seeded with the reference plan's steps, so the
reference join order is always among the enumerated plans, and every enumerated plan passes the
same validation as the reference plan.

## Validation

`PlanValidator` runs at four checkpoints: `FLATTEN_FREE` (no flatness, no flattens),
`PLANNER_OUTPUT` (no rewrite-only shape), `FACTORIZED`, and `PHYSICAL_MAPPING`, which applies the
`FACTORIZED` rules. SIP placement and semi-mask targets are checked wherever maskers are allowed,
skipping the flattens factorization appends above a SIP root. `Planner.plan` and
`Planner.assemble` validate their plans at `PLANNER_OUTPUT`, and the enumerator validates every
complete alternative. A violation names the checkpoint and the operator ID. Each operator's inputs
must be in scope and, except flatten-free, flat as its rule requires; a flatten of a flat group is
rejected. Every relationship is extended exactly once, and every node is bound exactly once.
Re-scanning a node on the build side of a join or intersection keyed on its internal ID counts as
the same binding. An `EmptyResult` stands only for the whole plan of a query graph that binds no
table; that graph is left out of coverage, and its assigned conjuncts are not expected. Every
conjunct is filtered, or applied by a chosen primary-key scan, exactly once, and the final
projection (or the distinct ending an unordered `DISTINCT` body) lists the result
columns in order.

The semantic tests in `:main` run reference plans and alternatives with a test-only row
interpreter against a naive matcher. They compare full statement results for reference plans and
pattern bindings for alternatives, since alternatives are query-graph plans below an identical
projection body. The interpreter also reports work counters (rows per operator ID, property values
read, edges expanded, flattened rows) as reference measurements of logical work.

## Divergences from native

- **Deterministic orders.** Native leaves conjunct assignment, flatten order, the FlattenAllButOne
  candidate, property collection, sink group order, and plan ties to hash-container iteration;
  Ladybug4j uses conjunct order, ascending group positions, and first-use order.
- **Explicit flattens.** Native `Extend` flattens its bound group inside its own schema; Ladybug4j
  emits a `Flatten` operator there, so every flat transition is visible.
- **No empty node joins.** Native DP joins every node's scan, including nodes without properties,
  and the optimizer later removes those joins; Ladybug4j never plans them.
- **No selectivity heuristics.** The native filter-inside-chain gate on extension chains, the
  packed-extend flag, and cost-based plan choice belong to the optimizer.
- **SIP state only by rewrites.** Hash joins and intersections carry native `SIPInfo`, which the
  planner leaves `NONE`. Native's planner sets `PROHIBIT_PROBE_TO_BUILD` (hash join) or `PROHIBIT`
  (intersection) from cardinalities; `PLANNER_OUTPUT` admits those forms, but the statistics-free
  planner never emits them. It records semi-mask eligibility as `SemiMaskCandidate`. A rewrite sets
  SIP with its `SemiMasker` chain; mask targets are derived from plan structure instead of native
  raw pointers.
- **No `_DIRECTION` column.** An undirected extension does not materialize the direction variable;
  no supported expression reads it.

## Unsupported constructs

Optional match, recursive and shortest paths, subqueries, multi-part queries, `UNWIND`, `UNION`,
table functions, DDL, and write plans fail with `LBJ-planner-unsupported-plans`, naming the
construct, before any plan is built. Most of them are already rejected by the parser or binder; the
planner check guards hand-built statements and the operator types the planner never emits
(`Planner.requireSupported`). Node and relationship values used as projection, grouping, or order
keys are rejected by the binder.

```cypher
MATCH (p:Person) RETURN p
```
<!-- expect: unsupported LBJ-binder-unsupported-types -->
