# pipeline-runtime Specification

## Purpose

Executes optimized read-only logical plans as native-shaped physical operators grouped into sink-separated pipelines. Pipelines run on parallel workers over source-owned morsels, with worker-local and shared state, reused result sets, cancellation, and profiling. This is the common substrate for the scalar and generated execution paths.

## Requirements

### Requirement: Physical mapping of optimized plans
The physical mapper SHALL translate every operator of an optimized logical plan to physical operators, rooted at a result collector sink. The physical operators SHALL return the same rows, values, nulls and multiplicities as the logical operators they implement. Where native `v0.22.1` has a physical counterpart, the physical operator SHOULD name it in its explanation; a one-to-one mapping to native physical operators is the default, and a change MAY map an operator to another physical form, recording why in its design. Mapping SHALL be deterministic and SHALL allocate no native memory. A mapped plan is immutable and SHALL be executable more than once.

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
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering, where a null bound node has no neighbours;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks, and with path tracking for directed patterns;
- path-property probe over a path-tracking recursive extend, with its node and relationship property build sides;
- count extend chain and count anti-edge chain, each as an iterative pipeline whose one count row a factorized-table scan reads;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan, empty result, and expressions scan over an outer accumulate;
- regular accumulate with flat or unflat columns, and optional accumulate without a mark;
- inner and left hash join on node internal-ID keys, as a build sink and a probe operator;
- worst-case optimal intersect, as one intersect build sink per key and an intersect probe operator;
- primary-key lookup join, resolving the outer row's node internal ID directly to its offset, without an index probe, once per flat outer row;
- semi masker;
- hash aggregate and simple aggregate, each as a sink and a result scan source;
- distinct, as a hash-aggregate sink without aggregates and its result scan source;
- order-by and top-k, each as a sink and a result scan source;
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

#### Scenario: Aggregates execute
- **WHEN** a grouped and an ungrouped aggregate plan are executed against the benchmark fixture database
- **THEN** each returns the reference result

#### Scenario: Distinct executes
- **WHEN** a distinct plan, and a distinct over a grouped aggregate, are executed against the benchmark fixture database
- **THEN** each returns the reference result

#### Scenario: Ordered plans execute
- **WHEN** a full-sort plan, a top-k plan, and a top-k over a grouped aggregate are executed against the benchmark fixture database
- **THEN** each returns the reference result under the order-by tie contract

#### Scenario: Lookup join executes
- **WHEN** a plan whose chosen join is a primary-key lookup join is executed against the benchmark fixture database, including outer rows whose internal-ID key is null, names another table, lies past the committed row count, or names a deleted row
- **THEN** it returns the reference result, those outer rows produce no output, no primary-key index is probed whatever the index mode, and its work counters show one lookup per flat outer row

#### Scenario: Intersect executes
- **WHEN** a plan whose cycle closes through an intersection is executed against the benchmark fixture database
- **THEN** it returns the reference result, and each intersect build finishes in its own pipeline before the intersect reads its first probe row

#### Scenario: Recursive extend executes
- **WHEN** a variable-length plan with build-to-probe SIP is executed against the benchmark fixture database
- **THEN** it returns the reference result, the recursive extend runs in its own pipeline, and a factorized-table scan feeds the hash-join probe

#### Scenario: Path-property probe executes
- **WHEN** a plan with a path-property probe over a path-tracking recursive extend is executed against the graph-values fixture database
- **THEN** it returns the reference result, and the probe's build sides finish in their own pipelines before the probe reads its first row

#### Scenario: Optional match executes
- **WHEN** plans with an optional match as the first clause, an unnested optional leg, a correlated expressions-scan optional leg, and two chained correlated legs are executed against the graph-values fixture database
- **THEN** each returns the native capture's rows

#### Scenario: Count chains execute
- **WHEN** a plan whose keyless `COUNT(*)` the optimizer rewrote to `COUNT_EXTEND_CHAIN` or `COUNT_ANTI_EDGE_CHAIN` is executed over an in-memory graph with one and with three workers
- **THEN** it returns the count of the same query planned without the rewrite, and the execution leaves no outstanding lease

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
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it, except data chunks retained by their prepared statement under the statement-retained chunk rules, reset to a fresh chunk's logical state before reuse. A stage binding published while an execution runs SHALL reach a worker only through a happens-before edge read at most once per morsel, and the counts that feed it SHALL be worker-local primitives merged at most once per morsel or per bounded batch interval.

#### Scenario: Multi-worker equivalence
- **WHEN** a pipeline runs with one worker and with several workers
- **THEN** the results are equal as multisets

#### Scenario: Shared limit
- **WHEN** a limit runs on several workers
- **THEN** the total number of result rows equals the limit, or the input row count if that is smaller

#### Scenario: Binding publication between morsels
- **WHEN** a compiled stage binding is published while 4 workers run its pipeline
- **THEN** each worker that claims a later morsel observes the binding before evaluating that morsel's first batch, and no worker observes it inside a morsel

#### Scenario: No per-batch synchronization
- **WHEN** an adaptive region runs many steady-state batches within one morsel
- **THEN** per-thread allocated bytes per batch stay within the steady-state budget, and the worker performs no shared-memory write per batch

#### Scenario: Reused state equals fresh state
- **WHEN** a prepared statement runs fresh and then reuses its retained chunks over executions with different parameter values
- **THEN** every reused execution returns the same results, errors and error order as a fresh execution with the same values

### Requirement: Factorization preserved across streaming operators
Streaming operators SHALL preserve selections, multiplicity, factorization domains, and packed child slices of their input. Flatten SHALL expose one selected row of its group per output without copying vector data. Only the result collector and accumulate SHALL materialize rows. The root result collector and the collectors of a union's arms SHALL be the only operators that expand a cross product of groups into rows, and each SHALL count every expanded row. An accumulate SHALL store factorized tuples without expanding them and SHALL count no flattened row.

#### Scenario: Unflat neighbours stay factorized
- **WHEN** an extend output passes through a filter on the bound node's flat columns
- **THEN** the neighbour group stays unflat with its packed slices, and no vector data is copied

#### Scenario: Multiplicity in results
- **WHEN** a result collector receives a batch with multiplicity greater than one
- **THEN** the result contains each tuple that many times, and the expansion is counted

#### Scenario: Accumulate counts no flattened rows
- **WHEN** a plan whose accumulate holds payloads of a flat group and an unflat group is executed with profiling
- **THEN** the accumulate's profile counts its output rows and zero flattened rows

### Requirement: Bounded result-set reuse
Each worker SHALL create one bounded set of result sets and vectors for its pipeline, when the worker starts, and SHALL reuse that set for every batch of the pipeline. Its storage SHALL be admitted by the memory governor and released when the worker ends. In steady state, operators SHALL allocate no Java object per row and no native buffer or heap array per batch, except the root result collector's buffers of a new result batch, as specified for root sink allocation. A pipeline whose operators need result states of several shapes MAY draw them from a bounded pool (the `common/vector-memory` reusable bounded buffer pools); taking a pooled set MUST NOT add a lock or other synchronization per batch on the worker's path.

#### Scenario: Steady-state allocation budget
- **WHEN** each implemented operator processes many same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up other than the root collector's result batches

#### Scenario: One result set per worker and pipeline
- **WHEN** a pipeline runs to completion on several workers over many batches
- **THEN** each worker creates its result sets, chunks, and vectors once, before its first batch, reuses the same ones for every batch, and closes them exactly once when it ends
- **AND** after warm-up, once each chunk state's two reusable selection scratches have their buffers, the worker makes no further result-set allocation between batches

### Requirement: Read-only snapshot execution
Execution SHALL acquire one read-only snapshot over clean committed files before any task starts and thread it through every scan and lookup. Acquisition SHALL validate the checkpoint fingerprint and refuse a stale or changed database, then refuse pending WAL or shadow artifacts, before any task starts. Write transactions, MVCC, local storage, undo, commit, and rollback SHALL remain placeholders.

#### Scenario: Pending WAL refused
- **WHEN** execution is requested on a database directory that has a pending WAL artifact
- **THEN** it fails with the stable pending-WAL diagnostic before any worker runs, and no file is modified

#### Scenario: Write transaction requested
- **WHEN** a write transaction or a commit is requested
- **THEN** it fails with the stable write-transaction placeholder diagnostic

#### Scenario: Change between queries with no artifact left
- **WHEN** the data file is rewritten after one query ended and no WAL, frozen WAL, or shadow file remains, and a second query is executed
- **THEN** the second query fails with `LBJ-storage-database-changed` before any worker runs, and the database is stale

#### Scenario: Changed file and pending artifact together
- **WHEN** the data file was rewritten and a WAL file is present when a snapshot is requested
- **THEN** acquisition fails with `LBJ-storage-database-changed` and the database is stale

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
- **THEN** none of those batches is delivered, each is released at once and exactly once, the result's region keeps at most the batch window (the hand-off capacity, a full and a filling batch per worker, and the taken batch) plus, per open epoch, the retention cap and one batch, and every result byte returns once the stream and the last taken batch close

### Requirement: Cleanup on every path
After success, failure, cancellation, or timeout, every worker-local state, sink state, page pin, and non-result lease SHALL be released exactly once. The snapshot SHALL be released, and governor and scope balances SHALL return to their pre-execution baselines, except for the result's holder: its taken batches stay valid until closed, and the bytes of released or discarded result batches return when their result-stream region epoch closes, at the latest when the stream and its last batch close.

#### Scenario: Balances after failure
- **WHEN** an execution fails midway with several workers
- **THEN** native bytes, page pins, and open leases return to their baselines, and the query scope reports no leak

#### Scenario: Result outlives execution
- **WHEN** a consumer took batches of an execution that then ended and released its query scope
- **THEN** every taken batch stays readable until it is closed, and its buffers are released then

### Requirement: Execution profile
Execution SHALL report, per operator: wall time, morsels, batches, output rows, selected rows, expansions, flattened rows, bytes read, decompressed, and copied, index mode, SIMD and scalar rows, and cancellation checks. Per pipeline it SHALL report wall time, CPU time summed over its workers, its memory high-water, and the sum of every operator counter over its operators. Counters SHALL be worker-local primitives merged when a worker finishes. A worker that parks and resumes SHALL add the CPU time of every run segment, on whichever thread it ran, and the profile SHALL be complete once production ends.

