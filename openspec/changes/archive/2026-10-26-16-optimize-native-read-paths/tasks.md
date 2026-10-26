# Tasks

## 1. Snapshot boundary for pending artifacts (D9)

- [x] 1.1 Make `PageFile.open` call `PendingWalArtifacts.requireClean` before opening the channel, and remove the now-redundant call in `FormatInspector`; verify `PendingWalArtifactsTest`, `FormatInspectorTest`, and a new `PageFileTest` case (open refuses each artifact class with the unchanged diagnostic, file hashes unchanged) pass
- [x] 1.2 Add `ReadSnapshot` and `PageFile.acquireReadSnapshot()` (one existence check, `snapshotChecks` counter); verify a test where a WAL created after open makes the next acquisition fail and leaves every artifact untouched
- [x] 1.3 Thread `ReadSnapshot` through `NodeTable.scan`, `RelTable.scan`/`degree`/`count`, and `IndexStore.open` with an identity check against the table's file; remove `RelGroup.open`, `RelTable.requireCleanArtifacts`, and `IndexSlot.load` re-checks; update `NodeScanFixtures`, `CsrFixtures`, `IndexFixtures`, `BinderFixtures`, and `tools` callers; verify a test asserting `snapshotChecks == 1` after table opens, scans, degrees, and counts in one snapshot, a mismatched-file snapshot is rejected, and `timeout 300s ./gradlew :storage:test :tools:test :main:test --no-daemon` passes

## 2. Page access and codec segment API (D1, D3)

- [x] 2.1 Add `PageFrames` (one whole-file lease, governor-owned frames, reusable per-frame `ByteBuffer` and read-only page slices, primitive page→frame table, clock eviction, pin/unpin, idempotent close with leak report, counters) plus a `PageFile` read-into-`ByteBuffer` path that takes no monitor; verify `PageFramesTest` covers hit/miss/eviction, all-pinned budget failure, out-of-range page and short-read rejection, close-with-pin leak report and deferred release, read-only slice write rejection, and governor outstanding bytes
- [x] 2.2 Copy the current `long[]` codecs into `src/test` as a reference decoder; verify it reproduces today's fixture outputs in a new `CodecReferenceTest`
- [x] 2.3 Replace `Codec.decodePage(byte[], …, long[], …)` with the segment-to-segment `decode(page, offsetInPage, count, dst, dstByteOffset, dstWidth)` (bulk LE uncompressed, word-at-a-time integer bit-packing with sign extension and FOR, word boolean bit-packing, constant fill, bounded page-end tail path); verify `CodecDifferentialTest` agrees with the reference decoder over every fixture segment and a seeded corpus of every bit width 0–64, signed and FOR, chunk-straddling and page-end runs
- [x] 2.4 Switch `Column`/`Column.Segment` to pin pages through the scan state's `PageFrames` and decode contiguous runs directly into the output `VectorView` at physical width (positions path groups maximal runs and keeps compacted output rows); remove `valueScratch`, `nullScratch`, and per-page `leasePage`; verify all stage-07/09/10 golden, negative, zone-map, semi-mask, visibility, and wide-bitpacking tests pass unchanged and a new test shows each page read once per window on a multi-morsel fixture scan

## 3. Validity and internal IDs in vector memory (D4, D6)

- [x] 3.1 Add `Validity.copyInverted` in `common` (arbitrary source/destination bit offsets, partial head/tail words, tail zeroing, returns whether any zero was written); verify a `ValidityTest` matrix over offsets 0–127, lengths 0–300, and sliced/unaligned segments against a bit-by-bit reference
- [x] 3.2 Decode null side-chunks directly into output validity via `copyInverted` or word fill and set `mayHaveNulls` from the result; verify node-scan null fixtures under every codec match the oracle, null-free morsels report no nulls, and validity tail bits are zero
- [x] 3.3 Write node internal-ID columns and CSR neighbour/`_ID` columns as SoA through write views with no `InternalId` construction in `storage` decode; verify the golden ID outputs pass and a source-scan architecture test finds no `new InternalId` under `storage/src/main` decode classes

## 4. Dictionary strings (D5)

- [x] 4.1 Rework string decode to reusable off-heap index and offset scratch (governor-accounted, geometric growth bounded by the dictionary offset count), validate the referenced offset range, size the UTF-8 buffer from checked per-row lengths, and copy each row's bytes once from pinned pages; remove the per-morsel `long[]`/`byte[]` arrays and `Column.readBytes(byte[])`; verify string fixtures (including page-crossing values and corrupt-offset negatives) pass and a test asserts `DECODE` copied bytes equal the emitted non-null value bytes
- [x] 4.2 Add a copy-reconciliation test that recomputes bytes written to output buffers from emitted fixture batches and compares them with the scan's copy counters by reason; verify it passes for fixed-width, boolean, null-bearing, and string columns

## 5. CSR batched headers, single neighbour decode, header counts (D7)

- [x] 5.1 Decode per-batch parent headers into reusable `parentStart`/`parentLength` with the dense-window and sparse-positional paths and existing validation before publication; remove `readHeaderWindow`; verify stage-09 golden expansions (continuation, duplicates, zero-length parents, flat/indexed/bitmask bounds) are unchanged, corrupt-header negatives still fail with the same diagnostics, and a new test shows header page reads bounded by touched pages for dense and sparse bound batches
- [x] 5.2 Decode neighbour offsets once directly into the output offset buffer with in-place validation and in-place mask compaction alongside `rowScratch`; drop the neighbour slot from `decodeBatch` and remove `neighborScratch`; verify mask tests pass and the neighbour values-decoded counter equals relationship rows examined
- [x] 5.3 Move `countRange` onto reusable state methods (`state.count`, `state.degree`) that sum header lengths only when visibility tracks no hidden row and no mask is enabled, and make `RelTable.degree`/`count` documented non-hot wrappers; verify degree/count tests (deletes, hidden rows, masked) pass and a test shows an unmasked count reads no neighbour or property page

