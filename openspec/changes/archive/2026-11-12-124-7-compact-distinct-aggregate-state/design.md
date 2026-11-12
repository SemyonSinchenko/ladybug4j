# Design

## Context

The hash aggregate (changes 36, 43, 44) stores every worker's entries in per-partition chunks of a
`HashTable` (`processor/HashTable.java`). A chunk is one buffer group: an entry region (hash
`int64[]`, chain link `int64[]`, list references, the aggregate state), followed by the key and
payload column buffers. Chunks start at 256 rows and double up to `2^joinChunkShift` rows, 16,384
by default. When a worker's insert-or-find directory is full at its maximum (65,536 slots, so
32,768 entries per run), the worker resets the directory and *seals* every partition. The next
entry of each partition then opens a new chunk. Finalize publishes the chunks as runs and merges
nothing. The result source merges one partition at a time, through a directory of its own.
Change 43's D5 and the main-spec requirement "Merge one partition at a time" fix this behavior.

A `DISTINCT` aggregate's table is keyed by the group keys plus the argument. It carries the group
hash as one 8-byte payload column. A keys-only distinct uses the main table, which has no payload.

## Measurements (task 1.1)

Scope: one local run per shape, laptop, temporal `small` (`.build-cache/datasets/temporal-small`,
seed 20261101), default execution options, interpreted codegen. The counters are byte counts, not
timings, so the laptop's CPU throttling does not affect them. Both worker counts give the same
picture.

