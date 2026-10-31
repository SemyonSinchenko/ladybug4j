# Design

## Context

See `proposal.md` (Why). The current state this design starts from:

- **Planner.** `LogicalOperator.Aggregate(keys, aggregates, child, alternatives, schema)` puts
  keys and aggregates into one new unflat group (`OperatorSchemas.aggregate`).
  `OperatorSchemas.aggregateFlattens` applies FlattenAllButOne over key groups, so at most one
  key group stays unflat. It also flattens a `DISTINCT` aggregate's argument group when that
  group is unflat and differs from the kept key group, as native `LogicalAggregate` does.
  There are no dependent keys: `AggKeyDependencyOptimizer` is a placeholder pass.
- **Mapping.** `PhysicalMapper.rejectDeferred` rejects `Aggregate` with
  `LBJ-processor-aggregate` before any construction. `PhysicalMapper.accumulate` is the
  template for "sink in a child pipeline, scan source in the parent". `FactorizedTableScan`
  hands out morsels through an atomic cursor.
- **Functions.** `FunctionRegistry` has only `COUNT` and `COUNT_STAR`. Other native aggregate
  names fail with `LBJ-function-unsupported-builtin`.
  `AggregateFunctionExpression.nullable()` is hard-coded `false`. The only kernel is
  `function.aggregate.CountInputs`, a multiplicity-weighted count with checked overflow.
- **Hash table (change 36).** `HashTable` gives worker partitions (lazily created chunk lists,
  hash bits 52–59), zeroed per-entry state bytes, `NullKeys.EQUAL`, per-partition merge
  without copying, and `releasePartition`. Change 36's design leaves insert-or-find and
  pre-aggregation directories to this change. Its lookups exist only after `finalizeState`.
- **Types.** `QUERY` types are `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`. Change
  42.1 adds `INT128` as a `RESULT` type with a 16-byte layout. `DOUBLE` can be collected and
  exported.
- **Memory.** Every reservation goes through the query `MemoryGovernor` from `EXECUTION`, and
  a denial surfaces as `LBJ-processor-memory-limit`. No spillable-consumer API exists; it
  belongs to change 48.

**Native facts used, checked at tag `v0.21.1`:**
- `aggregate_function.cpp` `appendSumOrAvgFuncs`: `SUM` over a signed integer returns
  `INT128`; `AVG` returns `DOUBLE`.
- `min_max.cpp`: MIN/MAX accept the comparable types and return the input type; there is no
  `INTERNAL_ID` overload.
- `map_aggregate.cpp`:
  - grouped → `HashAggregate` / `HashAggregateFinalize` / `HashAggregateScan`;
  - ungrouped → `SimpleAggregate` and its finalize and scan;
  - multiplicity chunks are the unflat chunks that are neither a key chunk nor the
    argument's chunk.
- `writeAggResultWithNullToVector` (SUM/AVG/MIN/MAX) versus `…WithoutNull…` (COUNT,
  COUNT_STAR).
- `SimpleAggregateSharedState` always emits one row; `HashAggregateSharedState` emits none
  for empty input.
- Multiplicity: COUNT adds `m · validRows`; SUM and AVG add the value `m` times; MIN/MAX ignore
  `m`; distinct aggregates use multiplicity 1.
- Null group keys hash to `NULL_HASH` and match each other.
- Overflow: `Int128_t::Add` throws `"INT128 is out of range: cannot add."`, prefixed by
  `OverflowException` with `"Overflow exception: "`.
- `avg.h` finalize: `Int128_t::cast<long double>(sum) / Int128_t::cast<long double>(count)`.
  `CastInt128ToFloating` computes `high · (long double)UINT64_MAX + low` for `high ≠ −1`, and
  `−(UINT64_MAX − low) − 1` for `high = −1`.
- String order (`string_t.cpp`): `memcmp` over the shared prefix, then length.

## Goals / Non-Goals

**Goals:**
- Native results for the functions and types in the proposal, grouped and ungrouped, with
  factorized input.
- An operator whose state, runs, and merge are already the units that changes 48 and 49 will
  spill, so spilling adds code and does not restructure the operator.
- Parallel result emission: each partition is merged by whichever worker takes it.

**Non-Goals:**
- Spilling, spill requests, and consumer registration (48 and 49).
- Dependent keys, and the native `PackedFilteredCount` special case.
- Aggregate code generation (81).
- Order of output groups beyond the existing "Result ordering" requirement: with one worker,
  repeated runs give the same order.

## Decisions

