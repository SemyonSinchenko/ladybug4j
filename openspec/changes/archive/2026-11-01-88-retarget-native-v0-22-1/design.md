# Design

## Context

See `proposal.md` (Why). The maintainer chose a full retarget: every capability whose requirements name `v0.21.1` moves to `v0.22.1`. Each upstream behavior difference that touches a feature Ladybug4j already implements is ported in this change. Differences in features Ladybug4j does not implement are listed below as out of scope and are not ported.

Current state that shapes the approach:
- `NativeFormat` (human-owned contract) pins `NATIVE_TAG = "v0.21.1"` and `STORAGE_VERSION = 47`. `DatabaseHeader` rejects any other version at page zero, so no reader sees a v49 file today.
- `fixtures/native-v47/` holds 461 files (about 153 MB): format, catalog, node-scan, csr-scan, indexes, WAL, mid-scale, optimizer, planner, pipeline, parser, binder, expression, and string-kernel sets. The `tools/generate-*-fixtures.py` scripts regenerate them, and each manifest records the oracle asset URL and SHA-256. Tests and Gradle inputs locate the root through a `fixtures/native-v47` path literal: three `ROOT` constants, `build.gradle.kts`, `parser/build.gradle.kts`, the Python test `conftest.py`, and Javadoc mentions.
- The released `v0.22.1` assets `lbug_cli-linux-x86_64.tar.gz` and `liblbug-linux-x86_64.tar.gz` exist (HTTP 200, 2026-10-31).
- The `ladybug/` checkout is at `v0.21.2-103-g213d9036b`, not at a tag. The maintainer moves it to `v0.22.1` on the host. The generators already fail on any other checkout (`project/baseline`).
- The planning audit diffed the GitHub source archives of tags `v0.21.1` and `v0.22.1`. Implementation repeats every audited fact against the checkout at the tag before relying on it.

## Goals / Non-Goals

**Goals:**
- One accepted storage version, 49, read from the contract. No version-gated branches in decoders: a v49 decoder reads the v49 layout unconditionally.
- Every serialization difference on a decoded path is decoded, validated, and recorded as a provenance fact with an exercising fixture (`format/native-v49`, "Version-difference provenance").
- Plans, estimates, costs, bound names, and results agree with native `v0.22.1` for every implemented feature, checked against regenerated captures.

**Non-Goals:**
- Zone-map or min/max pruning (change 80). The new min/max feeds only the cardinality estimator.
- Reading shadow files, checkpoint bundles, or the `.pinned.tmp` marker. Replay stays with change 71.
- Porting behavior of unimplemented features (listed under Decision 10).

## Decisions

### 1. Single target, no dual read path
Version 49 replaces 47 in `NativeFormat`. Decoders read the v49 layout without consulting the storage version, because page zero has already rejected every other version.
- Alternative: keep native's `>= 48` / `>= 49` gates so that v47 stays readable. Rejected: the proposal fixes a single target, and gates would be untested code (no v47 fixture would remain).
- A v47 database gets the existing unsupported-version diagnostic, unchanged.

### 2. Format differences and how each is handled
Audited at the tags (planning audit; re-verified during implementation):

