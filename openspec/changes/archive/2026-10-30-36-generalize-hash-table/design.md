# Design

## Context

See `proposal.md` (Why). The current state this design starts from:

- `processor/JoinHashTable` is the only hash table. Each worker appends into one partition: a list
  of chunks of `2^joinChunkShift` (default 14) rows. A chunk is a raw control segment, holding key
  table IDs and offsets, the hash, an `int` chain link, and list references, plus a `RowBuffer` of
  flat payload columns. Finalize concatenates every worker's chunks and builds one probe structure.
  That structure is either a direct-address `int` array (single key, one table, dense offsets,
  unique) or a chained directory of `long` words: head row plus one in bits 0–31 and a 16-bit tag
  filter in bits 48–63, indexed by `hash >>> 60`. Row IDs are `int`, so `MAX_ROWS = 2^31 − 2`.
- Hashing is split. `HashJoinBuild` hashes unflat keys through
  `function.hash.VectorHashFunctions` and flat keys through `JoinHashTable.idHash`, and the probe
  does the same. The two formulas agree today only because they were typed out twice (change 25,
  REF-02). `VectorHashFunctions` covers `BOOL`, `INT64`, `INT32`, `STRING`, and `INTERNAL_ID`.
  `VectorKeyEquality` covers the same set.
- Execution can hold `BOOL`, `INT8`–`INT64`, `UINT8`–`UINT64`, `FLOAT`, `DOUBLE`, `STRING`, and
  `INTERNAL_ID` (`VectorLayout.forPhysicalType`). Vectors store Booleans bit-packed. `RowBuffer`
  stores them one byte per row, and Arrow export packs them.
- Memory goes through the query `MemoryGovernor`, which draws from the database `MemoryManager`
  `EXECUTION` pool (change 31). `ScratchBuffers.allocate` returns zeroed memory.
- `ExecutionOptions` already carries test- and measurement-only join constants (`joinChunkShift`,
  `directJoinDensity`, `directJoinEnabled`, `vectorIdHash`).

The required behavior is in `specs/processor/hash-table/spec.md` and the
`specs/processor/id-hash-join/spec.md` delta.

## Goals / Non-Goals

**Goals:**

- One `processor` hash-table core that the join uses now and that changes 43, 44, and 48–51
  extend without changing its layout.
- One scalar definition of the key hash and of key equality per physical type, reused by the
  vector kernels.
- Join results, SIP, profile counters, and the mapped join surface unchanged.

**Non-Goals:**

- Insert-or-find (upsert) during the build, per-worker pre-aggregation directories, and aggregate
  state semantics: these belong to change 43. This change only reserves zeroed state bytes per
  entry.
- Parallel finalize across partitions. Finalize stays on the coordinating thread, as today.
- Spill files and the spill protocol (48–51). This change only guarantees that a partition is
  self-contained, Arrow-shaped, and releasable on its own.
- The string `EQUALS` duplication between `ScalarFunctions` and `StringKernels` (the remaining
  part of REF-02). It is not on the hash-table path.
- New key types beyond what execution can hold.

## Decisions

### D1. One key hash and one key equality in `function.hash`

Add `function.hash.KeyHash` with one public static scalar method per native overload:
`murmur64`, `ofBool`, `ofSigned(long)`, `ofUnsigned(long)`, `ofDouble`, `ofFloat`,
`ofInternalId(tableId, offset)`, `ofString` (delegates to `StringKernels.hash`), `combine`, and
`NULL` (from `NativeFormat.HASH_NULL`). `VectorHashFunctions` loops call these methods, and C2
inlines them. `JoinHashTable.idHash/combine` are removed. `VectorHashFunctions.computeHash` and
`combineHash` gain the missing physical types (`INT8`, `INT16`, `UINT*`, `FLOAT`, `DOUBLE`) as
plain scalar loops. The vector internal-ID path is unchanged.

Add `function.hash.KeyEquality` the same way, one scalar method per type: floating point by `==`,
strings through `StringKernels.equals`, internal IDs by both fields. `VectorKeyEquality` gains the
same types and calls it.

- *Alternative:* keep the formulas private to each kernel and add only a cross-check test.
  Rejected, because REF-02 exists precisely because two copies can drift.
- *Native facts:* `Hash::operation(double)` maps `±0` to `murmurhash64(0)` and otherwise hashes the
  raw bits. `float` hashes its 32 raw bits zero-extended. Signed integers widen by sign extension,
  as the C++ implicit `uint64_t` conversion does. `Equals` is C++ `==`. The tests pin hand-checked
  values derived from `hash_functions.h`, plus the existing native hash records. No new native
  capture is needed.

### D2. Callers hash, the table stores hashes

The table's append and lookup take precomputed 64-bit hashes. The build hashes unflat keys once
per batch through `VectorHashFunctions` into its reusable hash vector, and hashes flat keys once
through `KeyHash`, as today. This keeps one dispatch per batch, and it gives tests a natural seam:
a forced hash is just a constant hash vector. No production hash override is needed.

