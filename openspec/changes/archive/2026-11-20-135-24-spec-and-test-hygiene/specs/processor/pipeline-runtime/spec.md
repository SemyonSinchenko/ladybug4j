## ADDED Requirements

### Requirement: Secondary index scan rows
A secondary index scan SHALL evaluate its key once per execution, look up every visible row offset of that key through its index in ascending offset order, and emit the scan's properties for exactly those rows in batches of at most one vector. A null key SHALL yield no rows. Its results SHALL equal those of the plain scan and filter it replaces.

#### Scenario: Several rows of one key
- **WHEN** a secondary index scan's key matches several visible rows, or none
- **THEN** it emits exactly those rows, in ascending offset order, with the same values as the scan and filter it replaces

## MODIFIED Requirements

### Requirement: First-error propagation and cancellation
The first failure of any worker SHALL be the execution's error. It SHALL cancel sibling workers, and every worker SHALL be joined within a finite timeout. External cancellation and timeouts SHALL behave the same way. A join timeout after cancellation SHALL NOT replace the first error: the execution SHALL fail with its first error and carry the join timeout as a suppressed cause. No batch SHALL be delivered after the failure, and no partial result of a non-root pipeline SHALL be used. Workers SHALL observe cancellation at least once per batch and once per morsel.

#### Scenario: Worker failure
- **WHEN** one worker raises an evaluation error while others are scanning
- **THEN** the execution fails with that error and the failing operator's ID, and every worker stops

#### Scenario: Cancellation
- **WHEN** a running multi-worker execution is cancelled
- **THEN** it fails with the stable cancellation diagnostic within the configured timeout

#### Scenario: Join timeout
- **WHEN** the workers do not all stop within one join timeout after cancellation
- **THEN** the execution fails with its first error, the cancellation or a failure recorded before it, instead of waiting indefinitely, and carries the deterministic timeout diagnostic naming the pipeline as a suppressed cause

#### Scenario: Failure discards untaken batches
- **WHEN** a worker fails while published batches are still untaken in the hand-off
- **THEN** none of those batches is delivered, and their bytes are released

### Requirement: Cancellation outranks later failures
A cancellation request SHALL become the execution's first error at the moment it is requested, unless an earlier error was already recorded. A failure other than a cancellation that a worker, the coordinator, or cleanup raises after that moment MUST NOT replace it, so the execution fails with `LBJ-processor-execution-cancelled`. A query deadline is recorded the same way: whichever of cancellation, query deadline, or failure is recorded first is the execution's error. A join timeout, which can only follow a cancellation, is never the execution's error; it is attached to the first error as a suppressed cause.

#### Scenario: Worker fails after an external cancel
- **WHEN** an execution is cancelled and afterwards one of its workers raises an unrelated evaluation or storage error
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, with any number of workers and on both the streamed and the non-streamed path

#### Scenario: Workers miss the join timeout after a cancel
- **WHEN** an execution is cancelled and one of its workers does not stop within the join timeout
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, which carries the execution-timeout diagnostic naming the pipeline as a suppressed cause, and the worker is abandoned without an interrupt

#### Scenario: Failure before cancel is kept
- **WHEN** a worker raises an evaluation error and the execution is cancelled afterwards
- **THEN** the execution fails with that evaluation error and the failing operator's ID

#### Scenario: Cancelled multi-pipeline execution never finalizes
- **WHEN** an execution with a child pipeline is cancelled while that pipeline's workers stop without recording an error
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later pipeline starts, and no result batch is delivered

### Requirement: Bounded level waits
Each wait of the coordinator for a dispatched level SHALL be bounded by the query deadline while the execution runs, and by one join timeout after cancellation. A level that does not finish within the query deadline SHALL fail the execution with the stable execution-timeout diagnostic naming the pipeline. A level that does not finish within the join timeout after cancellation SHALL leave the execution's first error in place and attach that diagnostic to it as a suppressed cause.

#### Scenario: Stuck level job
- **WHEN** a level job ignores cancellation beyond the join timeout
- **THEN** the execution fails with its first error carrying the execution-timeout diagnostic as a suppressed cause, the job is abandoned without an interrupt, and no further level starts

### Requirement: Closing a stream early
Closing a stream before its end SHALL cancel the execution, release every untaken batch, and wait for production to stop within the join timeout. A close that times out SHALL fail the close call with the stable execution-timeout diagnostic, while the execution's own error stays the cancellation, and production SHALL then release its state itself when it stops. Batches already taken SHALL stay valid until closed.

