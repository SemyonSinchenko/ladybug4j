# Design

## Context

See `proposal.md` for motivation. This document records the join-table decisions (hash function, table variants, memory layout, probe loop shape, the codegen boundary) and, from D10 on, the probe output shapes, semi masks, pipeline dependencies, and diagnostics. Every cited native fact is located in `fixtures/native-v47/pipeline/pipeline-fixture-manifest.json` `nativeFacts`.

**Current Ladybug4j state (stages 01–19):**
- `:processor` has located placeholders `HashJoin` and `SemiMasker`. The mapper rejects both with their stable `ProcessorContracts` diagnostics before a snapshot, buffer, or task exists.
- `:function` already has the native hash and equality inputs (stage 18):
  - `function.hash.VectorHashFunctions` provides `computeHash` and `combineHash`, with one dispatch per batch on key type and selection form. It writes into a caller-owned non-nullable `fixedWidth(8)` view.
  - `function.hash.VectorKeyEquality.equalsAt` compares `(leftPositions[i], rightPositions[i])` pairs given as little-endian int32 position segments, writing one Boolean per pair. It was designed for a probe's reusable gather scratch.
  - `function.string.StringKernels` has `murmurHash64`, `combineHashScalar`, and `NULL_HASH`.
- `storage.RebuiltHashIndex` shows the local precedent: a primitive SoA open-addressing table with no boxed keys and governor-accounted allocations. There is no third-party collections dependency in `gradle/libs.versions.toml`.
- The Vector API is used only in `:spike` tests. Stage 21 owns generated SIMD stages.

**Native facts at `v0.21.1`:**
- **Hash** (`src/include/function/hash/hash_functions.h`, `src/function/vector_hash_functions.cpp`):
  - The mixer is `murmurhash64`: `x ^= x >> 32; x *= 0xd6e8feb86659fd93; x ^= x >> 32; x *= 0xd6e8feb86659fd93; x ^= x >> 32`.
  - An internal ID hashes as `mm(offset) ^ mm(tableID)`.
  - Keys combine left to right as `combineHashScalar(a, b) = a × 0xbf58476d1ce4e5b9 ^ b`.
- **Join table** (`src/processor/operator/hash_join/join_hash_table.cpp`, `src/include/processor/result/base_hash_table.h`):
  - Tuples are appended row-wise to a `FactorizedTable`: keys, payloads, the hash, and a prev pointer.
  - The slot directory has `nextPowerOfTwo(2 × numTuples)` pointer slots, indexed by `hash % maxNumHashSlots`.
  - `insertEntry` pushes each tuple onto its slot's chain (LIFO). The prev pointer links to the previous head.
  - Null keys are discarded before append and before probe.
- **Build** (`hash_join_build.cpp`): each worker fills a local table. `mergeLocalHashTable` merges it into the shared table under a mutex. `finalizeInternal` then runs `allocateHashSlots` and `buildHashSlots` once, single-threaded, after all tuples are known. There is no incremental rehash.
- **Probe**:
  - A flat key walks the whole chain, collecting every match up to `DEFAULT_VECTOR_CAPACITY` per call, and emits one matched build tuple per output batch (`numTuplesToRead = 1`).
  - An unflat key stops at the first match per probe position (`matchUnFlatKey`) and refines the key group's selection to the matched positions. This relies on the native schema rule that an unflat probe key implies a unique build side.
  - Batches without a match are skipped; the probe saves and restores the key group's selection around each child pull.