#### Scenario: Counters match work
- **WHEN** a scan–extend–result plan executes on the benchmark fixture database
- **THEN** the scan's output rows equal the visible node count, the extend's expansions equal the edges traversed, and the result's rows equal the result row count

#### Scenario: Profile independent of worker count
- **WHEN** the same plan runs with one worker and with several workers
- **THEN** row, expansion, and morsel totals are equal

#### Scenario: Resumed worker CPU time
- **WHEN** a streaming query's worker parks and resumes several times with one worker
- **THEN** the root pipeline's CPU time is the sum of the CPU time of every run segment, and its row and batch counters equal those of the same query read without pauses

### Requirement: Result ordering
With one worker, a result SHALL list rows in source morsel order and batch order, across batches in hand-off order, and repeated runs SHALL produce the same order. With several workers, only the multiset of rows SHALL be guaranteed, unless an ordering operator in the plan declares an order. A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Single-worker determinism
- **WHEN** a plan without an ordering operator runs twice with one worker
- **THEN** both results list identical rows in identical order, in identical batches

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys

### Requirement: LDBC regression fragment equivalence
Every maximal fragment of the optimized LDBC regression plans that contains no deferred operator, rooted by a result collector, SHALL execute through mapped pipelines with scalar evaluators. Its results SHALL equal the row reference interpreter over the same fixture database. Hash-join-free whole benchmark-shaped queries SHALL also equal captured native `v0.22.1` results.

#### Scenario: Fragment equals reference
- **WHEN** each benchmark fragment is executed with one and with several workers
- **THEN** its result multiset equals the reference interpreter's result

#### Scenario: Native oracle equality
- **WHEN** each fixed hash-join-free query in the native pipeline fixture is executed
- **THEN** its result multiset equals the captured native result

### Requirement: Join and mask pipeline dependencies
A hash join's build pipeline SHALL be an explicit dependency of the pipeline holding its probe. A pipeline holding a semi-mask consumer SHALL depend on the pipeline holding its producer. The direction of each mask dependency SHALL follow the plan's SIP dependency. Under `BUILD_DEPENDS_ON_PROBE` over an accumulate, the pipeline ending in the accumulate SHALL precede the build pipeline that scans it, and both SHALL precede the probe pipeline. A cyclic dependency SHALL fail at mapping; because a masker's targets always lie in the subtree opposite its join's build sink or accumulate, a cycle is a planner invariant violation rather than a user-facing diagnostic.

#### Scenario: Build pipeline before probe
- **WHEN** a single hash-join plan is mapped
- **THEN** the build side forms a child pipeline ending in the build sink, and the probe pipeline lists it as a dependency

#### Scenario: Mask producer before consumer
- **WHEN** a build-to-probe SIP plan is mapped
- **THEN** the pipeline holding the targeted probe-side scan depends on the pipeline holding the semi masker, and the explanation shows that dependency

#### Scenario: Nested joins
- **WHEN** a plan with two stacked hash joins is mapped
- **THEN** each build pipeline finishes and finalizes before the pipeline holding its probe starts

#### Scenario: Correlated optional leg order
- **WHEN** a correlated expressions-scan optional leg is mapped
- **THEN** the pipeline ending in the probe side's accumulate finishes first, the build pipeline starting at the expressions scan depends on it, and the probe pipeline starting at the accumulate's scan depends on both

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

### Requirement: Root results stream in batches
The root result collector SHALL publish its rows as a sequence of result batches through a bounded hand-off, while the root pipeline runs. Pipelines the root pipeline depends on SHALL still finish and finalize before it starts. A result batch SHALL hold at most a fixed maximum of rows and SHALL own its buffers, including its own string offsets, starting at zero, and string bytes.

#### Scenario: First batch before the last row
- **WHEN** a single-pipeline scan over many node groups runs with one worker and the consumer takes the first batch
- **THEN** the first batch is available while the scan has not yet produced its last morsel

#### Scenario: Build side completes first
- **WHEN** a hash-join plan streams its result
- **THEN** no result batch is published before the build pipeline finished and finalized

#### Scenario: Batches concatenate to the result
- **WHEN** a plan streams its result with one worker
- **THEN** the batches, concatenated in hand-off order, equal the rows the plan returned before streaming, in the same order

#### Scenario: Per-batch string buffers
- **WHEN** a result with a `STRING` column streams in several batches
- **THEN** each batch's first string offset is zero and its string bytes hold only the bytes of its own rows

### Requirement: Hand-off backpressure
The hand-off SHALL hold at most a fixed number of published, untaken batches. A worker that has a full batch while the hand-off is full SHALL park after that batch, keeping its operator state, and SHALL NOT occupy a scheduler thread while parked. A parked worker SHALL resume when the consumer takes a batch.

#### Scenario: Slow consumer bounds memory
- **WHEN** a query whose result is many times larger than the hand-off capacity streams to a consumer that takes one batch and then pauses
- **THEN** the open result batches stay at most the hand-off capacity plus one batch per worker plus the taken one, the region's member bytes stay at most those plus, per open epoch, the retention cap and one batch, the holder reserves at most twice the member bytes plus one chunk per open epoch, nothing more is reserved until the consumer resumes, and every result byte returns once the stream and its last batch close

#### Scenario: Parked workers free scheduler threads
- **WHEN** a streaming query's workers are parked on a full hand-off, and a second query runs on the same database
- **THEN** the second query completes without waiting for the first query's consumer

#### Scenario: Resume preserves the stream
- **WHEN** a high-degree extend parks in the middle of an adjacency list and later resumes
- **THEN** every edge is emitted exactly once, in adjacency order

### Requirement: Bounded stream waits
Every wait of a streaming execution SHALL be bounded. A consumer waiting for a batch SHALL wait at most until the query deadline, which covers the time from execution start until the root pipeline has published its last batch, including time spent parked. A stream whose production passes the deadline SHALL fail with the stable execution-timeout diagnostic at the next batch request.

#### Scenario: Consumer pause past the deadline
- **WHEN** a consumer takes one batch and then waits longer than the query timeout before requesting the next one, while production is unfinished
- **THEN** the next request fails with `LBJ-processor-execution-timeout`, every untaken batch is released at once and exactly once, and every result byte returns once the stream and the taken batch close

#### Scenario: Finished production has no deadline
- **WHEN** production finished and every remaining batch is in the hand-off, and the consumer waits longer than the query timeout before taking them
- **THEN** the consumer takes every remaining batch and then the end of the stream

### Requirement: Stream errors after the first batch
A failure, cancellation, or timeout that happens after batches were taken SHALL end the stream: the next batch request SHALL fail with the stable diagnostic of the first failure, every untaken batch SHALL be released without being delivered, and batches already taken SHALL stay valid until they are closed.

#### Scenario: Evaluation error mid-stream
- **WHEN** an evaluation error happens after the consumer took the first batch
- **THEN** the next batch request fails with that error's stable diagnostic and failing operator, the first batch stays readable, and later requests fail the same way

#### Scenario: Cancellation while waiting
- **WHEN** a consumer waits for a batch and another thread cancels the execution
- **THEN** the wait ends with the stable cancellation diagnostic within the join timeout

#### Scenario: Database changed mid-stream
- **WHEN** the data file is rewritten in place after the consumer took the first batch of a multi-batch stream
- **THEN** the stream is not failed by the change: it delivers its remaining batches and ends, page pins and leases return to their baselines, and the next query fails with `LBJ-storage-database-changed` at snapshot acquisition

### Requirement: Closing a stream early
Closing a stream before its end SHALL cancel the execution, release every untaken batch at once, and wait for production to stop within the join timeout; the released batches' bytes return when their result-stream region epoch closes. A close that times out SHALL fail the close call with the stable execution-timeout diagnostic, while the execution's own error stays the cancellation, and production SHALL then release its state itself when it stops. Batches already taken SHALL stay valid until closed.

#### Scenario: Close after one batch
- **WHEN** a consumer takes one batch of a multi-batch stream and closes the stream
- **THEN** the close returns after every worker stopped, the query's native bytes, page pins, and leases return to their baselines, only the taken batch's slices stay open in the result's region, the taken batch stays readable, and every result byte returns once it closes

#### Scenario: Close with parked workers
- **WHEN** a stream whose workers are all parked is closed
- **THEN** the close returns without waiting for the query deadline, and the query scope reports no leak

### Requirement: Execution resources end with production
The snapshot, the query scope, the query governor, the operator shared states, and the connection's execution slot of a streaming execution SHALL be released exactly once, as soon as production ends by completion, failure, cancellation, or timeout, without waiting for the consumer to take the remaining batches.

#### Scenario: Connection reusable before the stream is drained
- **WHEN** production of a stream finished while untaken batches remain in the hand-off
- **THEN** the query's `EXECUTION` holder is gone, the snapshot is released, and the same connection can execute another query

#### Scenario: Database close with a parked stream
- **WHEN** a database is closed while one of its streams has parked workers and untaken batches
- **THEN** the stream's production is cancelled and its execution resources are released without waiting for the consumer, and the stream's next batch request fails with the stable cancellation diagnostic

### Requirement: Root sink allocation per result batch
Building result batches SHALL allocate native buffers only when a worker starts a new result batch, at most one set of column buffers per batch, sized from the worker's previous batch. Per pipeline batch appended, the root sink SHALL allocate no Java object per row and no native buffer, except when a growing string column grows geometrically.

#### Scenario: Steady-state streaming allocation
- **WHEN** a fixed-width result of many result batches streams with one worker
- **THEN** the native allocations equal the number of result batches times the buffers per batch, and per-thread heap bytes per pipeline batch stay within the documented shell constant

### Requirement: Aggregate pipeline cut
An aggregate SHALL end a child pipeline in its sink. The parent pipeline's source SHALL be the aggregate's result scan, which depends on that child pipeline. By default, a grouped aggregate SHALL map to the hash-aggregate operators and an ungrouped aggregate to the simple-aggregate operators, the native `v0.22.1` counterparts; another physical form MAY replace them under the requirement "Physical mapping of optimized plans" when it keeps this pipeline cut. The explanation SHALL name the operators used.

#### Scenario: Grouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*)` is mapped
- **THEN** the scan and the hash-aggregate sink form a child pipeline, and the root pipeline starts with the hash-aggregate scan and depends on it

#### Scenario: Ungrouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN COUNT(*)` is mapped
- **THEN** the plan uses the simple-aggregate sink and scan with the same pipeline cut