### D1. Operators and mapping

`PhysicalMapper` maps `LogicalOperator.Aggregate` following the `accumulate` template:

- **With keys:** a `HashAggregate` sink ends the child pipeline, and a `HashAggregateScan`
  source starts the parent pipeline.
- **Without keys:** `SimpleAggregate` and `SimpleAggregateScan` play the same roles.

Native's separate finalize operators are folded into the sink's `OperatorSharedState.finalizeState`.
The explanation prints the native operator names. `Aggregate.reject` and the `AGGREGATE`
placeholder entry are replaced by an `IMPLEMENTED` entry, `LBJ-processor-aggregate`, with
`EXECUTION_GLOBAL` and `WORKER_LOCAL` ownership. `Distinct` keeps its placeholder.

The mapper computes, per aggregate:
- the argument's chunk position, or none for `COUNT_STAR`;
- its multiplicity chunks: the unflat chunks of the input result set that are neither the
  key chunk nor the argument's chunk, as native `map_aggregate.cpp` does.

These are immutable operator configuration.

### D2. Aggregate kinds, state columns, and kernels (`function.aggregate`)

`AggregateKind { COUNT_STAR, COUNT, SUM, AVG, MIN, MAX }` is a plain enum, not a contract
type. Each kind declares its state columns, all in the Arrow-compatible execution layout and
stored per entry in the hash table's state region as a struct of arrays per chunk:

| Kind | State columns | Result |
|---|---|---|
| `COUNT_STAR`, `COUNT` | `int64` count | the count, never null |
| `SUM` | `int128` sum + validity ("seen") | `INT128`, null if unseen |
| `AVG` | `int128` sum, `int64` count | `DOUBLE`, null if count is 0 |
| `MIN`/`MAX` fixed width | input-width value + validity | input type, null if unseen |
| `MIN`/`MAX` `STRING` | 16-byte Arrow `Utf8View` view + validity | `STRING`, null if unseen |

Only change 36's state *bytes* are in the hash-table spec. This change gives them columns by
defining `stateBytes` as the sum of the per-kind widths, with column offsets fixed at
construction. Change 36 already keeps the state region per chunk, so each state column is a
contiguous little-endian array within a chunk.

**String MIN/MAX** use the Arrow `Utf8View` view layout. A value of at most 12 bytes is inline
in the view. A longer value stores a 4-byte prefix plus `(buffer index, offset)` into an
append-only byte store owned by the entry's worker partition. An improving value is appended
and the view is rewritten, so the old bytes become garbage, as in native's overflow buffer.
The store is part of the partition and is released and spilled with it. Garbage bytes are
counted in the profile.

- *Alternative:* `large_utf8` state. Rejected, because it is append-only by offset and cannot
  be updated in place.

**Kernels.** There is one update method per kind and argument physical type. Each runs over a
batch, given entry handles, an argument view with its selection, and a multiplicity. It
dispatches once per batch, with no per-row interface call. Variants:
- `updateEach`: one entry per selected position;
- `updateAll`: every selected argument into one entry;
- `combine`: merge one entry's state into another.

`COUNT` reuses `CountInputs`. Overflow from a count product or the 128-bit sum raises
`AggregateOverflowException`, mapped to `LBJ-processor-aggregate-overflow` (D9).

**SUM with multiplicity** adds `value · m` as one checked 128-bit multiply-add
(`Math.multiplyHigh`) instead of native's `m` repeated adds. The result is identical whenever
native succeeds. Native could fail on an intermediate partial sum that a single product
avoids only when the running sum mixes signs near `±2^127`. That needs more than 2^64 adds,
so the difference cannot be reached.

### D3. Insert-or-find with a bounded worker directory (`HashTable`)

`WorkerPartitions` gains `findOrAppend(keys, keyFlat, hashes, tuples, count, long[] entriesOut)`:

- **The directory.** It is a worker-local, open-addressing table of `long` words, `tag << 48 |
  (handle + 1)`. A handle is `partition << 48 | reference`, as in change 36. The table has a
  fixed capacity of `aggregateDirectorySlots`, a power of two leased once from `EXECUTION`
  when the worker starts. Probing is linear, and key comparison goes through `KeyEquality`
  with `NullKeys.EQUAL`.
- **Lookup.** A hit returns the existing handle. A miss appends the key, with zeroed state,
  through change 36's per-partition append and inserts it.
