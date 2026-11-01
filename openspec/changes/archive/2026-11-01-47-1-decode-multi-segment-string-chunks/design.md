# Design

## Context

See proposal.md (Why) for the defect and the reproduction recipe. Requirements are in
`specs/storage/native-node-scan/spec.md`.

Native facts at `v0.22.1`, read from the pinned source:

- `ColumnChunk::serialize` (`src/storage/table/column_chunk.cpp:208-215`) writes a `u64` segment
  count followed by one `ColumnChunkData` per segment. For a string column each segment is a full
  `StringChunkData` (`string_chunk_data.cpp:292-298`): its own body (null data only, zero value
  pages), its own index sub-chunk, and its own `DictionaryChunk` (offset and data sub-chunks).
- Segments come from `ColumnChunkData::split` (`column_chunk_data.cpp:1156-`), called from
  `InMemChunkedNodeGroup::flushInternal` (`chunked_node_group.cpp:579-600`) and from
  `Column::checkpointSegment` (`column.cpp:507`). `shouldSplit` is `numValues > 1 &&
  getSizeOnDisk() > max(getMinimumSizeOnDisk(), MAX_SEGMENT_SIZE)`
  (`column_chunk_data.h:243-248`). `MAX_SEGMENT_SIZE` is 2^18 = 262,144 bytes
  (`CMakeLists.txt:187-189`, `system_config.h.in:58-59`). For strings, `getSizeOnDisk` sums the
  body null pages, the index pages, the offset pages, and the data pages
  (`string_chunk_data.cpp:270-274`).
- `split` fills each new segment by `StringChunkData::append(other, …)`, which routes every
  value through `setValueFromString` → `dictionaryChunk->appendString` (`string_chunk_data.cpp:
  90-104, 210-227`). Every segment's dictionary is therefore built from scratch and deduplicated
  on its own, and its index values are local to it. `split` grows a segment in 64-row batches,
  so boundaries happen to fall on multiples of 64. The reader does not rely on that.
- Existing evidence that the write path matters, not the size alone: `scan-db` `person.s` keeps
  85 dictionary data pages (about 348 KB) in one segment, built with `CREATE` in two sessions. The
  proposal's 2,048-row × 200-byte `COPY` recipe does not split either. The 131,072-row `COPY`
  recipe, which flushes a full node group directly (`node_group_collection.cpp:132-144`), does.

Current reader (`storage/.../Column.java`): `open` rejects a string body with more than one
segment and keeps one triple of dictionary sub-columns (`dictionaryIndex`, `dictionaryOffset`,
`dictionaryData`). `scanStrings` rejects a selection that crosses a segment boundary. Index
positions are passed to the index sub-column as chunk-absolute positions, which only works
because the single segment starts at row 0. The same `Column` decodes relationship string
properties through `CsrGroup` and `RelTableScanState`.

## Goals / Non-Goals

**Goals:**
- One string decode path for one or many segments; a single-segment chunk is the one-element case.
- Keep the existing guarantees: validation before any copy, bytes copied once, copies counted,
  and no per-row or per-batch heap allocation.

**Non-Goals:**
- No change to fixed-width, boolean, or internal-ID decode, which already handles segments.
- No new relationship fixture. Relationship string properties use the same `Column` and gain
  the fix, but this change proves it only on node tables.
- No precomputed or cached per-segment string statistics.

## Decisions

### D1. One dictionary per segment, opened eagerly

`Column` holds an array of per-segment dictionaries, aligned with `segmentArray`. Each element is
a small final class or record with the three sub-columns (index, offset, data) and the segment's
source location for diagnostics. `open` walks every segment and, before returning, checks that:
the segment carries `stringData`; the index sub-chunk declares exactly the segment's
`numValues`; and the three sub-chunks pass the existing `openSingle` checks (codec, page range,
uncompressed dictionary data, no null chunk on data). A failure names the table, column, and
segment index.

*Alternative:* open dictionaries lazily when a morsel first touches a segment. Rejected: the spec
requires metadata failures before any page is read, and the object count is bounded by the
segment count of one chunk (a handful per node group). Allocation at chunk open falls into the
"per morsel" budget, not "per batch".

### D2. Segment-relative index positions

Every index sub-column read uses `position - segment.startValue`. This is the bug that a single
segment hid, and the multi-segment fixture tests it.

### D3. Two-pass morsel decode: resolve every segment run, then copy

`scanStrings` splits the ascending selected positions into segment runs; the positions are sorted,
so this is a linear walk with `requireSegment`.

