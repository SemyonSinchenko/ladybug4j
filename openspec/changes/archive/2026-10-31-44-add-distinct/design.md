# Design

## Context

See `proposal.md` (Why). The current state this design starts from:

- **Planner.**
  - `LogicalOperator.Distinct(keys, skip, limit, child, schema)` puts its keys into one new
    group (`OperatorSchemas.distinct`, `insertToGroupAndScopeMayRepeat`).
  - `Planner.planProjectionBody` plans `RETURN DISTINCT` as a projection followed by the
    distinct. An aggregate, when present, sits below the distinct.
  - `OperatorSchemas.distinctFlattens` is native `FlattenAll` over the keys' dependent
    groups. Every key group is therefore flat at the distinct's input, so each input batch
    carries one key tuple, as in native.
- **Optimizer.**
  - `LimitPushDownOptimizer` records `skip` and `limit` on the distinct when the limit is a
    literal and `skip + limit` does not overflow. A skip without a limit records nothing.
  - `RemoveUnnecessaryDistinctOptimizer` bypasses a distinct whose keys are unique over a
    single-table scan chain.
  - Both are implemented; this change does not touch them.
- **Binder.** `QueryBinder.requireEvaluableProjection` rejects `DISTINCT` keys that are not
  `QUERY` with `LBJ-binder-unsupported-types`, after the `RESULT` gate of change 42.1.
  Distinct keys are therefore `BOOL`, `INT64`, `DATE`, `STRING`, or `INTERNAL_ID`.
- **Mapping.** `PhysicalMapper.rejectDeferred` throws `Distinct.reject`
  (`LBJ-processor-distinct`, a placeholder) for every distinct. Its Javadoc and the
  `architecture-map.md` row still point to a withdrawn stage.
  `PhysicalMapper.aggregate` builds the `HashAggregate` sink and the `HashAggregateScan`
  source of change 43 from keys and `AggregateSpec`s.
- **Change 43 operator.**
  - `HashAggregate.LocalState.execute` pulls its input in a `while (input.getNextTuple())`
    loop.
  - `WorkerPartitions.findOrAppend` de-duplicates through the bounded directory and counts
    the entries inserted since the last reset in `inserted`.
  - Combine publishes the partitions, finalize publishes runs, and the scan merges, emits,
    and releases one partition per morsel.
  - A table with zero state bytes is already in use: every `DISTINCT` aggregate table is
    one.

**Native facts used, checked at tag `v0.21.1`:**
- `map_distinct.cpp` `PlanMapper::mapDistinct` sets the cap:
  - `limitNum = limit`, plus `skip` when present;
  - `UINT64_MAX` (no cap) when there is no limit, when `skip ≥ UINT64_MAX − limit`, or when
    the sum is 0.
- `map_aggregate.cpp` `createDistinctHashAggregate` calls `createHashAggregate(keys,
  payloads, {} /* aggregates */, …)`: a distinct is a `HashAggregate` with its
  `HashAggregateScan`.
- `hash_aggregate.cpp` `HashAggregate::executeInternal`: after each appended batch, `if
  (localState.aggregateHashTable->getNumEntries() >= limitNumber) break;`. The check uses
  the worker-local table, which a full-table merge (`mergeIfFull`) empties. Only that worker
  stops.
- `HashAggregatePrintInfo::toString` appends `", Distinct Limit: " + limitNum` when the cap is
  set.
- `limit_push_down_optimizer.cpp`: the cap is set only for a literal limit whose `skip +
  limit` does not overflow. The limit operator above stays.
- `logical_distinct.cpp`: `getGroupsPosToFlatten` is `FlattenAll` over keys and payloads.
  Payloads come only from the aggregate key-dependency pass.

## Goals / Non-Goals

**Goals:**
- Native distinct results for the `QUERY` key types, with any number of workers, partitions,
  and directory resets. This reuses change 43's sink, runs, and scan with zero state
  columns, so changes 48 and 49 spill a distinct and an aggregate the same way.
- Native per-worker early stop at the cap, ending through the ordinary sink path.

**Non-Goals:**
- Global early completion (change 46). A stopped worker does not stop other workers or the
  source.
- Distinct payloads, and a faster path for the one-tuple-per-batch input that `FlattenAll`
  produces. Native has the same input shape. Batched unflat distinct keys would be an
  optimizer change.
- Any change to optimizer passes, the binder gate, or result ordering beyond the existing
  "Result ordering" requirement.

## Decisions

### D1. Mapping: a hash aggregate without aggregates

`PhysicalMapper` maps `LogicalOperator.Distinct` the way native `createDistinctHashAggregate`
does. `aggregate(...)` is split into:
- a shared `hashAggregate(keys, specs, cap, child, layout)`, which builds the
  `HashAggregate` sink and `HashAggregateScan` source;
