# id-hash-join Specification

## Purpose

Executes inner, left, mark and count equi-joins on node internal IDs, and left, mark and count equi-joins on scalar value keys, as a blocking build and a streaming probe over the shared hash table (processor/hash-table), and produces and consumes semi masks for sideways information passing. Memory, cleanup, steady-state allocation, generated-path equivalence and generic spill rules are those of processor/pipeline-runtime "Operator resource contract" and "Operator spill contract".

## Requirements

### Requirement: Supported hash join shape
The physical mapper SHALL map a logical hash join of any join type (`INNER`, `LEFT`, `MARK`, `COUNT`) whose keys are all node internal IDs to a build sink and a probe operator. It SHALL also map a `LEFT`, `MARK` or `COUNT` join whose value conditions (from optional legs and subqueries correlated through a value), an `INNER` join whose value conditions replace a cross product, and the `INNER` join of a seeded chain on its correlated node IDs and its key, each have one key type on both sides, scalar or, when every probe key is flat, nested (a correlated collected list), next to any node-ID keys: the build stores and the probe compares value keys through the shared hash table's key shapes under join equality, one probe tuple at a time, and only a build whose keys are all node internal IDs gets a generated key hash stage, the direct-address variant, run heads, a weight or an intersect. A hash join whose value condition has a nested key with an unflat probe key, probe and build keys of different types, a node, relationship or recursive relationship value, or a correlated INTERVAL key (the same expression on both sides) SHALL fail at mapping with the stable hash-join unsupported-feature diagnostic naming the key, whatever the join type, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: ID-keyed joins map
- **WHEN** plans whose inner join is keyed on `nbr._ID` with a node-table scan of `nbr` as build side, whose join has two internal-ID keys, and whose left (flat probe keys), mark and count joins are keyed on internal IDs are mapped
- **THEN** each maps with the build side ending in a hash-join build sink holding every key, and an inner, left, mark or count probe operator in the pipeline that consumes the probe side

#### Scenario: Value-keyed joins run
- **WHEN** `MATCH (a:P) WHERE a.id < 8 OPTIONAL MATCH (b:P) WHERE b.grp = a.grp AND b.id < 8 RETURN a.id, b.id`, the same leg with `b.grp > a.grp`, an optional leg on a STRING key with and without a matching build value, and EXISTS, NOT EXISTS and COUNT subqueries correlated through `b.grp = a.grp` and `b.id < 12` run with 1 and 3 workers in every execution mode
- **THEN** each returns the rows a plain-Java reference computes, null-extended, `false` or `0` where no build tuple matches

#### Scenario: Seeded-chain join runs
- **WHEN** a seeded chain joins back on a node ID and an INT64 key with 1 and 4 workers in every execution mode
- **THEN** each probe tuple matches exactly the build tuples equal on both keys

#### Scenario: Unsupported value key rejected
- **WHEN** a value-keyed mark or count join is mapped with its build key retyped to STRING against an INT64 probe key, or with one INTERVAL expression as both keys
- **THEN** mapping fails with `LBJ-processor-hash-join` naming the key, and the memory governor and snapshot registry are unchanged

#### Scenario: Value-keyed probe allocation
- **WHEN** a warmed value-keyed LEFT and MARK join on an INT64 and on a STRING key runs over 2,000 and 10,000 probe tuples with one worker
- **THEN** the worker heap grows by at most the shared allocation helper's tolerance per extra probe tuple

### Requirement: Join result semantics by join type
A build tuple SHALL match a probe tuple when all keys are equal under join equality (processor/hash-table). Per probe tuple, keeping its columns, selection and multiplicity: `INNER` SHALL emit one tuple per match with the build payload; `LEFT` likewise, or one null-extended tuple without a match; `MARK` the tuple once with a non-null `BOOL` mark of whether a match exists, adding no payload; `COUNT` the tuple once with a non-null `INT64`, its one matching aggregated build tuple's count or 0.

#### Scenario: Duplicate build keys and misses
- **WHEN** the build side holds three tuples with one key, a probe tuple has that key, and another probe tuple (multiplicity 3) has a key the build side lacks
- **THEN** inner and left joins return three tuples for the first, each with its build payload; for the second the inner join emits nothing and the left join one tuple with multiplicity 3, its probe columns, and a null in every build payload column

