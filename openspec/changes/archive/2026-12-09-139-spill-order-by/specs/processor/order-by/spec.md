## MODIFIED Requirements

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

## ADDED Requirements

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
