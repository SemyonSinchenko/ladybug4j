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
vector. Strings are evaluated as UTF-8 byte views. No lookup constructs a Java `String`, `Long`,
per-key array, or per-key result record: probe keys are encoded into, and pages are read into,
buffers of the caller's `IndexReadContext`.

## Access modes

Every `IndexDescriptor` carries a `plannedMode` and an `effectiveMode`:

- `NATIVE`: the result came from validated native index pages. The effective mode becomes
  `NATIVE` only after `IndexStore.storageIndex(...)` has loaded and validated those pages.
- `REBUILT`: the result came from an in-process index built by scanning committed, visible rows.
  The effective mode becomes `REBUILT` only after the rebuild completes.
- `SCAN`: no index currently serves the request; the caller must scan the table. Before first
  use, an index that will load natively or be rebuilt still reports `SCAN` with a
  planned-path reason. A denied rebuild (including a denied scan chunk or a rebuild that would
  exceed the Java array limit) also ends in `SCAN` with the denial reason. A lookup on an index
  that ended in `SCAN` fails with the stable `UnsupportedFeatureException`; it is never reported
  as a miss, so callers check the descriptor before choosing an index path.

`plannedMode` is the planning capability. `effectiveMode` is the honest current state; a
metadata-only inspection therefore never claims `NATIVE` before pages are read.

The native gates are independent. `F2-HASH` and `F2-ART` are advertised only after their complete
fixture matrices pass; a closed gate never reads the corresponding native index pages. While a
gate is open, corruption in the declared supported layout is fatal and is never silently replaced
by a rebuild.

## Ownership, lifetime, and concurrency

- Native indexes borrow the open `PageFile`; every page lease closes inside the call. No mapped
  page or `MemorySegment` is retained in the index. A native call allocates only its lease handles:
  one per probed hash slot page, or one tree stream and lease per ART call. Pages are copied into
  the context's scratch buffer and re-read on every call because there is no page cache yet. `PageFile` lease accounting is synchronized,
  so concurrent readers may share it.
- Rebuilt indexes own governor-accounted heap arrays/arenas for the store's process lifetime.
- A published index is immutable. Several workers may read it concurrently, each with its own
  `IndexReadContext` (`WORKER_LOCAL`, not thread-safe). The context's page, key, offset, and ART
  frame scratch is reserved through the memory governor, reused across reads, and released by
  `close()`.
- The first use of an index loads or rebuilds it under the slot's load lock. Other callers wait at
  most `IndexStore.DEFAULT_LOAD_WAIT` (two minutes) and then fail deterministically; descriptor
  reads and lookups on an already loaded index never wait.
- An interrupted or scope-cancelled load, rebuild, or traversal publishes nothing and leaves the
  slot retryable. Only corruption (`FormatException`) marks the slot failed for the store's
  lifetime; a pending-artifact refusal, lock timeout, or resource failure leaves it retryable, and
  caller errors such as an over-long probe key are `IllegalArgumentException`s that never affect
  the index.
- A load that observes a WAL or shadow file created after the store opened refuses, like open.
- An index returned by `IndexStore.storageIndex(...)` is borrowed: `StorageIndex` has no `close()`,
  only the owning slot releases it, and reads after store close fail with `IllegalStateException`.
  `StorageIndex.metrics()` returns an immutable snapshot of the slot's load/rebuild accounting.
- `IndexStore.close()` is idempotent, closes every index slot, and releases partial rebuilds. It
  closes the remaining slots even if one slot fails to close.
- A failed load/rebuild publishes no index. A denied rebuild falls back to `SCAN` with the reason.
- One store belongs to one execution scope (`EXECUTION_GLOBAL`). Slot metrics record the load or
  rebuild; per-read counters live in the reader's `IndexReadContext.metrics()`.

The descriptor's `estimatedRebuildBytes` is the peak governed bytes of a rebuild: an upper bound
for fixed-width keys (about 108 bytes per row for a hash rebuild, 56 plus three times the key width
for an ordered rebuild, plus fixed scan-chunk overhead) and an estimate for string keys, which
assume 32 UTF-8 bytes per key.

## Public API sketch

```java
try (IndexStore store = IndexStore.open(catalog, metadata, tables, pageFile, governor, scope)) {
  IndexDescriptor planned = store.descriptor(tableId, "personFirstName");
  System.out.println(planned.plannedMode()); // NATIVE or REBUILT

  StorageIndex index = store.storageIndex(tableId, "personFirstName");
  System.out.println(store.accessPath(tableId, "personFirstName").mode()); // now NATIVE/REBUILT

  try (IndexReadContext context = store.newReadContext()) { // one per worker
    long[] offsets = new long[128];
    int count = index.lookupAll(nameVector, 0, offsets, offsets.length, table::isVisible, context);
    boolean more = context.truncated(); // the cap cut off further visible rows
  }
}
```

The `NodeTable` convenience surface delegates to the store:

- `primaryKeyColumnId()`
- `indexDescriptors()` / `indexDescriptor(name)`
- `newIndexReadContext()`
- `lookupPrimaryKey(keys, position, context)`
- `lookupSecondary(name, keys, position, out, cap, context)`
- `scanSecondaryRange(name, lower, lowerPosition, lowerInclusive, upper, upperPosition,
  upperInclusive, out, cap, context)`
- `isVisible(offset)`

Range results are in encoded-key-then-offset order; equal-key equality results are in ascending
node-offset order. A finite cap returns a deterministic prefix; `IndexReadContext.truncated()`
reports, per call, whether a further visible row was cut off. A `null` bound vector is unbounded;
a present bound whose value is null returns zero rows without reading index content, as native
`ArtPrimaryKeyIndex::rangeScan` does. An unknown index name fails with
`IllegalArgumentException`; a range on an index without range support, a placeholder, or a `SCAN`
fallback fails with the stable `UnsupportedFeatureException` before reading index content.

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
index fixture and run native-versus-rebuilt-versus-scan-versus-reference differentials for every
benchmark index, including visibility filtering. Further runtime corruption cases (out-of-range
overflow link, fingerprint/key mismatch, duplicate visible primary key, out-of-range row offset)
patch a temporary copy at offsets recorded in the manifest. Besides the benchmark shapes, the
corpus carries negative and minimum `INT64` ART keys (`Comment.length`), `0x01`-escaped string keys
(`Escaped.escapedValue`; native rejects NUL in strings), and a one-key tree (`Lone.loneValue`).
Every committed ART tree fits in one
page, so page-crossing ART reads are covered by a synthetic two-page tree in
`ArtIndexMultiPageTest`.

## Placeholders

Index DDL, insert/delete/update, checkpoint serialization, WAL index replay, extension indexes,
composite keys outside the accepted matrix, and unestablished native layouts fail deterministically
through the stable unsupported-feature diagnostic before reading pages or allocating durable state.
Index creation and drop are catalog-entry mutations, so their boundary is the existing
`CatalogDdl.rejectCreate`/`rejectDrop` placeholder (`LBJ-catalog-ddl`); the storage subsystem adds
no second DDL entry point.
The subsystem never writes, repairs, or rewrites a native index file.
