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
  build), independent of Java object identity.
- Expressions are the binder's bound expressions, identified by their native unique names; the
  planner creates none.
- `PlannerInvariantException` signals a planner defect (an operator consuming an expression outside
  its input scope, an unflattened required group, an uncovered pattern); it is never a user
  diagnostic. `PlannerException` carries native planning messages with their prefix.

## Operators and schemas

`LogicalOperator` is a sealed interface with one record per emitted native operator:
`ScanNodeTable`, `Extend`, `NodeLabelFilter`, `Flatten`, `Filter`, `Projection`, `Aggregate`,
`Distinct`, `OrderBy`, `MultiplicityReducer`, `Limit`, `HashJoin`, `Intersect`, `CrossProduct`,
`DummyScan`, and `EmptyResult`. `LogicalOperatorType` lists all 62 native operator types with
their native ordinals and print names; producing any other type is unsupported.

Each record derives its `Schema` with the native `computeFactorizedSchema` rule: an ordered list of
`FactorizationGroup`s (expressions, flat, single-state) plus the in-scope expressions with their
group positions. A projection narrows the scope without deleting groups. Construction checks that
every consumed expression is in the input scope and that every group the native rule requires
flat is flat, so an operator cannot consume a factorization domain it has not declared.

The flatten rules follow native `flatten_resolver.cpp`: filters, projections, and limits keep one
unflat group (FlattenAllButOne), distinct flattens all dependent groups, order-by flattens its keys
when the input has more than one group, aggregates flatten distinct inputs outside the unflat key
group, multi-key hash joins flatten their probe keys, and intersections flatten their key groups.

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

Scans always have type `SCAN`; the full aggregate is always planned.

## Join-order alternatives

`JoinOrderEnumerator` ports the native DP of `plan_join_order.cpp`: base node scans and
per-storage-direction relationship scans, exact levels up to 7 (index-nested-loop extension, node-ID
hash joins, worst-case optimal intersection), and the left-deep approximation above. Plans per
subgraph are kept by a `SubgraphPlanRetention`; the statistics-free `CanonicalRetention` keeps
distinct plans in canonical bitset order, at most 17 per root join kind, and a level stops
accepting subgraphs above 128, as native does. Every rejected candidate is counted in
`EnumeratedPlans.truncatedPerLevel()`. The table is seeded with the reference plan's steps, so the
reference join order is always among the enumerated plans, and every enumerated plan passes the
same validation as the reference plan.

## Validation

`Planner.plan` validates every finished plan, and the enumerator validates every complete
alternative. Every relationship is extended exactly once, and every node is bound exactly once.
Re-scanning a node on the build side of a join or intersection keyed on its internal ID counts as
the same binding. Every conjunct is filtered exactly once, and the final projection (or the
distinct ending an unordered `DISTINCT` body) lists the result columns in order.

The semantic tests in `:main` run reference plans and alternatives with a test-only row
interpreter against a naive matcher. They compare full statement results for reference plans and
pattern bindings for alternatives, since alternatives are query-graph plans below an identical
projection body.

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
- **No SIP state on hash joins.** Native `LogicalHashJoin` carries `SIPInfo`; the planner records
  semi-mask eligibility as `SemiMaskCandidate` instead, and the optimizer adds SIP state.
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
