# hash-aggregate Specification

## Purpose

Executes grouped and ungrouped Cypher aggregates and DISTINCT over partitioned hash-table state (processor/hash-table) that spills under a configured spill directory. Memory, cleanup, steady-state allocation, generated-path equivalence, state layout and generic spill rules are those of processor/pipeline-runtime "Operator resource contract", "Arrow-shaped operator state" and "Operator spill contract".

## Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement, grouped and ungrouped, and in `DISTINCT` form except `COUNT_STAR`: `COUNT_STAR`, `COUNT` (`INT64`); `SUM` over signed integers, `SERIAL`, `INT128` (`INT128`), unsigned integers, `UINT128` (`UINT128`), `DOUBLE`, `FLOAT` (`DOUBLE`); `AVG` over every integer type, `SERIAL`, 128-bit types, `DOUBLE`, `FLOAT` (`DOUBLE`); `SUM` and `AVG` over `DECIMAL` (decimal results per "Decimal SUM and AVG"); `MIN`, `MAX` over `BOOL`, every integer type, `SERIAL`, 128-bit types, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, timestamps, `INTERVAL`, `STRING` (input type); `COLLECT` over `BOOL`, every integer type, `SERIAL`, 128-bit types, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, timestamps, `INTERVAL`, `STRING`, `BLOB`, `UUID`, `NODE`, `REL`, `STRUCT` and `LIST` (`LIST` of the input type). `COLLECT` over `NODE` and `REL` SHALL keep each whole value as a list element and SHALL take `DISTINCT` by the element's internal ID (`_ID`); `DISTINCT` `COLLECT` over `STRUCT` and `LIST` is not implemented and SHALL fail with the stable unimplemented-function diagnostic. Nested elements SHALL live in one-column element stores of the aggregate's hash table, which combine, spill and restore with the entries that reference them; two entries of one worker partition SHALL share an element rather than copy it onto its own store.

#### Scenario: Every function grouped and ungrouped
- **WHEN** each implemented function is evaluated over hand-checked rows with duplicates, once grouped by a key and once without keys
- **THEN** each group's value and the single ungrouped value equal the hand-checked results, with the listed result type

#### Scenario: DISTINCT forms
- **WHEN** `COUNT`, `SUM`, `AVG`, `MIN`, `MAX` and `COLLECT` with `DISTINCT` run over values with repeats
- **THEN** each result equals the same function over the set of distinct values

#### Scenario: Collected lists
- **WHEN** `COLLECT` runs grouped and ungrouped over `STRING`, `INT64`, `BOOL`, `INT128` and `DECIMAL(18, 2)` values with nulls, with an input multiplicity of 2, and over a group whose every value is null
- **THEN** each list holds the group's non-null values once per unit of multiplicity, the all-null group's list is empty and not null, and with one worker the elements keep input order

#### Scenario: Collected nested elements
- **WHEN** `collect(n)`, `collect(DISTINCT n)`, `collect(DISTINCT r)`, `collect({a: n.id, b: n.name})` and `collect([n.id, n.id + 1])` run grouped and ungrouped in every tier with 1 and 4 workers, over a group with no row, and forced to spill and merged in passes
- **THEN** each list holds whole elements with every collected property, the `DISTINCT` lists hold one element per internal ID, an empty group gives an empty list, and the spilled runs return the rows of the in-memory run

#### Scenario: Nested element appends allocate nothing per element
- **WHEN** a warmed element store appends 4 and 64 list elements per iteration
- **THEN** the heap growth per iteration differs by at most 64 bytes

### Requirement: Null and empty inputs
Every aggregate except `COUNT_STAR` SHALL ignore null arguments. A `SUM`, `AVG`, `MIN`, or `MAX` that saw no non-null argument SHALL return null; `COUNT` and `COUNT_STAR` SHALL never return null, and `COLLECT` SHALL return an empty list instead (native `CollectFunction`). An ungrouped aggregate over empty input SHALL return exactly one row, `COUNT` and `COUNT_STAR` 0, `COLLECT` an empty list and every other aggregate null; a grouped aggregate over empty input SHALL return no row.

#### Scenario: All-null group
- **WHEN** a group whose every argument is null is aggregated
- **THEN** its `COUNT(x)` is 0, its `COUNT(*)` is the row count, and its `SUM`, `AVG`, `MIN`, and `MAX` are null

