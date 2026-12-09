# hash-aggregate Specification

## Purpose

Executes grouped and ungrouped Cypher aggregates with native `v0.22.1` semantics, over partitioned, Arrow-shaped hash-table state that spills to Arrow IPC files under a configured spill directory.

## Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement `COUNT_STAR` and `COUNT` (returning `INT64`), `SUM` over `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL` and `INT128` (returning `INT128`), `SUM` over every unsigned integer type and `UINT128` (returning `UINT128`), `SUM` over `DOUBLE` and `FLOAT` (returning `DOUBLE`), `AVG` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT` (returning `DOUBLE`), and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, and `STRING` (returning the input type), together with the `DISTINCT` form of `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Each SHALL be computable grouped and ungrouped.

#### Scenario: Every function grouped and ungrouped
- **WHEN** each implemented function is evaluated over hand-checked rows with duplicates, once grouped by a key and once without keys
- **THEN** each group's value and the single ungrouped value equal the hand-checked results, with the native result type

#### Scenario: DISTINCT forms
- **WHEN** `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX` with `DISTINCT` run over values with repeats
- **THEN** each result equals the same function over the set of distinct values

#### Scenario: Unsigned average
- **WHEN** `AVG` runs over `UINT64` values 2^64 − 1 and 2^64 − 3
- **THEN** the result equals native's `DOUBLE` for those values, with the sum accumulated without overflow

#### Scenario: Integer-width group keys
- **WHEN** rows are grouped by an `INT8`, a `UINT16` and a `UINT64` key, with the values -1, 255 and 2^64 − 1 that share byte patterns with other keys
- **THEN** each distinct value forms its own group, and grouping and `DISTINCT` results equal the hand-checked results

#### Scenario: Floating group keys
- **WHEN** rows are grouped by a `DOUBLE` key holding 1.5, 1.5, -0.0, 0.0, NaN, a NaN with another payload, -NaN and null, with `COUNT(*)`
- **THEN** the groups are 1.5 with 2 rows, one zero group with 2 rows, one NaN group with 3 rows whose key is the canonical NaN `0x7ff8000000000000`, and the null group with 1 row, and `COUNT(DISTINCT)` over the same values is 3, where native `v0.22.1` makes one group per NaN row (`beyond-native`)

#### Scenario: NaN groups are worker independent
- **WHEN** `GROUP BY`, `DISTINCT` and `COUNT(DISTINCT)` run over `DOUBLE` and `FLOAT` values holding NaNs of both signs and several payloads, with 1 and 4 workers, 1 and 16 partitions and with directory resets
- **THEN** every run returns the same rows, all NaNs form one group or one distinct value, and the emitted NaN key is the canonical NaN

#### Scenario: Exact numeric group keys
- **WHEN** rows are grouped by an `INT128` key holding 2^64, 2^64, 1 and 2^64 + 1, by a `UINT128` key, and by a `DECIMAL(38, 2)` key, with `COUNT(*)` and `COUNT(DISTINCT)`
- **THEN** values that share only one 64-bit word form separate groups, and every group count and distinct count equals the hand-checked result

#### Scenario: Timestamp group keys
- **WHEN** rows are grouped by a `TIMESTAMP_NS` key holding 1500, 1500, 1000 and null, and by a `TIMESTAMP_TZ` key, with `COUNT(*)`, `MIN` and `MAX` of a `TIMESTAMP` property
- **THEN** 1500 and 1000 form separate groups although their native text is the same, the result columns keep their timestamp types, and every value equals the hand-checked result

#### Scenario: Interval group keys
- **WHEN** `MATCH (n:T) RETURN n.i, count(*)` runs over `1 month`, `30 days`, `720 hours`, `1 day` and a null, with 1 and 4 workers and in shuffled row orders
- **THEN** the groups are `1 month` with 3 rows, `1 day` with 1 row and the null group with 1 row

### Requirement: Null inputs are skipped
Every aggregate except `COUNT_STAR` SHALL ignore null arguments. A `SUM`, `AVG`, `MIN`, or `MAX` that saw no non-null argument SHALL return null. A `COUNT` or `COUNT_STAR` SHALL never return null.

#### Scenario: All-null group
- **WHEN** a group whose every argument is null is aggregated
- **THEN** its `COUNT(x)` is 0, its `COUNT(*)` is the row count, and its `SUM`, `AVG`, `MIN`, and `MAX` are null

### Requirement: Empty input
An ungrouped aggregate over empty input SHALL return exactly one row, in which `COUNT` and `COUNT_STAR` are 0 and every other aggregate is null. A grouped aggregate over empty input SHALL return no row.

#### Scenario: Ungrouped empty input
- **WHEN** `MATCH (p:Person) WHERE p.ID < 0 RETURN COUNT(*), COUNT(DISTINCT p.ID), SUM(p.ID), MIN(p.firstName)` executes
- **THEN** it returns one row `0, 0, null, null`