| Path | v0.22.1 change | Handling |
|---|---|---|
| Column stats (v48) | after the HLL block, `bool hasMinMax`, then `double min, double max` when set. Written for every node table and relationship direction; set only for integer, float, `DATE`, and `TIMESTAMP*` columns with a non-null value | Decode it, validate the flag byte and `min <= max`, and expose the range in planner statistics as raw IEEE doubles (`storage/planner-statistics`) |
| Partition child (v49) | `std::string listPartitionKey` after `partitionIndex` | Decode and report it; partitioning stays an unsupported placeholder (`catalog/native-metadata-read`) |
| `StorageFormat` | gains `LANCE = 2` | Accept codes 0–2 in the catalog, reject others. Node tables gain the explicit `storageFormatCode != 0` scan refusal that relationship groups already have |
| Version info | same layout; deleted slots are written as 0 rather than the commit timestamp, and `CHECK_VERSION` insertions as `ALWAYS_INSERTED` | `CommittedVisibility` already treats "not INVALID" as deleted. Rewrite the provenance fact; no decoder change |
| ART storage info | any size other than 16 bytes is read as a 0.17 entry list, with no version gate | Already rejected; add the scenario and a derived negative fixture |
| Hash index lookup | a miss on a STRING key probes the pre-0.21 string-hash slot chain (hit → stale-index error) and the pre-0.21 sub-index (hit → row) | Not ported: Ladybug4j rebuilds STRING primary keys (Decision 5) |
| WAL frame | every record ends with `u64 len + ownerCatalogName` (8 zero bytes for the main catalog); type 19 `UPDATE_SEQUENCE_NAMED_RECORD` replaces 18 in writers; ALTER gains `u64 addedRelTableOID`; CHECKPOINT gains `u64 bundleFormatVersion` (2); CHECKPOINT may appear mid-file | Decision 6 |
| Compression flush | unused bytes of an allocated page range are zero-filled | Writer only; fixture hashes change, decoders unchanged |
| CSR segment placement | the node-COPY checkpoint now writes a CSR column's second segment right after its first; `v0.21.1` placed it at the next checkpoint. In `bench-db` this shifts every later page by one; every chunk's page and value counts are unchanged | Writer only, layout unchanged; recorded in Changed expectations |
| Null struct children | the children of a null struct value persist real null chunks (writer side of struct null propagation, Decision 10) | Writer only, layout unchanged; decoders unchanged |
| Section page padding | catalog and metadata page tails come from uninitialized buffers (`in_mem_file_writer.cpp:22,50`, same code at both tags) and need not be zero | Never interpreted; the `CatalogReader` Javadoc says so |
| Shadow header (24 → 40 bytes), `<db>.pinned.tmp` | checkpoint bundles | Not parsed. `.pinned.tmp` is not added to the pending artifacts: native creates it only next to an active WAL, which already refuses open, and treats a stale marker without a WAL as harmless |

Byte-identical (audited, recorded as unchanged): build geometry (4096 / 2048 / 131072); header format version 2 and page zero; catalog framing and every other entry kind; property definitions; logical type frames and extra type info; every persisted enum except `StorageFormat`; node group, chunk, null and struct chunk, chunk metadata, compression metadata (codes 0–4), and CSR header serialization; `RelTableData`; HLL; hash index header, slots, and hash function; ART tree grammar; disk array, PIP, and overflow layout; WAL header, checksums, and value-vector serialization.

### 3. Provenance location
Facts move with the fixtures to `fixtures/native-v49/provenance/`. The existing per-area files are rewritten for v49: facts confirmed unchanged are restated at `v0.22.1` with their source lines, and changed facts state the new layout and cite the tag's source. A new `version-47-to-49-diff.md` lists every audited path as changed (with its exercising fixture) or as audited-unchanged. Its content is what the "Audited paths are complete" scenario checks.
- Alternative: keep diff notes only in this design. Rejected: provenance next to the fixtures is where `AGENTS.md` puts verified native facts, and a test can check that it is complete.

### 4. Fixture regeneration
- Every generator writes to `fixtures/native-v49/` and records the `v0.22.1` assets.
- The old root is deleted in the same commit as the new one, with no copy and no compatibility path.
- Path literals become `fixtures/native-v49` everywhere. The three `ROOT` constants stay where they are, so this change adds no shared helper.
- The generators get new cases:
  - a LIST-partitioned table with a keyed and an unkeyed child;
  - header negatives `storage-version-47.bin`, `-48.bin`, and `-50.bin`, plus a v49 valid page zero;
  - a WAL with a named sequence update, an alter, mid-file checkpoints (a checkpoint taken while a second connection pins the WAL), and checkpoint records;
  - column-range corruption negatives (flag byte 2, inverted range);
  - an ART entry-list negative.
- Captured semantic expectations (parser, binder, expression, optimizer, planner, pipeline, string kernels) are re-captured from released `liblbug` `v0.22.1`.
- Every expectation that differs from the v47 capture is listed under "Changed expectations" below, each with its upstream cause. An unexplained difference is a stop-and-escalate event, not a golden update.

### 5. Hash-index legacy probing
Native `v0.22.1` continues a STRING-key miss at the pre-0.21 string-hash positions: a byte-equal hit in the current sub-index's legacy slot chain fails with the stale-index error, and a hit in the pre-0.21 sub-index returns the row.

Ladybug4j does not port this (maintainer decision). It never probes native STRING hash slots: STRING primary keys are rebuilt from column data, as the main `storage/indexes` accepted key matrix requires. A key in its pre-0.21 sub-index is therefore found, as natively, and so is a key in its stale pre-0.21 slot, where native fails. That divergence is accepted. The probe is ported when native STRING hash reading lands, together with the derived fixtures it needs.

