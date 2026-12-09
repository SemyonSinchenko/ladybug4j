## MODIFIED Requirements

### Requirement: Aggregate memory accounting and limit
All aggregate state, directory, and string memory SHALL be leased from the `EXECUTION` pool through the query governor. Live Java objects SHALL NOT scale with input rows or groups. Without a spill directory, a reservation the governor denies SHALL fail the query with `LBJ-processor-memory-limit` and release all aggregate state. With a spill directory, the grouped aggregate, the `DISTINCT` aggregates and the distinct SHALL spill their state instead (requirement "Aggregate state spills under its grant"), and SHALL fail with `LBJ-processor-memory-limit` only when the memory their merge cannot do without does not fit.

#### Scenario: Memory limit
- **WHEN** a grouped aggregate runs without a spill directory under a governor limit smaller than its state
- **THEN** it fails with `LBJ-processor-memory-limit`, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of group count
- **WHEN** the same aggregate shape runs with one thousand and with one hundred thousand groups
- **THEN** live heap objects of the aggregate state differ only by the change in chunk count

## ADDED Requirements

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