#### Scenario: Grouped empty input
- **WHEN** the same filter is grouped by `p.gender`
- **THEN** the result has no row

### Requirement: Group key equality
Group keys SHALL be compared with the grouping key equality of the shared hash table (processor/hash-table, requirement "Join and grouping key equality"): native key equality, except that every `FLOAT` or `DOUBLE` NaN equals every other NaN. All rows whose key columns are equal SHALL form one group, and a null key value SHALL equal another null key value, so null forms one group per key combination. A NaN group key SHALL be emitted as the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`). An `INTERVAL` group key, also inside a nested key, SHALL compare by the normalized rule and be emitted in the canonical spelling of processor/hash-table requirement "Canonical interval group keys". `DISTINCT` and the `DISTINCT` aggregates SHALL use the same equality. The NaN rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which makes one group per NaN row; the `INTERVAL` rule is likewise a recorded divergence, because native groups by the three fields.

#### Scenario: Null group
- **WHEN** rows with keys `"a"`, null, `"a"`, null, and `"b"` are grouped with `COUNT(*)`
- **THEN** the result is `a: 2`, `null: 2`, and `b: 1`

#### Scenario: Multi-column internal-ID and string keys
- **WHEN** rows are grouped by a node's internal ID and a string property
- **THEN** each group holds exactly the rows whose ID table, ID offset, and string bytes are all equal

#### Scenario: NaN group
- **WHEN** rows with the `DOUBLE` keys NaN, -NaN and 1.0 are grouped with `COUNT(*)`
- **THEN** the result is the canonical NaN with 2 rows and 1.0 with 1 row

#### Scenario: NaN distinct values
- **WHEN** `RETURN DISTINCT` and `COUNT(DISTINCT)` run over a `FLOAT` property holding NaNs of both signs and several payloads and finite values, in every execution mode with 1 and 4 workers
- **THEN** the NaNs form one distinct value, emitted as the canonical NaN

#### Scenario: Interval DISTINCT
- **WHEN** `RETURN DISTINCT n.i` and `COUNT(DISTINCT n.i)` run over `30 days`, `1 month` and `720 hours`, in shuffled row orders and with 1 and 4 workers
- **THEN** there is one distinct value, printed `1 month`, and the count is 1

#### Scenario: Nested interval group key
- **WHEN** `RETURN n.l, count(*)` runs over the `LIST(INTERVAL)` values `[30 days]`, `[1 month]` and `[720 hours]`, and over the matching STRUCT values, in shuffled row orders and with 1 and 4 workers
- **THEN** there is one group of 3 rows whose key prints `[1 month]`, or the matching STRUCT

### Requirement: Multiplicity and factorized inputs
An aggregate SHALL weight each input tuple by its multiplicity: the result set's multiplicity times the selected counts of the unflat groups that are neither the key group nor the argument's group. `COUNT_STAR`, `COUNT`, `SUM`, and `AVG` SHALL count a tuple that many times. `MIN`, `MAX`, and every `DISTINCT` aggregate SHALL ignore multiplicity. Factorized input SHALL NOT be flattened to compute this.

#### Scenario: Factorized count and sum
- **WHEN** a flat key group is aggregated with `COUNT(*)`, `COUNT(x)`, and `SUM(x)` over an unflat neighbour group, while another unflat group of selected size 3 is in scope
- **THEN** every result equals the result over the explicitly flattened tuples, and no copied or flattened rows are recorded for the aggregate

#### Scenario: DISTINCT ignores multiplicity
- **WHEN** `COUNT(DISTINCT x)` and `COUNT(x)` run over a batch with multiplicity 4
- **THEN** the distinct count equals the number of distinct non-null values, and `COUNT(x)` is 4 times the valid rows

### Requirement: SUM and AVG arithmetic
`SUM` over signed integer types and `INT128` SHALL accumulate exactly in signed 128-bit arithmetic, and over unsigned integer types and `UINT128` in unsigned 128-bit arithmetic. A sum outside the result type's range SHALL fail with the stable aggregate-overflow diagnostic, whose message carries the native text `Overflow exception: INT128 is out of range: cannot add.` or its `UINT128` form. `AVG` over integer and 128-bit types SHALL reproduce native finalization bit for bit: native's `long double` conversion of the sum and of the count, then their x87 80-bit `long double` quotient, then rounding to `DOUBLE`, each step rounded to nearest-even as native does. `SUM` and `AVG` over `FLOAT` and `DOUBLE` SHALL accumulate as native does: each value widened to `DOUBLE` and added to a `DOUBLE` sum in processing order, a tuple of multiplicity `m` added `m` times, partial sums added on merge, and `AVG` as the sum divided by the count converted to `DOUBLE`; they never fail.

#### Scenario: Sum beyond INT64
- **WHEN** `SUM` adds `2^62` eight times
- **THEN** the `INT128` result is `2^65`

#### Scenario: Sum overflow
- **WHEN** a test drives a group's running sum past `2^127 − 1` through multiplicity
- **THEN** execution fails with the aggregate-overflow diagnostic and the native message, and every worker's state is released

#### Scenario: Unsigned sums
- **WHEN** `SUM` runs over `UINT64` values 2^64 − 1 repeated three times, and over `UINT128` values whose sum passes `2^128 − 1`
- **THEN** the first result is the `UINT128` 3 · (2^64 − 1), and the second fails with the aggregate-overflow diagnostic carrying native's `UINT128` add message

#### Scenario: AVG of large values
- **WHEN** `AVG` runs over `INT64` values whose sum exceeds the `INT64` range, and over `INT128` and `UINT128` values near their limits
- **THEN** each result equals the native-captured value, including sums of at least `2^64`, where native converts the sum as `high · (2^64 − 1) + low`, and cases where rounding twice differs from rounding the exact quotient once

#### Scenario: Floating sums in order
- **WHEN** one worker runs `SUM` and `AVG` over the `DOUBLE` values 1e16, 1.0, -1e16 and over `FLOAT` values in scan order
- **THEN** each result bit pattern equals native's single-threaded result for the same order, here 0.0 for the `DOUBLE` sum, and a tuple with multiplicity 3 contributes three additions

#### Scenario: Special floating sums
- **WHEN** `SUM` runs over values containing +inf and -inf, and over values containing a NaN
- **THEN** the results are NaN, and no error is raised

### Requirement: Results independent of workers, partitions, and resets
For the same input, an aggregate's result multiset SHALL be equal with one worker and with several workers, with one partition and with the default partition count, and with or without worker-directory resets. One exception follows native: `SUM` and `AVG` over `FLOAT` and `DOUBLE` depend on the order of additions; for these, only single-worker results in scan order are pinned. `MIN` and `MAX` over `FLOAT` and `DOUBLE`, NaNs included, are not an exception (requirement "MIN and MAX total ordering").

#### Scenario: Worker and partition sweep
- **WHEN** a grouped aggregate with `COUNT(DISTINCT)` and `MIN` over strings runs with 1 and 4 workers and with 1 and 16 partitions
- **THEN** all four results are equal as multisets

#### Scenario: Forced directory resets
- **WHEN** the worker-directory capacity is set so small that every worker resets its directory many times
- **THEN** the result equals the run without resets, and the profile reports the resets

#### Scenario: Exact floating sums are worker independent
- **WHEN** `SUM` over `DOUBLE` values that are small integers, so every partial sum is exact, runs with 1 and 4 workers
- **THEN** both results are equal

#### Scenario: Floating MIN and MAX with NaN are worker independent
- **WHEN** a grouped `MIN` and `MAX` over `DOUBLE` values holding NaNs runs with 1 and 4 workers and with 1 and 16 partitions
- **THEN** all four results are equal as multisets

### Requirement: Bounded worker pre-aggregation
Each worker SHALL pre-aggregate through a local directory with a fixed maximum capacity. The directory SHALL start at a small documented size. When it fills below the maximum, it SHALL grow geometrically, keeping its entries, instead of clearing. When the directory is full at the maximum, the worker SHALL clear it and continue, keeping the entries already stored in its partitions. Beyond the maximum, the directory's memory SHALL NOT grow with the number of distinct groups.

#### Scenario: Many distinct groups
- **WHEN** a worker aggregates ten times more distinct groups than its directory capacity
- **THEN** its directory bytes stay at the fixed capacity, and only partition chunks grow

#### Scenario: Few groups keep a small directory
- **WHEN** a worker aggregates batches at full batch capacity into ten distinct groups with the default directory capacity
- **THEN** its directory bytes are at most the documented initial size, far below the default capacity, and the profile reports no resets

#### Scenario: Growth is not a reset
- **WHEN** a single worker inserts more distinct groups than the initial directory holds but fewer than half the maximum capacity
- **THEN** the directory grows without clearing, and the profile reports as many entries stored as distinct groups and no resets

### Requirement: Merge one partition at a time
The aggregate's result source SHALL take one hash partition per morsel. It SHALL merge every worker's entries of that partition, emit the partition's groups, and release the partition's memory before taking another. Finalizing the sink SHALL NOT merge entries.

#### Scenario: Partition released after emission
- **WHEN** a grouped aggregate with 16 partitions is read to the end with one worker
- **THEN** after each partition's groups are emitted, the governor's aggregate bytes fall by that partition's bytes, and the high-water stays below the total partition bytes plus one merged partition

### Requirement: Arrow-shaped aggregate state
Every stored key, hash, and aggregate-state column of a partition SHALL use the Arrow-compatible execution layout, so a partition can be written as Arrow record batches without conversion. Stored `MIN` and `MAX` string values SHALL live in byte storage owned by the same partition.

#### Scenario: State columns read as Arrow
- **WHEN** a built partition's key, hash, and state columns are wrapped as Arrow vectors without copying
- **THEN** the vectors hold the partition's keys and partial aggregate states exactly

### Requirement: Aggregate memory accounting and limit
All aggregate state, directory, and string memory SHALL be leased from the `EXECUTION` pool through the query governor. Live Java objects SHALL NOT scale with input rows or groups. Without a spill directory, a reservation the governor denies SHALL fail the query with `LBJ-processor-memory-limit` and release all aggregate state. With a spill directory, the grouped aggregate, the `DISTINCT` aggregates and the distinct SHALL spill their state instead (requirement "Aggregate state spills under its grant"), and SHALL fail with `LBJ-processor-memory-limit` only when the memory their merge cannot do without does not fit.

#### Scenario: Memory limit
- **WHEN** a grouped aggregate runs without a spill directory under a governor limit smaller than its state
- **THEN** it fails with `LBJ-processor-memory-limit`, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of group count
- **WHEN** the same aggregate shape runs with one thousand and with one hundred thousand groups
- **THEN** live heap objects of the aggregate state differ only by the change in chunk count

### Requirement: Steady-state aggregate allocation
In steady state, the sink SHALL allocate no Java object per row and no heap array or native buffer per batch, except at chunk and string-store growth, which SHALL be geometric. The result source SHALL allocate no Java object per emitted group.

#### Scenario: Sink and scan budget
- **WHEN** many same-shape batches are aggregated with `INT64`, `STRING`, and internal-ID keys and then scanned
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records allocations only at chunk, directory, and string-store growth

### Requirement: Aggregate profile
The execution profile SHALL report, per aggregate operator: input rows, groups emitted, entries stored, directory resets, entries merged at the result source, distinct entries, and aggregate state bytes.

#### Scenario: Counters match work
- **WHEN** a grouped `COUNT(*)` over 1 000 rows in 10 groups runs with one worker and no resets
- **THEN** the profile reports 1 000 input rows, 10 groups emitted, 10 entries stored, and 0 resets

### Requirement: Distinct state bytes per entry
When the sink finalizes, the state of a distinct or keys-only aggregate SHALL hold at most twice the bytes of its key's physical width plus 16 bytes per distinct entry. The state counts every stored entry, including duplicates left by worker pre-aggregation resets, plus unused chunk capacity and allocator rounding. The aggregate profile SHALL report the state's bytes by component and the duplicates its result source merged, and SHALL derive the state bytes per distinct entry from them.

#### Scenario: Thirty-two-byte key
- **WHEN** a distinct over an INT64, a TIMESTAMP, and an INTERNAL_ID key aggregates 1,000,000 distinct combinations with 1 worker
- **THEN** the profile reports at most 80 state bytes per distinct entry (twice the 32-byte key plus 16), and the result holds each combination once

#### Scenario: Resets do not break the bound
- **WHEN** the same distinct runs with 4 workers and a worker directory small enough to reset at least 10 times
- **THEN** the state bytes per distinct entry, duplicates included, stay within the same bound

### Requirement: Distinct as a keys-only hash aggregate
A distinct SHALL execute as a hash aggregate with the distinct keys and no aggregate functions, as native `v0.22.1` does. It SHALL emit each combination of key values in its input exactly once, compared with the group-key equality of this capability, so null equals null. It SHALL ignore multiplicity, and over empty input it SHALL emit no row.

#### Scenario: Duplicates and null as a value
- **WHEN** rows with keys `"a"`, null, `"a"`, null, and `"b"` pass a distinct
- **THEN** the result is exactly the three rows `"a"`, null, and `"b"`

#### Scenario: Multi-column keys of every key type
- **WHEN** a distinct over a `BOOL`, an `INT64`, a `DATE`, a `STRING`, and an `INTERNAL_ID` key receives rows that repeat some combinations and differ in only one column in others
- **THEN** it emits each distinct combination once, and two rows differing only in one column's value, or only in whether one column is null, are both emitted

#### Scenario: Multiplicity ignored
- **WHEN** a distinct receives a batch with result-set multiplicity 4, while another unflat group of selected size 3 is in scope
- **THEN** each distinct key combination is emitted once, and no copied or flattened rows are recorded for the distinct

#### Scenario: Distinct over empty input
- **WHEN** `MATCH (p:Person) WHERE p.ID < 0 RETURN DISTINCT p.gender` executes
- **THEN** the result has no row

#### Scenario: Distinct worker and partition sweep
- **WHEN** a distinct over a string and an internal-ID key runs with 1 and 4 workers, with 1 and 16 partitions, and with a worker directory small enough to reset many times
- **THEN** all results are equal as multisets, and each holds every distinct combination once

### Requirement: Distinct limit cap
A distinct whose plan records a skip and a limit SHALL be capped at `skip + limit` groups. A limit of 0 SHALL record no cap, as in native `mapDistinct`. A worker SHALL stop pulling its input after the batch at which its directory holds at least the cap of distinct entries since its last reset. That stop SHALL complete the pipeline early: the other workers SHALL stop pulling their input at their next batch or morsel. Every worker SHALL combine its partitions and close its pipeline state.

#### Scenario: Capped result is a valid limit
- **WHEN** `RETURN DISTINCT p.firstName SKIP 2 LIMIT 3` runs over more than five distinct names, with 1 and with 4 workers
- **THEN** each result has exactly 3 rows, the rows are pairwise distinct, and each is a distinct value of the uncapped query

#### Scenario: Early stop reads less input
- **WHEN** a capped distinct with cap 1 runs with one worker over an input of many morsels
- **THEN** the worker stops after its first batch, the distinct's input rows are fewer than the input's rows, and the worker reports one early stop

#### Scenario: Cap stops every worker
- **WHEN** a capped distinct with cap 1 runs with 4 workers over an input of many morsels
- **THEN** the source claims fewer morsels than the input has, at least one worker reports an early stop at the cap, the distinct reports one early completion of its pipeline, and the result holds 1 row

#### Scenario: Fewer distinct values than the cap
- **WHEN** a capped distinct runs over an input with fewer distinct values than its cap
- **THEN** no worker stops early, and the result holds every distinct value

#### Scenario: Limit 0 records no cap
- **WHEN** a distinct is mapped with limit 0 and no skip
- **THEN** the mapped distinct has no cap, its explanation shows none, and execution reads its whole input

#### Scenario: Early stop releases its resources
- **WHEN** a capped distinct stops its workers early, and when a query is cancelled while one worker has stopped early and another is still pulling input
- **THEN** every page pin, lease, and owner of the stopped workers' input is released, the query scope reports no leak, and the cancelled query fails with the cancellation diagnostic

### Requirement: Distinct profile
The execution profile SHALL report, per distinct operator, the aggregate counters of this capability with zero aggregate state, plus the number of workers that stopped early at the cap.

#### Scenario: Distinct counters match work
- **WHEN** an uncapped distinct over 1 000 rows with 10 distinct keys runs with one worker and no resets
- **THEN** the profile reports 1 000 input rows, 10 entries stored, 10 groups emitted, 0 resets, and 0 early stops

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL` and each integer type, through one per-value total-order comparison definition equal to `Float.compare` and `Double.compare` for `FLOAT` and `DOUBLE`, through the normalized interval comparison definition for `INTERVAL`, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `DATE`, every timestamp type and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by folding the values in order with the scalar comparison definitions

