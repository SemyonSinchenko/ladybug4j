# Index subsystem

Stage 10 adds a read-only index subsystem over clean Ladybug `v0.21.1` storage-version-47 files.
The native-shaped contract is `StorageIndex`; `IndexStore` owns one lazy slot per declaration and
loads a native index or rebuilds an in-memory index on first use.

## Supported keys and lookup forms

| Declaration | Equality | Ordered range | Native path | Rebuild path |
|---|---|---|---|---|
| Builtin `_PK` `HASH` over `INT64` | yes | no | `F2-HASH` | yes |
| Builtin `_PK` `HASH` over `STRING` | yes | no | no (overflow-file layout not established) | yes |
| Builtin `_PK` `HASH` over `DATE` (physical `INT32`) | yes | no | no (native HASH matrix is `INT64`) | yes |
| Secondary `ART` over `STRING`, `DATE`, or `INT64` | yes | yes | `F2-ART` | yes |
| Unsupported key code, composite key, extension index, or unestablished layout | no | no | no | no; descriptor is unavailable/SCAN |

A `DATE` key is native physical `INT32`; callers put its epoch-day value in a fixed-width 4-byte
vector. Strings are evaluated as UTF-8 byte views. No lookup constructs a Java `String`, `Long`, or
per-key result record.

## Access modes

Every `IndexDescriptor` carries a `plannedMode` and an `effectiveMode`:

- `NATIVE`: the result came from validated native index pages. The effective mode becomes
  `NATIVE` only after `IndexStore.storageIndex(...)` has loaded and validated those pages.
- `REBUILT`: the result came from an in-process index built by scanning committed, visible rows.
  The effective mode becomes `REBUILT` only after the rebuild completes.
- `SCAN`: no index currently serves the request; the caller must scan the table. Before first
  use, an index that will load natively or be rebuilt still reports `SCAN` with a
  planned-path reason. A denied rebuild also ends in `SCAN` with the denial reason.

`plannedMode` is the planning capability. `effectiveMode` is the honest current state; a
metadata-only inspection therefore never claims `NATIVE` before pages are read.

The native gates are independent. `F2-HASH` and `F2-ART` are advertised only after their complete
fixture matrices pass; a closed gate never reads the corresponding native index pages. While a
gate is open, corruption in the declared supported layout is fatal and is never silently replaced
by a rebuild.

## Ownership and lifetime

- Native indexes borrow the open `PageFile`; every page lease closes inside the call. No mapped
  page or `MemorySegment` is retained in the index.
- Rebuilt indexes own governor-accounted heap arrays/arenas for the store's process lifetime.
- `IndexStore.close()` is idempotent, closes every index slot, and releases partial rebuilds.
- A failed load/rebuild publishes no index. A denied rebuild falls back to `SCAN` with the reason.
- One store belongs to one execution scope (`EXECUTION_GLOBAL`); index metrics are worker-local.

## Public API sketch

```java
try (IndexStore store = IndexStore.open(catalog, metadata, tables, pageFile, governor, scope)) {
  IndexDescriptor planned = store.descriptor(tableId, "personFirstName");
  System.out.println(planned.plannedMode()); // NATIVE or REBUILT

  StorageIndex index = store.storageIndex(tableId, "personFirstName");
  System.out.println(store.accessPath(tableId, "personFirstName").mode()); // now NATIVE/REBUILT

  long[] offsets = new long[128];
  int count = index.lookupAll(nameVector, 0, offsets, offsets.length, table::isVisible);
}
```

The `NodeTable` convenience surface delegates to the store:

- `primaryKeyColumnId()`
- `indexDescriptors()` / `indexDescriptor(name)`
- `lookupPrimaryKey(keys, position)`
- `lookupSecondary(name, keys, position, out, cap)`
- `scanSecondaryRange(name, lower, lowerPosition, lowerInclusive, upper, upperPosition,
  upperInclusive, out, cap)`
- `isVisible(offset)`

Range results are in encoded-key-then-offset order; equal-key equality results are in ascending
node-offset order. A finite cap returns a deterministic prefix and sets
`StorageIndex.lastRangeTruncated()`.

## Inspection

`ladybug4j inspect <database> [--json]` adds an index section with each declaration's table,
index name/type, key type, storage-info form/bytes, storage entries and page ranges, ART tree size,
planned capability (`F2-HASH`, `F2-ART`, `I0`, or `SCAN`), planned mode, effective access mode,
access reason, and unsupported reason. Metadata-only inspection reports `SCAN` as the effective
mode because it never reads a hash slot or ART tree page; the planned mode and capability still
identify the path that a first use would take.

Lookups on declaration-level placeholders (extension indexes, composite keys, unknown native
layouts) throw the stable `UnsupportedFeatureException` instead of looking like a miss. A missing
key in a selectable index returns a normal miss.

## Fixtures and verification

The fixture corpus is `fixtures/native-v47/indexes/` with manifest
`fixtures/native-v47/indexes/index-manifest.json`. Regenerate and check it with:

```bash
python3 tools/generate-index-fixtures.py
python3 tools/generate-index-fixtures.py --check
python3 tools/index-reference-decoder.py fixtures/native-v47/indexes/index-db --json
```

The manifest records the released `lbug_cli` v0.21.1 asset URL/SHA-256, target platform,
per-file hashes, native CSV captures, reference-decoder key-to-offset facts, required-case coverage,
and every negative mutation's byte offset. Tests verify manifest coverage/hashes before opening an
index fixture and run native-versus-rebuilt-versus-reference differentials for every benchmark
index, including visibility filtering.

## Placeholders

Index DDL, insert/delete/update, checkpoint serialization, WAL index replay, extension indexes,
composite keys outside the accepted matrix, and unestablished native layouts fail deterministically
through the stable unsupported-feature diagnostic before reading pages or allocating durable state.
The subsystem never writes, repairs, or rewrites a native index file.