### Requirement: Aggregate native oracle
A fixed set of aggregate queries SHALL have results captured from native `v0.22.1` in the pipeline fixture. It SHALL contain the runnable LDBC aggregate shapes and grouped, ungrouped, empty-input, and multi-function cases. Each SHALL execute with one and with several workers, and its result multiset SHALL equal the captured result.

#### Scenario: Aggregate oracle equality
- **WHEN** each aggregate oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: LDBC aggregate shapes run
- **WHEN** the LDBC regression queries 12–16, 18, 20, and 21–29 are prepared against the benchmark fixture database
- **THEN** none fails with an aggregate diagnostic

### Requirement: Distinct pipeline cut
A distinct SHALL end a child pipeline in a hash-aggregate sink whose keys are the distinct keys and which has no aggregates. The parent pipeline's source SHALL be that sink's result scan, which depends on the child pipeline. The explanation SHALL name the native hash-aggregate operators and SHALL show the distinct's cap when it has one.

#### Scenario: Distinct pipelines
- **WHEN** `MATCH (p:Person) RETURN DISTINCT p.gender` is mapped
- **THEN** the scan and a hash-aggregate sink without aggregates form a child pipeline, and the root pipeline starts with the hash-aggregate scan and depends on it

#### Scenario: Capped distinct explanation
- **WHEN** `MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 1 LIMIT 2` is mapped
- **THEN** the hash-aggregate sink's explanation shows the cap 3, and the limit operator above the scan keeps skip 1 and limit 2

### Requirement: Distinct native oracle
A fixed set of distinct queries SHALL have results captured from native `v0.22.1` in the pipeline fixture. It SHALL contain the LDBC distinct shapes and single-key, multi-key, factorized, over-aggregate, empty-input, and capped cases. Each SHALL run with one and several workers. An uncapped result multiset SHALL equal the captured one. A capped result SHALL have the captured row count, distinct rows, all in its uncapped query's result.

#### Scenario: Distinct oracle equality
- **WHEN** each uncapped distinct oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: Capped distinct oracle
- **WHEN** each capped distinct oracle query is executed with one and with four workers
- **THEN** its result has the captured native row count, its rows are pairwise distinct, and each row is in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC distinct shapes run
- **WHEN** the LDBC regression queries 5, 7, 8, and 10 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result equals its captured native result under the rules above

### Requirement: Order-by pipeline cut
An order-by SHALL end a child pipeline in its sink, and the parent pipeline's source SHALL be its result scan, which depends on that child pipeline and runs with one worker. By default, an order-by with a limit SHALL map to the top-k operators, and one without to the order-by operators, the native `v0.22.1` counterparts; another physical form MAY replace them under the requirement "Physical mapping of optimized plans" when it keeps this pipeline cut. The explanation SHALL name the operators used and show their keys, payloads, skip, and limit.

#### Scenario: Full-sort pipelines
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.firstName ORDER BY p.firstName` is mapped
- **THEN** the scan and an order-by sink form a child pipeline, and the root pipeline starts with the order-by scan, depends on it, and has one worker

#### Scenario: Top-k explanation
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*) AS c ORDER BY c DESC LIMIT 1` is mapped
- **THEN** the plan has a top-k sink and a top-k scan above the aggregate scan, and their explanation shows the key `c`, skip 0, and limit 1

#### Scenario: Skip without limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 3` is mapped
- **THEN** the plan uses the full-sort operators, and a skip operator above the order-by scan keeps skip 3

### Requirement: Order-by native oracle
A fixed set of ordered queries SHALL have results captured from native `v0.22.1` in the pipeline fixture, with native row order kept. It SHALL contain the LDBC ordered shapes and full-sort, top-k, mixed-direction, nullable-key, string-key, factorized, over-aggregate, and window cases. Each SHALL run with one and several workers, and each result SHALL match its capture under the tie contract.

#### Scenario: Ordered oracle under the tie contract
- **WHEN** each ordered oracle query is executed with one and with four workers
- **THEN** its rows are in a valid order of the query's keys, and its sequence of key tuples, and its multiset of rows within each tied run not cut by the window, equal the captured native result

#### Scenario: Window cut through a tie
- **WHEN** an oracle query's window ends inside a tied run
- **THEN** the rows taken from that run are a subset of that run's rows in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC ordered shapes run
- **WHEN** the LDBC regression queries 11, 17, and 19 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result matches its captured native result under the rules above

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

### Requirement: Cancellation names where it was observed
A requested cancellation SHALL name the pipeline running when it was requested. When an operator observes the request and reports the cancellation, that report SHALL replace the request, so the execution's error names that operator and its pipeline and keeps `LBJ-processor-execution-cancelled`.

#### Scenario: Observing operator named
- **WHEN** an execution is cancelled while a sink is combining, and the sink observes the cancellation
- **THEN** the execution fails with `LBJ-processor-execution-cancelled` and names that sink's operator ID and pipeline

### Requirement: Scheduler shutdown is cancellation
When the scheduler rejects a worker or a resumed worker segment because it is closing, the execution SHALL fail with `LBJ-processor-execution-cancelled`, never with `LBJ-processor-execution-failed`. This SHALL hold whether the rejected worker was never submitted, was queued and then cancelled by the shutdown, or was parked and resumed.

#### Scenario: Scheduler closes between two worker submissions
- **WHEN** an execution with two workers on a one-thread scheduler has submitted its first worker, and the scheduler closes before the second worker is submitted
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Scheduler closes with a queued worker
- **WHEN** the scheduler closes while a worker of a running execution is queued and not yet started
- **THEN** the queued worker never runs and the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Streamed root pipeline rejected at start
- **WHEN** the scheduler closes before a streamed root pipeline submits its workers
- **THEN** reading the stream fails with `LBJ-processor-execution-cancelled` and every worker state is closed

### Requirement: Early completion of a pipeline
When a limit has passed its last row, or a capped distinct has reached its cap, the pipeline SHALL complete for every worker. Each worker SHALL stop pulling input below that operator at its next batch or morsel, finish the batch in progress, and end normally. Operators above it SHALL still drain the rows they already received. This is a Ladybug4j divergence: native stops only the worker that sees the limit.

#### Scenario: Other workers stop early
- **WHEN** `LIMIT 1` sits over a filter that rejects every row but the first one of a scan over many morsels, with 4 workers
- **THEN** the result has 1 row, the scan claims fewer morsels than the table has, and every worker ends without error

#### Scenario: Operators above the limit drain
- **WHEN** a limit's last batch feeds an operator above it that turns one input batch into several output batches
- **THEN** every output row of that last batch reaches the sink, and the total equals the result without early completion

#### Scenario: Lower limit leaves the upper one running
- **WHEN** a pipeline holds two limits and only the lower one is satisfied
- **THEN** operators between the two limits keep draining, and operators below the lower limit stop

#### Scenario: Limit larger than the input
- **WHEN** a limit exceeds the number of input rows
- **THEN** no early completion happens, and the result holds every input row

### Requirement: Early completion is not cancellation
Early completion MUST NOT record an error, raise the cancellation flag, or end the waits of the query governor. A completed non-root pipeline SHALL combine every worker and finalize its shared states once, and dependent pipelines SHALL start. A completed root pipeline SHALL publish end-of-stream after its last validated batch. A cancellation, failure, or timeout recorded before production ends SHALL still be the execution's error.

#### Scenario: Existence aggregate finalizes
- **WHEN** an existence check reads `LIMIT 1` below an ungrouped aggregate, and a match exists, with 1 and 4 workers
- **THEN** the aggregate finalizes once, the query returns `true`, and it fails with no diagnostic

#### Scenario: Streamed limit ends its stream
- **WHEN** a root pipeline with `LIMIT 10` streams with 4 workers over many morsels
- **THEN** the stream delivers exactly 10 rows and then ends normally

#### Scenario: Cancellation after completion
- **WHEN** an execution is cancelled after a limit completed its pipeline but before production ended
- **THEN** it fails with `LBJ-processor-execution-cancelled`

### Requirement: Early completion releases resources
After early completion, every page pin, lease, owner, and worker scope of the stopped operators SHALL be released exactly once, and the query scope SHALL report no leak. A morsel left open by a stopped source SHALL be closed. Waits for stopped workers SHALL stay bounded by the query deadline.

#### Scenario: Balances after early completion
- **WHEN** a limit completes its pipeline with 4 workers while other workers hold open storage ranges
- **THEN** native bytes, page pins, owners, and leases return to their baselines, except taken result batches, and the query scope reports no leak

### Requirement: Early completion results
Early completion MUST NOT change a result beyond what the plan already allows. A limit SHALL return exactly `min(limit, input rows)` rows. An existence check SHALL return the same Boolean with any number of workers. With one worker, the rows and their order SHALL equal those of the same plan without early completion.

#### Scenario: Existence with and without a match
- **WHEN** `COUNT(*) > 0` over a filtered scan runs with and without a matching row, with 1 and 4 workers, repeated several times
- **THEN** each run returns `true` when a row matches and `false` when none does

#### Scenario: Empty input
- **WHEN** an existence check reads `LIMIT 1` of an empty input
- **THEN** it returns one row `false`, no early completion is counted, and no error is reported

#### Scenario: Single-worker determinism
- **WHEN** a limited plan runs twice with one worker
- **THEN** both results list identical rows in identical order, and they are the first rows of the unlimited plan

### Requirement: Early completion allocation
Observing early completion SHALL cost at most one shared read per batch and per morsel. It SHALL allocate no Java object and no native memory per batch or per row, and it SHALL NOT take a lock or write a shared variable except once, when the pipeline completes.

#### Scenario: Steady-state limit allocation
- **WHEN** a skip and limit plan streams many batches with one worker before its limit is reached
- **THEN** per-thread heap bytes per batch stay within the existing skip and limit budget, and native allocations are unchanged

### Requirement: Early completion profile
The execution profile SHALL report, per operator, the number of times it completed its pipeline early, at most one per execution, and the number of worker stops caused by observing early completion, under the operator that observed it. These counters SHALL be separate from cancellation checks and from any cancellation diagnostic.

#### Scenario: Counters match the stop
- **WHEN** `LIMIT 1` over a scan of many morsels runs with 4 workers
- **THEN** the limit reports 1 early completion, the early-completion stops summed over the pipeline's operators are at most 4, one per worker, and the execution reports no error

#### Scenario: No completion without a limit hit
- **WHEN** a plan without a limit, or with a limit larger than its input, runs
- **THEN** every early-completion counter is 0