- the aggregate mapping, which computes the `AggregateSpec`s and calls it;
- a new `distinct(...)`, which calls it with an empty spec list and the cap of D2.

The output keys are the distinct schema's single group. A key repeated in the projection,
`RETURN DISTINCT p.ID AS a, p.ID AS b`, keeps one output slot, as for aggregates. It is
hashed and compared once per occurrence, as native does with repeated keys. That costs a
second hash of an equal value and changes no result.

There is no new physical operator type. The explanation and the profile use `AGGREGATE` and
`AGGREGATE_SCAN`, as native does. `HashAggregate.describe()` appends ` distinctLimit=<cap>`
when a cap is set, which is native's `Distinct Limit`.

`rejectDeferred` no longer rejects `Distinct`. It checks, as a `PlannerInvariantException`,
what binding guarantees: every key is a `QUERY` type, through the same helper that
`requireAggregate` uses for group keys.

`ProcessorContracts.DISTINCT` becomes an `IMPLEMENTED` entry, `LBJ-processor-distinct`, with
`IMMUTABLE_PLAN`, `EXECUTION_GLOBAL`, and `WORKER_LOCAL` ownership and a scoped
`supportedScope`. `Distinct.reject` is deleted. `Distinct` remains the located contract class
with no instances, as `Aggregate` is after change 43, and its Javadoc names the operators it
maps to. The withdrawn-stage references in `Distinct`'s Javadoc and in the
`architecture-map.md` row are replaced.

- *Alternative:* a dedicated `Distinct` sink over `HashTable` that skips the
  `AggregateWorker` machinery. Rejected. It would give change 49 a second sink and scan to
  spill, and with zero aggregates the shared path already reduces to `findOrAppend` plus
  publish.

### D2. The cap and the early stop

The mapper computes the cap from `Distinct.skip()` and `Distinct.limit()` with native's rule:
- no limit means no cap;
- otherwise `cap = limit + skip`, with `Math.addExact`, because the optimizer already
  declined overflowing sums, so an overflow is a `PlannerInvariantException`;
- a cap of 0 means no cap.

The cap is immutable configuration of `HashAggregate`, and `OptionalLong.empty()` for every
aggregate.

`WorkerPartitions` gains `long entriesSinceReset()`, which returns its existing `inserted`
counter. `HashAggregate.LocalState.execute` checks, after `consume()` of each batch, whether a
cap is set and `entriesSinceReset() >= cap`. If so, it records `AGGREGATE_LIMIT_STOPS` and
leaves the loop. This is native's check, with the bounded directory in place of native's
local table: both count distinct entries since the worker's last flush or reset.

Why this is correct: every entry since the last reset is a distinct key. A stopped worker
therefore holds at least `cap` distinct groups. The merged result has at least `min(cap,
total distinct)` groups, and the limit above takes `skip` and `limit` rows from distinct
groups.

The check reads a worker-local `int` once per batch, outside the per-row loop. It adds no
allocation, no volatile read, and no shared state.

When the directory resets within a batch, or before the count reaches the cap,
`entriesSinceReset()` falls. The worker then simply stops later or not at all. A cap above
half the directory capacity (`aggregateDirectorySlots / 2`, `2^15` by default) never stops a
worker, just as native's check stops nothing after its local table merges. The cap is never
used to size the directory.

- *Alternative:* count every entry the worker appended, `appendedEntries()`. Rejected,
  because entries of different runs may hold the same key, so the stop could come before
  `cap` distinct groups exist.
- *Alternative:* a shared atomic count of groups across workers. Rejected. It needs
  cross-worker de-duplication to be correct, and global stopping belongs to change 46.

### D3. Ending early through the ordinary sink path

Leaving the loop is an ordinary end of `execute()`. The task then runs `combine()` and
`close()` exactly as after exhaustion, which publishes the partitions and closes the child
operators' local states.

It requires two things, which the tests check (task 3.2):
- **Child states close mid-morsel.** Page pins, CSR continuations, and scan leases of an
  unfinished morsel are released by the close path that cancellation already uses. This needs
  no runtime support: the `Limit` operator already ends a worker's pull before its source is
  exhausted.
- **The morsel tracker closes the open morsel.** This one needed a runtime fix. Before this
  change only a source's own exhaustion (`MorselTracker.sourceExhausted()`) committed a
  worker's last morsel. A worker that stopped early, a sink at the cap or a streaming root
  pipeline below a `LIMIT`, never committed the events of its open morsel, which broke the
  existing "Pipeline, worker, and morsel events" requirement: one event per claimed morsel.
  Both task types now call `MorselTracker.workerFinished()` when a worker's run ends normally,
  after the sink's `combine()` in `Task` and after the root sink finishes in `StreamingTask`.
  It commits the open morsel, if any, and does nothing after `sourceExhausted()`. A worker
  that fails or is cancelled commits nothing more, as before. The maintainer chose to fix the
  streaming path in this change as well, so the delta adds an early-stop scenario to that
  requirement.

