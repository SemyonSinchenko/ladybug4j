## ADDED Requirements

### Requirement: Shared state ends with its last reader
A finalized shared state SHALL be closed once the last pipeline that reads it has finished, rather than when the query ends: its own pipeline, the pipelines of operators that declare reading it, and the pipelines of the targets of a semi masker. States the root pipeline reads SHALL close when production ends. Each shared state SHALL be closed exactly once on every path, and reading a closed state SHALL fail deterministically. Closing returns at once the bytes of owners with arenas of their own; the bytes of execution-region members stay reserved until the execution ends, as the region mode specifies.

#### Scenario: Join table released after its probe
- **WHEN** a query under an owner-mode governor joins through a hash join whose probe pipeline ends in an aggregate that the root pipeline scans
- **THEN** the root pipeline's memory high-water stays below the join table's bytes, and the results are those of the query

#### Scenario: Close once on every path
- **WHEN** queries with chained sink pipelines fail inside the build, probe, and root pipelines
- **THEN** each fails with its own error, every shared state is closed exactly once, and the query scope reports no leak

### Requirement: Memory decisions use measured sizes
Execution SHALL size reservations, pinned state and grants only from bytes that exist and from plan facts such as batch capacity and worker count, never from planner cardinality estimates. A query whose actual state fits the budget SHALL NOT fail for memory because its plan estimated more.

#### Scenario: Overestimated plans
- **WHEN** plans of an aggregate and of a join feeding an aggregate are made with statistics that overestimate every table and every distinct count ten thousand times, and run under a query limit the estimates would not fit and the actual state does
- **THEN** each query completes with the rows of its truthfully planned run

### Requirement: Spill checks stay off the per-batch path
With spilling on, a spillable consumer SHALL check its grant and any seal request at each batch boundary through a constant number of field reads and no allocation, and SHALL make no memory-manager or planner call per steady-state batch while it is within its grant.

#### Scenario: Steady-state batches with a consumer
- **WHEN** a warmed test consumer below its grant checks its grant before many same-shape batches
- **THEN** the checks allocate no heap bytes and make no planner recomputation
