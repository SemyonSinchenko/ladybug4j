# Proposal: Cut cold start and planner time

Status: draft stub, split from change 323 (2026-12-27) when 323 was narrowed to a plan cache by
query text. It keeps the rest of 323's original scope (itself the 2026-12-11 successor of draft
143). A plan cache serves repeated query text only; first preparations, distinct texts, cold
processes and parameter types the cache has not seen still pay the costs below.

## Why

Small containers, Spark executors and CLI use make cold start and preparation first-class costs
again; the maintainer called cold start "an area of a clear win of native" (2026-11-17). Change
150.0 measured, LDBC SF1, medians over 20 cold processes per query, one AWS session:

- spawn to exit 1,107 ms at 4 workers against native 164 ms (6.8x): JVM to open 277 ms, open 162,
  prepare 327, first execution 271;
- at 1 worker 2,694 ms (16.4x): prepare 873 ms and first execution 627 ms, with C1 and C2 sharing
  the CPU;
- with a trained JDK AOT cache 762 ms (4.7x): open 114, prepare 222, first execution 115. Temporal
  medium: 4,484 ms against 514 (8.7x), 4.0 s with the cache. Earlier sessions agree (124.1: 1,869 to
  1,139 ms; 124.10: q17 992 to 609 ms). The cache was never adopted.

Warm preparation also costs: prepare is 3.5-17 ms per query and q03h prepares in 10 ms but executes
in 1.1 ms (150.0); on change 47's SF0.1 profiles the optimize phase alone took 2.6-38.1 ms (q07
38.1, q10 25.9; draft 143). Draft 143's candidate hot spots were never audited: structural
`equals`/`hashCode` on plan trees during enumeration, repeated subplan costing and cardinality
estimation, allocation in the join-order dynamic program. Other unfollowed leads: a phase table in
the session profile (change 42 risks), ANTLR SLL-first parsing and DFA warm-up (change 11), and a
cold first-execution regression (q01 83 to 117 ms) dropped in change 132.

## What Changes

- Ship a trained JDK AOT cache with the distribution and the CLI; the training workload and its
  refresh are part of the build.
- A phase table (parse, bind, plan, optimize, map, codegen) in the profile and the client session.
- Fix measured planner hot spots under the plan-time hot-path rules; an enumeration-work budget
  (subplans enumerated and costed) pinned per regression shape, not time.
- Measure single-worker cold compile contention and parser warm-up; fix what the profile shows.
- Bound the join-order dynamic program by a greedy plan's cost (branch and bound; see "Join-order
  pruning by a greedy baseline" below).

## Join-order pruning by a greedy baseline

Maintainer idea (2026-12-28). Before the exact levels run, `JoinOrderEnumerator` builds one complete
plan greedily under the same cost model and retention rules. The greedy plan is left-deep: start
from the cheapest base subgraph, then repeatedly take the cheapest join (index-nested-loop
extension, hash join or lookup join) that adds one neighbour. Its cost `C_g` becomes the bound.
The dynamic program then drops every candidate subplan whose cost is strictly above `C_g`, and skips
building a candidate when a lower bound of its cost (its children's costs plus the join's own
minimum) is already above `C_g`. Most of the saving is in that skip: plan objects, structural
hashes and estimates are never built. The bound can only tighten: the cheapest complete plan found
by the left-deep levels above `MAX_LEVEL_TO_PLAN_EXACTLY` lowers it.

Correctness conditions to establish before adopting it:

- **Monotone costs.** Pruning is exact only if no completion of a subplan costs less than the
  subplan itself. Native's cost sums the children's costs and adds a non-negative operator cost,
  but the opt-in models may not be monotone: `SemiMaskedNativeCostModel` and `BatchByteCostModel`
  credit masked shares, and intersections and lookup joins have their own formulas. Each cost model
  either declares itself monotone, with a property test over random plans, or runs without the
  bound.
- **Same chosen plan.** Ties keep the incumbent, so the bound prunes only plans strictly above
  `C_g`; the greedy plan itself is not offered to retention. Without truncation, the chosen plan
  must equal the unpruned one, checked on every LDBC, LSQB, FinBench and planner-golden shape.
  With truncation (the 128-subgraph level cap, the factorization-key cap) pruning frees room, so a
  level can retain subgraphs it used to reject and the plan can differ. Record such shapes, and
  either accept them (the cost must not be higher) or keep the caps' counting as it is unpruned.
- **Native `SubgraphPlans::maxCost`** gates lookup-join and hash-join candidates from the retained
  plans' highest cost. Pruning changes which plans are retained, so the gate must read the same
  value as without pruning, or the change must state the difference.
- **Statistics-free planning** (`CanonicalRetention`, the reference plan) has no costs and keeps no
  bound.

Measure: subplans built and costed per prepare (the enumeration-work counter of this change),
optimize-phase time and the chosen plans, before and after, on the LDBC, LSQB and FinBench query
sets. Also measure the greedy plan's cost against the dynamic program's, which shows where greedy
alone would do. Native has no such bound at `v0.22.1`; this goes beyond native. Scope: plan time only.
The chosen plans must not change outside the recorded truncation shapes.

## Non-goals

- Native image (assessed in 015, re-measured in draft 324); plan changes for speed (013-1..013-5).
- Retaining operator state across executions (008).

## Capabilities

### Modified Capabilities
- `main/client-session`, `main/observability`: phase table.
- `optimizer/rules`, `planner/logical-query`: enumeration-work budget, cached identities.
- `optimizer/cost-model`: join-order pruning by a greedy baseline, monotone cost models.
- `parser/cypher`: parser warm-up, if adopted.
- `project/build`, `python/cli`: AOT cache in the distribution and CLI.

## Impact

`main`, `planner`, `optimizer`, `parser`, `build-logic`, `python` (CLI launcher), `benchmark` (cold cells).

## Benchmark evidence (2026-12-27)

On run `aws-all-main` of the ladybug4j-benchmark project (m7a.4xlarge, 16 workers, warm, median of
5 rounds) single-row lookups take 1.6 ms (SNB Interactive is1), 4.0 ms (FinBench tsr1) and 5.3 ms
(custom e1) at SF1, against 0.5-1.4 ms for Neo4j and 0.7-1.9 ms for native; FinBench's two
answered queries (two lookups) score 0.15x of Neo4j mostly for this reason. The harness calls `execute` with the
query text every time, and Neo4j caches plans by query text. On the maintainer's laptop (SF0.1, CPU
capped at 400 MHz, so only proportions count) is1 splits into prepare 50%, run 30% and export plus
Arrow import 20%; a JFR sample of e4 puts 45% of samples in `Connection.prepare` (optimizer 22%,
join ordering 14%, binder 7%, parser 6%). Change 323 added the plan cache by query text that serves this harness; its measurement is in
`openspec/history/measurements.md`.

## FinBench evidence after change 378 (2026-12-27)

Laptop in the dev container, SF0.1, 12 workers, warm (setup in draft 398): prepare is 6.4-18.5 ms
of 20-45 ms in FinBench tcr1/2/3/5/8 (40-52 %), against 2.0-8.3 ms native 0.24.1 totals on AWS.
A local JFR profile of FinBench tcr9 (2026-12-27, before change 378) put 42 % in
`JoinOrderStep.apply`: `Planner.matchPlannings` replans the clause prefix from scratch for every
match clause, and the join-order step calls it up to three times per clause, so a prepare does
O(k^3) clause plannings for k clauses; `Schema.groupPos` and rebuilt unique names add about 10 %
self time. Memoizing the clause prefixes per statement is narrow enough to split out first.

