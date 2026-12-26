# Proposal

Depends on: 317-move-benchmark-to-separate-project.

Status: draft stub placed by the maintainer on 2026-12-26. It absorbs draft 036 (extend scenario
workloads), whose text follows.

## Why

The committed workloads are the LDBC 30-query regression set, LSQB, the LDBC-shaped set and the
scenario and temporal sets of change 006. The comparison the maintainer wants (324) needs the
standard suites other engines publish numbers for, and workloads that show where code generation,
fusion and aggressive optimization win outside join-heavy suites.

## What Changes

- LDBC FinBench, LDBC SNB (Interactive and BI, at the scales 324 needs), LSQB at more scales, with
  their official generators, parameters and validation answers, pinned by manifest.
- Our own families: complex Boolean logic, fan-out, start from a single vertex, decimal arithmetic,
  and the families of draft 036 below.
- Every query either runs or is listed with the engine gap it hits; each gap becomes a draft (320 and
  321 are the expected first ones).

## Carried from draft 036

### Why

Change 006 added the scenario dataset (`small`, `medium`) with 37 queries and measured them once (scenario edges
0.46 interpreted / 0.41 adaptive of native at 1 worker, nodes 0.54 / 0.48; temporal A/B 0.63 / 0.48). It left
open:

- **Mechanism ablation beyond code generation modes.** The session compared interpreted, adaptive and eager
  only. The hub ladder's win (0.02-0.04 of native at 10^-3-10^-4 and depth 16) comes from the in-scan predicate
  order of legacy 135.8, not from code generation, but no cell switched that order off; the time-ordered
  adjacency, `GeneratedTopK` (on `hub-topk`) and every rule of 013-1..013-5 need on/off cells.
- **Scale.** Only `medium` (20M transfers) was built on AWS. The proposal's example, a hub with 100,000 edges in a
  graph of a billion edges where an edge filter keeps ten, needs a `large` scale (or a hub-only variant) and
  disk-resident runs.
- **Families not built:** error-raising conjuncts (a fallible conjunct behind a selective one, which tests
  short-circuit order and error order), UINT128, nullable numeric columns, dictionary-heavy strings with a small
  dictionary, and per-batch selectivity drift.
- **Native defects in temporal and boolean evaluation** that the maintainer reported: each needs a scenario
  query whose native result is wrong, recorded in `fixtures/native-v49/provenance/upstream-defects.md`, and kept
  out of ratios.
- **A placement ladder** for 013-4 C45 and C46: the same conjuncts at the same selectivity and depth, written so
  they read edge-only properties (an extend can own them), the bound node and the edge (bound-side owned), or both
  edges of a two-hop pattern (a separate filter today), in interpreted, adaptive and eager cells, with the region
  share per query; later the same cells with C3, C7, C45 and C46 switched on.
- **JMH micro for the hub ladder** (kernel, fused stage, fused decode) before end-to-end cells, as 006 proposed.
- **Later families:** spatial predicates (334) and Parquet-backed graphs (326).
- **Eager aggregation below a reducing join** (from change 076, 2026-12-22): no committed suite has a decomposable
  aggregate (count, sum, min, max) whose keys and arguments come from one side of a join that discards most of that
  side's rows (076 design D1 classifies every aggregate fed by a hash-join probe in the LDBC suites). Over graph
  joins the planner starts from a selective side and extends from it, so a reducing join rarely remains; the shape
  appears when the selective side is joined on a value, not an edge (value-keyed joins, 321), or when the selective
  side is reached through a hub the planner must expand. A scenario query of that shape, at a scale where the join
  keeps a small share of the groups; then 076's upper bound (a hand-written pre-aggregated plan) against the
  default sequence and native.

### What Changes

- A `large` scenario scale (or a hub-heavy variant) and its plan; the missing families above; on/off cells for
  in-scan predicate order, the time-ordered adjacency and every opt-in rule as 016 makes them switchable.

### Impact

`benchmark/harness/scenario`, `benchmark/harness/workload/scenario`, matrix plans.