#### Scenario: Empty input
- **WHEN** `MATCH (p:Person) WHERE p.ID < 0 RETURN COUNT(*), COUNT(DISTINCT p.ID), SUM(p.ID), MIN(p.firstName)` executes, ungrouped and grouped by `p.gender`
- **THEN** the ungrouped query returns one row `0, 0, null, null` and the grouped one no row

### Requirement: Group key equality
Group keys, `DISTINCT` and the `DISTINCT` aggregates SHALL use the grouping equality of processor/hash-table "Join and grouping key equality": all rows with equal key columns form one group, null equals null so null forms one group per key combination, and all NaNs form one group emitted as the canonical NaN. An `INTERVAL` key, also nested, SHALL be emitted in the spelling of processor/hash-table "Canonical interval group keys".

#### Scenario: Null group
- **WHEN** rows with keys `"a"`, null, `"a"`, null, and `"b"` are grouped with `COUNT(*)`
- **THEN** the result is `a: 2`, `null: 2`, and `b: 1`

#### Scenario: Keys sharing bytes form separate groups
- **WHEN** rows are grouped by a node's internal ID and a string property; by `INT8`, `UINT16` and `UINT64` keys holding -1, 255 and 2^64 − 1; by `INT128` 2^64, 2^64, 1, 2^64 + 1, by `UINT128` and `DECIMAL(38, 2)` keys; and by `TIMESTAMP_NS` 1500, 1500, 1000, null and a `TIMESTAMP_TZ` key with `MIN`/`MAX` of a `TIMESTAMP`
- **THEN** each group holds exactly the rows whose every key column is equal, values sharing only a byte pattern, one 64-bit word, or their text form separate groups, result columns keep their types, and counts equal the hand-checked results

#### Scenario: Floating group keys
- **WHEN** rows are grouped by a `DOUBLE` key holding 1.5, 1.5, -0.0, 0.0, NaN, a NaN with another payload, -NaN and null, with `COUNT(*)`, and `GROUP BY`, `RETURN DISTINCT` and `COUNT(DISTINCT)` over `DOUBLE` and `FLOAT` NaNs run in every execution mode, with 1 and 4 workers, 1 and 16 partitions, and directory resets
- **THEN** the groups are 1.5 with 2 rows, one zero group with 2, one NaN group with 3 whose key is the canonical NaN `0x7ff8000000000000`, and null with 1, `COUNT(DISTINCT)` is 3, and every run returns the same rows

#### Scenario: Interval group keys
- **WHEN** `RETURN n.i, count(*)` over `1 month`, `30 days`, `720 hours`, `1 day` and a null, `RETURN DISTINCT n.i` and `COUNT(DISTINCT n.i)` over `30 days`, `1 month`, `720 hours`, and `RETURN n.l, count(*)` over `LIST(INTERVAL)` and STRUCT forms of those values run in shuffled orders with 1 and 4 workers
- **THEN** the groups are `1 month` with 3 rows, `1 day` with 1 and null with 1; there is one distinct value printed `1 month`, count 1; and one nested group of 3 rows printing `[1 month]` or the matching STRUCT

#### Scenario: Null key entries and equal values
- **WHEN** all keys share one hash and a null-key entry whose vector row held 5 is inserted after a directory reset before a batch carrying the key 5, and batches with and without null keys alternate over `INT8`, `BOOL`, `UINT64`, `INT128`, internal-ID and two-column keys through directory growth under a constant hash
- **THEN** rows share an entry exactly when their keys are equal, the key 5 and the null key keep separate entries, and the entry count equals the number of distinct keys

### Requirement: Multiplicity and factorized inputs
An aggregate SHALL weight each input tuple by its multiplicity: the result set's multiplicity times the selected counts of the unflat groups that are neither the key group nor the argument's group. `COUNT_STAR`, `COUNT`, `SUM`, and `AVG` SHALL count a tuple that many times. `MIN`, `MAX`, and every `DISTINCT` aggregate SHALL ignore multiplicity. Factorized input SHALL NOT be flattened to compute this, on the interpreted and the generated path.

