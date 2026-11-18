# Spec Delta

## ADDED Requirements

### Requirement: Statement-retained worker state holds the DERIVED pool
Worker state retained by a prepared statement SHALL be owned by the statement and reserved in the `DERIVED` pool through one registered evictable consumer per statement cache. An idle retained set SHALL be unpinned and released when the manager asks for memory; a set taken by a running execution SHALL report itself pinned until it is returned. A reservation that does not fit the pool SHALL make the execution build its worker state per execution instead, without waiting. Closing the statement, its connection or the database SHALL release every retained byte.

#### Scenario: Pressure evicts idle retained state
- **WHEN** an `EXECUTION` reservation does not fit the free budget and a statement cache holds an idle retained set
- **THEN** the set is released, the reservation succeeds without waiting if that covers the shortfall, and the statement's next execution builds fresh state

#### Scenario: Taken state survives eviction
- **WHEN** eviction runs while an execution is using a retained set
- **THEN** that set is not released, and it returns to the cache when the execution ends normally

#### Scenario: Close releases
- **WHEN** a connection with prepared statements holding retained state closes
- **THEN** the `DERIVED` pool's usage falls by every retained byte and the leak report is empty
