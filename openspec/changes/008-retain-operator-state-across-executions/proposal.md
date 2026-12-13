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