#### Scenario: Partial key match
- **WHEN** a cycle-closing two-key join sees a build tuple equal to a probe tuple on the first key only, for inner, left and mark joins, or keys that share an offset but carry different node table IDs
- **THEN** that pair produces no inner output, the left probe tuple is null-extended and the mark is false unless another build tuple matches both keys

#### Scenario: Mark and count joins
- **WHEN** a mark join's build side holds a probe key three times, and a count join's build aggregate holds count 3 for a probe key, each beside a probe tuple whose key the build side lacks
- **THEN** each probe tuple appears once: the mark is true and false, the count 3 and 0

### Requirement: Null keys and empty inputs
A build tuple with a null key SHALL be discarded, not counted as a build row, and match nothing. A probe tuple with a null key, or any probe tuple over an empty build side, SHALL match nothing: `INNER` emits nothing, `LEFT` one null-extended tuple, `MARK` mark false, `COUNT` count 0. An empty build side SHALL not fail the query. An empty probe side SHALL produce no output after the build completes.

#### Scenario: Null probe key
- **WHEN** a probe tuple has a null key, because an optional match null-extended it or otherwise, with an empty and with a non-empty build side, with flat and unflat probe keys where the join type allows
- **THEN** an inner join emits nothing, a left join one null-extended tuple, a mark join the tuple once with mark false, and a count join the tuple once with count 0

#### Scenario: Null build key
- **WHEN** a build tuple has a null key
- **THEN** it is not stored, is not counted as a build row, and matches no probe tuple

#### Scenario: Empty sides
- **WHEN** a hash join's build side, or its probe side, produces no tuples
- **THEN** the query succeeds; over an empty build an inner join returns no row with the probe side's work in the profile, a left join null-extends every probe tuple, a mark join marks it false and a count join gives it 0; over an empty probe the result is empty and the build state is released

### Requirement: Join built on the shared hash table
Build and probe SHALL use the shared hash table with nulls skipped and its one key hash definition. The build pipeline SHALL be a dependency of the probe pipeline (processor/pipeline-runtime "Blocking operators cut pipelines"): all build tuples combined and the table finalized exactly once before any probe batch, then shared, immutable, by every probe worker. Each probe mode SHALL use the table's explicit no-match outcome without changing the table.

#### Scenario: Multi-worker build and partition counts
- **WHEN** the same join runs with one and with several build and probe workers, with one partition and with the default partition count
- **THEN** every build tuple is visible to every probe worker, and the result multisets are equal

#### Scenario: Build and probe hash alike
- **WHEN** every arrangement of flat and unflat build and probe keys, with one and with two keys, is built and probed
- **THEN** every build tuple is found by a probe tuple with equal keys, and the hashes equal the shared key hash

#### Scenario: Memory limit during build
- **WHEN** the governor limit is smaller than the build state of a join and the database has no spill directory
- **THEN** the query fails with `LBJ-processor-memory-limit`, no probe batch is processed, and native bytes, owners, and leases return to their baselines

### Requirement: Probe preserves factorization
The probe SHALL preserve the selection, multiplicity, and factorization of its input. When the schema leaves the probe key unflat, matches SHALL be emitted as a factorized group without repeating probe payload. The probe SHALL flatten only where the schema rule requires it, counting every flattened row; a flat probe tuple's matches SHALL be emitted across consecutive batches, each once, and on a left join followed by no null extension.

#### Scenario: Unflat probe key
- **WHEN** an unflat probe group of neighbour IDs joins a unique-key build side
- **THEN** the output keeps the group unflat, the probe columns are not copied, and no flattened row is counted

#### Scenario: Flat key over a duplicate build side
- **WHEN** a flat probe key of an inner or left join matches more build tuples than one output batch holds
- **THEN** the matches are emitted across consecutive batches, each exactly once, the flattened rows are counted, and no null-extended tuple follows them

### Requirement: Probe key flatness per join type
`LEFT` and `COUNT` probe keys SHALL be flat. A `MARK` join with one internal-ID key over a unique build key SHALL probe an unflat key group in place, one mark per selected position, without compacting the selection; other mark joins SHALL have flat keys, one mark per tuple. Unflat keys where flat ones are required SHALL fail mapping as a planner invariant violation, never a user diagnostic.

