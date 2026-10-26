# Design

## Context

See proposal.md — Why. Current shape of the read paths this stage changes:

- `PageFile` owns one read-only `FileChannel`. Every read goes `lease(range)` → `Lease.readPage` → a positioned `channel.read` into a fresh or caller `byte[]` → `Lease.close`. `lease` and `releaseLease` are `synchronized` on the file.
- `Column.Segment.readPage` and `Column.readBytes` lease one page per call and drop it immediately, so nothing is reused. `Codec.decodePage(byte[] page, …, long[] dst, …)` widens every value into `long[]`. Nulls decode into `long[]` markers (1 = null). `Column.scanPositions` then copies scratch into the vector through checked per-row setters. Dictionary strings allocate `long[]` index and offset arrays and a `byte[]` data array per morsel (`Column.java` around lines 731–931).
- `ChunkedNodeGroup.decode` emits rows compacted over the visible/selected `positions` (output row `i` is position `positions[i]`) and builds `new InternalId(...)` per row.
- `RelTableScanState.readHeaderWindow` decodes 2–3 header values per bound parent through `decodeContiguous`. `decodeNeighborRun` decodes neighbours into `neighborScratch`, then `decodeBatch` decodes the neighbour column again into the output. `countRange` allocates three `long[]` per call.
- `PendingWalArtifacts.requireClean` runs in `FormatInspector`, `RelGroup.open`, `IndexStore.open`, `IndexSlot.load`, and in `RelTable.scan`/`degree`/`count`. `NodeTable` checks nothing; tests call the check. There is no database object. `transaction.Snapshot` is an empty placeholder interface, and `storage` does not depend on `transaction`.
- Stage 15 delivered `ValueVector.view()` / `openWriteView(from, to)` (`VectorView`), `mayHaveNulls`, primitive ID accessors and `copyIds`, `SelectionWriter`, reusable packed slices, the `AllocationBudget` test fixture, and the `ladybug4j.jmh` convention plugin with a bounded `jmhSmoke` task.

## Goals / Non-Goals

**Goals:**
- One page-access path for all storage decode, with bounded, governor-accounted frames, read-only pinned views, and no lock or syscall per value.
- Decode straight from pinned page memory into vector buffers at the output's physical width. No intermediate `long[]`.
- Batch CSR headers per expansion batch. Decode neighbours once. Serve counts from headers.
- Check pending artifacts at open and at snapshot acquisition only, and enforce that structurally.
- A mid-scale fixture plus allocation-budget tests and storage JMH smoke cases. Record the mechanism measurement.

**Non-Goals:**
- A shared cross-worker buffer pool or a page cache that lives longer than a scan state. Each worker scan state owns its frames. A shared pool can come with stage 19 if measurement asks for it.
- Changing the output contract of node scans (compacted selected rows) or of CSR expansion (packed slices). Golden outputs stay byte-identical.
- Index read paths (`HashIndexLoader`, `ArtPageStream`, `IndexRebuilder`) beyond what the snapshot change requires. They keep `PageRangeReader`.
- Catalog and metadata parsing (`PageRangeReader` stays as the stream reader for those).

## Decisions

### D1. Worker-local `PageFrames` over one long-lived file lease

`PageFrames` is a concrete class owned by one scan state (node-group scan, `RelTableScanState`) and is single-threaded, matching `WORKER_LOCAL` scan state. It holds:

- one `PageFile.Lease` over the whole file, taken once at construction. This removes the per-page `synchronized` lease/release;
- `frameCount` frames of 4,096 bytes in one `MemoryOwner` allocated through the governor at construction, plus one reusable `ByteBuffer` view per frame created once for `FileChannel.read`;
- primitive arrays: `pageOfFrame[]`, `pinCount[]`, a clock `referenced[]` bit, and a small open-addressed `int` page→frame table sized 2× `frameCount`.

API (no object per call):

- `int pin(int pageIdx, PageRange allowed)`: validates `pageIdx` against `allowed` and the file page count, returns the frame on a hit, and on a miss evicts an unpinned frame by clock and reads into it. Fails with `MemoryLimitExceededException` naming the page-access budget when every frame is pinned.
- `MemorySegment page(int frame)`: a read-only 4,096-byte slice created once per frame at construction. It is never stored beyond the pin.
- `void unpin(int frame)`.
- `close()`: idempotent. Rejects pins, records a leak report for outstanding pins on the `PageFile` (where every leak of the file drains), and releases the lease and owner when the pin count reaches zero.

