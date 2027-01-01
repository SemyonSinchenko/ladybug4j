# Proposal: Audit the remaining GOpt ideas (type inference, pattern merging, common subpatterns, eager aggregation, motif statistics, two-sided paths)

Status: draft stub from the maintainer's requests of 2026-12-28 (the GOpt paper: Lyu, Zhou, Lai,
Yang, Lou, Yu, Zhang, Zhou, "GOpt: A Modular Graph-Native Query Optimization Framework",
arXiv 2401.17786 v3). First asked for change 402, which was already archived, so it is its own
change; then extended to every idea of the paper's sections 6 to 8. Scope still to be designed: the
items below are audits first, and each one that survives its audit may split into its own change.
Consolidated on 2027-01-01: FilterIntoPattern's `WITH ... WHERE` case was delivered by change 496;
aggregate push-down below `LEFT` joins by changes 433 and 495; the intersection-cost audit (old
item 7) moved to
`432-perf-execution-optimizer-planner-price-intersections-against-closing-joins`.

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

- **FieldTrim** (section 6.1): `optimizer/rules` "Projection pushdown" removes every unused property
  from scans and extensions; since changes 499 and 504 projections below the result also drop
  unread properties, unread relationship IDs and carried paths through `WITH` (node IDs stay).
- **FilterIntoPattern** (section 6.1): predicates are pushed into scans and extends (owned scan and
  extend predicates), and since change 496 (`PassThroughFilterRewrite`) a pass-through
  `WITH ... WHERE` conjunct that cannot raise is planned with the match before it (LSQB q9 SF1
  `WITH * WHERE` variant 110x slower before, same plan after; laptop probe). Left: conjuncts that
  can raise or read a computed item, and parts after `OPTIONAL MATCH`, `UNWIND`, `CALL` or a
  reducing `WITH`, which 496 keeps above on purpose (decision of 496).
- **Hybrid worst-case optimal and binary joins** (section 6.3.2, ExpandIntersect): `processor/
  intersect` and `optimizer/cost-model` "Intersection candidates".
- **Greedy initial bound and lower-bound pruning** (section 6.3.3): change 402's opt-in
  `GreedyJoinOrderBound`. GOpt searches top-down with a memo; not proposed unless prepare-time
  attribution shows enumeration still dominating on some workload with the rule on.
- **High-order statistics, in part** (section 6.3.1, GLogue): the opt-in `DegreeMomentEstimates`
  (two-hop correlation per node table) and `ClosureSampleEstimates` (sampled counts of directed
  cycles of up to six relationships).
- **Aggregate push-down below optional joins** (section 7): `AggregateOptionalMatches` (433, on by
  default since 495) aggregates the build of a node-ID `LEFT` join by its keys and merges above it.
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
result before planning. Measured on untyped micro queries: 51x average and 209x on QT2.

Audit result (2026-12-28, laptop, SF0.1, 12 workers, warm, plan cache off; one JVM per corpus,
interleaved rounds with a same-query noise cell, noise 0.99-1.02; tree before changes 498 and 503).
The fixpoint also used two narrowings that native's pass skips: endpoints of a recursive
relationship with lower bound at least 1, and a variable's tables from an earlier `MATCH` carried
into a later `OPTIONAL MATCH`.

- Nodes: 5 variables in 3 of 95 queries narrow further; none in LDBC (30), LSQB (9) or FinBench
  (18). They are SNB ic3 `city` and `country` (2 tables to 1), ic5 `otherPerson2` and `post`
  (`OPTIONAL MATCH` leg, 11 to 1), and ic6 `friend` (endpoint of `KNOWS*1..2`, 11 to 1).
- Relationships: 62 relationship variables narrow from a group's several tables to fewer, but the
  physical extend already scans only the tables that fit each bound node table. The plan gains at
  most the removal of redundant `nodeLabels` filters (three in LSQB q1).
- Measured by writing the inferred labels into the query text, an upper bound for the rule:
  ic6 `friend:Person` 0.261 (323 to 84 ms; labelled, join order builds the unwound side and a
  probe-to-build semi mask restricts the `f` scan); ic3 `city:City`, `country:Country` 0.946; ic5's
  two optional-leg variables not measured alone.
- A label that leaves the table set unchanged still changed plans (ic5 `forum:Forum` 1.708,
  `otherPerson:Person` 0.868; every variable labelled: ic5 1.879, ic3 1.247). Change 498 has since
  found one such reader: a node's internal-ID and property infos kept every node table until a
  later labelled mention narrowed them (`NodeState.snapshot()`, decision of 498); label pruning was
  deliberately left out of that narrowing. Re-run these probes on the current tree before any
  inference rule; draft `508-perf-execution-planner-canonical-join-order-ties` holds the related
  question whether label-pruned nodes are priced by their pruned tables (ic12 reversed).

What changes, if the re-run audit still finds narrowing: fixpoint inference after binding,
including the empty-set case (an empty set in an `OPTIONAL MATCH` leg yields nulls, not an empty
result), keeping native's rows and `label()` names. Estimates over the remaining tables: GOpt's
expand ratio for a union-typed edge is `Σ F(t_e) / Σ F(t_v)`; compare with the native estimator's
per-table sums and record any difference before adopting anything.

### 2. JoinToPattern (section 6.1, Fig. 4)