### D3. Hash-bit allocation

```
bit 63..60  tag filter (one of 16 bits in the directory word)    -- unchanged
bit 59..52  partition (low `joinPartitionBits` of this field)
bit 51..0   directory slot within the partition (slotMask)
```

The partition is `(hash >>> 52) & ((1 << joinPartitionBits) − 1)`. A new `ExecutionOptions`
constant, `joinPartitionBits`, takes values in `[0, 8]` and defaults to `4` (16 partitions).
Tests set it to `0` for the single-partition differential. A partition's slot count is at most
`2^49` (D4), so slot bits never reach bit 52.

- *Alternative:* take the partition from the low bits and the slot from the high bits. Rejected,
  because the existing slot and tag code would have to change, and the low bits are the slot bits
  native also uses.

### D4. Layout: worker partitions → chunks → entries; 64-bit references

`HashTable` is the `OperatorSharedState`. Each worker opens `HashTable.WorkerPartitions` in its
own `SINK` scope: an array of `2^joinPartitionBits` lazily created chunk lists. A partition with
no entry has no chunk and holds zero bytes.

A chunk is a struct-of-arrays group with a fixed capacity:

- key columns and flat payload columns: a `RowBuffer` each, in the Arrow execution layout, with
  bit-packed Booleans (D7);
- an entry region of little-endian arrays: `hash int64[]`, `next int64[]` (chain link, reference
  plus one), the `start int64[]` and `count int32[]` of each list group, and `stateBytes` per
  entry.

Chunk capacity starts at 256 rows and doubles per new chunk, up to
`min(2^joinChunkShift, 2^20)` rows. A tiny build therefore does not pay for 16 partitions ×
workers × 16 384 rows.

A **reference** within a merged partition is `chunkIndex << joinChunkShift | localRow`. It is a
`long`, and chunks may be smaller than `2^joinChunkShift`, so references can be sparse. Directory
words keep `reference + 1` in bits 0–47 and the tag in bits 48–63. A partition therefore holds at
most `2^(48 − joinChunkShift)` chunks. Finalize fails with `JOIN_ROW_LIMIT` before allocating a
directory when a partition would need more chunks, or when the test row limit is exceeded. The
`joinChunkShift` range widens from `[1, 20]` to `[8, 46]`, which gives the spec's two test
geometries:

- shift 31: the second chunk's references exceed `2^31`;
- shift 46: four chunks at most, so a few thousand rows exceed the reference space.

`MAX_ROWS` and every `int` row ID are removed.

- *Alternative:* fixed-size chunks addressed by a dense global `int` row number. Rejected, because
  it keeps the 2^31 cap the proposal removes.
- *Alternative:* `chunk << 32 | local` with independent widths. Rejected, because one shift keeps
  decoding at one shift and one mask, as today, and gives the test geometries for free.

### D5. Merge per partition; directory per partition; direct variant global

Finalize builds `HashTable.Partition p` by concatenating partition `p`'s chunk lists of every
worker in worker order. Nothing is copied: the merged partition takes over the chunk owners,
whose scopes remain the worker `SINK` scopes, closed at table close. Each non-empty partition
gets its own chained directory of `nextPowerOfTwo(2 · rows_p)` `long` slots, built with the same
last-in-first-out push and tag filter as today. The verified unique-key check (`uniqueKeys`) runs
per partition while the directory is built, which is sound because equal keys share a partition.

The **direct** variant stays a whole-table structure. Workers track facts per partition while
appending: first-key table ID, mixed-table flag, and min and max offset. Finalize chooses DIRECT
only for exactly one `INTERNAL_ID` key, with `directJoinEnabled`, one table, and range ≤
`directJoinDensity · rows`, and only when the fill finds no duplicate. Its entries are `long`:
`partition << 48 | (reference + 1)`, with zero meaning absent. When DIRECT is chosen, no chained
directory is built.

Lookup is `long first(long hash)` and `long next(long entry)`, which return an entry handle or
`-1`. The handle is `partition << 48 | reference`, so probe code passes one `long`, and `-1` is
the explicit no-match outcome that left, mark, and count probes need later. Accessors (`hash`,
key and payload column chunk plus local row, list reference, state address) take the handle.

- *Alternative:* one global directory over all partitions. Rejected, because a partition could
  no longer be released or spilled without rebuilding the directory.
- *Trade-off:* direct entries grow from 4 to 8 bytes. See Risks.

### D6. List payload groups belong to the receiving partitions

A list group, an unflat non-key build group, is stored once per batch and referenced by
`(start, count)` from its tuples. With partitioning, the group is appended to the list store of
every worker partition that receives at least one tuple of the batch. A flat key sends the whole
batch to one partition, so there is exactly one copy, as today. An unflat key with list groups
makes at most `min(partitions, tuples)` copies, counted as `RESULT` copies like every list append.
A partition is then self-contained for release and spill.