#### Scenario: Factorized count and sum
- **WHEN** a flat key group is aggregated with `COUNT(*)`, `COUNT(x)`, and `SUM(x)` over an unflat neighbour group, while another unflat group of selected size 3 is in scope, interpreted and in eager mode
- **THEN** every result equals the result over the explicitly flattened tuples, and no copied or flattened rows are recorded for the aggregate

#### Scenario: DISTINCT ignores multiplicity
- **WHEN** `COUNT(DISTINCT x)` and `COUNT(x)` run over a batch with multiplicity 4
- **THEN** the distinct count equals the number of distinct non-null values, and `COUNT(x)` is 4 times the valid rows

### Requirement: SUM arithmetic
`SUM` over signed integers and `INT128` SHALL accumulate exactly in signed, over unsigned ones and `UINT128` in unsigned, 128-bit arithmetic; a sum outside the result type's range SHALL fail with `LBJ-processor-aggregate-overflow`, its message naming the result type. `SUM` and `AVG` over `FLOAT` and `DOUBLE` SHALL add each value widened to `DOUBLE`, times its multiplicity as one rounded term, to a Neumaier-compensated `DOUBLE` sum in processing order (partials added word by word on merge), return the sum plus its compensation (the plain sum once it is infinite or NaN), `AVG` dividing by the count, and SHALL never fail. Native adds a value `m` times in row order without compensation; the results may differ, and this is a deliberate divergence. The update costs the same for every multiplicity.

#### Scenario: Integer sums
- **WHEN** `SUM` adds `2^62` eight times, and runs over `UINT64` values 2^64 − 1 repeated three times
- **THEN** the results are the `INT128` `2^65` and the `UINT128` 3 · (2^64 − 1)

#### Scenario: Sum overflow
- **WHEN** a test drives a group's running sum past `2^127 − 1` through multiplicity, and `SUM` runs over `UINT128` values whose sum passes `2^128 − 1`
- **THEN** each fails with `LBJ-processor-aggregate-overflow` naming `INT128` or `UINT128`, and every worker's state is released

#### Scenario: Floating sums in order
- **WHEN** one worker runs `SUM` and `AVG` over the `DOUBLE` values 1e16, 1.0, -1e16 and over `FLOAT` values in scan order
- **THEN** each result bit pattern equals the single-threaded in-order result, here 1.0 for the `DOUBLE` sum (native returns 0.0), and a tuple with value `v` and multiplicity 3 contributes the one term `3 * v` (1e16 then 1.0 with multiplicity 3 give `1e16 + 3`)

#### Scenario: Special floating sums
- **WHEN** `SUM` runs over values containing +inf and -inf, and over values containing a NaN
- **THEN** the results are NaN, and no error is raised

### Requirement: Integer AVG finalization
`AVG` over integer and 128-bit types SHALL accumulate the sum exactly (without overflow) and return the exact quotient of the sum by the count rounded once to the nearest `DOUBLE`, ties to even, without allocating. Native Ladybug rounds three times through x87 `long double`; its results are within one unit in the last place of these, and bit-for-bit agreement with them is not required.

#### Scenario: Unsigned average
- **WHEN** `AVG` runs over `UINT64` values 2^64 − 1 and 2^64 − 3
- **THEN** the result is the `DOUBLE` nearest 2^64 − 2 within one unit in the last place, with the sum accumulated without overflow

#### Scenario: AVG of large values
- **WHEN** `AVG` runs over `INT64` values whose sum exceeds the `INT64` range, and over `INT128` and `UINT128` values near their limits
- **THEN** each result is within one unit in the last place of the exact quotient, and no overflow error is raised

### Requirement: Results independent of workers, partitions, and resets
For the same input, an aggregate's result multiset SHALL be equal with one and several workers, with one and the default partition count, and with or without worker-directory resets. Only `SUM` and `AVG` over `FLOAT` and `DOUBLE` depend on the order of additions; for these, only single-worker results in scan order are pinned. Floating `MIN` and `MAX`, NaNs included, are not an exception.

#### Scenario: Worker and partition sweep
- **WHEN** a grouped aggregate with `COUNT(DISTINCT)` and `MIN` over strings, a grouped `MIN` and `MAX` over `DOUBLE` values holding NaNs, and `SUM` over small-integer `DOUBLE` values (every partial sum exact) run with 1 and 4 workers and with 1 and 16 partitions
- **THEN** all results of each query are equal as multisets

