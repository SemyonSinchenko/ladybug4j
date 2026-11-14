# Design

## Context

- Change 124.10 phase times (instance A / B, minutes): `gaps-a` within 180; `trees` cut at 130 with
  round 2 SF1 missing; B `coverage-b` cut at 80 (temporal `medium` native took 37 minutes), `codegen`
  cut at 70 before the adaptive-threshold cells, `lsqb-temporal` cut at 150 with 2 LSQB and 20 temporal
  queries done; the B follow-up kept only a partial `trees-typed`.
- 124.10 found per-fork bimodal kernel compilation (change 124.11), so one-fork typed cells were
  unreliable; B's shared cell drifted 28 % for Ladybug4j while native stayed flat.

## Decisions

### D1. Instances and pre-build

Two `c7i.4xlarge` for 15 hours each (comparable with 124.1, 124.10). Datasets missing on the instances
are built in an attended run before the night (typed `large` takes about 42 minutes, the ladder
seconds). Shallow idle states by default, recorded and restored (124.10 D2).

### D2. Profile A (`checkpoint3-a`)

As `checkpoint2-a`, with: `trees` over five trees (124.10, after 124.11, after 124.12, after 124.13,
HEAD) at SF0.1 1 and 4 workers and SF1 1 worker, one round, bound 170 minutes; `execution` and `idle`
unchanged so their ratios compare directly with 124.10; `memory` keeps all cells. Expected total about
14.5 hours; drop order `jvm:shenandoah`, `jmh-a:t4`, `memory:chunks`, `execution:sf1`, `idle`.

### D3. Profile B (`checkpoint3-b`)

As `checkpoint2-b`, with: `coverage-b` without temporal `medium` native (bound 80); `typed` one-worker
cells with two forks (bound 330); `fanout` unchanged; `codegen` with the adaptive thresholds first
(bound 90); `lsqb-temporal` with LSQB short and long and temporal `medium` and `large` at 1 worker,
7 workers droppable (bound 180); new phases `idle-b`, `memory-large`, `typed-large-repeat` from the
124.10 follow-up. Expected total about 14.5 hours; drop order `recordings-b`, `typed-large-repeat`,
`lsqb-temporal:t7`, `profiles-b:medium`, `fanout:t4`, `memory-large`.

### D4. Cross-session comparison

The report reads a previous session's fetched results and, for every gap, ratio and family table the
two sessions share, lists the new value, the previous value and their ratio. A cell is labelled noisy
when either session's stability verdict failed, or when the two sessions' shared cells differ by more
than the noise rule for that engine. Native's change between sessions is listed beside each
Ladybug4j ratio, so host drift is visible.

### D5. Fork spread

For cells with two or more forks, the report lists per query the ratio of the slowest to the fastest
fork median and flags queries above 1.3, together with any recompilation storm from the change 124.11
JIT facts.

### D6. Session report and decision

As change 124.10: setup, stability, coverage and correctness, the family tables with fact or noisy
labels, the comparison with 124.10, the ranked candidate problems, and the maintainer's decision on
the order from change 125 on.
