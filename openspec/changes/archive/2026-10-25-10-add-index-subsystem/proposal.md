# Proposal

## Why

Indexes are required engine functionality and materially affect the LDBC workload. Native index-file compatibility is highly desirable but more format-sensitive than functional lookup, so the design must support native loaders and an explicit, benchmark-visible rebuild fallback without conflating the two.

## What Changes

- Mirror Ladybug index contracts: `Index`, `IndexInfo`, constraint/definition type, storage info/entries, insert/delete/update state, primary lookup, multi-value lookup, range scan, finalize, and checkpoint hooks.
- Implement immutable execution-time indexes for required key types: unique primary hash lookup and non-unique ordered ART-equivalent equality/range lookup. Mutating/checkpoint methods remain placeholders in read-only mode.
- Implement byte-oriented string keys and fixed-width integer/date keys without converting scan values to Java objects. Reuse stage-08 hashing/equality semantics.
- Parse every benchmark index declaration and bounded native storage-info buffer. Unknown index types remain inspectable opaque entries and cannot be selected by the planner.
- Add a source/fixture-driven loader for `v0.21.1` persisted primary hash index pages as the first binary-compatible index target. Validate headers, slots, chains, page ranges, key types, row offsets, and visibility before publication. Advertise `F2-HASH` only when its complete fixture matrix passes; otherwise reject those bytes and use the disclosed I0 rebuild/scan path.
- Add persisted ART loading for the six benchmark secondary indexes behind the same loader contract when its layout can be fully established. Advertise `F2-ART` only when its complete fixture matrix passes; incomplete work remains a rejected placeholder and does not permit guessed decoding.
- Provide a deterministic fallback that rebuilds supported hash/ordered indexes from native node scans at database open or first use. Account rebuild time and memory, cache only within that process, and disclose `NATIVE`, `REBUILT`, or `SCAN` in `EXPLAIN` and benchmark output.
- Add planner access-path metadata, exact/range APIs, visibility checks, duplicate handling, cancellation, and memory-governor accounting.
- Differential-test native and rebuilt lookups for missing/existing/duplicate/null/min/max/string/date values and corrupt index files. Query results must agree regardless of access path.
- Keep index DDL, updates, checkpoint serialization, extension indexes, composite keys not required by the benchmark, and unsupported native layouts as placeholders.

Acceptance of stage 10 requires `I0`: functional primary/equality/range index behavior for all benchmark predicates through a correctly disclosed `NATIVE`, `REBUILT`, or `SCAN` path. `F2-HASH` and `F2-ART` are independent, optional binary-compatibility gates and must not be claimed merely because stage 10 or I0 is accepted. Final reports must separate native versus rebuilt index results, and unsupported native bytes must never be guessed.

## Capabilities

### New Capabilities
- `storage/indexes`: Native-shaped primary/secondary index contracts, functional read-only indexes, explicit rebuild fallback, and versioned native index loaders.

### Modified Capabilities
None.

## Impact

Adds index format/lookup/runtime behavior, access-path reporting, and memory/startup costs. It affects catalog loading, planning, cold benchmarks, and binary-compatibility levels.
