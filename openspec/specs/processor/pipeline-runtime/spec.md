# pipeline-runtime Specification

## Purpose
Executes optimized read-only logical plans as physical operators grouped into sink-separated pipelines that run on parallel workers over source-owned morsels, with worker-local and shared state, result streaming, cancellation, early completion, and profiling. It also defines the resource, state-layout, and spill contract every physical operator follows.

## Requirements

### Requirement: Physical mapping of optimized plans
The physical mapper SHALL translate every operator of an optimized logical plan to physical operators rooted at a result collector sink, returning the same rows, values, nulls, and multiplicities as the logical operators. The explanation SHALL name the native Ladybug counterpart where one exists. Mapping SHALL be deterministic and allocate no native memory. A mapped plan SHALL be immutable and executable more than once.

#### Scenario: Root sink added
- **WHEN** an optimized plan whose root is not a sink is mapped
- **THEN** the physical plan's root is a result collector over the plan's output expressions

#### Scenario: Deterministic mapping
- **WHEN** the same optimized plan is mapped twice
- **THEN** both physical plans have identical operator IDs, operator kinds, pipeline structure, and rendered explanation

#### Scenario: Repeated execution
- **WHEN** one mapped plan is executed twice against the same snapshot
- **THEN** both executions produce equal results and neither observes state left by the other

### Requirement: Mapped operator coverage
Every processor operator that `support-matrix.json` lists as implemented or partial SHALL map and execute within its supported scope, including scans with pushed predicates and semi masks, primary-key scans, extends in every direction (a null bound node has no neighbours), recursive extends, count chains and direct relationship-table counts as iterative pipelines, ID-keyed hash joins, intersects, primary-key lookup joins, semi maskers, aggregates, distinct, order-by, top-k, and the result collector.

#### Scenario: Streaming operators execute
- **WHEN** plans of scans, extends, filters, projections, an ID-keyed inner hash join with a semi masker, grouped and ungrouped aggregates, distinct (also over a grouped aggregate), full sort, top-k (also over a grouped aggregate), and the result collector run against the benchmark fixture database
- **THEN** each returns the reference result, ordered plans under the order-by tie contract

#### Scenario: Primary-key scan mode
- **WHEN** a primary-key scan executes
- **THEN** it emits at most one row and reports whether the lookup used the native or the rebuilt index

#### Scenario: Lookup join executes
- **WHEN** a plan whose chosen join is a primary-key lookup join runs, including outer rows whose internal-ID key is null, names another table, lies past the committed row count, or names a deleted row
- **THEN** it returns the reference result, those outer rows produce no output, no primary-key index is probed whatever the index mode, and its counters show one lookup per flat outer row, resolving the internal ID directly to its offset

#### Scenario: Build sides finish before their probes
- **WHEN** a plan whose cycle closes through an intersection, a variable-length plan with build-to-probe SIP, and a plan with a path-property probe over a path-tracking recursive extend (graph-values fixture database) run
- **THEN** each returns the reference result; every per-key intersect build and every path-property node and relationship build finishes in its own pipeline before its probe reads its first row; the recursive extend runs in its own pipeline and a factorized-table scan feeds the hash-join probe

#### Scenario: Count chains execute
- **WHEN** a plan whose keyless `COUNT(*)` the optimizer rewrote to `COUNT_EXTEND_CHAIN` or `COUNT_ANTI_EDGE_CHAIN` runs over an in-memory graph with one and with three workers
- **THEN** it returns the count of the same query planned without the rewrite, a factorized-table scan reads the one count row, and no lease is left outstanding

#### Scenario: A direct relationship count executes
- **WHEN** a keyless `COUNT(*)` or relationship count of one hop, which the optimizer rewrote to `COUNT_REL_TABLE`, runs over an in-memory graph with deleted edges, multi-edges, self-loops and bound tables of several morsels, over an empty relationship table, and over the benchmark fixture database, with one and with four workers
- **THEN** it returns the count of the same query planned without the rewrite (zero for the empty table), the count reads CSR list lengths without decoding neighbours, and a factorized-table scan reads the one count row

### Requirement: Sink-separated pipelines
A pipeline SHALL consist of one source, zero or more streaming operators, and one sink, cut exactly at sinks; a sink's materialized output SHALL become the source of a dependent pipeline, with the dependency explicit in the physical plan. A pipeline SHALL start only after every pipeline it depends on finished: every worker combines its local sink state into the shared state, which is finalized exactly once before any dependent pipeline starts.

#### Scenario: Single pipeline
- **WHEN** a scan–extend–filter–projection plan is mapped
- **THEN** it forms one pipeline whose sink is the result collector

#### Scenario: Accumulate dependency
- **WHEN** a plan contains an accumulate below other operators and the accumulate pipeline runs with several workers
- **THEN** the accumulate ends a child pipeline, the parent pipeline's source scans the accumulated table and observes every row accumulated by every worker

#### Scenario: Finalize once
- **WHEN** a sink pipeline runs with several workers
- **THEN** the shared state's finalize runs exactly once, after every local combine

### Requirement: Distinct boundary kinds
The physical plan SHALL report generated-block, physical-operator, and pipeline boundaries separately. CSR extension SHALL always end a generated-block region, SHALL remain a visible physical operator, and SHALL NOT cut a pipeline. Each maximal run of adjacent filter and projection operators SHALL be reported as one replaceable expression-stage region.

#### Scenario: Extend splits expression regions
- **WHEN** a pipeline has filter, extend, filter, projection in that order
- **THEN** it reports two expression-stage regions separated by the extend operator, all in one pipeline

### Requirement: Blocking operators cut pipelines
An aggregate, distinct, order-by, or top-k SHALL end a child pipeline in its sink, and the parent pipeline's source SHALL be its result scan, depending on that child. By default a grouped aggregate maps to hash-aggregate operators, an ungrouped one to simple-aggregate operators, a distinct to a hash-aggregate sink without aggregates, an order-by with a limit to top-k and without to full-sort operators; another form MAY replace them only keeping this cut.

#### Scenario: Grouped and ungrouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*)` and `MATCH (p:Person) RETURN COUNT(*)` are mapped
- **THEN** the scan and the hash-aggregate sink (simple-aggregate sink for the second) form a child pipeline, and the root pipeline starts with the matching aggregate scan and depends on it

#### Scenario: Distinct pipelines
- **WHEN** `MATCH (p:Person) RETURN DISTINCT p.gender` and `MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 1 LIMIT 2` are mapped
- **THEN** the scan and a hash-aggregate sink keyed by the distinct keys without aggregates form a child pipeline the root pipeline's hash-aggregate scan depends on; for the second, the sink's explanation shows the cap 3 and the limit operator above the scan keeps skip 1 and limit 2

#### Scenario: Full-sort pipelines
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.firstName ORDER BY p.firstName` and `MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 3` are mapped
- **THEN** the scan and an order-by sink form a child pipeline, the root pipeline starts with the order-by scan, depends on it, and runs with one worker; for the second, a skip operator above the order-by scan keeps skip 3

#### Scenario: Top-k explanation
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*) AS c ORDER BY c DESC LIMIT 1` is mapped
- **THEN** the plan has a top-k sink and a top-k scan above the aggregate scan, and their explanation names the operators and shows the key `c`, its payloads, skip 0, and limit 1

### Requirement: Join and mask pipeline dependencies
A hash join's build pipeline SHALL be a dependency of the pipeline holding its probe, and a pipeline holding a semi-mask consumer SHALL depend on the pipeline holding its producer, in the direction of the plan's SIP dependency. Under `BUILD_DEPENDS_ON_PROBE` over an accumulate, the pipeline ending in the accumulate SHALL precede the build pipeline scanning it, and both SHALL precede the probe pipeline. A cyclic dependency SHALL fail at mapping as a planner invariant violation.

#### Scenario: Build pipelines before probes
- **WHEN** plans with one and with two stacked hash joins are mapped and run
- **THEN** each build side forms a child pipeline ending in the build sink that the probe pipeline lists as a dependency, and each build pipeline finishes and finalizes before the pipeline holding its probe starts

#### Scenario: Mask producer before consumer
- **WHEN** a build-to-probe SIP plan is mapped
- **THEN** the pipeline holding the targeted probe-side scan depends on the pipeline holding the semi masker, and the explanation shows that dependency

#### Scenario: Correlated optional leg order
- **WHEN** a correlated expressions-scan optional leg is mapped
- **THEN** the pipeline ending in the probe side's accumulate finishes first, the build pipeline starting at the expressions scan depends on it, and the probe pipeline starting at the accumulate's scan depends on both

### Requirement: Source-owned morsels and worker count
Sources SHALL hand out coarse morsels of the shapes in requirement "Morsel shapes and node-table splits", each source row in exactly one morsel except a heavy range's list-slice replicas (requirement "Hub lists split across workers"); a worker ends a morsel before taking another. A source reporting exact work SHALL run `min(threads, ceil(work / W))` workers, at least one, `W` being the rows per worker, a 128th of it after an operator that may expand; else `min(threads, source parallelism)`.

#### Scenario: Exact-once coverage
- **WHEN** a node scan over several node groups and a partial final group, over a table with fewer node groups than workers, and over several node tables runs with one, two, and many workers
- **THEN** every visible node offset is produced exactly once, few groups are split into aligned sub-group ranges, and every emitted internal ID carries its table ID

#### Scenario: Worker count follows the work
- **WHEN** a node scan of fewer than `W` rows and a node scan of eight full node groups run with four threads
- **THEN** the first runs one worker and the second four workers, although it has only eight morsels

