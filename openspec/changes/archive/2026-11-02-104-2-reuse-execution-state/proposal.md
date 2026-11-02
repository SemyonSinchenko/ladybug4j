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
- **Budget per execution.** One warm execution of a prepared statement allocates heap within a
  documented constant per operator, checked by an allocation-budget test.
- A per-statement pool of runtime shells was planned as a second step and dropped at the decision
  gate (design, "Decision: no statement shell pool"): the remaining state-creation cost is mostly
  native buffer allocation, which change 104.3 takes up.

## Non-goals

Reusing data across executions (results, hash tables' contents, caches of scanned values);
cross-statement plan caches.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`: a new requirement "Per-execution allocation of a prepared
  statement" with a budget scenario (after warm-up, an execution allocates at most a documented
  constant per operator, independent of the batch capacity) and a scenario that scan scratch
  follows the rows served. It covers the storage scan states, so `storage/native-csr-scan` and
  `storage/native-node-scan` get no delta of their own. "Worker-local and shared state" is
  unchanged.

## Impact

`processor` (operator local states), `storage` (scan states), `function` (growable aggregate
entries), `common` (the scratch growth rule), `main` (the budget constant and its test), `LdbcExecutionBenchmark` as the gate.
No support-matrix entry changes status.
