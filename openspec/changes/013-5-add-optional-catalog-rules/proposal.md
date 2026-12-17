# Proposal: Add optional catalog rules

Depends on: 005-add-continuous-benchmark-matrix. May wait for 016 (optimizer-rule SPI).

The remaining opt-in rules for the catalog: each lands only with the scenarios where it pays and where it does not.

Split from 013-optimize-plans-beyond-native on 2026-12-16 (maintainer assigned 013-1..013-5). Candidate ids C1-C49 stay as in 013, each in exactly one of the five changes; the shared Why and method are repeated in each. Alternatives land as rules of the current internal optimizer, each forceable on and off by a measurement-only option (step 2 below predates that decision of 2026-12-15); 016 (optimizer-rule SPI) moves them onto the public SPI. Candidates C31-C48 carry the 005-session scope below.

## Why

Ladybug4j's planner and optimizer started as a port of native `v0.22.1`: join-order enumeration,
cost and cardinality formulas, gates and limits, SIP placement, and several serial operator shapes.
That made results and measurements comparable while the engine grew. The 2026-12-10 thesis drops
parity as a goal: native is the first storage provider and the reference oracle, and a plan copied
from native should lose wherever the engine can run a better one.

The engine's own strengths decide what "better" means. Change 151's ablation (proposed outcome,
awaiting the maintainer's acceptance) credits fused code with 16-22 % of the temporal class A win and
finds it neutral (0.97-1.02) on LDBC, LSQB and fan-out, while class C's 0.02-0.11 of native comes
entirely from change 150's algorithm. Codegen pays where a plan gives fused code enough work per
call: predicate-heavy extends (135.16: 0.82 on temporal medium), long operator chains, fewer and
wider batches. So this change looks for plan shapes that feed fusion and the graph-native
structures (CSR, factorization, multiplicity, counted operators), and for native serial shapes and
constants that were never measured on the JVM.

Most candidates were set aside as "not native", or judged on one query, one scale, one worker or
one session. The parity pins in specs and tests (native join order on recorded shapes, estimate and
plan parity tests) leave with changes 001, 002 and 016.

## What Changes

1. **Identify.** Keep this list: for each candidate, the inherited behaviour, the alternative, the
   evidence with its scope, and the change that found it.
2. **Spike.** Express each alternative as a rule or cost-profile setting on the 016 SPI, so it can
   be forced on and off, and check that it returns the same rows.
3. **Measure.** Run current plan against each alternative on the 005 matrix (scales, workers, cold
   and warm, idle profiles), interleaved, with native beside them.
4. **Decide.** Keep the alternatives that win. A rejection states its coverage and names the shapes
   it did not cover; rejected candidates stay recorded with their numbers.

## Candidates

- **Candidates C31-C48 from the change 005 session (2026-12-13/14) and its review.** Scope of every number below unless stated:
  AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree 7e4c7998, native v0.22.1 same host; "smoke" marks a single
  short-warm-up fork (indicative only); profiles are async-profiler CPU at 1 worker after 20 s of warm-up.

- **C4. Dependent factorization groups and multi-parent extend ("model B").** Inherited: one output
  batch per bound group, as native. Alternative: dependent groups below the extend and multi-parent
  output batches. Evidence: after model A the degree-1 filter was still 6.6x native (129 D4,
  fan-out database, one CPU); 135.1 notes it is needed to go below native per bound node; the
  maintainer asked to put it first (2026-11-15). Source: 124.12, 129, 135.1.

- **C6. Top-k into ordered adjacency.** Inherited: top-k after a full extend with native's cap
  `max(10240, 2k)` (45). Alternative: push the window into adjacency read in key order. Evidence:
  none; the generated top-k stage was neutral (136: 1.055 eager, typed medium, 1 worker).

- **C8. Late materialization beyond scans.** Inherited: properties are read where native reads
  them. Alternative: read properties after joins, filters and limits. Evidence: in-scan late
  materialization took q20 SF1 from 203 to 7.8 ms (126, AWS, 4 runs); property reads dominated
  127's point lookups; `resolveStrings` was 7.1 % of q02 (133). Source: 126, 127, 133.

- **C12. Parallel order-by scan.** Inherited: `maxParallelism = 1` "because native's is" (45 D1);
  parallel merge and MSD radix not tried. Evidence: never measured.

- **C13. Parallel join finalize.** Inherited: single-threaded finalize as native (20 D4, 36).
  Evidence: never measured; likely limits multi-worker scaling.

- **C15. Direction-optimizing BFS.** Inherited: push-only frontiers; pull mode needs reverse CSR
  (110). Alternative: pull levels where the frontier is dense, with a derived reverse CSR where a
  provider lacks one. Evidence: never measured.

- **C16. Concurrent independent pipelines.** Inherited: pipeline dependencies run serially, as
  native (19). Evidence: never measured.

- **C18. Costing property reads, flatten, rebuild and blocking state.** Inherited: native cost
  terms only (17). Evidence: property reads dominated 127's lookups; rebuilt-index and temporal
  adjacency builds have measured costs (149: 17 B per edge).

- **C26. Runtime re-planning and worker and path choice from observed numbers.** Inherited: worker
  count is a user setting; only path tiering adapts (151.2); K7 forbids variant choice by estimate
  (one 104 session). Alternative: re-plan or re-size from observed cardinalities and pass rates
  (exact facts after a batch), including join build sizing and predicate order. Evidence: asked by
  the maintainer on 2026-11-03, 2026-11-20 and 2026-12-08; 107 deferred recompilation with observed
  statistics; 135.8 set aside runtime predicate reordering under K7, and estimates for monotone
  arithmetic predicates as "no native counterpart".

- **C29. Smaller plan-shape items.** Neighbour-node predicates before their scan (145.1 non-goal);
  primary-key lookup for an optional leg (116 P1); offset lookup instead of a whole-table hash for
  property probes (114 D5; moved to 013-2 as C50 on 2026-12-16); per-arm LIMIT push-down in UNION (154); statistics-driven join order
  inside subqueries (117 I9); parallel merge of ungrouped COUNT(DISTINCT) (43 D5); literal typing by
  context so zone maps still apply (121 D4; native literal typing also casts the column per row, for example
  `CAST(a.risk, INT64)` in the scenario `node-bool` plan, 2.8x native); native PK-lookup and property-seeded shortcuts on a
  non-empty left plan, not ported (35.1 D7); node-offset row order for unsorted bound batches
  (135.1); UNWIND range copy instead of per element (153); factorized UNION output and a cross
  product that re-reads its build side per probe batch (154). Evidence: none measured.

- **C38. Multi-hop semi-join reduction (predicate transfer) with word-level masks.** Inherited: one-hop SIP with
  per-row mask tests (14-29 % of LDBC q02/q04/q12, 007 cause 3). Alternative: Yannakakis-style transfer of
  bitmaps along the join tree for acyclic shapes.

- **C39. Literal pre-processing hoisted out of row loops.** `CONTAINS` needle tables built once per execution;
  low-cardinality string comparisons in the dictionary domain. Evidence: `StringKernels.contains` 21 % of
  LDBC q05 and of scenario `str-edge-contains`; `compareBytes` 12-16 % of q06 and `node-bool`.

- **C42. Worker count from expansion, not source rows** (proposed to move to 007; measured: `scheduler.rowsPerWorker=1`
  took LSQB at 4 workers from 1.56 to 1.27 of native). Inherited: `min(threads, ceil(source rows /
  rowsPerWorker))` workers. Evidence: LSQB q6 ran one worker at 4 threads over 11,000 source persons expanding
  to 1.67 billion rows (0.47 -> 2.54x native from 1 to 8 workers). Alternative: size from estimated or observed
  expansion, or split a small source into finer morsels after the first batch (with C26).

- **C43. Plan-level elimination of per-execution setup for point queries** (with 008): LDBC fixed-cost group
  1.41x at SF1 / 1 worker, 110-960 KB heap per execution.

- **C44. Late materialization across joins and top-k.** Evidence that it pays where it already applies: scenario
  `node-project` 0.19x and `hub-project` 1.22x native (smoke).

## Non-goals

- Execution-side gaps with equal plans; they belong to execution changes (draft 043 and later).
- Changing results: every alternative returns the rows of the plan it replaces.

## Capabilities

Decided per candidate in the design; expected: `optimizer/rules`, `optimizer/cost-model`, `planner/logical-query`, and the operators each rule reshapes.

## Impact

`planner`, `optimizer`, `processor`, `benchmark`.