Unclaimed morsels stay with the source and are never claimed. The "Source-owned morsels"
exact-once rule is about duplicates and still holds. Cancellation and failure keep their
paths: a stopped worker has already combined and is closed with the task like any finished
worker.

### D4. Profile

`QueryProfile.Metric.AGGREGATE_LIMIT_STOPS` is a new per-operator counter: the number of
workers that stopped at the cap. It is merged like the other aggregate counters. The other
aggregate counters keep their meaning: `AGGREGATE_INPUT_ROWS`, `AGGREGATE_ENTRIES`,
`AGGREGATE_RESETS`, `AGGREGATE_GROUPS`, `AGGREGATE_MERGED`, and `AGGREGATE_STATE_BYTES`. The
last one is the key and hash bytes, since there are no state columns.

With a cap, input-side counters (input rows, morsels, batches) depend on worker count and
scheduling, as they already do below a `Limit`. The "Profile independent of worker count"
tests keep using uncapped plans.

### D5. Native compatibility set

New `distinct-*` entries in `tools/generate-pipeline-fixtures.py` `QUERIES` are captured with
the released `liblbug` `v0.21.1` C API on the benchmark fixture database. Property names, and
which properties hold nulls, are verified against the fixture catalog and data before
capture.

| Entry | What it covers |
|---|---|
| `distinct-ldbc-q05` | LDBC q05: two string keys, capped by `LIMIT 10` |
| `distinct-ldbc-q07`, `-q08`, `-q10` | LDBC q07, q08, q10 |
| `distinct-single-string` | `MATCH (p:Person) RETURN DISTINCT p.gender;` |
| `distinct-multi-key` | a string and a date key over `Person` |
| `distinct-nullable` | a key over a property the fixture data holds nulls in |
| `distinct-factorized-knows` | `MATCH (a:Person)-[:knows]->(b:Person) RETURN DISTINCT a.gender, b.gender;` |
| `distinct-over-aggregate` | `MATCH (p:Person) RETURN DISTINCT p.gender, COUNT(*);` |
| `distinct-empty` | the spec's empty-input query |
| `distinct-capped` | `MATCH (p:Person) RETURN DISTINCT p.firstName SKIP 2 LIMIT 3;` |
| `distinct-capped-uncapped` | the same query without `SKIP` and `LIMIT`, for the subset check |

The manifest marks each capped entry with the name of its uncapped entry. For q05, whose
uncapped form is not a regression query, an uncapped entry `distinct-ldbc-q05-uncapped` is
captured as well.

`NativeOracleTest` compares:
- an uncapped entry, as a multiset over 1 and 4 workers;
- a capped entry by its row count, pairwise-distinct rows, and inclusion in the uncapped
  entry's rows. Native's choice of rows under a limit without `ORDER BY` is not a contract.

The test also asserts the entry list, as it does for `agg-*`.

### D6. Fragment equivalence

`BenchmarkFragmentEquivalenceTest.DEFERRED` keeps `DISTINCT`, as it kept `AGGREGATE` in
change 43, because the row reference interpreter has no distinct. Whole distinct queries are
covered by the native oracle (D5) and by unit tests. The golden
`benchmark-operator-variants.txt` changes `DISTINCT` to implemented in q05, q07, q08, and q10.

### D7. Evidence

- **Allocation budget.** A `ThreadMXBean` allocation-budget test covers the distinct sink:
  flat string and internal-ID keys at one tuple per batch, the shape `FlattenAll` gives, and
  an unflat key batch from a hand-built result set. The early-stop check is included. The
  test extends change 43's `AggregateAllocationTest`.
- **No JMH case.** This change reuses the measured aggregate path and adds one counter
  compare per batch. Performance is not its point.

## Risks / Trade-offs

- [One tuple per batch makes a large distinct slow, as in native] → This is the native plan
  shape, so results and plans stay native. Batched distinct input would be an optimizer
  change, and change 47's profiles will show whether it matters.
- [A cap above half the directory never stops early] → Results are unaffected, and native has
  the same limit through its local table merge. The stop count in the profile makes this
  visible.
- [Early stop makes input counters depend on worker count] → This is documented in D4. The
  worker-independence tests use uncapped plans, and the result multiset is the contract, as
  it is for `Limit`.
- [The native oracle under a limit picks arbitrary rows] → Capped entries are compared by
  count, distinctness, and inclusion (D5), never by exact rows.
