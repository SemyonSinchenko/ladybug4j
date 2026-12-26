# Proposal

Draft stub (2026-12-26, from change 305 D1); the maintainer places it in the order table.

Depends on: 305-produce-arrow-c-data-through-ffm (the engine's own allocator).

## Why

`MemorySizes` still rounds every allocation below 16 MiB up to a power of two, the policy that
mirrored Arrow Java's default allocator. Change 305 kept it so that the allocator swap did not also
change accounting, reservations and test expectations. With the engine's own `aligned_alloc`
allocator the rounding no longer serves anything: a request of 2^k + 1 bytes reserves and allocates
almost twice its size, so the governed budget fills up to 2x sooner than the data requires, and
region chunks, page frames and spill buffers carry that waste.

## What Changes (to decide)

- Round requests only to the 64-byte alignment (or to a small size-class table), and reserve
  exactly that capacity.
- Re-derive the reservation rules and scenarios of common/memory "Admission reserves the served
  capacity" and the allocation-budget expectations that encode power-of-two capacities.
- Measure the effect on memory high-water and on spill frequency on the benchmark-small and SF1
  scenarios (the region and growth paths double their buffers geometrically, so their capacities
  stay powers of two by construction).

## Capabilities

### Modified Capabilities
- `common/memory`: allocation-size policy and admission rules.

## Impact

`common.memory.MemorySizes` and its callers, the memory tests that pin capacities.