Decoders pin, decode a whole run from the page, and unpin. Pins are held for one run, not one value. Counters (pins, hits, misses, reads, evictions, resident, high-water) are plain `long` fields merged into `ScanMetrics`.

Frames stay valid across morsels for the scan state's life. The file is read-only and the snapshot is immutable, so "once per scan window" holds whenever the window's working set fits the budget. Default `frameCount` = 64 (256 KiB). It is a constructor argument because the measurement (D8) may change it; it is not a user setting.

Alternatives: a shared, locked buffer pool (adds contention and eviction policy with no stage-19 scheduler to justify it); per-column single-page caches (lose the budget, and pinned streams then interfere unpredictably).

### D2. Mapped candidate under the same API

The measured alternative maps bounded windows instead of reading into frames. Each frame slot holds one read-only `FileChannel.map(READ_ONLY, …, arena)` window of `W` pages (initially 256 pages = 1 MiB) in a shared arena owned by `PageFrames`. `pin` returns the slot covering the page and `page(frame, pageIdx)` slices it. The budget counts mapped windows. The governor accounts mapped bytes under a separate `mapped` meter so anonymous and file-backed memory stay distinct. Windows are unmapped by closing the arena. Unmapping one slot needs one arena per window, created only at window (re)map, never per batch.

Both candidates live behind a package-private `PageSource` seam only until the measurement lands. After D8 picks one, the loser is deleted in the same change, so no dual implementation ships.

### D3. Codecs decode segment-to-segment at physical width

`Codec.decode(MemorySegment page, int offsetInPage, int count, MemorySegment dst, long dstByteOffset, int dstWidth)` replaces the `byte[]`/`long[]` form:

- Uncompressed writes `MemorySegment.copy` when source and destination widths match (counted `CopyReason.DECODE`), and otherwise does an LE load and narrowing store loop.
- Integer bit-packing locates the 32-value chunk once per run, then walks a running bit offset using 64-bit LE loads (`ValueLayout.JAVA_LONG_UNALIGNED.withOrder(LITTLE_ENDIAN)`) with shift and mask. It sign-extends when `hasNegative` and adds the frame-of-reference offset. There is no division or modulo per value. Loads near the page end use a bounded tail path so they never form an address past the page.
- Boolean bit-packing copies bits word at a time into the Arrow bit-packed boolean buffer.
- Constant fills `dst`.

Two narrower methods complete the interface as implemented:
- `decodeBits(page, offsetInPage, count, dst, dstBit, invert)` handles one-bit bodies (booleans, and null side-chunks inverted into validity) through `Validity.copyRange`/`copyInverted`.
- `decodeOne(page, offsetInPage)` reads one value, for open-time checks and sparse CSR headers, without staging memory.

Decodes into decode scratch (CSR header windows, dictionary indexes and offsets) are counted under a separate `bytesDecodedToScratch` counter, not as execution-buffer copies.

`Column` gains `decodeRun(VectorView out, int outRow, long first, int count)` for contiguous runs. The positions path (`scanPositions`) walks `positions[]` and groups maximal contiguous runs. Each run is decoded directly at output rows `[i, i+run)`, which keeps today's compacted output contract. Scattered single positions decode one value from the pinned page, with no staging buffer. `valueScratch`/`nullScratch` are removed.

The pairing table (`Column.Pairing`) already knows the physical width. `INT64`/`DATE`/other widths map to `dstWidth` once at column open.

### D4. Nulls straight into validity

`Validity.copyInverted(MemorySegment src, long srcBit, MemorySegment dst, long dstBit, long count)` in `common` (next to the stage-15 bulk word fill) reads 64-bit LE words at arbitrary bit offsets, inverts, and merges into the destination. It handles partial head and tail words and zeroes bits past the count at the vector's end. The positions path uses the same run grouping as D3. Constant null segments use the word fill. The decoder ORs a "saw a zero" flag over written words and sets `mayHaveNulls` from it, as the stage-15 contract requires.

### D5. Dictionary strings

Per morsel, over reusable state owned by the column (not per batch):

