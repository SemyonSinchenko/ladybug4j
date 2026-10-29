# pipeline-runtime Specification

## Purpose

Executes optimized read-only logical plans as native-shaped physical operators grouped into sink-separated pipelines. Pipelines run on parallel workers over source-owned morsels, with worker-local and shared state, reused result sets, cancellation, and profiling. This is the common substrate for the scalar and generated execution paths.

## Requirements

### Requirement: Physical mapping of optimized plans
The physical mapper SHALL translate every operator of an optimized logical plan to a native `v0.21.1` physical operator counterpart, rooted at a result collector sink. Mapping SHALL be deterministic and SHALL allocate no native memory. A mapped plan is immutable and SHALL be executable more than once.

#### Scenario: Root sink added
- **WHEN** an optimized plan whose root is not a sink is mapped
- **THEN** the physical plan's root is a result collector over the plan's output expressions

#### Scenario: Deterministic mapping
- **WHEN** the same optimized plan is mapped twice
- **THEN** both physical plans have identical operator IDs, operator kinds, pipeline structure, and rendered explanation

#### Scenario: Repeated execution
- **WHEN** one mapped plan is executed twice against the same snapshot
- **THEN** both executions produce equal results and neither observes state left by the other

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan and empty result;
- regular accumulate with flat columns;
- inner hash join on node internal-ID keys, as a build sink and a probe operator;
- semi masker;
- the result collector.

#### Scenario: Benchmark streaming operators execute
- **WHEN** a plan built only from implemented operators is executed against the benchmark fixture database
- **THEN** it returns the reference result

#### Scenario: Primary-key scan mode
- **WHEN** a primary-key scan executes
- **THEN** it emits at most one row and reports whether the lookup used the native or the rebuilt index

#### Scenario: Hash join with SIP executes
- **WHEN** a plan of scans, extends, filters, an ID-keyed inner hash join, and a semi masker is executed against the benchmark fixture database
- **THEN** it returns the reference result

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, aggregate, distinct, order-by/top-k, rel-table count, secondary-index scan, and accumulate with unflat columns SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Intersect plan rejected
- **WHEN** a plan containing an intersect is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Aggregate plan rejected
- **WHEN** a plan containing an aggregate, distinct, or order-by is mapped
- **THEN** mapping fails with the stable diagnostic of that operator

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

### Requirement: Sink-separated pipelines
A pipeline SHALL consist of one source, zero or more streaming operators, and one sink. Pipelines SHALL be cut exactly at sinks. A sink's materialized output SHALL become a source of a dependent pipeline, and that dependency SHALL be explicit in the physical plan.

#### Scenario: Single pipeline
- **WHEN** a scan–extend–filter–projection plan is mapped
- **THEN** it forms one pipeline whose sink is the result collector

#### Scenario: Accumulate dependency
- **WHEN** a plan contains an accumulate below other operators
- **THEN** the accumulate ends a child pipeline, and the parent pipeline's source scans the accumulated table

### Requirement: Distinct boundary kinds
The physical plan SHALL report generated-block, physical-operator, and pipeline boundaries separately. CSR extension SHALL always end a generated-block region and SHALL remain a visible physical operator. It SHALL NOT cut a pipeline in any plan this stage maps. Each maximal run of adjacent filter and projection operators SHALL be reported as one replaceable expression-stage region.

#### Scenario: Extend splits expression regions
- **WHEN** a pipeline has filter, extend, filter, projection in that order
- **THEN** it reports two expression-stage regions separated by the extend operator, all in one pipeline

### Requirement: Dependency order and finalize
A pipeline SHALL start only after every pipeline it depends on has finished. Every worker SHALL combine its local sink state into the shared state. The shared state SHALL then be finalized exactly once, before any dependent pipeline starts.

#### Scenario: Dependent pipeline waits
- **WHEN** a parent pipeline depends on an accumulate pipeline executed by several workers
- **THEN** the parent's source observes every row accumulated by every worker

#### Scenario: Finalize once
- **WHEN** a sink pipeline runs with several workers
- **THEN** the shared state's finalize runs exactly once, after every local combine

### Requirement: Source-owned morsels
Each source SHALL hand out coarse morsels: node-group or aligned sub-group ranges for node scans, at most one morsel for a primary-key scan, and row ranges for accumulated-table scans. A worker SHALL process every batch of a morsel before it acquires another. Every source row SHALL be produced by exactly one morsel.

#### Scenario: Exact-once coverage
- **WHEN** a node scan over several node groups and a partial final group runs with one, two, and many workers
- **THEN** every visible node offset is produced exactly once in each run

#### Scenario: Sub-group morsels for few groups
- **WHEN** a table has fewer node groups than workers
- **THEN** its groups are split into aligned sub-group ranges, and coverage is still exact-once

