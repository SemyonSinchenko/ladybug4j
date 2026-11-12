# Design

## Context

Change 104.5 made admission reserve the rounded capacity before allocating, so rounding overhead
can never push live bytes past the hard limit. A strict check compares the reservation with the
buffer's capacity. That design is correct. Only the mirror of Arrow's rounding is incomplete.

## Decisions

### D1. Ask the serving allocator, do not copy its rule

`MemoryOwner.allocate` computes `target = allocator.getRoundingPolicy().getRoundedSize(size)` for
the allocator that will serve the request. `MemorySizes.roundedAllocationBytes` (used to size
requests before an allocator is at hand) delegates to
`DefaultRoundingPolicy.DEFAULT_ROUNDING_POLICY`, which every Ladybug4j allocator uses. That
policy also honours Arrow's `pageSize` and `maxOrder` system properties.

Alternative: keep a hand-written mirror with a 16 MiB constant. Rejected, because it is exactly
the copy that drifted.

### D2. Keep the strict check

A capacity that differs from the reservation still fails deterministically. After D1 the check
can fail only if Arrow changes its contract, which a dependency update must catch.

### D3. Geometric growth above the chunk size

Callers that grow a buffer keep `max(needed, doubled)`. Above 16 MiB the reservation becomes
exact, so growth is still geometric in requested bytes. The bytes reserved for a given request
can only shrink.

## Risks / Trade-offs

- **[Callers or tests that assume power-of-two capacities above 16 MiB]** → the tests listed in
  tasks 1.3 search for them. Test helpers that compute expected bytes call the same function.

## Verification

On 2026-11-12 the temporal control queries `c01`-`c09` ran once each on temporal `medium`
(1,000,000 accounts) on the AWS checkpoint instance (16 vCPUs), one thread, Ladybug4j interpreted
mode and then native `v0.22.1` in the same session. All nine returned `ok` with native's row count
and order-insensitive checksum: c01, c04 and c07 one row each; c02, c05 and c08 one row each; c03
9,241 rows, c06 26,777 rows and c09 69,116 rows. Before the fix all nine failed with the capacity
mismatch.
