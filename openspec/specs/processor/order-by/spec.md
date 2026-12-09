# order-by Specification

## Purpose

Executes Cypher `ORDER BY`, with and without `SKIP` and `LIMIT`, as a native-shaped full sort or a bounded top-k. It has native `v0.22.1` key ordering, an explicit tie contract, and Arrow-shaped state that a full sort spills as sorted runs under a configured spill directory.

## Requirements

### Requirement: Key ordering
Rows SHALL be ordered by the order keys from left to right, each ascending or descending as written. `BOOL` SHALL order false before true, the signed integer types, `SERIAL`, `INT128`, `DECIMAL`, `DATE` and the timestamp types numerically, `INTERVAL` by the normalized interval rule of expression/scalar-engine, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` by the total order of Java's `Float.compare` and `Double.compare` (numeric order, -0.0 before 0.0, every NaN of any sign and payload after +inf and equal to every other NaN), the order of processor/hash-aggregate requirement "MIN and MAX total ordering", and `STRING` by unsigned byte comparison, where a proper prefix is smaller. Descending SHALL reverse each value order. The floating order is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose encoded key orders -0.0 before -inf and a NaN with the sign bit set among the negative values. The `INTERVAL` order is also a recorded divergence from native, whose order is contradictory.

#### Scenario: Mixed directions
- **WHEN** rows `(1, "b")`, `(2, "a")`, `(1, "a")`, and `(2, "b")` are ordered by the first key ascending and the second descending
- **THEN** the result is `(1, "b")`, `(1, "a")`, `(2, "b")`, `(2, "a")`

#### Scenario: String byte order
- **WHEN** `"b"`, `"ab"`, `"a"`, `"é"`, `""`, and two strings of 20 bytes that share their first 15 bytes are ordered ascending
- **THEN** `""` is first and `"é"` is last, `"a"` precedes `"ab"`, and the two long strings follow their first differing byte

#### Scenario: Every key type
- **WHEN** rows are ordered by a `BOOL`, an `INT64`, a `DATE`, and a `STRING` key, and some rows differ only in the last key
- **THEN** the order follows the first key on which two rows differ, with each key's value order

#### Scenario: Integer-width keys
- **WHEN** rows are ordered ascending by an `INT8` key holding -128, -1, 0 and 127, and by a `UINT64` key holding 0, 1, 2^63 and 2^64 − 1
- **THEN** the `INT8` order is -128, -1, 0, 127 and the `UINT64` order is 0, 1, 2^63, 2^64 − 1, and descending reverses both

#### Scenario: Floating keys
- **WHEN** rows are ordered ascending by a `DOUBLE` key and by a `FLOAT` key holding -inf, -1.5, the smallest negative subnormal, -0.0, 0.0, 1.5, +inf, a NaN with the sign bit clear, a NaN with the sign bit set, and a null
- **THEN** each order is -inf, -1.5, the negative subnormal, -0.0, 0.0, 1.5, +inf, then the two NaNs as one tied run, then the null, and descending reverses the value order with the null first; native's order, recorded in the node-scan fixture captures `order-by-S-*`, differs in the places of -0.0 and the negative NaN

#### Scenario: Exact numeric keys
- **WHEN** rows are ordered ascending by an `INT128` key holding `-2^127`, -1, 0, 2^64 − 1, 2^64 and `2^127 − 1`, by a `UINT128` key holding 0, 2^64 and 2^128 − 1, and by `DECIMAL(4, 2)` and `DECIMAL(38, 10)` keys holding negative, zero and positive values
- **THEN** each order is numeric, equals the order native returns for the same rows, the null is last, and descending reverses it

#### Scenario: Timestamp keys
- **WHEN** rows are ordered ascending by a key of each timestamp type holding the unit's `INT64` minimum, a value before the epoch, zero, a value after the epoch, the unit's `INT64` maximum and a null
- **THEN** each order is numeric over the stored values, equals the order native returns for the same rows, recorded in the node-scan fixture manifest, the null is last, and descending reverses it

#### Scenario: Top-k and MIN/MAX agree
- **WHEN** `ORDER BY x LIMIT 1`, `ORDER BY x DESC LIMIT 1` over the non-null rows, `min(x)` and `max(x)` run over `DOUBLE` and `FLOAT` values holding NaNs of both signs, signed zeros, infinities and nulls, in every execution mode with 1 and 4 workers
- **THEN** the ascending row's value equals `min(x)` and the descending row's value equals `max(x)`, a NaN up to its payload

#### Scenario: NaN run in a window
- **WHEN** a full sort and top-k windows before, inside, across and beyond the NaN run run over `DOUBLE` and `FLOAT` keys holding NaNs of both signs and several payloads and nulls, ascending and descending, with 1 and 4 workers and input long enough for top-k reductions
- **THEN** every result equals the reference order's window under the tie contract, the NaNs forming one tied run

#### Scenario: Interval keys
- **WHEN** `ORDER BY n.i` runs ascending and descending over `1 day`, `30 days`, `1 month`, `29 days 24 hours` and `31 days`
- **THEN** `1 day` orders first and `31 days` last, the three equal values are adjacent, and each row keeps its original spelling in the output

### Requirement: Null placement
A null key value SHALL sort after every non-null value of that key when the key is ascending, and before every non-null value when it is descending, as native `v0.22.1` does. Two null values of one key SHALL be equal for that key.

#### Scenario: Nulls last ascending
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday` runs over people of whom some have no birthday
- **THEN** every row with a null birthday follows every row with a birthday

