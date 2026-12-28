# Proposal: Infer pattern types and merge patterns, and the rest of GOpt

Status: draft stub from the maintainer's requests of 2026-12-28 (the GOpt paper: Lyu, Zhou, Lai,
Yang, Lou, Yu, Zhang, Zhou, "GOpt: A Modular Graph-Native Query Optimization Framework",
arXiv 2401.17786 v3). First asked for change 402, which was already archived, so it is its own
change; then extended to every idea of the paper's sections 6 to 8. Scope still to be designed: the
items below are audits first, and each one that survives its audit may split into its own change.

## How the paper's numbers transfer

GOpt is measured on GraphScope (distributed dataflow) and Neo4j 4.4.9, against their own planners,
on LDBC SNB G30 and G100 (single machine, 32 threads) and up to G1000 on 16 machines; its micro
queries (QR, QT, QC) are written to isolate one technique. Its headline numbers (9.2x average over
Neo4j's plans on Neo4j, 33.4x over them on GraphScope; 29 IC/BI queries, IC13, IC14, BI15, BI19,
BI20 excluded) measure the gap to those planners, not to native Ladybug's planner, which already
has worst-case optimal intersections, cost-based join order and SIP. Nothing here transfers as a
number; each item is re-measured on Ladybug4j against the same tree, with a HEAD-vs-HEAD noise
cell.

## What Ladybug4j already has (no work proposed)

- **FieldTrim** (section 6.1: drop unused properties and aliases): `optimizer/rules` "Projection
  pushdown" removes every unused property from scans and extensions. Left to check only: whether
  nodes and relationships a later clause never reads are still carried across `WITH` (GOpt trims
  them with a PROJECT after matching).
- **Hybrid worst-case optimal and binary joins** (section 6.3.2, ExpandIntersect): `processor/
  intersect` and `optimizer/cost-model` "Intersection candidates" plan intersections next to hash
  joins in one enumeration.
- **Greedy initial bound and lower-bound pruning** (section 6.3.3, Algorithm 2 lines 1 and 8):
  change 402's opt-in `GreedyJoinOrderBound` prunes a candidate whose cost, or whose children's
  summed cost, passes a greedy plan's cost, in the existing bottom-up enumeration. GOpt searches
  top-down with a memo, so it never builds subpatterns the bound rules out; Ladybug4j still fills
  each level. Not proposed unless prepare-time attribution shows enumeration still dominating on
  some workload with the rule on.
- **High-order statistics, in part** (section 6.3.1, GLogue): the opt-in `DegreeMomentEstimates`
  (two-hop correlation per node table) and `ClosureSampleEstimates` (sampled counts of directed
  cycles of up to six relationships) cover two of GLogue's motif families.
- **Constant filter selectivity**: GOpt uses 0.1 for filtered vertices and edges (Remark 7.1), as
  the native estimator does for predicates it has no rule for.

## Why, and what changes

### 1. Type inference to a fixpoint (section 6.2, Algorithm 1)

Ladybug4j binds unlabeled or multi-label pattern variables to every table that fits, then runs
native's label pruning by relationship connectivity once after binding, and not in `OPTIONAL MATCH`
(binder/query-binding spec, "After binding, label pruning ..."). GOpt narrows types to a fixpoint:
a queue of vertices in ascending order of candidate-type count. For each popped vertex `u`, it drops
every type with no schema neighbour (when `u` has pattern neighbours). It then intersects each
neighbour `v`'s types, and the types of the edge `(u, v)`, with the types the schema allows next to
`u`'s remaining types. A changed `v` is re-queued. An empty set makes the pattern INVALID: an empty
result before planning. The cost is O(k·|V_S|·(d_S + |V_P|)) over k iterations. Measured on untyped
micro queries: 51x average and 209x on QT2. The LDBC queries are written with labels, so the gain
there may be small.

- Audit: on a set of shapes (long chains, cycles, several relationship tables per edge) and on the
  LDBC, LSQB, FinBench and SNB queries, count the variables whose table set a fixpoint would narrow
  beyond native's single pass. Native is the oracle for rows, not for the plan: narrowing must keep
  native's rows and `label()` names.
- If the audit finds narrowing: fixpoint inference after binding, including the empty-set case. An
  empty set in an `OPTIONAL MATCH` leg yields nulls, not an empty result.
