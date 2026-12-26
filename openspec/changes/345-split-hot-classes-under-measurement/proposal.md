# Proposal

Status: draft stub from change 303 (2026-12-26).

## Why

Change 303 did the cold-path refactors only. The rest moves code inside hot classes or changes
per-batch paths, where inlining and OSR shapes decide performance (one 2,500-byte order-key method
made `ts-group` 2.4x slower), so each item needs allocation tests and a measured gate:

- Split `processor.join.HashTable` (4,014 lines), `function.aggregate.AggregateFunction` (3,469)
  and `common.vector.ValueVector` (3,377) along their seams; extract the dictionary-string decoder
  from `storage.Column`.
- List the `graph` hot classes in `HotMethodSizeArchitectureTest`: `FrontierRuntime.expandBound`
  (1,245 B) and `FrontierRuntime.run` (1,181 B) exceed the 1,000-byte budget, so they need a split
  or a budget re-derived from measurements; enforce or drop the one-loop-per-hot-method rule.
- `DataChunkPool` and `ResultSetPool` take a lock per batch.
- The Levenshtein and regex kernels keep heap scratch outside the memory manager; the
  2,147,483,631-byte computed-strings batch limit was never reviewed.
- Cold leftovers that fit the same pass: `PhysicalMapper` validation, recursive preparation and
  band terms; the logical-type frame reader of `CatalogReader`.

## What Changes

- Each split with its allocation-budget test and a JMH smoke with the GC profiler on the touched
  path, then an AWS gate (four forks, HEAD-vs-HEAD noise cell) for the hot ones.

## Non-goals

- Results, plans or measured performance changes.