#### Scenario: Counted sources
- **WHEN** a hash-aggregate scan or a one-chunk accumulated-table scan without the spread-rows flag starts
- **THEN** its work is the rows of its partitions, with the rows of its `DISTINCT` tables' partitions, or of its accumulated table, and the worker count follows that work

#### Scenario: Expanding pipeline
- **WHEN** a node scan of 250 rows feeds an extend and another node scan of 250 rows feeds no expanding operator, with four threads and `W` of 12,800 rows
- **THEN** the pipeline with the extend runs three workers and the other one worker

#### Scenario: Every node table split with more than one thread
- **WHEN** a node scan of eight full node groups is planned for four threads with the default setting that splits every node table, and a node scan of fewer node groups than threads is planned with the setting on and off
- **THEN** the first gets 32 aligned morsels, eight per thread, within node groups and covering the same rows, and the second gets the same morsels either way

#### Scenario: One thread keeps native's morsels
- **WHEN** a node scan of one partial node group of 100,000 rows is planned for one thread with the setting on and off, and for four threads with it on
- **THEN** one thread gets one morsel either way, and four threads get more than one

### Requirement: CSR expansion continuation
Extend SHALL emit neighbours of a bound-node batch across as many output batches as needed, SHALL resume inside an adjacency list longer than one output batch without dropping or duplicating an edge, and SHALL skip bound batches with no neighbours without emitting an empty batch. Steady-state extend SHALL allocate no heap object per bound node and at most a documented constant per output batch, equal for full and one-row batches.

#### Scenario: High-degree node
- **WHEN** a bound node's adjacency list is longer than the output batch capacity
- **THEN** its edges are emitted across consecutive batches, in adjacency order, each exactly once

#### Scenario: Both directions
- **WHEN** an extend in both directions runs over a node with incoming and outgoing edges
- **THEN** it emits every forward and every backward neighbour exactly once

#### Scenario: Low-degree expansion budget
- **WHEN** an allocation-budget test extends many warmed bound batches whose nodes have out-degree one
- **THEN** allocated heap bytes per bound node are zero and per batch stay within the documented constant

### Requirement: Extend flattens its bound group in place
A logical `Flatten` of an extend's bound group directly below it SHALL be fused into the extend's `ScanRelTable`: the extend exposes one bound position at a time without copying, restores the bound selection before pulling again, and counts exposed rows as `FLATTENED_ROWS`. A single-table, single-direction fused extend SHALL decode many bound nodes per storage batch and publish each as its flat position plus `ALL(start, count)` of its children, with no per-node decode, copy, or compaction.

#### Scenario: Physical plan shape
- **WHEN** `MATCH (a:N)-[e:R]->(b:N) RETURN a.id, e.w, b.id` is mapped
- **THEN** the physical plan has no `FLATTEN` operator directly below the `SCAN_REL_TABLE`, whose description says `flatBound`

#### Scenario: Null bound node
- **WHEN** an optional match null-extends a bound node
- **THEN** the fused extend yields no neighbours for it and the optional row is kept

#### Scenario: Serving order
- **WHEN** an unsorted bound batch with a duplicated node and a list longer than one batch is extended
- **THEN** nodes are served in node-offset order, the duplicate once per occurrence, and the long list once per batch in adjacency order

#### Scenario: Seeded graph equals the row-by-row reference
- **WHEN** a seeded graph with empty lists, hubs of 2,047, 2,048, 2,049 and 5,000 children, and nullable edge properties is queried for one hop, a filtered hop, a backward hop, two hops, grouped neighbours, an optional match, and a limit, and the LDBC regression fragments run
- **THEN** every result equals the reference computed edge by edge or by the reference interpreter

#### Scenario: Heap per bound node
- **WHEN** a one-hop extend runs warm over 3,100 and 131,080 bound nodes
- **THEN** the heap allocated per extra bound node stays within the extend, projection, reducer, and skip shell budgets and no native buffer is allocated per batch

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it, except data chunks retained by their prepared statement under "Statement-retained worker chunks", reset to a fresh chunk's logical state before reuse.

#### Scenario: Multi-worker equivalence
- **WHEN** a pipeline runs with one worker and with several workers
- **THEN** the results are equal as multisets

#### Scenario: Shared limit
- **WHEN** a limit runs on several workers
- **THEN** the total number of result rows equals the limit, or the input row count if that is smaller

#### Scenario: Reused state equals fresh state
- **WHEN** a prepared statement runs fresh and then reuses its retained chunks over executions with different parameter values
- **THEN** every reused execution returns the same results, errors, and error order as a fresh execution with the same values

### Requirement: Stage binding publication between morsels
A stage binding published while an execution runs SHALL reach a worker only through a happens-before edge read at most once per morsel, and the counts that feed it SHALL be worker-local primitives merged at most once per morsel or per bounded batch interval.

#### Scenario: Binding publication between morsels
- **WHEN** a compiled stage binding is published while 4 workers run its pipeline
- **THEN** each worker that claims a later morsel observes the binding before evaluating that morsel's first batch, and no worker observes it inside a morsel

#### Scenario: No per-batch synchronization
- **WHEN** an adaptive region runs many steady-state batches within one morsel
- **THEN** per-thread allocated bytes per batch stay within the steady-state budget, and the worker performs no shared-memory write per batch

### Requirement: Factorization preserved across streaming operators
Streaming operators SHALL preserve selections, multiplicity, factorization domains, and packed child slices of their input. Flatten SHALL expose one selected row of its group per output without copying vector data. Only the result collector and accumulate SHALL materialize rows: only the root collector and a union arm's collectors expand a cross product of groups into rows, counting each expanded row, and an accumulate stores factorized tuples unexpanded, counting no flattened row.

#### Scenario: Unflat neighbours stay factorized
- **WHEN** an extend output passes through a filter on the bound node's flat columns
- **THEN** the neighbour group stays unflat with its packed slices, and no vector data is copied

#### Scenario: Multiplicity in results
- **WHEN** a result collector receives a batch with multiplicity greater than one
- **THEN** the result contains each tuple that many times, and the expansion is counted

#### Scenario: Accumulate counts no flattened rows
- **WHEN** a plan whose accumulate holds payloads of a flat group and an unflat group is executed with profiling
- **THEN** the accumulate's profile counts its output rows and zero flattened rows

### Requirement: Selection refinement is undone before the next pull
The predicate filter and the node-label filter SHALL restore the selection of the unflat group they refine to the one their input published, in the input's selection form, before pulling the input again, so a batch an upstream flatten re-emits under several flat tuples is filtered against its full input selection for each tuple; the save and restore stay within `architecture/code-rules` "Steady-state allocation budget".

#### Scenario: Filter across a flattened sibling group
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture, whose live out-degrees are 6, 2, 1, 1 and 2
- **THEN** it returns `34`, and the same pattern with `WHERE a.id < b.id` returns `17` (the sum of d(d−1)/2)

#### Scenario: Re-emitted batch in every selection form
- **WHEN** a predicate filter or a node-label filter receives the same unflat batch three times under different flat tuples, with the batch's selection `ALL`, `INDEXED`, or `BITMASK`
- **THEN** each output selection equals the refinement of the full input selection for that tuple, in the input's form, and the input selection is intact before each pull

### Requirement: Projection items sharing a unique name are computed once
A projection SHALL compute each unique name of its items once, and every item with that unique name SHALL read the one result vector without a copy. This SHALL hold for repeated nodes, relationships, computed values, grouping keys, and `DISTINCT` items. An item whose unique name a group below the projection already holds SHALL be read from that group, not computed again.

#### Scenario: Repeated items
- **WHEN** `MATCH (a:Organisation) RETURN a AS x, a AS y`, `MATCH (p:Person) RETURN p.ID + 1 AS x, p.ID + 1 AS y`, `MATCH (p:Person) RETURN count(p.ID), count(p.ID)` and `MATCH (p:Person) RETURN p.gender AS a, p.gender AS b, count(*)` run in every execution mode with 1 and 4 workers
- **THEN** each returns equal values in the repeated columns, the values of the query with each item once

#### Scenario: Item already materialized below
- **WHEN** `UNWIND [10, 20, NULL, 5] AS x WITH x ORDER BY x + x SKIP 0 RETURN x + x AS y` runs, its order key `x + x` computed below a projection whose `WITH` dropped it
- **THEN** the projection reads the order key's column, and the rows are 10, 20, 40 and null in that order

### Requirement: Read-only snapshot execution
Execution SHALL acquire one read-only snapshot over clean committed files before any task starts and thread it through every scan and lookup. For the native Ladybug provider, acquisition SHALL validate the checkpoint fingerprint once per execution, refusing a changed database, then refuse pending WAL or shadow artifacts. A data-file change while a query runs SHALL NOT fail it; the next acquisition refuses. Write transactions and commit SHALL remain placeholders.

#### Scenario: Pending WAL refused
- **WHEN** execution is requested on a database directory that has a pending WAL artifact
- **THEN** it fails with the stable pending-WAL diagnostic before any worker runs, and no file is modified

#### Scenario: Write transaction requested
- **WHEN** a write transaction or a commit is requested
- **THEN** it fails with the stable write-transaction placeholder diagnostic

#### Scenario: Change between queries
- **WHEN** the data file is rewritten after one query ended, with no WAL, frozen WAL, or shadow file left or with a WAL file present, and a second query is executed
- **THEN** the second query fails with `LBJ-storage-database-changed` before any worker runs, and the database is stale