- **Flatten rule and schema** (`logical_hash_join.cpp`, `sink_util.cpp`, `map_hash_join.cpp`): probe keys are flattened for several keys or a build side that is not a node-table scan chain. On the build side every key group but one is flattened. Build key-group expressions merge into the probe key group; other build payloads form new groups: flat payloads one group (single-state when unflat payload groups exist), each unflat build group its own group. Keys and flat payloads are flat table columns; an unflat payload group is one list (`overflow_value_t`) per build tuple. The build appends every tuple `multiplicity` times.
- **Semi masks** (`semi_masker.cpp`, `map_semi_masker.cpp`, `node_group.cpp`, `scan_table.cpp`): one local mask per worker and node table, merged by union at the masker's finalize. The masker marks the offset of every selected key and passes its input through. A node scan pre-checks each chunk range against the mask before column I/O, then intersects; an extend filters neighbours after each scan batch and skips batches left empty.
- **SIP dependencies** (`map_hash_join.cpp`, `map_acc_hash_join.cpp`, `processor.cpp`): the side receiving masks is mapped first so the masker can find its targets. The build sink is the probe's second child and is scheduled before the probe chain (right to left). For probe-to-build SIP the probe side's accumulate collector moves to the join as a third child and is scheduled first.

## Goals / Non-Goals

**Goals:**
- An ID-keyed join table whose live heap object count grows with plan size, worker count, and chunk count, never with build rows.
- Every data-sized buffer off-heap and accounted by the memory governor, so a memory-limit failure is deterministic.
- Native join semantics: duplicate keys, multi-key cycle closure, null-key discard, and native flattening.
- A probe loop shape that stage 21 can feed with generated hashes without touching table mutation.

**Non-Goals:**
- Non-ID keys, left/mark/count joins, and spilling (see `proposal.md`).
- Bit-identical native slot placement or output order (D1, D9).
- Any Vector API code in this stage (D8).
- A general-purpose reusable hash map. The table serves this join only. Stage 22 may extract shared parts once a second consumer exists.

## Decisions

### D1. Hash function: the native hash, through `VectorHashFunctions`

The build and probe hash every key with the native mixer: `mm(offset) ^ mm(tableId)` per ID key, combined left to right for multi-key joins. Data-sized key columns go through the existing `VectorHashFunctions.computeHash`/`combineHash`: the build's unflat key column per batch, into a reused per-worker hash vector, and the unflat probe key (D6). A flat key holds one value per batch, so the build hashes it once with the same scalar mixer (`JoinHashTable.idHash`) and combines it into every tuple of the batch; the flat-key probe hashes its one tuple the same way (D11).

The hash value is not a compatibility contract. It is never persisted and never visible to clients. It affects only slot placement and the order of duplicate matches within a chain, and native multi-worker build order is already nondeterministic. The native hash is still the default because it is already implemented and tested, costs two multiplies per word, and keeps the scalar oracle equal to native source.

The directory index is `hash & (slots − 1)`, which equals native `hash % maxNumHashSlots` for the power-of-two slot count.

*Alternative:* an identity or offset-only hash for ID keys. Rejected for the hashed variant: dense offsets would map well, but it diverges from native for no measured gain, and D2 already covers the dense case without hashing.

### D2. Two physical table variants behind `HashJoinBuild`

`HashJoinBuild` finalizes into one of two immutable probe structures. Both expose the same probe contract to `HashJoinProbe`:

- **Direct-address table.** It applies to a single ID key whose build keys come from one node table and are unique. This covers the dominant benchmark shape `HashJoin(nbr._ID)` with a `ScanNodeTable(nbr)` build side.
  - The structure is an off-heap int32 array `buildRow[offset − minOffset]` holding the build row ID plus one, where `0` means absent (a freshly zeroed governor allocation needs no fill), plus the build table ID.
  - The probe is a table-ID compare, a range check, and one load. It needs no hash, no chain, and no key comparison.
- **Chained hash table** (D4). It covers everything else: duplicate keys, several key columns, several node tables, and sparse offset ranges.

The choice is made at finalize, when the build row count, the minimum and maximum offset, and the table IDs are known:
- Uniqueness is checked while the direct array is filled. The first duplicate abandons the direct array and builds the chained table instead. The planner's uniqueness claim is never trusted blindly.
- Density threshold: the direct variant is chosen when `4 × offsetRange ≤` the chained table's directory plus chain bytes. Initially this means `offsetRange ≤ 4 × buildRows`. The constant is a named field in `ExecutionOptions`, set from measurement. It is not a user setting.
- A mixed-table or multi-key build always uses the chained table.

