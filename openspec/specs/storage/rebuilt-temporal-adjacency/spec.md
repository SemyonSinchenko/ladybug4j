# storage/rebuilt-temporal-adjacency Specification

## Purpose
A derived, in-memory, time-ordered adjacency per relationship table, direction and orderable property, built from the native file in this process, accounted, evictable and disclosed, so that an extend with a window predicate reads only the edges inside the window.

## Requirements

### Requirement: Temporal adjacency content
A temporal adjacency SHALL exist per relationship inner table, stored direction and property of type `INT64`, `INT32`, `DATE` or a timestamp type. For each bound node it SHALL hold that node's committed edges as off-heap primitive arrays of the property's physical value and the edge's native position, sorted by value ascending with nulls last and ties in native adjacency order, plus per-node offsets.

#### Scenario: Ties and nulls
- **WHEN** a bound node has edges with values 5, null, 3, 5 in native adjacency order
- **THEN** its sorted entries are 3, 5 (the first in native order), 5 (the second), null

#### Scenario: One structure per stored direction
- **WHEN** a relationship table stores both directions and an extend reads backward
- **THEN** it uses the backward structure, built from the backward CSR, and never the forward one

#### Scenario: Unsupported property type
- **WHEN** an extend owns a range conjunct over a `DOUBLE`, `STRING` or `INTERVAL` relationship property
- **THEN** no temporal adjacency is built for it and the extend reads every edge

### Requirement: Temporal adjacency build and validation
A temporal adjacency SHALL be built from the committed native rows of one read snapshot, reading the property column through the same decode path as an extend. It SHALL be published only after its per-node offsets, entry counts and position bounds are validated against the snapshot, and a failure or cancellation during the build SHALL release every byte and leave no partial structure.

#### Scenario: Cancelled build
- **WHEN** the query that builds a temporal adjacency is cancelled during the build
- **THEN** the build stops at its next check, releases its memory, publishes nothing, and the next use builds again

#### Scenario: Malformed native input
- **WHEN** the native adjacency of the relationship table fails CSR validation during the build
- **THEN** the build fails with the native-format error and publishes nothing

### Requirement: Temporal adjacency memory and lifetime
A temporal adjacency SHALL lease its memory from the `DERIVED` pool, allocate no Java object per edge, be pinned by every reader for the duration of a window, and be evictable when unpinned under derived-pool pressure. An evicted structure SHALL be rebuilt on its next use.

#### Scenario: Eviction under pressure
- **WHEN** the derived pool needs memory while a temporal adjacency is resident and unpinned
- **THEN** it is evicted, its bytes return to the pool, and the next extend that would use it builds it again

#### Scenario: Pinned structure stays
- **WHEN** an extend holds a pin on a temporal adjacency and derived memory is requested
- **THEN** the structure is not evicted until the pin is released

### Requirement: Concurrent temporal adjacency requests
Concurrent first uses of one temporal adjacency SHALL build it once. A request that would wait longer than its finite wait limit for another request's build SHALL read every edge through the plain extend instead of failing.

#### Scenario: Two first users
- **WHEN** two queries reach an unbuilt temporal adjacency at the same time
- **THEN** one builds it, the other waits for it or, after its wait limit, reads every edge, and both return the plain extend's rows

### Requirement: Run-time fallback and disclosure
An extend planned to use a temporal adjacency SHALL read every edge through the plain extend when the structure cannot be used at run time: memory denied, evicted between plan and use, or a build wait that timed out. Its rows SHALL not change. The query profile SHALL report per operator which access path ran, `REBUILT` for the temporal adjacency or `SCAN` for every edge, never `NATIVE`.

#### Scenario: Memory denied
- **WHEN** the derived pool denies the memory of a planned temporal adjacency
- **THEN** the extend reads every edge, returns the same rows, and its profile reports `SCAN` with the reason

### Requirement: Temporal adjacency option
`DatabaseOptions` SHALL select temporal adjacency as `OFF` (never built), `AUTO` (built on first use when the optimizer chooses it), or `EAGER` with a list of `table.property` names (built at open and otherwise as `AUTO`); the default SHALL be `AUTO`. An unknown table or property, or a property of an unsupported type in the eager list, SHALL fail the open before any query runs.

#### Scenario: Off
- **WHEN** a database is opened with temporal adjacency `OFF` and a window query runs
- **THEN** no temporal adjacency is built and the extend reads every edge

#### Scenario: Eager list with an unsupported property
- **WHEN** the eager list names a `STRING` relationship property
- **THEN** the open fails with a message naming the table, the property and its type

### Requirement: Per-node range search for recursive expansion
The temporal adjacency SHALL offer, for one bound node and a lower and upper bound with their inclusiveness, the native positions of the committed edges inside the range in ascending native order, so that recursive expansion reads only those edges with exact native multiplicities.

#### Scenario: Parallel edges with equal values
- **WHEN** a bound node has two parallel edges to one neighbour with equal property values inside the range
- **THEN** the range search returns both positions, once each, in native order

### Requirement: Relationship scans with a range per bound node
A relationship scan over a temporal adjacency SHALL accept, for each bound node of a batch, its own lower and upper bound with their inclusiveness, and SHALL return for each bound node exactly its committed edges inside its own range, once each, in ascending native order, with every requested property column read at those edges.

#### Scenario: Different ranges in one batch
- **WHEN** one batch scans three bound nodes with three different ranges, one of them empty, over nodes with parallel edges of equal values and null values
- **THEN** each node's edges equal a full scan filtered by that node's range, nulls excluded, in native order, and the empty range returns no edge

#### Scenario: Requested columns at ranged edges
- **WHEN** a ranged scan requests the range property and one other relationship property
- **THEN** both columns hold, for every returned edge, the values a full scan returns for that edge

#### Scenario: Pinned for the whole search
- **WHEN** derived memory is requested while a time-respecting search reads ranged scans of a temporal adjacency
- **THEN** the adjacency is not evicted before the search closes, and a search that finds it unavailable at its start reads every edge, returns the same rows, and its profile reports `SCAN` with the reason
