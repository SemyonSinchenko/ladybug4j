# Proposal

Depends on: 126-add-temporal-functions, 103-add-temporal-workload-and-native-baseline.

## Why

Changes 105–107 and 119–126 give fused stages arithmetic, `CASE`, decimals, timestamps, intervals and
temporal functions from day one. This is the first point where the class A queries of
change 103 run end to end in Ladybug4j. It is also the first end-to-end test of the
thesis: do predicate-heavy filters and projections run faster generated than
interpreted, and how do both compare with native Ladybug?

The gate comes before the optimization phase (changes 128–135), so that phase is aimed by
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
  - **Re-aim:** changes 128–135 are re-ordered or re-scoped toward the operators the
    attribution names. For example, if decode or extend dominates, change 133 and
    change 134 move first.
  - **Narrow:** the code-generation scope shrinks to what the data supports, and the
    roadmap thesis text is updated.
- No engine behavior changes. A defect found by the run becomes a new change; it is not
  fixed here.

## Non-goals

New features or kernels; full AWS matrices (maintainer-run with the same commands).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None. The outcome is recorded in `design.md`.

## Impact

None on code. `openspec/README.md` order table, if the decision re-aims the phase.