#### Scenario: One validation per execution
- **WHEN** a query on an unchanged database publishes N result batches and then ends, with one worker or with several
- **THEN** its profile reports one fingerprint validation, counted under the root collector, and neither batch publication nor end-of-stream validates again

#### Scenario: Change while a query streams
- **WHEN** the data file is rewritten in place while a query's root pipeline is running, or after the consumer took the first batch of a multi-batch stream
- **THEN** that query delivers its remaining batches and ends successfully, page pins and leases return to their baselines, and the next snapshot acquisition fails with `LBJ-storage-database-changed` and marks the database stale

### Requirement: Exclusive reads hold a shared lock while queries run
Under `exclusiveReads`, a query's snapshot acquisition SHALL take or join the database's shared record lock on the data file before validating the fingerprint, and the last query to end SHALL release it. Acquisitions outside a query, such as open and statistics collection, SHALL NOT take it. When the lock cannot be taken, the query SHALL run without it and the fallback SHALL be counted.

#### Scenario: Same rows
- **WHEN** a query runs on a database opened with `exclusiveReads`
- **THEN** its rows equal those of the same query without the option, its profile counts one fingerprint validation, and no lock remains once it ended

#### Scenario: A writer holds its lock
- **WHEN** another process holds a write lock on the data file and a query starts under `exclusiveReads`
- **THEN** the query runs without the lock and the fallback is counted; the same holds on a filesystem without record locks

### Requirement: First error and cancellation
The first of a worker failure, a cancellation request, or the query deadline recorded SHALL be the execution's error; a later failure from a worker, the coordinator, or cleanup MUST NOT replace it. It SHALL cancel siblings and join every worker within a finite timeout; a join timeout is attached as a suppressed cause, never the error. No batch SHALL be delivered after it, no non-root partial result used. Workers SHALL observe cancellation at least once per batch and per morsel.

#### Scenario: Worker failure
- **WHEN** one worker raises an evaluation error while others are scanning, and the execution is cancelled afterwards
- **THEN** the execution fails with that error and the failing operator's ID, and every worker stops

#### Scenario: Cancellation
- **WHEN** a running multi-worker execution is cancelled, and afterwards one of its workers raises an unrelated evaluation or storage error
- **THEN** it fails with `LBJ-processor-execution-cancelled` within the configured timeout, with any number of workers and on both the streamed and the non-streamed path

#### Scenario: Join timeout
- **WHEN** the workers do not all stop within one join timeout after cancellation
- **THEN** the execution fails with its first error (the cancellation or a failure recorded before it) instead of waiting indefinitely, carrying the deterministic execution-timeout diagnostic naming the pipeline as a suppressed cause, and the worker is abandoned without an interrupt

#### Scenario: Cancelled multi-pipeline execution never finalizes
- **WHEN** an execution with a child pipeline is cancelled while that pipeline's workers stop without recording an error
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later pipeline starts, and no result batch is delivered

#### Scenario: Failure discards untaken batches
- **WHEN** a worker fails while published batches are still untaken in the hand-off
- **THEN** none of those batches is delivered, each is released at once and exactly once, the result's region keeps at most the batch window (the hand-off capacity, a full and a filling batch per worker, and the taken batch) plus, per open epoch, the retention cap and one batch, and every result byte returns once the stream and the last taken batch close

### Requirement: Cancellation diagnostics
A requested cancellation SHALL name the pipeline running when it was requested; an operator that observes and reports it SHALL replace the request, so the error names that operator and its pipeline and keeps `LBJ-processor-execution-cancelled`. When the scheduler rejects a worker or resumed segment because it is closing (never submitted, queued then cancelled, or parked and resumed), the execution SHALL fail with `LBJ-processor-execution-cancelled`, never `LBJ-processor-execution-failed`.

#### Scenario: Observing operator named
- **WHEN** an execution is cancelled while a sink is combining, and the sink observes the cancellation
- **THEN** the execution fails with `LBJ-processor-execution-cancelled` and names that sink's operator ID and pipeline

#### Scenario: Scheduler closes between two worker submissions
- **WHEN** an execution with two workers on a one-thread scheduler has submitted its first worker, and the scheduler closes before the second worker is submitted
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Scheduler closes with a queued worker
- **WHEN** the scheduler closes while a worker of a running execution is queued and not yet started
- **THEN** the queued worker never runs and the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Streamed root pipeline rejected at start
- **WHEN** the scheduler closes before a streamed root pipeline submits its workers
- **THEN** reading the stream fails with `LBJ-processor-execution-cancelled` and every worker state is closed

### Requirement: Cooperative cancellation without thread interrupts
Cancellation, query timeouts, join timeouts, and scheduler shutdown at database close SHALL stop workers only through the cancellation flag; no path MAY interrupt a worker thread; a worker not stopped within the join timeout is abandoned until it next observes the flag. An interrupted query caller SHALL see the cancellation diagnostic or normal completion, never a storage-format or internal-state diagnostic, and keep its interrupt status set.

#### Scenario: Join timeout leaves the database usable
- **WHEN** a query times out with a worker that is still reading pages after the join timeout
- **THEN** the query fails with `LBJ-processor-execution-timeout`, the abandoned worker is never interrupted, and the next query on the same database returns correct results

#### Scenario: Database close with running workers
- **WHEN** a database is closed while a cancelled query still has workers reading pages
- **THEN** no worker thread is interrupted, the workers stop after observing cancellation, and close releases the file handle once

#### Scenario: Caller interrupted during shared-state construction
- **WHEN** a query caller is interrupted while it builds shared operator state that reads pages
- **THEN** the query fails with `LBJ-processor-execution-cancelled` or completes, and the caller's interrupt status is set when the call returns

### Requirement: Early completion
When a limit has passed its last row or a capped distinct has reached its cap, the pipeline SHALL complete for every worker: each SHALL stop pulling input below that operator at its next batch or morsel, finish the batch in progress, and end normally, while operators above still drain rows received. It MUST NOT record an error, raise the cancellation flag, or end governor waits; a completed non-root pipeline SHALL combine and finalize once, a completed root one publish end-of-stream.

#### Scenario: Other workers stop early
- **WHEN** `LIMIT 1` sits over a filter that rejects every row but the first one of a scan over many morsels, with 4 workers
- **THEN** the result has 1 row, the scan claims fewer morsels than the table has, and every worker ends without error

#### Scenario: Operators above the limit drain
- **WHEN** a limit's last batch feeds an operator above it that turns one input batch into several output batches, or a pipeline holds two limits and only the lower one is satisfied
- **THEN** every output row of that last batch reaches the sink and the total equals the result without early completion; operators between two limits keep draining while operators below the lower limit stop

#### Scenario: Existence aggregate finalizes
- **WHEN** an existence check reads `LIMIT 1` below an ungrouped aggregate, and a match exists, with 1 and 4 workers
- **THEN** the aggregate finalizes once, dependent pipelines start, the query returns `true`, and it fails with no diagnostic

#### Scenario: Streamed limit ends its stream
- **WHEN** a root pipeline with `LIMIT 10` streams with 4 workers over many morsels
- **THEN** the stream delivers exactly 10 rows, end-of-stream follows the last validated batch, and the stream ends normally

#### Scenario: Cancellation after completion
- **WHEN** an execution is cancelled, fails, or times out after a limit completed its pipeline but before production ended
- **THEN** that cancellation, failure, or timeout is the execution's error

#### Scenario: Iterative pipeline completes early
- **WHEN** an iterative test operator with a result limit of 5 reaches it during its third level
- **THEN** no further source run, level, or morsel starts, its shared state is finalized once, the dependent pipeline sees the results recorded before completion, and the profile reports one early completion and no error

### Requirement: Root results stream in batches
The root result collector SHALL publish result batches through a bounded hand-off while the root pipeline runs; its dependency pipelines SHALL still finish and finalize first. A batch SHALL hold at most a fixed maximum of rows and own its buffers, including string offsets starting at zero and string bytes. A worker with a full batch while the hand-off is full SHALL park after it, keeping operator state and occupying no scheduler thread, and resume when the consumer takes a batch.

#### Scenario: First batch before the last row
- **WHEN** a single-pipeline scan over many node groups runs with one worker and the consumer takes the first batch
- **THEN** the first batch is available while the scan has not yet produced its last morsel

#### Scenario: Build side completes first
- **WHEN** a hash-join plan streams its result
- **THEN** no result batch is published before the build pipeline finished and finalized

#### Scenario: Batches concatenate to the result
- **WHEN** a plan with a `STRING` column streams its result in several batches with one worker
- **THEN** the batches, concatenated in hand-off order, equal the rows the plan returns, in the same order, and each batch's first string offset is zero and its string bytes hold only its own rows

#### Scenario: Slow consumer bounds memory
- **WHEN** a query whose result is many times larger than the hand-off capacity streams to a consumer that takes one batch and then pauses
- **THEN** the open result batches stay at most the hand-off capacity plus one batch per worker plus the taken one, the region's member bytes stay at most those plus, per open epoch, the retention cap and one batch, the holder reserves at most twice the member bytes plus one chunk per open epoch, nothing more is reserved until the consumer resumes, and every result byte returns once the stream and its last batch close

#### Scenario: Parked workers free scheduler threads
- **WHEN** a streaming query's workers are parked on a full hand-off, and a second query runs on the same database
- **THEN** the second query completes without waiting for the first query's consumer

#### Scenario: Resume preserves the stream
- **WHEN** a high-degree extend parks in the middle of an adjacency list and later resumes
- **THEN** every edge is emitted exactly once, in adjacency order

