# Proposal

Depends on: nothing beyond the implemented baseline; the opt-in rule ablations follow 016.

Status: draft stub from change 006 (2026-12-14); the maintainer places it in the order table.

## Why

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
- **Later families:** spatial predicates (028) and Parquet-backed graphs (022).

## What Changes

- A `large` scenario scale (or a hub-heavy variant) and its plan; the missing families above; on/off cells for
  in-scan predicate order, the time-ordered adjacency and every opt-in rule as 016 makes them switchable.

## Impact

`benchmark/harness/scenario`, `benchmark/harness/workload/scenario`, matrix plans.