- Estimates over the remaining tables: GOpt's expand ratio for a union-typed edge is
  `Σ F(t_e) / Σ F(t_v)` (divided again by `Σ F(t_v')` when the edge closes onto a bound vertex).
  Compare it with the native estimator's per-table sums and record any difference before adopting
  anything.

Audit result (2026-12-28, laptop, SF0.1, 12 workers, warm, plan cache off; one JVM per corpus,
interleaved rounds with a same-query noise cell, noise 0.99-1.02). Each query's tables were
compared after the binder's single pruning pass and after a fixpoint, per match clause. The
fixpoint also used two narrowings that native's pass skips: endpoints of a recursive relationship
with lower bound at least 1, and a variable's tables from an earlier `MATCH` carried into a later
`OPTIONAL MATCH`.

- Nodes: 5 variables in 3 of 95 queries narrow further; none in LDBC (30), LSQB (9) or FinBench
  (18). They are SNB ic3 `city` and `country` (2 tables to 1), ic5 `otherPerson2` and `post`
  (`OPTIONAL MATCH` leg, 11 to 1), and ic6 `friend` (endpoint of `KNOWS*1..2`, 11 to 1).
- Relationships: 62 relationship variables narrow from a group's several tables to fewer, but the
  physical extend already scans only the tables that fit each bound node table. The plan gains at
  most the removal of redundant `nodeLabels` filters (three in LSQB q1).
- Measured by writing the inferred labels into the query text, an upper bound for the rule:
  - ic6 `friend:Person` runs at 0.261 (323 to 84 ms). Labelled, the list from `collect(friend)`
    has a known table. Join order then builds the unwound side, and a probe-to-build semi mask
    restricts the `f` scan. Unlabelled, `friend`'s 11-table estimate keeps the `f` scan on the probe
    side of a join without SIP.
  - ic3 `city:City` and `country:Country` run at 0.946.
  - ic5's two optional-leg variables were not measured alone.
