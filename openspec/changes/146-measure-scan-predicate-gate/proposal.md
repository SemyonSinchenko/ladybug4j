# Proposal

Depends on: 145-add-temporal-functions, 103-add-temporal-workload-and-native-baseline.

## Why

Changes 105–107 and 119–145 give fused stages arithmetic, `CASE`, decimals, timestamps, intervals and
temporal functions from day one. This is the first point where the class A queries of
change 103 run end to end in Ladybug4j. It is also the first end-to-end test of the
thesis: do predicate-heavy filters and projections run faster generated than
interpreted, and how do both compare with native Ladybug?

The gate comes before the optimization phase (changes 147–153), so that phase is aimed by
data rather than by belief.

## What Changes

- **Run** through the change 102 runner, on the change 103 small scale and one larger
  local scale, single worker and four workers:
  - the change 103 class A queries, and the class B queries that already map;
  - the change 47 regression queries as the control.

  Each runs in `INTERPRETED`, `EAGER` and `ADAPTIVE` mode, cold and warm, next to the
  native timings of change 103.
- **Attribution** with the change 27 JFR events. For each query: the share of time in
  scan, extend, expression regions, hash and aggregate, and result export, and the gap
  to native per operator kind where native profiling allows it.
- **Report** in `design.md`:
  - per query: modes against native, and the speedup of fused over interpreted
    regions;
  - the Amdahl ceiling, i.e. what share of the remaining gap to native lies outside
    expression regions;
  - the kill criteria of change 104 evaluated on real queries.
- **Decision**, accepted by the maintainer:
  - **Continue:** the optimization phase proceeds as ordered.
  - **Re-aim:** changes 147–153 are re-ordered or re-scoped toward the operators the
    attribution names. For example, if decode or extend dominates, change 126 and
    change 152 move first.
  - **Narrow:** the code-generation scope shrinks to what the data supports, and the
    roadmap thesis text is updated.
- **Default compilation mode** (moved here from change 107 by the maintainer's decision
  of 2026-11-04): apply change 107's decision rule (its archived `design.md`, D9) to the
  `INTERPRETED` and `ADAPTIVE` timings of this run. The rule covers the change 47
  regression queries and the change 103 class A queries, cold and warm, at 1 and 4
  workers. `ADAPTIVE` becomes the default when the geometric mean of ADAPTIVE /
  INTERPRETED wall time is at most 1.02 and no cell that is a fact under the change 104
  noise rule exceeds 1.05. If the rule holds:
  - `CodegenOptions.defaults()` becomes `ADAPTIVE`;
  - the `Default mode` scenario of `Compilation modes` changes through a spec delta;
  - the client, Python and CLI defaults and the support-matrix text follow.

  Otherwise the default stays `INTERPRETED`, and the outcome is recorded in `design.md`.
- Apart from that default, no engine behavior changes. A defect found by the run becomes
  a new change; it is not fixed here.

## Non-goals

New features or kernels; full AWS matrices (maintainer-run with the same commands).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`: `Compilation modes`, only if the default-mode rule holds.
  Every other outcome is recorded in `design.md`.

## Impact

None on code, except the default compilation mode if its rule holds (`codegen`,
`main/client`, `python/`, and the scope text of `CodegenBackend` and `CodegenOptions` in
`support-matrix.json`). `openspec/README.md` order table, if the decision re-aims the
phase.