- **Reset.** When the number of entries inserted since the last reset reaches half the
  capacity, the worker resets before the next batch:
  - it zero-fills the directory;
  - it seals the current chunk of every partition. Entries appended since the previous reset
    form a closed run, and later appends open new chunks. Growth continues from the previous
    chunk size, not from 256 rows.
- **Afterwards,** a group can appear in several runs of one worker. That is correct, because
  the scan merges per partition (D5).
- **As implemented,** the reset happens when a miss finds half the directory used, also within a
  batch, because one batch can bring more new keys than half of a small directory (16 slots, 2048
  rows). Lookups that hit keep working until then, so a key repeated right after the limit is
  reached still finds its entry. Misses of one batch are inserted as pending entries that later
  tuples of the batch can match, then appended in partition order. After a seal the next chunk
  keeps the sealed chunk's capacity, and doubling resumes when a chunk fills, so a reset never
  allocates a larger chunk for a run that may hold a few entries.

`aggregateDirectorySlots` is a new `ExecutionOptions` test and measurement constant, range
`[16, 2^22]`, default `2^16` (512 KiB per worker). `joinPartitionBits` is renamed to
`hashPartitionBits`, because joins and aggregates now share it. The internal API changes
cleanly, with callers and tests updated.

- *Alternative:* a growing worker directory, as in change 36's finalize. Rejected, because
  worker memory would then grow with distinct groups in a structure that is not a spillable
  run.
- *Alternative:* resetting without sealing. Rejected, because change 49 must be able to spill
  a worker's past entries while the worker keeps appending. A sealed run is immutable, so it
  can be written out at any batch boundary.

### D4. DISTINCT aggregates

Each `DISTINCT` aggregate has its own `HashTable`, keyed by the group keys plus the argument,
with zero state bytes and `NullKeys.EQUAL`, the same partition count, and its own bounded
worker directory with the same reset and seal rule. Its entry hash is built so that the
partition bits (52–59) come from the *group-key* hash and the other bits from the combined
hash. A distinct entry therefore lands in the same partition index as its group, as native
`appendDistinctTuple` does. An ungrouped `DISTINCT` partitions by the argument hash. Distinct
entries are inserted with multiplicity 1. A null argument is stored as a key, as native does,
and skipped at merge.

### D5. Finalize publishes runs; the scan merges one partition at a time

- **Sink.** `combine()` publishes the worker's partitions of the main table and of each
  distinct table, as in change 36. `finalizeState()` builds no directory. It records, per
  partition, the ordered list of runs (worker order, then seal order) and the entry and byte
  totals. A new `HashTable.finalizeRuns()` does this, next to change 36's `finalizeState()`,
  which the join keeps using.
- **Scan.** `HashAggregateScan`'s shared state hands out partition indexes through an atomic
  cursor, skipping empty partitions, and `maxParallelism` is the partition count. A worker
  that takes partition `p`:
  1. leases a merge directory of `nextPowerOfTwo(2 · entries_p)` slots;
  2. walks the runs of `p`. The first entry with a given key becomes the representative;
     each later equal entry is combined into it (D2) and marked in a per-partition "merged"
     bitmap. Combining is in place in the representative's state columns, so nothing is
     copied;
  3. for each distinct table, de-duplicates `p`'s distinct entries the same way, then finds
     each unique non-null argument's group in the merge directory and applies `updateEach`
     with multiplicity 1;
  4. emits the representatives in batches of up to the vector capacity. It copies keys with
     `copyRows` and writes finalized values: AVG through D8, and null when unseen;
  5. releases partition `p` of every table and its merge directory before taking the next
     partition.
- **Ungrouped.** `SimpleAggregate` keeps one state entry per worker in a fixed region leased
  at worker start, with no hash table for non-distinct aggregates. Its `finalizeState()`
  combines the worker states on the coordinating thread, then merges each distinct table
  partition by partition (steps 3 and 5, with an empty group key) into that state.
  `SimpleAggregateScan` emits exactly one row.
- *Alternative:* merging on the coordinator in `finalizeState`. Rejected, because it is
  serial, and it would be a second merge path for change 49 to adapt.
- **As implemented,** `PhysicalOperator.maxParallelism` takes the `ExecutionOptions`, because the
  scan's bound, the partition count, is an execution option. A `DISTINCT` table's entries carry
  their group hash as an `INT64` payload, so the merge finds the group's representative by hash and
  key prefix.
- *Trade-off:* ungrouped `COUNT(DISTINCT)` (LDBC q12–q16, q18) still merges serially. It is
  partition-wise, so change 49 can spill it, and it is parallelizable later without a format
  change.

