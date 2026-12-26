# derived-structures Specification

## Purpose

Structures the engine builds in memory from committed storage rows: rebuilt indexes, planner statistics state, and temporal adjacency, sharing one lifecycle of DERIVED memory, pins, eviction, rebuild, and bounded concurrent builds.

## Requirements

### Requirement: Deterministic index rebuild
Supported hash and ordered indexes SHALL be rebuildable from committed node scans at open or first use, skipping null and invisible rows and detecting duplicate primary keys. Rebuilds MUST be deterministic, held only in process memory until evicted or until the index store closes, and MUST NOT write, checkpoint, or otherwise mutate durable files.

#### Scenario: Rebuilt equality and range agree
- **WHEN** a supported index is rebuilt from a native node scan and the equality, range, duplicate, null, string, and date fixture tests run
- **THEN** its results agree with the native or reference result and return the visible offsets the fixtures expect

#### Scenario: Duplicate rebuilt primary key is rejected
- **WHEN** a rebuild encounters two visible rows with the same primary key
- **THEN** the rebuild fails deterministically instead of publishing a non-unique primary index

#### Scenario: Nothing durable is written
- **WHEN** a rebuilt index is evicted and rebuilt, and the database is reopened in a new process
- **THEN** the database file hash equals its manifest value, no file was created beside it, and the new process has no rebuilt index until it rebuilds one

### Requirement: Rebuilt index data is off-heap
A rebuilt index SHALL keep its slots, keys, row offsets, string arena, and sort permutation in off-heap buffers leased from `DERIVED`, reserved before allocation. The number of heap objects it holds MUST NOT grow with its entry count, and a lookup on a built index SHALL allocate no heap object. A read context's scratch SHALL be reserved from the opening caller's governor, so a query's lookups count against its `EXECUTION` holder and limit, never `DERIVED`.

#### Scenario: Heap objects do not scale with entries
- **WHEN** the same primary index is rebuilt over a table with 1,000 rows and over one with 100,000 rows
- **THEN** both indexes hold the same number of heap objects, and the larger index's extra bytes appear only in `DERIVED` current bytes

#### Scenario: Warm lookups allocate nothing
- **WHEN** a worker performs many primary and secondary lookups through one read context on a built rebuilt index
- **THEN** heap allocation per extra lookup is zero beyond a documented per-context constant

#### Scenario: Query lookup scratch
- **WHEN** a query opens a read context and performs a primary-key lookup
- **THEN** the context's scratch bytes appear under the query's holder, and `DERIVED` current bytes include only rebuilt index memory

### Requirement: Rebuild accounting and eviction
Rebuilds SHALL record reserved bytes, entries, elapsed time, and mode, and per index eviction, rebuild, denial, and retry counts; per-read counters give a deterministic snapshot. A denied rebuild SHALL publish nothing, release its buffers, and fail or end in the disclosed `SCAN` fallback, whose equality lookups scan the key column. Eviction SHALL release an unpinned rebuilt index and reset its slot to before first use; native indexes are never evicted. The next lookup SHALL rebuild it, return the same offsets, and report `REBUILT`.

#### Scenario: Admitted and denied rebuilds
- **WHEN** a rebuild is admitted, and another is denied an allocation by the governor
- **THEN** the first records its bytes, entries, elapsed time, and mode, and the second publishes no index, releases its buffers, counts one denial, and reports the failure or scan fallback

#### Scenario: Rebuild after eviction
- **WHEN** a rebuilt index is evicted and the same lookups run again
- **THEN** its bytes leave `DERIVED`, its reserved bytes read zero until the rebuild, the lookups return the offsets they returned before, the access path reports `REBUILT`, and its eviction count is 1 and rebuild count 2

#### Scenario: Native indexes are never evicted
- **WHEN** the budget asks for eviction while a `NATIVE` index is loaded
- **THEN** the native index stays loaded and its slot is unchanged

### Requirement: Readers pin rebuilt indexes
A read context SHALL pin each rebuilt index it reads from its first lookup until its read window ends or it closes; a pinned index MUST NOT be released, and later lookups through it take no atomic or lock step. A lookup that loads or rebuilds an index SHALL pin it before any eviction; one that read a published index without the load lock MAY lose its pin and then loads under the lock. A lookup MUST NOT fail from eviction alone; a stale borrowed reference SHALL fail.

#### Scenario: Pin held across lookups
- **WHEN** a context performs several lookups on one rebuilt index and ends its window, and another context pinning two indexes is closed, including after a failed lookup
- **THEN** the index reports one pin during the lookups and zero after the window, and both indexes of the closed context report zero pins

#### Scenario: Stale borrowed reference
- **WHEN** a caller kept a borrowed rebuilt index from before its eviction and reads from it
- **THEN** the read fails deterministically and no offset is published