### 6. WAL inspection under v0.22.1
- **Trailer for decoded records.** Records whose bodies W0 decodes read their trailer after the body: the length is checked against the frame, the name must contain no zero byte, and no byte may follow it. A frame that ends right after the body has no trailer and is accepted as the main catalog, as native does (`wal_record.cpp:99`). These checks mirror native.
- **Trailer for opaque-bodied records** (create catalog entry, create index, alter table). The last eight bytes of the frame decide. If they are all zero, they are the empty-name trailer: a non-empty name cannot end in eight zero bytes, because native rejects NUL in names. Otherwise the record belongs to an attached catalog and is reported unsupported. The opaque range ends before the trailer.
  - Alternative: search backwards for a self-consistent length. Rejected: it guesses when several lengths are consistent.
- **New and changed records.** Type 19 is decoded (sequence name and values). The checkpoint `bundleFormatVersion` is decoded, and a value above 2 is rejected as a later format.
- **Checkpoint classification.** It follows native `dryReplay`. A checkpoint marker may be followed by any records. Every marker offset is reported, and the last-committed offset is computed over the whole file.

### 7. Planner statistics and range selectivity
- `PlannerStatistics` gains an optional `(min, max)` per column, as doubles in native's physical domain: integers widened, `DATE` as days, timestamps as microseconds.
- The estimator ports `getRangeSelectivity` (`cardinality_estimator.cpp` at the tag):
  - comparisons `<`, `<=`, `>`, `>=` between a single-label property and a folded literal, mirrored when the literal is on the left;
  - CAST wrappers stripped by name prefix;
  - selectivity clamped, the single-valued column decided as 1 or 0;
  - `atLeastOne` applied to the truncated product.
- Literal-to-double conversion covers only the logical types Ladybug4j binds (`INT64`, `DATE`, and those added later). Other types keep the fixed `0.1`, which equals native's behavior for a type without a range.
- Estimates use doubles exactly as native does, so the optimizer fixture's recorded `EXPLAIN LOGICAL` cardinalities are compared exactly.

### 8. Semantic ports (implemented features)
1. **Pass order.** `FactorizationRewriter` runs after `AggKeyDependencyOptimizer` and `RemoveUnnecessaryDistinctOptimizer`, before `RemoveUnnecessaryOrderByOptimizer`. `RemoveUnnecessaryDistinctOptimizer` loses its `Flatten` case and its re-factorize step, because it now sees unfactorized plans.
2. **`RemoveUnnecessaryOrderByOptimizer`.** It fires only under a keyless aggregate of `COUNT(*)` aggregates with no FILTER between. A top-k limit is re-emitted above a new multiplicity reducer. No bindable query reaches this today (it needs WITH), so hand-built plan tests pin it.
3. **Range selectivity** (Decision 7).
4. **Primary-key lookup join.** Port `tryPlanLookupJoin`:
   - Conditions, all at the tag:
     - the inner side is a bare single-table node scan with properties left to fetch, and the table has a primary-key index;
     - the outer side is at most `LOOKUP_JOIN_MAX_OUTER_CARDINALITY` (1024) rows, factorized and after flattening;
     - the outer side contains only the trusted operator set, with at most `LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH` (2) extends, each with degree statistics;
     - the number of probes times the max/avg-degree uncertainty is below the inner cardinality;
     - the cost `outer.cost + numProbes` is below the current maximum cost.
   - The native decision depends only on native facts: "PK index exists" holds for every normal node table, whatever Ladybug4j's NATIVE/REBUILT/SCAN index mode is.
   - The lookup key is the join node's internal ID (`plan_join_order.cpp` `tryPlanLookupJoin`), and `NodeTable::lookupPK` resolves an `INTERNAL_ID` key directly to its offset with no hash or ART probe (`node_table.cpp:960-1000` at the tag).
   - Physical mapping adds a lookup-join operator. Per flat outer row, it skips a null internal ID, an ID of another table, an offset at or past the committed row count, and a deleted row; otherwise it reads the remaining properties of that offset through the node-table column readers. It never probes a primary-key index, so it behaves the same in every Ladybug4j index mode. Work counters count one lookup per flat outer row.
   - The operator is streaming: a morsel's outer rows are probed into reused output vectors, with no per-row objects. It gets an allocation-budget test.
   - The rel-direction statistics gain `avgDegree` (total degree over active bound nodes), which the uncertainty needs.
   - Alternative: plan the candidate but fail at mapping with an unsupported diagnostic. Rejected: with v49 statistics, queries that run today would become unsupported.
