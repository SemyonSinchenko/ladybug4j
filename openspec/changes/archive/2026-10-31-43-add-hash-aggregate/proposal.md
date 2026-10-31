# Proposal

Depends on: 36-generalize-hash-table, 42-1-add-int128-result-type.

## Why

Aggregation is the first gap between today's streaming subset and basic Cypher read
parity. Binder, planner and optimizer already produce native-shaped aggregate plans;
the physical operator is missing.

## What Changes

- Native-shaped aggregate operators:
  - a hash aggregate for grouped aggregates;
  - a simple aggregate for the ungrouped case;
  - each a sink with worker-local and shared state, plus a scan source that emits the
    results.
- **Functions,** with native `v0.21.1` result types and null and empty-input semantics:
  - COUNT, COUNT(*) and COUNT(DISTINCT);
  - SUM over `INT64`, returning `INT128` (change 42.1);
  - AVG over `INT64`, returning `DOUBLE`;
  - MIN and MAX over `BOOL`, `INT64`, `DATE` and `STRING`;
  - the DISTINCT form of each.
- **Grouping:** by fixed-width, internal-ID and byte-string keys, including grouped
  COUNT(DISTINCT). NULL forms one group.
- **State layout,** built on the shared hash-table core from change 36. The core gains an
  insert-or-find path and a bounded worker-local directory. Aggregate state is stored as
  Arrow-layout columns next to the keys, partitioned by hash bits and leased from
  `EXECUTION`.
- **Merge per partition:** finalize only publishes per-partition runs. The scan merges one
  partition at a time, then emits and releases it. Changes 48 and 49 can then add spilling
  by making a run a spill file, without changing the operator's shape. Until then, every
  memory reservation of the operator goes through one place that fails with the stable
  memory-limit diagnostic. That is the point where change 48 inserts its spill request.
- Factorized inputs are consumed with native multiplicity rules, without flattening repeated
  parent payloads.
- **Tests, unit first:** duplicates, nulls, empty input, grouping, multiple workers,
  directory resets, memory-limit errors, and allocation budgets. A small compatibility set
  of aggregate queries is captured from native `v0.21.1` into the pipeline fixture.

## Non-goals

- DISTINCT projection (change 44); ORDER BY (change 45); spilling, the spill manager, and
  spillable-consumer registration (changes 48–49); aggregate codegen (change 81).
- SUM and AVG over other numeric types, MIN and MAX over types that are not `QUERY`, and
  COLLECT. Each of these arrives with its type changes (60–65, 78).
- Dependent grouping keys. The native aggregate-key-dependency optimizer pass is still a
  placeholder. Results are the same without it; only the hashed key width differs.
- The change 25 C3/REF-06 decision to wire or delete `DataChunkPool` and `ResultSetPool`.
  The aggregate has one result-state shape per worker and pipeline, so it cannot measure a
  pool. The decision moves to the first change with a pool consumer, and the maintainer
  assigns it.

## Capabilities

### New Capabilities
- `processor/hash-aggregate`: aggregate semantics, state layout, the worker-local directory,
  and the per-partition merge.

### Modified Capabilities
- `processor/pipeline-runtime`: aggregates move from placeholder to implemented, with their
  pipeline cut and the native oracle set.
- `binder/query-binding`: SUM, AVG, MIN and MAX overloads bind, with nullable results.

## Impact

`processor` (operators, hash-table insert-or-find), `function` (aggregate descriptors and
update kernels), `binder` (aggregate nullability), `main` (oracle and placeholder tests),
`tools/generate-pipeline-fixtures.py` and `fixtures/native-v47/pipeline/` (native captures),
and `python` tests that assert the aggregate placeholder.

Support-matrix delta:
- `Aggregate` changes from `PLACEHOLDER` to `IMPLEMENTED`, scoped to the functions and types
  above.
- The function-registry scope adds SUM, AVG, MIN and MAX with their DISTINCT forms.
- New entries cover the aggregate kernels and the hash-table insert-or-find path.
- `Distinct` stays `PLACEHOLDER`.
- `build-manifest.json` is regenerated.