The variant is visible in the profiler and in `EXPLAIN` output after execution, so a measurement can tell which path ran.

*Alternative:* the chained table only, as native does. Rejected as the sole path, because the benchmark joins would then pay a hash, a dependent random load, and a key comparison per probe row where one load suffices. The chained table stays the complete fallback, and differential tests run every case on both variants where the direct variant applies (D9).

### D3. Build row store: off-heap SoA chunks

Each build worker appends to its own chain of fixed-capacity chunks, allocated through the memory governor under the build's `MemoryScope`. A chunk holds one column region per field:
- the key columns: `tableId` and `offset`, each 8 bytes per key column, stored per row even for a single-table build so mixed-table builds share one layout;
- the hash, 8 bytes;
- the chain link `next`, int32;
- the payload columns, in the stage-05 fixed-width and `UTF8` (offsets plus data arena) layouts.

Payload columns are stored once per build row and are never repeated per probe match.

- **Combine** concatenates the worker chunk lists into one ordered list. A global row ID is the chunk's row prefix plus the index within the chunk, so no rows are copied at combine. This replaces the native mutex merge with a pointer-list append under the existing sink combine protocol.
- **Chunk size** is a power of two in rows, so `rowId >>> chunkShift` and `rowId & chunkMask` locate a row without division. Its initial value is chosen to keep each chunk column well below the G1 humongous threshold for any heap-side shell and to amortize governor calls. The value is set by measurement and recorded in `ExecutionOptions`.
- **Ownership:** the published probe structure owns every chunk lease. Probe workers borrow views and never retain leases per batch. Release happens exactly once, on success, error, or cancellation, through the build's scope.

*Alternative:* a native-shaped row-wise `FactorizedTable` layout. Rejected: the hash and key columns would be strided, breaking the column-at-a-time probe (D6) and stage-21 fusion (D8), and string payloads would need a second indirection anyway.

### D4. Chained directory with a per-slot tag filter

The hashed variant uses an off-heap `long` directory of `nextPowerOfTwo(2 × buildRows)` slots, the native sizing. It is sized once at finalize and never rehashed. Each slot word holds:
- **Bits 0–31:** `headRowId + 1`, where `0` means empty.
- **Bits 48–63:** a 16-bit tag filter. Each row inserted into the slot sets bit `hash >>> 60`. Before a probe touches the row store, it tests the bit for its own hash, so most non-matching slots are rejected from the directory word alone.

Rows are pushed LIFO onto their slot's chain through the `next` column, the same as native `insertEntry`. Duplicate keys and multi-key collisions then fall out of the chain walk exactly as in native.

- **Finalize** is single-threaded at first, like native, and is measured. A partitioned parallel finalize, where each worker owns a slot range selected by high hash bits and so needs no atomics, may follow only with a measured benefit, under the same contract.
- **Load factor:** at most 0.5 by construction. Expected chains are short, which is the reason for chaining over open addressing here.

*Alternative:* linear-probing open addressing storing `(tag, rowId)` in the slot. Its cache behavior on unique keys is somewhat better. It was rejected for this stage because duplicates would need either a separate duplicate list or long probe runs, and native duplicate and multi-key semantics map directly onto chains. The unique dense case, where open addressing would help most, is already served by D2.

### D5. Row IDs are int32, with a deterministic limit

Build row IDs are `int`. A build that would exceed `2^31 − 2` rows fails before the directory is allocated, with a stable `QueryExecutionException` naming the limit and the row count. A row ID is a chunk address (`chunk << chunkShift | localRow`), and each worker's last chunk may be partly empty, so the build also fails when its chunk count times the chunk rows exceeds the limit; the diagnostic then names the chunk count too. At the prototype's sizes the two bounds differ by at most one chunk per worker. The failure happens after build rows were accounted, so it shares the cleanup path of a memory-limit failure. At the smallest row (two ID columns plus the hash and link, about 28 bytes) the limit is about 60 GB of build state, beyond any prototype target. Int32 halves the directory and the link column compared with `long`.