### Requirement: Per-execution allocation of a prepared statement
After warm-up, one execution of a prepared statement SHALL allocate heap only within a documented constant per operator, independent of the batch capacity and of the worker scratch sizes; scratch MUST be grown to the largest batch it served, not allocated at full capacity up front. One execution SHALL create native memory owners only within a documented constant per operator, independent of the batch capacity and of the number of partitions or chunks a small input touches. In the owner segment lifetime mode the owners are counted by their segment scopes; in the execution-region mode they are counted by owner allocations, and the execution creates one segment scope plus one per owner excluded from the region.

#### Scenario: Short query allocation
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows many times
- **THEN** the heap bytes per execution stay within the documented per-operator constant times the operator count

#### Scenario: Scratch follows the rows served
- **WHEN** a relationship scan serves batches of at most a few rows
- **THEN** its scratch arrays stay within the size of the largest batch served, not the batch capacity

#### Scenario: Owners per execution
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows, and a warm prepared grouped aggregate over a few groups, many times each
- **THEN** the owners created per execution stay within the documented per-operator owner constant times the operator count, counted by segment scopes in the owner mode and by owner allocations in the execution-region mode

#### Scenario: One segment scope per region execution
- **WHEN** the same allocation-budget queries run in the execution-region mode
- **THEN** the segment scopes created per execution are one plus the owners excluded from the region

### Requirement: Selection refinement is undone before the next pull
The predicate filter and the node-label filter SHALL restore the selection of the unflat group they refine to the one their input published before pulling the input again, as native `v0.22.1` `SelVectorOverWriter` does. A batch an upstream flatten re-emits under several flat tuples is filtered against its full input selection for each tuple. The restore keeps the input's selection form.

#### Scenario: Filter across a flattened sibling group
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture, whose live out-degrees are 6, 2, 1, 1 and 2
- **THEN** it returns `34`, the native count, and the same pattern with `WHERE a.id < b.id` returns `17`, the hand count (the sum of d(d−1)/2)

#### Scenario: Re-emitted batch in every selection form
- **WHEN** a filter receives the same unflat batch three times under different flat tuples, with the batch's selection `ALL`, `INDEXED`, or `BITMASK`
- **THEN** each output selection equals the predicate applied to the full input selection for that tuple, in the input's form, and the input selection is intact before each pull

#### Scenario: Node-label filter under a flatten
- **WHEN** a node-label filter refines an unflat group that its input re-emits under several flat tuples
- **THEN** each tuple sees every input row of the group whose table matches

#### Scenario: Steady-state allocation
- **WHEN** a filter restores and saves a selection for every batch of a steady-state run
- **THEN** the per-thread allocated bytes stay within the per-batch budget of the hot-path rules

### Requirement: Worker morsel boundaries are observable
Each worker SHALL count the morsels it claims in a worker-local primitive that an operator of the same worker can read, so that an operator above the source can tell whether the batch it pulled is the first batch of a new morsel. Claiming a morsel SHALL add no allocation and no synchronization beyond what morsel claiming already performs.

#### Scenario: First batch of a morsel
- **WHEN** a node scan hands a worker three morsels of several batches each and an operator above it records the morsel count after each pull
- **THEN** the count changes exactly three times, each time on the first batch of a morsel

#### Scenario: Parked worker keeps its morsel
- **WHEN** a streaming worker parks inside a morsel and resumes
- **THEN** the morsel count does not change until the worker claims its next morsel

### Requirement: Iterative pipelines
An iterative operator, such as a recursive extend, SHALL form a pipeline of its own, in which it is both source and sink. Its inputs come only from pipelines it depends on, and its output goes to a shared state that a dependent pipeline reads. A physical plan that puts an iterative operator in the root pipeline, or in a pipeline with other operators, SHALL be rejected when the plan is built.

#### Scenario: Iterative operator in a dependency pipeline
- **WHEN** a plan has an iterative test operator whose results a dependent pipeline scans
- **THEN** the iterative pipeline runs and finalizes before the dependent pipeline starts, and the dependent pipeline sees every result row

#### Scenario: Misplaced iterative operator
- **WHEN** a plan puts an iterative operator in the root pipeline, or under a filter in the same pipeline
- **THEN** building the plan fails with a deterministic error that names the operator, before any shared state is created

### Requirement: Iterative work never blocks a scheduler thread
An iterative pipeline SHALL be driven by its coordinating caller thread, never by a scheduler thread. Small levels SHALL run inline on that thread. Large levels SHALL be dispatched as scheduler jobs that the coordinator awaits. No scheduler job SHALL wait for another scheduler job. Driving an iterative pipeline from a scheduler thread SHALL fail deterministically before any level runs.

#### Scenario: Driver thread
- **WHEN** an iterative pipeline runs with sparse and dense levels
- **THEN** every level-end step runs on the coordinating thread, sparse levels run there too, and only dense-level jobs run on scheduler threads

#### Scenario: Driving from a scheduler thread
- **WHEN** test code starts an iterative pipeline from a scheduler worker thread
- **THEN** it fails with a deterministic error before any level runs, and no job is submitted

### Requirement: No deadlock under pool saturation
Concurrent executions of iterative pipelines SHALL all make progress when they submit more jobs than the scheduler has threads. Every submitted level job SHALL finish without waiting on any other job.

#### Scenario: Saturated pool
- **WHEN** a scheduler with two threads runs sixteen concurrent queries, each with an iterative pipeline whose levels are dense, together with ordinary multi-worker pipelines
- **THEN** every query finishes within the test's bound with results equal to a single-query run, and the scheduler's queue is empty afterwards

### Requirement: Bounded level waits
Each wait of the coordinator for a dispatched level SHALL be bounded by the query deadline while the execution runs, and by one join timeout after cancellation. A level that does not finish within the query deadline SHALL fail the execution with the stable execution-timeout diagnostic naming the pipeline. A level that does not finish within the join timeout after cancellation SHALL leave the execution's first error in place and attach that diagnostic to it as a suppressed cause.

#### Scenario: Stuck level job
- **WHEN** a level job ignores cancellation beyond the join timeout
- **THEN** the execution fails with its first error carrying the execution-timeout diagnostic as a suppressed cause, the job is abandoned without an interrupt, and no further level starts

### Requirement: Cancellation reaches every iteration
An iterative pipeline SHALL observe cancellation before each level, before each source run, once per morsel and once per neighbour batch. The first error SHALL follow `First-error propagation and cancellation`. After it, no level SHALL start, every dispatched job SHALL be joined within the join timeout, and every lease of the run SHALL be released.

#### Scenario: Cancellation mid-iteration
- **WHEN** a query is cancelled while its iterative pipeline is in the middle of a dense level
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later level starts, and the query scope reports no leaked lease

#### Scenario: Cancellation between sources
- **WHEN** a query whose iterative operator runs one search per source is cancelled after its first source
- **THEN** no further source run starts and the execution fails with the cancellation diagnostic

### Requirement: Early completion reaches every iteration
When an iterative pipeline completes early, for example because its pushed-down limit has been reached, it SHALL stop at its next source run, level or morsel. It SHALL follow `Early completion is not cancellation`: no error is recorded, its shared state is finalized once, and dependent pipelines start. Results recorded before completion SHALL be kept.

#### Scenario: Limit reached inside an iteration
- **WHEN** an iterative test operator with a result limit of 5 reaches it during its third level
- **THEN** no further level or source run starts, the dependent pipeline sees the recorded results, and the profile reports one early completion and no error

### Requirement: Iterative profile
The execution profile SHALL report, per iterative operator, the number of source runs and levels, frontier entries per level, edges scanned, rows before and after the edge step, switches to dense frontiers, and how many levels ran inline and how many were dispatched. Workers SHALL count into worker-local primitives merged at level end.

#### Scenario: Profile of a two-level run
- **WHEN** a profiled iterative test operator runs one source for two levels, with one inline and one dispatched level
- **THEN** the profile reports one source run, two levels with their entry counts, the edges scanned, one inline and one dispatched level

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path that its pattern matches, with the bound node ID, the neighbour node ID and the path length, as native does with path tracking off. With path tracking on, each row SHALL also carry the path's intermediate node IDs and relationship IDs in pattern order. The multiset of rows SHALL equal native's for every bound, direction, semantic, predicate and table set the binder admits, except for a time-respecting extend marked with a distinct result form, whose query result SHALL equal native's. A dependent pipeline SHALL read the rows through a factorized-table scan.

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

#### Scenario: Marked extends keep query results
- **WHEN** c01 and c03 run with their extends marked distinct-sources and distinct-endpoints
- **THEN** the extends emit fewer rows than walks, and both query results equal native's

### Requirement: Recursive extend sources
A recursive extend SHALL run one search per source node, in ascending table and offset order; a time-respecting extend SHALL run its sources in batches in that order. Its sources SHALL be the visible nodes of its bound node tables, restricted to its input-node mask when it has one. A deleted node MUST NOT be a source.

#### Scenario: Input mask restricts sources
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN count(*)` runs with build-to-probe SIP
- **THEN** the profile reports exactly one source run

#### Scenario: Deleted source with zero lower bound
- **WHEN** a `*0..1` pattern runs over a node table with a deleted node
- **THEN** the deleted node produces no row, not even the length-0 row

#### Scenario: Batched sources honour the input mask
- **WHEN** c03 (`a.id < 1000`) runs with build-to-probe SIP over a graph with more accounts than one batch
- **THEN** the profile reports exactly one source run per account with `id < 1000`, and the source batches that hold them

### Requirement: Recursive relationship predicates per neighbour batch
A recursive extend SHALL evaluate its relationship predicate once per neighbour batch, through the edge-step hook, before targets are recorded. An edge for which the predicate is false or null SHALL not be followed. A property that a relationship table lacks SHALL read as null.

#### Scenario: Predicate over relationship properties
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 5)]->` runs over edges with weights 3, 6, null and 9
- **THEN** the results equal the reference that removes every edge whose weight is not above 5 before enumerating walks

#### Scenario: Predicate over a table without the property
- **WHEN** a predicate on `r.w` runs over two relationship tables of which only one has `w`
- **THEN** no edge of the other table is followed

### Requirement: Recursive node predicates on intermediate nodes
A recursive extend with a node predicate SHALL keep only paths whose intermediate nodes all satisfy it, as native's path-node mask does. The source and the destination SHALL NOT be tested.