- A label that leaves the table set unchanged still changes plans: ic5 with `forum:Forum`, which
  pruning already gives, runs at 1.708, and with `otherPerson:Person` at 0.868. Labelling every
  variable together gave ic5 1.879 and ic3 1.247. Something in planning reads the written label,
  not only the pruned tables (possibly the optional leg's estimates). Attribute this before any
  inference rule, or the rule inherits the same swings.

### 2. FilterIntoPattern (section 6.1)

A selection after a pattern becomes a constraint on the pattern's vertex or edge. This was the
paper's largest rule gain ("orders of magnitude", QR1 and QR2). Ladybug4j already pushes predicates
into scans and extends. Measure what is left: a `WITH ... WHERE` over carried nodes (the "Filters
stay above a WITH projection" requirement keeps some there on purpose), and predicates on
relationship properties.

### 3. JoinToPattern (section 6.1, Fig. 4)

Two patterns joined on common vertices or edges become one pattern, so join order sees one query
graph instead of a fixed join of two plans; the paper measured 40.2x on QR5 and QR6. A PROJECT
between them does not block the merge, a SELECT does not once FilterIntoPattern has moved it, and a
GROUP, ORDER or LIMIT does. Ladybug4j plans each match clause's graphs separately and joins clauses
on shared node IDs in clause order (planner logical-query "Correlated matches join on shared node
IDs").

- Merge consecutive non-optional `MATCH` clauses, and the graphs of one clause, that share nodes
  into one query graph, behind an opt-in rule first. Measure the plan and the time on the benchmark
  queries.
- The merge is valid under homomorphism (paper, Remark 3.1). First check at the tag whether native
  enforces relationship uniqueness inside one `MATCH` and not across clauses. If it does, a merged
  graph must keep that check per original clause, or the merge changes rows.
- Risks: the planner's clause-by-clause correlation rules, native's plan pins, and enumeration size
  on merged graphs (change 402's bound and limits apply).

### 4. ComSubPattern (section 6.1)

Match a subpattern common to the arms of a `UNION`, a join or a difference once, then clone the
result and expand each arm from it; the paper measured 34.3x on QR7 and QR8. First count the
workload queries that have such arms (`UNION` arms, and `OPTIONAL MATCH` or `EXISTS` legs that
restart a pattern already matched). Build nothing unless some do.

### 5. Aggregate push-down below joins (section 7, Remark 7.1; section 8.3)

GOpt takes Calcite's `AggregatePushDown` for a GROUP over joined patterns. The paper credits it for
IC9 and BI13 on Neo4j. Ladybug4j has narrow forms ("Direct relationship count", "Count extend
trees", "Degree counts", "Aggregate keys by node ID"), and no general eager aggregation that groups
one join side by the join key before the join.

- Audit which LDBC, BI, LSQB and FinBench queries group over a hash join whose group key, or its
  functional dependency, lies on one side, with aggregates decomposable across it (`count`, `sum`,
  `min`, `max`).
- If there are some: an opt-in rule with the cost test (partial aggregate before the build or the
  probe), measured against the existing count rewrites.

### 6. More high-order statistics (section 6.3.1, GLogue)

GLogue stores frequencies of every motif of up to k labeled vertices (k ≥ 3, from GLogS with graph
sparsification). It composes larger patterns by `F(Pt) = F(Ps1)·F(Ps2)/F(Ps1 ∩ Ps2)` (Eq. 1) and by
expand ratios (Eq. 2), and caches the subpatterns it computes. High-order statistics changed the
plan on 3 of 8 CBO micro queries, 13.1x average, 31.9x on QC4a (7 vertices, 8 edges).

- Gap: labeled three-vertex path motifs across different relationship tables (for example `Comment
  -replyOf-> Post -hasCreator-> Person`), and composing them by Eq. 1 for longer chains. Degree
  moments cover two hops of one node table, and closure samples cover only cycles.
- Audit: for the queries where the final plan's estimates err most against the actual row counts,
  does a three-vertex motif count fix the estimate, and does the fix change the plan? Only then
  consider collecting motif counts, as an opt-in like the other estimate rules.

### 7. Operator costs that match the engine (section 6.3.2, PhysicalSpec; section 8.2)

GOpt lets each backend register its operators' costs: ExpandInto (Neo4j) costs the sum of the
flattened intermediate patterns, and ExpandIntersect (GraphScope) costs `|Pv|·F(Ps)` because it does
not flatten. Planning GraphScope with Neo4j's ExpandInto cost lost 14.4x on average (QC1–QC4, the
"GOpt-Neo-plan"), and IC5 gained 3.6x from ExpandIntersect. Ladybug4j's intersection cost is
native's (probe cardinality plus build costs).

- Audit: for the cyclic shapes (LSQB q2, q3, q6-like closures; IC5; BI cycles), compare the plan
  the cost model picks between an intersection and extend-then-filter or hash-join closures with the
  measured times of each forced alternative. If the ranking is wrong, correct the intersection cost
  as an opt-in cost rule, the way the batch-and-byte and semi-masked cost rules did.

### 8. Two-sided path joins at a cost-chosen split (section 8.5)

For `MATCH (a)-[*k]->(b)` where both ends are seeded sets, GOpt joins a forward sub-path of i hops
from one set with a backward sub-path of k−i hops from the other, with i chosen by cost from the
sizes of the source sets. The chosen split is not always the middle (ST1, ST2). Plans were 3x to 20x
faster than the alternatives, and single-direction expansion timed out (k = 6; 3.6 billion vertices
and 21.8 billion edges). Ladybug4j has a bidirectional search only for shortest paths
(graph/recursive-runtime "Bidirectional shortest search"). Bounded walks and trails between two
seeded sets expand from one side.

- Audit: which workload queries have recursive patterns with both ends bound or filtered (FinBench
  tcr transfer chains, LDBC path queries other than shortest), and what one side costs there today.
- If there are some: a meet-in-the-middle plan for walks with the split chosen by estimate, with the
  trail or acyclic check applied after the join. Overlaps draft 405 (small sides around recursive
  paths) on the estimate of the recursive side; the two are designed together.

## Capabilities

### Modified Capabilities
- `binder/query-binding`: type inference (label pruning) to a fixpoint, if adopted.
- `planner/logical-query`, `optimizer/rules`: pattern merging, filter-into-pattern, common
  subpatterns, aggregate push-down, two-sided path joins, as each survives its audit.
- `optimizer/cost-model`: estimates over narrowed table sets, motif statistics, intersection cost.
- `graph/recursive-runtime`: a two-sided walk join, if adopted.

## Impact

`binder`, `planner`, `optimizer`, possibly `graph` and `processor`; plan goldens where narrowing,
merging or a new rule changes a plan.
