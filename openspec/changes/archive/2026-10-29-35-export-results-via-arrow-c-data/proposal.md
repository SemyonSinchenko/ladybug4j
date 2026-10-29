# Proposal

Depends on: 34-add-client-session.

## Why

Clients in the same process need results without serialization. Upstream exposes
`QueryResult::getArrowSchema()`/`getNextArrowChunk()`, which its Python binding
imports through the Arrow C Data Interface. Ladybug4j's result buffers already use
the Arrow physical layout, so fixed-width and offsets+data columns can be exported
zero-copy.

## What Changes

- `ClientSession.exportStream` fills a consumer-allocated `ArrowArrayStream`, using
  Arrow Java `arrow-c-data` 19.0.0 (pinned and locked). Catalog, completions,
  explain, profile and memory status use the same export path.
- **Ownership** follows the spec's member-allocation rule:
  - the consumer allocates only the base structs;
  - Java allocates and owns every buffer, child, dictionary, string and
    `private_data`, and frees them only from `release`;
  - exported leases count in `CLIENT_RESULTS` until release;
  - Java keeps no pointer to consumer memory after the call returns.
- **Release paths** are thread-safe and non-blocking, and never call back into the
  consumer. Verify whether `arrow-c-data` attaches foreign threads to the JVM; if not,
  funnel releases through one attached thread.
- **Only result buffers** are exported, never mapped pages or spill files.
- **Types:**
  - INT64, INT32, DATE (`date32`) and BOOL map to Arrow primitives;
  - STRING maps to `large_utf8`, zero-copy (result buffers use int64 offsets; native
    `v0.21.1` exports `utf8`, so only the offset width differs — maintainer decision);
  - INTERNAL_ID maps to `struct<offset: int64, table: int64>`.
- **Copies:** factorized results are flattened at this boundary only, and the copy is
  counted and reported. Dictionary strings are exported as dictionary arrays only
  when the dictionary lifetime is covered by the lease; otherwise they are
  materialized and counted.
- **Tests:**
  - round-trip through Arrow Java's importer;
  - release exactly once;
  - release after query close and after `Database.close()`;
  - release from another thread;
  - cancellation during export;
  - zeroed validity tails;
  - empty results and all-null columns;
  - an allocation budget per exported chunk.

## Non-goals

Arrow Flight; nested types (added by their type changes); an FFM-only exporter.

## Capabilities

### New Capabilities
- `main/arrow-export`: the C Data export contract (compatibility level A0).

### Modified Capabilities
- `main/client-session`: the Arrow-out methods.
- `common/memory-manager`: a live export at `Database.close()` is not a leak.

## Impact

Adds the `arrow-c-data` dependency to `main`.