#### Scenario: Agreement with the total-order definition
- **WHEN** `MIN` and `MAX` run over seeded random `FLOAT` and `DOUBLE` values, including extremes, ties, NaNs of both signs and with several payloads, signed zeros and infinities
- **THEN** each result equals the first or last value under `Float.compare` or `Double.compare`, a NaN result being the canonical NaN

#### Scenario: Agreement with the interval comparison
- **WHEN** seeded `INTERVAL` values are aggregated
- **THEN** `MIN` and `MAX` equal the first and last values under the scalar `<` comparison, in canonical spelling

### Requirement: Group keys copied out per value form
The aggregate and DISTINCT scans SHALL copy group keys to their output through the shared hash-table column gather, and SHALL count the copied bytes as the real width of each key value.

#### Scenario: Every key form copied out
- **WHEN** a grouped aggregate and a DISTINCT run over keys of every type the aggregate operators accept, with a null group
- **THEN** every emitted key and null equals the input group key, and the copied-bytes counter equals the sum of each emitted key's width, string bytes plus four bytes per string row, and sixteen bytes per internal ID

### Requirement: Graph value payloads
Hash aggregation and distinct SHALL store a node or relationship value as a payload of its internal-ID key through the existing nested payload store, including SCAN-only property leaves such as INT32, DOUBLE and FLOAT. The output value of a group SHALL be the first value stored for it. Results SHALL be independent of workers, partitions and resets.

