# Proposal

Depends on: 003-strip-narration-and-restructure-packages, 010-add-public-api-and-jpms-modules.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Native Ladybug becomes the first storage provider, not the only one (maintainer decision 1). The
seams already exist but are internal and shaped by native storage:

- `NodeTableSource` and `RelTableSource` (change 101) are the scan seam; `PlannerStatistics` is
  immutable and mediated by `:main` (change 17).
- In-memory test sources already pass "In-memory node scan / adjacency / primary-key lookup
  conformance" and "Exact planner statistics" (`project/test-policy`). Change 146 D5 rejected "a
  `Database` over in-memory tables" as a production seam; under the new thesis that is the Arrow
  in-memory provider. Two in-memory gaps stayed `BLOCKED` in 146: two-pair relationship groups in
  `InMemoryTables` and relationship-property value ranges in `InMemoryStatistics`.
- Morsel geometry follows the global `NODE_GROUP_SIZE`; a morsel never crosses a chunked group
  (change 07).
- Index levels are `NATIVE`/`REBUILT`/`SCAN` (change 10). Rebuilt indexes are not a native fallback;
  they are the index layer of every provider without native indexes.
- The capability ladder F0/W0/F1/I0/F2/Q1/A0 was built to prove native parity step by step.
- Snapshot identity is a native file fingerprint (inode, size, mtime, header; change 38) and a
  catalog section hash (change 12 D9); `db_version()` reports native 0.22.1 (change 157).
- Heap and native `MemorySegment`s mixed at one call site make it bimorphic (`VectorView.EMPTY`,
  empty slices; agent research notes, unmeasured). Pinless page reads were set aside in 129.2 as "a
  different page-access model" (not measured; pins about 10 % of one-row batches).

## What Changes

- A public `StorageProvider` SPI built from the existing seam: open, catalog, snapshot token,
  morsel geometry chosen by the provider, statistics source, an index store over the interface, and
  a capability descriptor (zone-map pruning, native index, statistics, visibility) that replaces
  the parity ladder. Access paths are reported as provided, derived or scan.
- Native v49 becomes provider 1 behind the SPI, with no change in results.
- Arrow in-memory tables become provider 2 (Cypher over pyarrow or polars data). Taking data from
  Python conflicts with the FFI rule that Java never retains Python-owned memory; the design decides
  between a copy at import and a new ownership rule, and asks the maintainer.
- The in-memory test sources and the test-only row interpreter (`LogicalPlanInterpreter`,
  `NaiveMatcher`) become the provider conformance kit, run by every provider.
- Segment kinds are normalized at the provider boundary so kernel call sites stay monomorphic; an
  Arrow unsafe-access policy for buffers a provider hands in.
- Pinless reads for immutable providers, measured against pinned reads (129.2).
- The index store retries a denied rebuild instead of sticking to `SCAN` (33 D6).

## Non-goals

- Parquet, icebug-disk, GraphAr and other formats (005-009); native format profiles (022).
- Writes of any kind.

## Capabilities

### New Capabilities
- `storage/provider-contract`: the SPI, capability descriptor and conformance kit.

### Modified Capabilities
- `storage/native-ladybug`, `storage/snapshot-consistency`, `storage/derived-structures`.
- `optimizer/cost-model`: statistics come from the provider.
- `main/client-session`, `python/embedding`: opening a database over a provider or Arrow tables.
- `testing/storage-fixtures`: the conformance kit.

## Impact

`storage`, `catalog`, `processor` (in-memory sources), `planner` statistics, `main`, `python`.