### Requirement: Stream waits and failures
Every stream wait SHALL be bounded: a consumer waits at most until the query deadline, which runs from execution start until the root pipeline published its last batch; production past it fails the next request with `LBJ-processor-execution-timeout`. A failure, cancellation, or timeout after batches were taken SHALL end the stream: the next request fails with the first failure's diagnostic, untaken batches are released undelivered, and taken batches stay valid until closed.

#### Scenario: Consumer pause past the deadline
- **WHEN** a consumer takes one batch and then waits longer than the query timeout before requesting the next one, while production is unfinished
- **THEN** the next request fails with `LBJ-processor-execution-timeout`, every untaken batch is released at once and exactly once, and every result byte returns once the stream and the taken batch close

#### Scenario: Finished production has no deadline
- **WHEN** production finished and every remaining batch is in the hand-off, and the consumer waits longer than the query timeout before taking them
- **THEN** the consumer takes every remaining batch and then the end of the stream

#### Scenario: Evaluation error mid-stream
- **WHEN** an evaluation error happens after the consumer took the first batch
- **THEN** the next batch request fails with that error's stable diagnostic and failing operator, the first batch stays readable, and later requests fail the same way

#### Scenario: Cancellation while waiting
- **WHEN** a consumer waits for a batch and another thread cancels the execution
- **THEN** the wait ends with the stable cancellation diagnostic within the join timeout

### Requirement: Closing a stream and releasing execution resources
Closing a stream early SHALL cancel the execution, release untaken batches at once, and wait for production to stop within the join timeout; a close that times out fails the close call with `LBJ-processor-execution-timeout` while the execution's error stays the cancellation. The snapshot, query scope, query governor, shared states, and connection execution slot SHALL be released exactly once as soon as production ends, without waiting for the consumer. Taken batches stay valid until closed.

#### Scenario: Close after one batch
- **WHEN** a consumer takes one batch of a multi-batch stream and closes the stream
- **THEN** the close returns after every worker stopped, the query's native bytes, page pins, and leases return to their baselines, only the taken batch's slices stay open in the result's region, the taken batch stays readable, and every result byte returns once it closes

#### Scenario: Close with parked workers
- **WHEN** a stream whose workers are all parked is closed
- **THEN** the close returns without waiting for the query deadline, and the query scope reports no leak

#### Scenario: Connection reusable before the stream is drained
- **WHEN** production of a stream finished while untaken batches remain in the hand-off
- **THEN** the query's `EXECUTION` holder is gone, the snapshot is released, and the same connection can execute another query

#### Scenario: Database close with a parked stream
- **WHEN** a database is closed while one of its streams has parked workers and untaken batches
- **THEN** the stream's production is cancelled and its execution resources are released without waiting for the consumer, and the stream's next batch request fails with the stable cancellation diagnostic

### Requirement: Bounded result-set reuse
Each worker SHALL create one governor-admitted bounded set of result sets and vectors for its pipeline at start, reuse it for every batch, and release it at end. A pipeline needing result states of several shapes MAY draw them from a common/vector-layout "Reusable bounded buffer pools" pool without a per-batch lock. The root collector SHALL allocate native buffers only when a worker starts a new result batch, at most one set of column buffers per batch, sized from that worker's previous batch.

#### Scenario: One result set per worker and pipeline
- **WHEN** a pipeline runs to completion on several workers over many batches
- **THEN** each worker creates its result sets, chunks, and vectors once, before its first batch, reuses them for every batch, and closes them exactly once when it ends
- **AND** after warm-up, once each chunk state's two reusable selection scratches have their buffers, the worker makes no further result-set allocation between batches

#### Scenario: Steady-state streaming allocation
- **WHEN** a fixed-width result of many result batches streams with one worker
- **THEN** the native allocations equal the number of result batches times the buffers per batch, per-thread heap bytes per pipeline batch stay within the documented shell constant, and only a growing string column grows geometrically between them

### Requirement: Per-execution allocation and setup
After warm-up, one prepared-statement execution SHALL allocate heap and create memory owners only within documented per-operator constants, independent of batch capacity and scratch sizes; scratch grows to the largest batch served. Setup heap, owners, and thread hand-offs SHALL be bounded by plan size and worker count plus a small part per morsel claimed, never growing with pages or rows within a morsel; data-sized state stays in memory-manager-accounted buffers.

#### Scenario: Short query allocation
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows, and a warm prepared grouped aggregate over a few groups, many times each
- **THEN** heap bytes and memory owners per execution stay within the documented per-operator constants times the operator count, with owners counted as segment scopes in the owner lifetime mode and as owner allocations in the execution-region mode

#### Scenario: One segment scope per region execution
- **WHEN** the same allocation-budget queries run in the execution-region mode
- **THEN** the segment scopes created per execution are one plus the owners excluded from the region

#### Scenario: Scratch follows the rows served
- **WHEN** a relationship scan serves batches of at most a few rows
- **THEN** its scratch arrays stay within the size of the largest batch served, not the batch capacity

#### Scenario: Same lookup at two scales
- **WHEN** the same one-row query, which claims the same number of morsels at both scales, runs warm over a database and over one ten times larger, and a scan query reads ten times more rows with the same plan
- **THEN** the lookup's memory owners per execution are equal, and the scan's grow by no more than the morsels it claims

#### Scenario: Setup growth reported
- **WHEN** the benchmark runner runs the same query file at two scales
- **THEN** its result reports, per query and fork, the heap allocated, memory owners created, context switches, and source morsels claimed per execution, and the ratio of each between the scales beside the ratio of morsels claimed

### Requirement: Statement-retained worker chunks
After a normal end, chunks obtained through the statement's retained-chunk cache MAY stay with the prepared statement, keyed by pipeline, worker, operator, ordinal, capacity, and layouts; a later execution SHALL take one exclusively and reset it to a fresh chunk's state. Failures, cancellations, replans, and worker-count or binding changes SHALL close them, as SHALL a set holding a buffer not reserved under the cache. A retained chunk SHALL hold no pin, snapshot, transaction, or result lease.

#### Scenario: Second execution allocates fewer owners
- **WHEN** a prepared one-row lookup runs warm twice with the same plan and one worker
- **THEN** the second execution creates fewer memory owners than the first, and returns the same rows

#### Scenario: Failure discards
- **WHEN** an execution of a prepared statement is cancelled mid-pipeline and the statement runs again
- **THEN** the next execution allocates fresh chunks and returns the same result as a fresh statement

#### Scenario: Growth and mixed sets are not retained
- **WHEN** a retained chunk's string vector grows during an execution, or a worker's result-set chunk holds a vector that an operator without retention installed under the execution's governor
- **THEN** the chunk or set is closed at the end of that execution, and that worker allocates its chunks per execution from then on, as without retention

### Requirement: Iterative pipelines
An iterative operator, such as a recursive extend or a count chain, SHALL form a pipeline of its own as source and sink, fed only by pipelines it depends on and writing to a shared state a dependent pipeline reads; a plan putting it in the root pipeline or beside other operators SHALL be rejected at plan build. Its coordinating caller thread SHALL drive it, running small levels inline and large ones as awaited scheduler jobs; no job waits for another job.

#### Scenario: Iterative operator in a dependency pipeline
- **WHEN** a plan has an iterative test operator whose results a dependent pipeline scans
- **THEN** the iterative pipeline runs and finalizes before the dependent pipeline starts, and the dependent pipeline sees every result row

#### Scenario: Misplaced iterative operator
- **WHEN** a plan puts an iterative operator in the root pipeline, or under a filter in the same pipeline
- **THEN** building the plan fails with a deterministic error that names the operator, before any shared state is created

#### Scenario: Driver thread
- **WHEN** an iterative pipeline runs with sparse and dense levels
- **THEN** every level-end step runs on the coordinating thread, sparse levels run there too, and only dense-level jobs run on scheduler threads

#### Scenario: Driving from a scheduler thread
- **WHEN** test code starts an iterative pipeline from a scheduler worker thread
- **THEN** it fails with a deterministic error before any level runs, and no job is submitted

#### Scenario: Saturated pool
- **WHEN** a scheduler with two threads runs sixteen concurrent queries, each with an iterative pipeline whose levels are dense, together with ordinary multi-worker pipelines
- **THEN** every query finishes within the test's bound with results equal to a single-query run, and the scheduler's queue is empty afterwards

### Requirement: Bounded level waits and iterative cancellation
Each coordinator wait for a dispatched level SHALL be bounded by the query deadline while running (failing with the execution-timeout diagnostic naming the pipeline) and by one join timeout after cancellation (attaching that diagnostic to the first error as suppressed cause). An iterative pipeline SHALL observe cancellation before each level and source run, once per morsel, and once per neighbour batch; after the first error no level starts, jobs are joined, and every lease is released.

#### Scenario: Stuck level job
- **WHEN** a level job ignores cancellation beyond the join timeout
- **THEN** the execution fails with its first error carrying the execution-timeout diagnostic as a suppressed cause, the job is abandoned without an interrupt, and no further level starts

#### Scenario: Cancellation mid-iteration
- **WHEN** a query is cancelled while its iterative pipeline is in the middle of a dense level, or after the first source of an operator that runs one search per source
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later level or source run starts, and the query scope reports no leaked lease

### Requirement: Iterative pipeline profile counters
The execution profile SHALL report, per iterative operator, source runs and levels, frontier entries per level, edges scanned, rows before and after the edge step, switches to dense frontiers, and levels run inline and dispatched, counted in worker-local primitives merged at level end, following "Operator resource contract".