### D6. Probe loop: whole-batch phases over reusable scratch

Each probe worker owns scratch buffers sized to the vector capacity and reused across batches:
- a hash view;
- candidate row IDs;
- the probe and build position segments passed to `VectorKeyEquality.equalsAt`;
- a Boolean equality output.

A batch runs in phases, each a counted primitive loop:
1. **Hash** the selected probe keys into the hash view, through `VectorHashFunctions` (the hashed variant only).
2. **Locate:** load every selected row's directory word and drop rows whose tag bit is clear. Only directory words are read. The loads are independent, so the CPU overlaps their cache misses. This is the main memory-level-parallelism win, and it needs no prefetch intrinsic.
3. **Compare:** for every live chain, load its current row's stored hash; gather the rows with an equal hash and compare their keys with `VectorKeyEquality.equalsAt` over gathered position pairs.
4. **Advance** every chain whose row had a different hash or unequal keys one step through `next`, and repeat phase 3 until every chain is exhausted, or, for an unflat key, until the first match per position (native `matchUnFlatKey`). Each round touches one row per live position, so row-store misses of different positions overlap as well.

The direct variant replaces phases 1–4 with one loop that does the table-ID compare, range check, and `buildRow` load. These phases describe the unflat-key probe; the flat-key probe holds one probe tuple per batch (D11).

Selections are refined in place through `SelectionWriter`. Matches for an unflat probe group are emitted as a factorized domain, as `proposal.md` requires. A steady-state batch allocates no heap array, no native buffer, and no per-row object. An allocation-budget test with `AllocationBudget` asserts this for both variants.

### D7. No third-party collections library

The table is local code in `:processor`. fastutil, Eclipse Collections, HPPC, and Agrona are not added:
- Their maps live on the Java heap in arrays the memory governor cannot account, and their rehash growth produces doubling spikes and G1 humongous arrays.
- They provide `long → long`-style maps. The join needs a two-word or multi-key key, duplicate keys, and payload columns stored with the rows.
- The build is blocking and its size is known before the directory exists, so incremental growth, the main strength of these libraries, is unused.
- Kernels and stage-21 generated code need bounded `MemorySegment` views, not encapsulated objects.
- AGENTS.md rejects a dependency when a small local implementation is sufficient, and `RebuiltHashIndex` shows that such an implementation is small.

### D8. SIMD and codegen boundary

This stage contains no Vector API code. The scalar loops of D6 are the semantic oracle that stage 21 is differentially tested against.

The probe structure exposes a consumer-side contract that a generated stage can feed: a filled hash view, plus optionally the slot index `hash & mask`, over the probe selection. Stage 21 may then:
- fuse ID key loads and `murmurHash64` into a generated block (`LongVector` xor/shift/multiply over contiguous `ALL`, null-free key buffers, with masked tails and a scalar fallback for sparse selections);
- fold `mm(tableId)` to a per-batch or per-plan constant when the key column has one table ID, which halves the hash work on SIMD and scalar paths alike.

Stage 21 may not generate directory loads, chain walks, row-store appends, or finalize. The Vector API cannot gather from a `MemorySegment`, and these steps are bounded by memory latency, not arithmetic. The equality phase over gathered contiguous keys may become a SIMD template later, under the same differential tests.

On AVX2, 64-bit lane multiply is emulated (`vpmullq` needs AVX-512DQ), so a SIMD hash gain is a hypothesis for stage 21 to measure, not an assumption of this stage.

### D9. Result order and differential comparison