#### Scenario: Payload values per group
- **WHEN** node values with INT32, STRING and LIST properties and nulls are grouped by their internal ID with several workers and partitions
- **THEN** each group's output value equals the stored value of that node, and the result equals the single-worker result

#### Scenario: Payload cleanup
- **WHEN** a query that groups node values is cancelled or fails during the build
- **THEN** every payload buffer is released and the memory counters return to baseline

### Requirement: Group keys compared as words
When the group keys are Booleans, integers, 128-bit integers or internal IDs that fit two 64-bit words, a worker's directory SHALL keep each entry's key words, and a batch whose key vectors hold no null SHALL find entries by comparing words, not stored entries. An entry with a null key SHALL never match such a batch. Other keys SHALL keep the stored compare. Results SHALL equal the stored compare's.

#### Scenario: Null key entry ahead of an equal value
- **WHEN** all keys share one hash, an entry for a null key whose vector row held the value 5 is inserted after a directory reset, and a later batch without nulls carries the key 5
- **THEN** the key 5 gets its own entry, and the null key keeps one entry of its own

#### Scenario: Batches with and without nulls
- **WHEN** batches with null keys and batches without them alternate over `INT8`, `BOOL`, `UINT64`, `INT128`, internal-ID and two-column keys, through directory growth and under a constant hash
- **THEN** rows share an entry exactly when their keys are equal, and the entry count equals the number of distinct keys

