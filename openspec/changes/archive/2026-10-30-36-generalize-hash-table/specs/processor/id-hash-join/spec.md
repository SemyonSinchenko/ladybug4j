# Spec Delta

## ADDED Requirements

### Requirement: Join built on the shared hash table
The hash-join build and probe SHALL store and look up build tuples through the shared hash table, with nulls skipped. Build and probe key hashes SHALL come from the one native key hash. The probe SHALL see an explicit no-match outcome per probe tuple, so left, mark, and count probes can be added without changing the table.

#### Scenario: Build and probe hash alike
- **WHEN** every arrangement of flat and unflat build and probe keys, with one and with two keys, is built and probed
- **THEN** every build tuple is found by a probe tuple with equal keys, and the hashes equal the shared key hash

#### Scenario: Join over every partition count
- **WHEN** the same join runs with one partition and with the default partition count, with one and with several workers
- **THEN** the result multisets are equal

### Requirement: Steady-state build allocation
In steady state, the hash-join build SHALL allocate no Java object per build tuple and no native buffer or heap array per batch; build chunks grow geometrically.

#### Scenario: Build allocation budget
- **WHEN** a build processes many same-shape batches with a flat key, an unflat key, and list payload groups
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records allocations only at chunk boundaries

## MODIFIED Requirements

### Requirement: Build state memory accounting
All data-sized build state SHALL be native memory accounted by the query memory governor. The number of live Java objects of a join SHALL depend on plan size, worker count, and chunk count, never on the number of build tuples. Until partition-wise spilling is implemented for the join, a build that exceeds the memory limit SHALL fail with the stable memory-limit diagnostic and SHALL return no partial result.

#### Scenario: Memory limit during build
- **WHEN** the governor limit is smaller than the build state of a join
- **THEN** the query fails with the stable memory-limit diagnostic `LBJ-processor-memory-limit`, no probe batch is processed, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of build size
- **WHEN** the same join runs over a build side of one thousand and of one hundred thousand tuples
- **THEN** the live heap objects of the join table differ only by the change in chunk count

### Requirement: Build row limit
A build SHALL NOT be limited to `2^31` tuples. A build whose hash-table partition would exceed its row-reference space, or that exceeds a row limit a test sets, SHALL fail before its probe structure is allocated, with a stable diagnostic naming the limit and the row count. The failure SHALL release all build state.

#### Scenario: Row limit exceeded
- **WHEN** a test build reports more tuples than the limit
- **THEN** the query fails with the row-limit diagnostic, and native bytes, leases, and scope balances return to their baselines

#### Scenario: No 32-bit row cap
- **WHEN** a test geometry gives build tuples row references above `2^31`
- **THEN** the build finalizes and every such tuple is matched by its probe tuples

### Requirement: Join table variant independence
The join SHALL return the same result multiset whichever join table variant the executor chooses. The variant SHALL be chosen once per build from exact build facts, never per row: the direct variant only for a single node internal-ID key of one table whose offsets are dense and unique, the chained variant otherwise. The chosen variant SHALL be reported per join in the profile. A unique-key claim SHALL be verified against the data and SHALL NOT be trusted from the plan.

#### Scenario: Variants agree
- **WHEN** a unique, dense, single-table ID join runs once with the direct variant allowed and once with it disabled
- **THEN** both results are equal as multisets, and the profile names a different variant for each run

#### Scenario: Duplicate found in a dense build
- **WHEN** a dense single-table build side contains one duplicate key
- **THEN** the join returns every duplicate match, and the profile names the chained variant

#### Scenario: Multi-key build is chained
- **WHEN** a dense two-key ID build side is finalized
- **THEN** the profile names the chained variant