Neither variant promises an output order. Native order already depends on worker scheduling and LIFO chains. Differential tests against the stage-13 interpreter and native fixtures compare results as multisets, unless the query has `ORDER BY`. That needs stage 22, so in this stage every comparison is unordered. Every test case that qualifies for the direct variant also runs with the direct variant disabled, so both paths are checked against the same expected result.

### D10. Build tuples and factorized payloads

The build sink follows the native schema rule (Context). Per input batch it appends one build tuple per selected position of the at most one unflat key group (one tuple when every key is flat), `multiplicity` times. A tuple with a null key is not stored and not counted.

- Keys, the hash, the chain link, and every payload of a flat group or of the unflat key group are columns of the D3 chunk.
- An unflat payload group that is not the key group is not flattened. Its selected rows are appended once per batch to a per-worker list store (a stage-19 `RowBuffer` in the build scope), and each tuple of the batch stores the list's `(start, count)`. This is native's per-tuple `overflow_value_t`, shared by the tuples of one batch instead of copied per tuple.
- A batch in which some in-scope unflat group selects nothing contributes no tuple, because its factorized tuple count is zero.

### D11. Probe output shapes

The probe reproduces the two native output shapes and chooses between them at mapping time from the logical schema, not from data:

- **Unflat key** (one key, a probe key group that is unflat): every selected probe position is looked up, the first match is kept, and the key group's selection is refined in place to the matched positions. An `ALL` selection with every position matched stays unchanged, a `BITMASK` stays a bitmask, and anything else becomes `INDEXED`. Build payloads of the key group are written at the matched positions of vectors the probe owns in the key group's chunk. No other group is touched, so the probe neither flattens nor copies probe columns. Because first-match output is only correct for unique build keys, a duplicate key found at finalize fails this join with a stable `QueryExecutionException` instead of trusting the planner's uniqueness claim (spec: variant independence).
- **Flat key** (several keys or a non-unique build side, keys flattened by the plan): the chain is walked from the head, matches are collected up to the vector capacity into worker scratch, and each output batch carries one match: key-group payloads at the flat position, flat build payloads at row 0 of their group, and each list payload group restored as an unflat group of `count` rows. The cursor continues across batches until the chain is exhausted, so every match is emitted exactly once. Each emitted match counts one flattened row.
- Hashing: unflat single keys use `VectorHashFunctions.computeHash` over the key's selection; equality of chained candidates uses `VectorKeyEquality.equalsAt` over the probe key and a gathered build-key scratch vector. The flat path holds one probe tuple per batch and compares in the chain walk directly; several flat keys live in different chunks at different positions, which the vector kernels' shared row domain cannot express.
- A probe key group that is unflat while the build side has non-key payload groups fails at mapping with the hash-join diagnostic; native never plans it.

### D12. Semi-mask encoding and merge

A mask is the stage-07 storage `SemiMask`: a dense bitmap of 64-bit words over offsets `[0, cardinality)` of one node table. Word `w` covers offsets `[64w, 64w + 64)`, so a node group of `2^17` offsets is 2048 whole words and a 2048-row chunked range is 32 words; the alignment is exact without padding. The bitmap is chosen over a compressed form for this stage: the benchmark tables fit in kilobytes, and a measured compressed variant may replace it behind the same contract.

- Each masker worker owns one local mask per node table of its key (`nodeTableIds`). It marks the offset of every selected, non-null key; offsets of a table it does not name are ignored, as native's per-table map has no entry for them.
- The shared state merges the local masks by word-wise OR in the masker's `finalizeState`, on the coordinating thread after every worker joined, then enables the merged mask. A consumer that asks for a mask before that fails with an invariant error, so ordering mistakes cannot silently read a partial mask.
- Mask words live on the heap as `long[]`; their bytes are reserved and committed through the query governor when created and released when the shared state closes, so the governor limit and balance cover them.

### D13. Mask consumers

Targets come from `SemiMaskTargets.resolve`. A target scan or extension reads, per node table, the merged mask of the masker targeting it; when several maskers target one operator for the same table, their union is used, as native lets every masker write into the target's single mask.