Two patterns joined on common vertices or edges become one pattern, so join order sees one query
graph instead of a fixed join of two plans; the paper measured 40.2x on QR5 and QR6. A PROJECT
between them does not block the merge, a SELECT does not once it is moved into the pattern, and a
GROUP, ORDER or LIMIT does. Ladybug4j plans each match clause's graphs separately and joins clauses
on shared node IDs in clause order (planner/logical-query "Correlated matches join on shared node
IDs"); changes 405 and 409 changed only how the correlated clause's domains are capped.

- Merge consecutive non-optional `MATCH` clauses, and the graphs of one clause, that share nodes
  into one query graph, behind an opt-in rule first. Measure the plan and the time on the benchmark
  queries, and the phrasing variant "one `MATCH` split into two clauses" of draft 500.
- The merge is valid under homomorphism (paper, Remark 3.1). First check at the tag whether native
  enforces relationship uniqueness inside one `MATCH` and not across clauses. If it does, a merged
  graph must keep that check per original clause, or the merge changes rows.
- Risks: the planner's clause-by-clause correlation rules (`MaskedCorrelatedDomains` is on by
  default and trial-plans each correlated clause), native's plan pins, and enumeration size on
  merged graphs (change 402's bound and limits apply).

### 3. ComSubPattern (section 6.1)

Match a subpattern common to the arms of a `UNION`, a join or a difference once, then clone the
result and expand each arm from it; the paper measured 34.3x on QR7 and QR8. First count the
workload queries that have such arms (`UNION` arms, and `OPTIONAL MATCH` or `EXISTS` legs that
restart a pattern already matched). Build nothing unless some do.

### 4. Eager aggregation through inner joins (section 7, Remark 7.1; section 8.3)

GOpt takes Calcite's `AggregatePushDown` for a GROUP over joined patterns (credited for IC9 and
BI13 on Neo4j). Ladybug4j has narrow forms ("Direct relationship count", "Count extend trees",
"Degree counts", "Aggregate keys by node ID") and, since 433/495, the partial aggregate of an
optional (`LEFT`) build. Change 433 declined general eager aggregation through inner joins (its
item 3: "pl1's chain is covered by the optional-side partial") and its item 2 (j2's second pattern
keeps 67 % of the build at SF0.1). Change 410 found every key-only build holds distinct keys
(LSQB SF1, LDBC SF1/SF10).

- Audit which LDBC, BI, LSQB and FinBench queries group over an inner hash join whose group key, or
  its functional dependency, lies on one side, with aggregates decomposable across it (`count`,
  `sum`, `min`, `max`), and the reduction the partial aggregate would give.
- If there are some: an opt-in rule with the cost test, beside `AggregateOptionalMatches`.

### 5. More high-order statistics (section 6.3.1, GLogue)

GLogue stores frequencies of every motif of up to k labeled vertices and composes larger patterns
by `F(Pt) = F(Ps1)·F(Ps2)/F(Ps1 ∩ Ps2)` (Eq. 1) and by expand ratios (Eq. 2). High-order statistics
changed the plan on 3 of 8 CBO micro queries, 13.1x average, 31.9x on QC4a.

- Gap: labeled three-vertex path motifs across different relationship tables (for example `Comment
  -replyOf-> Post -hasCreator-> Person`), and composing them by Eq. 1 for longer chains. Degree
  moments cover two hops of one node table, closure samples cover only cycles, and the negated-edge
  share is draft 492.
- Audit: for the queries where the final plan's estimates err most against the actual row counts
  (change 410 item 4 lists the costly underestimates: lsqb-q3 11 vs 753,570, lsqb-q8 18 vs 6.9M,
  fof shapes 1 vs up to 32M), does a three-vertex motif count fix the estimate, and does the fix
  change the plan? Draft 492 found that q3's two errors are cycle correlations that closure samples
  already correct. Only then consider collecting motif counts, as an opt-in like the other estimate
  rules.

### 6. Two-sided path joins at a cost-chosen split (section 8.5)

For `MATCH (a)-[*k]->(b)` where both ends are seeded sets, GOpt joins a forward sub-path of i hops
from one set with a backward sub-path of k−i hops from the other, with i chosen by cost. Plans were
3x to 20x faster than the alternatives. Ladybug4j has a bidirectional search only for shortest
paths (graph/recursive-runtime "Bidirectional shortest search", change 117); change 427 walks a
masked plain walk from its smaller masked end, and change 440 runs many-source walks in parallel.
Bounded walks and trails between two seeded sets still expand from one side.

- Audit: which workload queries have recursive patterns with both ends bound or filtered (FinBench
  tcr transfer chains, LDBC path queries other than shortest), and what one side costs there today
  after 427 and 440.
- If there are some: a meet-in-the-middle plan for walks with the split chosen by estimate, with the
  trail or acyclic check applied after the join.

## Capabilities

### Modified Capabilities
- `binder/query-binding`: type inference (label pruning) to a fixpoint, if adopted.
- `planner/logical-query`, `optimizer/rules`: pattern merging, common subpatterns, eager
  aggregation, two-sided path joins, as each survives its audit.
- `optimizer/cost-model`: estimates over narrowed table sets, motif statistics.
- `graph/recursive-runtime`: a two-sided walk join, if adopted.

## Impact

`binder`, `planner`, `optimizer`, possibly `graph` and `processor`; plan goldens where narrowing,
merging or a new rule changes a plan.