### Requirement: One-entry updates touch the entry once per batch
When every row of a batch updates one entry (an aggregate without grouping), `MIN`, `MAX`, and `SUM` and `AVG` over `FLOAT` and `DOUBLE` SHALL read the entry's state once, apply to every selected valid row, in row order, the same step a single-row update applies, and write the state once; `MIN` and `MAX` of a null-free batch of an integer type, temporal types included, whose order is total, SHALL instead apply that step once to the batch's extreme. The resulting state SHALL equal the state that updating the rows one at a time leaves, for every value type, including `MIN` and `MAX` over NaN and signed zeros, whose order is not transitive. The argument's segments SHALL be read through local copies for the batch, so the per-row loop reads no vector or entry field.

#### Scenario: Batches against single-row updates
- **WHEN** several batches of sparse, ordered positions update one entry with `MIN` and `MAX` over `DOUBLE` with and without NaN, `FLOAT`, `INT32`, `UINT8`, `BOOL` and `STRING` values, including nulls, signed zeros, ties, empty strings and strings longer than 12 bytes
- **THEN** after every batch the entry's result equals that of an entry updated with the same rows one at a time

#### Scenario: Integer batch extremes
- **WHEN** null-free batches, contiguous and gapped, update one entry with `MIN` and `MAX` over every integer width, signed and unsigned, with random values, each width's extremes, and ascending values whose maximum is a batch's last row
- **THEN** after every batch the entry's result equals that of an entry updated with the same rows one at a time

