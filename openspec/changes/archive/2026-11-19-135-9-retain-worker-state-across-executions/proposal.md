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

The maintainer chose option V on 2026-11-19 (design "Task 1.1 result"). Option S, retaining whole
operator states, is deferred as change 206.

- **Retain vectors:** when an execution ends normally, the data chunks that adopting operators and
  the result set obtained through the worker context are kept with the prepared statement, in a
  per-statement cache keyed by pipeline, worker, operator, ordinal, capacity and layouts, with
  their vectors and selection state. A later execution of the statement takes them back instead of
  allocating and zeroing new ones (design D1).
- **Reset, not rebuild:** a taken-back chunk is reset to a fresh chunk's logical state. Vectors get
  `resetForReuse`, the chunk's count, selection and domain state are reset, and nothing else is
  zeroed. Operator objects, expression evaluators and storage scan states are rebuilt as today
  (design D3).
- **Ownership:** retained chunks are owned by the statement in the `DERIVED` pool, through one child
  governor per statement, opened at the statement's second execution. One database-level registry
  keeps at most 64 caches and is the evictor that releases idle chunks when an execution
  reservation would otherwise wait. Chunks an execution has taken are pinned. Everything is
  released when the database closes. Growth during an execution
  allocates from the execution's governor, and a chunk whose buffers changed is closed, not
  retained (design D2).
- **Discard on doubt:** a failed, cancelled or interrupted execution closes the chunks it took
  instead of returning them, and so does a replan or a change of worker count or stage binding.
- **Coverage:** the result set's chunks and the operators of the `q03h` profile
  (`PrimaryKeyScanNodeTable`, `ScanRelTable`, `QueryPrimaryKeyLookup`) adopt first. Other operators
  allocate per execution as today.

## Non-goals

- Retaining operator objects or expression evaluators (change 206).
- Retaining state across different statements, or sharing it between connections.
- Retaining data-sized state (hash tables, sort runs, aggregate state).
- The snapshot checks per execution (change 135.5 D1, a safety contract).

## Capabilities

### Modified Capabilities

- `processor/pipeline-runtime`: worker data chunks may survive an execution only through the
  statement's retained-chunk cache, reset to a fresh chunk's logical state.
- `common/memory-manager`: statement-retained chunks are a `DERIVED` evictable consumer.

## Impact

- `processor` (`StreamingTask` workers, `WorkerContext`, `ExecutionContext`, the three adopting
  operators), `common/vector` (growth governor of a retained vector), `main` (`PreparedStatement`,
  `Connection` and `Database` lifetimes, the evictor), allocation-budget and equivalence tests.
