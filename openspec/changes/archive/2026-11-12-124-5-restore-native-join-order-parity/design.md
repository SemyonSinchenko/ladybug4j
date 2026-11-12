# Design

## Context

The proposal lists three workload queries whose Ladybug4j join order differs from native `v0.22.1`
on equal estimates: LSQB q3, LSQB q6, and temporal `b02_fan_in_window_ctl`. Their native plans were
captured with the released `liblbug` on the optimizer fixture database
(`fixtures/native-v49/optimizer/benchmark-small-db`), rewritten over its LDBC schema: manifest
`database.shapePlans` (`lsqb-q3`, `lsqb-q6`, `temporal-b02`). The fixture database gives both sides
the same fixed statistics, so the comparison needs no LSQB or temporal dataset; `BenchmarkNativePlanTest`
already compares the 30 LDBC queries this way. Task 2.2 asked for "in-memory sources"; the native
capture needs a native database with the same statistics, so the committed fixture database takes
that role.

Tool: `PassSequence.withJoinOrderSubplanTrace()` makes the join-order step list every retained
subplan of every query graph (level, selected variables, planning cardinality, cost, `encodeJoin`)
as trace reasons (task 1.1).

## Diagnosis: first diverging steps

Comparing `JoinOrderEnumerator` with native `src/planner/plan/plan_join_order.cpp` at the tag, and
the traces with the native captures, gives three divergences. The first one explains q6 and b02.

1. **`isNodeSequentialOnPlan` filter gate** (`plan_join_order.cpp`, the function of that name).
   Native extends (index-nested-loop join) from a node only when it is the plan's root scan node,
   or when it is bound by an extension and a `FILTER` sits below the outermost extension (a filter
   on the root scan counts). Native's own comment names LSQB q3: unfiltered chains grow with each
   hop and end up as hash-join builds. Ladybug4j omitted the gate on purpose (archived change 13
   design, "Native planner heuristics that prune by selectivity are recorded but deferred to stage
   14"); stage 14 never added it.
   - q6: without the gate Ladybug4j continues `person1→person2→person3→tag` as one chain and runs
     `hasInterest` once per two-hop path. Native extends both `knows` hops from a `person2` scan
     and joins `hasInterest` through a hash join.
   - b02: without the gate Ladybug4j extends `s→m←o` from `s` and builds the pattern keyed by `m`.
     Native scans `m` with `m.id`, extends both `knows` from it, and joins the `s` and `o` scans.
2. **Reference-plan seeding.** `JoinOrderEnumerator.run()` first adds every step of the
   statistics-free reference plan (`QueryGraphPlanner`: one long extension chain) to the DP table.
   With the gate those chains are not native transitions, but seeded they still compete. The
   q6 plan Ladybug4j chose at SF1 is exactly the reference chain.
3. **Hash-join cost gate.** Native `planInnerHashJoin` reads the subgraph's `maxCost` once and adds
   a hash-join candidate only when `computeHashJoinCost` over the unflattened inputs, with the
   output estimated on them, is below it. Ladybug4j offered every candidate. This only matters for a
   candidate under a new factorization key, but such a plan can feed a different plan above it.

Checked and not divergent: `needPruneImplicitJoins` is a no-op at the tag (both node sets come
from `getNodePositionsIgnoringNodeSelector`); packed extensions are off by default
(`ENABLE_PACKED_PATH_EXTEND = false`).

## Decisions

- **D1. Port the gate into `isNodeSequential`.** One definition, used by index-nested-loop
  extension and by the worst-case optimal join's build-plan choice, as in native.
- **D2. Seed the reference plan only for statistics-free enumeration.**
  `SubgraphPlanRetention.seedsReferencePlan()` is true for `CanonicalRetention` and false for
  `CostBasedRetention`. The maintainer approved this on 2026-11-12 together with a MODIFIED delta
  of `planner/logical-query` "Join-order alternatives": the scenario "Alternatives include the
  reference plan" now covers enumeration without statistics only. The reference plan stays the
  fallback without statistics.
- **D3. Port the hash-join cost gate.** `LookupJoinEstimates.hashJoinCandidateCost` computes
  native's gate cost over the unflattened inputs. `CardinalityEstimator` shares the output formula
  with its hash-join estimate (`hashJoinOutput`), so the formula has one definition.
- **D4. No worst-case optimal intersection in cost-based enumeration until change 147.** With
  D1-D3, q30's cheapest plan became native's intersection. The processor cannot run one yet
  (`LBJ-processor-intersect`), so `make ldbc-compatibility` failed q30 at 1 and 4 workers, where
  the hash-join closure had run. `SubgraphPlanRetention.offersIntersections()` is false for
  `CostBasedRetention`; statistics-free enumeration still offers intersections. The maintainer
  approved this on 2026-11-12. Change 147's proposal now lists removing the exception.
- **D5. LSQB q3 is checked for a property, not native's order** (maintainer, 2026-11-12, option
  A). Its native enumeration truncates at `MAX_NUM_SUBGRAPH`, so native's plan follows its
  hash-container order (see "LSQB q3" below). The check: no hash-join build holds a pattern made
  only of `knows` relationships with two or more hops (`BenchmarkNativePlanTest`).

## Effect on existing goldens

- All 30 LDBC native plans in `BenchmarkNativePlanTest` still match, or tie with, native's.
  q30 stays excluded: its intersection probe still starts at `creator`, where native starts at
  `post`.
- `JoinOrderEnumerationTest`: the statistics-free plan lists change for q07, q09, q10, q12-q19,
  q22-q28, and q30, and the truncation counts move. With the gate, fewer extension plans fill the
  per-root-kind cap. These pins describe the enumeration space, not a chosen plan.