#### Scenario: Multi-table scan
- **WHEN** a node scan covers several node tables
- **THEN** morsels cover every table, and every emitted internal ID carries its table ID

### Requirement: CSR expansion continuation
Extend SHALL emit neighbours of a bound-node batch across as many output batches as needed. It SHALL resume inside an adjacency list longer than one output batch and SHALL NOT drop or duplicate an edge. Bound batches with no neighbours SHALL be skipped without emitting an empty batch.

#### Scenario: High-degree node
- **WHEN** a bound node's adjacency list is longer than the output batch capacity
- **THEN** its edges are emitted across consecutive batches, in adjacency order, each exactly once

#### Scenario: Both directions
- **WHEN** an extend in both directions runs over a node with incoming and outgoing edges
- **THEN** it emits every forward and every backward neighbour exactly once

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it.

#### Scenario: Multi-worker equivalence
- **WHEN** a pipeline runs with one worker and with several workers
- **THEN** the results are equal as multisets

#### Scenario: Shared limit
- **WHEN** a limit runs on several workers
- **THEN** the total number of result rows equals the limit, or the input row count if that is smaller

### Requirement: Factorization preserved across streaming operators
Streaming operators SHALL preserve selections, multiplicity, factorization domains, and packed child slices of their input. Flatten SHALL expose one selected row of its group per output without copying vector data. Only the result collector and accumulate SHALL materialize rows, and each materialized expansion SHALL be counted.

#### Scenario: Unflat neighbours stay factorized
- **WHEN** an extend output passes through a filter on the bound node's flat columns
- **THEN** the neighbour group stays unflat with its packed slices, and no vector data is copied

#### Scenario: Multiplicity in results
- **WHEN** a result collector receives a batch with multiplicity greater than one
- **THEN** the result contains each tuple that many times, and the expansion is counted

### Requirement: Bounded result-set reuse
Each worker SHALL create one bounded set of result sets and vectors for its pipeline, when the worker starts, and SHALL reuse that set for every batch of the pipeline. Its storage SHALL be admitted by the memory governor and released when the worker ends. In steady state, operators SHALL allocate no Java object per row and no native buffer or heap array per batch. A pipeline whose operators need result states of several shapes MAY draw them from a bounded pool (the `common/vector-memory` reusable bounded buffer pools); taking a pooled set MUST NOT add a lock or other synchronization per batch on the worker's path.

#### Scenario: Steady-state allocation budget
- **WHEN** each implemented operator processes many same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up

#### Scenario: One result set per worker and pipeline
- **WHEN** a pipeline runs to completion on several workers over many batches
- **THEN** each worker creates its result sets, chunks, and vectors once, before its first batch, reuses the same ones for every batch, and closes them exactly once when it ends
- **AND** after warm-up, once each chunk state's two reusable selection scratches have their buffers, the worker makes no further result-set allocation between batches

### Requirement: Read-only snapshot execution
Execution SHALL acquire one read-only snapshot over clean committed files before any task starts and thread it through every scan and lookup. Pending WAL or shadow artifacts SHALL be refused before any task starts. Write transactions, MVCC, local storage, undo, commit, and rollback SHALL remain placeholders.

#### Scenario: Pending WAL refused
- **WHEN** execution is requested on a database directory that has a pending WAL artifact
- **THEN** it fails with the stable pending-WAL diagnostic before any worker runs, and no file is modified

#### Scenario: Write transaction requested
- **WHEN** a write transaction or a commit is requested
- **THEN** it fails with the stable write-transaction placeholder diagnostic

### Requirement: First-error propagation and cancellation
The first failure of any worker SHALL be the execution's error. It SHALL cancel sibling workers, and every worker SHALL be joined within a finite timeout. External cancellation and timeouts SHALL behave the same way. No partial result SHALL be returned. Workers SHALL observe cancellation at least once per batch and once per morsel.

#### Scenario: Worker failure
- **WHEN** one worker raises an evaluation error while others are scanning
- **THEN** the execution fails with that error and the failing operator's ID, and every worker stops

#### Scenario: Cancellation
- **WHEN** a running multi-worker execution is cancelled
- **THEN** it fails with the stable cancellation diagnostic within the configured timeout

#### Scenario: Join timeout
- **WHEN** the workers do not all stop within one join timeout after cancellation
- **THEN** execution fails with a deterministic timeout diagnostic naming the pipeline instead of waiting indefinitely, and any earlier first error is kept with it

### Requirement: Cleanup on every path
After success, failure, cancellation, or timeout, every worker-local state, sink state, page pin, and non-result lease SHALL be released exactly once. The snapshot SHALL be released, and governor and scope balances SHALL return to their pre-execution baselines, except for buffers transferred to a returned result.