#### Scenario: Alternating matches and misses
- **WHEN** consecutive flat probe tuples of a left join alternate between matching and not matching, with 1 and 3 workers and with every join table variant
- **THEN** the output holds each match once and one null-extended tuple per miss

#### Scenario: Unflat mark probe
- **WHEN** a mark join over a unique build key probes an unflat group of 2,048 keys under an indexed selection, and the same mark join runs with flat keys, with 1 and 3 workers and every table variant
- **THEN** the selection is unchanged, every selected position's mark is true exactly when its key is on the build side, and every mark equals the reference interpreter's

### Requirement: Null-extended payload values
A null-extended tuple SHALL carry a null of the payload's own type in every build payload column: fixed width, Boolean, UTF-8, internal ID, list, struct, and node and relationship values, a node or relationship value being null as a whole. Internal-ID payload columns of a left join SHALL have a validity bitmap, and unused validity tail bits SHALL be zeroed. A null-extended tuple SHALL expose its payload row to the operators above whether or not an earlier match wrote the payload vectors, including payloads in a single-state group beside a list group.

#### Scenario: Null of every payload form
- **WHEN** a left join's build side carries one payload column of each value form, and it is probed by a tuple that matches nothing and by matching tuples
- **THEN** every payload column of the unmatched output tuple is null, the node value column null as a whole rather than a struct of null fields, and every matched payload value and null equals its build row