#### Scenario: Nulls first descending
- **WHEN** the same query runs with `ORDER BY p.birthday DESC`
- **THEN** every row with a null birthday precedes every row with a birthday

#### Scenario: Null equal for a later key
- **WHEN** rows `(null, 2)`, `(null, 1)`, and `(5, 0)` are ordered by both keys ascending
- **THEN** the result is `(5, 0)`, `(null, 1)`, `(null, 2)`

### Requirement: Tie contract
Rows whose order keys are all equal are tied. Any arrangement of tied rows SHALL be correct, and a cut by `SKIP` or `LIMIT` through a tied run SHALL be correct with any members of that run. Tests and native comparisons SHALL accept every valid arrangement and SHALL NOT require native's choice. With one worker, repeated runs SHALL give the same sequence.

#### Scenario: Ties in a full sort
- **WHEN** a result holds several rows with equal keys and different payloads
- **THEN** the tied rows are adjacent, and the comparison accepts them in any order

#### Scenario: Limit cuts through a tie
- **WHEN** `ORDER BY` with `LIMIT 2` runs over keys `1`, `2`, `2`, `2`, and `3`
- **THEN** the result is the row with key `1` followed by one of the three rows with key `2`

#### Scenario: Single-worker order is stable across runs
- **WHEN** an ordered query with ties runs twice with one worker
- **THEN** both results list identical rows in identical order

### Requirement: Skip and limit window
An order-by with a skip `s` and a limit `l` SHALL return rows `s` to `s + l − 1` of a valid full order of its input, or fewer when the input is shorter. A limit of 0 SHALL return no row. A skip without a limit SHALL return every row from `s` on. The window SHALL be the same whether the plan uses a top-k or a full sort.

#### Scenario: Skip and limit combinations
- **WHEN** an ordered query over 10 rows runs with `LIMIT 3`, `SKIP 2 LIMIT 3`, `SKIP 8 LIMIT 5`, `SKIP 12 LIMIT 1`, `SKIP 4`, and `LIMIT 0`
- **THEN** it returns rows 0–2, 2–4, 8–9, no row, 4–9, and no row of the full order

#### Scenario: Top-k equals sort plus window
- **WHEN** the same `ORDER BY … SKIP s LIMIT l` runs as a top-k and as a full sort followed by skip and limit, over inputs with ties and nulls, including a null key at the window's last row
- **THEN** both results are valid under the tie contract and hold the same rows before the last tied run

#### Scenario: Limit 0 keeps nothing
- **WHEN** a top-k with limit 0 runs
- **THEN** the result has no row and the top-k stores no row

### Requirement: Window counts result rows
`SKIP` and `LIMIT` SHALL count result rows, after factorization and multiplicity are expanded. A sorted input row with an unflat payload group of `n` selected tuples and multiplicity `m` SHALL count as `n × m` rows, and a window boundary inside it SHALL cut its tuples.