#### Scenario: Node predicate
- **WHEN** `-[:R*1..3 (r, n | WHERE n.x = 1)]->` runs on a graph whose nodes have mixed `x` values, nulls included
- **THEN** the results equal the reference that keeps a walk only if each intermediate node has `x = 1`, whatever the source's and destination's `x`

### Requirement: Edge steps under every code-generation mode
A recursive extend's relationship predicate SHALL run on the build-time generated kernels in every code-generation mode, and its results SHALL be identical across modes. The code-generation explain output SHALL report the edge step as running on build-time kernels.

#### Scenario: Modes agree
- **WHEN** the same predicate-carrying recursive query runs in interpreted, eager, tiered, adaptive and verify modes
- **THEN** all five results are equal, and the code-generation explain output reports the edge step on build-time kernels in each

### Requirement: Recursive extend limit
A recursive extend with a pushed-down limit SHALL stop after it has produced that many rows, completing its pipeline early. It SHALL start no further source run or level and enumerate no further path.

#### Scenario: Limit stops the search
- **WHEN** a recursive query with `LIMIT 5` whose extend carries limit 5 runs from many sources
- **THEN** the result has 5 rows, the profile reports one early completion, and fewer source runs than sources

### Requirement: Recursive extend cleanup
A recursive extend's runtime, parent records, output rows and masks SHALL be leased through the query's memory governor and released on success, failure, cancellation and early close. A denied reservation SHALL fail the query with the managed memory error.

#### Scenario: Cancellation during enumeration
- **WHEN** a query is cancelled while its recursive extend enumerates paths
- **THEN** it fails with `LBJ-processor-execution-cancelled` and the query scope reports no leaked lease

#### Scenario: Memory limit
- **WHEN** a recursive query's output exceeds the query memory limit
- **THEN** it fails with the managed memory error, and the governor's outstanding bytes return to their value before the query

### Requirement: Recursive extend allocation
Running searches, recording parents, enumerating paths and writing rows SHALL allocate no Java object per node, edge, parent record, path or row. A warmed recursive extend SHALL allocate at most a documented constant per source run and per output batch.

#### Scenario: Steady-state allocation
- **WHEN** a warmed recursive extend runs 1000 sources of a seeded graph, under the steady-state allocation measurement on the coordinator and the workers
- **THEN** allocated bytes are at most the per-run constant times the runs plus the per-batch constant times the output batches

### Requirement: Recursive extend profile
The execution profile SHALL report, per recursive extend, the parent records written and the paths enumerated and emitted, in addition to the iterative profile.

#### Scenario: Profile of a trail query
- **WHEN** a profiled trail query runs from one source
- **THEN** the profile reports one source run, its levels, its parent records, and more enumerated paths than emitted ones when the semantic rejected some

### Requirement: Recursive extend native oracle
A committed compatibility subset SHALL compare recursive queries against native `v0.22.1` on the fixture database: walk, trail and acyclic counts; bounds including 0 and an omitted upper bound; backward and undirected patterns; relationship and node predicates; two relationship tables; endpoint properties with `length`; and a limit. The acyclic entry SHALL stay native's capture; because the acyclic rule is GQL's (graph/recursive-runtime requirement "GQL path semantics at enumeration"), its count SHALL equal the count of the same walks whose `is_acyclic` is true.

#### Scenario: Oracle subset
- **WHEN** the native oracle test runs the recursive entries of the pipeline fixture manifest
- **THEN** every result except the acyclic entry equals the captured native rows as a multiset, and the acyclic count equals the count of the walks whose `is_acyclic(p)` is true, in every execution mode with 1 and 4 workers, below native's count, which equals the walk count

### Requirement: Path-property probe results
The path-property probe SHALL write, for each row, a RECURSIVE_REL value whose `_NODES` are the intermediate nodes and whose `_RELS` are the relationships, in pattern order. Element `_ID`s come from the recursive extend, `_LABEL`s from table IDs, properties from the build sides by `_ID`, and `_SRC`/`_DST` in stored direction. A missing build-side entry SHALL fail with a runtime invariant diagnostic, as native does.

#### Scenario: Backward pattern direction
- **WHEN** `MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) RETURN rels(e)` runs
- **THEN** every relationship element's `_SRC` and `_DST` are its stored source and destination, so each element equals the one `MATCH (a:P)-[e:KNOWS*2..2]->(b:P)` returns for the same walk in reverse order

#### Scenario: Several relationship tables
- **WHEN** `MATCH (a:P)-[e:LIKES|KNOWS*1..2]->(b) RETURN e` runs over a group of two relationship tables and a second group
- **THEN** each element's `_LABEL` is its group name, its properties are its own table's values, and properties of the other tables are null

#### Scenario: Values with trail and acyclic
- **WHEN** `TRAIL` and `ACYCLIC` patterns of length 1..3 return their path values over a graph with cycles
- **THEN** the returned paths equal the enumerated paths of that semantic, `is_trail` is true on every `TRAIL` row, `is_acyclic` is true on every `ACYCLIC` row, and the `ACYCLIC` rows are exactly the walks whose `is_acyclic` is true

### Requirement: Path filters after enumeration
Predicates over path values, path functions and quantifiers in `WHERE` SHALL be evaluated after the path-property probe, over the enumerated paths, as native evaluates them. Recursive comprehension predicates SHALL keep their step and node-mask placement.

#### Scenario: Quantifier filter
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) WHERE a.id = 0 AND all(r IN rels(p) WHERE r.w > 2) RETURN b.id, length(p)` runs
- **THEN** the result equals enumerating every walk and keeping those whose relationships all have `w > 2`, and the profile reports more enumerated than emitted paths when some fail

### Requirement: Path-property probe memory and cleanup
Build-side hash tables, element buffers and path result vectors SHALL be leased from the memory manager, reused across batches and released at query close. Cancellation, failure or memory denial during a build or probe SHALL cancel siblings, release every lease and publish no partial batch. Warmed probes SHALL allocate no Java object per row or element.

#### Scenario: Cancellation during probe
- **WHEN** a path-value query is cancelled during the node build side and, separately, between probe batches
- **THEN** each ends with the cancellation diagnostic, no batch is published after cancellation, and governor and lease counters return to baseline

#### Scenario: Warm probe batches
- **WHEN** a warmed path-property probe processes batches of paths of length 1 to 3, under the steady-state allocation measurement
- **THEN** allocated bytes per batch stay within the documented per-batch constant, independent of the row count and path length

### Requirement: Path values in sorts and limits
A path value or graph list SHALL be carried through ORDER BY, top-k, SKIP and LIMIT as a payload, never as a key, and copied through the shared nested payload store.

#### Scenario: Ordered paths
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p, b.id ORDER BY b.id LIMIT 5` runs
- **THEN** it returns the five paths with the smallest `b.id`, each path equal to its unsorted value, under the order-by tie contract

### Requirement: Path value native oracle
A committed compatibility subset SHALL compare path-value queries against native `v0.22.1` captures on the graph-values fixture: path, recursive relationship, `nodes`, `rels`, `properties`, `is_trail` and `is_acyclic` results over one and several relationship tables, length-0 and length-1 paths, null properties, trail and acyclic, backward patterns, projection lists and quantifier filters.

#### Scenario: Path oracle subset
- **WHEN** the path-value compatibility test runs the captured queries
- **THEN** every rendered result equals the committed native capture, as a multiset where the capture's order is not total, except `path-likes-acyclic`, which returns exactly the captured rows whose `is_acyclic(p)` is true, because the acyclic rule is GQL's

### Requirement: Accumulate with unflat payloads
A regular accumulate SHALL map and execute when its payloads lie in unflat groups, as native `mapAccumulate` does. Payloads in one group, flat or unflat, SHALL be stored as that group's selected rows and scanned as dense batches into that group. Payloads in several groups SHALL be stored as factorized tuples, as native `FactorizedTable` stores them: one tuple per input batch, repeated per multiplicity, holding each flat payload's value and each unflat group's selected rows as one list. An input batch in which any group has no selected row SHALL store no tuple. The scan SHALL emit each stored tuple as one batch: the flat payloads in their single-state group, and each list whole in its own group. A list longer than its group's output chunk SHALL be emitted in pieces of that chunk's capacity, every combination of the pieces of a tuple's lists once. The scan SHALL return every tuple of the accumulate's input, multiplicity included, exactly once. An expressions scan SHALL read only flat payloads of a factorized table, one row per stored tuple; reading a list column SHALL fail at mapping as a planner invariant violation. An optional accumulate SHALL map the same way. A logical accumulate carries no mark, so no marked accumulate reaches mapping. A payload whose type has no supported vector layout SHALL fail at mapping with the stable `LBJ-processor-accumulate-factorized` diagnostic.

#### Scenario: Probe-to-build semi mask over a carried part
- **WHEN** a WITH query whose carried part feeds the probe side of a hash join is optimized with statistics that choose a probe-to-build semi mask, and is executed with 1 and 3 workers
- **THEN** it returns the result of the same plan without the semi mask

#### Scenario: Several unflat groups
- **WHEN** an accumulate whose payloads lie in a flat group and an unflat group, or in two unflat groups, is executed
- **THEN** its scan returns every tuple of the input once, and the plan returns the result of the same plan without the accumulate

#### Scenario: One batch per stored tuple
- **WHEN** an accumulate over a flat group and an unflat group receives batches whose unflat group selects several rows
- **THEN** its table holds one tuple per non-empty input batch, and its scan emits one batch per tuple whose unflat chunk selects that batch's rows

#### Scenario: Multiplicity repeats the tuple
- **WHEN** an accumulate over two unflat groups receives batches with multiplicity 2
- **THEN** its scan emits every stored tuple twice, each batch with multiplicity one, and the plan's result counts every row twice

#### Scenario: Lists longer than the scan's chunk
- **WHEN** a factorized table's lists are longer than the output chunks of its scan's pipeline
- **THEN** the scan emits every combination of list pieces once, and the result equals the result with chunks large enough for every list

#### Scenario: Empty groups store nothing
- **WHEN** an input batch's unflat group selects no row
- **THEN** the accumulate stores no tuple for that batch, and the result is unchanged

#### Scenario: Expressions scan over a factorized table
- **WHEN** a correlated optional leg's outer accumulate holds the flattened correlated node and an unflat group, and its expressions scan reads the correlated node's internal ID
- **THEN** the expressions scan emits one row per stored tuple, and the query returns the hand-derived rows with 1 and 3 workers

#### Scenario: Optional accumulate maps
- **WHEN** an unmarked optional accumulate over a node-table scan is mapped
- **THEN** mapping succeeds, as for a regular accumulate