#### Scenario: Balances after failure
- **WHEN** an execution fails midway with several workers
- **THEN** native bytes, page pins, and open leases return to their baselines, and the query scope reports no leak

#### Scenario: Result outlives execution
- **WHEN** an execution succeeds and its query scope is closed
- **THEN** the returned result stays readable until it is closed, and its buffers are released then

### Requirement: Execution profile
Execution SHALL report, per operator: wall time, morsels, batches, output rows, selected rows, expansions, flattened rows, bytes read, decompressed, and copied, index mode, SIMD and scalar rows, and cancellation checks. Per pipeline it SHALL report wall time, CPU time summed over its workers, its memory high-water, and the sum of every operator counter over its operators. Counters SHALL be worker-local primitives merged when a worker finishes.

#### Scenario: Counters match work
- **WHEN** a scan–extend–result plan executes on the benchmark fixture database
- **THEN** the scan's output rows equal the visible node count, the extend's expansions equal the edges traversed, and the result's rows equal the result row count

#### Scenario: Profile independent of worker count
- **WHEN** the same plan runs with one worker and with several workers
- **THEN** row, expansion, and morsel totals are equal

### Requirement: Result ordering
With one worker, a result SHALL list rows in source morsel order and batch order, and repeated runs SHALL produce the same order. With several workers, only the multiset of rows SHALL be guaranteed, unless an ordering operator in the plan declares an order.

#### Scenario: Single-worker determinism
- **WHEN** a plan without an ordering operator runs twice with one worker
- **THEN** both results list identical rows in identical order

### Requirement: LDBC regression fragment equivalence
Every maximal fragment of the optimized LDBC regression plans that contains no deferred operator, rooted by a result collector, SHALL execute through mapped pipelines with scalar evaluators. Its results SHALL equal the row reference interpreter over the same fixture database. Hash-join-free whole benchmark-shaped queries SHALL also equal captured native `v0.21.1` results.

#### Scenario: Fragment equals reference
- **WHEN** each benchmark fragment is executed with one and with several workers
- **THEN** its result multiset equals the reference interpreter's result

#### Scenario: Native oracle equality
- **WHEN** each fixed hash-join-free query in the native pipeline fixture is executed
- **THEN** its result multiset equals the captured native result

### Requirement: Join and mask pipeline dependencies
A hash join's build pipeline SHALL be an explicit dependency of the pipeline holding its probe. A pipeline holding a semi-mask consumer SHALL depend on the pipeline holding its producer. The direction of each mask dependency SHALL follow the plan's SIP dependency. A cyclic dependency SHALL fail at mapping; because a masker's targets always lie in the subtree opposite its join's build sink or accumulate, a cycle is a planner invariant violation rather than a user-facing diagnostic.

#### Scenario: Build pipeline before probe
- **WHEN** a single hash-join plan is mapped
- **THEN** the build side forms a child pipeline ending in the build sink, and the probe pipeline lists it as a dependency

#### Scenario: Mask producer before consumer
- **WHEN** a build-to-probe SIP plan is mapped
- **THEN** the pipeline holding the targeted probe-side scan depends on the pipeline holding the semi masker, and the explanation shows that dependency

#### Scenario: Nested joins
- **WHEN** a plan with two stacked hash joins is mapped
- **THEN** each build pipeline finishes and finalizes before the pipeline holding its probe starts

### Requirement: Cooperative cancellation without thread interrupts
Cancellation, query timeouts, join timeouts, and scheduler shutdown at database close SHALL stop workers only through the cancellation flag. No execution path MAY interrupt a worker thread. A worker that has not stopped within the join timeout is abandoned: it keeps running until it next observes the flag.

#### Scenario: Join timeout leaves the database usable
- **WHEN** a query times out with a worker that is still reading pages after the join timeout
- **THEN** the query fails with `LBJ-processor-execution-timeout`, the abandoned worker is never interrupted, and the next query on the same database returns correct results

#### Scenario: Database close with running workers
- **WHEN** a database is closed while a cancelled query still has workers reading pages
- **THEN** no worker thread is interrupted, the workers stop after observing cancellation, and close releases the file handle once

### Requirement: Interrupted query callers fail with cancellation
When the thread that runs a query is interrupted, the query SHALL fail with the stable cancellation diagnostic or complete normally, MUST NOT fail with a storage format or internal-state diagnostic, and SHALL keep the caller's interrupt status set.

#### Scenario: Caller interrupted during shared-state construction
- **WHEN** a query caller is interrupted while it builds shared operator state that reads pages
- **THEN** the query fails with `LBJ-processor-execution-cancelled` or completes, and the caller's interrupt status is set when the call returns
