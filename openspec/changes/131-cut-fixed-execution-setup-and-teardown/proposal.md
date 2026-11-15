# Proposal

Depends on: 130-investigate-per-execution-heap-allocation (the per-execution state it reuses);
124-15-run-third-performance-checkpoint (the attribution data).

## Why

On short queries Ladybug4j's time is mostly fixed per-execution work, not rows. The change 104.6
attribution in the change 124.15 session (instance A, LDBC SF0.1, medians per execution) shows:

| Query, workers | Wall us | Root setup | End of production | Handshake | Join setup |
|---|---:|---:|---:|---:|---:|
| q03, 1 | 59 | 38 | 7 | 12 | - |
| q01, 1 | 1157 | 68 | 93 | 80 | 39 |
| q09, 1 | 825 | 93 | 105 | 109 | 61 |
| q08, 1 | 574 | 30 | 27 | 90 | 110 |
| q09, 4 | 436 | 46 | 63 | 44 | 19 |

Native runs all of q03 in about 10 us and many short LDBC queries in 50-200 us, so 100-300 us of
fixed cost per execution is a large share of the 6x one-worker gap at SF0.1. The fixed cost per
query (time at SF0.1 minus the per-row part fitted between SF0.1 and SF1) is 0.6-1.5 ms on q01,
q06, q07, q10, q24 and q27, against 0.1-0.5 ms for native.

## What Changes

- **Attribution to the operation:** the setup, end and handshake spans split into their steps
  (shared-state creation, worker context and result-set construction, operator instances, region
  and scope registration, end-of-stream fingerprint validation, shared-state close, profile merge,
  JFR event commit, the client's first-batch and end waits), with JFR events or a focused
  harness; the per-step table goes into design.md.
- **Cuts justified by that table**, for example: worker contexts, result sets and operator
  instances reused across executions of a prepared statement; the end-of-stream fingerprint check
  without a page-sized buffer; profile merge and event commit only when enabled; no client wake-up
  that a spinning-free hand-off can avoid.
- **A per-execution fixed-cost budget** in a test that runs a one-row query in a loop (for example
  a primary-key lookup) and bounds the time outside operator work.
- **Gate (at most one hour):** LDBC SF0.1 at 1 and 4 workers, the 130 tree against HEAD, two forks
  per one-worker cell; the attribution cells for q01, q03, q08 and q09.

## Non-goals

- Planning time (zero in the steady-state profiles: statements are prepared once), the scheduler
  implementation, heap allocation sites already handled by change 130.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: fixed per-execution cost bounded and reported.

## Impact

- `processor` (`QueryProcessor`, `Task`, `StreamingTask`, `ExecutionContext`), `main` (statement
  execution and result streams), the attribution tooling and the kit's gate profile.