5. **Intersect SIP.** An over-ratio intersection is marked `PROHIBIT_PROBE_TO_BUILD` and receives the build-to-probe semi maskers native places on its probe-side scans. The intersect operator stays a placeholder, so only plans and EXPLAIN change.
6. **WCOJ candidates** treat endpoints of selected relationships as connected nodes.
7. **Binder `COUNT(n.pk)` → `COUNT(n._ID)`**, `DISTINCT` included, for a single-table node whose primary key is the property. The column name is kept and the unique name follows native.
8. **ORDER BY after aggregation or DISTINCT** resolves an aliased item by its expression text.
9. **Parser:** a negated numeric literal keeps its sign in its raw name. `LiteralTransformTest` changes with it.
10. **`LogicalOperatorType`** gains `GROUPED_REACHABLE_COUNT` after `FLATTEN`, and every later ordinal shifts. The operator itself is out of scope and stays unmapped.
11. **The native function name list** is regenerated for `v0.22.1` by `tools/extract-native-function-names.py` and renamed with the tag. `LIST_MIN`, `LIST_MAX`, and `LIST_HAS_ANY` then give the not-implemented diagnostic.
12. **Degree statistics** subtract deleted rows in native. Verify that they agree on the regenerated `csr-deletes-db` and statistics fixtures. Port only if a difference is observed.

Checked with no change needed: hash-join payloads already exclude probe-side expressions; the BoolFolding rewrite gives identical outcomes for AND-only predicates; LIMIT push-down is unchanged for literal limits; hash-join null-key fixes affect only LEFT joins; Ladybug4j's Arrow exporter is its own; constant folding still folds scalars; the cast-error text change affects only null empty strings. Zone-map pushdown through CAST is narrowed in native. Ladybug4j pushes no CAST predicate into zone maps, and a task verifies that.

### 9. Contract and normative text
- `NATIVE_TAG = "v0.22.1"` and `STORAGE_VERSION = 49` are the only contract constants that change; the audit found no other cross-cutting constant difference. This is a human-owned edit: implementation stops for the maintainer to approve it and the regenerated `contract.sha256`.
- The architecture-map test and the support matrix follow.
- `openspec/README.md`, `openspec/config.yaml`, and `AGENTS.md` name `v0.22.1` and storage version 49.
- Main-spec `## Purpose` sections that name `v0.21.1` are edited directly at archive. The maintainer directed this by choosing a full retarget, and deltas cannot carry Purpose text.
- Pending change drafts already name `v0.22.1`. A task verifies that with grep.

### 10. Out of scope (considered, not ported)
These features are not implemented by Ladybug4j, so their upstream changes are not ported:
- `GROUPED_REACHABLE_COUNT` and the `COUNT_REL_TABLE` processor rewrite (variable-length paths);
- the RemoveUnnecessaryJoin null-key guard (LEFT, MARK, and optional joins);
- correlated and scalar-seeded subquery planning;
- recursive-relationship `_ID` projection;
- UNWIND folding;
- binder arithmetic identities, CASE type unification, `rand()` unique names, and WITH scoping guards;
- DDL, DML, COPY, and file-scan binding;
- lists, lambdas, and list functions;
- COLLECT;
- string functions Ladybug4j lacks (`repeat`, `lpad`/`rpad`, `concat_ws`, `regexp_*`, `split_part`, `string_split`);
- `LENGTH` of a non-path;
- GDS;
- STRING→UUID casts;
- DECIMAL printing (change 65);
- struct null propagation (change 79);
- Arrow import;
- plan cache, parameters, and attached databases;
- ATTACH, DETACH, and IMPORT classification;
- write operators and file IO;
- external Lance and columnar tables.

Each later change that adds one of these features implements it at `v0.22.1` directly.

### 11. Checkpoint compatibility record
The one-off `lbug_cli` run that change 38 recorded is repeated against `v0.22.1` outside `check`, as `storage/page-access` requires. Its record is added below as "Native checkpoint record (v0.22.1)".

## Changed expectations

One row per expectation that differs between the v47 and v49 captures. Every row cites a Decision 2, 8, or 10 item; the writer-only rows were accepted by the maintainer and are recorded in Decision 2.

