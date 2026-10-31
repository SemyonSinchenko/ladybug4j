# Design

## Context

See `proposal.md` (Why). The current state this design starts from:

- **Binder.**
  - `ProjectionBinder.bindOrderBy` rejects native's unorderable key types (`NODE`, `REL`,
    `RECURSIVE_REL`, `INTERNAL_ID`, nested types, `POINTER`) with native's text, `Cannot
    order by X. Order by T is not supported.`
  - `QueryBinder.requireEvaluableProjection` then rejects keys that are not `QUERY` with
    `LBJ-binder-unsupported-types`.
  - So the order keys that reach the processor are `BOOL`, `INT64`, `DATE`, and `STRING`.
  - `SKIP` and `LIMIT` are non-negative `INT64` literals.
- **Planner.**
  - `LogicalOperator.OrderBy(keys, ascending, skip, limit, child, schema)`. `topK()` is
    `limit.isPresent()`, and `printExpressions()` is native's.
  - `Planner.planProjectionBody` plans the following, each with
    `MultiplicityReducer → Limit` on top when `SKIP` or `LIMIT` is present:
    - `[Aggregate →] [Projection → Distinct →] Projection(projection + missing keys) → OrderBy → Projection`;
    - `OperatorSchemas.orderByFlattens` flattens every key group when the child has more
      than one group, and nothing otherwise.
  - `OperatorSchemas.orderBy` keeps the child's scope. Flat groups merge into one group,
    and each unflat group stays its own group.
  - So an order-by input is one of two shapes:
    - one group, flat or unflat, holding the keys and payloads;
    - several groups whose key groups are flat, and whose payload groups may be unflat.
- **Optimizer.** `TopKOptimizer` folds `Limit → MultiplicityReducer → [Projection →] OrderBy`
  into the order-by's skip and limit, and leaves a skip-only limit alone.
  `RemoveUnnecessaryOrderByOptimizer` drops an order-by under a keyless aggregate. Both are
  implemented and stay untouched.
- **Mapping.**
  - `PhysicalMapper.rejectDeferred` throws `OrderBy.reject` (`LBJ-processor-order-by`, a
    placeholder) for every order-by.
  - `PhysicalOperatorType` has `ORDER_BY(49)`, `ORDER_BY_SCAN(50)`, and `TOP_K(51)`.
  - `OrderBy`'s Javadoc and the `architecture-map.md` row still point to the withdrawn
    stage 22.
- **Models to reuse.**
  - Change 43's sink/scan pair: `HashAggregate` and `HashAggregateScan`, worker
    partitions leased through `ScratchBuffers` from `EXECUTION`, and `VectorLayouts.install`
    for scan output.
  - Change 44's ordinary early end of a sink worker: `MorselTracker.workerFinished`.
  - The `RowBuffer` hash-table layout: bit-packed booleans, int64 string offsets with bytes,
    internal IDs as struct of arrays, and Arrow-polarity validity.
  - The order of `ScalarFunctions.compareBytes`: unsigned bytes, then length.
- **Reference interpreter.** `LogicalPlanInterpreter.order` does a stable sort with nulls
  last for both directions. Descending is wrong against native (D9).
- **Tests that use `ORDER BY` as the unsupported example:** `ClientSessionTest`, and the
  Python `test_bridge_errors.py`, `test_cli_run.py`, and `test_tui_app.py`.

**Native facts used, checked at tag `v0.21.1`.** The `ladybug/` checkout is at
`v0.21.2-103`. `git diff v0.21.1 HEAD` shows no change under `processor/operator/order_by`,
`map_order_by.cpp`, the planner, or the optimizer files below. The order-by parts of
`bind_projection_clause.cpp` read the same at the tag.
- `map_order_by.cpp`:
  - Payloads are every expression in the child's scope. Each key is also a payload
    (`keyInPayloadPos`).
  - With several groups, a payload whose group is unflat is stored as an unflat column.
  - With a limit, the plan is `TopKScan ← TopK(skip default 0, limit)`. Otherwise it is
    `OrderByScan ← OrderByMerge ← OrderBy`.
  - Skip and limit must evaluate as literals.
- `order_by_key_encoder.cpp`:
  - Each key is a null flag byte, `0x00` for a value. A null fills the whole key width with
    `0xFF`.
  - Integers are big-endian with the sign bit flipped. `BOOL` is one byte, and `DATE` uses
    the int32 encoding.
  - `STRING` is 1 + 12 prefix bytes, zero-padded, plus a flag byte that is `0xFF` when the
    string is longer than 12 bytes.
  - `DESC` inverts every byte of the key, the null flag included.
  - So nulls come last ascending and first descending. Probing the released `liblbug` on the
    fixture database confirms both.
  - The 8-byte tuple reference that follows the keys is never compared, so native ties carry
    no order.
- `radix_sort.cpp`, `key_block_merger.cpp`:
  - LSD radix sort per key block, skipping constant byte columns. Long strings with equal
    prefixes are tie-broken by a full comparison from the payload table.
  - Pairwise merges come from a FIFO queue, with the left side winning ties. Tie order
    therefore depends on block and thread timing.
  - Scans are not parallel (`isParallel() == false`).
- `top_k.cpp`:
  - `reduce()` runs once the buffer holds more than `max(5 × 2048, 2 × (skip + limit))`
    rows. It sorts, keeps the first `skip + limit` rows, and records the last one as the
    boundary.
  - `append` pre-filters against the boundary with strict `LessThan` for ascending and
    `GreaterThan` for descending.
  - `TopKBuffer::merge` scans each worker's first `skip + limit` rows into the shared buffer.
- `sort_state.cpp` `PayloadScanner`:
  - Skip and limit are a tuple-index range over sorted key rows.
  - With an unflat payload column, it scans one key row per batch and trims the unflat
    selection to the remaining limit.
- `physical_operator.cpp` names `TOP_K`, `TOP_K_SCAN`, `ORDER_BY`, `ORDER_BY_MERGE`, and
  `ORDER_BY_SCAN`.
  - `OrderByPrintInfo` is `Order By: <keys>, Expressions: <payloads>`.
  - `TopKPrintInfo` appends `, Skip: <n>, Limit: <n>`.

## Goals / Non-Goals

**Goals:**
- Native order for the four order-key types, with native null placement. Window semantics
  over factorized and multiplied input count result rows.
- State that is Arrow-shaped, run-based, and leased from `EXECUTION`, so change 50 can turn a
  sorted run into an Arrow IPC spill file and merge it back without changing the operator.
- Top-k state bounded by the window, not the input.

**Non-Goals:**
- Parallel merge or a parallel result scan. Native's scan is single-threaded as well, and
  the root pipeline after an order-by runs with one worker.
- Matching native's tie order. Native has none (see Context).
- Global early completion when a top-k is satisfied (change 46).
- Any change to binder, planner, or optimizer behavior. Only the test interpreter changes
  (D9).

## Decisions

### D1. Operators and mapping

`PhysicalMapper` maps `LogicalOperator.OrderBy` to a sink and a source:

| Logical | Sink | Source |
|---|---|---|
| no limit | `ORDER_BY` | `ORDER_BY_SCAN` |
| limit | `TOP_K` | `TOP_K_SCAN` (new, code 53) |

- **One class each.** There is one sink class, `OrderBySink`, with an optional top-k bound,
  and one scan class, `OrderByScan`, that applies an optional window. The physical type
  only selects the native name for the explanation and the profile.
- **No `ORDER_BY_MERGE`.** Native's merge pipeline is folded into the scan (D4), as change 43
  folded `AGGREGATE_FINALIZE` into its sink's finalize.
- **Payloads are native's:** every expression in the child's scope, in schema order.
  - Each key refers to its payload column.
  - The scan writes every payload into the parent layout, and the projection above selects.
- **`describe()`** prints `Order By: <keys>, Expressions: <payloads>`, with `, Skip: <s>,
  Limit: <l>` for top-k. Lists are joined by `,` as native's `ExpressionUtil::toString` does.
- **The scan runs with one worker.** `maxParallelism` is 1, so the parent pipeline (always
  the root pipeline until change 66) has one worker. Result order then follows from the
  existing single-worker ordering of the result collector and the hand-off.
- **Mapper checks.** These throw `PlannerInvariantException`, because binding guarantees
  them:
  - every key is `BOOL`, `INT64`, `DATE`, or `STRING`;
  - every payload type has a row-buffer kind;
  - every key group is flat when the input has several groups.
- **Window.**
  - `k = skip + limit` is computed with `Math.addExact`.
  - On overflow the mapper builds the full-sort sink and gives the window to the scan. The
    explanation then shows `ORDER_BY` and `ORDER_BY_SCAN` with the window's skip and limit.
  - Native would use a top-k with an unsigned sum. The result is the same, and no realistic
    input reaches 2^63 rows.
  - A skip-only plan keeps its `Skip` operator above the scan, in the single-worker root
    pipeline.
- **Contract.**
  - `ProcessorContracts.ORDER_BY` becomes an `IMPLEMENTED` entry (`LBJ-processor-order-by`)
    with `IMMUTABLE_PLAN`, `EXECUTION_GLOBAL`, and `WORKER_LOCAL` ownership and a scoped
    `supportedScope`.
  - `OrderBy.reject` and its `rejectDeferred` branch are deleted. `OrderBy` stays the
    located contract class with no instances, with Javadoc naming the operators.
  - The stage-22 references in the Javadoc and the `architecture-map.md` row are replaced.

- *Alternative:* separate top-k and sort classes, as native has. Rejected. They share
  storage, encoding, sorting, and scanning, and differ only by the reduction and the
  boundary filter (D5).
- *Alternative:* a separate merge pipeline, mirroring `ORDER_BY_MERGE`. Rejected. Merging
  W ≤ `maxThreads` runs on the fly in the single-threaded scan costs `log W` comparisons per
  row. It materializes nothing, and change 50's external merge has the same shape.

### D2. Sorted run layout

Each worker appends rows to its own run builder.

**Payload columns.** Every payload of a flat group is a column in the `RowBuffer`
hash-table layout. Columns are stored in chunks of 2048 rows that grow by whole chunks.

**Factorized columns.** With several groups, each unflat payload group is a factorized
column group:
- one int64 range-offset column per row, which is the Arrow `large_list` offsets layout;
- a child chunk list holding that group's columns for the row's selected tuples.

A row of input batch `b` is one tuple of the flat groups together with, for each unflat
payload group, the range of its selected tuples. With a single group, every selected tuple
is a row, and there are no factorized columns.

**Weight column.** An int64 column holds the result-set multiplicity of the row's batch.
Rows of a batch with multiplicity 0, or whose unflat group selects nothing, are not stored
(native appends `multiplicity` times; a weight preserves multiplicity without copies).

**Key records.** A fixed-width key-record column holds each row's encoded keys (D3)
followed by an 8-byte little-endian row number within the run. Sorting moves key records
only; payload, factorized, and weight columns stay in append order and are addressed
through the row number.

Every column is leased from `EXECUTION` through `ScratchBuffers` on the query governor.
Growth is by whole chunks, and the record column doubles. A sealed run is immutable, so
change 50 can write its columns as Arrow record batches (payloads, weights, and records as
a fixed-size binary column) and read it back for the merge.

- *Alternative:* sort full rows, as native's factorized table plus key blocks do. Rejected.
  Moving 8-byte references plus keys is cheaper than moving wide payloads, and the
  Arrow-shaped columns stay untouched for spilling.
- *Alternative:* flatten unflat payload groups into rows. Rejected, because sorting does
  not need it. Tuples sharing a key row stay adjacent in every valid order, so flattening
  is hidden materialization.

### D3. Byte-comparable key encoding

For each key, in key order:

| Type | Bytes after the null byte |
|---|---|
| `BOOL` | 1: 0 or 1 |
| `INT64` | 8: big-endian, sign bit flipped |
| `DATE` | 4: big-endian int32 days, sign bit flipped |
| `STRING` | 12 prefix bytes, zero-padded, then 1 length byte `min(length, 13)` |

The null byte is `0x00` for a value. A null fills the key's whole width with `0xFF`. For a
descending key, every byte of the key is inverted, the null byte included. Unsigned
lexicographic comparison of records then gives the order of `processor/order-by`, with one
exception: two strings longer than 12 bytes with equal prefixes. Only in that case is the
full byte comparison needed (D4).

The string length byte is a deliberate divergence from native's `0x00`/`0xFF` flag. It
orders short strings that differ only in trailing `\0` bytes (`"a"` < `"a\0"`), which native
leaves tied. Every Ladybug4j order is one of native's valid arrangements.

Encoding is a per-batch kernel per key type: dispatched once per batch, then a primitive
loop over the selected positions with bulk big-endian stores. There is no per-row dispatch
or allocation.

### D4. Sorting and merging

**Per-run sort.**
- The sort is LSD radix over the record's key bytes, using a scratch record column of the
  same size leased from `EXECUTION`. Byte columns that are constant over the run are
  skipped, as native does.
- Runs of at most 64 rows use insertion sort instead.
- The radix pass is stable, so with one worker, ties keep their append order. That
  satisfies "Single-worker order is stable across runs".
- **Long-string tie-break.** After radix sorting, a linear pass finds the maximal ranges
  of equal encoded keys that contain a string key with length byte 13. Each range is
  sorted in place by an allocation-free binary insertion sort. Its comparator compares the
  full strings from the payload columns for those keys, then the remaining encoded bytes.
  Such ranges are rare, because equal 12-byte prefixes are needed.

**Merge at the scan.**
- A full sort produces one sealed run per worker, which the worker sorts in `combine()`.
  Finalize only publishes the runs, ordered by worker index.
- The scan merges the runs with a loser tree over primitive cursor arrays. It compares
  records with `MemorySegment.mismatch`, and long-string equal ranges with the same full
  comparator.
- Ties across runs go to the lower worker index. With one worker there is one run, so
  results are deterministic.
- The scan releases each run once its cursor is exhausted.
- Multi-run builders, which change 50 needs under pressure, are a list of sealed runs per
  worker. This change seals exactly one, and the merge already takes any number.

- *Alternative:* `Arrays.sort` over an index array with a comparator. Rejected: it boxes, or
  needs `Integer[]`, allocates per comparison through lambdas, and breaks the "no object per
  row" budget.

### D5. Top-k bound, reduction, and boundary filter

**Reduction.** The top-k sink uses the same builder with `k = skip + limit` and threshold
`T = max(10 240, 2k)` rows, native's `reduce()` constants.
- After an appended batch takes the builder above `T`, the worker reduces: it sorts the
  run, keeps the first `k` rows, and compacts them into a fresh run, releasing the old one.
- It then records the `k`-th row's encoded key, and the full strings when that key's
  length byte is 13, as the boundary.
- The compaction copies at most `k` rows of internal state and is counted under the new
  profile metric for reductions (D8). It is not a result copy.

**Boundary filter.** While a boundary exists, the encoding kernel compares each new row's
record prefix with it.
- A row whose key orders at or after the boundary is not stored, which the tie contract
  allows: `k` rows at or before it are already kept.
- Equal encoded keys with a long-string tie fall back to the full comparison.
- Nulls are ordinary bytes in the encoding, so the filter never drops a null row that
  belongs in the window.
- This is a deliberate divergence from native. Native's `selectComparison` never selects a
  null, so above `T` rows native can drop such rows. On the fixture database this is
  unreachable, because no top-k input reaches 10 240 rows. The maintainer decides whether to
  report it upstream.

**Combine.** `combine()` reduces the final run to `k` rows and publishes it. The scan
merges at most W × `k` rows.

**Limit 0.**
- `k = 0` stores nothing.
- The worker stops pulling its input after the first batch, through change 44's ordinary
  end path: combine, `workerFinished`, and close.
- The scan emits nothing.

**Memory.** Peak per worker is `T` rows plus one input batch, the bound in the spec.

### D6. The window at the scan

The scan keeps a remaining skip and a remaining limit, both counted in result rows.

**Row weight.** A stored row's weight is its weight column times the product of its
factorized ranges' lengths.
- A row whose weight lies entirely inside the skip is passed over without reading its
  payloads.
- A row inside the window is emitted whole.

**Batches.**
- Flat-only rows are written into a batch of up to 2048 output rows. A row with weight `w`
  is written `w` times, which is the result-boundary copy native makes too.
- A row with factorized ranges is emitted as its own batch, as in native. The flat chunk
  holds the row, each unflat chunk holds its range, and the result-set multiplicity is the
  row's weight.

**Cut rows.** A row that a window edge cuts is emitted as the smallest number of batches
that cover exactly its tuples inside the window:
- with one unflat group, a partial range selection, then full copies as multiplicity, then
  a partial range selection;
- with several unflat groups, the cut tuple range is split in odometer order into batches
  in which the outer groups are fixed, flat at a single selected position, and the
  innermost group holds a contiguous range.

At most two rows per query are cut, so this costs a bounded number of extra batches and
copies no data.

This counts native's skip in result rows. Native's `PayloadScanner` counts key rows for the
skip and tuples for the limit. A skip that cuts an unflat payload row would differ there,
but native's planner flattens before a top-k in the plans the fixture exercises (the probe
of the window scenario shows `FLATTEN` before `TOP_K`). The spec states Cypher row
semantics.

### D7. Memory, cancellation, and the spill point

- Every allocation (columns, records, scratch, compaction targets, and scan output layouts)
  goes through the query governor in `EXECUTION`.
- A denial surfaces as `LBJ-processor-memory-limit` through the existing
  `MemoryLimitExceededException` path, and closes the builders.
- No spillable-consumer API exists yet. Change 48 adds the spill request in the governor's
  denied-reservation path, and change 50 makes a sealed run the spill unit (D2, D4).
- The sink checks cancellation once per batch, like `HashAggregate.LocalState.execute`. The
  radix sort checks it once per pass and per 64 Ki tie-range rows, and the scan once per
  emitted batch.
- Failure and cancellation release runs through the owners' close path.

### D8. Profile

New `QueryProfile.Metric` entries, merged like the aggregate counters:

| Metric | Meaning |
|---|---|
| `ORDER_BY_INPUT_ROWS` | rows offered to the sink, by weight |
| `ORDER_BY_ROWS_STORED` | rows stored, including those later dropped by a reduction |
| `ORDER_BY_RUNS` | sealed runs published |
| `ORDER_BY_STATE_BYTES` | peak state bytes |
| `TOP_K_REDUCTIONS` | reductions run |
| `TOP_K_BOUNDARY_REJECTED` | rows the boundary filter rejected |

Rows emitted are the scan's existing `OUTPUT_ROWS`. With limit 0, input-side counters
depend on worker count, as they do below a `Limit`.

### D9. Reference interpreter

`LogicalPlanInterpreter.order` flips the null comparison together with the value comparison
for a descending key, which gives native's null placement. Its stable sort keeps input order
for ties. `NaiveMatcher` reuses it.

The `planner/logical-query` delta pins this. Existing goldens and tests that rely on the old
placement are listed by running the planner and main tests, and are corrected. Today no
golden orders a nullable key descending.

### D10. Native compatibility set

New `order-*` entries in `tools/generate-pipeline-fixtures.py` are captured with the
released `liblbug` `v0.21.1` C API on the benchmark fixture database. Native row order is
kept.

**Manifest fields.** An ordered entry carries:
- `"ordered": [{"column": i, "descending": bool}, …]`: the result columns of its keys;
- optionally, `"full": "<entry>"`: the same query without `SKIP` and `LIMIT`.

`canonical()` and `coverage()` exempt ordered entries from canonical sorting. `coverage()`
checks that native's rows are ordered by the declared keys.

| Entry | What it covers |
|---|---|
| `order-ldbc-q11`, `-q17`, `-q19` | LDBC top-k shapes; q17 and q19 are empty on this fixture |
| `order-ldbc-q11-full` | q11 without `LIMIT`, many ties |
| `order-int64-desc` | `RETURN p.ID ORDER BY p.ID DESC` |
| `order-string-ties` | `RETURN p.firstName, p.ID ORDER BY p.firstName` |
| `order-nullable-asc`, `-desc` | `p.birthday`, nulls last and first |
| `order-mixed-directions` | `ORDER BY p.gender, p.birthday DESC` |
| `order-bool-expression` | `RETURN p.ID < 1000100 AS young, p.ID ORDER BY young, p.ID DESC` |
| `order-long-strings` | `MATCH (t:Tag) RETURN t.url ORDER BY t.url LIMIT 15`, with prefix ties among `http://tag/1xx`, plus its `-full` |
| `order-factorized-knows` | `MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID ORDER BY a.ID` |
| `order-factorized-window` | the spec's window-inside-an-unflat-group query, plus its `-full` |
| `order-skip-limit`, `-full` | `RETURN p.lastName, p.ID ORDER BY p.lastName SKIP 5 LIMIT 7` |
| `order-skip-only` | `ORDER BY p.ID SKIP 245` |
| `order-limit-zero` | `ORDER BY p.ID LIMIT 0` |
| `order-over-aggregate` | `RETURN p.firstName, COUNT(*) AS c ORDER BY c DESC, p.firstName LIMIT 4` |
| `order-over-distinct` | `RETURN DISTINCT p.lastName ORDER BY p.lastName DESC LIMIT 5` |
| `order-empty` | `WHERE p.ID < 0 … ORDER BY p.ID` |