### D6. Factorized input

Per batch, the sink computes the base multiplicity: the result set's multiplicity times the
selected size of each of the aggregate's multiplicity chunks. It uses checked multiplication
once per batch. It then runs one of four shapes, chosen once per batch from the flat or unflat
state of the key chunk and the argument chunk (native `updateAggState`):

| Keys | Argument | Action |
|---|---|---|
| flat | flat or none | one `findOrAppend`, one update with the base multiplicity |
| unflat | in the key chunk, or none | `findOrAppend` per selected key position, then `updateEach` |
| flat | unflat, another chunk | one `findOrAppend`, then `updateAll` over the argument's selection |
| unflat | unflat, another chunk | `findOrAppend` per key position, then `updateAll` for each |

Nothing is flattened or copied. `DISTINCT` aggregates ignore multiplicity. The planner already
flattens their argument group when it differs from the key group.

### D7. Binder and function registry

- `FunctionRegistry` registers SUM and AVG for every native numeric input type and MIN and MAX
  for every native comparable type, each with and without `DISTINCT`, with native result
  types. An overload is implemented only for the types in the proposal, so native matching
  and mismatch messages stay exact.
- `AggregateFunctionExpression.nullable()` comes from the overload: `false` for COUNT and
  COUNT_STAR, `true` otherwise.
- The binder's existing rule that every argument must be `QUERY`, `NODE`, or `REL` rejects
  the rest with `LBJ-binder-unsupported-types`.
- An `INT128` (SUM) or `DOUBLE` (AVG) result used as an input fails through change 42.1's
  gate or the existing non-`QUERY` checks.
- **As implemented,** `ScalarImplementation.AGGREGATE` splits into `COUNT` (code 60, also
  `COUNT_STAR`), `SUM`, `AVG`, `MIN`, and `MAX` (61-64), so each aggregate overload resolves its
  own kernel descriptor, and `ErrorBehavior` gains `OVERFLOW` for `SUM`. The registry version
  becomes `ladybug4j-functions-v0.21.1-change43-1`. The binder corpus entry that expected `SUM`
  to be an unsupported built-in now expects it to bind; `COLLECT` takes its place.

### D8. Native AVG finalization

`function.aggregate.X87` emulates the 80-bit `long double` operations native performs, on
primitives only:
- conversion of `uint64`/`int64` (exact);
- multiply and add, each rounded to 64 significant bits, nearest-even;
- divide, rounded to 64 bits;
- rounding to `double`, nearest-even.

AVG finalize mirrors `CastInt128ToFloating`:
- for `high = −1`: `−(2^64 − 1 − low) − 1`;
- otherwise: `high · (2^64 − 1) + low`;
- then divides by the count and rounds to `double`.

This is reachable with ordinary data: four `INT64` values near `2^62` already give
`high ≠ 0`. Hand-checked unit tests cover each step's rounding. A small native capture pins
the edge results (D11).

- *Alternative:* `(double) sum / count` with a `BigDecimal` fallback. Rejected, because it
  differs from native whenever native's conversion quirk or double rounding applies, and it
  allocates per group.

### D9. Diagnostics