#### Scenario: Forced directory resets
- **WHEN** the worker-directory capacity is set so small that every worker resets its directory many times
- **THEN** the result equals the run without resets, and the profile reports the resets

### Requirement: Bounded worker pre-aggregation
Each worker SHALL pre-aggregate through a local directory with a fixed maximum capacity, starting at a small documented size. Below the maximum a full directory SHALL grow geometrically, keeping its entries; at the maximum the worker SHALL clear it and continue, keeping the entries already stored in its partitions. Beyond the maximum, directory memory SHALL NOT grow with the number of distinct groups.

#### Scenario: Many distinct groups
- **WHEN** a worker aggregates ten times more distinct groups than its directory capacity
- **THEN** its directory bytes stay at the fixed capacity, and only partition chunks grow

#### Scenario: Few groups keep a small directory
- **WHEN** a worker aggregates batches at full batch capacity into ten distinct groups with the default directory capacity, and a single worker inserts more groups than the initial directory holds but fewer than half the maximum
- **THEN** the first directory stays at most the documented initial size, the second grows without clearing, and the profile reports entries stored equal to the distinct groups and no resets

### Requirement: Merge one partition at a time
The aggregate's result source SHALL take one hash partition per morsel. It SHALL merge every worker's entries of that partition, emit the partition's groups, and release the partition's memory before taking another. Finalizing the sink SHALL NOT merge entries. A merge whose combines allocate (`COLLECT` copies the source list's elements into the target's store) SHALL count those bytes in the partition's merge estimate; a memory denial after the first combine of a partition SHALL fail the query rather than fall back to passes, which would combine already-combined entries again.

#### Scenario: Collected lists spill and merge
- **WHEN** a grouped `COLLECT` over strings with many groups runs forced to spill with 1 and 3 workers, and one with a single hash partition whose collected lists exceed the room
- **THEN** each returns, as multisets per group, the lists of the same query without spilling, and no element is duplicated or lost

#### Scenario: Partition released after emission
- **WHEN** a grouped aggregate with 16 partitions is read to the end with one worker
- **THEN** after each partition's groups are emitted, the governor's aggregate bytes fall by that partition's bytes, and the high-water stays below the total partition bytes plus one merged partition

### Requirement: Batched updates equal row-at-a-time updates
A batch update SHALL leave each entry's state equal to updating its selected valid rows one at a time in row order, for every function and value type, NaN and signed zeros included, with value-type dispatch once per update call. `MIN`/`MAX` of a null-free batch of an integer or temporal type MAY apply one step to the batch's extreme. When several entries of a batch overflow, the overflow reported SHALL be the first in state-area order, sums before counts within an area.

