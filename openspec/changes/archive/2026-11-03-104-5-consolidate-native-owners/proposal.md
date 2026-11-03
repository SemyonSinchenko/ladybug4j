# Proposal

Depends on: 104-3-pool-per-execution-native-buffers.

## Why

Every `MemoryOwner` opens one `Arena.ofShared()` in the default lifetime mode, and closes it at
physical release. Closing a shared arena runs a JVM-wide thread handshake (`CloseScopedMemory`) of
3–4 µs. JFR's execution sampler does not see it, which is why the planning of change 104.3 put it
below 1 %. Change 104.3 measured it with the JVM handshake log (design, "Session report"): q03
creates 32 owners per execution and q08 creates 219. The handshakes are about a fifth of the wall
time of both queries (laptop, 1 thread, logging on; proportions only).

Most of these owners hold small buffers that are allocated together and released together:
- q08: 132 of 219 owners are the fixed-size column buffers of hash-table chunks (validity, values,
  internal-ID table and offset arrays), 32 B to 2 KiB each, next to the chunk's own entry region.
- q03: 24 of 32 owners are the value, offset, and validity buffers of the vectors that operator
  local states create, two or three owners per vector.

The 104.3 gate rejected the alternative of global-scope segments without per-owner arenas. A
stale segment would then read freed or reused memory, or crash the JVM, instead of failing
deterministically. This change keeps the per-owner arena and its guarantee, and creates fewer
owners.

## What Changes

- **Grouped buffers.** Buffers that are allocated together and released together share one
  owner. Each member is a bounded slice of the owner's allocation. The owner model is unchanged:
  one owner, independently retainable leases, a segment scope that closes before the bytes are
  freed. After the group's physical release, a saved segment of any member fails as it does today.
- **Hash-table chunks: one owner per chunk.** The key, payload, and list-reference columns of a
  hash-table chunk start at the chunk's fixed row capacity and never grow, so their buffers are
  carved from the chunk's entry region. String bytes and list stores keep their own growable
  owners.
- **Vectors: grouped where rounding costs nothing.** The allocator rounds every allocation to a
  power of two, so buffers share an owner only when the rounded group is at most a small allowance
  larger than the members rounded one by one: the table-ID and offset arrays of an internal-ID
  vector, the buffers of small vectors, and the validity bitmaps of the vectors a local state
  creates together. Value buffers are never grouped across vectors, and a buffer that outgrows its
  slice, such as UTF-8 data, moves to an owner of its own.
- **Small per-state buffers.** Single-position selection buffers (4 B) and other tiny per-state
  native buffers are carved from a group of the state that holds them. Page-pin staging is shared
  per worker if the measurement confirms that no two scans of one worker hold it at once.
- **Budget.** A warm execution creates at most a documented number of owners per operator,
  counted by arena creations, and an allocation-budget test checks it.

## Non-goals

- Global-scope or other unscoped segments, and any change to the lifetime modes. A stale segment
  access keeps failing deterministically in both modes.
- Reusing buffers across executions; change 104.3 dropped its pool.
- Fewer zero or validity fills.
- Growable state (string bytes, list stores, result collector buffers, decode scratch); it keeps
  one owner per buffer, so growth frees the replaced buffer at once.
- Merged hash-table partition directories (16 per q08 execution). "Partitions are released
  independently" requires each partition's bytes to return at release, so they are not grouped
  across partitions. Design, "Open questions", keeps them for a later change.

## Capabilities

### Modified Capabilities
- `common/vector-memory`: a new requirement for grouped buffers under one owner: bounded member
  slices, release and publication of the whole group, and growth out of the group.
- `processor/hash-table`: a new requirement that a chunk's fixed-size columns, hashes, chain
  links, and state slots share the chunk's one owner. "Arrow-compatible entry layout" and
  "Partitions are released independently" are unchanged.
- `processor/pipeline-runtime`: "Per-execution allocation of a prepared statement" gains an owner
  budget scenario.

## Impact

- `common`: grouped allocation in the memory layer, `ValueVector` and `SelectionVector` buffers
  as slices of a group, and Arrow publication of a member slice through
  `PublicationRetain.exportView`.
- `processor`: `RowBuffer` over a borrowed fixed region for hash-table chunks,
  `HashTable$WorkerPartitions` chunk layout, and the local states that create their vectors
  together (`VectorLayouts.install` callers).
- `storage`: page-pin staging, if it is shared per worker.
- Tests: owner, lease, lifetime, export, hash-table, and allocation-budget tests.
- Gate: `LdbcExecutionBenchmark`, with arena creations per execution as the primary local number.
  The AWS session also judges change 104.3 (design D6).

No support-matrix entry changes status.