## 6. Mid-scale fixture (D11)

- [x] 6.1 Add the seeded `mid-scale` profile to the node-scan and CSR fixture generators using the released v0.21.1 `lbug_cli` (asset URL and SHA-256 verified), run it once under `timeout`, and commit the database (≤ 60 MB) and manifest entries with provenance, seed, hashes, and oracle facts; verify the offline fixture checker (`checkMidScaleFixture`) and the fixture manifest tests pass (`verify-provenance.py` covers grammar and workload sidecars, not native fixtures)
- [x] 6.2 Add `MidScaleNodeScanTest` and `MidScaleCsrTest` that check row/null counts, value checksums, degrees, child counts, and neighbour-ID checksums against the manifest, plus coverage checks for multiple node groups, a batch-spanning hub, both directions, and dictionary-heavy strings; verify they pass under `timeout 300s ./gradlew :storage:test --no-daemon`

## 7. Mechanism measurement and decision (D2, D8)

- [x] 7.1 Implement the mapped-window candidate behind the package-private `PageSource` seam with a separate mapped governor meter; verify `PageFramesTest` runs parameterized over both candidates
- [x] 7.2 Add the `PageAccessProbe` runner (fresh JVM per candidate, file reads/map calls, median wall time of 5, `RssAnon`/`RssFile` deltas) and run it on the mid-scale fixture under `timeout`; verify both candidates' results are recorded
- [x] 7.3 Apply the D8 decision rule, delete the losing candidate and the `PageSource` seam, and append a "Measurements" section to this design with machine, JDK, command, results, decision, and smoke-scope label; verify the section exists and `timeout 300s ./gradlew :storage:test --no-daemon` passes with one implementation

## 8. Allocation budgets and JMH smoke (D10)

- [x] 8.1 Add `testFixtures(project(":common"))` to `storage` tests and allocation-budget tests for steady-state node scans (fixed-width, nullable, string), CSR expansion (hub and low-degree), and repeated `state.count`, asserting the per-batch budget, row-count independence, and zero native allocations and arena creations per batch; verify they pass and fail when a per-row allocation is injected
- [x] 8.2 Apply `ladybug4j.jmh` to `storage` and add smoke cases for node-column scan (bit-packed INT64, nullable DATE, dictionary STRING), CSR expansion (hub, sparse), and range count, reporting page reads, syscalls, copies, and B/op; verify `timeout 1500s ./gradlew :storage:jmhSmoke --no-daemon` completes
- [x] 8.3 Run the same cases on the parent commit in a separate exported source tree (`git archive`; the container's `.git` is read-only) with a temporary adapter (not committed) and append before/after results with exact scope to the "Measurements" section; verify the section states that the full AWS matrix was not run

## 9. Integration gates

- [x] 9.1 Update support-matrix entries (page access, node scan, CSR scan, WAL refusal boundary) and regenerate `support-matrix.json` and `build-manifest.json`; verify the generators produce no diff on a second run
- [x] 9.2 Run `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, `git diff --check`, and `openspec validate 16-optimize-native-read-paths --strict`; verify all pass and list intentionally skipped heavy runs in the Measurements section

## 10. Verification follow-ups

- [x] 10.1 Reject at column open any segment or null side-chunk whose declared value count its page range cannot hold, and any overflowing segment chain; reject a dictionary data body that is not uncompressed; verify `ColumnOpenValidationTest`
- [x] 10.2 Publish CSR header and column caches only after validation, refuse `next` after a failed batch until `init`, share one header rule between expansion and count, re-anchor a batch after zero-child groups, and open only header columns (plus the neighbor column under a mask) for degree/count; verify the strengthened `CsrNegativeTest` helper and `MidScaleCsrTest` strided multi-window expansion
- [x] 10.3 Replace the boxing semi-mask range list with an allocation-free word test and in-place bit intersection; build column diagnostics only on failure; document the per-column group-open allowance; verify masked and cross-group cases in `ScanAllocationBudgetTest`
- [x] 10.4 Resolve sparse dictionary references per row instead of decoding the spanning offset window; wrap bit-packed values to their stored width before widening; verify `ScanCopyAccountingTest` and the widened `CodecDifferentialTest` runs
- [x] 10.5 Add `StorageReadPathContractTest` (boundary-only pending-artifact checks, lock- and file-system-free decode classes, no output/frame aliasing, page-free internal-ID column), the in-snapshot artifact case in `ReadSnapshotTest`, pinned-frame stability and high-water checks in `PageFramesTest`, and recompute copy reconciliation from emitted batches
- [x] 10.6 Wire `checkMidScaleFixture` into `check`, describe the page-frame layer in the `PageFile` support scope (`PageFrames` is package-private, so it has no entry of its own), and regenerate `support-matrix.json` and `build-manifest.json`

## Workflow follow-up

- Archive the change and sync `storage/page-access`, `storage/native-node-scan`, `storage/native-csr-scan`, and `storage/wal-read` deltas after review.
- Commit implementation, fixtures, manifests, archived change, and regenerated matrices from the host in one atomic commit, then verify that the committed tree alone builds and passes.