1. Decode the referenced index values for the selected rows into a reusable off-heap scratch of 8-byte slots (≤ 2,048 entries, so a 64-bit index is never truncated). Validate each against the offset table and track the min and max index and the count of non-null rows.
2. Resolve each non-null row's `[start, end)` byte range into a reusable per-row range scratch:
   - Dense span (`max - min + 2 ≤ 4 × non-null rows`): decode dictionary offsets for `[min, max + 1]` into a reusable off-heap `long` scratch. It is governor-accounted and grows geometrically up to the dictionary's offset count, which validation already bounds. Validate the window as monotonic and within the data chunk, then pick each row's pair.
   - Sparse span: read each row's own offset pair from pinned pages (`valueAt`) and validate `0 ≤ start ≤ end ≤ data bytes`. A morsel referencing a few values of a large dictionary therefore costs work proportional to its rows, not to the dictionary.
3. Sum the per-row lengths with checked arithmetic, and reserve the vector's UTF-8 data buffer once through the existing string write path.
4. For each row, copy its bytes from the data pages (pin per page run, `MemorySegment.copy`) into the data buffer. Count `CopyReason.DECODE` bytes, which equal the emitted value bytes.

The dictionary data body must be uncompressed, as native `DictionaryChunk` writes it. Any other declared codec is rejected at column open, because its bytes would otherwise be copied raw as string data.

The `long[]`/`byte[]` per-morsel arrays and `Column.readBytes(byte[])` are removed.

### D6. Internal IDs as SoA

`ChunkedNodeGroup` writes the internal-ID column through the write view: the table-ID buffer by bulk fill, offsets as `startNodeOffset + positions[i]`. The CSR neighbour and `_ID` columns decode their 8-byte offsets directly into the view's offset buffer with the injected table ID. `new InternalId` disappears from `storage` decode; `getId` remains an API-boundary accessor.

### D7. CSR headers per batch; neighbours once

At the start of each batch, `RelTableScanState` walks the served parents of the current node group (already in ascending node-offset order) and fills reusable `long[] parentStart`, `parentLength` (capacity 2,048):

- If the span `max - min + 1` of in-group node offsets is at most `4 × parentCount` (dense), it decodes offsets `[min-1, max]` and lengths `[min, max]` contiguously in windows of ≤ 2,048 entries into reusable scratch, validates each used window, and picks per parent.
- Otherwise (sparse), it decodes each parent's 2–3 header values positionally. D1's pins make repeated pages hits, so page reads stay proportional to touched pages.

Validation is unchanged (monotonic, `length ≤ end - start`, `end ≤ numRows`) and runs before any child of the batch is published.

Expansion then loops parents with no header reads, resuming via `resumeRow` as today. For each run, the neighbour column decodes directly into the output's neighbour offset buffer at the child cursor and is validated against `neighborRowCount` in place. When a mask is enabled, survivors are kept by in-place forward compaction of the just-written run (write index ≤ read index) together with `rowScratch`. Property columns then decode from `rowScratch` as today. `decodeBatch` skips the neighbour slot. `neighborScratch` is removed.

`countRange` moves onto a reusable `RelTableScanState`-owned path (`state.count(from, to)`, `state.degree(offset)`) over the same scratch and frames. When visibility tracks no hidden row and no mask is set, it sums lengths from header windows only. `RelTable.degree`/`count` remain as non-hot boundary helpers that open a temporary state; they are documented as allocating and used by tests and inspection.

Header columns and projected columns are cached per CSR group separately. Count and degree open only the header columns, plus the neighbor-ID column when a mask applies. A cached group or header window is marked valid only after it opened and validated, and a failed batch marks the state failed: `next` refuses until the next `init`, because the cursor may already have advanced past parents of the failed batch. Expansion and the count helpers share one header validation rule and diagnostic; a list end past the group's data rows is rejected whether or not the list is empty.

