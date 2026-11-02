# Proposal

Depends on: 104-2-reuse-execution-state.

## Why

Every execution allocates and frees native (Arrow) buffers for its operator scratch and output
vectors, and each allocation goes through the Arrow allocator's bookkeeping
(`AllocationManager`, `LowCostIdentityHashMap`, `BaseAllocator`), the memory scope's
registration, and `Unsafe.freeMemory` on close. In q08 that is 19 % of CPU samples; in q03, q07
and q09 about 5–15 % (change 104, design "Per-execution overhead"). One path allocates and closes
a buffer in the same call: `ScratchBuffers.allocate` → `BufferLease.close`, reached from
`HashTable$WorkerPartitions.openDirectory` when `HashAggregate$LocalState` is created.

## What Changes

- Per-execution scratch and output buffers come from size-classed free lists owned by the
  database memory manager's pools, not from a fresh Arrow allocation each time. Ownership and
  leases are unchanged: a pooled buffer has one owner, its leases close exactly once, and a
  returned buffer is zeroed where its consumer relies on zeroed memory.
- The allocate-then-close path in `ScratchBuffers.allocate` is removed: a buffer that is not kept
  is not allocated.
- Pooled bytes count against the memory manager's budget and are released under memory pressure
  and at database close.

## Non-goals

Exported client results, whose release is the Arrow C Data callback and stays unpooled; spill
buffers.

## Capabilities

### Modified Capabilities
- `common/memory-manager`: pooled per-execution buffers, their accounting, and their release under
  pressure.
- `common/vector-memory`: the lease rules for buffers taken from a pool.

## Impact

`common` (memory manager, `ScratchBuffers`, owners and leases), `processor` (operator buffer
use), memory and leak tests, `LdbcExecutionBenchmark` as the gate. No support-matrix entry changes
status.
