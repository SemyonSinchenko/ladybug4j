## MODIFIED Requirements

### Requirement: Planner statistics lifetime
Statistics SHALL be collected lazily per table, at most once per opened database, and SHALL hold no page lease, pin, or native buffer after collection. A collection publishes only after every table it needs succeeds; failure or cancellation publishes nothing and releases every lease and pin. A closed scope is reported as cancellation before any read. Concurrent collections SHALL be serialized, and a waiting caller SHALL fail deterministically after a bounded wait, publishing nothing. Degree moments SHALL be collected only when the database's optimizer rules read them, per node table a statement binds, over every stored direction bound to that table, under the same rules. Cycle counts SHALL be sampled only when the database's optimizer rules read them, once per cycle shape per opened database, from a bounded, seeded draw of start nodes (exhaustive when the start table has no more nodes than the draw), allocating no Java object per start node or path and holding no governor reservation afterwards; a shape that cannot be counted is remembered as absent and not sampled again. A degree-moment pass, a cycle sample or a seed sample that the memory budget or a governor limit denies SHALL release every lease, pin and reservation it took, leave that statistic out of the statement's statistics without failing the collection, and cache nothing for it, so a later collection computes it again. Closing the storage SHALL make every later collection a cancellation and first wait, at most the bounded wait, for a running collection to end, so the collection's leases end before the database's scope closes.

#### Scenario: Collected once
- **WHEN** two statements that bind the same node and relationship tables are optimized against one open database
- **THEN** the node-table and direction statistics are each computed once

#### Scenario: Balanced resources
- **WHEN** statistics collection completes, fails, or is cancelled
- **THEN** lease, pin, and governor balances return to their baseline, and after failure or cancellation no table's statistics are cached

#### Scenario: Closed scope and bounded wait
- **WHEN** a collection is requested under a closed scope, including one that binds only node tables, or waits for a concurrent collection longer than its bound
- **THEN** it fails, as a cancellation before any table statistics are computed or deterministically after the wait, and nothing is cached

#### Scenario: Degree moments once and only when read
- **WHEN** two statements binding `Person` are collected by a collector whose rules do not read degree moments and by one whose rules do
- **THEN** the first computes no moments, and the second computes `Person`'s once and holds no governor reservation afterwards

#### Scenario: Cycle counts once per shape and only when read
- **WHEN** a triangle statement is collected by a collector whose rules do not read cycle counts, and the triangle and the same triangle written from another node and direction by one whose rules do
- **THEN** the first samples nothing and has no counts, and the second samples once and gives both statements the same count

#### Scenario: Exact and deterministic samples
- **WHEN** the own-post reply cycle, the `knows` triangle and the liked-friend-post cycle of the benchmark fixture database are sampled with a draw covering their start tables, and the triangle twice with one seed and a smaller draw
- **THEN** each count equals its pattern's `count(*)`, the governor returns to its baseline, and the two smaller samples are equal

#### Scenario: A cancelled sample
- **WHEN** a sample runs under a closed scope
- **THEN** it fails as a cancellation and the governor returns to its baseline

#### Scenario: A denied moment pass plans without moments
- **WHEN** a statement binding `Person` is collected by a collector whose rules read degree moments while its governor has less than one decode window free, and again once the memory is free
- **THEN** the first collection holds `Person`'s node statistics and no moments, counts one denied pass and returns the governor to its baseline, and the second holds `Person`'s moments

#### Scenario: Close waits for a running collection
- **WHEN** the collector is closed while another thread holds its collection lock, and a statement is collected after the close
- **THEN** the close returns only after the lock is released, and the later collection fails as a cancellation with nothing cached

#### Scenario: A prepare racing a database close leaks nothing
- **WHEN** a client session over an owned database with the default rules prepares a query while the session closes, 100 times at seeded offsets
- **THEN** every prepare returns a handle or fails as session-closed, and every close succeeds with no leaked lease
