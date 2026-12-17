# Proposal: Rewrite aggregation and counting

Depends on: 005-add-continuous-benchmark-matrix.

Aggregate and count rewrites: group by node ID and fetch properties after (bi02, bi04, ic04), counts from CSR
lengths (bi03), and the related key and count shapes.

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

- **C5. Aggregates below extends.** Inherited: aggregate after the expansion is materialized.
  Alternative: neighbour aggregates evaluated inside the extend, and a grouped reachable-count fast
  path. Evidence: not measured; deferred in 135.2 D4 and 111. Source: 111, 135.2.

- **C10. Batched DISTINCT input.** Inherited: one tuple per batch into DISTINCT, as native (44).
  Alternative: batched input. Evidence: never measured.

- **C11. Accumulate and aggregate input without one-row batches.** Inherited: one row per batch
  (115 I9), multiplicity repeated as tuples (142). Alternative: batched accumulate, multiplicity
  kept, LIMIT able to cut inside a multiplicity. Evidence: LDBC q12's aggregate received 3,229
  batches of one row each after a FLATTEN before the probe (seen while profiling 136); q30 SF0.1
  eager -28 % from 142's factorized accumulate, SF1 unchanged.

- **C17. EXISTENCE operator.** Inherited: existence as Aggregate, Limit(1) and MultiplicityReducer;
  a dedicated operator was rejected as non-native (17 D6). Evidence: never measured.

- **C30. Native count placeholders and rewrites never ported.** Inherited: placeholders for the
  cross-product-to-hash-join conversion (17) and `CountRelTable` variants (reachable, active-bound,
  sorted-offset, constant SUM, degree top-k; 124.6 D8); single-threaded anti-edge chain arithmetic
  (124.6 D6). Alternative: implement the ones a matrix shape needs. Evidence: none of them has a
  number. Source: 17, 124.6.

- **C35. Counting pushed into CSR.** Inherited: `count(*)` over the last extend enumerates edges. Alternative:
  degree sums from CSR offsets, factorized counting through chains. Evidence: every LSQB query is a `count(*)`
  over joins (1.36-1.68x native); bi03 (top commenters) is an in-degree ranking.

- **C36. Grouping key reduction by functional dependency.** Inherited: grouping by `t.name` carries the string
  through join payloads and hashes it (native's `AggKeyDependencyOptimizer` is a placeholder here, C28).
  Alternative: group by the node ID, fetch the property after aggregation. Evidence: bi02 and bi04 profiles
  spend 31-40 % on string payload gathers, resets and string hashing.

- **C37. Eager aggregation below joins.** Evidence: bi04 (country x tag counts), scenario `edge-group-city`.

- **C40. Small-domain aggregation without hashing.** Inherited: hash aggregation for every key. Alternative: an
  array aggregate when the key domain is a small integer range known from statistics or type (INT8, BOOL).
  Evidence: scenario `edge-group-channel` (4 groups) spends 22 % in hash `locateAll`/`findOrAppend`; smoke 2.4x
  native.

## Non-goals

- Execution-side gaps with equal plans; they belong to execution changes (draft 043 and later).
- Changing results: every alternative returns the rows of the plan it replaces.

## Capabilities

Decided per candidate in the design; expected: `optimizer/rules`, `planner/logical-query`, `processor/*` aggregate and count operators.

## Impact

`planner`, `optimizer`, `processor`, `benchmark`.