#### Scenario: Window inside an unflat group
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID < 1000003 RETURN a.ID, b.ID ORDER BY a.ID SKIP 1 LIMIT 3` runs, and the first person has more than four neighbours
- **THEN** it returns 3 pairwise distinct rows, each pairing the first person with one of its neighbours, as native `v0.22.1` does

#### Scenario: Multiplicity in the window
- **WHEN** an ordered input row with multiplicity 3 is the first row of the order and `LIMIT 2` applies
- **THEN** the result holds that row twice

### Requirement: Factorized payloads preserved
An order-by SHALL store a payload group that stays unflat at its input as one factorized range per sorted row, and emit it unflat. Sorting SHALL NOT flatten it, and a row's multiplicity SHALL be stored once as its weight, never as copies. Only the result boundary flattens such rows.

#### Scenario: Unflat payload not flattened
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID ORDER BY a.ID` runs, where `b` is an unflat group at the order-by
- **THEN** the result equals the flattened reference, and the profile records no flattened rows or copied bytes for the order-by other than its stored payload bytes

### Requirement: Results independent of workers
For the same input, an ordered result SHALL be a valid order with one worker and with several workers, and the results SHALL be equal as sequences up to the arrangement of tied rows.

#### Scenario: Worker sweep
- **WHEN** a full sort and a top-k over string and integer keys with ties run with 1 and 4 workers
- **THEN** every result is a valid order, and all results are equal up to tied rows

### Requirement: Bounded top-k state
Each worker's top-k state SHALL hold at most `max(10 240, 2 × (skip + limit))` sorted rows plus one input batch, whatever the input size. When `skip + limit` overflows, the order-by SHALL run as a full sort with the window applied at its result.

#### Scenario: Large input, small k
- **WHEN** a top-k with `LIMIT 10` runs with one worker over 200 000 rows
- **THEN** its stored rows never exceed 10 240 plus one batch, and its state bytes stay below the full sort's state bytes for the same input

#### Scenario: Overflowing window
- **WHEN** an order-by with skip `2^62` and limit `2^62` is executed
- **THEN** it runs as a full sort and returns no row for an input shorter than the skip

### Requirement: Arrow-shaped sort state
Every stored payload, key, and weight column of a sorted run SHALL use the Arrow-compatible execution layout, so a run can be written as Arrow record batches without conversion. A factorized payload range SHALL be stored in Arrow list layout.

#### Scenario: Run columns read as Arrow
- **WHEN** a sorted run's payload and weight columns are wrapped as Arrow vectors without copying
- **THEN** the vectors hold the run's rows in sorted order exactly

### Requirement: Order-by memory accounting and limit
All sort and top-k state, including scratch used to sort, SHALL be leased from the `EXECUTION` pool through the query governor. Live Java objects SHALL NOT scale with input rows. Without a spill directory, a reservation the governor denies SHALL fail the query with `LBJ-processor-memory-limit` and release all order-by state. With a spill directory, a full sort SHALL spill its state instead (requirement "Full sort spills sorted runs"), and a top-k, whose state is bounded, SHALL not spill.

#### Scenario: Memory limit
- **WHEN** a full sort runs without a spill directory under a governor limit smaller than its state
- **THEN** it fails with `LBJ-processor-memory-limit`, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of row count
- **WHEN** the same full sort runs over one thousand and over one hundred thousand rows
- **THEN** live heap objects of the sort state differ only by the change in chunk count

#### Scenario: Cancellation mid-sort
- **WHEN** a query is cancelled while workers append to the sort and again while the result scan merges
- **THEN** it fails with the cancellation diagnostic, and the query scope reports no leak

### Requirement: Steady-state order-by allocation
In steady state, the sink SHALL allocate no Java object per row and no heap array or native buffer per batch, except at chunk growth, which SHALL be geometric. Sorting SHALL allocate no Java object per row. The result scan SHALL allocate no Java object per emitted row.

#### Scenario: Sink, sort, and scan budget
- **WHEN** many same-shape batches with `INT64`, `DATE`, `BOOL`, and `STRING` keys are sorted and scanned, as a full sort and as a top-k
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records allocations only at chunk and scratch growth

### Requirement: Order-by profile
The execution profile SHALL report, per order-by operator: input rows, rows stored, sorted runs, rows emitted, and state bytes. A top-k SHALL also report its reductions and the input rows its boundary rejected.

