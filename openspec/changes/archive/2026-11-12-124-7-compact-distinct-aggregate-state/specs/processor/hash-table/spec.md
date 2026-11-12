# Spec Delta

## MODIFIED Requirements

### Requirement: One allocation per chunk
A hash-table chunk SHALL hold its entry hashes, its chain links when the table is chained, list references, state slots, and every fixed-size buffer of its key and payload columns in one allocation with one memory owner, sized for the chunk's fixed row capacity. A table that only publishes its partitions for an aggregate's merge SHALL store no chain links. A chunk's row capacity SHALL fill the size the allocator rounds its allocation to, within the row bound. Only string bytes and variable-sized nested child stores, which grow with the stored data, SHALL have owners of their own. Fixed-size nested metadata SHALL share the chunk allocation; child stores SHALL grow geometrically under the same governor. A chunk SHALL be released as a whole, with its partition.

#### Scenario: Fixed-width and internal-ID keys
- **WHEN** a worker appends entries with internal-ID and fixed-width keys and payloads into one partition until it opens three chunks
- **THEN** the partition holds exactly three memory owners, one per chunk

#### Scenario: String keys keep growable bytes
- **WHEN** a worker appends entries with string keys into one chunk
- **THEN** the chunk holds one owner for its fixed-size buffers, and the string bytes grow under owners of their own without copying the fixed-size buffers

#### Scenario: Chunk columns read as Arrow
- **WHEN** the key, payload, and hash buffers of a built partition whose chunks share one allocation are wrapped as Arrow vectors without copying
- **THEN** the Arrow vectors hold exactly the appended values and nulls, and the chunk's bytes stay accounted until every wrapper is released

#### Scenario: Partition release returns chunk bytes
- **WHEN** one partition of a finalized table is released
- **THEN** the governor's bytes fall by the bytes of that partition's chunks, string bytes, and list stores, and the other partitions stay readable

#### Scenario: Aggregate tables store no chain links
- **WHEN** a distinct aggregates entries and its sink finalizes
- **THEN** its state holds no chain-link bytes, and finalizing such a table as a chained join table fails

#### Scenario: Chunks fill their rounded allocation
- **WHEN** a worker partition opens chunks until its capacity reaches the row bound
- **THEN** no chunk could hold one more row within the same rounded allocation size, and chunks at the row bound use a power-of-two size without rounding