#### Scenario: Optional accumulate stays deferred
- **WHEN** a logical accumulate is built
- **THEN** it holds only its accumulate type, its flat expressions, child and schema, so a marked optional accumulate cannot reach mapping

### Requirement: Multi-part plans execute on the existing operators
A plan of several query parts SHALL map onto the existing physical operators only. A WITH boundary SHALL add a pipeline cut only where its part's plan has a sink (aggregate, distinct, order-by or top-k, or the build side of the join the next part adds). A plain carried projection, filter, multiplicity reducer and limit SHALL stream in the pipeline of the operators below them.

#### Scenario: Plain WITH streams
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b WHERE b.ID > 1 RETURN a.ID, b.ID` is mapped
- **THEN** it forms one pipeline whose sink is the result collector

#### Scenario: Aggregating WITH followed by a correlated match
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c MATCH (a)-[:studyAt]->(o:Organisation) RETURN o.name, c` is mapped
- **THEN** the aggregate ends one pipeline, the join build ends another, and the probe pipeline starts from the aggregate's scan

#### Scenario: Results equal the reference
- **WHEN** the WITH queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation, as a multiset where the query's order is not total

### Requirement: Limits inside a part are global
A limit in a non-final part SHALL bound the rows that reach the next part to exactly its skip and count over all workers, as a `RETURN` limit does. A top-k in a non-final part SHALL deliver exactly its first rows in order to the next part.

#### Scenario: WITH limit across workers
- **WHEN** `MATCH (a:Person) WITH a SKIP 2 LIMIT 5 MATCH (a)-[:knows]->(b:Person) RETURN COUNT(DISTINCT a.ID)` runs with 3 workers over a table of at least 7 persons who all know someone
- **THEN** the count is 5

#### Scenario: Top-k feeds the next part
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID DESC LIMIT 2 MATCH (a)-[:knows]->(b:Person) RETURN DISTINCT a.ID` runs with 3 workers over an in-memory graph where every person knows someone
- **THEN** the result is the two largest person IDs

### Requirement: Cancellation and failure across parts
Cancellation, a memory denial, or an evaluation error in any part of a multi-part plan or any optional leg SHALL cancel and join every pipeline, close every untransferred lease, and return no partial result, as for a single-part plan.

#### Scenario: Cancel in the second part
- **WHEN** a query is cancelled while its second part probes a join built from the first part's aggregate
- **THEN** the stream fails with the cancellation diagnostic, and buffer, lease and memory counters return to their baseline

#### Scenario: Cancel in a correlated optional leg
- **WHEN** a query is cancelled, denied memory, or fails evaluation while the build side of a correlated optional leg scans the outer accumulate
- **THEN** the stream fails with that diagnostic, and buffer, lease and memory counters return to their baseline

### Requirement: Steady-state allocation across a WITH boundary
A WITH boundary SHALL add no per-row and no per-steady-state-batch allocation beyond the documented shells of the operators its plan contains.

#### Scenario: Warm carried batches
- **WHEN** a carried projection with a filter and a correlated join runs warm over at least 64 batches
- **THEN** per-thread allocated bytes per batch under the steady-state allocation measurement stay within the budget of the same operators in a single-part plan

### Requirement: Optional accumulate yields a null row over empty input
An optional accumulate without a mark SHALL scan every accumulated tuple once, as a regular accumulate does. When its input is empty, it SHALL instead yield exactly one tuple with every column null, as native `ResultCollector::finalizeInternal` does for `OPTIONAL_`.

#### Scenario: First-clause optional match finds nothing
- **WHEN** `OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*), COUNT(a)` is executed with 1 and 3 workers
- **THEN** it returns one row `1, 0`

#### Scenario: First-clause optional match finds rows
- **WHEN** an optional match as the first clause matches rows
- **THEN** it returns exactly those rows and no null row

### Requirement: Expressions scan reads the outer accumulate
An expressions scan SHALL read the columns of its expressions from the table its linked accumulate collected, every tuple once, as native `mapExpressionsScan` does, without copying it again. The accumulate's table SHALL stay alive until both the expressions scan and the accumulate's own scan finish. Mapping an expressions scan without a linked accumulate SHALL fail as a planner invariant violation.

#### Scenario: Build side sees every outer value
- **WHEN** a correlated expressions-scan optional leg over 2,500 outer nodes runs with 1 and 3 workers
- **THEN** the expressions scan emits every accumulated tuple once, and the distinct above it holds each outer node ID once

#### Scenario: Null outer node ID
- **WHEN** a correlated leg's outer node ID is null because an earlier optional leg null-extended it
- **THEN** the expressions scan emits the null, the extension from it yields no neighbour, and the left join null-extends the outer row

### Requirement: Optional queries agree with native
Optional-match queries SHALL return the rows native `v0.22.1` returns for the same query over the graph-values fixture database, compared as multisets where the query's order is not total. The captures SHALL cover the first-clause, unnested, correlated and chained shapes, `WHERE` inside the leg, an aggregate over null-extended rows, a later `MATCH` over an optional variable, and node values that are null as a whole.

#### Scenario: Captured optional queries
- **WHEN** every optional-match capture runs through `Connection` with 1 and 3 workers
- **THEN** each result equals its capture

#### Scenario: Results equal the reference
- **WHEN** the optional-match queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation

### Requirement: Subquery plans execute
Plans with `EXISTS` and `COUNT` subqueries and pattern expressions SHALL execute end to end, with 1 and 3 workers, in interpreted, eager and adaptive execution. Unnested, correlated and nested subqueries, negated and plain pattern expressions, subqueries in `WHERE`, in `WITH ... WHERE` and in projections SHALL return the reference interpreter's result.

#### Scenario: Subquery queries execute
- **WHEN** the subquery queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation

#### Scenario: Empty subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }, COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }` runs
- **THEN** every person is returned once with `false` and `0`

