# Proposal

Depends on: 003-strip-narration-and-restructure-packages.

Status: draft stub, split from change 003 on 2026-12-13; scope to be designed. Not placed in the order
table yet.

## Why

Change 003 removed change narration and stale support text but left the structural refactors, which
need their own design and a performance check:

- Classes past the point where one reader can hold them, along seams that already exist:
  `processor/PhysicalMapper` (60,302 B compressed, validation and per-operator mapping in one class),
  `HashTable`, `function/aggregate/AggregateFunction` (28,035 B), `common/vector/ValueVector`
  (29,009 B).
- `HotMethodSizeArchitectureTest` does not list the `graph` module although
  `FrontierRuntime.expandBound` is 1,245 B of bytecode; the 1,000-byte budget rests on one
  2,500-byte pathology, and the one-loop-per-hot-method rule is not enforced.
- Open REF items of the first code review: `TypeDescriptor` is referenced only by its support entry
  and test; `ContractCoverage` and `FormatWriter` sit in `common/src/main` (jar size); pipeline
  decomposition is not extracted from `PhysicalMapper`, the dictionary-string decoder not from
  `Column`, `LogicalTypeFrameReader` not from `CatalogReader`.
- `DataChunkPool`/`ResultSetPool` take a lock per batch; `DictionaryStringFilter` has no caller
  (019 may wire it).
- The Levenshtein and regex kernels keep heap scratch outside the memory manager; the
  2,147,483,631-byte computed-strings batch limit was never reviewed.

## What Changes

- Split the four classes along their seams; no behaviour change, allocation tests and a JMH smoke
  on the touched hot paths.
- Add the `graph` hot classes to the hot-method list; re-derive the budget from measurements or
  keep it with its evidence; enforce or drop the one-loop rule.
- Remove or relocate the REF items; wire or delete the pool locks and the dictionary filter.
- Account kernel scratch under the memory manager; review the computed-strings limit.

## Non-goals

Module boundaries and processor sub-packages (010); results, plans or measured performance changes.

## Impact

`processor`, `function`, `common`, `storage`, `graph`, `expression` and the `main` architecture tests.
