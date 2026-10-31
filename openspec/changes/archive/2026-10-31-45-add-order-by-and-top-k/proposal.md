# Proposal

Depends on: 44-add-distinct.

## Why

ORDER BY with and without LIMIT is a core read construct. LDBC regression queries q11, q17,
and q19 end in `ORDER BY … DESC LIMIT 1`. Top-k is the native-optimized form chosen when a
LIMIT follows the sort. Binder, planner, and optimizer already produce native-shaped
order-by and top-k plans (`TopKOptimizer`). Only the physical operators are missing:
every plan with an order-by fails at mapping with `LBJ-processor-order-by`.

## What Changes

- **Full sort:** worker-local sorted runs, merged at the result scan. Keys are encoded in
  a byte-comparable form for the order-key types (`BOOL`, `INT64`, `DATE`, `STRING`). The
  encoding uses native null placement, nulls last for ASC and first for DESC, and applies
  ASC/DESC per key. Long strings are tie-broken by a full byte comparison.
- **Top-k:** bounded worker-local buffers that are reduced to `skip + limit` rows and
  filtered against a boundary key. They are merged at the result scan. The optimizer's
  existing top-k plan shape selects it.
- **Tie semantics are a documented contract:** when ordering is not total, any member
  of the semantically valid tied set is correct. Tests and compatibility comparisons
  accept the tie set rather than one native choice.
- **Window semantics:** `SKIP` and `LIMIT` count result rows, after factorization and
  multiplicity are expanded. Unflat payload groups stay factorized in sort state, and
  multiplicity is stored as a row weight.
- **Memory:** run memory is leased from `EXECUTION`. A denied reservation fails with
  `LBJ-processor-memory-limit`, as for aggregates. Spilling sorted runs is change 50,
  through the spill manager of change 48.
- **Reference interpreter:** its descending null placement is corrected to native's (nulls
  first). Today it puts nulls last for both directions.
- **Tests:** keys of every supported type, nulls, mixed directions, ties, `SKIP` and
  `LIMIT` combinations, factorized and multiplied input, multiple workers, memory limit and
  cancellation, and allocation budgets. A native `v0.21.1` compatibility set keeps native
  row order and is compared under the tie contract.

## Non-goals

- External sort (change 50) and sort codegen.
- Order keys of types the binder rejects: native's unorderable types (`NODE`, `REL`,
  `INTERNAL_ID`, nested types) and types that are not `QUERY`. `DOUBLE` ordering (NaN, -0.0)
  arrives with change 64.
- `WITH … ORDER BY` (change 66) and global early completion (change 46).
- Reproducing native top-k's boundary pre-filter on null keys. Native's comparison never
  selects a null, so above its reduction threshold it can drop rows that belong in the
  result. Ladybug4j returns the window of a full sort (design D5).

## Capabilities

### New Capabilities
- `processor/order-by`: sort and top-k semantics, key ordering and null placement, the tie
  contract, window semantics over factorized input, bounded top-k state, memory, and
  profile.

### Modified Capabilities
- `processor/pipeline-runtime`: `OrderBy` is implemented. Its pipeline cut, the deferred
  operator list, result ordering across workers, and an ordered native oracle set change.
- `planner/logical-query`: the reference interpreter orders with native null placement.

## Impact

Affected code and tests:
- `processor`: the order-by and top-k sinks and scans, key encoding and sorting, mapping,
  profile counters, the `OrderBy` contract, and `PhysicalOperatorType.TOP_K_SCAN`;
- `main`: oracle, mapping, placeholder-audit, and client tests, the reference interpreter,
  and the `benchmark-operator-variants.txt` golden;
- `tools/generate-pipeline-fixtures.py` and `fixtures/native-v47/pipeline/`: ordered native
  captures that keep native row order;
- `python/`: the order-by diagnostic leaves the unsupported-feature map, and the tests
  that used `ORDER BY` as their unsupported example switch to an intersect;
- `docs/not-for-humans/architecture-map.md`: the `LBJ-processor-order-by` row.

Support-matrix delta:
- `OrderBy` (`LBJ-processor-order-by`) changes from `PLACEHOLDER` to `IMPLEMENTED`, scoped
  to the order-key types and the window semantics above.
- `build-manifest.json` is regenerated.
