# Proposal

Depends on: 007-close-popular-benchmark-gaps.

Status: scheduled after 007 (parity gaps; q03/q09 per-execution cost). Chosen by the maintainer on 2026-11-19 as
option S of legacy change 135.9. Re-profile first at more than one worker and with preparation included:
legacy change 150.0 found q03h preparing in 10 ms against 1.1 ms of execution, which 026 addresses, and the
task 1.1 profile below is one laptop run (q03h, SF0.1, one worker).

## Why

Change 135.9 retains each worker's vectors with the prepared statement (option V). Its task 1.1
profile of a warm one-row lookup (`q03h`, LDBC SF0.1, one worker) found:
- worker build is 35 % of the worker thread;
- zeroing and registering fresh vectors is about 13 % of it, which option V removes;
- about 2 % goes to building expression evaluators;
- about 15 % goes to constructing the operator local-state objects and their small helpers
  (`StreamingState`, profiles, layouts).

Storage scan states (pins, snapshot state), about 4.5 %, are per execution by contract. What option
V leaves is the object construction. Retaining whole operator states would remove most of it.

## Evidence from the change 005 session (2026-12-13/14)

Scope: AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree 7e4c7998, interpreted, warm, 4 forks per cell, native
v0.22.1 same host and session; async-profiler CPU (1 ms) on warm 1-worker forks at SF1.

- The LDBC regression set is a fixed-cost suite: 24 of 30 queries run below 2 ms on native at SF1 (16 at SF10).
  That group is 1.41x native at 1 worker at SF1 (1.58 at SF10, noisy) and 0.71-0.96 at 4-8 workers, where native
  slows on tiny queries. Worst at every worker count and scale: q03 3.9-5.7, q09 2.8-3.8, q01 2.0-2.3, q04 1.7-3.1.
- Heap garbage per execution: 110-960 KB (q03 109 KB, q01 243 KB, q19 502 KB, q30 959 KB), so a fork collects 10-29
  times and G1 grows the heap: RSS 230-800 MB against native's 145 MB with 1-6 MB in the execution pool.
- Where a point query's time goes, besides its operators (q03, q09): native allocation and zeroing (libc 12-18 %,
  `unsafe_setmemory` 6-10 %), `MemoryScope.register` 4-10 %, region and result-epoch closes (`ExecutionRegion.close`
  2.8-4.6 %, `ResultStreamRegion.closeEpoch` 2.3-3.6 %), the result hand-off between threads
  (`ResultHandOff.awaitReady/take/offer` about 3-5 %, `pthread_cond_broadcast` 2.6-4 %), the per-query checkpoint
  fingerprint read and WAL check (`CheckpointFingerprint.read` + `PendingWalArtifacts.requireClean` + `NativeFile.read`
  about 4 % of q03), and `ValueVector.resetForBatch` / `DataChunk.reset` zeroing. Retaining operator states removes
  the registration, zeroing and construction parts; the fingerprint and WAL checks are per query by the
  snapshot-consistency contract and need their own decision (a cheaper staleness check, for example a file
  modification stamp first).
- About 10 % of q03's samples (about 9 us of 87 us) are the Arrow C stream import and close in the Java runner's
  timed window, which the native window (execute until the result is materialized) does not contain; 007 reports
  fixed-cost ratios also with an in-JVM drain.

Gate: the fixed-cost group of `ldbc-sf1` and `ldbc-sf10` at 1, 4 and 8 workers, heap allocated per execution and
RSS with a fixed heap size, against the same tree and native.

## What Changes

- **Rebind:** every operator local state that takes part gets a rebind to a new execution's
  `WorkerContext`: governor, scope, morsel tracker, profile, stage bindings, cancellation. Its
  per-execution storage state (pins, snapshot, index read context) is rebuilt at rebind.
- **Reset:** a reset to the fresh logical state, following change 135.9's draft rules (design D3
  of its first draft): counts, cursors, morsel claims, selections, assume-zero flags,
  parameter-bound constants, and semi-mask contents.
- **Differential test per operator:** fresh against reused over executions with different
  parameters and inputs, with equal results, errors and error order.
- **Coverage operator by operator:** an operator without a rebind and reset is rebuilt as today.
  The order follows profiles: primary-key lookups, relationship and node scans, projection, result
  collector first.
- **Region chunks:** reuse execution-region chunks across executions (124.8 D9, deferred).

## Non-goals

- Retaining data-sized state (hash tables, sort runs, aggregate state).
- Retaining storage pins, snapshots, transactions or result leases.

## Capabilities

### Modified Capabilities

- `processor/pipeline-runtime`: statement-retained worker state extends from vectors to operator
  local states with a rebind and a reset.

## Impact

- `processor` (about 30 operator local-state classes, `StreamingTask`, `WorkerContext`), and one
  differential test per operator.
