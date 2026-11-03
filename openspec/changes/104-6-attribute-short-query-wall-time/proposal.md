# Proposal

Depends on: 104-5-consolidate-native-owners.

## Why

Change 104.5 removed most native owners from short queries (q03 −34 %, q08 −56 % on AWS), but
short queries are still far from native and get slower when the database has more workers. On
the change 104.5 instance (design, "Evidence"), every short LDBC query runs 2–3× slower with 4
workers than with 1: q03 196 → 464 µs, q08 1,059 → 3,171 µs. Only q20, with a large input, gains
from the workers.

Arena closes explain only part of this. q03 runs one pipeline with one worker at either setting,
and opens the same 32 arenas, yet its wall time doubles. Each close does get slower with more
live threads (3 µs → 5 µs per handshake), but that adds about 70 µs of the extra 270 µs. Even at
1 worker, the worker thread's CPU is about 21 µs of q03's 166 µs wall time in a local recording;
the rest is spent on the calling thread or waiting for another thread, and nothing measures
either today.

Fixing the wrong thing is expensive, so this change measures first. It explains the wall time of
a short query, at 1 and 4 workers, as a sum of named parts, and lets the maintainer pick the fix
from that table.

## What Changes

- **Timing fields on the existing JFR events.** The worker event records how long its job waited
  in the scheduler queue before it started, and how long it took to create its operator states
  before the first morsel. The query event records the calling thread's CPU time and the time it
  waited for results from the workers. All are read only when a recording enables the events.
- **An attribution kit phase.** One reproducible session phase measures q01, q03, q08, and q09 on
  AWS at 1 and 4 workers, with the JFR events, the JVM handshake log, and ablations that separate
  the causes: more idle scheduler threads without more workers, and 4 workers on one CPU against
  four.
- **An attribution report and a decision gate.** The design's session report holds, per query and
  worker count, the wall time split into calling-thread CPU, queue wait, worker setup, worker work,
  hand-off and join waits, and arena handshakes, with what remains unexplained. The maintainer
  then decides which follow-up change to open.

## Non-goals

- Any fix: no change to worker counts, scheduling, hand-off, or memory ownership. The candidates
  (design, "Hypotheses") are only named here.
- Native Ladybug's internals; native timings serve as the reference only.
- Large queries, for which workers already pay off (q20).

## Capabilities

### Modified Capabilities
- `benchmark/perf-harness`: "Pipeline, worker, and morsel events" gains the worker's queue wait
  and setup time; the query event gains the calling thread's CPU time and result wait time.

## Impact

- `processor`: `Task`, `StreamingTask`, and `TaskWorkerEvent` (submission timestamps, setup time).
- `main`: `QueryEvent`, `StreamingExecution`, and the result stream (calling-thread CPU and wait).
- `benchmark/harness/remote/session.py`: the attribution phase.
- Tests: event tests in `processor` and `main`; a test that the fields cost nothing while the
  events are disabled (the existing allocation budgets).

No support-matrix entry changes status.