1. **Resolve pass**, per segment run: write validity, decode the run's indexes into the shared
   `DICTIONARY_INDEXES` scratch at the run's output rows, validate them against *that* segment's
   offset table, and resolve the byte ranges into `DICTIONARY_RANGES`. The existing dense or
   sparse choice (`STRING_DENSE_SPAN_FACTOR`) is made per segment run, since index spans of
   different dictionaries cannot be compared.
2. **Copy pass**: sum all lengths with checked arithmetic, `reserveUtf8` once, then walk the same
   segment runs again and copy each row from that run's dictionary data.

This keeps "no byte copied before the whole morsel is validated" (spec: Multi-segment string
chunks validate before decode) and the single UTF-8 reservation. `copyStrings` is split into the
resolve step (parameterized by the segment's dictionary and an output-row range) and the copy
step. The scratch layout is unchanged: per-row slots indexed by output row. No new heap arrays,
and the run walk allocates nothing.

*Alternative:* copy each segment run as soon as it is resolved. Rejected: a corrupt later segment
would leave bytes from earlier runs in the output, which breaks the publication rule.
*Alternative:* translate every segment's indexes into one virtual global dictionary. Rejected:
it needs data-sized remapping state and adds nothing over per-run resolution.

### D4. Fixture: a new `COPY`-built database in the node-scan corpus

Add `scan-multi-segment-string-db` to `fixtures/native-v49/node-scan/`, generated by
`tools/generate-node-scan-fixtures.py` with the released `v0.22.1` `lbug_cli`. Existing fixtures
and their captures are left alone. The table is `id INT64` plus one `STRING` column with seeded
values and a sparse, seeded null pattern, loaded by `COPY … (HEADER=true)` and `CHECKPOINT`.

Size: the threshold search (task 1) bisects row count and value length on the `COPY` path and
keeps the smallest database whose string chunk still has at least three segments, so that one
segment has neighbors on both sides. A rough estimate: 131,072 distinct values bit-pack their
index alone to about 17 bits × 131,072 ≈ 272 KB > 262,144, so short distinct values on one full
node group may already split, at far less than the proposal's 21 MB. The search records its
measured result in the manifest. It does not change the approach.

Expected facts in the manifest: the build recipe and seed; per-segment `numValues` and start
rows of the string column, decoded from the metadata and cross-checked by the reference decoder;
native captures of `COUNT(*)`, `COUNT(n.s)`, and the full rows of a window of ids around every
segment boundary; and a byte checksum over all values in id order. The generator computes the
checksum from the CSV it wrote and checks it against the native rows it captured. A full-table
capture is not committed: at this size it would be megabytes of text that adds nothing over the
checksum and the boundary windows.

### D5. Negatives: committed metadata, test-time byte patch

- *Corrupt later segment*: the manifest records one mutation, as existing negatives do (absolute
  offset, original bytes, replacement bytes, note): a dictionary offset in segment 1 of the
  string column. The test copies the fixture into a `@TempDir`, checks the original bytes, and
  applies the patch. This is a deliberate departure from the existing committed negative copies:
  a second copy of a multi-megabyte database adds nothing that the recorded mutation does not.
  The committed fixture's hash is still verified before and after the test.
- *No dictionary* and *index count mismatch* are metadata shapes that a byte patch cannot
  produce cleanly. Unit tests build them from the decoded `StorageMetadata` records of the new
  fixture with one field changed, and call `Column.open`.

### D6. Support text and dataset known failures

The node-scan support entry's `supportedScope` says "STRING only as single-segment dictionary
chunks". It changes to name multi-segment chunks in its source, and `support-matrix.json` is
regenerated, not edited by hand. In `benchmark/harness/datasets/datasets.py`, the q02, q12, and
q20 entries are removed from `KNOWN_FAILURES`, together with the now-unused
`MULTI_SEGMENT_STRINGS`. `make ldbc-capture` then regenerates `datasets-manifest.json`, and
`make ldbc-compatibility` must pass on the SF0.1 database. The perf-harness spec already requires
the check to fail while the stale known-failure entries remain.

## Risks / Trade-offs

- [The threshold search finds no small `COPY` shape that splits] → Use the proposal's verified
  131,072 × 100-byte recipe (about 21 MB) and record the search result in the manifest.
- [q02, q12, or q20 still fails after the decode fix for another reason] → Stop and escalate
  with the diagnostic. Do not re-add a known failure under this change's number.
- [A morsel touches many tiny segments (pathological native output)] → The run walk is linear in
  rows plus segments. Per-run dense/sparse selection keeps offset decoding bounded by the run.
- [Test-time patching drifts from the committed bytes] → The test checks the recorded original
  bytes before patching and fails if they differ.
- [Allocation budget] → `ScanAllocationBudgetTest` gains a multi-segment string case whose
  batches cross a segment boundary, held to the same per-batch budget.
