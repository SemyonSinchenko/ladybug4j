# Design: Seed key lookups from carried values and join on expression equalities

## Context

Native `v0.22.1` `planRegularMatch` (`src/planner/plan/plan_subquery.cpp`:2023) tries three
shortcuts before its predicate split: `tryPlanQueryPrimaryKeyLookup` (:169, a single-node leg whose
primary key equals a value of the outer row: one `LogicalQueryPrimaryKeyLookup` per flat outer
row), `tryPlanPropertySeededChain` (:884, a collected list unwound into key lookups, ic12) and
`tryPlanScalarSeededChain` (:1261, a leg with exactly one primary-key equality to an outer value:
distinct outer keys, a key lookup, tree-walk extends, a hash join back on the correlated node IDs
plus the key, ic6). Ladybug4j ports only the split, so such an equality is pulled up above the
join and the leg is planned from full scans.

Laptop measurement (dev container, LDBC SNB SF0.1 built by native `v0.22.1`, one JVM, default
workers and rules, 2027-01-02): the benchmark's ic6 text with person 26388279067534 and tag
`Humayun` (most-tagged tag of that person's friends' posts) runs 222-1,541 ms over 8 runs
(warming); the plan builds every post-tag pair of every person (`SCAN Person f`, `postHasCreator`,
`postHasTag`, 16K `Tag t`) and filters `t.ID = knownTagId` after the join. The same query with the
known tag carried as a node (`WITH knownTag, collect(...)`, pattern `(post)-[:postHasTag]->(knownTag)`)
runs 108-164 ms with the same rows: binding the tag to the outer row is worth 2-3x before any
seeding of the leg itself.

## Decisions

### 1. A value-keyed primary-key lookup binds the seeded node on the outer plan

`LogicalOperator.QueryPrimaryKeyLookup` gains its key expression, as native's
`LogicalQueryPrimaryKeyLookup` has one: the key is either the node's internal ID (the join-order
lookup join, unchanged) or a value of the node table's primary-key type evaluated over the child
(new). In the value form the lookup binds the node: it writes the node's internal ID and the
requested properties into the key's group, and a row whose key is null or names no visible node is
dropped, as the equality would drop it. One operator type for both forms follows native, whose
enum `LogicalOperatorType` mirrors.

The value form flattens only the key's group, not every group of the outer plan (native
`tryPlanQueryPrimaryKeyLookup` flattens all of them). A key in a group above a fan-out is then
looked up once per key row instead of once per fan-out row; the lookup's outputs join the key's
group as the internal-ID form's do.

The physical `QueryPrimaryKeyLookup` resolves a value key through `NodeTableSource.lookupPrimaryKey`
with a worker-local index read context, the path of `PrimaryKeyScanNodeTable`, so every index mode
(`NATIVE`, `REBUILT`, `SCAN`) answers and reports itself in the profile.

### 2. Which equalities seed a lookup, and where

A conjunct side `n.k = e` is a seed when `k` is the primary key of `n`'s single table; `n` is not
bound by the outer plan; `e` is evaluable over the outer plan and depends on it (a constant stays
with the primary-key scan of the filter push-down); `e` has the key's type (no implicit cast is
introduced; a binder cast on `e` still counts); and every collected property of `n` is a flat value
the lookup can copy. At most one seed per node.

A seed is planned in one of two ways, in native's order:

- When the clause qualifies for a seeded chain (decision 3), the chain consumes the seed.
- Otherwise a seed whose node is a query graph of its own without relationships binds its node on
  the outer plan before the predicate split (native `tryPlanQueryPrimaryKeyLookup`, extended from
  a one-graph clause to every such graph of the clause, which covers upstream #1349's `UNWIND $rows
  AS r MATCH (a:N {id: r.src}), (b:N {id: r.dst})`: two lookups, no cross product). Its graph is
  not planned and its conjunct is consumed; a conjunct reading a seeded node is pulled up above the
  join, where the node is in scope.

A first stage also seeded a node of a graph with relationships on the outer plan and then joined
the leg on its ID, as if the node were carried. It returned ic6's rows but did not speed it up
(204-1,828 ms over 8 runs against 222-1,541 ms unseeded, same session): the leg's build side still
scanned every post-tag pair, and the join's probe-to-build mask was prohibited because the
planner's estimate of the correlated leg (10 rows) was below the probe's (368). Native does not
seed such a node either, so stage 1 was narrowed to single-node graphs.

### 3. A seeded chain plans the leg from the distinct keys

`SeededChains` ports native `tryPlanScalarSeededChain` with its conditions: one query graph with at
least one relationship, none recursive and none a self-loop; no conjunct is a list membership or
holds a subquery or lambda; exactly one seed among all conjunct sides, whose key `e` is itself an
expression of the outer plan (native `findInScope`); every other conjunct reads only the leg's
variables and outer expressions; native's spanning-tree walk from the seed (first unused
relationship with one bound endpoint, preferring one whose other endpoint the outer plan binds; a
relationship with both endpoints bound bails) reaches every relationship; and the outer plan binds
at least one node of the graph. Ladybug4j adds one condition: every walked step is in a stored
direction (`PlanBuilder.canExtendFrom`), since its extend has no fallback for a missing direction.

The plan is native's: build side `EXPRESSIONS_SCAN(e)` -> `DISTINCT(e)` -> value-keyed
`QUERY_PRIMARY_KEY_LOOKUP` -> one `EXTEND` per walk step -> filters it can evaluate; probe side a
`REGULAR` accumulate of the outer plan; an `INNER` hash join on the correlated node IDs and the key
(`JoinCondition(e, e)`); then, per graph node with collected properties neither side binds, a scan
of them joined on the node's ID with `PROHIBIT_PROBE_TO_BUILD` (the probe carries the whole outer
row); then the remaining conjuncts. The chain is chosen at planning, as native chooses it, not by
cost: it replaces scans of whole tables by work proportional to the distinct keys' neighbourhoods.
The enumerated graph plans skip the clause (`graphBuilders` returns none for it).

Two planner invariants widen, through this change's spec delta: an `INNER` hash join may carry
value conditions next to node-ID keys (the physical join already maps them for `LEFT`, `MARK` and
`COUNT`), and a `REGULAR` accumulate under an `INNER` join is planner output when the join's build
side reads it through an expressions scan; `CorrelatedSubqueryUnnestSolver` links the scan and
orders the pipelines as for correlated legs.

Measurement (laptop dev container, LDBC SNB SF0.1 built by native `v0.22.1`, one JVM per cell,
default workers and rules, runs 0-7 warming in one JVM, 2027-01-02; the benchmark's ic6 text with
person 26388279067534 and tag `Humayun`; same tree with the chain switched off as the base):

| Form | Runs (ms) | Leg rows before the final join |
|---|---|---|
| Base (no chain) | 1,709, 774, 484, 445, 346, 294 | 198,468 (filter over post-tag pairs) |
| Seeded chain | 669, 229, 198, 179, 178, 213, 142, 123 | 287 |
| Known tag carried as a node (no chain) | 656, 300, 287, 211, 155, 151, 145, 129 | full scans, BUILD_TO_PROBE |

All forms return the same 10 rows. With the chain the leg costs about 10 ms in the profile; the
rest of the warm time is the prefix, whose `collect(DISTINCT friend)` builds whole node values
(projection 29 ms, aggregate 28 ms, accumulate scan 19 ms in the profiled run), which change 424
(collected nodes by ID) addresses. Not measured: AWS and native in the same session (native's
21.4 ms is from the AWS run of 2026-12-28 at the same scale), other scales, the full corpus; the
in-tree corpus (`benchmark/harness/workload`) has no query the chain or the new lookups reach, so
no corpus plan changes.

### 4. Handed on

- `tryPlanPropertySeededChain` (ic12's `tag.id IN tags`) waits for draft 456 item 1, as the
  proposal says: draft `536-perf-execution-planner-seed-key-lookups-from-collected-lists`.
- Expression equi-joins (#1625), whose keys must not raise (decision of 417), and the one-row
  cross-product build orientation: draft
  `537-perf-execution-optimizer-planner-join-on-computed-keys-and-orient-one-row-sides`.
