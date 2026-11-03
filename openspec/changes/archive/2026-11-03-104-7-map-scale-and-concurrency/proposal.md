# Proposal

Depends on: 104-6-attribute-short-query-wall-time.

## Why

Every number behind changes 104–104.6 comes from LDBC SF0.1, where short queries take 0.2–3 ms
and a fixed per-execution cost dominates: change 104.6 found that 86 % of q03's wall time is the
end of production, and that spreading one query's threads over CPUs doubles it. SF0.1 is tiny
(1,528 Person nodes), and it hides per-row costs, I/O, memory pressure, and concurrency. The
maintainer's intended use is a server over a Ladybug database: several users, heavy analytical
queries. Changes 105–107 are about to fix how execution adapts (generated kernels, tiered
compilation), and later work may choose worker counts adaptively. Those designs need a map of
where each mechanism pays off across data sizes and under concurrent load, not more SF0.1
startup data.

## What Changes

- **Larger datasets, pinned and verified.**
  - LDBC SNB SF1: pin the LDBC Council archive and record native table counts, so the existing
    build produces it.
  - LSQB SF1: the pinned `ladybugdb/lsqb-sf1` database is storage version 47. A pinned
    conversion opens it once with the released `v0.22.1` `lbug_cli`, whose close-time checkpoint
    rewrites it as version 49, and verifies the result by version and native counts instead of a
    file hash, because conversions are not byte-identical.
  - An LSQB query set adapted to that schema, with provenance and native results.
- **A load mode in both benchmark runners.** With a client count, the Java runner and the native
  runner run a query mix from several concurrent connections against one open database for a
  fixed time, and report throughput and latency percentiles per query. Without it, both behave
  as today.
- **Two session phases and their reports.**
  - A scale map: the gap to native, worker crossovers (1, 2, 4, 8 workers), interpreted against
    eager compilation, and the change 104.6 attribution of fixed and growing parts, over SF0.1,
    SF1, LSQB SF1, and the temporal scales.
  - A server view: throughput and tail latency for 1–16 clients under three per-query worker
    policies, against native at the same concurrency.
- **A decision gate.** The maintainer chooses from the report which follow-ups to open and how
  they relate to changes 105–107: a worker-count policy, adaptive execution, startup and teardown
  work, or none.

## Non-goals

- Any optimization or adaptive mechanism. This change measures; the adaptive design is decided
  afterwards.
- LDBC SF10 or larger. The maintainer may add it to a later session.
- Arrow Flight or another server front end. The server view runs in-process connections.
- Query parameters (change 120): load mixes use literal query texts.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`:
  - "Prebuilt database acceptance" accepts a pinned conversion.
  - "Committed dataset manifest" records SF1 and LSQB facts.
  - A new LSQB query set requirement.
  - "One fresh JVM per query, mode and fork" applies without a client count.
  - New load mode and load result document requirements.
- `benchmark/temporal-workload`: "Native benchmark runner" applies without a client count, and a
  new native load mode requirement.

## Impact

- `benchmark/harness/datasets/` (manifest, `datasets.py`): the SF1 pin, the LSQB conversion, and
  native counts.
- `benchmark/harness/workload/`: the LSQB queries and their provenance.
- `benchmark` (Java runner) and `benchmark/harness/datasets/native_runner.py`: the load mode.
- `benchmark/harness/remote/` (`session.py`, `attribution.py`, new report scripts): the scale and
  server phases, on two instances.
- Tests: runner argument and document tests for the load mode, the native runner self-test, and
  the offline manifest check.
- No engine code changes. No support-matrix entry changes status.
