## MODIFIED Requirements

### Requirement: Bounded waits with managed denial
A reservation in `EXECUTION` or `CLIENT_RESULTS` that still does not fit after eviction SHALL wait
for released memory up to the configured memory wait timeout, whose default is the contract's
memory wait timeout. A wait SHALL observe the query's cancellation. The timeout SHALL be measured on
the manager's clock, the system clock unless a test injects another. On timeout the reservation
SHALL fail with a managed memory error that changes no budget state.

#### Scenario: Wait succeeds after a release
- **WHEN** a reservation waits and another holder releases enough memory before the timeout
- **THEN** the reservation succeeds and the pool's wait count and total wait time increase

#### Scenario: Wait times out
- **WHEN** a reservation waits under a 200 ms configured timeout, no holder releases enough memory, and the manager's clock passes the timeout
- **THEN** it fails with the managed memory error, and the budget's reserved total is unchanged by the attempt

#### Scenario: Wait does not end early
- **WHEN** a reservation waits under a 200 ms configured timeout and the manager's clock has advanced less than that
- **THEN** the reservation is still waiting

#### Scenario: Cancellation interrupts a wait
- **WHEN** a query is cancelled while one of its workers waits for memory
- **THEN** the wait ends within one task poll interval with the query's cancellation outcome, not a memory timeout

#### Scenario: Release never blocks
- **WHEN** a holder releases memory while other threads are waiting
- **THEN** the release completes without acquiring a lock and without waiting for any waiter

### Requirement: No manager call on steady-state batches
Steady-state batch processing SHALL make no call into the database budget. Workers SHALL reach the
budget only when their bounded credit is refilled or returned, and the hierarchy database budget,
query governor, worker credit SHALL keep the existing steady-state allocation budgets.

#### Scenario: Warm scan reaches the budget only at refill
- **WHEN** a warmed worker processes many same-shape batches through pooled buffers
- **THEN** the number of budget reservations made during those batches is zero, and per-batch heap allocation stays within the steady-state budget of `common/vector-memory`
