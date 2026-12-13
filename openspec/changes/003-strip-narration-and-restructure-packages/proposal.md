# Proposal

Depends on: 001-reset-roadmap-and-compact-specs, 002-split-test-tiers-and-fix-flaky-tests.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The maintainer will squash git history and the reset moves the archive to `openspec/history`. Code
that explains itself by change number then points at nothing:

- About 909 comments in main sources and 794 lines in 387 test files cite "change NNN" (reset
  counts at HEAD 4452e6b1). Eleven sit inside asserted or display strings (for example
  `"change 135.17 D5 queries"`, `" known-failure entry (change 47.1)"`).
- Several classes grew past the point where one reader can hold them, along seams that already
  exist: `processor/PhysicalMapper` (60,302 B compressed, the largest own class; validation and
  per-operator mapping in one class), `HashTable`, `function/aggregate/AggregateFunction` (28,035 B),
  `common/vector/ValueVector` (29,009 B). `processor` (40.5k main LOC) has no sub-packages.
- The `transaction` module is 241 main LOC (a 4.9 KB jar) and serves only storage snapshots.
- Prose still describes Janino, which change 151.1 removed (ClassFile emitter, compile 75-83x
  faster on AWS, 3 hosts, 1 worker).
- Architecture tests pin the old organization: `ArchitectureMapTest` with
  `docs/not-for-humans/architecture-map.md` maps every module to a native `ladybug/src` layer;
  `OwnershipMetadataTest` pins "stage-02" names; `PerTypeDispatchSitesTest` pins dispatch sites by
  file and method, so every split touches it.
- `HotMethodSizeArchitectureTest` does not list the `graph` module although
  `FrontierRuntime.expandBound` is 1,245 B of bytecode (change 135.19 follow-up), and the one-loop
  rule is not enforced.

## What Changes

- Replace change-number comments with the requirement or invariant they protect, or delete them
  when the code already says it; replace change numbers in asserted strings.
- Split `processor` into sub-packages (operators, hash, sort, runtime, mapping).
- Split `PhysicalMapper` into a plan validator and per-operator mappers; split `HashTable`,
  `AggregateFunction` and `ValueVector` along their existing seams. No behaviour change.
- Fold `transaction` into `storage`.
- Remove stale Janino prose; delete `WalRecord.Visitor` (REF-07, change 30) if still unused.
- Retire `ArchitectureMapTest` and the map document if the compacted specs drop the requirement;
  rewrite `OwnershipMetadataTest` and `PerTypeDispatchSitesTest` without stage names and file pins.
- Add the `graph` hot classes to `HotMethodSizeArchitectureTest`.
- Enforce the one-loop rule or drop it, and re-derive the 1,000-byte hot-method budget, which rests on
  one 2,500-byte pathology (135.19 D4).
- Change 25 REF items still open at HEAD: remove `TypeDescriptor`, `StableCodes` and
  `PhysicalOperatorKind` if unused (REF-04); move `ContractCoverage` and `FormatWriter` out of
  `common/src/main` (REF-05, jar size); extract pipeline decomposition from `PhysicalMapper`, the
  dictionary-string decoder from `Column` and `LogicalTypeFrameReader` from `CatalogReader`
  (REF-08..10).
- Wire or delete: `DataChunkPool`/`ResultSetPool` per-batch locks (REF-06, 43) and
  `DictionaryStringFilter`, which no query path calls (160; keep only if 019 wires it).
- Account the ungoverned heap scratch of Levenshtein and regex kernels under the memory manager and
  review the 2,147,483,631-byte computed-strings batch limit (156, 156.2).

- Remove the byte-for-byte native message promises from the `BinderException` and `ParserException`
  Javadoc and the "unchanged v0.22.1 conversion message" wording of `ExpressionContracts` (it feeds
  `support-matrix.json`); consider per-category diagnostic ids (for example `LBJ-binder-unknown-variable`).

## Non-goals

- Public API, JPMS modules and SPI packages (010).
- Any change to results, plans, or measured performance; generated kernel families (004).

## Capabilities

### Modified Capabilities
- `architecture/code-rules`: hot-method list, no change narration in code.
- `architecture/engine-contracts`: module list without `transaction`.
- `storage/snapshot-consistency`: absorbs the transaction module's snapshot role.

## Impact

All modules (comments), `processor`, `function`, `common`, `storage`, `transaction` (removed),
`main` architecture tests, `docs/not-for-humans/architecture-map.md` and its INDEX entry.