#### Scenario: Negated pattern expression
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` runs
- **THEN** it counts exactly the `knows` edges without a reverse edge

#### Scenario: Correlated leg pipeline order
- **WHEN** a correlated expressions-scan subquery runs
- **THEN** the outer accumulate finishes before the build side's expressions scan starts, and the probe pipeline starts after the build finishes

### Requirement: Cancellation and failure in subquery plans
Cancelling a subquery plan, or failing it with a memory denial or an evaluation error, in the outer accumulate, the expressions-scan build, the count aggregate or the probe, SHALL release every lease and pin and return no partial result.

#### Scenario: Cancel in a correlated subquery
- **WHEN** a correlated subquery query is cancelled while its build pipeline runs, with 1 and 3 workers
- **THEN** it fails with the cancellation error, and memory, lease and snapshot counters return to baseline

### Requirement: Subquery queries agree with native
Subquery queries outside the exclusions SHALL return the rows native `v0.22.1` returns for the same query over the graph-values fixture database, compared as multisets where the query's order is not total. The captures SHALL cover `EXISTS` and `COUNT` in `WHERE` and in projections, unnested and correlated strategies, a nested subquery, an empty subquery, negated and plain pattern expressions, a subquery over a node an optional match null-extended, and LSQB q8- and q9-shaped queries.

#### Scenario: Captured subquery queries
- **WHEN** every subquery capture runs through `Connection` with 1 and 3 workers
- **THEN** each result equals its capture, except the property-correlated capture, which fails with `LBJ-processor-hash-join`

#### Scenario: Null correlated node
- **WHEN** the capture whose subquery correlates on a node an optional match null-extended runs
- **THEN** each null-extended row gets `false` and `0`, as native returns

### Requirement: No object per bound node in extend
Steady-state extend SHALL allocate no heap object per bound node and at most a documented constant per output batch, equal for full and one-row batches.

#### Scenario: Low-degree expansion budget
- **WHEN** an allocation-budget test extends many warmed bound batches whose nodes have out-degree one
- **THEN** allocated heap bytes per bound node are zero and per batch stay within the documented constant

### Requirement: One-worker dependency pipelines run on the coordinator
A dependency pipeline whose resolved worker count is one SHALL run its worker on the coordinating thread without a scheduler submission, with the same worker context, memory credit, profile, cancellation checks, and deadline as a scheduler job. The streamed root pipeline, iterative pipelines, and pipelines whose coordinator is a scheduler thread SHALL keep their scheduler paths.

#### Scenario: Hash-join build with one worker
- **WHEN** a query's hash-join build pipeline resolves to one worker
- **THEN** the build runs on the coordinating thread, no job is queued for it, and the query's result equals a run with the build on a scheduler thread

#### Scenario: Cancellation during an inline run
- **WHEN** an execution is cancelled while its coordinator runs a dependency pipeline inline
- **THEN** the run stops between batches and the execution fails with `LBJ-processor-execution-cancelled`, with every credit and lease released

### Requirement: Worker count from the exact morsel count
A pipeline whose source reports its exact work before the pipeline starts SHALL run `min(threads, ceil(work / W))` workers, at least one, with `work` the rows its morsels cover and `W` the documented rows per worker. A source that cannot report its work SHALL keep `min(threads, source parallelism)` workers.

#### Scenario: Small source
- **WHEN** a node scan of fewer than `W` rows runs with four threads
- **THEN** the pipeline runs one worker

#### Scenario: Counted sources
- **WHEN** a hash-aggregate scan or a one-chunk accumulated-table scan starts
- **THEN** its work is the rows of its partitions or of its accumulated table, and the worker count follows that work

#### Scenario: Source of many node groups
- **WHEN** a node scan of eight full node groups runs with four threads
- **THEN** the pipeline runs four workers, although the scan has only eight morsels

### Requirement: One scheduler implementation chosen by measurement
The engine SHALL have exactly one scheduler implementation, a `ThreadPoolExecutor` with one shared queue, chosen by a recorded measurement against a work-stealing `ForkJoinPool` (change 124.14). It SHALL run a fixed number of named daemon worker threads with no compensation threads, and SHALL keep every bounded-wait, cancellation, first-error, interrupt, and shutdown guarantee of this capability. A replacement SHALL be measured against it before it is adopted.

#### Scenario: Guarantees hold
- **WHEN** the scheduler, saturation, shutdown, cancellation and interrupt tests run
- **THEN** they pass against the kept implementation, and the scheduler never grows beyond its fixed thread count

#### Scenario: Blocked threads
- **WHEN** every worker thread of a three-thread scheduler is blocked and more jobs are queued
- **THEN** no further thread starts, the queued jobs run in submission order once threads free up, and closing the scheduler cancels jobs still queued on the closing thread

### Requirement: Operator times only for a profiled execution
An execution SHALL record every operator's time only when it was started with its profile requested or the JFR operator-morsel event is enabled, as native `v0.22.1` times operators only under `PROFILE`. Without either, no operator SHALL read a clock per batch, its profile time SHALL be zero, and every other profile metric SHALL be recorded as before.

#### Scenario: Profiled execution
- **WHEN** a query runs with its profile requested and is read to its end
- **THEN** every operator that produced a batch has a positive time in the profile

#### Scenario: Unprofiled execution
- **WHEN** the same query runs without a profile request and without JFR
- **THEN** every operator's time is zero, and its output-row and batch metrics equal those of the profiled run

### Requirement: Amortized inline deadline check
A worker its coordinator runs inline SHALL check the interrupt flag and cancellation at every operator call, and the query deadline at its first and then every 64th cancellation check.

#### Scenario: Deadline passed before start
- **WHEN** an inline worker starts after its query deadline passed
- **THEN** its first cancellation check records the deadline failure

### Requirement: Semi masks off the heap
A semi mask's words SHALL be governed off-heap memory leased from the creating execution's governor in its scope, so that no heap array is sized by the masked table. A one-worker semi masker SHALL publish its worker's mask as the merged mask instead of copying it. Every mask SHALL be closed exactly once by its creator, after its readers are done.

#### Scenario: Semi mask
- **WHEN** a semi mask is built over a node table of ten million offsets
- **THEN** the words are in a governed off-heap segment, the heap allocated by the building thread stays within a few hundred bytes, and closing the mask returns its governor bytes

### Requirement: Fingerprint checks borrow their header page
A checkpoint fingerprint check during an execution SHALL read the header page into scratch lent from the database file's bounded pool, not into a page allocated per check.

#### Scenario: Repeated checks
- **WHEN** executions validate the checkpoint fingerprint at their snapshot acquisitions, one after another
- **THEN** no check allocates a page-sized heap array once the pool holds a page

### Requirement: Region members zeroed on hand-out
An execution region SHALL zero each member slice when it hands the slice out, and SHALL NOT zero-fill a region chunk when it draws one. Every member SHALL still read as a zeroed buffer, also when the allocator hands the region memory that an earlier region wrote.

#### Scenario: Reused memory
- **WHEN** a region's members are written, the region closes, and a later region allocates members from the same allocator
- **THEN** every byte of every new member reads as zero

### Requirement: One checkpoint validation per execution
An execution SHALL validate the checkpoint fingerprint once, at snapshot acquisition, before any task starts. The root result collector SHALL NOT validate before it publishes a result batch, and production SHALL NOT validate before end-of-stream. A change of the data file while a query runs therefore SHALL NOT fail that query; the next snapshot acquisition SHALL refuse it. The execution profile SHALL count the one validation under the root collector.

#### Scenario: Counts per execution
- **WHEN** a query on an unchanged database publishes N result batches and then ends, with one worker or with several
- **THEN** its profile reports one fingerprint validation

#### Scenario: Change while a query streams
- **WHEN** the data file is rewritten in place while a query's root pipeline is running
- **THEN** that query delivers its remaining batches and ends successfully, and the next snapshot acquisition fails with `LBJ-storage-database-changed` and marks the database stale

### Requirement: Exclusive reads hold a shared lock while queries run
Under `exclusiveReads`, a query's snapshot acquisition SHALL take or join the database's shared record lock on the data file before it validates the fingerprint, and the last query to end SHALL release it. Acquisitions outside a query, such as open and statistics collection, SHALL NOT take it. When the lock cannot be taken, the query SHALL run without it and the fallback SHALL be counted.

#### Scenario: Same rows
- **WHEN** a query runs on a database opened with `exclusiveReads`
- **THEN** its rows equal those of the same query without the option, its profile counts one fingerprint validation, and no lock remains once it ended

#### Scenario: A writer holds its lock
- **WHEN** another process holds a write lock on the data file and a query starts under `exclusiveReads`
- **THEN** the query runs without the lock and the fallback is counted; the same holds on a filesystem without record locks

### Requirement: Extend flattens its bound group in place
A logical `Flatten` of an extend's bound group directly below the extend SHALL be fused into the extend's `ScanRelTable` (native counterpart: native's in-place flatten in `ScanRelTable`; the logical plan keeps the `Flatten`). The extend SHALL expose one bound position at a time as a flat single position without copying, restore the bound selection in its original form before pulling again, and count the exposed rows as its `FLATTENED_ROWS`.

#### Scenario: Physical plan shape
- **WHEN** `MATCH (a:N)-[e:R]->(b:N) RETURN a.id, e.w, b.id` is mapped
- **THEN** the physical plan has no `FLATTEN` operator directly below the `SCAN_REL_TABLE`, whose description says `flatBound`

#### Scenario: Results unchanged
- **WHEN** the LDBC benchmark fragments run with the fused extend
- **THEN** every fragment equals the reference interpreter

#### Scenario: Null bound node
- **WHEN** an optional match null-extends a bound node
- **THEN** the fused extend yields no neighbours for it and the optional row is kept

### Requirement: Extend serves bound nodes as ranges of one decoded batch
A single-table, single-direction extend that flattens its bound group in place SHALL capture the whole bound batch once, decode the rows of many bound nodes per storage batch, and publish each served bound node as its flat position plus the range `ALL(start, count)` of its children in that batch, with no per-node reset, decode, copy or compaction.

#### Scenario: Serving order
- **WHEN** an unsorted bound batch with a duplicated node and a list longer than one batch is extended
- **THEN** nodes are served in node-offset order, the duplicate once per occurrence, and the long list once per batch in adjacency order

#### Scenario: Seeded graph equals the row-by-row reference
- **WHEN** a seeded graph with empty lists, hubs of 2,047, 2,048, 2,049 and 5,000 children, and nullable edge properties is queried for one hop, a filtered hop, a backward hop, two hops, grouped neighbours, an optional match and a limit
- **THEN** every result equals the reference computed edge by edge

#### Scenario: Heap per bound node
- **WHEN** a one-hop extend runs warm over 3,100 and 131,080 bound nodes
- **THEN** the heap allocated per extra bound node stays within the extend, projection, reducer and skip shell budgets and no native buffer is allocated per batch

### Requirement: Per-execution setup grows with plan and morsels, not with pages or rows
The heap allocated by execution setup and teardown, the memory owners created and the thread hand-offs of one execution SHALL be bounded by a plan-shaped part (plan size and worker count) plus a bounded small part per morsel claimed; they SHALL NOT grow with the pages, segments or rows read within a morsel. Data-sized state (hash tables, dictionaries, semi-masks, result buffers) is not setup: it SHALL stay in memory-manager-accounted buffers and is measured separately.

#### Scenario: Same lookup at two scales
- **WHEN** the same one-row query, which claims the same number of morsels at both scales, runs warm over a database and over one ten times larger
- **THEN** the memory owners created per execution are equal, and the benchmark runner reports the setup heap and the thread hand-offs (context switches) per execution beside them

#### Scenario: Wider scan
- **WHEN** a scan query reads ten times more rows with the same plan
- **THEN** its memory owners per execution grow by no more than the morsels it claims

### Requirement: Growth of per-execution setup reported
The benchmark result SHALL report, per query and fork, the heap allocated, the memory owners created, the context switches and the source morsels claimed per execution, so that their growth between two data scales can be compared with the growth of the morsels claimed and of the query's own time.

#### Scenario: Growth table
- **WHEN** the same query file runs at two scales
- **THEN** the report lists, per query, the ratio of each setup fact between the scales beside the ratio of morsels claimed

### Requirement: Hot operator loops compile to bounded code
A per-row or per-entry loop of the hash table's entry append (`HashTable$WorkerPartitions.appendEntries`) and of the dense dictionary range resolution (`Column.resolveDenseRanges`) SHALL live in a small method of its own, with rare paths in separate methods, so that C2 never compiles the enclosing method on stack replacement with the profile seen early in warm-up, and every C2 version of a loop method stays within a recorded size bound.

#### Scenario: Compiled size guard
- **WHEN** the guard test runs its recorded small and large input profiles in a fresh JVM until C2 compiles the loop methods
- **THEN** neither enclosing method has an on-stack-replacement compilation at any tier, and every C2 version of a loop method stays within the recorded size bound

### Requirement: Statement-retained worker chunks
After an execution ends normally, the data chunks its workers obtained through the statement's retained-chunk cache (the result-set chunks and the chunks of adopting operators) MAY stay with the prepared statement, keyed by pipeline, worker, operator, ordinal, capacity and layouts. A later execution SHALL take a chunk exclusively and reset it to a fresh chunk's logical state. Failures, cancellations, replans and worker-count or binding changes SHALL close retained chunks instead. A set holding any buffer not reserved under the statement's cache when its execution ends (a chunk that grew, or a vector an operator without retention installed) SHALL be closed, not retained, and that worker SHALL allocate per execution for the rest of the plan. A retained chunk SHALL hold no page pin, snapshot, transaction or result lease.

#### Scenario: Second execution allocates fewer owners
- **WHEN** a prepared one-row lookup runs warm twice with the same plan and one worker
- **THEN** the second execution creates fewer memory owners than the first, and returns the same rows

#### Scenario: Failure discards
- **WHEN** an execution of a prepared statement is cancelled mid-pipeline and the statement runs again
- **THEN** the next execution allocates fresh chunks and returns the same result as a fresh statement

#### Scenario: Growth is not retained
- **WHEN** a retained chunk's string vector grows during an execution
- **THEN** the chunk is closed at the end of that execution, and that worker allocates per execution from then on

#### Scenario: Mixed sets are refused
- **WHEN** a worker's result-set chunk holds a vector that an operator without retention installed under the execution's governor
- **THEN** the set is closed at the end of the execution and the statement's later executions allocate that worker's chunks per execution, as without retention

### Requirement: Secondary index scan rows
A secondary index scan SHALL evaluate its key once per execution, look up every visible row offset of that key through its index in ascending offset order, and emit the scan's properties for exactly those rows in batches of at most one vector. A null key SHALL yield no rows. Its results SHALL equal those of the plain scan and filter it replaces.

#### Scenario: Several rows of one key
- **WHEN** a secondary index scan's key matches several visible rows, or none
- **THEN** it emits exactly those rows, in ascending offset order, with the same values as the scan and filter it replaces

### Requirement: Projection items sharing a unique name are computed once
A projection SHALL compute each unique name of its items once, and every item with that unique name SHALL read the one result vector, without a copy. This holds for repeated nodes, relationships, computed values, grouping keys and `DISTINCT` items.

#### Scenario: Repeated items
- **WHEN** `MATCH (a:Organisation) RETURN a AS x, a AS y`, `MATCH (p:Person) RETURN p.ID + 1 AS x, p.ID + 1 AS y`, `MATCH (p:Person) RETURN count(p.ID), count(p.ID)` and `MATCH (p:Person) RETURN p.gender AS a, p.gender AS b, count(*)` are executed in every execution mode with 1 and 4 workers
- **THEN** each returns its columns with equal values in the repeated columns, the values of the query with each item once

### Requirement: Recursive extend with step state
A `RECURSIVE_EXTEND` with an applied time-respecting condition SHALL run its sources in batches through the state-carrying search on the coordinator, emit each passing level entry at or above the lower bound once per walk, or once when the extend is marked with a distinct result form, keep the input and output masks and the limit, and lease its level buffers from the execution's governor.

#### Scenario: Limit completes early
- **WHEN** a rewritten query has `LIMIT 5`
- **THEN** it returns 5 rows

#### Scenario: Cancellation reaches every level
- **WHEN** the stop signal is set before a level is computed
- **THEN** the search returns without the level

#### Scenario: Limit with batched sources
- **WHEN** a rewritten query whose extend carries limit 5 runs from more sources than one batch holds
- **THEN** it returns 5 rows and starts no further source batch after the limit is reached

### Requirement: Vector capacity per pipeline
A pipeline that contains an extend (`SCAN_REL_TABLE`) or a point lookup (`QUERY_PRIMARY_KEY_LOOKUP`, `INDEX_LOOKUP`), and no extend that owns scan predicates, SHALL create its chunks with the smaller of 1,024 rows and the execution vector capacity; every other pipeline SHALL use the execution vector capacity. The choice is a plan fact decided at mapping, never an estimate, and `EXPLAIN` SHALL show `capacity=1024` on such a pipeline's line.

#### Scenario: Extend pipelines use 1,024 rows
- **WHEN** a plan with an extend pipeline and a scan-only pipeline runs at the default execution capacity of 2,048
- **THEN** the extend pipeline's `EXPLAIN` line shows `capacity=1024`, the scan-only pipeline's line shows none, and the results equal those of a fixed capacity

#### Scenario: Predicate-owning extends keep the execution capacity
- **WHEN** an extend owns a predicate over a relationship property
- **THEN** its pipeline uses the execution vector capacity

### Requirement: Capacities across pipeline boundaries
A source that hands out ranges sized by the execution capacity SHALL copy a range longer than its pipeline's chunk in several batches, and no operator SHALL assume that its input pipeline's capacity equals its own.

#### Scenario: Mixed capacities
- **WHEN** the test suites run at an execution capacity of 4,096, so that extend and lookup pipelines run at 1,024 next to pipelines at 4,096
- **THEN** every result equals the result at a fixed capacity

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

### Requirement: Task re-executes a pipeline per join pass
A task whose join probe drives passes SHALL run its workers once per pass, with fresh source shared state, fresh local states, result sets and worker scopes, and the same sink and non-source shared states. Worker `w` of pass `k` SHALL publish to its sink as worker `k x maxThreads + w`, and every sink's shared state SHALL size its worker slots for all passes. Shared states SHALL be finalized once, after the last pass.

#### Scenario: Sink sees every pass
- **WHEN** a pipeline runs three passes with two workers
- **THEN** its sink's shared state receives six worker publications and is finalized once

### Requirement: Shortest-path results
A recursive extend of a shortest-path kind SHALL return, for each source and each destination other than the source that a path of at most the upper bound's hops reaches, the shortest such paths: by hop count for `SHORTEST` and `ALL SHORTEST`, by the sum of the relationships' weights for `WSHORTEST` and `ALL WSHORTEST`. `ALL` kinds SHALL return every such path, a weighted one every such path that visits no node twice; the other kinds exactly one per source and destination, which one is not specified. A destination no such path reaches SHALL return no row. A relationship predicate SHALL hold for every relationship and a node predicate for every intermediate node, as for every recursive relationship: a node failing the node predicate is reached as a destination but no path continues through it, where native also drops it as a destination. A weighted row SHALL carry the path's cost. A negative weight SHALL fail with native's runtime message `Found negative weight <w>. This is not a supported weight for <function>`, naming `WEIGHTED_SP_DESTINATIONS` when the path value is not used, `WEIGHTED_SP_PATHS` when it is, and `ALL_WEIGHTED_SP_PATHS` for `ALL WSHORTEST`; a null weight SHALL fail the same way with `Found null weight.`, where native reads an undefined value.

#### Scenario: Unweighted kinds
- **WHEN** `SHORTEST` and `ALL SHORTEST` patterns with upper bounds 1, 2, 3 and 5 run over a cyclic graph with parallel edges, a self-loop and an unreachable node, with 1 and 3 workers
- **THEN** `ALL SHORTEST` returns exactly the reference's fewest-hop simple paths and `SHORTEST` one of them per source and destination

#### Scenario: Weighted kinds
- **WHEN** `WSHORTEST` and `ALL WSHORTEST` patterns over a `DOUBLE` and an `INT64` weight with zero-weight edges and ties run with the same bounds
- **THEN** `ALL WSHORTEST` returns exactly the reference's lowest-cost simple paths with their costs and `WSHORTEST` one of them per source and destination

#### Scenario: Predicates
- **WHEN** a shortest pattern has a node predicate that one intermediate node fails, or a relationship predicate that drops one edge
- **THEN** the results equal the reference that tests the node predicate on intermediate nodes and the relationship predicate on every edge

#### Scenario: Out of bounds
- **WHEN** a destination's shortest path has more hops than the upper bound, or no path reaches it
- **THEN** the destination returns no row

#### Scenario: Negative weight
- **WHEN** a `WSHORTEST` pattern returning only the destination, one returning the path, and an `ALL WSHORTEST` pattern reach a relationship of weight -1
- **THEN** they fail with native's message naming `WEIGHTED_SP_DESTINATIONS`, `WEIGHTED_SP_PATHS` and `ALL_WEIGHTED_SP_PATHS`

### Requirement: UNWIND results
An unwind SHALL emit, for each input tuple, one tuple per element of the tuple's list, the input's other groups repeating, as native `Unwind` does; a null or empty list emits nothing, and `[NULL]` one null element. A list that is not an input column SHALL be computed by a projection first. Elements SHALL be copied into the alias's chunk, at most its capacity per batch.

#### Scenario: Native unwind cases
- **WHEN** native's `unwind.test` cases run: literal, string and nested lists, expressions over the alias, a WITH filter, two nested unwinds, lists over node properties, a carried list, `WITH DISTINCT` after an unwind, and `range(1, 5000)`, with 1 and 3 workers
- **THEN** each returns native's rows

#### Scenario: Null and empty lists
- **WHEN** `UNWIND NULL`, `UNWIND []` and `UNWIND [NULL]` run
- **THEN** they return no row, no row, and one null row

### Requirement: Deferred physical operators keep their contracts
Hash join on non-ID keys or with a `MARK` or `COUNT` join type, rel-table count, and secondary-index scan SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

### Requirement: Property-correlated subqueries fail before side effects
A subquery correlated through a property SHALL fail at mapping with the hash-join diagnostic before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Property-correlated subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` runs through `Connection`
- **THEN** it fails with `LBJ-processor-hash-join`, and memory and snapshot counters are at baseline

