# Proposal

Depends on: 005-add-continuous-benchmark-matrix.

Status: draft stub (maintainer direction 2026-12-13); scope to be designed.

## Why

Almost every gate of the first 182 changes measured LDBC and LSQB, join-heavy suites that every engine is
already tuned for. Outside them neither Ladybug4j nor native has been measured systematically, and native is
weak there: its INT128 division loops bit by bit (34 s against 0.57 s on the typed `u64-expr` cell), and the
maintainer reported about ten native defects in temporal and boolean evaluation. This is where code generation,
fusion and more aggressive optimization can win, and where wins have to be shown, not assumed. Example never
measured: an extend from a hub with 100,000 edges over a billion-edge graph with an edge filter that keeps ten.

## What Changes

- A catalog of scenario workloads, each a generator (deterministic, scale parameters) plus queries plus a
  native baseline where native runs, and a statement of which mechanism it is meant to stress:
  - hub extends with sparse edge filters at selectivity 10^-4..10^-1 and predicate depth 1/4/16
    (stresses decode, encoded-domain comparison, late materialization, time-ordered adjacency);
  - deep arithmetic, CASE, DECIMAL and INT128/UINT128 expressions over scans and extends;
  - temporal arithmetic and window predicates (the existing temporal classes A-C, re-parameterized);
  - boolean evaluation with short-circuit and error-raising conjuncts;
  - string predicates (ASCII and UTF-8, dictionary-heavy and unique);
  - multi-property projections after selective filters (late materialization);
  - later: spatial predicates (025) and Parquet-backed graphs (005-009).
- Every scenario runs on the 005 matrix and reports the mechanism ablation (interpreted, fused, each opt-in
  rule on and off) next to native.
- The first experiment is the hub sparse-filter scenario: interpreted kernel, fused stage, word-at-a-time
  fused decode, encoded-domain comparison and time-ordered adjacency (JMH micro first, then end to end).

## Non-goals

Replacing LDBC/LSQB (005 keeps them for parity); writing the mechanisms themselves (009, 018, 017).

## Capabilities

### New Capabilities
None (extends `benchmark/workloads`).

### Modified Capabilities
- `benchmark/workloads`, `benchmark/perf-harness`.

## Impact

`benchmark`, generators under `benchmark/harness`.
