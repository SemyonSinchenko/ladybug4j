# Proposal

Depends on: 135-5-cut-per-execution-overhead (design D1, which ranks this cause); 135-5-1-measure-jit-compile-tail
(stable 1-worker numbers for the gate); 124.8 (execution regions); 31 (memory manager).

## Why

A warm execution of a prepared statement rebuilds its whole worker state:

- operator local states;
- result sets and their 2048-row vectors;
- decode, selection and lookup scratch.

It then zeroes every fresh buffer and releases all of it when the execution ends. Change 135.5
measured a one-row primary-key hit (`q03h`, 1 worker): building that state
(`StreamingTask$Worker.create`) takes 35 % of the worker thread, and zeroing fresh buffers takes
18 %, most of it inside that build. The hit runs 216-274 us against native's 20 us. 135.5 cut the
result release, and what remains is mostly this setup. Every short query pays the same cost, in
proportion to its plan and not to its data. The maintainer asked for this change on 2026-11-18.

## What Changes

- **Retain:** when an execution ends normally, its workers' states are kept with the prepared statement,
  in a bounded per-statement cache. A later execution with the same plan, worker count and stage
  bindings takes them back instead of building new ones (design D1).
- **Reset, not rebuild:** a taken-back state is reset to the logical state a fresh one has. Counts,
  cursors, selections, validity of the rows used and per-execution parameters are reset. Nothing is
  zeroed beyond what the last execution wrote. Each stateful operator gets a reset with a
  fresh-versus-reused equivalence test (design D3).
- **Ownership:** retained buffers are owned by the statement in the `DERIVED` pool, as a registered
  evictable consumer, and are accounted while idle. An idle set is evicted when an execution
  reservation would otherwise wait; a set an execution is using reports itself pinned. They are
  released when the statement, its connection or the database closes. They never hold storage
  pins, snapshot state or result leases (design D2).
- **Discard on doubt:** a failed, cancelled or interrupted execution, a replan, a change of worker count
  or stage binding, and a database change seen by the snapshot checks all discard the retained
  state instead of resetting it.

## Non-goals

- Retaining state across different statements, or sharing it between connections.
- Retaining data-sized state (hash tables, sort runs, aggregate state) beyond its reusable scratch.
- The snapshot checks per execution (change 135.5 D1, a safety contract).

## Capabilities

### Modified Capabilities

- `processor/pipeline-runtime`: worker state may survive an execution only through the statement's
  retained-state cache, reset to its fresh logical state.
- `common/memory-manager`: statement-retained worker state is a `DERIVED` evictable consumer.

## Impact

- `processor` (StreamingTask workers, operator local states and their reset, ExecutionContext),
  `main` (PreparedStatement and Connection lifetimes), `common/memory` (the evictable consumer),
  allocation-budget and equivalence tests.