#### Scenario: Floating sums with a multiplicity
- **WHEN** the same batches update one entry with `SUM` and `AVG` over `DOUBLE` and `FLOAT` with a multiplicity of 3
- **THEN** after every batch the result equals that of single-row updates with the same multiplicity, bit for bit

### Requirement: Grouped updates per state area
For a grouped batch, `COUNT`, `COUNT_STAR`, `SUM` and `AVG` over every argument type, and `MIN` and `MAX` over the fixed-width integer and floating types, `BOOL`, `INT128`, `UINT128` and `STRING`, SHALL group the batch's entries by the state area they live in once per batch, shared by the batch's aggregates, and update each area's entries in a loop whose state area and argument segments are read through local copies, so the per-row loop reads no entry slot or vector field. Every entry SHALL see its rows in row order, so the resulting state equals the state that updating the rows one at a time leaves, also for NaN and signed zeros. A grouping SHALL be redone when any entry or slot of the batch changes. When several entries of one batch overflow, the overflow reported SHALL be the first in area order, sums before counts within an area.

#### Scenario: Several areas against single-row updates
- **WHEN** batches of 48 tuples over three state areas with repeated groups update `MIN` and `MAX` over every fixed-width integer type, `FLOAT` and `DOUBLE`, with and without NaN and with nulls, the slots defined once and the entries re-pointed per batch
- **THEN** after every batch each group's result equals that of a group updated with the same rows one at a time

#### Scenario: Grouped counts and sums against single-row updates
- **WHEN** batches over three state areas with repeated groups update `COUNT`, `COUNT_STAR`, `SUM` and `AVG` over every integer width, `FLOAT`, `DOUBLE` and `INT128`, and `MIN` and `MAX` over `BOOL`, `INT128`, `UINT128` and `STRING`, with nulls, an offset argument window and multiplicities 1 and 3
- **THEN** every entry's state equals the state single-row updates leave

### Requirement: MIN and MAX total ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL`, `INT128`, `DATE` and the timestamp types numerically, `INTERVAL` by the normalized interval rule with the result in its canonical spelling, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` by the total order of Java's `Float.compare` and `Double.compare` (numeric order, -0.0 before 0.0, every NaN after +inf and equal to every other NaN), and `STRING` by unsigned byte comparison, where a proper prefix is smaller. `MIN` SHALL return the value that orders first and `MAX` the value that orders last; a NaN result SHALL be the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`), so the result over a `FLOAT` or `DOUBLE` input, NaNs and signed zeros included, SHALL NOT depend on the input order, the worker count or the partitioning. Over inputs without NaN and without both a 0.0 and a -0.0 the results equal native's; native's choice between the two zeros also depends on the processing order. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose floating `MIN` and `MAX` replace the current value by IEEE `<` and `>`, so that a NaN input makes its result depend on the processing order.

#### Scenario: String ordering
- **WHEN** `MIN` and `MAX` run over `"b"`, `"ab"`, `"a"`, `"é"`, and `""`
- **THEN** `MIN` is `""` and `MAX` is `"é"`

#### Scenario: Unsigned ordering
- **WHEN** `MIN` and `MAX` run over `UINT8` values 1, 128 and 255
- **THEN** `MIN` is 1 and `MAX` is 255

