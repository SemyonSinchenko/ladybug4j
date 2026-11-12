# Proposal

Depends on: 124-1-run-night-performance-checkpoint, which found the defect. The fix itself needs
only the archived memory foundation (changes 31, 104.3, 104.5).

## Why

The change 124.1 coverage pass ran the temporal workload at scale `medium` (1,000,000 accounts).
All nine control queries `c01_paths_k2_exists_ctl` to `c09_paths_k4_endpoints_ctl` fail with a
plain execution error instead of a result:

```
LBJ-processor-execution-failed: operator 0 of pipeline 0 failed: java.lang.IllegalStateException:
allocator handed out 24250000 bytes for a 24250000-byte request; expected the pinned rounded target
33554432
```

The defect is in the admission rule, not in the check that reports it:

- **Our rule.** `MemoryOwner.allocate` (`common/.../memory/MemoryOwner.java:222-245`) reserves
  `MemorySizes.roundedAllocationBytes(size)` and fails when the Arrow buffer's capacity differs.
  `MemorySizes.roundedAllocationBytes` (`MemorySizes.java:97-109`) always rounds up to the next
  power of two.
- **Arrow's rule.** Arrow 19.0.0's `DefaultRoundingPolicy` rounds to a power of two only below its
  chunk size: 8 KiB << 11 = 16 MiB. At or above 16 MiB it returns the request unchanged. The
  archived 104.5 design already records this boundary
  (`archive/2026-11-03-104-5-consolidate-native-owners/design.md:158`). The mirror never applied
  it, and no test covers sizes of 16 MiB or more.
- **The request.** The recursive runtime's per-node-table state
  (`graph/.../FrontierRuntime.java:1028-1048`) requests `8·n·3 + 2·⌈n/64⌉·8` bytes. That is
  24,250,000 bytes for 1,000,000 nodes. Any data-sized allocation above 16 MiB that is not a power
  of two fails the same way, in any operator.
- **Verification.** A probe against the pinned allocator reports capacities 16,777,217 →
  16,777,217, 24,250,000 → 24,250,000, and 33,554,433 → 33,554,433. Every size below 16 MiB
  matches the mirror.

The failure is a wrong outcome rather than slowness: queries that native answers fail as soon as
a graph is large enough. Unless fixed, the defect caps every graph-algorithm and path workload at
about 690,000 nodes per table.

## What Changes

- **Admission takes the exact capacity from the allocator that serves the request.**
  `MemorySizes.roundedAllocationBytes` mirrors Arrow's default rounding policy: a power of two
  below the chunk size, the request itself at or above it. It delegates to the allocator's rounding
  policy, so the boundary is not hard-coded. `MemoryOwner.allocate` derives its target from the
  serving allocator's rounding policy.
- **The strict capacity check stays.** A mismatch still fails deterministically, now only on a real
  contract break.
- **Callers that pre-round sizes** (`SortRun`, `RowBuffer`, `PackedChildSlices`, `ValueVector`
  through `VectorAllocators`) get exact sizes above 16 MiB. Growth stays geometric.
- **Tests:**
  - a size probe across the boundary, over the shared and the default allocator;
  - a recursive-runtime run over a 1,000,000-node in-memory table.

## Non-goals

- Changing Arrow's allocator configuration or chunk size.
- Reducing the per-node memory of the recursive runtime.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `common/vector-memory`: a new requirement that admission reserves the capacity the serving
  allocator's rounding policy returns, including requests at or above its chunk size.
- `graph/recursive-runtime`: a new scenario under "Run state leased from execution memory" for
  per-node state larger than 16 MiB.

## Impact

- `common/.../memory/MemorySizes.java` and `MemoryOwner.java`, their callers' tests, and
  `graph` tests.
- No `support-matrix.json` entry changes status. The temporal control queries `c01`-`c09` should
  then run at `medium`; the next measurement session checks this.