- **Node scan.** A morsel whose offset range holds no masked bit is skipped before its storage range opens (counted as a skipped node group or range). Inside a morsel the storage scan pre-checks each 2048-row range (pages skipped) and intersects rows with the mask before decoding columns (rows filtered). An empty mask emits nothing and reads no property page.
- **Extend.** The storage relationship scan receives the neighbour table's mask and drops masked-out neighbours while decoding the CSR list, so packed slices and the unflat neighbour group are built from surviving neighbours only (edges filtered). A batch left empty is skipped as before.

### D14. Pipeline dependencies for joins and masks

The probe operator's children are the probe input and the build sink, as native. Decomposition cuts at every sink and treats every child of a pipeline operator after its first as a dependency, right to left as native schedules the build side first. Mask edges are added after decomposition: the pipeline holding a target depends on the pipeline holding its masker. The pipeline list is then ordered by a depth-first walk over these dependencies, visiting mask edges first, which reproduces the native schedule for both directions:

- **Build-to-probe**: the masker sits in a build pipeline; the probe-side pipelines holding targets (the probe pipeline itself or the build pipelines of nested joins on the probe side) depend on it.
- **Probe-to-build**: the probe side ends in a flat-column accumulate whose root carries the masker. Its collector pipeline runs first, then the build pipeline whose targets depend on it, then the probe pipeline, which scans the accumulated rows. A probe side with unflat accumulate payloads keeps failing with the factorized-accumulate diagnostic.
- A masker whose join root or targets cannot be resolved, including one with no target in the opposite subtree, fails at mapping with the semi-masker diagnostic naming the masker. A dependency cycle, or a masker sharing a pipeline with its target, cannot arise from a plan that passes target resolution: a masker's pipeline ends at its join's build sink or accumulate collector and its targets lie in the opposite subtree. Both are checked as planner invariants.

Pipelines still run serially in list order, and each is finalized before the next starts, so a mask is complete before any consumer pipeline creates its scan states. A pipeline's `dependsOn` list names its structural dependencies first, then its mask producers; only the walk order, not the list order, decides the schedule.

### D15. Profiler and `EXPLAIN` fields

New per-operator counters: `BUILD_ROWS` (stored build tuples), `JOIN_TABLE_BYTES` (row-store chunks, list stores, and the directory or direct array), `PROBE_ROWS` (probed non-null keys), `MATCHES` (matched probe/build pairs), `MASK_SET_OFFSETS` and `MASK_DOMAIN` (merged set bits and mask domain; density is their ratio), `MASK_GROUPS_SKIPPED`, `MASK_PAGES_SKIPPED`, `MASK_ROWS_FILTERED`, and `MASK_EDGES_FILTERED`. Probe-side flattening uses the existing `FLATTENED_ROWS`. The chosen variant (`DIRECT`, `CHAINED`, or `EMPTY` for a build without rows) is reported per join like the index mode. Finalize-time values are recorded by the coordinator into the query profile directly, so worker counters stay worker-local. Join and masker counters are independent of the worker count; mask-consumer counters (`MASK_GROUPS_SKIPPED`, `MASK_PAGES_SKIPPED`) count morsels and ranges, whose split depends on `maxThreads`, so they are compared only within one worker count.

`EXPLAIN` renders the build sink with its keys, payloads, and probe operator ID; the probe with its keys, key shape (flat or unflat), output positions, and SIP direction; the masker with its key, tables, target operator IDs, and direction; and every mask edge in the consumer pipeline's `dependsOn` list.

### D16. Execution options

`ExecutionOptions` gains `joinChunkShift` (build chunk rows `2^shift`, default 14: 16384 rows keep every chunk column at most 128 KiB, under any G1 humongous threshold), `directJoinDensity` (default 4), and `directJoinEnabled` (default true). The three-argument constructor keeps these defaults. None of them is a user setting; tests and the JMH case use them to force a variant.

