# Proposal

Depends on: 104-2-reuse-execution-state.

## Why

Every execution allocates and frees native (Arrow) buffers for its operator scratch and output
vectors. Each allocation goes through the Arrow allocator's bookkeeping (`AllocationManager`,
`LowCostIdentityHashMap`, `BaseAllocator`), `malloc`, the memory scope's registration, a full zero
fill, and `Unsafe.freeMemory` on close. After change 104.2 this native work is about two thirds of
the remaining worker and operator state creation (104.2 design, "Session report"). In the 104.2
profiles it accounts for 33.5 % of q08's samples and 37.1 % of q03's (local, proportions only).
On the AWS gate of 104.2, q08 did not improve and was left to this change.

Two sources dominate (design, "Evidence after change 104.2"):
- **q08: a fixed-size aggregate directory.** `HashAggregate$LocalState` opens its worker insert
  directory at the configured maximum, `DEFAULT_AGGREGATE_DIRECTORY_SLOTS` = 65 536 slots plus
  32 768 handles, which is 768 KiB and is rounded to a 1 MiB allocation. It allocates and
  zero-fills this per worker per execution, even when the query has a handful of groups. `openDirectory` and the hash-table `RowBuffer.grow` sites
  are 18 % of q08's samples.
- **q03: vector buffers at batch capacity.** `ValueVector.allocate` is 29 % of q03's samples.
  About half of that is Arrow bookkeeping, `malloc`, and scope registration, and the other half is
  the zero and validity fill of fresh buffers.

The change 104 draft said `ScratchBuffers.allocate` allocates and closes a buffer in the same
call. The code does not do that. It returns the buffer, and the only thing it closes is a temporary
lease it took to zero the bytes; every caller then takes a second lease. That extra retain and
scope round trip is real but small. The 13 % `ArrowBuf.close` self time sits under lease closes of
large fresh buffers and is most likely first-touch page faults and freeing, misattributed by JFR.
Task 1.1 confirms the attribution.

## What Changes

- **Step 1: native scratch sized to need.** The aggregate worker directory starts small and grows
  geometrically, up to the configured maximum, as distinct groups are inserted. Behavior at the
  maximum (clear and continue) is unchanged. `ScratchBuffers.allocate` hands out the zeroed buffer
  together with the lease it already holds, so callers stop taking a second lease. This completes
  the scratch-to-need rule of change 104.2 for native scratch.
- **Decision gate.** Step 1 is measured locally, and the maintainer decides whether step 2 is
  still worth building, as at the 104.2 gate. The gate dropped step 2, a database buffer pool
  (design, "Decision: no buffer pool"). Native owner consolidation is change 104.5.

## Non-goals

- Pooling or reusing native buffers across executions (design, "Decision: no buffer pool").
- Fewer zero or validity fills; they would change the vector contract.
- The cost of per-owner segment scopes (`Arena.ofShared` per owner). The planning profiles showed
  them below 1 %, but JFR does not sample the arena close; task 3.1 measured about a fifth of q03
  and q08 wall time in it. Change 104.5 reduces the number of owners.
- Heap shell pooling, which change 104.2 dropped.

## Capabilities

### Modified Capabilities
- `processor/hash-aggregate`: "Bounded worker pre-aggregation" changes from a directory of fixed
  size to one that grows to need, up to the fixed maximum (step 1).

## Impact

- `common`: `ScratchBuffers` returns the owner with its zeroing lease (`ScratchBuffers.Allocation`),
  and a JMH case splits the cost of a scratch allocation.
- `processor`: `HashTable$WorkerPartitions` directory growth, and the callers of
  `ScratchBuffers.allocate`.
- `storage`, `codegen`, `main`: callers of `ScratchBuffers.allocate`.
- Tests: the aggregate directory tests in `HashTableFindOrAppendTest`.
- Gate: `LdbcExecutionBenchmark`, run on AWS by change 104.5 (design, "Decision: AWS gate in
  change 104.5").

No support-matrix entry changes status.