#### Scenario: MIN and MAX against single-row updates
- **WHEN** batches of sparse, ordered positions update one entry, and batches of 48 tuples over three state areas with repeated groups update re-pointed entries, with `MIN` and `MAX` over `DOUBLE` and `FLOAT` with and without NaN, every integer width (null-free contiguous and gapped batches with each width's extremes and ascending values included), `BOOL` and `STRING` (ties, empty and longer than 12 bytes), with nulls and signed zeros
- **THEN** after every batch each entry's result equals that of an entry updated with the same rows one at a time

#### Scenario: Counts and sums against single-row updates
- **WHEN** batches over three state areas with repeated groups update `COUNT`, `COUNT_STAR`, `SUM` and `AVG` over every integer width, `FLOAT`, `DOUBLE` and `INT128`, and `MIN`/`MAX` over `INT128`, `UINT128` and `STRING`, with nulls, an offset argument window and multiplicities 1 and 3, interpreted and generated
- **THEN** every entry's state equals the state single-row updates leave, floating sums bit for bit on both paths

### Requirement: MIN and MAX total ordering
`MIN` SHALL return the value ordering first and `MAX` the one ordering last under its type's scalar order: `BOOL` false first, signed, temporal and 128-bit types numerically, unsigned types as unsigned, `STRING` by unsigned bytes (a proper prefix smaller), `FLOAT`/`DOUBLE` per expression/scalar-engine "Floating-point order and equality" (a NaN result canonical), `INTERVAL` per "Interval equality and order" in canonical spelling. Results SHALL NOT depend on input order, workers or partitions.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `DATE`, every timestamp type and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix, inline and out-of-line state
- **THEN** each result equals the minimum or maximum found by folding the values in order with the scalar comparison definitions

#### Scenario: Type orderings
- **WHEN** `MIN` and `MAX` run over `"b"`, `"ab"`, `"a"`, `"é"`, `""`; `UINT8` 1, 128, 255; `INT128` -1, 2^64, `-2^127`; `UINT128` 1, 2^127, 2^64; `TIMESTAMP` -1, 0, 1717200000000000; and `DOUBLE` 2.5, -inf, 0.0, +inf
- **THEN** the results are `""`/`"é"`, 1/255, `-2^127`/2^64, 1/2^127, -1 (printed `1969-12-31 23:59:59.999999`)/1717200000000000, and -inf/+inf

#### Scenario: NaN and signed zeros
- **WHEN** one worker runs `MIN` and `MAX` over `DOUBLE` 1.0, NaN, 2.0 and over NaN, 1.0; over 0.0, -0.0 and -0.0, 0.0; and over -1.0, -0.0
- **THEN** the NaN inputs give `MIN` 1.0 and `MAX` the canonical NaN, the zero pairs `MIN` -0.0 and `MAX` 0.0, and the last `MIN` -1.0 and `MAX` -0.0

#### Scenario: Floating results are order independent
- **WHEN** `MIN` and `MAX` run over seeded `DOUBLE` and `FLOAT` values holding NaNs of both signs, signed zeros and infinities, in several input orders, with 1 and 4 workers and with 1 and 16 partitions
- **THEN** every run returns the same result bit patterns, each equal to the first and last value of the same values sorted ascending by `Double.compare` or `Float.compare`, a NaN result being the canonical NaN

#### Scenario: Interval MIN and MAX
- **WHEN** `MIN(n.i)` and `MAX(n.i)` run over `30 days`, `1 month`, `720 hours` and `1 day`, in shuffled row orders and with 1 and 4 workers
- **THEN** `MIN` is `1 day` and `MAX` is `1 month`, whichever spelling arrives first

### Requirement: Distinct as a keys-only hash aggregate
A distinct SHALL execute as a hash aggregate with the distinct keys and no aggregate functions, emitting each combination of key values once under this capability's group key equality (null equals null), ignoring multiplicity, and no row over empty input. At sink finalize, a distinct or keys-only aggregate's state SHALL hold at most twice its key's physical width plus 16 bytes per distinct entry, counting reset duplicates, unused chunk capacity, and allocator rounding.

#### Scenario: Duplicates, nulls, and multi-column keys
- **WHEN** rows with keys `"a"`, null, `"a"`, null, `"b"` pass a distinct, and a distinct over `BOOL`, `INT64`, `DATE`, `STRING` and `INTERNAL_ID` keys receives rows that repeat some combinations and differ in one column's value or nullness in others
- **THEN** the first result is exactly `"a"`, null, `"b"`, and the second emits each distinct combination once

#### Scenario: Multiplicity and empty input
- **WHEN** a distinct receives a batch with result-set multiplicity 4 while another unflat group of selected size 3 is in scope, and `MATCH (p:Person) WHERE p.ID < 0 RETURN DISTINCT p.gender` executes
- **THEN** each key combination is emitted once with no copied or flattened rows recorded, and the empty query has no row

#### Scenario: Distinct worker and partition sweep
- **WHEN** a distinct over a string and an internal-ID key runs with 1 and 4 workers, with 1 and 16 partitions, and with a worker directory small enough to reset many times
- **THEN** all results are equal as multisets, and each holds every distinct combination once

#### Scenario: State bytes per entry
- **WHEN** a distinct over an INT64, a TIMESTAMP, and an INTERNAL_ID key aggregates 1,000,000 distinct combinations with 1 worker, and with 4 workers and a directory that resets at least 10 times
- **THEN** the profile reports at most 80 state bytes per distinct entry (twice the 32-byte key plus 16), duplicates included, and the result holds each combination once

### Requirement: Distinct limit cap
A distinct whose plan records a skip and a limit SHALL be capped at `skip + limit` groups; a limit of 0 SHALL record no cap. A worker SHALL stop pulling input after the batch at which its directory holds at least the cap of distinct entries since its last reset, completing the pipeline early per processor/pipeline-runtime "Early completion", on the interpreted and the generated path. Every worker SHALL combine its partitions and close its pipeline state.

#### Scenario: Capped result is a valid limit
- **WHEN** `RETURN DISTINCT p.firstName SKIP 2 LIMIT 3` runs over more than five distinct names, with 1 and with 4 workers, and `MATCH (n:T) RETURN DISTINCT n.k LIMIT 5` runs in eager mode
- **THEN** each result has exactly 3 (or 5) pairwise distinct rows, each a distinct value of the uncapped query, and the generated sink stops at the cap as the interpreted one does

#### Scenario: Cap stops workers early
- **WHEN** a capped distinct with cap 1 runs over an input of many morsels with one worker and with 4 workers
- **THEN** with one worker it stops after its first batch, reading fewer rows than the input and reporting one early stop; with 4 the source claims fewer morsels than the input has, at least one worker stops at the cap, the distinct reports one early completion, and the result holds 1 row

#### Scenario: No cap reached
- **WHEN** a capped distinct runs over fewer distinct values than its cap, and a distinct is mapped with limit 0 and no skip from a plan optimized without `EmptyLimitFolding`
- **THEN** no worker stops early and the result holds every distinct value; the limit-0 distinct has no cap, its explanation shows none, and it reads its whole input

#### Scenario: Early stop releases its resources
- **WHEN** a capped distinct stops its workers early, and when a query is cancelled while one worker has stopped early and another is still pulling input
- **THEN** every page pin, lease, and owner of the stopped workers' input is released, the query scope reports no leak, and the cancelled query fails with the cancellation diagnostic

### Requirement: Graph value payloads
Hash aggregation and distinct SHALL store a node or relationship value as a payload of its internal-ID key through the nested payload store, SCAN-only property leaves such as INT32, DOUBLE and FLOAT included, and any other value whose layout execution can hold (a dependent key, see optimizer/rules "Aggregate key dependency") the same way. A group's output value SHALL be the first value stored for it, and results SHALL be independent of workers, partitions and resets.

#### Scenario: Payload values per group
- **WHEN** node values with INT32, STRING and LIST properties and nulls are grouped by their internal ID with several workers and partitions
- **THEN** each group's output value equals the stored value of that node, and the result equals the single-worker result

#### Scenario: Payload cleanup
- **WHEN** a query that groups node values is cancelled or fails during the build
- **THEN** every payload buffer is released and the memory counters return to baseline

#### Scenario: Dependent key payloads spill
- **WHEN** `RETURN a.id, a.name, a.grp, count(*)` and an aggregate keyed by a group value carrying a collected `INT64` list run forced to spill with one and three workers
- **THEN** the plans carry the `STRING`, `INT64` and list payloads, the rows equal those without spilling, and no spill file is left

### Requirement: Aggregate profile counters
Per aggregate and distinct operator, the profile SHALL report input rows, groups emitted, entries stored, directory resets, entries merged at the result source, distinct entries, state bytes by component with the derived state bytes per distinct entry, duplicates merged, workers stopped early at the cap (distinct), batches whose group handles came from a small key domain ("Small key domains skip hashing"), and sub-partition passes, plus the spill counters of processor/pipeline-runtime "Operator spill contract".

#### Scenario: Counters match work
- **WHEN** a grouped `COUNT(*)` over 1 000 rows in 10 groups, and an uncapped distinct over 1 000 rows with 10 distinct keys, run with one worker and no resets
- **THEN** each profile reports 1 000 input rows, 10 groups emitted, 10 entries stored, and 0 resets, the distinct also zero aggregate state and 0 early stops

#### Scenario: Counters equal across modes
- **WHEN** `GROUP BY`, `DISTINCT` and `COUNT(DISTINCT)` run in eager and interpreted mode over every supported key type, NaNs, signed zeros, interval spellings and null keys, with 1 and 4 workers and directory resets
- **THEN** every run returns the same rows, and the profile reports the same entries stored and resets on both paths

### Requirement: Aggregate state spills under its grant
With a spill directory, each sink worker of a grouped aggregate or distinct SHALL register one spillable consumer for its partitions of the main table and of every `DISTINCT` aggregate's table, checking its grant once per batch before the batch grows state. A seal SHALL reset its directories and close the chunks appended since the previous seal, with their string state, as one sealed run per table and partition. After `combine`, runs SHALL stay spillable until the result source pins them.

#### Scenario: Grouped aggregate spills and completes
- **WHEN** a grouped `COUNT`, `SUM`, `MIN` over strings and `AVG` over one hundred thousand groups, `COUNT(DISTINCT x)` grouped by a key, and a `DISTINCT` over many keys run with a spill directory under a query limit a fraction of their state
- **THEN** each spills runs, returns the same rows as without a limit, and leaves no spill file and no leak

#### Scenario: Spilling off
- **WHEN** the same aggregate runs without a spill directory and within its limit
- **THEN** no consumer registers, the sink performs no per-batch work beyond one check, and its per-batch allocation budget is unchanged

### Requirement: Spilled aggregate runs merge to the same results
A sealed run SHALL be an Arrow IPC spill file with one record batch per chunk (hashes, state columns, key and payload columns in execution layout) plus a stream of its string bytes, dropped before the tables holding its chunks close. The result source SHALL pin every run of a partition before merging: in-memory runs stay pinned until release; spilled runs are read back and validated into spillable owners before use. Results SHALL equal non-spilling results in every mode with any workers.

#### Scenario: Every key and payload form
- **WHEN** aggregates grouped by `INT64`, `STRING`, internal-ID, `LIST`, `STRUCT` and node keys, with node payloads, `DISTINCT` aggregates and distinct, run forced to spill with 1 and several workers in interpreted, eager and adaptive modes
- **THEN** each returns the rows of the same query without spilling

#### Scenario: Read-back validation
- **WHEN** a spilled run's file is corrupted before the result source reads it back
- **THEN** the query fails with `LBJ-processor-spill-failed` naming the file, and no leak or spill file remains

### Requirement: Partitions larger than the room merge in passes
When a partition's measured run bytes exceed the result source's room (the operator's consumers' grants divided by its workers), the result source SHALL merge it in passes over sub-partitions of the group hash, each pass merging and emitting its groups before the next; a pass over the room SHALL split one level deeper. A group SHALL never be split across passes. Past the deepest level the query SHALL fail with `LBJ-processor-memory-limit` naming the partition and depth.

#### Scenario: One partition larger than the room
- **WHEN** a grouped aggregate with one hash partition spills and its partition exceeds the room
- **THEN** the result source merges it in more than one pass and returns the rows of the same query without spilling

#### Scenario: Default pass geometry
- **WHEN** sub-partition levels are derived with the default pass geometry
- **THEN** the first level takes twice the partition's bytes over the room rounded up to a power of two, at most 16 sub-partitions; each deeper level takes 16, using 4 more hash bits from bit 51 downward and never the directory's bits; and there are at most 7 levels

#### Scenario: Depth limit
- **WHEN** a pass at the deepest level exceeds the room
- **THEN** the query fails with `LBJ-processor-memory-limit` naming the depth, and no leak or spill file remains

### Requirement: Small key domains skip hashing
A grouped aggregate with exactly one key of a small domain, no payload columns and no `DISTINCT` aggregate SHALL keep, per worker, the group handle of each key value of the domain and of the null key as its directory returned it. The domain SHALL be the whole type for a key whose type bounds it to at most 256 values (`BOOL`, `INT8`, `UINT8`), and for an integer key of a wider type (`INT16`, `INT32`, `INT64`, `UINT16`, `UINT32`, `UINT64`) a window of 1,024 consecutive values: placed at the smallest key of the worker's first recorded batch, moved with its recorded handles when a recorded key lies outside it while that key and every recorded key fit one window, and given up for the rest of the worker's run when they do not. A batch whose every key already has a handle SHALL take its handles from that table without hashing or probing the directory; any other batch SHALL take the hash path and record its handles. Every handle SHALL be dropped when the worker's directory resets, and a batch during which the directory reset SHALL record none. Results, entries stored, resets and spill behaviour SHALL equal those of the hash path, and the profile SHALL count the batches served from the domain. Domains bounded by planner statistics are not covered.

#### Scenario: Small typed keys equal their hashed keys
- **WHEN** rows grouped by an `INT8` key holding every value and nulls, by a `UINT8` key, by a nullable `BOOL` key, by a non-null `BOOL` expression, by a source-node key that is flat over its neighbours, by `INT64`, nullable `INT16` and `UINT32` keys and an `INT64` expression whose values fit a window but whose first batches do not hold the smallest, run with filters, with 1 worker, 4 workers at one row per worker, and 2 workers with a 16-slot directory
- **THEN** each result equals the same query grouped by the key cast to `DOUBLE`, which hashes, and every run with the default directory counts batches served from the domain, while the cast queries count none

#### Scenario: A key wider than a window hashes
- **WHEN** rows are grouped by an `INT32` key and an `INT32` expression whose values span far more than a window
- **THEN** each result equals the same query grouped by the key cast to `DOUBLE`, and no batch is served from the domain

#### Scenario: Domain batches allocate nothing
- **WHEN** an aggregate over an `INT8` key with nulls, a `BOOL` key, a flat `INT8` key, an `INT64` key within a window, an `INT32` key within a window with nulls and an `INT64` key wider than a window runs over a short and a long run of batches
- **THEN** per-thread heap growth per extra batch stays within the allocation budget

### Requirement: Plugin aggregate state
A plugin aggregate SHALL keep its state in the operator's fixed-width state columns, as `MIN` and `MAX` over `INT64` do: the state's 64 bits, then a seen bitmap; grouping, worker merge (through the definition's `combine`), `DISTINCT`, partition merge and spill SHALL handle it as any other aggregate state, and no Java object SHALL hold per-group state. Generated aggregate updates SHALL refuse a statement with a plugin aggregate, which keeps the interpreted update in every code generation mode, and the aggregate-keys rewrite SHALL treat a plugin aggregate as not mergeable from partial results.

#### Scenario: State across workers
- **WHEN** `sumsq(CAST(p.n AS DOUBLE))` runs over 200 in-memory people with two workers, interpreted and with eager code generation
- **THEN** the merged result is `1333300.0` in both modes

### Requirement: Decimal SUM and AVG
`SUM` and `AVG` over `DECIMAL(p, s)` SHALL accumulate the unscaled values in the signed 128-bit sum of their physical type's integer state, in the interpreted and fused update paths alike. `SUM` SHALL return the exact sum as `DECIMAL(38, s)` and fail with `LBJ-processor-aggregate-overflow` when its magnitude reaches `10^38`, the message naming `DECIMAL(38, s)`; a running sum that leaves the `INT128` range fails as a `SUM` over `INT128` does. `AVG` SHALL return the exact quotient of the sum by the count as `DECIMAL(38, s')`, `s' = max(s, min(6, 38 − (p − s)))`, rounded half away from zero, which always fits, and SHALL allocate nothing when it finalizes. `MIN`, `MAX`, `COLLECT` and the `DISTINCT` forms over `DECIMAL` SHALL run the states of the physical type, so their results equal those of the unscaled integers at the argument's scale.

#### Scenario: Decimal sums and averages
- **WHEN** `SUM`, `AVG`, `MIN`, `MAX`, `COLLECT` and their `DISTINCT` forms run grouped and ungrouped over `DECIMAL(4, 2)`, `DECIMAL(18, 4)` and `DECIMAL(38, 10)` columns holding repeats, negative values and nulls, in every tier with 1 and 4 workers, with an input multiplicity of 2 and forced to spill
- **THEN** every result equals the `BigDecimal` reference: the exact sum, the average rounded half up at scale `s'` (for example `AVG` of the `DECIMAL(4, 2)` values 1.00, 2.00, 2.00 is 1.666667), and the extreme values

#### Scenario: Decimal sum overflow
- **WHEN** `SUM` runs over `DECIMAL(38, 0)` values 6 · 10^37 and 6 · 10^37, whose sum lies between 10^38 and 2^127, and over the same values followed by -6 · 10^37
- **THEN** the first fails with `LBJ-processor-aggregate-overflow` naming `DECIMAL(38, 0)`, and the second returns 6 · 10^37

#### Scenario: Decimal average finalization allocates nothing
- **WHEN** the allocation-budget test writes 4 and 64 decimal `SUM` and `AVG` results
- **THEN** the heap growth between the two is within the helper's tolerance, no allocation per result
