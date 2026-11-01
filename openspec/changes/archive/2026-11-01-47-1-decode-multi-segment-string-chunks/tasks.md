# Tasks

## 1. Native facts and size threshold

- [x] 1.1 Re-read the split path at tag `v0.22.1` (`ColumnChunk::serialize`, `StringChunkData::serialize/append`, `ColumnChunkData::split/shouldSplit`, `InMemChunkedNodeGroup::flushInternal`, `Column::checkpointSegment`) with read-only `git -C ladybug show v0.22.1:<path>`. Add a "Multi-segment string chunks" section to `fixtures/native-v49/provenance/node-columns-wire-facts.md` with file:line citations: per-segment dictionaries, segment-local index values, the size rule, and which write paths split. Verify that `python3 tools/verify-provenance.py` passes.
- [x] 1.2 With the released `v0.22.1` `lbug_cli` (under `timeout`, scratch databases in `/tmp`), bisect row count and value length on the `COPY … (HEADER=true)` + `CHECKPOINT` path. Find the smallest database whose string chunk has at least three segments, and confirm that the 2,048 × 200-byte shape stays single-segment. Keep the search script and its log in `.agents-memory/`. Verify the chosen shape by decoding its metadata with `tools/node-scan-reference-decoder.py` (segment count ≥ 3).

## 2. Fixture and manifest

- [x] 2.1 Extend `tools/generate-node-scan-fixtures.py` to build `scan-multi-segment-string-db` from the chosen shape (114,688 rows × 7-byte values, seeded values, sparse seeded nulls). Record in `node-scan-manifest.json` the oracle provenance, recipe, seed, hashes, per-segment `numValues` and start rows of the string column, native captures (`COUNT(*)`, `COUNT(n.s)`, and the row windows around every segment boundary), and the all-values byte checksum cross-checked against the captured rows. Verify that `python3 tools/generate-node-scan-fixtures.py --check` passes and that the database is byte-reproducible on regeneration outside the non-reproducible ranges recorded in the manifest: header bytes 28–43 (the random `databaseID`) and the unserialized tails of the catalog and metadata page ranges (stale buffer bytes past the serialized streams, which no reader decodes); the build runs `CALL threads=1;` before `COPY` so row order is deterministic. The generator builds only this database and merges its entry into the existing manifest, leaving the other fixtures untouched.
- [x] 2.2 Add the corrupt-later-segment mutation record (absolute offset, original bytes, replacement bytes, note, native oracle observation) to the manifest's negatives, marked as applied at test time with no committed copy. Verify the oracle observation by running the patched copy through `lbug_cli` in `/tmp`.
- [x] 2.3 Add `multiSegmentStringChunks` to the manifest coverage checklist, satisfied by the new database's segment count, and make the node-scan coverage verification require it and assert more than one segment. Verify that `NodeScanFixtureDifferentialTest`'s manifest and coverage tests pass, and that removing the entry makes them fail.
- [x] 2.4 Make `tools/node-scan-reference-decoder.py` decode every string segment's dictionary with segment-local indexes over the new fixture. Verify that it reproduces the manifest checksum.

## 3. Multi-segment string decode

- [x] 3.1 In `Column.open`, replace the single-segment check with per-segment dictionaries aligned with `segmentArray` (design D1): require `stringData`, require the index sub-chunk count to equal the segment's `numValues`, and apply the existing `openSingle` checks to every sub-chunk. Diagnostics name the table, column, and segment. Verify with unit tests that build the no-dictionary and count-mismatch shapes from the new fixture's decoded `StorageMetadata` and assert that `Column.open` fails with `FormatException` before any page read.
- [x] 3.2 Rework `scanStrings`/`copyStrings` into the two-pass decode of design D2–D3: segment-relative index positions, per-run validation and dense/sparse range resolution, one checked UTF-8 reservation, then a copy pass per segment run. Remove the "string run crosses the segment boundary" rejection. Verify that the existing `scan-db`, mid-scale, and string node-scan tests still pass unchanged.
- [x] 3.3 Add node-scan tests over `scan-multi-segment-string-db`: a full scan matches the row count, null count, and checksum; a morsel crossing each segment boundary matches the captured windows; a selection and a semi mask with scattered rows on both sides of a boundary emit exactly the selected native values; and the dictionary copied-bytes counter equals the emitted non-null bytes. Verify with `timeout 600s ./gradlew :storage:test --tests '*NodeScan*' --no-daemon`.
- [x] 3.4 Add the test-time negative (design D5): copy the fixture into a `@TempDir`, check the recorded original bytes, patch them, and assert that a morsel spanning into segment 1 fails with a deterministic diagnostic naming that segment's dictionary, exposes no rows, and leaves no outstanding page lease. Check that the committed fixture hash is unchanged. Verify with `NodeScanNegativeTest`.
- [x] 3.5 Add a multi-segment string case to `ScanAllocationBudgetTest` whose steady-state batches cross a segment boundary, held to the existing per-batch budget. Verify that the test passes alone.

## 4. Support claims and LDBC dataset

- [x] 4.1 Update the node-scan support entry's `supportedScope` in its source to state that multi-segment STRING dictionary chunks are supported, then regenerate `support-matrix.json` and `build-manifest.json` with their make targets. Verify that the support-matrix consistency tests pass.
- [x] 4.2 Remove the q02, q12, and q20 entries and `MULTI_SEGMENT_STRINGS` from `KNOWN_FAILURES` in `benchmark/harness/datasets/datasets.py`, and run `make ldbc-capture DB=.build-cache/datasets/ldbc-snb-sf0.1/db` to regenerate `datasets-manifest.json`. Verify that the manifest has no `knownFailure` entry and that the harness's own manifest check passes.
- [x] 4.3 Run `make ldbc-compatibility DB=.build-cache/datasets/ldbc-snb-sf0.1/db JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Verify that every table count and query passes with 1 and 4 workers and that the database files are unchanged. If any of q02, q12, or q20 still fails, stop and escalate with the diagnostic.

## 5. Integration gates

- [x] 5.1 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`. Before treating a failure as caused by this change, rerun any test listed as flaky in agent memory on its own. Verify that both gates pass and that `git status --porcelain` lists every new fixture, manifest, and source file for the maintainer's commit.

## Workflow follow-up

- The maintainer commits from the host; check that the committed tree alone builds and passes.
- Archive the change and sync the `storage/native-node-scan` delta into the main spec.