| Fixture | Case | Old | New | Upstream cause |
|---|---|---|---|---|
| every manifest | target, oracle | `v0.21.1`, storage 47, `v0.21.1` assets | `v0.22.1`, storage 49, `v0.22.1` assets | Decision 1 |
| every database fixture | database ID, file hashes, raw-capture paths and timings | — | — | random database IDs per build; normalized captures are byte-identical |
| catalog, node-scan, csr-scan, indexes, format | metadata consumed bytes, negative offsets after table statistics | e.g. bench-db 35245, csr-scan-db 9618, fixture-db 686 | 35628, 9699, 704 | Decision 2, column stats (v48): +1 byte per column, +16 per persisted range |
| catalog, node-scan, csr-scan, optimizer | column ranges per node column | absent | INT64, DATE, TIMESTAMP min/max as raw doubles; relationship directions none | Decision 2, column stats (v48); native relationship COPY never updates direction statistics |
| catalog, csr-scan, inspector golden | functions set next OID | 277 | 280 | Decision 8 item 11 (three new list functions) |
| function resource | native function names | 277 names | 280: `LIST_HAS_ANY`, `LIST_MAX`, `LIST_MIN` added | Decision 8 item 11 |
| catalog | new `partition-list-db`, `storage-format-code-3`, `column-range-flag-2`, `column-range-inverted` | — | new cases | Decision 4 |
| indexes | new `art-entry-list-storage-info` negative | — | new case | Decision 2, ART storage info; Decision 4 |
| csr-scan | degree summaries of `csr-deletes-db` | — | equal to raw CSR lengths (the checkpoint rewrote the CSR) | Decision 8 item 12: no port needed |
| WAL, every frame | record lengths | — | +8 (trailer); ALTER and CHECKPOINT +16; type 18 → 19, +20 | Decision 2, WAL frame; Decision 6 |
| WAL | `checkpoint-nonfinal.wal` | CORRUPT, `CHECKPOINT_NOT_FINAL` | removed; native `pinned-checkpoint*.wal` are MID_FILE and CLEAN | Decision 6, checkpoint classification |
| WAL | read-only refusal text | "...while checkpoint is in progress" | "...while checkpoint recovery is pending." | `wal_replayer.cpp:47` at the tag (out-of-scope recovery path, recorded text only) |
| optimizer | pass order | FactorizationRewriter before AggKeyDependency | after RemoveUnnecessaryDistinct | Decision 8 item 1 |
| optimizer | `scan-range` `c.length > 100` | 40 | 379 | Decision 7 |
| optimizer | `intersect` probe | starts at the Forum scan | starts at the Tag scan; every cardinality and SIP masker unchanged | Decision 8 item 6, derived from the source, not isolated with the oracle |
| optimizer, pipeline | benchmark plans q01, q03, q07, q17 and `lkp-*` queries | hash joins | `QUERY_PRIMARY_KEY_LOOKUP` | Decision 8 item 4 |
| pipeline | `hj-neighbour-property`, `hj-stacked-joins`, `hj-empty-build`, `hj-two-key-cycle` query texts | no ID filter | always-true `ID > 0` filters on the joined nodes; result rows identical | Decision 8 item 4: without them native plans `QUERY_PRIMARY_KEY_LOOKUP` and the cases no longer exercise hash joins |
| binder | `count-mismatch-arity` | `Actual: (INT64,INT64)` | `Actual: (INTERNAL_ID,INTERNAL_ID)` | Decision 8 item 7 |
| binder | new `order-distinct-alias-expression-text`, `order-agg-alias-expression-text` | rejected | bound | Decision 8 item 8 |
| pipeline | `order-ldbc-q11-full` | tie order Org_28, Org_19, … | Org_10, Org_16, … (same rows per key) | Decision 8 item 7: plan shape decides native tie order |
| binder | `unsupported-builtin-collect` | `[[null]]` | `[["[]"]]` | Decision 10, COLLECT (out of scope; Ladybug4j rejects COLLECT) |
| catalog | trailing catalog-page bytes in bench-db, bench-index-db | 0 | 66, 22 non-zero | Decision 2, section page padding |
| catalog | bench-db page count, metadata start, Tagclass url data and `_PK` pages | 386 pages | 387: page 176 now holds the second segment of a CSR column of the first relationship group, written by the node-COPY checkpoint; it is byte-equal to its sibling segment on page 175 | Decision 2, CSR segment placement |
| catalog | typed-decl-db page count | 52 | 54: a null struct's children persist real null chunks | Decision 2, null struct children |
| node-scan | `scan-multi-group-db` row offsets | run-dependent | run-dependent | multi-threaded COPY; two `v0.22.1` runs differ the same way |
| mid-scale, string-kernels, benchmark harness | database bytes | v47 files | rebuilt at storage 49; every recorded fact and capture identical | Decision 1 |