#### Scenario: Close after one batch
- **WHEN** a consumer takes one batch of a multi-batch stream and closes the stream
- **THEN** the close returns after every worker stopped, native bytes, page pins, and leases other than the taken batch return to their baselines, and the taken batch stays readable

#### Scenario: Close with parked workers
- **WHEN** a stream whose workers are all parked is closed
- **THEN** the close returns without waiting for the query deadline, and the query scope reports no leak

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path that its pattern matches, with the bound node ID, the neighbour node ID and the path length, as native does with path tracking off. With path tracking on, each row SHALL also carry the path's intermediate node IDs and relationship IDs in pattern order. The multiset of rows SHALL equal native's for every bound, direction, semantic, predicate and table set the binder admits. A dependent pipeline SHALL read the rows through a factorized-table scan.

#### Scenario: Multiplicity in counts
- **WHEN** `MATCH (a)-[:R*1..3]->(b) WHERE a.id = 0 RETURN count(*)` runs on a graph with parallel edges and cycles
- **THEN** the count equals the number of walks of length 1 to 3 from node 0 that a plain-Java reference computes

#### Scenario: Endpoint properties and length
- **WHEN** `MATCH p = (a)-[:R*1..2]->(b) WHERE a.id = 0 RETURN b.id, length(p)` runs
- **THEN** every walk contributes one row with its destination's `id` and its length, duplicates included

#### Scenario: Empty results
- **WHEN** a recursive pattern starts from a node without outgoing edges with bounds 1..3, or from no source at all
- **THEN** the result is empty and no level is dispatched

#### Scenario: Direction
- **WHEN** the same pattern runs with `->`, `<-` and undirected over a table stored in both directions
- **THEN** the results equal the reference's forward, backward and both-direction walks, where the undirected form follows each edge in both directions

#### Scenario: Tracked walk equals counted walk
- **WHEN** `MATCH p = (a)-[:R*1..3]->(b) WHERE a.id = 0 RETURN p` and `... RETURN b.id, length(p)` run on a graph with parallel edges and cycles
- **THEN** both return the same number of rows per destination and length, and each path's relationship IDs form a walk from `a` to `b`

### Requirement: Recursive extend allocation
Running searches, recording parents, enumerating paths and writing rows SHALL allocate no Java object per node, edge, parent record, path or row. A warmed recursive extend SHALL allocate at most a documented constant per source run and per output batch.

#### Scenario: Steady-state allocation
- **WHEN** a warmed recursive extend runs 1000 sources of a seeded graph, under the steady-state allocation measurement on the coordinator and the workers
- **THEN** allocated bytes are at most the per-run constant times the runs plus the per-batch constant times the output batches

### Requirement: Path-property probe memory and cleanup
Build-side hash tables, element buffers and path result vectors SHALL be leased from the memory manager, reused across batches and released at query close. Cancellation, failure or memory denial during a build or probe SHALL cancel siblings, release every lease and publish no partial batch. Warmed probes SHALL allocate no Java object per row or element.

#### Scenario: Cancellation during probe
- **WHEN** a path-value query is cancelled during the node build side and, separately, between probe batches
- **THEN** each ends with the cancellation diagnostic, no batch is published after cancellation, and governor and lease counters return to baseline

#### Scenario: Warm probe batches
- **WHEN** a warmed path-property probe processes batches of paths of length 1 to 3, under the steady-state allocation measurement
- **THEN** allocated bytes per batch stay within the documented per-batch constant, independent of the row count and path length

### Requirement: Steady-state allocation across a WITH boundary
A WITH boundary SHALL add no per-row and no per-steady-state-batch allocation beyond the documented shells of the operators its plan contains.

#### Scenario: Warm carried batches
- **WHEN** a carried projection with a filter and a correlated join runs warm over at least 64 batches
- **THEN** per-thread allocated bytes per batch under the steady-state allocation measurement stay within the budget of the same operators in a single-part plan

## REMOVED Requirements

### Requirement: Secondary index scan operator
**Reason**: Its scenario "LDBC native equality" is an SF0.1 measurement that `check` cannot run; the SF0.1 compatibility check of `benchmark/perf-harness` covers it.
**Migration**: Replaced by the added requirement "Secondary index scan rows".
