## MODIFIED Requirements

### Requirement: Build state memory accounting
All data-sized build state SHALL be native memory accounted by the query memory governor. The number of live Java objects of a join SHALL depend on plan size, worker count, chunk count, and run count, never on the number of build tuples. Without a spill directory, a build that exceeds the memory limit SHALL fail with the stable memory-limit diagnostic and SHALL return no partial result. With a spill directory, the build SHALL spill partition runs instead (Requirement: Join build spills partition runs).

#### Scenario: Memory limit during build
- **WHEN** the governor limit is smaller than the build state of a join and the database has no spill directory
- **THEN** the query fails with the stable memory-limit diagnostic `LBJ-processor-memory-limit`, no probe batch is processed, and native bytes, owners, and leases return to their baselines

#### Scenario: Heap independent of build size
- **WHEN** the same join runs over a build side of one thousand and of one hundred thousand tuples
- **THEN** the live heap objects of the join table differ only by the change in chunk count

## ADDED Requirements

### Requirement: Join build spills partition runs
With spilling on, each build worker SHALL be a spillable consumer whose sealed runs are its chunks of one partition since its last seal, with the list stores those chunks reference, written as Arrow IPC streams from the existing buffers. Chain links SHALL NOT be spilled; they are rebuilt when a partition is loaded. The build's finalize SHALL check the reference space and the row limit and SHALL defer the probe structure to the probe's plan.

#### Scenario: Build larger than the limit
- **WHEN** a join's build state exceeds a small query limit and the database has a spill directory
- **THEN** the build spills runs, the query returns the same rows as without spilling, and the profile counts the spilled runs

#### Scenario: List payload groups survive a spill
- **WHEN** a build with unflat non-key payload groups spills
- **THEN** every probe match returns its list payload rows as without spilling

### Requirement: Hybrid join finalize from measured bytes
At the probe pipeline's start, a join table that awaits a plan SHALL choose the partitions it keeps in memory from the measured bytes of their runs and directories against the room the query can admit, never from the planner's build estimate. When every partition fits, it SHALL load one pass with the probe structure chosen from exact build facts as without spilling.

#### Scenario: Everything fits
- **WHEN** a spilling-enabled join's runs and directories fit the room at the probe's start
- **THEN** the probe runs once over the whole table and the join's variant is chosen as without spilling

### Requirement: Probe passes over spilled partitions
A probe whose pipeline runs as a task with a repeatable storage source, no iterative sink, and no `LIMIT` or `SKIP` between the source and the probe SHALL run that pipeline once per pass. Each pass SHALL load one group of partitions, or one sub-partition of a partition larger than the room, selected by further hash bits. The sink's shared state and the other non-source shared states SHALL be kept across passes. A pass SHALL start only after every worker of the previous pass ended. A failure, cancellation, or early completion SHALL end the passes.

#### Scenario: Partitioned join under an aggregate
- **WHEN** a join whose table does not fit runs below an aggregate with a small limit and a spill directory
- **THEN** the pipeline runs more than one pass and the aggregate returns the same groups and values as without spilling

#### Scenario: Oversized partition
- **WHEN** one partition's runs exceed the room
- **THEN** the partition is probed in sub-partition passes, and the result equals the result without spilling

#### Scenario: Cancellation between passes
- **WHEN** a partitioned join is cancelled during a pass or between passes
- **THEN** the query fails with the cancellation diagnostic and no spill file, lease, or pinned byte is left

### Requirement: Probe pass filter decides each tuple once
With more than one pass, a probe SHALL decide a probe tuple only in the pass whose partitions hold its key hash. It SHALL decide a probe tuple with a null key only in the first pass. An inner probe SHALL emit the tuple's matches, a left probe its matches or its null extension, a mark probe its mark, and a count probe its count or zero, each exactly once over all passes.

#### Scenario: Left, mark and count joins over passes
- **WHEN** `OPTIONAL MATCH`, `EXISTS` and `COUNT` subqueries over a spilled join run in passes
- **THEN** every probe tuple is null-extended, marked, or counted exactly once, and the results equal those without spilling

### Requirement: Joins without passes read their table back
A probe that does not drive passes, including every probe in the root pipeline, SHALL load its whole table back as one pass. A table that does not fit SHALL fail with the stable memory-limit diagnostic, and no spill file or lease SHALL be left.

#### Scenario: Root-pipeline probe over a spilled build
- **WHEN** the probe of a spilled join is in the root pipeline and its table fits once read back
- **THEN** the query returns the same rows as without spilling