#### Scenario: 128-bit ordering
- **WHEN** `MIN` and `MAX` run over the `INT128` values -1, 2^64 and `-2^127`, and over the `UINT128` values 1, 2^127 and 2^64
- **THEN** the `INT128` results are `-2^127` and 2^64, and the `UINT128` results are 1 and 2^127

#### Scenario: Timestamp ordering
- **WHEN** `MIN` and `MAX` run over the `TIMESTAMP` values -1, 0 and 1717200000000000
- **THEN** `MIN` is -1, printed as `1969-12-31 23:59:59.999999`, and `MAX` is 1717200000000000

#### Scenario: Floating ordering without NaN
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values 2.5, -inf, 0.0 and +inf
- **THEN** `MIN` is -inf and `MAX` is +inf

#### Scenario: NaN is ordered independently of input order
- **WHEN** one worker runs `MIN` and `MAX` over the `DOUBLE` values 1.0, NaN, 2.0 in scan order, and over NaN, 1.0
- **THEN** both inputs give `MIN` 1.0 and `MAX` the canonical NaN, where native `v0.22.1` gives `MIN` 2.0 and `MAX` 2.0 for the first input

#### Scenario: Signed zeros follow the total order
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values 0.0, -0.0 and over -0.0, 0.0
- **THEN** both inputs give `MIN` -0.0 and `MAX` 0.0

#### Scenario: Negative values and signed zeros match native
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values -1.0 and -0.0
- **THEN** `MIN` is -1.0 and `MAX` is -0.0, as in native `v0.22.1`

#### Scenario: Floating results are order independent
- **WHEN** `MIN` and `MAX` run over seeded `DOUBLE` and `FLOAT` values holding NaNs of both signs, signed zeros and infinities, in several input orders, with 1 and 4 workers and with 1 and 16 partitions
- **THEN** every run returns the same result bit patterns, each equal to the first and last value of the same values sorted ascending by `Double.compare` or `Float.compare`, a NaN result being the canonical NaN

#### Scenario: Interval MIN and MAX
- **WHEN** `MIN(n.i)` and `MAX(n.i)` run over `30 days`, `1 month`, `720 hours` and `1 day`, in shuffled row orders and with 1 and 4 workers
- **THEN** `MIN` is `1 day` and `MAX` is `1 month`, whichever spelling arrives first

### Requirement: Generated aggregate updates equal interpreted updates
A generated hash or simple aggregate stage SHALL leave, after every batch, the state the interpreted updates leave, for every implemented function grouped and ungrouped, its `DISTINCT` form included. All aggregates of a batch SHALL be updated in one pass per state area, every entry seeing its rows in row order, so floating sums, NaN and signed zeros give identical bits.

#### Scenario: Every function against the interpreted state
- **WHEN** seeded batches with nulls, repeated groups, three state areas and offset argument windows update every implemented function over every argument type, grouped and ungrouped, generated and interpreted
- **THEN** after every batch each entry's state bytes are identical on both paths

#### Scenario: Floating sum order
- **WHEN** a generated and an interpreted `SUM` over `DOUBLE` values whose rounding depends on order run over the same batches with multiplicity 3
- **THEN** the result bit patterns are identical

### Requirement: Generated updates keep multiplicity semantics
A generated aggregate stage SHALL weight tuples by the multiplicity of requirement "Multiplicity and factorized inputs" without flattening factorized input: `COUNT_STAR`, `COUNT`, `SUM` and `AVG` fold the multiplicity in per batch, and `MIN`, `MAX` and `DISTINCT` aggregates ignore it.

#### Scenario: Factorized count and sum generated
- **WHEN** a flat key group is aggregated with `COUNT(*)`, `COUNT(x)` and `SUM(x)` over an unflat neighbour group while another unflat group of selected size 3 is in scope, in eager mode
- **THEN** every result equals the result over the explicitly flattened tuples, and no copied or flattened rows are recorded for the aggregate

### Requirement: Generated distinct and group keys
A generated aggregate or distinct stage SHALL compute the group hash of every scalar key schema, and the probe key words where requirement "Group keys compared as words" applies; the same entries SHALL be found or appended as on the interpreted path, under the distinct limit cap too. A schema with a nested key SHALL run interpreted with a recorded reason.

#### Scenario: Grouping and distinct equivalence
- **WHEN** `GROUP BY`, `DISTINCT` and `COUNT(DISTINCT)` run in eager and interpreted mode over every supported key type, NaNs, signed zeros, interval spellings and null keys, with 1 and 4 workers and directory resets
- **THEN** every run returns the same rows, and the profile reports the same entries stored and resets on both paths

#### Scenario: Limit cap generated
- **WHEN** `MATCH (n:T) RETURN DISTINCT n.k LIMIT 5` runs in eager mode
- **THEN** the sink stops at the cap as on the interpreted path, and the result has 5 distinct rows

