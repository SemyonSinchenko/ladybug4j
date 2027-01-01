# order-by Specification

## Purpose

Executes Cypher `ORDER BY`, with and without `SKIP` and `LIMIT`, as a full sort or a bounded top-k, with an explicit tie contract and sort state that a full sort, and a top-k with a large bound, spill as sorted runs under a configured spill directory. Memory, cleanup, steady-state allocation, generated-path equivalence, state layout and generic spill rules are those of processor/pipeline-runtime "Operator resource contract", "Arrow-shaped operator state" and "Operator spill contract".

## Requirements

### Requirement: Key ordering
Rows SHALL be ordered by the keys left to right, each ascending or descending (reversing the value order) as written: `BOOL` false first; signed integers, `SERIAL`, `INT128`, `DECIMAL`, `DATE`, timestamps numerically; unsigned types as unsigned; `FLOAT`/`DOUBLE` per expression/scalar-engine "Floating-point order and equality", all NaNs one tied run; `INTERVAL` per "Interval equality and order", rows keeping their spelling; `STRING` by unsigned bytes, a proper prefix smaller.

#### Scenario: Mixed directions
- **WHEN** rows `(1, "b")`, `(2, "a")`, `(1, "a")`, and `(2, "b")` are ordered by the first key ascending and the second descending
- **THEN** the result is `(1, "b")`, `(1, "a")`, `(2, "b")`, `(2, "a")`

#### Scenario: String byte order
- **WHEN** `"b"`, `"ab"`, `"a"`, `"é"`, `""`, and two strings of 20 bytes that share their first 15 bytes are ordered ascending
- **THEN** `""` is first and `"é"` is last, `"a"` precedes `"ab"`, and the two long strings follow their first differing byte

#### Scenario: Ordering of every key type
- **WHEN** rows are ordered ascending and descending by `BOOL`, `INT64`, `DATE` and `STRING` keys differing only in the last key; by `INT8` -128, -1, 0, 127 and `UINT64` 0, 1, 2^63, 2^64 − 1; by `INT128` `-2^127`, -1, 0, 2^64 − 1, 2^64, `2^127 − 1`, `UINT128` 0, 2^64, 2^128 − 1 and `DECIMAL(4, 2)`/`DECIMAL(38, 10)` values; and by each timestamp type's `INT64` minimum, a pre-epoch value, zero, a later value, its maximum and a null
- **THEN** the order follows the first differing key, each in numeric (unsigned for unsigned types) order with the null last, and descending reverses it

#### Scenario: Floating keys
- **WHEN** rows are ordered ascending by a `DOUBLE` key and by a `FLOAT` key holding -inf, -1.5, the smallest negative subnormal, -0.0, 0.0, 1.5, +inf, a NaN with the sign bit clear, a NaN with the sign bit set, and a null
- **THEN** each order is -inf, -1.5, the negative subnormal, -0.0, 0.0, 1.5, +inf, then the two NaNs as one tied run, then the null, and descending reverses the value order with the null first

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
A null key value SHALL sort after every non-null value of that key when the key is ascending, and before every non-null value when it is descending. Two null values of one key SHALL be equal for that key.

#### Scenario: Nulls last ascending, first descending
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday` runs over people of whom some have no birthday, ascending and with `DESC`
- **THEN** every row with a null birthday follows every row with a birthday ascending, and precedes them descending

#### Scenario: Null equal for a later key
- **WHEN** rows `(null, 2)`, `(null, 1)`, and `(5, 0)` are ordered by both keys ascending
- **THEN** the result is `(5, 0)`, `(null, 1)`, `(null, 2)`

### Requirement: Tie contract
Rows whose order keys are all equal are tied. Any arrangement of tied rows SHALL be correct, and a cut by `SKIP` or `LIMIT` through a tied run SHALL be correct with any members of that run. Tests and oracle comparisons SHALL accept every valid arrangement. With any number of workers, including one, repeated runs MAY arrange tied rows differently; every result SHALL be a valid order, equal to the others up to tied rows.

#### Scenario: Ties in a full sort
- **WHEN** a result holds several rows with equal keys and different payloads
- **THEN** the tied rows are adjacent, and the comparison accepts them in any order

#### Scenario: Limit cuts through a tie
- **WHEN** `ORDER BY` with `LIMIT 2` runs over keys `1`, `2`, `2`, `2`, and `3`
- **THEN** the result is the row with key `1` followed by one of the three rows with key `2`

#### Scenario: Worker sweep
- **WHEN** an ordered query with ties runs twice with one worker, and a full sort and a top-k over string and integer keys with ties run with 1 and 4 workers
- **THEN** every result is a valid order equal to the others up to tied rows

### Requirement: Skip and limit window
An order-by with a skip `s` and a limit `l` SHALL return rows `s` to `s + l − 1` of a valid full order of its input, or fewer when the input is shorter; a limit of 0 returns no row, and a skip without a limit every row from `s` on, whether the plan uses a top-k or a full sort. `SKIP` and `LIMIT` SHALL count result rows after expansion: a sorted row with an unflat payload group of `n` selected tuples and multiplicity `m` counts as `n × m` rows, and a window boundary inside it cuts its tuples.

#### Scenario: Skip and limit combinations
- **WHEN** an ordered query over 10 rows runs with `LIMIT 3`, `SKIP 2 LIMIT 3`, `SKIP 8 LIMIT 5`, `SKIP 12 LIMIT 1`, `SKIP 4`, and `LIMIT 0`, the last also from a plan optimized without `EmptyLimitFolding`
- **THEN** it returns rows 0–2, 2–4, 8–9, no row, 4–9, and no row of the full order, and the top-k with limit 0 of the plan without the step stores no row

#### Scenario: Top-k equals sort plus window
- **WHEN** the same `ORDER BY … SKIP s LIMIT l` runs as a top-k and as a full sort followed by skip and limit, over inputs with ties and nulls, including a null key at the window's last row
- **THEN** both results are valid under the tie contract and hold the same rows before the last tied run

#### Scenario: Window inside an unflat group
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID < 1000003 RETURN a.ID, b.ID ORDER BY a.ID SKIP 1 LIMIT 3` runs, and the first person has more than four neighbours
- **THEN** it returns 3 pairwise distinct rows, each pairing the first person with one of its neighbours