#### Scenario: Null extension before the first match
- **WHEN** an optional match whose node payloads land in the single-state group of a flat-key left join, beside a list group, is probed first by tuples that match nothing, and a projection above reads those payloads (SNB BI 14's shape), with 1 and 3 workers in interpreted, eager and adaptive execution
- **THEN** the query returns its expected rows, the unmatched tuples with null payloads, and never fails on an unwritten payload vector

### Requirement: Join table variant independence
The join SHALL return the same result multiset whichever table variant is chosen. The variant SHALL be chosen once per build from exact build facts, never per row: direct-address only for a single internal-ID key of one table whose offsets are dense and unique, chained otherwise. A unique-key claim SHALL be verified against the data, never trusted from the plan. A generated probe stage SHALL serve either variant without recompiling.

#### Scenario: Variants agree
- **WHEN** a unique, dense, single-table ID inner join and a left join run with the direct variant allowed and disabled, with one partition and the default partition count
- **THEN** the result multisets are equal, null-extended tuples included, and the profile names a different variant for each run

#### Scenario: Chained when not unique or multi-key
- **WHEN** a dense single-table build side contains one duplicate key, or a dense two-key ID build side is finalized
- **THEN** the join returns every duplicate match, and the profile names the chained variant

#### Scenario: Every join mode generated
- **WHEN** inner, left, mark and count joins with one and two internal-ID keys, flat and unflat, run against both table variants with 1 and 4 workers, in eager and interpreted mode
- **THEN** the result multisets are equal, null-extended tuples, marks and counts included, and no copied or flattened rows are recorded for the probe

#### Scenario: Variant chosen per batch from the table
- **WHEN** one probe stage class serves an execution whose table finalizes as direct-address and another whose table finalizes as chained
- **THEN** both executions use the same class without recompiling, and both results equal the interpreted results

### Requirement: Semi masker produces node masks
A semi masker SHALL pass its input through unchanged and record, per node table it names, the offsets of its key that appear in any selected input tuple. Masks of all workers SHALL be merged, and a mask SHALL be complete before any consumer reads it. Null keys SHALL set no bit.

#### Scenario: Pass-through
- **WHEN** a semi masker runs over a batch
- **THEN** its output equals its input, including selection, multiplicity, and factorization

#### Scenario: Multi-worker, multi-table mask
- **WHEN** a semi masker whose key covers two node tables runs with several workers
- **THEN** it produces one mask per table holding only that table's offsets, each exactly the union of every worker's key offsets

### Requirement: Masks consumed by scans and extensions
A node-table scan targeted by a semi mask SHALL emit only offsets set in its table's mask, skipping node groups and ranges with no set bit before reading their property pages. An extension targeted by a mask SHALL emit only neighbours whose offset is set in the neighbour table's mask, keeping the selection and factorization rules of an unmasked extension. Results SHALL equal the unmasked plan's.

#### Scenario: Masked scan skips groups
- **WHEN** a masked scan covers several node groups and the mask sets bits in only one, or none
- **THEN** the scan emits only the masked offsets (no rows for an empty mask), reports the skipped groups, and reads no property page of a skipped group

#### Scenario: Masked neighbours
- **WHEN** a masked extension expands a bound node only some of whose neighbours are set in the mask
- **THEN** it emits exactly the set neighbours, and the profile reports one filtered edge per neighbour edge it dropped

### Requirement: SIP decided only by the plan
The physical layer SHALL create semi masks, mask consumers, and their pipeline dependencies only from the semi maskers, targets, and SIP fields of the optimized plan. It SHALL NOT add, drop, or redirect a mask on its own. Every plan semi masker SHALL map to exactly one producer with its targets resolved.

#### Scenario: Plan without SIP
- **WHEN** an optimized hash-join plan has no semi masker
- **THEN** the physical plan has no mask producer and no mask consumer

#### Scenario: Unresolved target
- **WHEN** a semi masker's target cannot be resolved in the physical plan
- **THEN** mapping fails with a stable diagnostic naming the semi masker, before any task is scheduled

### Requirement: SIP direction ordering and work reduction
Build-to-probe SIP SHALL complete the build-side mask before the probe side's targeted scans or extensions start; probe-to-build SIP SHALL run the probe side up to its accumulate first, completing its mask before the build side's targets start. Both SHALL return the result of the plan without masks, and where the producer side filters keys and the unmasked target does work, report strictly fewer targeted scan rows or expanded edges.

#### Scenario: Build-to-probe ordering
- **WHEN** a build-to-probe plan runs with several workers
- **THEN** no targeted probe-side scan morsel is processed before the build-side mask is merged

#### Scenario: Probe-to-build ordering
- **WHEN** a probe-to-build plan runs with several workers
- **THEN** the build-side targeted scan starts only after the probe-side accumulate is finalized, and the probe reads the accumulated rows

#### Scenario: Masked fragments do less work
- **WHEN** each executable hash-join fragment with a semi masker runs on the fixture database with and without its masks
- **THEN** both return equal multisets, and the masked run reports fewer targeted scan rows or expanded edges on every fragment whose producer side filters keys and whose unmasked target does work

### Requirement: Join profile counters and explain
The build, every probe mode on matched, unmatched and null-extended paths, and mask producers and consumers SHALL meet processor/pipeline-runtime "Operator resource contract". The profile SHALL report per hash join build rows, table bytes, chosen variant, probe rows, matches and flattened rows; per semi masker set offsets and mask density; per mask consumer node groups and pages skipped and rows or edges filtered. Explain SHALL show join keys, build and probe sides, and SIP direction.

#### Scenario: Explain of a SIP join
- **WHEN** a mapped plan with a build-to-probe hash join is explained
- **THEN** the explanation names the join keys, the build and probe sides, the semi masker, its targets, and the direction

#### Scenario: Counters match work
- **WHEN** a hash join with a semi masker runs on the fixture database
- **THEN** the build rows equal the build side's output rows, the matches equal the result rows before any later filter, and the counters are equal with one and with several workers

### Requirement: Join build spills partition runs
With spilling on, each build worker SHALL be a spillable consumer whose sealed runs are its chunks of one partition since its last seal, with the list stores they reference, written as Arrow IPC streams from the existing buffers. Chain links SHALL NOT be spilled; they are rebuilt when a partition is loaded. The build's finalize SHALL check the reference space and the row limit and SHALL defer the probe structure to the probe's plan.

#### Scenario: Build larger than the limit
- **WHEN** a join's build state, including unflat non-key payload groups, exceeds a small query limit and the database has a spill directory
- **THEN** the build spills runs, the query returns the same rows, list payload rows included, as without spilling, and the profile counts the spilled runs

### Requirement: Hybrid join finalize from measured bytes
At the probe pipeline's start, a table awaiting a plan SHALL choose the partitions it keeps in memory from the measured bytes of their runs and directories against the room the query can admit, never from the planner's estimate; when all fit, it SHALL load one pass with the probe structure chosen from exact build facts. A probe not driving passes SHALL load its whole table as one pass, failing with `LBJ-processor-memory-limit` if it does not fit.

#### Scenario: Everything fits
- **WHEN** a spilling-enabled join's runs and directories fit the room at the probe's start, also with the probe in the root pipeline
- **THEN** the probe runs once over the whole table, the join's variant is chosen as without spilling, and the query returns the same rows as without spilling

#### Scenario: Read-back that does not fit
- **WHEN** a probe that does not drive passes reads back a spilled table larger than the room
- **THEN** the query fails with `LBJ-processor-memory-limit`, and no spill file or lease is left

### Requirement: Probe passes over spilled partitions
A probe whose pipeline runs as a task with a repeatable storage source, no iterative sink, and no `LIMIT`/`SKIP` below the probe SHALL run that pipeline once per pass, each loading a partition group or a hash sub-partition of an oversized partition; sink and non-source shared states persist, a pass starts after the previous one's workers end, and failure, cancellation or early completion ends them. Each probe tuple SHALL be decided once, in the pass holding its key hash (null keys in the first).

#### Scenario: Partitioned join under an aggregate
- **WHEN** a join whose table does not fit, or one of whose partitions alone exceeds the room, runs below an aggregate with a small limit and a spill directory
- **THEN** the pipeline runs more than one pass (sub-partition passes for the oversized partition) and the aggregate returns the same groups and values as without spilling

#### Scenario: Left, mark and count joins over passes
- **WHEN** `OPTIONAL MATCH`, `EXISTS` and `COUNT` subqueries over a spilled join run in passes
- **THEN** every probe tuple is null-extended, marked, or counted exactly once, and the results equal those without spilling

#### Scenario: Cancellation between passes
- **WHEN** a partitioned join is cancelled during a pass or between passes
- **THEN** the query fails with the cancellation diagnostic and no spill file, lease, or pinned byte is left

### Requirement: Root pipeline probe passes
A probe in the streamed root pipeline over a repeatable storage source SHALL drive probe passes as a task's probe does. Its result stream SHALL stay open between passes: the thread ending a pass ends it at the sink, loads the next pass and submits its workers, unless the execution failed or was cancelled, an operator completed the pipeline, or the consumer closed the stream, which end production instead.

#### Scenario: Root pipeline probe in passes
- **WHEN** a join whose table does not fit is probed in the root pipeline, with one and two workers and with one hash partition
- **THEN** the root pipeline runs more than one pass, the stream returns the same rows as without spilling, and no spill file is left

#### Scenario: Early completion above a root probe
- **WHEN** a `LIMIT` above a root-pipeline probe over passes is reached
- **THEN** no later pass starts, the stream returns rows of the unlimited query, and no spill file is left

#### Scenario: Root probe cancelled across passes
- **WHEN** an execution whose root pipeline probes in passes is cancelled at several points during the build, its spill and its passes
- **THEN** it fails with the cancellation, and no spill file or spill byte is left

#### Scenario: No pass after the consumer closed
- **WHEN** a pass ends after the consumer closed the stream or after a worker failed
- **THEN** the stream refuses the next pass and production ends; starting a pass before the previous one ended fails as a defect

### Requirement: Batched flat matches
A probe whose join `BatchFlatMatches` marked, with flat probe keys and every build payload in the join's unflat new group, SHALL emit a flat probe tuple's matches as that group, up to a batch of them per output batch, each exactly once, and count no flattened row. Left, mark and count joins, and joins with a list payload, SHALL keep one match per batch.

#### Scenario: Batched flat matches
- **WHEN** flat probe keys of an inner join marked by `BatchFlatMatches` match several build tuples each, at 1 and 4 workers
- **THEN** the probe emits at most one batch per probe tuple, the match count equals the unmarked plan's, no flattened row is counted, and the rows equal the unmarked plan's

#### Scenario: More matches than a batch holds
- **WHEN** a batched probe with a payload of every value form probes a key that repeats on the build side past one batch's capacity, and keys that repeat a few times or miss
- **THEN** the repeated key's matches fill one full batch and then one partial batch, every other matching tuple takes one batch, every match and payload equals the one-match-per-batch probe's, and no native allocation is made per batch

#### Scenario: Batched flat matches equal the reference
- **WHEN** every implemented fragment of the 30 benchmark plans is optimized with `BatchFlatMatches` and run at 1 and 4 workers
- **THEN** each equals the row reference interpreter, and some fragment's probe is `batched`

### Requirement: Flat-key probes load chain heads per flatten run

A flat-key probe of a chained join table whose key chunks include one exposed by a flatten SHALL, each time
the innermost such flatten starts a new run, hash the keys at every position of the run and load the chain
heads of those hashes in passes of independent loads, before it probes the run's first tuple; keys in other
chunks keep the values read for the current tuple. A probe SHALL use a loaded head only when the hash it
computes for its tuple equals the hash loaded for that position, and SHALL otherwise look the head up as
before, so the rows, null handling, join modes and counters do not change. A spilled join's pass SHALL load
heads only for hashes its pass filter keeps. The loaded state SHALL be worker-local arrays that grow
geometrically to the highest run position seen, at most the chunk capacity: loading a run within that size
SHALL allocate no heap array, and no run SHALL allocate native memory.

#### Scenario: Keys over two flattened chunks
- **WHEN** a mark probe keyed on two chunks, each under its own flatten, runs at 1 and 4 workers in every
  codegen mode
- **THEN** it returns the hand-counted rows

#### Scenario: Inner and left probes over one flattened chunk
- **WHEN** inner and left flat-key probes keyed on one flattened chunk run at 1 and 4 workers in every codegen
  mode
- **THEN** they return the hand-counted rows, with one row per probe tuple without a match in the left join

#### Scenario: A position whose key is not written yet
- **WHEN** a run position's key slot holds a stale value or a null when the run is loaded
- **THEN** the probe of that position computes its own hash, and uses the loaded head only for an equal hash

#### Scenario: No allocation per run
- **WHEN** the mark probe runs over two graphs of one shape that differ in size, after warm-up
- **THEN** the worker heap grows by at most the shared helper's tolerance per extra flatten run

#### Scenario: A spilled join probes one pass
- **WHEN** a flat-key probe over a flattened chunk probes a join whose build spilled, one pass of partitions at a
  time
- **THEN** each pass loads heads only for hashes of the partitions it holds, and the rows equal the unspilled join's

### Requirement: Weighted join builds
A weighted hash-join build SHALL store each input tuple once with its batch multiplicity as an `INT64` weight and keep the weight through spill, restore and sub-partition passes. Asking an unflat-key, intersection or unique-key build to weigh SHALL fail mapping. The result multiset SHALL equal the build that stores each tuple once per unit of multiplicity.

#### Scenario: Weighted and repeated builds agree
- **WHEN** a build side whose batches carry multiplicities 1 to 3 is joined inner, inner under a probe multiplicity of 3, left with unmatched probe tuples, mark, count, and inner with batched flat matches, once weighted and once storing copies, at 1 and 4 workers
- **THEN** the multiplicity-expanded results are equal, both builds report the same build rows, and at 1 worker the weighted join table holds fewer bytes

#### Scenario: Weights survive spill and passes
- **WHEN** a weighted join table with an entry of weight 5 spills, is restored, and is split into a sub-partition pass table
- **THEN** the entry found by its key carries weight 5 in every table

### Requirement: Weighted probe multiplicity
A flat-key probe over a weighted build SHALL emit each inner or left match with the probe tuple's multiplicity times the match's weight, failing with an arithmetic error on overflow, and SHALL restore the input's own multiplicity before pulling the next input. Batched flat matches SHALL hold matches of one weight per batch. Null-extended and zero-count tuples SHALL carry the probe tuple's multiplicity, and a mark probe SHALL ignore weights.

#### Scenario: Matches carry their weights
- **WHEN** the joins of the scenario "Weighted and repeated builds agree" run
- **THEN** each emitted match's batch multiplicity is the probe tuple's times its weight, and unmatched left tuples and zero counts carry the probe tuple's multiplicity

#### Scenario: A weighted probe allocates nothing per match
- **WHEN** a weighted flat-key probe runs twice as many batches after warm-up
- **THEN** the per-thread allocated bytes grow by no more than the batch shell budget per batch