#### Scenario: Lookups during continuous eviction
- **WHEN** several threads run primary lookups on a rebuilt index while another thread evicts every unpinned rebuilt index without pause, including between a rebuild and its first read
- **THEN** every lookup returns the offsets it returns without eviction, none fails, and the just-rebuilt index stays in place for its lookup

### Requirement: Rebuild under derived share pressure
When a rebuild reservation is denied at the `DERIVED` share or the free budget, the index store SHALL first release its own unpinned rebuilt indexes, least recently pinned first, and retry, without waiting. Only when the retry is still denied SHALL the rebuild end in the disclosed `SCAN` fallback, whose equality lookups scan the key column until a later retry at prepare time (requirement "Retry of denied rebuilds at prepare time") succeeds.

#### Scenario: New index replaces an idle one
- **WHEN** the `DERIVED` share holds one unpinned rebuilt index and a second index's rebuild does not fit beside it
- **THEN** the idle index is evicted, the second rebuild succeeds, and `DERIVED` current bytes never exceed the share

#### Scenario: Pinned indexes force the fallback
- **WHEN** every rebuilt index in the share is pinned and another rebuild does not fit
- **THEN** no pinned index is released, the new rebuild ends in `SCAN` with the denial reason, its lookups return the offsets the rebuilt index later returns, and nothing of it stays reserved

### Requirement: Index store lifetime, concurrency, and cleanup
First use SHALL load or rebuild under the slot's load lock with a bounded wait; reads of a loaded index MUST NOT wait. Loads, rebuilds, and traversals SHALL check interruption or scope closure at bounded intervals, publish nothing partial, and close leases and buffers on failure. Interruption, cancellation, pending artifacts, lock timeout, or resource failure leave the slot retryable; only a format error marks it failed. Reads after close fail; close SHALL be idempotent and close every slot.

#### Scenario: Interrupted load retries
- **WHEN** a load, rebuild, or traversal is interrupted or its owning scope closes, and the load is then retried
- **THEN** it terminates deterministically without publishing a partial result, and the retry loads normally

#### Scenario: Failing reads release leases
- **WHEN** any index load or lookup fails
- **THEN** scope leak checks report no outstanding page leases and owned rebuild buffers are closed

#### Scenario: Store close is idempotent
- **WHEN** the index store is closed more than once
- **THEN** every later close is a no-op and no index remains readable

#### Scenario: Pending artifact after open
- **WHEN** a WAL or shadow file appears beside the database after open and an index is loaded for the first time
- **THEN** the load refuses without mutation and the slot stays retryable

### Requirement: Planner statistics lifetime
Statistics SHALL be collected lazily per table, at most once per opened database, and SHALL hold no page lease, pin, or native buffer after collection. A collection publishes only after every table it needs succeeds; failure or cancellation publishes nothing and releases every lease and pin. A closed scope is reported as cancellation before any read. Concurrent collections SHALL be serialized, and a waiting caller SHALL fail deterministically after a bounded wait, publishing nothing. Degree moments SHALL be collected only when the database's optimizer rules read them, per node table a statement binds, over every stored direction bound to that table, under the same rules. Cycle counts SHALL be sampled only when the database's optimizer rules read them, once per cycle shape per opened database, from a bounded, seeded draw of start nodes (exhaustive when the start table has no more nodes than the draw), allocating no Java object per start node or path and holding no governor reservation afterwards; a shape that cannot be counted is remembered as absent and not sampled again.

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

### Requirement: Temporal adjacency content and build
A temporal adjacency SHALL exist per relationship inner table, stored direction, and `INT64`, `INT32`, `DATE`, or timestamp property, holding per bound node its committed edges as off-heap primitive arrays of value and native position, sorted by value, nulls last, ties in native order, plus per-node offsets. It SHALL be built from one read snapshot through the extend's decode path and published only after offsets, counts, and positions validate; failure or cancellation releases every byte.

#### Scenario: Ties and nulls
- **WHEN** a bound node has edges with values 5, null, 3, 5 in native adjacency order
- **THEN** its sorted entries are 3, 5 (the first in native order), 5 (the second), null

#### Scenario: One structure per stored direction
- **WHEN** a relationship table stores both directions and an extend reads backward
- **THEN** it uses the backward structure, built from the backward CSR, and never the forward one

#### Scenario: Unsupported property type
- **WHEN** an extend owns a range conjunct over a `DOUBLE`, `STRING` or `INTERVAL` relationship property
- **THEN** no temporal adjacency is built for it and the extend reads every edge

#### Scenario: Cancelled or malformed build
- **WHEN** the building query is cancelled during the build, or the relationship table's native adjacency fails CSR validation
- **THEN** the build stops at its next check or fails with the native-format error, releases its memory, publishes nothing, and the next use builds again

