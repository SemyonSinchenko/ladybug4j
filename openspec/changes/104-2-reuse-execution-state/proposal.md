# Proposal

Depends on: 104-1-batch-string-column-copies.

## Why

A warm execution of a prepared statement rebuilds its whole runtime: every worker creates every
operator's local state, and storage scan states allocate their scratch at full batch capacity.
For short queries this fixed cost is most of the execution (change 104, design "Per-execution
overhead"):
- q03 (one post by ID, two hops; native 0.01 ms): 46–65 % of CPU samples in
  `StreamingTask$Worker.create` and operator `createLocalState`; `RelTableScanState.<init>` alone
  takes 18 %, allocating seven arrays of 2 048 entries (about 96 KB, zeroed by the JVM) per
  relationship scan per execution.
- q08: 23 % in local-state creation, including `HashAggregate$LocalState` and
  `HashTable$WorkerPartitions` directories and `AggregateWorker` arrays.
- A prepared execution allocates 343 KB (q03) to 752 KB (q08) of heap, for results of a handful of
  rows (`LdbcExecutionBenchmark`, GC profiler, local smoke; the AWS baseline is recorded in
  `design.md`).

The steady-state rules (no allocation per row or per batch) hold; this cost is per execution and
scales with plan size × batch capacity × workers, not with the rows a query touches.

## What Changes

- **Size scratch to need.** Storage scan states (`RelTableScanState`, node-scan scratch) and
  operator local states allocate scratch lazily, grown geometrically to the largest batch they have
  served, instead of at full capacity up front.
- **Reuse per statement.** A prepared statement keeps a bounded pool of per-worker runtime
  shells across executions: operator local states, storage scan states, and their scratch. An
  execution takes shells from the pool and resets them; it returns them when production ends, in
  the same release step that ends the execution's resources today. Data-sized state (hash tables,
  aggregate entries, sort buffers) is still sized per execution under the memory manager; only
  its shells and directories are reused when their capacity suffices.
- A shell that saw a failure or cancellation is discarded, never returned to the pool.
- The pool is bounded by plan size × worker count, accounted to the connection, and released when
  the statement or the connection closes.

## Non-goals

Reusing data across executions (results, hash tables' contents, caches of scanned values);
cross-statement plan caches.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`: "Worker-local and shared state" today requires that no operator
  state survive the execution that created it. The change narrows that to "no state that carries
  data or results"; reset shells may outlive an execution in the statement's pool. The maintainer
  accepted this narrowing on 2026-11-02.
- `processor/pipeline-runtime`: a new requirement "Per-execution allocation of a prepared
  statement" with a budget scenario: after warm-up, an execution allocates at most a documented
  constant per operator, independent of the batch capacity.
- `storage/native-csr-scan`, `storage/native-node-scan`: scan scratch is grown to need.

## Impact

`processor` (task and worker setup, local states), `storage` (scan states), `main` (prepared
statement and connection lifetime), allocation-budget tests, `LdbcExecutionBenchmark` as the gate.
No support-matrix entry changes status.