Every column segment is checked at open: its declared value count must fit its page range (and its null side-chunk's), and segment value positions must not overflow. Page indexes derived from value positions therefore never wrap into the range.

### D8. Mechanism measurement and decision rule

Add a `jmh` source set to `storage` via `ladybug4j.jmh`, and a small `PageAccessProbe` test-scope runner. It does a full scan of every node table and expands every relationship direction on the mid-scale fixture, once per candidate, in a fresh JVM. It reports:

- file reads (`PageFrames` counter) or map calls;
- wall time (median of 5 after warmup);
- `RssAnon` / `RssFile` from `/proc/self/status` before and after.

Decision rule: choose mapped only if its median wall time is at least 15% lower than the pool's and its file-backed RSS growth stays within 2× the fixture's touched bytes. Otherwise choose the pool. The pool is the default because its memory is anonymous, budgeted, and governor-visible, which stage 24's RSS comparison needs. The result, with exact scope, goes into a "Measurements" section appended to this design. The loser is then deleted (D2).

### D9. Snapshot boundary is structural

- `PageFile.open` (the database-file open boundary) calls `PendingWalArtifacts.requireClean` before opening the channel. `FormatInspector` drops its own call, because open covers it.
- `PageFile.acquireReadSnapshot()` repeats the check once and returns a `ReadSnapshot`, a small final class holding the `PageFile` and a sequence number. It increments a `snapshotChecks` counter used by tests.
- Entry points that start reads take the snapshot: `NodeTable.scan(snapshot, …)`, `RelTable.scan(snapshot, …)`, `RelTable.degree/count(snapshot, …)`, and `IndexStore.open(snapshot, …)`. Each checks `snapshot.file() == file` (identity, O(1)) and does no filesystem call. `RelGroup.open`, `RelTable.requireCleanArtifacts`, and the `IndexSlot.load` re-check are removed.
- `wal inspect` is unaffected: it never opens the database `PageFile`.
- A lazy index load or rebuild reads inside the snapshot its `IndexStore` was opened with. A WAL that appears after store open is therefore refused at the next snapshot acquisition, not at the lazy load. `IndexStoreSmokeTest` records this.

`ReadSnapshot` is storage-local. It does not implement `transaction.Snapshot`, because `storage` does not depend on `transaction` and MVCC snapshots are a later stage. Alternative considered: drop per-call checks with no token. That is simpler, but nothing would stop a later caller from reading without a fresh check, and the spec requires refusal at acquisition.

### D10. Allocation budgets and smoke JMH

Allocation-budget tests in `storage` (`testImplementation(testFixtures(project(":common")))`) cover:

- node scan of fixed-width, null-bearing, and string columns over pooled chunks;
- CSR expansion over hub and low-degree bound sets;
- repeated `state.count`.

Each asserts per-batch bytes ≤ `DataChunkPool.borrowShellBudgetBytes(vectors)` + a documented `SCAN_STATE_BUDGET_BYTES` constant, plus row-count independence, plus zero native allocation and arena creation per batch from `MemoryMetrics` deltas.

A batch or helper call that enters a CSR group other than the cached one also pays `RelTableScanState.COLUMN_OPEN_BUDGET_BYTES` (512 bytes) for each column it opens. A measured group-switching batch over three projected columns allocated 3,144 bytes: five column opens of about 384 bytes each plus the shell. An alternating degree allocated 768 bytes (two header columns), and a count over three groups 2,208 bytes. Keeping column shells across groups is left for stage 19. A masked node scan meets the plain node-scan budget: the semi-mask intersection tests bits in place instead of building a boxed position list.

JMH smoke cases cover node-column scan (INT64 bit-packed, nullable DATE, dictionary STRING), CSR expansion (hub and sparse), and a range count. A "before" run on the parent commit uses the same benchmark sources, with a temporary adapter kept only in the separate source tree used for that run (a `git archive` export, because the container's `.git` is read-only). The "after" run uses this change. Both record page reads, syscalls, copies, and B/op.

### D11. Mid-scale fixture

Extend `tools/generate-node-scan-fixtures.py` (and the CSR generator) with a `mid-scale` profile driven by the released v0.21.1 `lbug_cli`. It is a deterministic seeded LDBC-shaped schema:

- `Person` with about 300k rows, so it spans 3 node groups, with string first/last name and city, a nullable DATE, and INT64 columns;
- `Comment` with 300k rows and a dictionary-heavy `browserUsed`/`locationIP`;
- `KNOWS` (Person→Person) with one hub of more than 5,000 edges;
- `HAS_CREATOR` (Comment→Person) with both directions stored and an INT64/DATE property.

Target size is 20–60 MB. The manifest records the oracle asset URL and SHA-256, the command, the seed, the hashes, and oracle-computed facts: per-column row, null, and checksum values; degrees for recorded bound sets; and neighbour-ID checksums. The `checkMidScaleFixture` Gradle task (part of `check`) runs `tools/generate-node-scan-fixtures.py --profile mid-scale --check`, which verifies size, hash, the absence of pending artifacts, and coverage offline. `MidScaleNodeScanTest` and `MidScaleCsrTest` verify the facts through the Java readers. Generation is bounded (`timeout`) and is a one-off local run, not part of `check`.

## Risks / Trade-offs

- [In-place decode changes subtle codec edge cases (bit widths 57–64, negative FOR, chunk-straddling runs)] → move the old `long[]` codec into `src/test` as a reference decoder and run a differential test over every fixture segment and a seeded random-width corpus. It stays as the oracle for future codec work.
- [Clock eviction thrashes when a window's working set exceeds 64 frames, for example many projected string columns] → the `pin` miss/eviction counters expose it. The budget is a constructor argument sized by the scan state from its stream count (`max(64, 4 × streams)`).
- [Mapped windows make RSS file-backed and invisible to the governor] → a separate mapped meter, and D8's rule requires bounded file RSS.
- [`ReadSnapshot` parameter ripples through many tests] → mechanical update in the same change. Test fixtures (`NodeScanFixtures`, `CsrFixtures`, `IndexFixtures`) gain a helper that acquires one.
- [In-place mask compaction of neighbour runs could be mistaken for hidden compaction] → it is the defined packed-children semantics of neighbour masks (stage 09), not selection compaction. It is documented at the call site and the drops are counted.
- [Mid-scale fixture inflates the repository] → capped at 60 MB, similar to existing node-scan and index fixtures. The generator is reproducible from the manifest.
- [JMH "before" numbers need old code] → run on the parent commit in a separate exported source tree with a temporary adapter. Only results are recorded, not the adapter.

## Migration Plan

Internal APIs change in place, and callers and tests update in the same change. Order:

1. snapshot boundary (D9);
2. `PageFrames` plus the codec segment API (D1, D3), with the reference-decoder differential;
3. validity and IDs (D4, D6);
4. strings (D5);
5. CSR (D7);
6. fixture (D11);
7. measurement and mechanism decision (D2, D8);
8. budgets and JMH (D10).

Rollback is reverting the stage commit.

## Open Questions

- Exact mid-scale row counts may shrink to keep the fixture under 60 MB after generation. Only the manifest facts change.
- The default frame budget (64) may be retuned by the D8 measurement. It is a constant, not a spec value.

## Measurements

Scope label: **local smoke measurement on one developer machine. It is not a benchmark conclusion, and the AWS matrix was not run.**

### Page-access mechanism (D8)

- **Machine:** 13th Gen Intel Core i5-1335U, 12 hardware threads, 38 GiB RAM, Linux 7.2.11 (Fedora 44 kernel), inside the dev container. The fixture file was in the page cache.
- **JDK:** Temurin 25.0.4.1+1, the Gradle toolchain, with `--enable-native-access=ALL-UNNAMED` and default heap.
- **Command:** `timeout 900s ./gradlew :storage:pageAccessProbe -PpageSource=<pool|mapped> --no-daemon -q`. Each candidate ran twice, each time in a fresh JVM. The mapped candidate and the `-PpageSource` switch were deleted after the decision, so only the pool run is reproducible from this tree.
- **Workload:** the mid-scale fixture (48,672,768 bytes). Each run does a full scan of every column of `Person` and `Comment`, plus an expansion of every bound node of `KNOWS` and `HAS_CREATOR` in both directions with every relationship column. That is 1,682,268 rows plus children per run. One warmup run is followed by 5 timed runs.
- **Reads:** frame misses (pool) or window mappings (mapped).
- **RSS:** peak `RssAnon`/`RssFile` growth from `/proc/self/status`, sampled while scan states were open.

| Candidate | Reads per run | Timed runs (ms) | Median (ms) | Peak RssAnon growth (KiB) | Peak RssFile growth (KiB) |
|---|---|---|---|---|---|
| pool (64+ frames of 4 KiB) | 6,068 | 231, 210, 212, 183, 155 | 210 | 86,500 | 180 |
| mapped (1 MiB windows) | 31 | 173, 174, 168, 162, 162 | 168 | 56,668 | 5,668 |
| pool, second JVM | 6,068 | 194, 160, 161, 164, 190 | 164 | 80,564 | 244 |
| mapped, second JVM | 31 | 300, 232, 201, 252, 167 | 232 | 85,600 | 5,368 |

Both candidates produced the same result digest. Pooled over all ten timed runs per candidate, the median wall time is 186.5 ms for the pool and 173.5 ms for mapped windows, so mapped is 7.0% faster. That is short of the 15% the decision rule requires, and the per-JVM medians disagree in sign (mapped is 20% faster in the first pair and 41% slower in the second). Mapped file-RSS growth (≈5.5 MiB) was within 2× the touched bytes (6,068 pages ≈ 24.9 MB), so only the speed condition failed. RssAnon growth is dominated by output vectors and Arrow buffers in both candidates, not by the 256 KiB of frames.

**Decision: pooled `PageFrames`.** The mapped candidate (`MappedPageWindows`), the `PageSource` seam, the temporary mapped-bytes meter, and `PageFile.Lease.map` were deleted in this change. The probe stays as a pool-only measurement tool (`./gradlew :storage:pageAccessProbe`). The default frame budget stays at `max(64, 4 × streams)` frames: one dictionary-heavy projection evicts and re-reads about 4% of its pages across morsels, never within one. A larger default would show no benefit on this fixture.

### Storage JMH smoke, before and after (D10)

- **Command:** `timeout 1500s ./gradlew :storage:jmhSmoke --no-daemon` with the `ladybug4j.jmh` smoke options: 1 fork, 2×1 s warmup, 3×1 s measurement, GC profiler. Same machine and JDK as above.
- **After:** this change.
- **Before:** the parent commit `0e1b043`, exported with `git archive` (the container's `.git` is read-only, so no worktree). It ran the same `StorageReadBenchmark` cases through a temporary adapter that was not committed. The adapter reopens the node scan state at the end of each pass, because the parent has no `restart()` or snapshots, and counts through `RelTable.count`.
- **Fixture:** the mid-scale fixture.
- **Operation:** one 2,048-row output batch, or one range count over 2,048 bound nodes.
- **Counter columns:** "Page reads/op" and "DECODE B/op" are the auxiliary counters divided by the operation count.

| Case | Before ns/op | After ns/op | Before B/op | After B/op | Before page reads/op | After page reads/op |
|---|---|---|---|---|---|---|
| node scan, bit-packed INT64 (`creationDate`) | 37,460 ± 56,369 | 7,080 ± 892 | 15,294 | 63 | 3.49 | 2.51 |
| node scan, nullable DATE (`birthday`) | 48,928 ± 7,032 | 7,515 ± 1,907 | 16,693 | 57 | 3.86 | 1.02 |
| node scan, dictionary STRING (`city`) | 144,849 ± 101,110 | 63,656 ± 37,633 | 40,113 | 138 | 3.37 | ≈ 0 |
| CSR expansion, hub (`KNOWS` fwd node 7) | 135,163 ± 47,792 | 23,676 ± 6,183 | 61,240 | 144 | 14.67 | ≈ 0 |
| CSR expansion, sparse (5 nodes in 3 groups) | 16,978 ± 2,329 | 1,386 ± 166 | 144,312 | 4,092 | 10.0 | ≈ 0 |
| CSR range count (2,048 bound nodes) | 37,462 ± 2,058 | 13,973 ± 9,838 | 51,108 | 0.1 | 4.0 | ≈ 0 |

Notes:
- **Page reads:** "after" page reads per batch fall to about zero once a scan's frames hold its pages. The INT64 scan still reads about 2.5 pages per batch, because its 366 pages exceed the frame budget and each pass streams them again.
- **Copy accounting:**
  - **STRING:** "after" counts 12,245 DECODE bytes per batch, which is every emitted string byte, copied exactly once. "Before" counted 240 bytes: only the dictionary range it staged into a heap array. Its per-row append into the vector was an uncounted second copy.
  - **INT64 and DATE:** these columns are bit-packed in this fixture, so neither run counts a copy.
- **Sparse CSR expansion:** each of its batches lands in a different CSR node group, and every group switch reopens that group's column objects. At the time of this smoke run that cost about 4 KB of column, segment, and codec shells per switch. Verification follow-ups then removed the eagerly built column diagnostic string and limited count/degree to header columns; `ScanAllocationBudgetTest` now measures 3,144 bytes per group-switching batch and asserts the documented per-column open allowance (D10). The JMH table was not re-run after those follow-ups.
- **Not run:** the full AWS matrix, SF1, and any longer JMH campaign. These numbers are a local smoke comparison, not a benchmark conclusion.
