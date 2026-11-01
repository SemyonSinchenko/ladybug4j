# Proposal

Depends on: 46-add-existence-early-stop.

## Why

Upstream has moved past the pinned tag. Ladybug `v0.22.0` and `v0.22.1` write storage
version 49. No release ever wrote 48. Users will create databases with the current
release, and the realistic datasets (change 47) and type fixtures (changes 61–83) should
be generated once, for the target the project keeps. Upstream already maps `v0.23.0` to
storage version 50 (an external storage format). This change does not chase it.

The native engine reads versions 40–49, but Ladybug4j is a strict reader by design.
The format differences are bounded, and every one must be verified at the tag.

Format and behavior differences named by upstream for `v0.21.1` → `v0.22.1`. Each must be
checked against the `v0.22.1` source:
- Storage 48: column min/max values in table statistics. Older files have none.
- Storage 49: the child-side copy of the parent's encoded LIST key in partition-child
  node-table catalog entries.
- WAL records are tagged with their owning catalog (affects W0 inspection).
- Index changes: detection of stale pre-0.21 string hash indexes, reading ART primary-key
  indexes written by 0.17, and the legacy sub-index for non-ASCII STRING keys.
- Uncompressed flush buffers are padded to the allocated page range.

## What Changes

- **Single target.** Ladybug4j targets `v0.22.1`, storage version 49 only. Storage 47
  files are refused with the existing unsupported-version diagnostic. There is no
  dual-version read path.
- **Oracle:** the released `lbug_cli-linux-x86_64.tar.gz` and
  `liblbug-linux-x86_64.tar.gz` of `v0.22.1`, with their asset URLs and SHA-256 recorded
  in the fixture manifests. The `ladybug/` checkout moves to the `v0.22.1` tag. The
  maintainer does this on the host.
- **Source diff audit** of `v0.21.1..v0.22.1` over the serialization paths Ladybug4j
  decodes:
  - the database header;
  - catalog entries;
  - table statistics;
  - column chunk and segment metadata;
  - codecs;
  - CSR headers;
  - hash and ART indexes;
  - WAL records.
  Each difference is recorded as a provenance fact next to the fixtures it affects.
- **Semantic diff audit** of `v0.21.1..v0.22.1` over the behavior Ladybug4j already
  implements: binder, planner, join-order cardinality and cost, optimizer passes and
  their order, physical mapping, operators, expressions, functions, hashing, error text,
  and Arrow export. The maintainer chose a full retarget: every main spec that names
  `v0.21.1` names `v0.22.1`, and every behavior difference that touches an implemented
  feature is ported in this change. Known so far: `FactorizationRewriter` now runs after
  `AggKeyDependencyOptimizer` and `RemoveUnnecessaryDistinctOptimizer`, and the
  cardinality estimator uses the new column min/max for ordered comparisons against
  literals. Differences in features Ladybug4j does not implement are listed as out of
  scope in `design.md`, not ported.
- **Decoders** are updated for every difference found. The new min/max statistics are
  decoded and exposed as planner statistics where native exposes them. Using them for
  pruning is not part of this change.
- **Fixtures:** all of `fixtures/native-v47/` is regenerated as `fixtures/native-v49/`
  by the existing reproducible scripts, semantic captures (parser, binder, expression,
  optimizer, planner, pipeline) included. Fixture manifests, provenance and golden
  expectations are rebased. Any expectation that changes between tags is listed in
  `design.md` with its upstream cause.
- **Contract surface:** the storage version and other changed native constants in
  `NativeFormat` are updated. This is a human-owned contract edit, and the maintainer
  approves it together with the new `contract.sha256`.
- **Normative text:**
  - `openspec/README.md`, `openspec/config.yaml` and `AGENTS.md` name `v0.22.1` and
    storage version 49.
  - The `format/native-v47` capability becomes `format/native-v49`.
  - Pending change drafts already name `v0.22.1`.

## Non-goals

Reading storage 47 or 50; using min/max statistics for pruning (change 80); WAL replay
(change 71 decides it).

## Capabilities

### New Capabilities
- `format/native-v49`: replaces `format/native-v47`.

### Modified Capabilities
- `common/contract-surface`: native format constants.
- `catalog/native-metadata-read`, `storage/native-node-scan`, `storage/native-csr-scan`,
  `storage/indexes`, `storage/wal-read`, `storage/planner-statistics`,
  `storage/page-access`: version 49 layouts and the re-run checkpoint record.
- `optimizer/graph-aware`: `v0.22.1` pass order and range selectivity.
- `project/baseline`: the pinned oracle tag.
- Every other capability whose requirements name `v0.21.1`, retargeted to `v0.22.1`:
  `architecture/ladybug-contracts`, `binder/query-binding`, `common/vector-memory`,
  `expression/scalar-engine`, `function/byte-strings`, `main/arrow-export`,
  `parser/cypher`, `planner/logical-query`, `processor/hash-aggregate`,
  `processor/hash-table`, `processor/id-hash-join`, `processor/order-by`,
  `processor/pipeline-runtime`.

## Impact

`common` contract, `catalog`, `storage`, `optimizer`, and any semantic module the audit
finds affected (`binder`, `planner`, `processor`, `expression`, `function`, `main`), fixtures and their manifests, the native oracle
scripts under `benchmark/harness/`, and normative documents. Support-matrix: every
`since`/scope text naming `v0.21.1` names `v0.22.1`, and F0, W0, F1, I0, F2-HASH and
F2-ART are re-claimed for storage version 49.