- `work-savings.txt`: only q30 changes. With D4 its plan closes the triangle through a hash join
  over a star, and it does less work than before: rows 23 against 42, and 116 for the reference
  plan.
- `benchmark-fragments.txt`: only q30's fragment list changes, following its new plan.
- `benchmark-fragment-explain.txt`, `benchmark-codegen-status.txt`, `benchmark-operator-variants.txt`:
  only q30 changes. The `INTERSECT` and unflat `ACCUMULATE` variants leave the benchmark set; a
  two-key hash join without SIP joins it.
- `hash-join-explain.txt`: the `MULTI_KEY` cycle (`a-knows->b`, both working at `o`) now closes on
  `[o, b]` instead of `[a, o]`. `HashJoinPipelineTest` accepts any two-key closure whose build has
  the probe's keys; the `hj-two-key-cycle` oracle entry pins its result.
- Unsupported-query examples: tests that used a `knows` triangle to get `LBJ-processor-intersect`
  now use `UNWIND [1, 2] AS x RETURN x` (`LBJ-parser-unsupported-clauses`, unsupported until change
  145): the benchmark runner, worker, profiler, and LDBC compatibility tests, `ClientSessionTest`,
  `ReadOnlyApiTest` (which now also executes the triangle), and the Python bridge, CLI, TUI, and
  public-value tests. Tests of the intersection's own diagnostic (`NativeOracleTest`,
  `PhysicalMappingTest`) force a statistics-free plan with an intersection
  (`PipelineFixture.optimizeWithIntersection`). A MODIFIED delta of `benchmark/perf-harness`
  "Unsupported and failing queries" drops `LBJ-processor-intersect` from its scenario, which no
  query can reach now.
- `JoinOrderTest.truncatedEnumerationIsReported` enumerates with the model as lookup estimates,
  as `JoinOrderStep` does, so the hash-join gate is the same on both sides.

## LSQB q3

With D1-D3, q6 and b02 match native's recorded plans; with D1 and D2 reverted, both fail.
q3 does not match, and none of Ladybug4j's enumerated plans has native's shape. The q3 graph
has 7 nodes and 9 relationships. Levels 4-8 overflow `MAX_NUM_SUBGRAPH = 128` on both sides
(Ladybug4j truncates `[.., 561, 3545, 9430, 16501, 351, ..]` candidates). Which subgraphs survive
depends on the order in which they reach the level:
- native keeps a level in a `std::unordered_map` keyed by `SubqueryGraphHasher`, and visits it in
  libstdc++ iteration order;
- Ladybug4j visits subgraphs in canonical bitset order;
- native also counts subgraphs that select property-free nodes, which Ladybug4j never forms
  (archived change 17 design, "Trivial nodes").

Matching native here would need native's container order and its node-join DP. D5 checks a
property instead.

## Verification at workload scale (tasks 2.1, 3.1, 3.2)

AWS `c7i.4xlarge` (`ec2-44-211-34-242`), 2026-11-12, one run each, 4 workers, interpreted mode,
`--query-memory-limit 4g`. Plans: Ladybug4j `PreparedStatement.explain()` and the join-order
subplan trace, native `EXPLAIN LOGICAL` through `liblbug`.

| Query | Dataset | Result | Ladybug4j | Native | Native reserved / peak RSS |
|---|---|---|---|---|---|
| LSQB q3 | LSQB SF1 | equal checksum | 5.9 s, reserved 2.76 GB | ok | — |
| LSQB q6 | LSQB SF1 | equal checksum | 1.26 s, reserved 13 MB | ok | — |
| b02_fan_in_window_ctl | temporal `medium` | fails at 4 GiB in the `COUNT(DISTINCT)` aggregate | — | 57.5 s | 6.5 GB RSS |
| b02_fan_in_window_ctl, no limit | temporal `medium` | equal checksum | 78.4 s, reserved 14.8 GB | 57.5 s | 6.5 GB RSS |

Before this change q3 and b02 failed at 4 GiB in a pattern build, and q6 took 55.9 s at 1 worker.

Join order at scale:
- b02 equals native's plan: scan `m` with `m.id`, extend both `Transfer`s, join the `s` and `o`
  scans. Its 4 GiB failure is now the aggregate's per-entry footprint, change 124.7's subject,
  whose proposal already expects `medium` to stay above 4 GiB with native's join order.
- q3 has no `knows`-only build (D5).
- q6 differs from native at SF1. Native probes a `person3` star (`person2`, `tag`) into a build
  `person2←person1`. Ladybug4j probes a filtered `person2` star (`person1`, `person3`) into a
  build `person3→tag`. Under Ladybug4j's estimates its plan costs 1,306,284, and native's shape
  about 2.12 M before its node joins. The difference is the trivial-node divergence of archived
  change 17: native's DP joins every property-free node through its scan and costs that join,
  with its flattens, before `RemoveUnnecessaryJoinOptimizer` drops it. Ladybug4j never forms those
  joins. On the fixture database both choose the same plan.

`make ldbc-compatibility` on LDBC SF0.1: every query passes at 1 and 4 workers after D4.

Maintainer decisions, 2026-11-12:
- Task 2.1: q6's SF1 join order is accepted as a recorded divergence (trivial-node DP). The fixture
  shapes match native, and porting native's node-join step would be a separate change.
- Task 3.1: b02 counts as verified on result equality without the limit. Its 4 GiB bound belongs to
  change 124.7, which owns the aggregate's per-entry footprint.
