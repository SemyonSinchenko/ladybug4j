# Proposal

Depends on: 43-add-hash-aggregate.

## Why

`RETURN DISTINCT` is a core read construct, used by LDBC regression queries q05, q07, q08,
and q10. Binder, planner, and optimizer already produce native-shaped distinct plans,
including the limit-pushdown cap. Only the physical operator is missing. Native `v0.21.1`
runs a distinct as a hash aggregate with keys and no aggregate functions
(`map_distinct.cpp`, `createDistinctHashAggregate`). So it reuses change 43's key hashing,
bounded worker directory, partitioned runs, and per-partition merge, with zero state
columns.

## What Changes

- **Operator.** `LogicalOperator.Distinct` maps to the native operator pair, a
  hash-aggregate sink with the distinct keys and no aggregates plus its result scan. Keys
  can be fixed-width, internal-ID, or byte-string, including multi-column keys. A null key
  value is a value: rows whose key columns are all equal, null included, give one output
  row.
- **Worker-local sets and a deterministic combine.** Each worker removes duplicates through
  its bounded directory into its own partitions. Combine publishes them, as in change 43,
  and the scan merges one partition at a time. With one worker, repeated runs give the same
  order.
- **`DISTINCT … LIMIT n` stops early.** It follows native `HashAggregate::executeInternal`:
  - when the optimizer recorded a cap of `skip + limit` groups, a worker stops pulling its
    input after the batch at which its directory holds at least that many distinct
    entries;
  - the limit operator above still selects the rows;
  - the stopped worker ends through the normal sink path: its child states close, and its
    partitions are combined;
  - other workers continue, and cancellation and failure cleanup are unchanged.

  Global early completion across workers stays with change 46.
- **Same state layout and spill hook as change 43.** Partitions are Arrow-shaped key and
  hash columns leased from `EXECUTION`. Every reservation passes the governor's
  denied-reservation path, which is where change 48 inserts its spill request.
- **Tests, unit first:**
  - duplicates, nulls as values, and multi-column keys of every supported key type;
  - factorized input;
  - the limit cap: skip, limit, overflow, and limit 0;
  - multiple workers and forced directory resets;
  - memory limit and cancellation;
  - allocation budgets.

  A small compatibility set of distinct queries is captured from native `v0.21.1` into the
  pipeline fixture.

## Non-goals

- Spilling (change 49) and global early completion across workers (change 46).
- `ORDER BY` after `DISTINCT` (change 45) and `WITH DISTINCT` (change 66).
- Distinct payloads. Native `LogicalDistinct` payloads come from the aggregate
  key-dependency pass, which is still a placeholder. Results are the same without them.
- Distinct keys of types that are not `QUERY`. The binder already rejects them with
  `LBJ-binder-unsupported-types`.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-aggregate`: the keys-only distinct variant of the hash aggregate. It covers
  null-as-value key equality, the per-worker limit cap with early stop, and the distinct
  profile counters.
- `processor/pipeline-runtime`: `Distinct` is implemented. Its pipeline cut, the deferred
  operator list, the "Aggregate plan rejected" scenario, and a distinct native oracle set
  change.
- `benchmark/perf-harness`: a worker that stops before its source is exhausted, at a distinct
  cap or below a `LIMIT`, still emits the morsel event of its last claimed morsel.

## Impact

Affected code and tests:
- `processor`: mapping, the hash-aggregate sink's cap and early stop, profile counters, and
  the `Distinct` contract;
- `main`: oracle, mapping, and placeholder-audit tests, and the
  `benchmark-operator-variants.txt` golden;
- `tools/generate-pipeline-fixtures.py` and `fixtures/native-v47/pipeline/`: native captures;
- `python/src/ladybug4j/errors.py`: the distinct diagnostic leaves the unsupported-feature
  map;
- `docs/not-for-humans/architecture-map.md`: the `LBJ-processor-distinct` row.

Support-matrix delta:
- `Distinct` (`LBJ-processor-distinct`) changes from `PLACEHOLDER` to `IMPLEMENTED`, scoped
  to the key types and the cap above.
- `Aggregate`'s scope text is unchanged.
- `build-manifest.json` is regenerated.