### Requirement: Temporal adjacency memory and concurrency
A temporal adjacency SHALL lease its memory from `DERIVED`, allocate no Java object per edge, be pinned by every reader for the duration of its window or search, and be evictable when unpinned under derived-pool pressure; an evicted structure is rebuilt on next use. Concurrent first uses SHALL build it once; a request that would wait longer than its finite wait limit SHALL read every edge through the plain extend instead of failing.

#### Scenario: Eviction under pressure
- **WHEN** the derived pool needs memory while a temporal adjacency is resident and unpinned, and while another is pinned by an extend or a time-respecting search
- **THEN** the unpinned one is evicted, its bytes return to the pool, and the next extend builds it again, while the pinned one stays until its pin is released

#### Scenario: Two first users
- **WHEN** two queries reach an unbuilt temporal adjacency at the same time
- **THEN** one builds it, the other waits for it or, after its wait limit, reads every edge, and both return the plain extend's rows

### Requirement: Temporal adjacency option
`DatabaseOptions` SHALL select temporal adjacency as `OFF` (never built), `AUTO` (built on first use when the optimizer chooses it; the default), or `EAGER` with a list of `table.property` names (built at open, otherwise as `AUTO`). An unknown table or property, or a property of an unsupported type in the eager list, SHALL fail the open before any query runs.

#### Scenario: Off
- **WHEN** a database is opened with temporal adjacency `OFF` and a window query runs
- **THEN** no temporal adjacency is built and the extend reads every edge

#### Scenario: Eager list with an unsupported property
- **WHEN** the eager list names a `STRING` relationship property
- **THEN** the open fails with a message naming the table, the property and its type

### Requirement: Range-bounded scans and extends
A relationship scan over a temporal adjacency SHALL accept per bound node its own bounds and inclusiveness, and return exactly that node's committed in-range edges, once each, in native order, with exact multiplicities and every requested column read at them. An extend reading through it SHALL return exactly the plain extend's rows, decoding IDs and properties only for in-range edges of a node it narrows; a short list, or one mostly in range, MAY be read whole and filtered.

#### Scenario: Different ranges in one batch
- **WHEN** one batch scans three bound nodes with three different ranges, one empty, over nodes with parallel edges of equal in-range values and null values, requesting the range property and one other property
- **THEN** each node's edges equal a full scan filtered by its range, nulls excluded, parallel edges once each in native order, both columns hold the full scan's values, and the empty range returns no edge

#### Scenario: Same rows as the plain extend
- **WHEN** a one-worker extend with an owned window runs once through the temporal adjacency and once over every edge, over edges with ties, nulls, deleted edges and parallel edges in both directions
- **THEN** both return identical rows in identical order

#### Scenario: Only in-range edges decoded
- **WHEN** a window keeps 1 % of the edges of a bound node with thousands of edges
- **THEN** the extend decodes property values for those edges only, and its profile reports the edges skipped through the temporal adjacency

### Requirement: Retry of denied rebuilds at prepare time
A rebuild denied by the memory budget or a governor limit SHALL be retried only by the planner's access-path read while a statement is prepared, never during execution, and only when both hold: the index store's back-off (1 s, measured on the store's clock) has passed since the denial, and the store's pool has at least the denied bytes free, these being the requested bytes of a denied memory-manager reservation, or else the index's rebuild estimate; free bytes are the smallest of the governor's remaining limit, the budget's free bytes, and, for an evictable pool such as `DERIVED`, its free share, with no eviction counted. A retry SHALL never wait for a busy load lock. A successful retry SHALL publish `REBUILT` with the reason `rebuilt on retry after a denied rebuild`; a retry denied again SHALL publish a new denial and start a new back-off. An entry-limit denial SHALL never be retried. The planner statistics SHALL read index access modes from the descriptors on every collection, never from statistics cached before.

#### Scenario: Retry after the back-off once the bytes are free
- **WHEN** a denied rebuild's table is read by the planner before its back-off passed, then after it passed while the budget is full, then after the budget was released and the idle indexes were evicted
- **THEN** the first two reads run no retry, the third runs one retry that publishes `REBUILT`, the index's retry count is 1 and denial count 1, and its lookups return the offsets the scan lookups returned

#### Scenario: A retry denied again
- **WHEN** a retry is due while the index that caused the denial stays pinned
- **THEN** the retry runs and is denied again, the denial count is 2 and retry count 1, the reason starts with the full back-off again, and an immediate second read runs no retry

#### Scenario: Degrade during a query and recover at prepare
- **WHEN** the `DERIVED` share is filled before the first query that looks a rebuilt primary key up, then released, and the query runs again before and after the 1 s back-off
- **THEN** the first run returns its row with the primary-key scan reporting `SCAN`, one rebuild denial and one scan lookup, the run before the back-off plans a filtered scan with the same row, and the run after it reports `REBUILT` with the retry reason and rebuilt-index bytes under the `rebuilt indexes` holder