### Requirement: Cross product results
A cross product SHALL return every combination of a probe tuple and a build tuple, as native `CrossProduct` does: its build side is collected once into the execution's tables, as factorized tuples when its columns lie in several groups, and read back whole for every probe batch by each worker. A regular cross product over an empty build SHALL return no row; an optional one SHALL return each probe tuple once with its build columns null. An uncorrelated later part, an uncorrelated optional leg, an uncorrelated subquery and a disconnected pattern SHALL run through it.

#### Scenario: Disconnected pattern
- **WHEN** `MATCH (a:P), (o:O) RETURN a.id, o.id` and a filtered variant with an extension run with 1 and 3 workers
- **THEN** every pair is returned once, and an empty side returns no row

#### Scenario: Uncorrelated optional leg
- **WHEN** `MATCH (a:P) OPTIONAL MATCH (b:O) WHERE b.id = 1 RETURN a.id, b.id` runs, and the same query whose filter matches no `O`
- **THEN** every `a` is returned with `1`, and with null in the second

#### Scenario: Match after a keyless aggregate
- **WHEN** `MATCH (a:P) WITH COUNT(*) AS n MATCH (b:P) RETURN b.id, n` runs
- **THEN** every `b` is returned with the count of `a`

#### Scenario: Uncorrelated subquery
- **WHEN** `MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.id = 3 } RETURN a.id` runs, and the same query whose subquery matches nothing
- **THEN** every `a` is returned, and no row

### Requirement: UNION results
A union SHALL return every row of each single query in order, as native `UnionAllScan` does: each arm's rows are collected, its groups expanded, and a scan reads every arm's table; `UNION` SHALL return each distinct row once through a distinct over the columns. An arm SHALL supply each column at its position, whatever it repeats, and an internal ID column is nullable when it is in any arm.

#### Scenario: Union and union all
- **WHEN** `MATCH (a:P) RETURN a.g UNION ALL MATCH (b:P) RETURN b.g` and its `UNION` form run with 1 and 3 workers
- **THEN** the first returns every row of both arms and the second each group once

#### Scenario: Arms of different shapes
- **WHEN** a union of an extension, a scan returning one column twice, an empty arm, and an arm with its own order and limit runs
- **THEN** it returns every row of every arm

### Requirement: Table function call source
The `TABLE_FUNCTION_CALL` source SHALL emit the bound rows of a table function call with one worker, writing at most a chunk's capacity of rows per batch into worker-owned vectors, one output variable per vector slot. It SHALL write `BOOL`, `INT32`, `INT64`, `UINT64`, `STRING` and `STRING` list values.

#### Scenario: Rows over several batches
- **WHEN** `CALL table_info('Wide') RETURN count(*)` runs with three workers over a node table of 5000 properties
- **THEN** every property is returned once, across several batches
