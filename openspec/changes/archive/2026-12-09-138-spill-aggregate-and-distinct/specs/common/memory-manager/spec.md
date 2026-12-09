## MODIFIED Requirements

### Requirement: A consumer at its grant spills itself
A spillable consumer SHALL declare an upper bound of one batch's growth, and SHALL check at each batch boundary, before the batch grows its state, that its open run plus that growth stays within half its fair share and its bytes plus that growth stay within its grant. When its open run plus that growth passes half its fair share, or a seal was requested, it SHALL seal; when its bytes plus that growth pass its grant, it SHALL ask for more and, when refused, spill its own sealed runs on its own thread until its bytes plus that growth fit its grant. The room SHALL be computed after setting aside one batch's growth of every consumer. A consumer SHALL NOT wait for memory and SHALL NOT wait for another operator to spill. Keeping open runs within half the fair share leaves sealed runs that a reservation denied on the consumer's own thread, in the middle of a batch, can spill, and sealing only for the open run keeps runs from shrinking to one batch while a consumer stays at its grant.

#### Scenario: Consumer stays within its grant
- **WHEN** a test consumer appends ten times its grant under a fixed budget
- **THEN** its bytes never exceed its grant plus one batch's growth, it never enters a memory wait, and it completes with every appended value read back

#### Scenario: Consumers at their grants leave room for their next batch
- **WHEN** two queries' consumers grow concurrently until each holds its whole grant
- **THEN** each next batch still fits the budget, both complete by spilling, and neither waits until the memory wait timeout

#### Scenario: A denial in the middle of a batch finds sealed runs
- **WHEN** one aggregate worker holds its whole grant and its own thread's reservation is denied at the query limit in the middle of a batch
- **THEN** the reservation spills the worker's sealed runs and succeeds, and the query completes

### Requirement: Denied reservations free spillable memory themselves
With spilling on, a reservation that the query limit or the budget denies SHALL, before it fails or waits, spill sealed, unpinned runs on its own thread until the shortfall is covered: first bytes borrowed beyond fair shares, then its own query's runs above their grants, then any run of its own query, largest first. It SHALL NOT push another query below its fair share. It SHALL ask consumers whose bytes are in open runs above their grants to seal at their next batch boundary. A reservation denied at the query limit while other threads are spilling its query's runs SHALL wait for those spills to end, under the memory wait timeout, and then retry, since their bytes return to the query when they end. While it waits, every poll SHALL first spill runs that became spillable. It SHALL fail with the managed memory error only when the wait times out with no spillable run left.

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

#### Scenario: A denial while another worker spills
- **WHEN** an aggregate worker's reservation is denied at the query limit while another worker of the query is writing a run to a spill file
- **THEN** the reservation waits for that spill, retries, and succeeds, and the query completes