#### Scenario: Profile of a two-level run
- **WHEN** a profiled iterative test operator runs one source for two levels, with one inline and one dispatched level
- **THEN** the profile reports one source run, two levels with their entry counts, the edges scanned, one inline and one dispatched level

### Requirement: Scheduler and inline dependency pipelines
The engine SHALL have one scheduler, a `ThreadPoolExecutor` with one shared queue and a fixed number of named daemon threads, no compensation threads. A dependency pipeline resolved to one worker SHALL run on the coordinating thread without submission, with a job's worker context, credit, profile, cancellation checks, and deadline; the streamed root, iterative pipelines, and pipelines coordinated from a scheduler thread keep the scheduler path.

#### Scenario: Blocked threads
- **WHEN** every worker thread of a three-thread scheduler is blocked and more jobs are queued
- **THEN** no further thread starts, the queued jobs run in submission order once threads free up, and closing the scheduler cancels jobs still queued on the closing thread

#### Scenario: Hash-join build with one worker
- **WHEN** a query's hash-join build pipeline resolves to one worker
- **THEN** the build runs on the coordinating thread, no job is queued for it, and the query's result equals a run with the build on a scheduler thread

#### Scenario: Cancellation during an inline run
- **WHEN** an execution is cancelled while its coordinator runs a dependency pipeline inline
- **THEN** the run stops between batches and the execution fails with `LBJ-processor-execution-cancelled`, with every credit and lease released

#### Scenario: Deadline passed before start
- **WHEN** an inline worker starts after its query deadline passed
- **THEN** its first cancellation check records the deadline failure

### Requirement: Task re-executes a pipeline per join pass
A task whose join probe drives passes SHALL run its workers once per pass, with fresh source shared state, local states, result sets, and worker scopes, and the same sink and non-source shared states. Worker `w` of pass `k` SHALL publish to its sink as worker `k x maxThreads + w`, every sink's shared state SHALL size its worker slots for all passes, and shared states SHALL be finalized once, after the last pass.

#### Scenario: Sink sees every pass
- **WHEN** a pipeline runs three passes with two workers
- **THEN** its sink's shared state receives six worker publications and is finalized once

### Requirement: Vector capacity per pipeline
A pipeline with an extend (`SCAN_REL_TABLE`) or point lookup (`QUERY_PRIMARY_KEY_LOOKUP`, `INDEX_LOOKUP`) and no predicate-owning extend SHALL use the smaller of the reduced capacity (default 1,024 rows) and the execution capacity; others use the execution capacity. The choice SHALL be a plan fact made at mapping, shown in `EXPLAIN` as `capacity=<n>`. A source SHALL copy a range longer than its pipeline's chunk in several batches; no operator SHALL assume its input's capacity equals its own.

#### Scenario: Extend pipelines use 1,024 rows
- **WHEN** a plan with an extend pipeline and a scan-only pipeline runs at the default execution capacity of 2,048
- **THEN** the extend pipeline's `EXPLAIN` line shows `capacity=1024`, the scan-only pipeline's line shows none, and the results equal those of a fixed capacity

#### Scenario: Predicate-owning extends keep the execution capacity
- **WHEN** an extend owns a predicate over a relationship property
- **THEN** its pipeline uses the execution vector capacity

#### Scenario: Mixed capacities
- **WHEN** the test suites run at an execution capacity of 4,096, so that extend and lookup pipelines run at 1,024 next to pipelines at 4,096
- **THEN** every result equals the result at a fixed capacity

