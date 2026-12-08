## ADDED Requirements

### Requirement: Memory classes
With spilling on, every byte a query reserves in `EXECUTION` SHALL be one of three classes: spillable, held by a registered consumer's runs; pinned, held by state that a reader of the current or a later pipeline needs in memory; or working, everything else. The class SHALL be set by the operator that owns the memory, and the memory status SHALL report each query's bytes per class.

#### Scenario: Classes add up
- **WHEN** a query with a test consumer, a pinned finalized state and running workers is sampled during execution
- **THEN** the memory status reports its spillable, pinned and working bytes, and their sum equals the query's reserved execution bytes

### Requirement: Fair grants from measured bytes
With spilling on, the database SHALL give each live spillable consumer a grant, the most bytes it may hold. Grants SHALL be computed from measured bytes only: the budget, the client-result bytes, every query's pinned and working bytes, and every consumer's bytes. A planner estimate SHALL NOT be an input. The room left after client results, pinned and working bytes SHALL be shared max-min fairly: evenly between the queries that have live consumers, then evenly between a query's consumers, each capped by its query limit, with the unused part of a share given to the others. Grants SHALL be recomputed when a query, pipeline or consumer starts or ends, when state is pinned or unpinned, and when a consumer reaches its grant, and never per batch.

#### Scenario: Two queries share the room
- **WHEN** two queries each run a test consumer that wants more than half the room
- **THEN** each consumer's grant is half the room, both complete by spilling, and neither query fails for memory

#### Scenario: A small consumer leaves its share to others
- **WHEN** one query's consumer holds 1 MiB and another query's consumer wants most of the room
- **THEN** the second consumer's grant is the room minus the first consumer's bytes, and it does not spill while that room is free

#### Scenario: First come does not take everything
- **WHEN** a query's consumer has borrowed most of the room and a second query then starts a consumer
- **THEN** the first consumer's grant falls to its fair share, its borrowed bytes are spilled, and the second consumer obtains its fair share without failing

### Requirement: A consumer at its grant spills itself
A spillable consumer SHALL declare an upper bound of one batch's growth, and SHALL check at each batch boundary, before the batch grows its state, that its open run plus that growth stays within its fair share and its bytes plus that growth stay within its grant. Otherwise it SHALL seal its open run, ask for more, and, when refused, spill its own sealed runs on its own thread until its bytes plus that growth fit its grant. The room SHALL be computed after setting aside one batch's growth of every consumer. A consumer SHALL NOT wait for memory and SHALL NOT wait for another operator to spill.

#### Scenario: Consumer stays within its grant
- **WHEN** a test consumer appends ten times its grant under a fixed budget
- **THEN** its bytes never exceed its grant plus one batch's growth, it never enters a memory wait, and it completes with every appended value read back

#### Scenario: Consumers at their grants leave room for their next batch
- **WHEN** two queries' consumers grow concurrently until each holds its whole grant
- **THEN** each next batch still fits the budget, both complete by spilling, and neither waits until the memory wait timeout

### Requirement: Denied reservations free spillable memory themselves
With spilling on, a reservation that the query limit or the budget denies SHALL, before it fails or waits, spill sealed, unpinned runs on its own thread until the shortfall is covered: first bytes borrowed beyond fair shares, then its own query's runs above their grants, then any run of its own query, largest first. It SHALL NOT push another query below its fair share. It SHALL ask consumers whose bytes are in open runs above their grants to seal at their next batch boundary. While it waits, every poll SHALL first spill runs that became spillable. It SHALL fail with the managed memory error only when the wait times out with no spillable run left.

#### Scenario: Every worker denied at once
- **WHEN** all workers of a query with test consumers are denied in the same instant, with one scheduler thread per worker and no spare thread
- **THEN** the query completes by spilling, within one memory wait timeout, and no worker fails for memory

#### Scenario: Saturated scheduler
- **WHEN** every scheduler thread is waiting for memory and the runs that would free memory belong to workers whose tasks have ended
- **THEN** the waiting threads spill those runs themselves and every query completes, without a thread becoming free first

#### Scenario: Query limit denial spills
- **WHEN** a reservation passes the query limit while the query's consumers hold sealed runs
- **THEN** the runs are spilled on the requesting thread, the reservation succeeds, and no memory error is raised

#### Scenario: No spillable memory left
- **WHEN** several queries run at a budget smaller than their working memory together, with nothing spillable
- **THEN** each query either completes or fails with the managed memory error within its wait timeout, and none hangs

### Requirement: Pipeline start reserves each consumer's minimum
With spilling on, a pipeline with spillable consumers SHALL start only when each of its consumers can obtain the minimum run size within the room. Otherwise the start SHALL wait, under the memory wait timeout and observing cancellation, and then fail with the managed memory error naming the minimum, before any worker of the pipeline runs.

#### Scenario: Room too small at start
- **WHEN** a pipeline with 16 test consumers starts while the room is below 16 minimum runs, and no other query releases memory
- **THEN** it fails after the wait timeout with the managed memory error naming the minimum run size, and none of its workers ran

### Requirement: Spill options of a database
A database SHALL take a spill directory, absent by default, and a spill quota in bytes, 0 by default meaning no quota, as options next to its memory budget, and SHALL report them in its memory status.

#### Scenario: Options reported
- **WHEN** a database opens with a spill directory and a 1 GiB quota
- **THEN** its memory status reports the directory, a quota of 1,073,741,824 bytes and zero spill bytes