**Comparison in `NativeOracleTest`**, with 1 and 4 workers:
1. our rows are ordered by the declared keys;
2. the sequence of key tuples equals native's;
3. within each tied run not cut by the window, the row multisets are equal;
4. in a run the window cuts, our rows are a subset of that run in the `full` entry.

The test also asserts the entry list, as it does for `agg-*` and `distinct-*`.

### D11. Fragment equivalence and goldens

- `BenchmarkFragmentEquivalenceTest.DEFERRED` drops `ORDER_BY`, because the interpreter
  orders. Order-by fragments in the LDBC plans all sit above an aggregate, which stays
  deferred, so in practice no new fragment runs.
- The golden `benchmark-operator-variants.txt` changes `ORDER_BY(TOP_K)` to implemented in
  q11, q17, and q19.
- `ProposalPlaceholderAuditTest` drops its order-by row.
- `PhysicalMappingTest` drops `ORDER_BY` and `ORDER_BY(TOP_K)` from the deferred map, and
  rewrites "Aggregate plan rejected" over an intersect.
- The client and Python tests that used `ORDER BY` as their unsupported example use the
  intersect triangle of `ReadOnlyApiTest`.

### D12. Evidence

- **Allocation budget.** A `ThreadMXBean` test modelled on `AggregateAllocationTest` covers:
  - the sink with all four key types plus an unflat payload group;
  - the sort;
  - the top-k boundary filter;
  - the scan.

  Each stays within `BATCH_SHELL_BUDGET_BYTES` multiples. Governor allocations happen only at
  chunk and scratch growth.
- **One smoke JMH case.** The `smoke` preset with the GC profiler: a full sort of 1 M
  `INT64` rows and a top-10 over the same input, reporting time and allocation per
  operation with the exact scope. This records that radix sorting is not pathologically
  slow. It is not a benchmark conclusion. There is no Vector API kernel and no
  kernel-decision record.

## Risks / Trade-offs

- [Single-threaded scan and merge limit throughput of large sorts] → This is native's
  shape. Sorting stays parallel per worker, and a parallel merge is a later, measured
  change.
- [LSD radix cost grows with key width; one string key is 14 bytes] → Constant byte columns
  are skipped. Change 47's profiles show whether an MSD or comparison fallback is needed.
- [Insertion sort over long-string tie ranges is quadratic on adversarial data, such as many
  long strings with an identical 12-byte prefix] → It is bounded by tie-range size and checks
  cancellation. A binary-insertion and merge hybrid on primitive arrays can replace it
  without changing the layout if a profile shows it.
- [Divergence from native top-k on null boundaries (D5) and from native skip counting over
  unflat payloads (D6)] → Both follow the specified semantics, are unreachable on the
  fixture, and are listed for the maintainer.
- [Native oracle ties] → They are compared under the tie contract, never by exact rows
  (D10).
