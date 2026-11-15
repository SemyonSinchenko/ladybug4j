# Design

## Context

Change 124.15: JMH heap bytes per execution (84-376 KB), the allocation and CPU profiles in
`.agents-memory/124-15/prof` (a scratch copy; the inventory below is the committed record), and
the attribution's setup, end and handshake times.

**Arrow Java and bitmaps.** Arrow Java keeps every buffer of a vector, the validity bitmap
included, in an off-heap `ArrowBuf` from a `BufferAllocator` (direct memory, reference counted
and accounted by the allocator); a `BitVector` and a validity buffer are bytes in native memory,
not Java arrays. This engine already does the same for vectors: validity lives in the vector's
`MemorySegment`, read and written by the `Validity` word helpers. The semi mask is the exception:
a heap `long[]`, reserved against the governor but allocated by the JVM. Nothing prevents an
off-heap semi mask; the open questions are lifetime (per execution or per prepared statement),
zeroing cost, and keeping the mask's word loops as fast on a `MemorySegment` as on `long[]`.

## Decisions

### D1. Inventory first

Allocation profile of all 30 LDBC queries at SF0.1 and SF1, 1 and 4 workers; per site: bytes per
execution, objects per execution, and which of plan size, worker count, data size it scales with.
Every data-sized site is a defect; every per-execution site is a candidate for reuse.

### D2. Semi masks off the heap

A semi mask is a region-leased `MemorySegment` bitmap with the `Validity` word helpers; a mask
that every execution overwrites is not zero-filled twice. Measured against the heap mask in a
focused JMH case (mask set, merge, scan) before the change keeps it.

### D3. Budget

The execution allocation-budget test gains a per-execution heap bound measured with
`ThreadMXBean` over caller and worker threads, the same at SF0.1 and SF1 for the same plan.

### D4. Gate (at most 60 minutes)

Accept: heap bytes per execution down by at least half on the median query; no query slower
beyond the noise rule; one-worker cells with two forks.