## Implementation notes

- **Memory-limit failures.** A worker failure whose cause chain holds the governor's `MemoryLimitExceededException` carries the stable diagnostic `LBJ-processor-memory-limit` instead of the generic `LBJ-processor-execution-failed`, for the join build and every other operator.

- **Shared build expressions.** A build expression already in scope on the probe side (a property of a join-key node bound on both sides) is not materialized: its values equal the probe's, and native would only overwrite the probe's vector with them (D10). The optimizer's benchmark plans project such expressions away; hand-built semi-joins exercise it.
- **Null keys.** Internal-ID vectors carry no validity in this runtime (`VectorLayout.internalId()` is non-nullable and no outer join exists), so a null join or masker key cannot occur. The build, probe, and masker still test validity before using a key; unit tests drive these paths through `VectorLayout.internalId(true)` vectors.
- **Unflat probe-to-build accumulates.** For some non-benchmark queries the stage-17 optimizer chooses probe-to-build SIP over an accumulate with an unflat group (for example `MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN c.ID, p.firstName`). Such plans fail at mapping with `LBJ-processor-accumulate-factorized` (D14). Among the 30 benchmark plans only query 30 has this shape, and it also needs an intersect.
- **JMH smoke (task 5.4).** Scope: `HashJoinBenchmark.query9` via `./gradlew :main:jmhSmoke -Pjmh.include=HashJoinBenchmark`; one fork, two 1 s warmups, three 1 s measurements, GC profiler; one worker; benchmark query 9 on `benchmark-small-db` (its unflat-key join probes a unique filtered place scan), with the direct table allowed or disabled and with the plan's semi maskers kept or removed. Results (average time, allocation per operation):

  | SIP | variant | time (µs/op) | allocation (B/op) |
  |---|---|---|---|
  | on | direct | 1019.5 ± 2017.4 | 579018 ± 12829 |
  | on | chained | 1022.9 ± 2968.0 | 578738 ± 10982 |
  | off | direct | 789.7 ± 1681.4 | 577408 ± 11606 |
  | off | chained | 866.3 ± 4700.1 | 577409 ± 9644 |

  Each operation is one whole execution of a sub-millisecond query, dominated by per-execution setup (transaction, scopes, worker result sets, result transfer); the error bars exceed every difference, and the allocation per operation does not depend on the variant or on SIP. The smoke therefore gives no evidence to move the density constant from its initial value 4, which stays. It is a smoke measurement, not a benchmark conclusion; no full JMH suite or AWS benchmark was run.

## Risks / Trade-offs

- [The direct variant adds a second probe path to keep correct.] → It is small (one array plus a range check), it falls back to the chained table on the first duplicate, and D9 runs both paths on the same inputs.
- [The density threshold is a guess until measured.] → It is one named `ExecutionOptions` constant, the chosen variant is reported in the profiler, and a focused JMH case with the GC profiler sets the value. No full benchmark matrix is run locally.
- [A single-threaded finalize can bottleneck large builds.] → It matches native. The partitioned parallel finalize in D4 is pre-shaped and is added only with a measured benefit.
- [The 16-bit tag filter makes each slot 8 bytes where an int32 row ID alone would need 4.] → That equals the native 8-byte pointer slot on LP64, and the tag avoids a random row-store load for most misses.
- [Int32 row IDs limit build size.] → The limit is about 60 GB of build state, far beyond the prototype targets, and it fails deterministically (D5).
- [Fixed-width ID hash values are derived from source, not captured from an oracle.] → Hash values are internal (D1). Join results are compared with native end to end.

## Migration Plan

Not applicable. The `HashJoin` and `SemiMasker` placeholder classes gain implementations. Their `ProcessorContracts` entries and `support-matrix.json` claims change in the same commit. Mapper diagnostics for non-ID keys and non-`INNER` join types stay as they are.