### Requirement: Aggregate state spills under its grant
With a spill directory, each sink worker of a grouped aggregate or a distinct SHALL register one spillable consumer for its partitions of the main table and of every `DISTINCT` aggregate's table, and SHALL check its grant once per batch before the batch grows its state. A seal SHALL reset the worker's directories and close every partition's chunks appended since the previous seal, with their string state, as one sealed run per table and partition. A sealed run SHALL be written as an Arrow IPC spill file, one record batch per chunk, holding the hashes, each state column, and the key and payload columns in their execution layout, and its string state as a second stream of the run's byte buffers. After `combine`, the runs SHALL stay spillable until the result source pins them. Without a spill directory, the sink SHALL register nothing and SHALL perform no per-batch work beyond one check.

#### Scenario: Grouped aggregate spills and completes
- **WHEN** a grouped `COUNT`, `SUM`, `MIN` over strings and `AVG` over one hundred thousand groups runs with a spill directory and a query limit a fraction of its state
- **THEN** it spills runs, returns the same rows as without a limit, and leaves no spill file and no leak

#### Scenario: Distinct aggregates and distinct spill
- **WHEN** `COUNT(DISTINCT x)` grouped by a key, and a `DISTINCT` over many keys, run with a spill directory under a small query limit
- **THEN** both spill and return the same rows as without a limit

#### Scenario: Spilling off
- **WHEN** the same aggregate runs without a spill directory and within its limit
- **THEN** no consumer registers and the sink's per-batch allocation budget is unchanged

### Requirement: Spilled aggregate state merges to the same results
The result source SHALL pin every run of a partition before merging it: a run in memory SHALL stay pinned until the partition is released, and a spilled run SHALL be read back and validated into owners leased from the query as spillable state before any of its bytes is used. Results SHALL equal the non-spilling results for fixed-width, string, internal-ID, nested, and node and relationship payload columns, for `DISTINCT` aggregates and for the distinct, with one and several workers, and with the generated key-hash and aggregate-update stages in the interpreted, eager and adaptive modes. Released partitions SHALL drop their runs, memory or file.

#### Scenario: Every key and payload form
- **WHEN** aggregates grouped by `INT64`, `STRING`, internal-ID, `LIST`, `STRUCT` and node keys, with node payloads, run forced to spill
- **THEN** each returns the rows of the same query without spilling

#### Scenario: Read-back validation
- **WHEN** a spilled run's file is corrupted before the result source reads it back
- **THEN** the query fails with `LBJ-processor-spill-failed` naming the file, and no leak or spill file remains

### Requirement: Partitions larger than the room merge in passes
When a partition's measured run bytes exceed the result source's room, the sum of the operator's consumers' grants divided by its workers, the result source SHALL merge it in passes over sub-partitions of the group hash: each pass SHALL copy the partition's entries whose hash has the pass's prefix of hash bits below the partition bits into one-partition pass tables, merge them, and emit their groups before the next pass. The first level SHALL take as many sub-partitions as twice the partition's bytes over the room, rounded up to a power of two, at most 16; a pass whose tables exceed the room SHALL be replaced by 16 sub-partitions one level deeper, using 4 more hash bits from bit 51 downward. Past 7 levels, the query SHALL fail with `LBJ-processor-memory-limit` naming the partition and depth. A group SHALL never be split across passes.

#### Scenario: One partition larger than the room
- **WHEN** a grouped aggregate with one hash partition spills and its partition exceeds the room
- **THEN** the result source merges it in more than one pass and returns the rows of the same query without spilling

#### Scenario: Depth limit
- **WHEN** a pass at the deepest level exceeds the room
- **THEN** the query fails with `LBJ-processor-memory-limit` naming the depth, and no leak or spill file remains

### Requirement: Aggregate spill cleanup
Every run SHALL be dropped exactly once, before the tables that hold its chunks close, on success, failure, cancellation and timeout, including a failure or cancellation while a run is written and while it is read back. A spill write failure SHALL leave the run in memory and fail the query with `LBJ-processor-spill-failed`.

#### Scenario: Failure while spilling
- **WHEN** the spill directory fills during a run write
- **THEN** the query fails with `LBJ-processor-spill-failed`, and native bytes, spill bytes and files return to their baselines

#### Scenario: Cancellation during read-back
- **WHEN** a query is cancelled while its result source reads spilled runs back
- **THEN** it fails with the cancellation diagnostic, and native bytes, spill bytes and files return to their baselines

### Requirement: Aggregate spill profile
The execution profile SHALL report, per aggregate and distinct operator, the bytes and runs its consumers spilled, the runs another thread spilled, the bytes read back, and the sub-partition passes. A JFR event SHALL record each spilled run with its operator, bytes, rows, whether its owner wrote it, and its duration.

#### Scenario: Spill counters
- **WHEN** a grouped aggregate spills under a small limit
- **THEN** its profile reports nonzero spilled bytes and runs and read-back bytes, and as many JFR spill events as spilled runs