### Requirement: Shared state ends with its last reader
A finalized shared state SHALL be closed once the last pipeline reading it has finished (its own, those of operators declaring they read it, and those of a semi masker's targets), not at query end; states the root pipeline reads close when production ends. Each SHALL be closed exactly once on every path, and reading a closed state SHALL fail deterministically. Closing returns the bytes of owners with their own arenas at once; execution-region members stay reserved until the execution ends.

#### Scenario: Join table released after its probe
- **WHEN** a query under an owner-mode governor joins through a hash join whose probe pipeline ends in an aggregate that the root pipeline scans
- **THEN** the root pipeline's memory high-water stays below the join table's bytes, and the results are those of the query

#### Scenario: Close once on every path
- **WHEN** queries with chained sink pipelines fail inside the build, probe, and root pipelines
- **THEN** each fails with its own error, every shared state is closed exactly once, and the query scope reports no leak

### Requirement: Execution memory sizing and layout
Execution SHALL size reservations, pinned state, and grants only from existing bytes and plan facts (batch capacity, worker count), never from planner estimates, so a query whose actual state fits SHALL NOT fail because its plan estimated more. A semi mask SHALL hold its offsets in governed off-heap memory of the creating execution, published without copy by a one-worker masker, closed once by the creator: a sorted list of at most 1,024 offsets and at most one eighth of the bitmap's bytes while it fits, and the bitmap words over the whole domain once it does not or when the bitmap is below 4 KiB. An execution region SHALL zero each member slice at hand-out, not each region chunk.

#### Scenario: Overestimated plans
- **WHEN** plans of an aggregate and of a join feeding an aggregate are made with statistics that overestimate every table and every distinct count ten thousand times, and run under a query limit the estimates would not fit and the actual state does
- **THEN** each query completes with the rows of its truthfully planned run

#### Scenario: Semi mask
- **WHEN** a semi mask is built over a node table of ten million offsets
- **THEN** its list or words are in a governed off-heap segment, the heap allocated by the building thread stays within a few hundred bytes, and closing the mask returns its governor bytes

#### Scenario: A small semi mask zeroes no bitmap
- **WHEN** a semi mask over a domain of 2^20 offsets marks up to 1,024 offsets, then one more
- **THEN** it holds 8 KiB of offsets until the 1,025th mark, then the bitmap words alone, and every read (point, range, count, next masked offset, union with either form) equals that of a bitmap holding the same offsets

#### Scenario: Reused region memory
- **WHEN** a region's members are written, the region closes, and a later region allocates members from the same allocator
- **THEN** every byte of every new member reads as zero

### Requirement: Execution profile
Execution SHALL report per operator wall time, morsels, batches, output, selected, and flattened rows, expansions, bytes read, decompressed, and copied, index mode, SIMD and scalar rows, cancellation checks, early completions and stops; per pipeline wall time, CPU time of all worker run segments, memory high-water, and summed counters, merged from worker-local counters by production end. Operator times SHALL be recorded only when the profile is requested or the JFR operator-morsel event is on.

#### Scenario: Counters match work
- **WHEN** a scan–extend–result plan executes on the benchmark fixture database
- **THEN** the scan's output rows equal the visible node count, the extend's expansions equal the edges traversed, and the result's rows equal the result row count

#### Scenario: Profile independent of worker count
- **WHEN** the same plan runs with one worker and with several workers
- **THEN** row, expansion, and morsel totals are equal

#### Scenario: Resumed worker CPU time
- **WHEN** a streaming query's worker parks and resumes several times with one worker
- **THEN** the root pipeline's CPU time is the sum of the CPU time of every run segment, on whichever thread it ran, and its row and batch counters equal those of the same query read without pauses

#### Scenario: Profiled and unprofiled execution
- **WHEN** a query runs read to its end once with its profile requested and once without a profile request and without JFR
- **THEN** with the profile every operator that produced a batch has a positive time; without it every operator's time is zero, and its output-row and batch metrics equal the profiled run's

### Requirement: Operator resource contract
Every physical operator SHALL lease its data-sized state from the `EXECUTION` pool through the query governor (`common/memory` "Memory accounting by pool") and keep live Java objects independent of rows, groups, and edges; release every state, page pin, and non-result lease exactly once on success, failure, cancellation, and timeout; report its counters in the execution profile; and give, in generated form, the results of its interpreted form.

#### Scenario: Memory limit without a spill directory
- **WHEN** an operator's reservation is denied by the governor and no spill directory is configured
- **THEN** the query fails with `LBJ-processor-memory-limit`, and native bytes, owners, leases, and pins return to their baselines

#### Scenario: Heap independent of data size
- **WHEN** the same operator shape runs over inputs that differ a hundredfold in rows, groups, or edges
- **THEN** its live heap objects differ only by the change in chunk count

#### Scenario: Cleanup on every path
- **WHEN** an execution with several workers succeeds, fails midway, is cancelled, or times out
- **THEN** every worker-local state, sink state, page pin, and non-result lease is released exactly once, the snapshot is released, governor and scope balances return to their pre-execution baselines except for the result holder, and the query scope reports no leak

#### Scenario: Result outlives execution
- **WHEN** a consumer took batches of an execution that then ended and released its query scope
- **THEN** every taken batch stays readable until it is closed, its buffers are released then, and the bytes of released or discarded result batches return when their result-stream region epoch closes, at the latest when the stream and its last batch close

#### Scenario: Steady-state allocation
- **WHEN** an operator processes many same-shape batches after warm-up
- **THEN** it stays within `architecture/code-rules` "Steady-state allocation budget", allocates no Java object per row and no native buffer or heap array per batch beyond the root collector's result batches, and the governor records allocations only at geometric growth of its chunks, directories, and string stores

#### Scenario: Counters match work
- **WHEN** an operator runs with profiling
- **THEN** every counter its capability lists equals the work done, and the row, entry, and pass totals are equal with one and with several workers

#### Scenario: Generated equals interpreted
- **WHEN** an operator runs generated and interpreted over the same seeded batches, including nulls, NaNs, signed zeros, interval spellings, and offset windows
- **THEN** values, validity, selection, operator state bytes after every batch, errors, and error order are identical
- **AND** a shape the generator does not cover, such as a nested key schema, runs interpreted with a recorded reason

### Requirement: Arrow-shaped operator state
Stored key, hash, payload, and state columns of hash tables, aggregates, and sorts SHALL use the Arrow-compatible execution layout, so a partition or run can be wrapped as Arrow vectors or written as Arrow record batches without conversion; variable-width values SHALL live in byte storage owned by the same partition or run.

#### Scenario: State columns read as Arrow
- **WHEN** a built partition's or run's columns are wrapped as Arrow vectors without copying
- **THEN** the vectors hold the stored keys, payloads, and partial states exactly

### Requirement: Operator spill contract
With a spill directory, every spillable operator (aggregates, distinct, hash-join build, full sort, and an accumulate other than the root collector or a union arm) SHALL spill its sealed state under its grant instead of failing, writing runs as `common/spill` specifies, and SHALL fail with `LBJ-processor-memory-limit` only when the memory its merge or its readers need does not fit. Each run SHALL be dropped exactly once on every path; grant and seal checks SHALL stay off the per-batch path.

#### Scenario: Failure while spilling
- **WHEN** the spill directory fills during a run write
- **THEN** the run stays in memory, the query fails with `LBJ-processor-spill-failed`, and native bytes, spill bytes, and files return to their baselines

#### Scenario: Cancellation during read-back
- **WHEN** a query is cancelled while an operator reads spilled runs back
- **THEN** it fails with the cancellation diagnostic, and native bytes, spill bytes, and files return to their baselines

#### Scenario: Spill counters
- **WHEN** a spillable operator spills under a small limit with profiling
- **THEN** its profile reports nonzero spilled bytes and runs, runs spilled by another thread, and read-back bytes, and one JFR spill event records each run with its operator, bytes, rows, owner flag, and duration

#### Scenario: Steady-state batches with a consumer
- **WHEN** a warmed spillable consumer below its grant checks its grant and any seal request at many same-shape batch boundaries
- **THEN** the checks use a constant number of field reads, allocate no heap bytes, and make no memory-manager call or planner recomputation

### Requirement: Retained result-chunk vectors
Every operator that installs output vectors into a worker's result chunks SHALL take them from the prepared statement's retained chunk when one holds vectors of the same layouts in those slots, and SHALL otherwise reserve new ones under the retained chunk's governor, so that a warm prepared statement keeps its workers' sets across executions instead of allocating them per execution.

#### Scenario: Source operators keep their sets
- **WHEN** prepared queries whose result pipelines start at a node scan with a hash-join probe, a simple aggregate scan, a hash aggregate scan, an order-by scan and an accumulated-table scan each run six times with changing parameters
- **THEN** every execution returns what a fresh statement returns, and no worker set of any of them is refused for holding execution memory

### Requirement: Worker-local copy counts for tuple readers
An operator that copies one tuple per call, the flat-key hash-join probe and the factorized table scan's tuple reader, SHALL count its copied bytes in worker-local primitives and record them to the shared copy counters in sums of at least 1 MiB and when its state closes, so an execution's copied bytes by reason cover every byte its operators copied.

#### Scenario: Flat probe copies recorded at close
- **WHEN** a flat-key probe emits 2,510 duplicate matches with payloads, with one and four workers and both table variants
- **THEN** the result-copy bytes the execution records are at least the probe's copied bytes and are equal in every run

### Requirement: Adaptive conjunct order filter
An adaptive filter SHALL return the rows of its filters applied in any order. Each worker SHALL run flat-result conjuncts first, then order up to six unflat conjuncts refining one chunk from sampled batches: each conjunct timed alone on the full input, the rows of every pass pattern counted, and the order of least expected time taken by an exact program over conjunct subsets, so correlated conjuncts follow joint pass rates. Once ordered, sampling SHALL be sparse, with no allocation per batch.

#### Scenario: A selective conjunct applied last runs first
- **WHEN** four stacked cross-group comparisons, the most selective applied last by the default plan, run at one worker with the rule enabled
- **THEN** the filter evaluates fewer than eight tenths of the conjunct rows of the default plan's filters, and returns the same rows

#### Scenario: No allocation per batch
- **WHEN** the adaptive filter runs warmed over two graphs of the same shape that differ only in size
- **THEN** the worker heap allocated per extra input batch of the filter stays within a few objects

### Requirement: Accumulated tables seal whole tuples
When the execution spills, each accumulate worker SHALL append to an open factorized table of bit-packed buffers in a spillable scope of its own, registered as a spillable consumer. A seal SHALL turn the open table into a run of whole stored tuples with their lists and start a new table; a seal between two blocks of one tuple's repeated rows SHALL append that tuple's lists again to the new table. A spilled run SHALL be one Arrow IPC stream of its tuple buffer and one per non-empty list buffer.

#### Scenario: Spilled accumulates return the same rows
- **WHEN** queries whose accumulated tables exceed a small query limit (an optional match's outer table read one tuple per batch or flat, and a cross product's build) run with a spill directory, with one and with three workers
- **THEN** an accumulate spills runs, runs are read back, the rows equal those of the same queries without spilling, and no spill file is left

### Requirement: Accumulated runs stay spillable until the accumulate closes
The finalized table SHALL be every worker's runs in worker order and, within a worker, in append order. When the accumulate's pipeline or one of its join passes ends, its runs SHALL move to one archive consumer, so they stay spillable while later pipelines run, and SHALL be dropped, with any read-back copy, when the accumulate's shared state closes.

#### Scenario: Cancellation while accumulates spill
- **WHEN** a query whose accumulate spills is cancelled at several delays
- **THEN** it completes or fails with the cancellation diagnostic, and no spill file is left

### Requirement: Readers share accumulated runs
A reader SHALL share one in-memory table per run with every other reader of that run: the first reader pins the run, or reads a spilled run back into a spillable scope of its own; the last reader unpins it or closes the copy. An accumulated-table scan worker SHALL hold only the run it reads; a cross product's build reader SHALL hold every run of its build while it lives.

#### Scenario: Cross product over accumulated runs
- **WHEN** a cross product reads an accumulated build that holds runs, under a small query limit with a spill directory, with one and with three workers
- **THEN** its rows equal those of the same query without spilling, and no spill file is left

### Requirement: Small expanding sources split their morsels
When an expanding pipeline starts more workers than its source has morsels, a node scan without sampled scan predicates (requirement "Sampled and owned scan predicates": no scan predicate, or owned ones; pushed column predicates allowed) SHALL split each range into rank slices of the storage scan (requirement "Selection and semi-mask intersection"), slice `j` of `n` keeping of each batch window the visible, semi-masked rows of rank `[r·j/n, r·(j+1)/n)` and decoding and filtering only those, and a one-chunk or tuple accumulated-table scan SHALL shrink its ranges: about four pieces per worker, each of at least half the expanding rows per worker, or of at least one row for the scan of an accumulate with the spread-rows flag (requirement "Spread accumulated rows"). A node scan whose owned predicates the statistics estimate SHALL count a slice's rows times the product of their pass estimates toward that minimum; without an estimate every row counts. When the node scan's first expanding extend splits lists (requirement "Hub lists split across workers"), the scan SHALL first replicate its heavy ranges and then, while its ranges' own morsels number fewer than four per worker, slice every own morsel the same way into about four pieces per worker in all, each of at least half the expanding rows per worker; replicas SHALL stay whole. No more workers SHALL start than morsels.

#### Scenario: A small node scan is sliced
- **WHEN** a node scan of 1,343 rows in one aligned range feeds an extend with eight workers and pieces of at least 64 rows
- **THEN** it hands out 20 slices of that range, its exact work stays 1,343 rows, and with one worker the range stays whole

#### Scenario: Every selected row in exactly one slice
- **WHEN** a sliced node scan whose selection a semi mask thinned runs with four workers
- **THEN** its query returns the same rows as with one worker

#### Scenario: A scan with a sampled predicate is not sliced
- **WHEN** a node scan of one range whose sampled scan predicate keeps three of every four rows feeds an extend with four threads
- **THEN** the range stays one morsel, the pipeline runs one worker, and the query returns the same rows as with one worker

#### Scenario: A scan that owns its predicate filters each row in one slice
- **WHEN** a node scan of one range owns `a.ID <> x AND a.ID <> y`, reading the only column it decodes, and feeds an extend with 3 and 8 threads
- **THEN** the range is sliced, the query returns the same rows as with one worker, and the rows the predicate drops are counted once, as with one worker

#### Scenario: A selective estimated predicate keeps the ranges whole
- **WHEN** a scan of 4,096 accounts in two ranges owns `h.id < 5`, which the statistics estimate keeps about five of the 4,096 rows, and feeds a list-splitting extend with four threads
- **THEN** the scan hands out its two ranges unsliced, and the rows equal those of one worker

#### Scenario: Enough morsels stay whole
- **WHEN** an expanding pipeline's node scan already has as many ranges as workers, or a range too small for two pieces, and its extend does not split lists
- **THEN** no range is sliced

#### Scenario: Hub replicas before the rank slices
- **WHEN** a scan of 1,200 places, four of which (offsets 100-103) own about 71,300 relationships each and the rest a few, feeds a list-splitting extend under `MATCH (p:Place)<-[:Holds]-(i:Item) RETURN p.id, count(*)` with 1, 2, 4 and 8 workers
- **THEN** the scan hands out 9, 19 and 25 morsels with 2, 4 and 8 workers, and the rows equal those of one worker

#### Scenario: Few ranges per worker are sliced
- **WHEN** a scan of 10,240 places in five ranges, each place owning four relationships, feeds a list-splitting extend with 2 and 4 workers
- **THEN** the scan hands out 10 and 20 morsels, and the rows and the extend's expansions equal those of one worker

#### Scenario: An unselective owned predicate is sliced after the hub replicas
- **WHEN** the same pattern with `WHERE p.id >= 0`, which the scan owns and the statistics estimate keeps every place, runs with four workers
- **THEN** the scan hands out its 3 replicas and 16 slices (19 morsels), and the rows and expansions equal those of one worker

### Requirement: Semi-masked node scan work
A node scan under a semi mask SHALL report as its exact work the rows of its ranges, since it walks each range and skips the unmasked pages, and SHALL size the slices of a range by the range's masked offsets, the only rows the slices emit.

#### Scenario: A semi-masked scan slices by its masked offsets
- **WHEN** a node scan of 250 rows in one range under a semi mask of a few offsets feeds an extend, with four threads and `W` of 12,800 rows
- **THEN** the range stays one morsel and its pipeline runs one worker

#### Scenario: Masked offsets size the slices, rows the work
- **WHEN** a node scan of one 1,343-row range under a semi mask of 100 offsets, and one under a mask of 640 offsets, are split for eight workers with slices of at least 64 rows
- **THEN** the first range stays one morsel, the second becomes 10 slices, and the exact work of each is 1,343 rows

### Requirement: Hub lists split across workers
An extend SHALL be marked at mapping to split lists when its estimated output reaches 32,768 rows and no scan of it reads through a temporal adjacency. When such an extend is the first operator of its pipeline that may expand, the source is a node scan, and only filters, node-label filters, projections and flattens lie between them, then before any worker starts, and before any range is sliced by rows, the scan SHALL find its heavy ranges: those whose bound nodes' stored list rows in the extend's relationship tables (two list offsets per range and table) reach 262,144 and exceed one worker's share of all ranges' stored rows. Of a heavy range it SHALL read the list lengths, no list decoded, and mark every bound node whose list exceeds 8,192 rows, and that the table's semi mask keeps, in a replica mask. A list of `d` rows SHALL be cut into `n = min(workers, ceil(d / 8,192))` pieces (one piece up to 8,192 rows), piece `p` keeping positions `[d·p/n, d·(p+1)/n)`. A heavy range whose longest marked list has `m` pieces SHALL be handed out once as its own morsel (slice 0) and once more for each slice `j` in `1..m-1`, as replicas that scan only the nodes of the replica mask, filters and owned predicates applied as before. Slice `j` of such a range SHALL expand piece `j` of every list that has more than `j` pieces and nothing of the others; so every edge is expanded exactly once. The scan's exact work SHALL count each range once.

#### Scenario: A hub range is replicated per worker
- **WHEN** 16 hubs at node offsets 0-15 of 4,096 accounts own lists of about 25,000 of the transfers each, and `MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND t.u < 900 RETURN count(*), sum(t.cents)`, a grouped variant reading `b.id`, a variant returning rows, and a two-hop variant run with 1, 2 and 4 workers
- **THEN** the scan feeding the extend hands out its two ranges plus one replica of the first range per extra worker (2 and 4 slices of each hub list), and the rows and the extend's expansions equal those of one worker

#### Scenario: A filter that keeps some hubs
- **WHEN** the same pattern with `WHERE h.hub AND h.id % 2 = 0 AND t.u < 900` runs with 1, 2 and 4 workers
- **THEN** the rows and the extend's expansions equal those of one worker

#### Scenario: A selective scan keeps its ranges whole
- **WHEN** the same pattern with `WHERE h.id < 5` runs with four workers
- **THEN** the extend's estimate stays below the threshold, the scan hands out its two ranges unreplicated, and the rows equal those of one worker

#### Scenario: List slices partition every list
- **WHEN** a storage scan over lists of 0-4 rows, of 2,049 rows and of 5,000 rows expands every bound node with at most 1, 2, 3 and 7 slices of 1,000 rows, one slice after another
- **THEN** the slices of each count together emit every edge exactly once, slice 0 alone emits every list of at most 1,000 rows, the stored list rows of a node range equal the sum of its list lengths, and the long lists of a range are its nodes with more than the given rows, with their lengths

### Requirement: Band pre-filter under a filter chain
When every conjunct of a chain of filters is error-free (a constant interval that evaluates counts as error-free), the physical mapper SHALL plan a band pre-filter directly under the chain if the chain's single-conjunct filters that no scan or extend below may take bound one value `u` of an unflat group from below and from above by flat or single-state values `f` of other groups. A term is `u > f`, `u >= f`, `u < f`, `u <= f` or a mirror, over values of one type among `INT64`, `INT32`, `DATE` and the timestamp types, or `u - f` or `f - u` compared with a constant: a `DATE` difference against an integer literal, a `TIMESTAMP` difference against a constant interval taken as its normalized microseconds (a month as 30 days). The value with the most terms SHALL win. Per flat tuple the band SHALL keep exactly the positions of the unflat group whose value lies in the intersection of its terms' windows, a window side past the `long` range opening or emptying that side and a null value or bound failing, so it SHALL own its terms' filters, which are not mapped; the chain's other filters SHALL run above it. The band SHALL restore the unflat group's selection before each pull and allocate nothing per batch.

#### Scenario: A timestamp window plans a band with the same rows
- **WHEN** a two-hop transfer path filters `t2.ts > t1.ts AND t2.ts - t1.ts < INTERVAL('6 hours') AND t2.amount < t1.amount`, over timestamps with nulls and ties, at 1 and 4 workers in every compilation mode
- **THEN** the plan has a band over `t2.ts` with both window conjuncts, the rows equal those of the same query with the window written as a negation, and the remaining filters evaluate under a quarter of the conjunct rows of that query's filters

#### Scenario: Mirrored operands and date differences
- **WHEN** the window bounds the other relationship (`t2.ts >= t1.ts AND t2.ts - t1.ts < INTERVAL('1 hour')` with `t2` flat), or compares a `DATE` difference with a literal on the left (`2 >= t2.d - t1.d`)
- **THEN** a band is planned and the rows equal those of the same query written with negations

#### Scenario: A bound past the long range
- **WHEN** the window is `t2.ts - t1.ts < INTERVAL('100000000 days')`
- **THEN** the band's upper side opens and the rows equal those of the query without that conjunct

#### Scenario: No band
- **WHEN** a conjunct of the chain may raise (an `INT64` product), or the value is bounded from one side only
- **THEN** no band is planned

#### Scenario: No allocation per batch
- **WHEN** a band runs warmed over two graphs of the same shape that differ only in size
- **THEN** the worker heap allocated per extra input batch of the band stays within a few objects

### Requirement: Spread accumulated rows
A regular accumulate with the spread-rows flag whose payloads form one flat chunk SHALL map to a dense accumulated-table scan that reports no exact work, so its pipeline starts `min(threads, source parallelism)` workers, and that, when its pipeline expands and has more workers than ranges, shrinks its ranges to about four pieces per worker of at least one row. Every accumulated row SHALL be scanned exactly once. A flagged accumulate of any other shape SHALL map as one without the flag.

#### Scenario: The spread rows run on every worker
- **WHEN** one person's 1,502 friends are accumulated by `SpreadFanOut` and their comments counted per friend with four threads and the default rows per worker
- **THEN** the pipeline over the spread rows runs four workers and hands out at least 16 morsels, while without the rule the pipeline of the primary-key scan runs one worker, and the rows are equal

### Requirement: Count chains split their arithmetic across workers
A count-chain operator (`COUNT_EXTEND_CHAIN`, `COUNT_ANTI_EDGE_CHAIN`) SHALL compute each per-node level over morsels of one vector capacity in `min(slots, morsels)` jobs, inline for one morsel. `COUNT_ANTI_EDGE_CHAIN` SHALL add its three terms (prefix tuples, equal-end tuples, tuples whose negated edge exists) over morsels of middle nodes, each job with its own stamp arrays (leased once, released on every path) and partial sums added with overflow checks, sharing the CSR copies and suffix counts read-only. The count SHALL NOT depend on the worker count or the vector capacity.

#### Scenario: The anti-edge count is equal at every worker count
- **WHEN** an anti-edge chain count runs over in-memory graphs of several morsels of middle nodes (random, a hub, every closing edge present, no closing edge present), over persons without relationship rows, and over one person with a self-loop, at one to four workers and at vector capacities of 1,024 and 2,048
- **THEN** every run returns the count of the same query planned without the rewrite, and no lease is left outstanding

#### Scenario: Per-job state is allocated once per job
- **WHEN** a warmed anti-edge chain count runs at three workers over two graphs of the same shape that differ only in their number of middle-node morsels
- **THEN** the worker heap grows by at most a few objects per extra morsel

### Requirement: Heavy tuple lists split across workers
A tuple accumulated-table scan feeding an expanding pipeline with more than one worker, all of whose tables are resident in memory, SHALL cut the heavy lists of its list group with the most list rows `L`: with `S = max(8, ceil(L / (4 · workers)))`, a tuple whose list there holds `d > S` rows is cut into `k = ceil(d / S)` list slices, slice `j` keeping positions `[d·j/k, d·(j+1)/k)`. Slice 0 SHALL go with the tuple's range and each further slice SHALL be one more morsel.

#### Scenario: Heavy tuple lists are cut
- **WHEN** an LSQB q3-shaped query over 12 countries whose first owns 200 of 300 cities accumulates (country, city list) tuples and probes per city, with 1, 2, 4 and 8 workers
- **THEN** each result equals that of one worker, and the expanding tuple scans hand out more than `min(12, 4 · workers)` morsels each

### Requirement: Bound runs of chained extends
A flat-bound, single-table, single-direction extend without temporal window, list slices, scan predicates or degree protocol, whose nearest upstream extend of the same bound vector (through extends only) has one scan, SHALL capture at once the parents that extend's current batch serves from the requested node on, and serve each requested node as its flat position plus `ALL(start, count)` of shared decoded batches, counting captures as `BOUND_RUNS`. Output batches stay single-parent.

#### Scenario: Star around one node equals the row-by-row reference
- **WHEN** a seeded graph with empty lists, short lists and lists of 2,047, 2,048, 4,100 and 5,000 children is queried for a three-relationship star count, star rows, grouped star counts, a star with a limit, an optional star, and a star around a node that an optional match may leave null, at one and four workers
- **THEN** every result equals the reference computed edge by edge, and the chained extends report `BOUND_RUNS`

#### Scenario: Heap per served bound node
- **WHEN** a warmed star count whose chained extends serve bound runs runs over 4,000 and 40,000 bound nodes
- **THEN** the heap allocated per extra bound node is zero within the allocation helper's tolerance

### Requirement: Bound run fallback and accounting
A bound run SHALL be captured again whenever its upstream extend decodes another batch. A node requested again whose children spanned two decoded batches, or a request out of the run's order, SHALL be captured alone as before. Results, `EXPANSIONS`, `SELECTED_ROWS` and `OUTPUT_ROWS` SHALL equal those of capturing every bound node alone.

#### Scenario: Repeated bound node
- **WHEN** an extend flattening another node sits between two extends of one bound node, so the last extend is asked for the same node once per batch of the middle one, and the last extend's lists span batches
- **THEN** the rows equal the reference at one and three workers

### Requirement: Count-chain CSR copies over morsels
A count chain's CSR copy of one hop SHALL be built by the coordinator in two levels of `min(slots, morsels)` jobs over morsels of the hop's from-table offsets: the visible list lengths, a prefix sum on the coordinator, then each list at its prefix offset, so that jobs write disjoint ranges. A list served longer or shorter than its length SHALL fail the execution.

#### Scenario: A copy holds every row once at any worker count
- **WHEN** a hop over an in-memory graph of several morsels, with a hub and nodes without rows, is copied forward and backward at one and three slots
- **THEN** every list holds exactly the hop's rows of its node, and no bytes stay reserved after the copies close

#### Scenario: A cancelled copy releases its bytes
- **WHEN** an execution is cancelled after the first job of a copy's length level ends
- **THEN** the copy fails with the cancellation, and no bytes stay reserved

### Requirement: Equal-ends copies read the opposite direction and are shared
The equal-ends term of `COUNT_EXTEND_CHAIN` SHALL copy its first hop's rows grouped by the middle node from the opposite stored direction when the table stores it and by transposing the hop's own copy otherwise, and SHALL share that copy with a closing hop that reads the same rows the other way round.

#### Scenario: The opposite direction stands in for a transpose
- **WHEN** a hop's rows grouped by its to-node are copied from a table stored in both directions and from one stored forward only
- **THEN** both copies hold the same lists

#### Scenario: Shared and transposed copies count what the row plan counts
- **WHEN** chain counts with unequal ends over a table stored forward only, and over a table stored both ways whose closing hop reads the first hop's rows the other way round (the LSQB q5 shape), run at one, three and eight workers
- **THEN** each count equals the same query planned without the rewrite

### Requirement: Morsel shapes and node-table splits
Morsels SHALL be node-group or aligned sub-group ranges of a node scan, one per primary-key scan, and row ranges of an accumulated-table scan. With more than one thread a node scan SHALL split every node table into aligned sub-group ranges, about eight morsels per thread (a measurement setting turns it off), except a table whose enabled semi mask marks fewer than `W` offsets: it keeps one morsel per node group. Otherwise only a table of fewer node groups than threads is split, as in native.

#### Scenario: A semi mask of few offsets keeps whole node groups
- **WHEN** a node scan of eight full node groups is planned with the default setting for four and for eight threads, under an enabled semi mask marking fewer than `W` offsets, under one marking `W` offsets, under a mask not enabled, and without a mask, and a node scan of two node groups under a mask of one offset is planned for eight threads
- **THEN** the scan under the few-offsets mask gets eight morsels, one per node group, at both thread counts; the others get eight morsels per thread; and the two-group scan is split into more than two morsels

### Requirement: Result formats
The root result collector SHALL write its output through a result format: a public extension interface whose per-worker writer receives the expanded rows in blocks of borrowed column views and positions, says when its current unit is full, and hands over opaque units. The collector SHALL keep the expansion, block boundaries, cancellation and deadline checks, the hand-off with park and resume, and the profile counters, for every format. The built-in Arrow format SHALL be a format on the same path, named `arrow`, and the default; its batches, batch limits and copy counts SHALL be those of "Root results stream in batches". The hand-off and the stream SHALL carry the units of any format under "Stream waits and failures" and "Closing a stream and releasing execution resources". A format SHALL reserve its units' bytes through leases of the result's memory, which keep the result's memory open until the last lease closes. A format SHALL check the result's column names and types before anything runs and reject a column it cannot write with its own stable diagnostic; the Arrow format the processor uses without a prepared statement accepts every column. The accumulate role of the collector is not a result format.

#### Scenario: A format plugin sees every row once
- **WHEN** a plan whose root expands two factorized groups with a multiplicity of two runs with a test format that writes one text line per row, with one and with three workers
- **THEN** the units, concatenated, hold the same rows as the Arrow result, each exactly once, and the units' row counts add up to the result's row count

#### Scenario: Plugin units outlive the stream
- **WHEN** a consumer takes a unit of a test format whose units lease their bytes, closes the stream, and then closes the unit
- **THEN** the unit stays readable until it closes, and the result's reserved bytes return to zero only after it closed

#### Scenario: Plugin units under a slow consumer
- **WHEN** a test format with one row per unit streams a result many times larger than the hand-off capacity and the consumer pauses after one unit
- **THEN** every worker parks with the hand-off full, and after the consumer resumes every row arrives exactly once, one per unit, and every result byte returns once the stream and the last unit close

#### Scenario: Arrow consumers refuse other formats
- **WHEN** a stream of a non-Arrow format is read through the Arrow batch call
- **THEN** the call fails with a state error naming the format, and the unit stays in the stream's ownership and is released at close

### Requirement: Unordered result rows
Without an ordering operator, only the multiset of a result's rows SHALL be guaranteed, with any number of workers including one: neither the row order nor the batch boundaries are promised, and repeated runs MAY list rows in different orders. A value that depends on the order in which rows arrive MAY differ between runs: the rows kept by a `SKIP` or `LIMIT` without a total order below it, the element order of a `COLLECT`, and the rounding of a `SUM` or `AVG` over floating values. Every such value SHALL still be one that some order of the input rows gives.

#### Scenario: Unordered results are equal as multisets
- **WHEN** a plan without an ordering operator, `SKIP`, `LIMIT`, `COLLECT` or floating-point aggregate runs twice with one worker, and twice with four workers
- **THEN** all four results hold the same multiset of rows

#### Scenario: Limit without an order
- **WHEN** a query returns rows under `LIMIT 10` without `ORDER BY`, from an input of more than ten rows, under two different probe orders
- **THEN** each result has ten rows, and each is a sub-multiset of the result without the limit

#### Scenario: Collected elements are equal as multisets
- **WHEN** a grouped `COLLECT` of one property runs under two different probe orders
- **THEN** each group's lists hold the same multiset of elements

### Requirement: Ordered result rows
A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys

### Requirement: Results and resources after early completion
Early completion MUST NOT change a result beyond what the plan allows: a limit SHALL return exactly `min(limit, input rows)` rows, each a row of the plan without it, and an existence check the same Boolean with any number of workers. Every pin, lease, owner, worker scope, and open morsel of stopped operators SHALL be released once, waits for stopped workers stay bounded by the deadline, and observing completion SHALL cost at most one shared read per batch and morsel.

#### Scenario: Existence with and without a match
- **WHEN** `COUNT(*) > 0` over a filtered scan runs with and without a matching row, with 1 and 4 workers, repeated several times, and an existence check reads `LIMIT 1` of an empty input
- **THEN** each run returns `true` when a row matches and `false` when none does; the empty input gives one row `false` with no early completion counted and no error

#### Scenario: Limited rows come from the unlimited plan
- **WHEN** a limited plan runs twice with one worker and twice with four workers
- **THEN** each result has `min(limit, input rows)` rows and is a sub-multiset of the unlimited plan's result

#### Scenario: Balances after early completion
- **WHEN** a limit completes its pipeline with 4 workers while other workers hold open storage ranges
- **THEN** native bytes, page pins, owners, and leases return to their baselines, except taken result batches, and the query scope reports no leak

#### Scenario: Steady-state limit allocation
- **WHEN** a skip and limit plan streams many batches with one worker before its limit is reached
- **THEN** per-thread heap bytes per batch stay within the skip and limit budget, native allocations are unchanged, and no lock or shared write happens except once when the pipeline completes

#### Scenario: Counters match the stop
- **WHEN** `LIMIT 1` over a scan of many morsels runs with 4 workers, and a plan without a limit hit runs
- **THEN** the limit reports 1 early completion (at most one per execution), the early-completion stops summed over the pipeline's operators, each under the operator that observed it, are at most 4, and no error or cancellation check is attributed to them; without a limit hit every early-completion counter is 0