#### Scenario: Counters match work
- **WHEN** a full sort over 1 000 rows runs with one worker
- **THEN** the profile reports 1 000 input rows, 1 000 rows stored, 1 sorted run, and 1 000 rows emitted

#### Scenario: Top-k counters
- **WHEN** a top-k with `LIMIT 5` runs with one worker over 50 000 rows
- **THEN** the profile reports 50 000 input rows, at least one reduction, a positive count of boundary-rejected rows, and 5 rows emitted

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, each integer type, `SERIAL`, `DATE` and each timestamp type as a fixed width of the type's byte width with a sign flip for signed types and none for unsigned types, `INT128` as its big-endian high word with the sign bit flipped followed by its big-endian low word, `UINT128` as its big-endian high word followed by its big-endian low word, `DECIMAL` as its physical integer type, `INTERVAL` as 16 bytes, its `keyDays` big-endian with the sign bit flipped followed by its `keyMicro` big-endian, `FLOAT` and `DOUBLE` as their bit pattern with every NaN first replaced by the canonical NaN (`0x7fc00000`, `0x7ff8000000000000`), then all bits inverted when the sign bit is set and otherwise the sign bit flipped, computed without a data-dependent branch, and `STRING` as UTF-8. The value normalization (sign flip, floating transform and descending inversion) SHALL be a per-value kernel definition. The encoded bytes of `BOOL`, `INT64`, `DATE` and `STRING` keys SHALL be unchanged, and the admitted order-key types SHALL be `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, the timestamp types, `INTERVAL` and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, the `DOUBLE` and `FLOAT` values -0.0, 0.0, ±inf and NaNs of both signs, the `INT128` values -1 and 2^64, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern, and all NaNs of one type encode alike

#### Scenario: Timestamp keys encode as INT64
- **WHEN** the same stored value is encoded as an `INT64` key and as a key of each timestamp type, ascending and descending
- **THEN** all encoded keys are byte-identical

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types is mapped
- **THEN** mapping fails with an unsupported-feature diagnostic before any sort state is built

#### Scenario: Interval keys encode the normalized key
- **WHEN** `1 month` and `30 days` are encoded
- **THEN** the encoded bytes are identical, and the encoded order equals the reference order of seeded values

### Requirement: Nested sort payloads
Full sort and top-k SHALL store and emit nested payload columns through the shared nested value operations while preserving existing factorization and multiplicity rules. SQL order-key admission SHALL remain the scalar order-key types; nested payload support SHALL not admit nested order keys.

#### Scenario: Full sort and top-k carry children
- **WHEN** internal operator tests sort scalar keys carrying list, fixed-list, struct and dense-union payloads, including null parents and children
- **THEN** full sort and top-k emit the matching nested payload for every retained row, and their windows agree up to the existing tie contract

#### Scenario: Nested key stays unsupported
- **WHEN** a nested ORDER BY key is mapped
- **THEN** it fails through the existing unsupported-order-key diagnostic before sort state is allocated

#### Scenario: Factorized nested payload
- **WHEN** a selected unflat payload group containing nested values and multiplicity is sorted on a supported scalar key
- **THEN** the group remains factorized through sort, its nested child domains remain intact, and only the existing result collector performs counted flattening

### Requirement: Nested sort cleanup and allocation
Nested sort storage SHALL use the database-governed execution pool and reusable child buffers. Growth, top-k reduction, failure and cancellation SHALL release discarded descendants and preserve retained payloads without per-row objects or per-batch arrays.

#### Scenario: Top-k reduction releases children
- **WHEN** repeated top-k reductions discard rows with large nested payloads
- **THEN** only retained rows remain logically visible, discarded child stores are reclaimed or bounded by pool policy, and the steady-state allocation measurement confirms the documented steady-state shell budget

#### Scenario: Sort memory denial
- **WHEN** child-store growth exceeds the execution memory limit
- **THEN** the managed memory diagnostic is raised and parent, child and scratch bytes return to baseline after cleanup