- *Alternative:* keep one list store per worker, shared by its partitions. Rejected, because a
  spilled or released partition would dangle into another partition's memory.

### D7. Bit-packed Boolean columns in table `RowBuffer`s

`RowBuffer` gains a packed-Boolean column kind, used only by hash-table chunks. The result
collector keeps one byte per Boolean, so the arrow-export spec's single counted Boolean copy is
untouched. `copyRows` from a packed column into a vector is a bit copy.

### D8. Null-key mode

The `HashTable` constructor takes `NullKeys.SKIP` or `NullKeys.EQUAL`; this is not a contract
enum. With `SKIP`, used by the join, a tuple with a null key column is never appended, which is
today's build behavior, and a null probe key is answered with no match before any lookup. With
`EQUAL`, the null hash is combined like any key hash, nulls are stored with their validity bit,
and equality treats two nulls as equal. Change 43 consumes `EQUAL`. This change covers it with
unit tests only.

### D9. Join on the core

`JoinHashTable` is deleted. `HashJoinBuild.createSharedState` constructs a `HashTable` with
`NullKeys.SKIP`, the key physical types, payload and list layouts, `stateBytes = 0`, `uniqueKeys`,
and `rowLimit`. The build's append loop keeps its shape: per batch it selects tuples, hashes,
and appends. The probe keeps both paths. The unflat path gathers candidates and compares them
through `VectorKeyEquality`. The flat path walks the chain and compares through `KeyEquality`.
Both now use `long` entry handles. Profile metrics (`JOIN_TABLE_BYTES`, variant name, build rows,
matches, flattened rows) keep their meaning. `JOIN_TABLE_BYTES` sums every partition.
`PhysicalMapper` is unchanged: the key restriction leaves the table, but the supported join
surface does not change.

### D10. Partition release

`HashTable.releasePartition(p)` closes partition `p`'s chunk leases and owners and its directory,
once. A later lookup that lands in `p` fails with an `IllegalStateException`; that is a
programming error, because only spill code (48–51) will release early. `close()` skips
partitions that are already released. Today only tests call `releasePartition`.

### D11. Contracts and support metadata

- `ProcessorContracts.HASH_JOIN`: the scope text drops "ID-keyed" storage wording and names
  partitioned build and 64-bit references. The mapped surface (INNER, node internal-ID keys) is
  unchanged.
- A new `ProcessorContracts.HASH_TABLE` entry (IMPLEMENTED, `EXECUTION_GLOBAL` and
  `WORKER_LOCAL`, diagnostic `LBJ-processor-hash-table`). It follows the `CollectedTable`
  precedent, and its diagnostic names an unsupported key type at construction.
- `ExecutionOptions` gains `joinPartitionBits`, and the `joinChunkShift` range changes; the
  support text for options is updated.
- `support-matrix.json` and `build-manifest.json` are regenerated. No human-owned contract file
  changes. `QueryExecutionException.JOIN_ROW_LIMIT` keeps its ID, and its message names the
  reference space.

### D12. Evidence

- Allocation-budget tests with `ThreadMXBean` for table append and lookup, for fixed-width,
  string, and ID keys, and for the join build (flat key, unflat key, list groups). The join probe
  test already exists and is kept.
- JMH: `main` `HashJoinBenchmark` (query 9, direct or chained, SIP on or off) with the change-27
  `smoke` preset and the GC profiler. It runs once on the unmodified tree, before any code
  change, and once at the end. Both results go to `measurements.md` in this change directory. A
  slowdown above run-to-run noise, or more B/op, is investigated and explained there.

## Risks / Trade-offs

- [Direct entries double to 8 bytes, and chain links go from 4 to 8 bytes per entry] → For
  query 9 the build is small, so the bytes are negligible. The JMH smoke run checks time. If a
  measurable regression appears, add an `int` direct flavor, chosen at finalize when every handle
  fits in 31 bits. That is a per-build decision from exact facts, recorded in `measurements.md`.
- [16 partitions multiply per-chunk fixed costs for tiny builds] → Chunks are created lazily and
  start at 256 rows, and string byte stores in table chunks start proportional to chunk capacity,
  not at the result-collector default of 16 KiB.
- [Unflat key with list groups copies a list into several partitions] → This shape does not occur
  in the benchmark plans. The copies are bounded by the partition count and counted as `RESULT`.
  The build allocation test covers the shape.
- [Hash bits 52–59 are less mixed for some key type] → `murmurhash64` mixes all 64 bits. The
  skewed-partition test shows that results do not depend on the spread.
- [Changing the probe's row type from `int` to `long` touches the hot loop] → The probe allocation
  test and the HashJoin JMH smoke run cover it. The loop shape (counted loop, one dispatch per
  batch) is unchanged.
- [`releasePartition` has no production caller until change 48] → It is kept because the proposal
  requires independent release for spill. It is unit-tested, not speculative surface.

## Open Questions

- The exact first-chunk capacity (256 rows) and the string-byte start size may be tuned from the
  JMH smoke result without changing specs or tasks.
