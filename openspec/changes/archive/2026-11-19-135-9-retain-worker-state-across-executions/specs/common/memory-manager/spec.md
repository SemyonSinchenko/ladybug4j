# Spec Delta

## ADDED Requirements

### Requirement: Statement-retained chunks hold the DERIVED pool
Data chunks retained by a prepared statement SHALL be owned by the statement and reserved in the `DERIVED` pool through a child governor per statement cache, and the database SHALL register one evictor of every cache's idle chunks. An idle retained chunk SHALL be unpinned and released when the manager asks for memory; a chunk taken by a running execution SHALL be pinned until it is returned. A reservation that does not fit the pool SHALL make the execution allocate that chunk per execution instead, without waiting. A statement SHALL open its cache only at its second execution, the database SHALL keep at most 64 caches and release the least recently used beyond that, and closing the database SHALL release every retained byte.

#### Scenario: Pressure evicts idle retained state
- **WHEN** an `EXECUTION` reservation does not fit the free budget, evicting the page cache does not cover it, and a statement cache holds an idle retained chunk
- **THEN** the chunk is released, the reservation succeeds without waiting if that covers the shortfall, and the statement's next execution allocates fresh chunks

#### Scenario: Taken state survives eviction
- **WHEN** eviction runs while an execution is using a retained chunk
- **THEN** that chunk is not released, and it returns to the cache when the execution ends normally

#### Scenario: Close releases
- **WHEN** a database whose prepared statements hold retained chunks closes
- **THEN** the `DERIVED` pool's usage falls by every retained byte and the leak report is empty

#### Scenario: One-shot statements retain nothing
- **WHEN** a statement is prepared and executed once
- **THEN** no retained-chunk cache is opened for it