## Implementation notes

- **Lookup-join tie (q01, q23).** Java's chosen plan and native's are distinct plans with equal planning cost and equal factorization key. Native breaks the tie in hash-container order, Ladybug4j keeps the first plan in enumeration order. By maintainer decision the plan-match scenario requires equal cost, with native's plan among the enumerated plans at that cost; native's tie order is not ported.
- **Lookup-join `maxCost`.** Ladybug4j retention never prunes hash-join candidates by `maxCost`, so the cost bound the lookup candidate is checked against can be higher than native's.
- **Rel-direction fan-out.** `DirectionStatistics` keeps the worst per-inner-table `maxDegree / max(avgDegree, 1)`, as `getExtendFanoutUncertainty` reads it per inner table, and 0 (untrusted) when an inner table has no relationship in the direction.
- **Intersect build-to-probe masks.** Mask targets are resolved from plan structure. When native would mask only some probe-side scans of a key node because others already carry a mask, Ladybug4j declines that build's masker and the trace says so. Moved to change 53, together with enumerating native's intersection probe shapes for q30 and `hj-two-key-cycle`, which Java never produces today.
- **WAL W0 strictness (deferred by the maintainer; strict for now).** Checkpoint and named-sequence fields that a `v0.22.1` writer always emits are required, so a type-only checkpoint frame from an older writer is `MALFORMED_PAYLOAD`, where native reads it as legacy version 0. Owner-catalog names must be UTF-8 and at most 64 KiB. Context: native reads storage versions 40-49 and a read-write open always checkpoints on close (`forceCheckpointOnClose`, default true, `database.cpp:203-209`), so it silently upgrades a version-47 file to 49 even for read-only queries; a read-only open leaves it unchanged. Ladybug4j never writes, refuses non-49 files, and refuses open with a pending WAL, so the strict rule shows only in `wal inspect` of an older writer's WAL. Revisit with any multi-version reading decision.
- **STRING hash legacy probing (Decision 5).** Not ported, by maintainer decision; see Decision 5.

- **Differential run (task 10.3).** `make differential-test` at its default scope: the 8 recorded oracle scripts of `benchmark/harness/fixtures/oracle/small_db.jsonl` against the released `v0.22.1` `lbug_cli` (SHA-256 `554b279f…5050`) on the regenerated `small_db` fixture; 0 runner failures, and the results file is byte-identical to the committed one.

## Native checkpoint record (v0.22.1)

Run once outside `check` on 2026-11-01, as change 38 did.
- Asset: `https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/lbug_cli-linux-x86_64.tar.gz`, SHA-256 `554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reporting `Lbug 0.22.1`.
- Filesystems: the container's `overlayfs` and the host's `btrfs` bind mount, with identical observations.
- Steps:
  1. The native CLI creates a Person table with one row and checkpoints (header storage version 49).
  2. Ladybug4j opens the file through the Python package and counts one row.
  3. While Ladybug4j holds it open, a native read-write CLI session opens the same file, commits a second row, checkpoints, and exits.
  4. Ladybug4j repeats the query.
- Observations:
  - The native read-write open succeeded (exit 0).
  - The main file grew from 53248 to 86016 bytes with a new modification time, and no WAL remained.
  - The next Ladybug4j validation failed with `LBJ-storage-database-changed`, naming the changed components "size, modified time, header".

## Risks / Trade-offs

- [The lookup join is a new operator, and the largest item] → It sits in its own task group with its own allocation test. If its scope grows beyond the plan above, stop and escalate rather than ship a partial operator.
- [Re-captured expectations hide an unported semantic difference] → Every changed expectation needs a row with an upstream cause, and an unexplained change stops the work.
- [The source archives differ from the release binaries] → Assets are pinned by SHA-256, and the reported version is checked. The audit is repeated against the tag checkout.
- [Fixture regeneration churns about 150 MB in git] → Accepted. Single target means one fixture root.
- [Range selectivity over doubles differs by rounding] → Native computes in doubles; port the same operation order and compare exact recorded cardinalities.
- [The contract edit blocks on the maintainer] → Group 1 does it first and stops for approval before dependent work.
- [Known flaky tests confuse the full gate] → Compare failures with baseline HEAD before attributing them to this change.
