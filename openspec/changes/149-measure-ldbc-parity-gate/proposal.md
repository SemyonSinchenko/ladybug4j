# Proposal

Depends on: 148-add-factorized-accumulate.

## Why

This is the gate for the first half of the thesis: the same performance class as native
Ladybug on join-heavy graph workloads. By now the common Cypher operators exist (changes
112–117 and 144–148), the planner has a time budget (change 143), and hash and aggregate stages may
be generated (change 142). The whole LDBC regression set runs, including q30 through
factorized accumulate.

"Same performance class" needs a number. This change fixes it and measures against it.

## What Changes

- **Target**, fixed in `design.md` before the run: for example, the geometric mean of
  warm Ladybug4j time over native time is at most 1.5 on the change 47 queries at a
  stated scale and thread count, and no query is worse than 3×. The maintainer accepts
  the target first.
- **Run** through the change 102 runner, SF0.1 locally and larger scales by the
  maintainer, single worker and four workers, cold and warm, in `INTERPRETED` and
  `ADAPTIVE` mode, next to native timings from the change 103 runner.
- **Attribution** per query with JFR, by phase (prepare, scan, extend, join build and
  probe, aggregate, sort, export) against native where native exposes it.
- **Report** in `design.md`: per-query ratios, the distance to the target, and the
  operators responsible for the remaining gap.
- **Outcome:** each operator named by the attribution as above target becomes a
  follow-up change. The maintainer numbers and places those changes before change 150
  if the gap is large, or after it otherwise.

## Non-goals

Fixing the gaps here; external suites, which the maintainer runs after change 150.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None. The outcome is recorded in `design.md` and in the roadmap thesis text.

## Impact

None on code.