### Requirement: Top-k boundary pre-filter on the leading key
When a top-k run has a boundary and its first order key is an 8-, 4-, 2- or 1-byte key of the rows' chunk, the sink SHALL drop, before encoding any key of a batch, every row whose first key orders strictly after the boundary's first key, and SHALL encode and compare with the boundary as before only the remaining rows. The comparison SHALL normalize each value with the same order-key definition as the encoding, nulls, direction, NaN and signed zeros included, so the rows it keeps are exactly those whose encoded first key is at most the boundary's; ties SHALL reach the record comparison. Rows it drops SHALL count as rows the boundary rejected.

#### Scenario: Pre-filter agrees with the encoded keys
- **WHEN** the pre-filter runs over 8-, 4-, 2- and 1-byte keys, signed, unsigned and floating, ascending and descending, with nulls, ties, NaN, signed zeros and extremes, over a sliced view and gapped positions
- **THEN** it keeps exactly the rows whose encoded first key is at most the boundary's encoded first key, in their order

#### Scenario: Top-k equals the sorted window
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction
- **THEN** its rows equal the full sort's window under the tie contract, and the profile reports boundary-rejected rows

### Requirement: Generated top-k encode and pre-filter
A generated top-k stage SHALL run the leading-key boundary pre-filter where requirement "Top-k boundary pre-filter on the leading key" applies and encode every order key of the kept rows in one pass per row, with the order-key definitions, so each encoded record and each kept row equals the interpreted sink's. Sorting, compaction and record comparison SHALL stay the shared implementation.

#### Scenario: Records equal the interpreted encoding
- **WHEN** seeded batches of one-, two- and three-key schemas over every order-key type, ascending and descending, with nulls, ties, NaN, signed zeros and strings longer than the prefix, run through a generated and an interpreted top-k sink
- **THEN** after every batch both runs hold the same encoded records in the same order, and the profile reports the same boundary-rejected rows

#### Scenario: Top-k window generated
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs in eager mode with the optimizer rule `GeneratedTopK` over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction
- **THEN** its rows equal the full sort's window under the tie contract

### Requirement: Full sort spills sorted runs
With a spill directory, each worker of a full sort SHALL register one spillable consumer and check its grant once per batch. A seal SHALL sort the open run and copy it in sorted order into blocks of bounded rows, which form one sealed run; a sealed run SHALL be written as an Arrow IPC spill file with one record batch per block holding the key records, the weights, the payload columns in their execution layout, and each unflat payload group as a list of its columns. Without a spill directory, the sink SHALL register nothing.

#### Scenario: Full sort spills and completes
- **WHEN** an `ORDER BY` over three hundred thousand rows with string, `INT64` and `DOUBLE` keys runs with a spill directory under a small query limit, with one and with several workers
- **THEN** it spills runs and returns the rows of the same query without spilling, in an order the tie contract allows, and leaves no spill file and no leak

#### Scenario: Top-k never spills
- **WHEN** an `ORDER BY ... LIMIT 10` runs with a spill directory under a small query limit
- **THEN** it spills nothing and returns the rows of the same query without a limit

### Requirement: Merge reads spilled runs block by block
The result scan SHALL merge the runs with one resident block per run: a run in memory SHALL be pinned while it is merged, and a spilled block SHALL be read back and validated before use. An exhausted block SHALL be released before the next is read, except while a row of it is still being emitted. When the runs' largest blocks do not fit the scan's room together, the scan SHALL first merge runs in groups into new spilled runs until they fit. Skip and limit, null placement, the tie contract and factorized payloads SHALL be unchanged.

#### Scenario: Factorized payloads and a window
- **WHEN** a full sort with an unflat payload group, `SKIP` and `LIMIT` spills under a small limit
- **THEN** it returns the rows of the same query without spilling, the payload group stays factorized, and the window counts result rows

#### Scenario: Merge passes
- **WHEN** a full sort spills more runs than one merge can hold blocks of within the room
- **THEN** the scan merges in passes and returns the rows of the same query without spilling

### Requirement: Order-by spill cleanup and profile
Every sorted run and block SHALL be released exactly once on success, failure and cancellation, before the state holding it closes, and no spill file SHALL remain. The profile SHALL report, per full sort, its spilled bytes and runs, runs spilled by another thread, bytes read back and merge passes.

#### Scenario: Cancellation while spilling or merging
- **WHEN** a spilling full sort is cancelled at several points while it writes runs and while it merges
- **THEN** it returns its rows or fails with the cancellation diagnostic, and no spill file or spill byte remains
