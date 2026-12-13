# Proposal

Depends on: 005-add-continuous-benchmark-matrix.

Status: draft stub (maintainer direction 2026-12-13); scope to be designed.

## Why

Goal 1 of the 2026-12-13 direction: geomean parity with native on the popular benchmarks on a warm JVM.
The last same-session native comparison (legacy 150.0, AWS c7i, before legacy 136-142) put LDBC SF1 at 1.55
of native at 1 worker, 1.00 at 4, 0.86 at 8, and SF10 at 1.34 at 1 worker. The gaps are specific and known:
q03 and q09 (point lookups whose cost grows with data; per-execution setup dominates, prepare 10 ms against
1.1 ms execution for q03h), q17 and q19 (3-4x at every scale), LSQB q2 and q4 (1.6-2.6x with identical
hash-join plans, i.e. execution, not plan choice), the fan-out ladder (about 1.6x), and typed top-k and
grouping (1.31 and 1.18). Several numbers come from single sessions with one or two forks per cell.

## What Changes

- Fix the target before measuring: geomean Ladybug4j/native <= 1.0 on LDBC (SF1, SF10) and LSQB (all nine
  queries) at 1, 4 and 8 workers, warm, with per-scale parameters; report the worst queries, no per-query cap.
- Attribute each gap on the 005 matrix (>= 4 forks, same-session HEAD-vs-HEAD noise cells) with JFR and
  async-profiler, then fix it here or hand it to the change that owns the mechanism (008 for retained state,
  018 for plan choices, 009 for decode).
- Keep the result as the parity line of the roadmap's thesis section, re-measured whenever 005 runs.

## Non-goals

Cold start (026); beating native on these suites (a non-goal: parity is the bar here).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/perf-harness` (parity report); operator capabilities as fixes need.

## Impact

`processor`, `storage`, `planner`/`optimizer`, `benchmark`.
