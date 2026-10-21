# Tasks

## 1. Scan geometry and morsel iteration

- [x] 1.1 Implement the `NodeTable` scan surface in `storage` over the catalog snapshot and `StorageMetadata`: table open, projection through the property-to-column mapping, and open-time validation of group counts, chunked-group start row indexes, per-column chunk counts, segment value counts and page ranges against file geometry, and declared cardinality versus group rows; verify with synthesized-metadata unit tests plus a `fixture-db-multi` smoke scan, and confirm corrupt-geometry negatives fail before any page read.
- [x] 1.2 Implement morsel iteration across node-group, chunked-group, and vector boundaries producing pooled stage-05 `DataChunk`s of at most 2,048 rows, with the synthesized internal-ID vector `(tableId, offset)`; verify ascending dense IDs across all boundaries on a multi-chunked-group table, morsel size bounds, empty-table behavior, and declared-row-range clamping.
- [x] 1.3 Enforce the projection contract: only projected columns open segment readers; verify by asserting zero page reads and zero decoded values on unprojected columns through the scan counters.

## 2. Codecs and null decoding

- [x] 2.1 Add the checked-in Python reference decoder for uncompressed, constant, integer bit-packing, and boolean bit-packing segment bytes plus null side-chunks; verify it reproduces native values on real fixture pages and record the confirmed layout facts (bit order, per-32-value chunk widths, partial chunks, FoR sign handling, values-per-page formulas, zero-page constant segments) in this change's `native-wire-facts.md`.
- [x] 2.2 Implement the Java codec set behind the existing `Codec` contract with metadata-driven values-per-page, FoR offset/bit-width handling, and null side-chunk inversion into Arrow-polarity validity; verify Java output equals the reference decoder and oracle values per codec, and unknown codec codes fail deterministically with source location.
- [x] 2.3 Implement fixed-width column segment scanning (`INT64`, `DATE` via the stage-04 value vocabulary, and other fixed-width types with supported value bodies), including tail and partial pages and zero-page constant segments; verify values and nulls match captured oracle output, and undecodable logical/physical pairings fail with the stable diagnostic before reading pages.

## 3. Dictionary string columns

- [x] 3.1 Implement string-column decoding from index, dictionary-offset, and dictionary-data sub-chunks into byte-oriented UTF-8 views with validated monotonic in-buffer offsets and preserved nulls, never materializing Java strings in the scan path; verify byte-exact agreement with oracle output, page-crossing dictionary data, empty strings, and null handling.
- [x] 3.2 Reject corrupt dictionary state: verify mutated offset and index fixtures fail deterministically before any string view is published, with no partial rows and no leaked leases.

## 4. Visibility, selections, and skips

- [x] 4.1 Implement committed visibility from version records: decode the per-slot deletion version array concretely (extending the stage-06 `VersionInfoMetadata` record and updating its callers in the same change), treat untracked vectors as fully visible, and reject unknown insertion/deletion status codes; verify every status branch with synthesized in-memory frames and confirm the checkpointed-deletes fixture matches oracle output.
- [x] 4.2 Implement zone-map skipping on pushed constant predicates: chunked-group merged min/max check before any page read and per-segment min/max checks within long chunks; verify skipped groups and segments appear in counters with zero pages read, scanned groups return correct rows, and bounds on clean files never drop visible rows.
- [x] 4.3 Implement the semi-mask contract (mask, mask-range, is-masked, range, enable) with the native double intersection: cheap range pre-check that avoids column I/O and the post-scan intersection; verify only masked rows are emitted, empty ranges skip pages with counted skips, and visibility + predicate + mask ordering matches native results.

## 5. Accounting, reporting, and differential comparison

- [x] 5.1 Implement per-scan `ScanMetrics` (pages read/skipped by reason, groups and segments skipped, bytes read/decompressed/copied with reasons, values decoded, rows dropped by visibility and predicates, morsels emitted) and expose them on the scan state; verify two identical scans report identical counters and every copy carries a reason.
- [x] 5.2 Extend `FormatInspector.Report` and the tools inspector with a deterministic `nodeScan` section (delivered scope, per-table codecs, counters, support status); verify JSON stability across repeated runs and human-readable rendering.
- [x] 5.3 Add the differential comparison test asserting fixture scans match captured oracle outputs across nulls, checkpointed deletes, full and partial projections, every required codec, and string bytes.

## 6. Fixtures, provenance, and gates

- [x] 6.1 Add `tools/generate-node-scan-fixtures.py` using the released `lbug_cli` v0.21.1 asset (URL and SHA-256 in the manifest): `scan-db` (multi-chunked-group tables, nulls under each required codec, `INT64`/`DATE`/`BOOL`/`STRING`, page-crossing dictionaries), `scan-multi-group-db` (just past 131,072 rows for two node groups, size budget recorded), and `scan-deletes-db` (checkpointed deletes); capture expected oracle outputs and hashes, and assert the binary reports the pinned version.
- [x] 6.2 Add deterministic negative fixtures (mutated segment counts, codec code, dictionary offset, version status) with recorded offsets, plus a manifest coverage checklist test that fails when any required case is missing; verify every negative fails at the right place with no partial publication.
- [x] 6.3 Verify placeholder paths (CSR relationship reads, write columns, local-storage reads, nested columns, unsupported codecs) fail with the stable diagnostic before side effects; flip `StorageTable`, `NodeGroup`, `Codec`, and scan contracts to implemented-for-scope with explicit limits, regenerate `support-matrix.json` and `build-manifest.json`, and update the architecture map and `docs/` where the scan contracts belong.
- [ ] 6.4 Run focused `storage`/`common`/`tools` tests, then the bounded repository gates `timeout 300s ./gradlew checkFormat --no-daemon` and `timeout 300s ./gradlew check --no-daemon`; confirm `git status --porcelain` shows no untracked files belonging to this stage and the committed tree alone builds and passes.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Verify the archived result.