#### Scenario: Multiplicity in the window
- **WHEN** an ordered input row with multiplicity 3 is the first row of the order and `LIMIT 2` applies
- **THEN** the result holds that row twice

### Requirement: Factorized payloads preserved
An order-by SHALL store a payload group that stays unflat at its input as one factorized range per sorted row, in Arrow list layout, and emit it unflat. Sorting SHALL NOT flatten it, and a row's multiplicity SHALL be stored once as its weight, never as copies. Only the result boundary flattens such rows.

#### Scenario: Unflat payload not flattened
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID ORDER BY a.ID` runs, where `b` is an unflat group at the order-by
- **THEN** the result equals the flattened reference, and the profile records no flattened rows or copied bytes for the order-by other than its stored payload bytes

#### Scenario: Run columns read as Arrow
- **WHEN** a sorted run's payload and weight columns are wrapped as Arrow vectors without copying
- **THEN** the vectors hold the run's rows in sorted order exactly

### Requirement: Bounded top-k state
Each worker's top-k state SHALL hold at most a bound of sorted rows plus one input batch, whatever the input size; the default bound is `max(10 240, 2 × (skip + limit))` rows. A top-k that spills ("Full sort spills sorted runs") SHALL keep that bound for its open run and at most `skip + limit` rows in each sealed run. When `skip + limit` overflows, the order-by SHALL run as a full sort with the window applied at its result. The top-k result SHALL equal the full sort's window under the tie contract, on the interpreted and the generated path.

#### Scenario: Large input, small k
- **WHEN** a top-k with `LIMIT 10` runs with one worker over 200 000 rows
- **THEN** its stored rows never exceed the default bound of 10 240 plus one batch, and its state bytes stay below the full sort's state bytes for the same input

#### Scenario: Overflowing window
- **WHEN** an order-by with skip `2^62` and limit `2^62` is executed
- **THEN** it runs as a full sort and returns no row for an input shorter than the skip

#### Scenario: Top-k equals the sorted window
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction, interpreted and in eager mode with the optimizer rule `GeneratedTopK`
- **THEN** its rows equal the full sort's window under the tie contract, and the profile reports boundary-rejected rows

#### Scenario: Generated records equal interpreted ones
- **WHEN** seeded batches of one-, two- and three-key schemas over every order-key type, ascending and descending, with nulls, ties, NaN, signed zeros and strings longer than the prefix, run through a generated and an interpreted top-k sink
- **THEN** after every batch both runs hold the same encoded records in the same order, and the profile reports the same boundary-rejected rows

### Requirement: Order-by profile counters
Per order-by operator, the profile SHALL report input rows, rows stored, sorted runs, rows emitted, and state bytes; a top-k SHALL also report its reductions and the input rows its boundary rejected; a full sort, and a top-k that spills, SHALL also report its merge passes and the spill counters of processor/pipeline-runtime "Operator spill contract".

#### Scenario: Counters match work
- **WHEN** a full sort over 1 000 rows, and a top-k with `LIMIT 5` over 50 000 rows, run with one worker
- **THEN** the sort reports 1 000 input rows, 1 000 rows stored, 1 sorted run, and 1 000 rows emitted; the top-k 50 000 input rows, at least one reduction, a positive count of boundary-rejected rows, and 5 rows emitted

### Requirement: One order-key encoding per value form
The admitted order-key types SHALL be `BOOL`, every integer type, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, timestamps, `INTERVAL` and `STRING`; other keys SHALL fail mapping with an unsupported-feature diagnostic before sort state exists. Each type SHALL be encoded by its value form's owner, with normalization (sign flip, floating transform, descending inversion) a branch-free per-value kernel definition, so encoded order equals reference order.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, the `DOUBLE` and `FLOAT` values -0.0, 0.0, ±inf and NaNs of both signs, the `INT128` values -1 and 2^64, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern (integers, `DATE` and timestamps at their width with the sign bit flipped for signed types; 128-bit types as big-endian high word, sign-flipped if signed, then low word; `DECIMAL` as its physical integer; `INTERVAL` as `keyDays` big-endian sign-flipped then `keyMicro`; floats with NaN canonicalized, then all bits inverted when negative and otherwise the sign bit flipped; `STRING` as UTF-8), the `BOOL`, `INT64`, `DATE` and `STRING` bytes are unchanged, and all NaNs of one type encode alike

#### Scenario: Equal values encode alike
- **WHEN** the same stored value is encoded as an `INT64` key and as a key of each timestamp type, and `1 month` and `30 days` are encoded, ascending and descending
- **THEN** the encoded keys of each set are byte-identical

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types, a nested key included, is mapped
- **THEN** mapping fails with an unsupported-feature diagnostic before any sort state is built

### Requirement: Nested sort payloads
Full sort and top-k SHALL store and emit nested payload columns through the shared nested value operations, keeping the factorization and multiplicity rules, and SHALL release discarded descendants on growth, top-k reduction, failure and cancellation while keeping retained payloads. Nested payload support SHALL NOT admit nested order keys.

#### Scenario: Full sort and top-k carry children
- **WHEN** internal operator tests sort scalar keys carrying list, fixed-list, struct and dense-union payloads, including null parents and children
- **THEN** full sort and top-k emit the matching nested payload for every retained row, and their windows agree up to the tie contract

#### Scenario: Factorized nested payload
- **WHEN** a selected unflat payload group containing nested values and multiplicity is sorted on a supported scalar key
- **THEN** the group remains factorized through sort, its nested child domains remain intact, and only the result collector performs counted flattening

#### Scenario: Top-k reduction releases children
- **WHEN** repeated top-k reductions discard rows with large nested payloads
- **THEN** only retained rows remain visible, discarded child stores are reclaimed or bounded by pool policy, and the steady-state shell budget holds

#### Scenario: Sort memory denial
- **WHEN** child-store growth exceeds the execution memory limit
- **THEN** the query fails with `LBJ-processor-memory-limit` and parent, child and scratch bytes return to baseline after cleanup

### Requirement: Full sort spills sorted runs
With a spill directory, each full-sort worker, and each worker of a top-k whose `2 × (skip + limit)` passes the smallest reduction threshold (five vectors of rows: 10 240 at the default vector capacity), SHALL register one spillable consumer and check its grant once per batch; a top-k with a smaller bound SHALL NOT spill. A seal SHALL sort the open run and copy it, for a top-k only its first `skip + limit` rows, in sorted order into blocks of bounded rows forming one sealed run, written as an Arrow IPC spill file with one record batch per block holding the key records, weights, payload columns in execution layout, and each unflat payload group as a list of its columns.

#### Scenario: Full sort spills and completes
- **WHEN** an `ORDER BY` over three hundred thousand rows with string, `INT64` and `DOUBLE` keys runs with a spill directory under a small query limit, with one and with several workers
- **THEN** it spills runs and returns the rows of the same query without spilling, in an order the tie contract allows, and leaves no spill file and no leak

#### Scenario: Top-k never spills
- **WHEN** an `ORDER BY ... LIMIT 10` runs with a spill directory under a small query limit
- **THEN** it spills nothing and returns the rows of the same query without a limit

#### Scenario: Top-k with a large bound spills
- **WHEN** top-k queries over three hundred thousand rows with a skip of half the rows and a limit of 10, a skip of 17 and a limit of a third of the rows, and a skip of all but five rows, run with a spill directory under a small query limit that the top-k's state passes, with one and with three workers
- **THEN** each spills runs and returns the rows of the same query without spilling, and leaves no spill file and no leak

#### Scenario: Which top-k spills
- **WHEN** the spill rule is asked for `skip + limit` of 0, of half the smallest reduction threshold, and of one more, at vector capacities 1 and 2 048
- **THEN** only the last spills

### Requirement: Merge reads spilled runs block by block
The result scan SHALL merge runs with one resident block per run: an in-memory run pinned while merged, a spilled block read back and validated before use. An exhausted block SHALL be released before the next is read, unless a row of it is still being emitted. When the runs' largest blocks do not fit the room together, the scan SHALL first merge runs in groups into new spilled runs. Window, nulls, ties and factorization SHALL be unchanged; runs and blocks are released before their state closes.

#### Scenario: Factorized payloads and a window
- **WHEN** a full sort with an unflat payload group, `SKIP` and `LIMIT` spills under a small limit
- **THEN** it returns the rows of the same query without spilling, the payload group stays factorized, and the window counts result rows

#### Scenario: Merge passes
- **WHEN** a full sort spills more runs than one merge can hold blocks of within the room
- **THEN** the scan merges in passes and returns the rows of the same query without spilling

#### Scenario: Cancellation while spilling or merging
- **WHEN** a spilling full sort is cancelled at several points while it writes runs and while it merges
- **THEN** it returns its rows or fails with the cancellation diagnostic, and no spill file or spill byte remains