- `QueryExecutionException.AGGREGATE_OVERFLOW = "LBJ-processor-aggregate-overflow"`. For a
  128-bit sum overflow its message is native's `Overflow exception: INT128 is out of range:
  cannot add.`. For count products it is Java's count-overflow message, which native, with
  wrapping `uint64` counts, cannot reach.
- Memory denials keep `LBJ-processor-memory-limit`.
- Both carry the operator ID and the pipeline ID.

### D10. Memory and the hook points for 48 and 49

All growth leases from `EXECUTION` through the query governor:
- change 36's chunks;
- the fixed worker directory, the string stores, the merge directory, and the simple-aggregate
  state region.

The live heap holds per-table, per-partition, per-run, and per-chunk shells only.

Change 48 adds the spill request inside the governor's denied-reservation path. That is the
point every one of these reservations already passes, so the operator needs no new choke
point. The parts of this design that 48 and 49 rely on:

- **Runs are immutable once sealed** (D3), so a worker can hand sealed runs to the spill
  writer at a batch boundary while it continues appending.
- **A run is Arrow-shaped:** key `RowBuffer`s, hash array, state columns, and `Utf8View`
  string state with its byte store. Writing it is a record batch per chunk, with no
  conversion.
- **The scan's per-partition merge (D5) is the only consumer of runs.** Change 49 adds "a run
  may be a spill file read back into `EXECUTION` buffers" and recursive repartitioning, and
  reuses steps 1–5 unchanged.
- **Spilling is cooperative.** Worker partitions have no lock, so only the owning worker
  touches them. Change 48's request is observed at the worker's next batch boundary, where
  the worker can force a reset and seal (D3).

Change 43 adds no consumer interface and no request flag. Until change 48, a denial fails the
query.

### D11. Native compatibility set

New `agg-*` entries in `tools/generate-pipeline-fixtures.py` `QUERIES` are captured with the
released `liblbug` `v0.21.1` C API on the benchmark fixture database:

- LDBC q12, q16, q20, and q21;
- grouped: `MATCH (p:Person) RETURN p.gender, COUNT(*)`;
- every function ungrouped over `Person`;
- grouped `COUNT(DISTINCT …)` and `SUM(DISTINCT …)` over `knows`;
- a factorized `RETURN p.ID, COUNT(*), COUNT(f.ID)` over `knows`;
- the empty-input queries of the spec, grouped and ungrouped.

Property names are verified against the fixture catalog before capture.

A separate small manifest section captures native edge values with `UNWIND` literal lists,
which native supports even though Ladybug4j does not yet:
- AVG with sums at least 2^64, negative sums below −2^64, and double-rounding cases;
- SUM across the `INT64` range;
- the `INT128` overflow message.

A `function` unit test consumes these values directly. This follows the policy that native
captures pin native-defined edge semantics such as overflow and rounding. `NativeOracleTest`
renders `INT128` and `DOUBLE` the way the generator records native values. Its
aggregate-placeholder assertions flip to execution, and it keeps asserting that q30 fails, on
intersect.

### D12. Evidence

- `ThreadMXBean` allocation tests for the sink, with flat key, unflat key, string key,
  distinct, and string MIN, and for the scan, mirroring `HashJoinTest.perBatch`.
- A focused JMH case, `main` `AggregateBenchmark`: q12 (ungrouped `COUNT(DISTINCT)`) and the
  grouped `COUNT(*)` query, run with the change-27 `smoke` preset and the GC profiler. Its
  time/op and B/op, with machine and scope, are recorded in a "Measurements" section of this
  `design.md` at the end of implementation. It is a smoke result, not a benchmark conclusion.

## Measurements

Smoke run, not a benchmark conclusion (task 7.2): `timeout 900s ./gradlew jmh -Ppreset=smoke
-Pinclude='AggregateBenchmark' --no-daemon` on 2026-10-30, in the development container on a
laptop: Intel Core i5-1335U (12 hardware threads), 38 GiB RAM, Linux 7.2.11, Temurin JDK 25.0.4.1.
Scope: one whole single-worker execution per operation on `benchmark-small-db` (250 persons), 3
measured iterations after warm-up, GC profiler; the error bars are wide, as three iterations give.

| Case | Query | Time/op | B/op |
|---|---|---|---|
| `q12` | LDBC q12: ungrouped `COUNT(DISTINCT c.ID)` over two joins | 700 µs ± 2001 | 581 799 ± 16 689 |
| `groupedCount` | `MATCH (p:Person) RETURN p.gender, COUNT(*)` | 542 µs ± 1221 | 353 569 ± 8 694 |

The heap bytes per operation are per-query setup (operator instances, worker contexts, result
batches, and the plan-sized shells), not per row: the allocation-budget tests of task 5.3 bound
the per-batch heap of the sink and the scan.

## Risks / Trade-offs

- [Resets create duplicate groups across runs, adding merge work] → Bounded by the reset
  count, which is reported in the profile. The default capacity is `2^16` slots. The forced
  reset test proves correctness at the extreme.
- [`Utf8View` state needs Arrow IPC view support when change 48 writes it] → Arrow Java 19
  has `ViewVarCharVector` and view-type IPC. Change 48 tests the round trip. If IPC lacks it,
  change 48 converts string state columns to `large_utf8` at write, as a counted `SPILL` copy,
  without changing this layout.
- [String MIN/MAX garbage grows with improving values] → This matches native's overflow
  buffer. It is counted, it is per partition, and it is released with the partition.
- [The X87 emulation is subtle] → Hand-checked step tests plus native-captured edge values.
  The emulation is used only at AVG finalize, once per group.
- [The ungrouped distinct merge is serial] → Recorded in D5 as a later optimization, with no
  format change.
- [Renaming `joinPartitionBits`] → Internal option. Callers and tests change in the same
  change.