The single-INT64 distinct uses
`MATCH (a:Account)-[:Transfer]->(:Account)-[:Transfer]->(b:Account)` over
`a.id * 1000000 + b.id`. This gives 8,834,705 distinct values rather than 10 M, because `UNWIND`
is unsupported and this is the largest INT64 distinct the temporal data offers. The shape was run
both as `count(DISTINCT …)` (a simple aggregate's `DISTINCT` table) and as `WITH DISTINCT …`
(a keys-only hash aggregate). The two give equal components.

The profile's distinct state that this change adds (D4) splits the resident bytes of the distinct
state at finalize. The table below divides each component by the *distinct* entries, so
duplicates left by resets count against every component.

| Component, bytes per distinct entry | `b02`, 1 worker | `b02`, 4 workers | INT64, 1 worker | INT64, 4 workers |
|---|---:|---:|---:|---:|
| Keys (values and validity) | 32.4 | 32.4 | 8.7 | 8.7 |
| Payload (group hash) | 8.1 | 8.1 | 0 | 0 |
| Hash | 8.0 | 8.0 | 8.5 | 8.5 |
| Chain link | 8.0 | 8.0 | 8.5 | 8.5 |
| Growth slack (unused chunk rows) | 56.5 | 57.5 | 25.8 | 26.1 |
| Allocator rounding (to a power of two) | 15.0 | 15.1 | 16.8 | 16.9 |
| **Resident total** | **128.1** | **129.1** | **68.3** | **68.7** |
| Worker directory peak (released at combine) | 0.1 | 0.4 | 0.1 | 0.5 |
| Stored entries | 9,816,804 | 9,816,728 | 9,426,841 | 9,423,467 |
| Duplicates across runs and workers | 534 (0.01 %) | 458 (0.005 %) | 592,136 (6.3 %) | 588,762 (6.2 %) |
| Distinct entries | 9,816,270 | 9,816,270 | 8,834,705 | 8,834,705 |
| Directory resets of the distinct table | about 300 (derived: stored / 32,768) | about 300 (derived) | 287 | 286 |

`b02`'s results were 296 at both worker counts.

Attribution:

- **Growth slack dominates: 44 % of `b02`'s bytes.** Each run puts about 2,048 entries
  (32,768 / 16 partitions) into each partition, so every reset leaves a partly filled last chunk
  behind. A chunk opened after a seal keeps the sealed chunk's capacity, or doubles it when that
  chunk was full. Capacities therefore settle at 2,048 or 4,096 rows for about 2,048 entries per
  run, which is about 50 % fill. More workers do not change this, since the runs are per worker.
- **Allocator rounding is 12 % (`b02`) and 25 % (INT64).** A chunk's buffer group is one
  allocation, and Arrow rounds allocations below 16 MiB up to a power of two. For example,
  4,096 rows of `b02`'s about 57-byte entries request about 233 KB, and the allocator gives
  256 KiB.
- **The chain link is unused.** Aggregate tables finalize to runs (`finalizeRuns`), and no
  chained directory is ever built over them. The result source's merge uses its own directory,
  so the 8-byte link per entry is dead weight in every aggregate table.
- **Duplicates are not the cause.** They are 0.01 % for `b02`, whose distinct key contains the
  group keys. For the INT64 shape they are 6.3 %, which costs about 1.1 bytes per distinct entry
  at the projected entry size below.
- **Keys, payload, and hash are at their physical widths.** They need no change.

## Goals / Non-Goals

**Goals:**

- Remove the growth slack that seals cause, the allocator rounding, and the unused link from
  aggregate tables.
- Keep the Arrow-shaped column layout. Keep bounded pre-aggregation with its resets. Keep the
  scan-time merge of one partition at a time, which the main spec requires, and the join's
  chained tables unchanged.

**Non-Goals:**

- Compacting or deduplicating the state at finalize. "Merge one partition at a time" requires
  that finalizing the sink merges no entries.
- Spilling (change 139). Narrower key encodings, such as packing an `INTERNAL_ID` into 8 bytes.

## Decisions

The maintainer accepted D1–D3, the bound, and the rewording of the spec delta on 2026-11-12.

### D1. A reset seals by position, not by chunk

A reset no longer forces the partition's next entry into a new chunk. Appending continues in the
partition's last chunk, and a run becomes the range of entries between two resets. The only
readers of run boundaries were `HashTable`'s own `finalizeRuns` and its tests. The result source's
merge walks every chunk of a partition through its own directory and never reads runs. The run
list (`runCount`, `runStart`, `chunkRun`) is therefore dropped. With this decision, only the last chunk of each worker partition carries slack,
which is at most half of one chunk of up to 16,384 rows.

Alternative: size each chunk opened after a seal to the expected run size per partition. This was
rejected. Partitions differ in fill, so slack stays, and the sizing logic gets more complicated.

### D2. Chunk capacities fill the allocator's power of two

`HashTable.nextChunkCapacity` requests twice the previous capacity, 256 rows first, at most the
`min(2^joinChunkShift, 2^20)` row bound. It then gives the chunk the most rows whose buffer group
fits the size the allocator rounds that request to. At the row bound, a request that would round
up fills the next smaller power of two instead. Without this step, `b02`'s 16,384-row chunk
(about 795 KB) would round up to 1 MiB in steady state. Steady-state chunks hold, for example,
about 10,800 rows of `b02`'s 48.5-byte entries in 512 KiB. References stay
`chunkIndex << joinChunkShift | localRow`, because a capacity below the bound still fits the local
row bits. This applies to every hash table, joins included. Join chunks gain the same rounding
savings, and their references are unchanged.

### D3. Aggregate tables carry no chain link

`HashTable` gets a construction-time choice between a chained table (joins: hash plus link) and
a runs table (aggregates, distinct: hash only). A runs table's entry region omits the link array.
`finalizeState` (chained) and `finalizeRuns` (runs) each reject the other kind. The worker
directory's growth reads only the stored hash, so it is unaffected.

The capacity search runs when a chunk opens, never per entry. Every worker partition grows
through the same capacities, so each table remembers them (`previous → next`). The search starts
from a proportional estimate and needs a few probes per step. Each probe sizes the chunk through
`chunkGroupBytes`. That method fills reused member-size arrays through an overload of
`RowBuffer.chunkBufferBytes`, the pinned dispatch site, and allocates nothing for columns that are
not nested. Without this, the search's arrays added about 4 KB to each warm execution of
`ExecutionAllocationBudgetTest`'s queries. With it, the warm parameterized two-hop query
allocates 175.7 KB per execution (HEAD 174.5 KB, budget 180 KB), and the short query 136.5 KB
(HEAD 135.2 KB).

Tests that pinned chunk counts or boundaries (256, 512, 1024 rows) now derive them from
`nextChunkCapacity` through `HashTableFixture.rowsOpeningChunk` and `chunksHolding`, and the join
allocation tests get theirs from a table their build creates.

### D4. Profile counters

The sink records its distinct state once, when it finalizes, as `QueryProfile.DistinctState`. The
record holds entries, key, payload, hash, link, value, slack, and rounding bytes, plus the summed
worker-directory peak. The distinct state is the `DISTINCT` tables of a grouped or simple
aggregate, or the main table of a keys-only distinct. A grouped aggregate without `DISTINCT`
records none. The result source's merge adds `AGGREGATE_DISTINCT_DUPLICATES`, the one new
per-operator metric. `QueryProfile.distinctStateBytesPerEntry` derives resident bytes over
`entries − duplicates`. The rendered profile prints the record and the derived value as
`distinct_state=[… bytes_per_entry=…]`.

The record replaces a first version that added ten per-operator metrics. Every worker's profile
and the query profile hold a `long` per metric and operator, so those ten metrics cost about 5 KB
per execution of an 11-operator plan, aggregate or not. That pushed the warm parameterized query
of `ExecutionAllocationBudgetTest` from 174.5 KB to 178–183 KB, against a budget of 180 KB. The
profile allocates the record array lazily, only for a plan with an aggregate sink.

### Projection

With D1–D3, `b02`'s resident bytes per distinct entry become about 32.4 + 8.1 + 8.0 = 48.5, plus a
few bytes of last-chunk slack, so about 50 instead of 128. The provisional bound is 80. The INT64
shape becomes about 8.7 + 8.5 = 17.2, plus slack, so about 18 to 19 instead of 68. Its bound is
2 × 8 + 16 = 32. `b02` at `medium` would then need about 0.4 × its current 14 GB for the distinct
table; task 3.1 measured 0.40. The main table, which holds the groups and their `COUNT` state, is not part of the bound.

## Results (task 2.1)

The same runs as the measurements, after D1–D3:

| Bytes per distinct entry | `b02`, 1 worker | `b02`, 4 workers | INT64, 1 worker | INT64, 4 workers |
|---|---:|---:|---:|---:|
| Keys | 32.4 | 32.4 | 8.7 | 8.7 |
| Payload | 8.1 | 8.1 | 0 | 0 |
| Hash | 8.0 | 8.0 | 8.5 | 8.5 |
| Chain link | 0 | 0 | 0 | 0 |
| Growth slack | 0.3 | 1.8 | 0.3 | 0.8 |
| Allocator rounding | 0.0 | 0.0 | 0.0 | 0.0 |
| **Resident total (`bytes_per_entry` of `distinct_state`)** | **48.8** | **50.3** | **17.6** | **18.0** |
| Before (measurements above) | 128.1 | 129.1 | 68.3 | 68.7 |
| Bound | 80 | 80 | 32 | 32 |

For `b02` with 4 workers, `aggregate_state_bytes` fell from 1.40 GB to 0.54 GB, and the sink
pipeline's memory high-water from 1.42 GB to 0.64 GB. Results are unchanged: 296 for `b02` and
8,834,705 for the INT64 shape.

`DistinctStateBytesTest` pins the spec scenarios. It runs 1,000,000 seeded 32-byte combinations,
each twice, with 1 worker, and again with 4 workers and a 16,384-slot directory that resets at
least 10 times. The worker, partition, and reset sweeps of `AggregateOperatorTest` and
`DistinctOperatorTest` pass unchanged.

## Verification on temporal `medium` (task 3.1)

One run on AWS instance B (`c7i.4xlarge`), 4 threads on 4 CPUs, interpreted codegen, default
memory options, through the benchmark runner (`--forks 1 --runs 1`). A second profiled run gave the
aggregate counters. The native result comes from change 124.5's capture on the same dataset.

| Fact | Before (change 124.5, unlimited run) | After | Native |
|---|---:|---:|---:|
| Result checksum | `e01d97a27c83767e` | `e01d97a27c83767e` | `e01d97a27c83767e` |
| `EXECUTION` pool high-water | 14.74 GB | 5.90 GB | — |
| Native bytes reserved | 14.85 GB | 6.00 GB | — |
| Peak RSS | 15.52 GB | 6.63 GB | 6.51 GB |
| Sink pipeline memory high-water | — | 5.29 GB | — |
| `aggregate_state_bytes` | — | 5.14 GB | — |
| `bytes_per_entry` of `distinct_state` | — | 48.7 | — |
| Distinct entries stored, duplicates | — | 98,311,471, 4,238 | — |

The aggregate's high-water is still above 4 GiB. The distinct table holds 98 M entries, each a 32-byte
key, an 8-byte group-hash payload, and an 8-byte entry hash, and nothing more, so a lower figure needs spilling (change
139) or narrower key encodings, which are out of scope.

## Risks / Trade-offs

- [The draft delta's sentence "Worker pre-aggregation resets SHALL NOT leave duplicate entries
  resident after the merge" could not hold.] Finalize must not merge, and the result source
  releases a partition only after emitting it. → Reworded with the maintainer: the bound is taken
  over the state at finalize and divided by the distinct entries, so duplicates count against it.
- [D2 changes join chunk capacities, which some join tests may pin.] → Those tests now derive
  their counts from `nextChunkCapacity`. Reference arithmetic is unchanged.
- [D1 changes what `finalizeRuns` publishes.] → `HashTableFindOrAppendTest` now asserts that a
  reset keeps appending into the same chunk. The worker, partition, and reset sweeps are unchanged.
- [Duplicates count against the bound.] An input whose keys repeat far apart, across runs or
  workers, can store a key once per run and worker, which can exceed the bound. `b02` has 0.005 %
  duplicates, and the INT64 shape 6.3 %. Removing the duplicates would need a merge at finalize,
  which "Merge one partition at a time" forbids.
