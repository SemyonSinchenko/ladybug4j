# id-hash-join Specification

## Purpose

Executes native-shaped inner equi-joins on node internal IDs as a blocking build and a streaming probe, and produces and consumes semi masks for sideways information passing, so the benchmark plan shapes run through physical pipelines.

## Requirements

### Requirement: Supported hash join shape
The physical mapper SHALL map a logical hash join of any join type (`INNER`, `LEFT`, `MARK`, `COUNT`) whose keys are all node internal IDs to a build sink and a probe operator. A hash join with a key that is not a node internal ID SHALL fail at mapping with the stable hash-join unsupported-feature diagnostic before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Neighbour-property join maps
- **WHEN** a plan whose hash join is keyed on `nbr._ID` with a node-table scan of `nbr` as its build side is mapped
- **THEN** the build side ends in a hash-join build sink, and the probe operator sits in the pipeline that consumes the probe side

#### Scenario: Multi-key join maps
- **WHEN** a plan whose hash join has two node internal-ID keys is mapped
- **THEN** mapping succeeds with both keys on the build sink and the probe operator

#### Scenario: Left join maps
- **WHEN** a plan whose left hash join is keyed on `a._ID` with flat probe keys is mapped
- **THEN** mapping succeeds with a build sink and a left probe operator

#### Scenario: Mark and count joins map
- **WHEN** plans whose mark join and count join are keyed on node internal IDs are mapped
- **THEN** mapping succeeds with a build sink and a mark or count probe operator

#### Scenario: Non-inner join rejected
- **WHEN** a plan containing a mark or count hash join keyed on a property value is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the key, not the join type

#### Scenario: Non-ID key rejected
- **WHEN** a plan containing a hash join on a property value key, including a left join of an optional leg or a mark or count join of a subquery correlated through a property, is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the key, and the memory governor and snapshot registry are unchanged

### Requirement: Inner join result semantics
A hash join SHALL return, for every probe tuple, one output tuple per build tuple whose keys are all equal to the probe tuple's keys, carrying the probe columns and the build payload columns. A probe tuple with no match SHALL produce no output. With several keys, a build tuple SHALL match only when every key is equal.

#### Scenario: Duplicate build keys
- **WHEN** the build side holds three tuples with the same key and the probe side holds one tuple with that key
- **THEN** the result holds three tuples, one per build tuple, each with that build tuple's payload

#### Scenario: Unmatched probe tuple
- **WHEN** a probe tuple's key does not appear on the build side
- **THEN** that probe tuple contributes no output

#### Scenario: Multi-key cycle closure
- **WHEN** a query-30-shaped cycle closes with a two-key hash join, and a build tuple matches a probe tuple on the first key only
- **THEN** that pair produces no output, and only pairs equal on both keys appear in the result

#### Scenario: Equal offsets in different tables
- **WHEN** build and probe keys share an offset but carry different node table IDs
- **THEN** they do not match

### Requirement: Null keys never match
A tuple whose join key is null SHALL be discarded on the build side and SHALL match nothing on the probe side, as in native. On a left join, a probe tuple with a null key SHALL produce one null-extended tuple.

#### Scenario: Null probe key
- **WHEN** a probe tuple of an inner join has a null key and the build side is non-empty
- **THEN** it produces no output

#### Scenario: Null probe key on a left join
- **WHEN** a probe tuple of a left join has a null key, with an empty and with a non-empty build side
- **THEN** it produces one null-extended tuple

#### Scenario: Null build key
- **WHEN** a build tuple has a null key
- **THEN** it is not stored, is not counted as a build row, and matches no probe tuple

### Requirement: Empty join inputs
An empty build side SHALL make an inner join produce no output without failing, and SHALL make a left join null-extend every probe tuple. An empty probe side SHALL produce no output after the build completes.

#### Scenario: Empty build side
- **WHEN** an inner hash join's build side produces no tuples
- **THEN** the query succeeds with an empty result, and the probe side's work is reported in the profile

#### Scenario: Empty build side of a left join
- **WHEN** a left hash join's build side produces no tuples
- **THEN** every probe tuple produces one null-extended tuple

#### Scenario: Empty probe side
- **WHEN** a hash join's probe side produces no tuples
- **THEN** the query succeeds with an empty result, and the build state is released

### Requirement: Build completes before probe
The build pipeline SHALL be a dependency of the probe pipeline. Every build worker's tuples SHALL be combined and the join table finalized exactly once before any probe batch is processed. The finalized join table SHALL be immutable and shared by every probe worker.

#### Scenario: Multi-worker build
- **WHEN** the build side runs with several workers and the probe side with several workers
- **THEN** every build tuple is visible to every probe worker, and the result multiset equals the single-worker result

### Requirement: Join built on the shared hash table
The hash-join build and probe SHALL store and look up build tuples through the shared hash table, with nulls skipped. Build and probe key hashes SHALL come from the one native key hash. The probe SHALL see an explicit no-match outcome per probe tuple. The left probe SHALL be built on that outcome without changing the table, so mark and count probes can be added the same way.

#### Scenario: Build and probe hash alike
- **WHEN** every arrangement of flat and unflat build and probe keys, with one and with two keys, is built and probed
- **THEN** every build tuple is found by a probe tuple with equal keys, and the hashes equal the shared key hash

#### Scenario: Join over every partition count
- **WHEN** the same join runs with one partition and with the default partition count, with one and with several workers
- **THEN** the result multisets are equal

#### Scenario: Left join over every table variant
- **WHEN** the same left join runs against the direct-address and the chained table variant, with one partition and with the default partition count
- **THEN** the result multisets are equal, null-extended tuples included

### Requirement: Probe preserves factorization
The probe SHALL preserve the selection, multiplicity, and factorization of its input. When the native schema leaves the probe key unflat, matches SHALL be emitted as a factorized group without repeating probe payload. The probe SHALL flatten only where the native schema rule requires it, and every flattened row SHALL be counted.

#### Scenario: Unflat probe key
- **WHEN** an unflat probe group of neighbour IDs joins a unique-key build side
- **THEN** the output keeps the group unflat, the probe columns are not copied, and no flattened row is counted

#### Scenario: Flat key over a duplicate build side
- **WHEN** a flat probe key matches more build tuples than one output batch holds
- **THEN** the matches are emitted across consecutive batches, each exactly once, and the flattened rows are counted

### Requirement: Build state memory accounting
All data-sized build state SHALL be native memory accounted by the query memory governor. The number of live Java objects of a join SHALL depend on plan size, worker count, chunk count, and run count, never on the number of build tuples. Without a spill directory, a build that exceeds the memory limit SHALL fail with the stable memory-limit diagnostic and SHALL return no partial result. With a spill directory, the build SHALL spill partition runs instead (Requirement: Join build spills partition runs).

#### Scenario: Memory limit during build
- **WHEN** the governor limit is smaller than the build state of a join and the database has no spill directory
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

### Requirement: Join state cleanup on every path
Build state, the finalized join table, and probe scratch SHALL each be released exactly once after success, failure, cancellation, or timeout. Probe workers SHALL borrow the join table and SHALL NOT retain it beyond the execution.

#### Scenario: Probe failure
- **WHEN** a probe-side operator fails after the join table is finalized, with several workers
- **THEN** the query fails with that error, and the join table's native bytes and leases return to their baselines with no reported leak

#### Scenario: Cancellation during build
- **WHEN** an execution is cancelled while build workers are appending
- **THEN** it fails with the stable cancellation diagnostic, and every partial build buffer is released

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

### Requirement: Semi masker produces node masks
A semi masker SHALL pass its input through unchanged and record, per node table it names, the offsets of its key that appear in any selected input tuple. Masks of all workers SHALL be merged, and a mask SHALL be complete before any consumer reads it. Null keys SHALL set no bit.

#### Scenario: Pass-through
- **WHEN** a semi masker runs over a batch
- **THEN** its output equals its input, including selection, multiplicity, and factorization

#### Scenario: Multi-worker mask
- **WHEN** a semi masker runs with several workers
- **THEN** the merged mask holds exactly the union of every worker's key offsets

#### Scenario: Multi-table key
- **WHEN** a semi masker's key covers two node tables
- **THEN** it produces one mask per table, and each holds only that table's offsets

### Requirement: Masks consumed by node scans
A node-table scan targeted by a semi mask SHALL emit only offsets set in its table's mask. It SHALL skip node groups and ranges with no set bit before reading their property pages. The result SHALL equal the unmasked plan's result.

#### Scenario: Masked scan skips groups
- **WHEN** a masked scan covers several node groups and the mask sets bits in only one
- **THEN** the scan emits only the masked offsets, reports the skipped groups, and reads no property page of a skipped group

#### Scenario: Empty mask
- **WHEN** a semi masker produces an empty mask for a targeted scan
- **THEN** the scan emits no rows and reads no property page

### Requirement: Masks consumed by extensions
An extension targeted by a semi mask SHALL emit only neighbours whose offset is set in the neighbour table's mask. It SHALL preserve the selection and factorization rules of an unmasked extension. The result SHALL equal the unmasked plan's result.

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

### Requirement: Build-to-probe and probe-to-build SIP
For build-to-probe SIP, the mask SHALL be produced on the build side and complete before the probe side's targeted scans or extensions start. For probe-to-build SIP, the probe side up to its accumulate SHALL run first, and its mask SHALL be complete before the build side's targets start. Both directions SHALL return the result of the same plan without masks.

#### Scenario: Build-to-probe ordering
- **WHEN** a build-to-probe plan runs with several workers
- **THEN** no targeted probe-side scan morsel is processed before the build-side mask is merged

#### Scenario: Probe-to-build ordering
- **WHEN** a probe-to-build plan runs with several workers
- **THEN** the build-side targeted scan starts only after the probe-side accumulate is finalized, and the probe reads the accumulated rows

### Requirement: SIP work reduction
On inputs where the mask producer's side filters keys and the unmasked target does work, a SIP plan SHALL perform strictly less targeted scan output or expanded edges than the same plan with its semi maskers removed, and SHALL return the same result.

#### Scenario: Benchmark SIP saves work
- **WHEN** each executable benchmark hash-join fragment with a semi masker runs on the benchmark fixture database with and without its masks
- **THEN** both return equal multisets, and the masked run reports fewer targeted scan rows or expanded edges on every fragment whose producer side filters keys and whose unmasked target does work

### Requirement: Join and mask diagnostics
The profile SHALL report per hash join: build rows, join table bytes, chosen variant, probe rows, matches, and flattened rows. Per semi masker it SHALL report set offsets and mask density, and per mask consumer the node groups and pages skipped and the rows or edges filtered. Explain SHALL show join keys, build and probe sides, and the SIP direction.

#### Scenario: Explain of a SIP join
- **WHEN** a mapped plan with a build-to-probe hash join is explained
- **THEN** the explanation names the join keys, the build and probe sides, the semi masker, its targets, and the direction

#### Scenario: Counters match work
- **WHEN** a hash join with a semi masker runs on the benchmark fixture database
- **THEN** the build rows equal the build side's output rows, the matches equal the result rows before any later filter, and the counters are equal with one and with several workers

### Requirement: LDBC regression hash-join fragment equivalence
Every maximal fragment of the optimized LDBC regression plans whose deferred operators are only hash joins and semi maskers SHALL execute through mapped pipelines. Its result multiset SHALL equal the reference interpreter's, with one and with several workers. Fixed benchmark-shaped hash-join queries SHALL equal captured native `v0.22.1` results.

#### Scenario: Hash-join fragment equals reference
- **WHEN** each such benchmark fragment runs with one and with four workers
- **THEN** its result multiset equals the reference interpreter's result

#### Scenario: Native oracle equality with joins
- **WHEN** each fixed hash-join query in the native pipeline fixture is executed
- **THEN** its result multiset equals the captured native result

### Requirement: Steady-state build allocation
In steady state, the hash-join build SHALL allocate no Java object per build tuple and no native buffer or heap array per batch; build chunks grow geometrically.

#### Scenario: Build allocation budget
- **WHEN** a build processes many same-shape batches with a flat key, an unflat key, and list payload groups
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records allocations only at chunk boundaries

### Requirement: Steady-state probe allocation
In steady state, the probe, including the left probe on matched and null-extended tuples, and the semi-mask producers and consumers SHALL allocate no Java object per row and no native buffer or heap array per batch.

#### Scenario: Probe allocation budget
- **WHEN** a probe processes many same-shape batches against each join table variant
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up

#### Scenario: Left probe allocation budget
- **WHEN** a left probe processes many same-shape batches in which half the probe tuples match and half are null-extended
- **THEN** the same budget holds

### Requirement: Join payload copy covers every value form
The probe SHALL copy build-side payload columns of every value form to its output through the shared hash-table column gather: fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 and internal ID. A 16-byte payload SHALL be copied like every other width and SHALL NOT fail.

#### Scenario: Payload of every form
- **WHEN** a build side carries one payload column of each value form, with nulls and empty strings, and is probed with unflat and with flat probe keys
- **THEN** every output payload value and null equals the build row it matched

#### Scenario: Copy within the probe budget
- **WHEN** the probe copies payloads of every value form over steady-state batches
- **THEN** the probe allocation budget holds

### Requirement: Left join result semantics
A `LEFT` hash join SHALL return, for every probe tuple, one output tuple per build tuple whose keys all equal the probe tuple's keys. A probe tuple with no such build tuple SHALL produce exactly one output tuple, whose build payload columns are all null, as native `getLeftJoinResult` does. The probe columns, selection and multiplicity of every probe tuple SHALL be kept.

#### Scenario: Unmatched probe tuple is null-extended
- **WHEN** a probe tuple's key does not appear on the build side of a left join
- **THEN** it produces one output tuple carrying its probe columns and a null in every build payload column

#### Scenario: Matched probe tuple
- **WHEN** a probe tuple of a left join matches three build tuples
- **THEN** it produces three output tuples, one per build tuple, and no null-extended tuple

#### Scenario: Multiplicity kept
- **WHEN** an unmatched probe tuple carries multiplicity 3
- **THEN** its one null-extended output tuple carries multiplicity 3

#### Scenario: Partial key match
- **WHEN** a two-key left join's build tuple equals a probe tuple on the first key only
- **THEN** that probe tuple is null-extended unless another build tuple matches both keys

### Requirement: Left probe keys are flat
A left join's probe keys SHALL be flat, as native `requireFlatProbeKeys` requires for every `LEFT` join. Its probe SHALL emit the matches of one flat probe tuple across consecutive batches, each exactly once, or the one null-extended tuple. Mapping a left join whose probe key is unflat SHALL fail as a planner invariant violation, never with a user diagnostic.

#### Scenario: Many matches across batches
- **WHEN** a flat probe tuple of a left join matches more build tuples than one output batch holds
- **THEN** its matches are emitted across consecutive batches, each exactly once, and no null-extended tuple follows them

#### Scenario: Alternating matches and misses
- **WHEN** consecutive flat probe tuples alternate between matching and not matching, with 1 and 3 workers and with every join table variant
- **THEN** the output holds each match once and one null-extended tuple per miss

### Requirement: Null-extended payload values
A null-extended tuple SHALL carry a null of the payload's own type in every build payload column: fixed width, Boolean, UTF-8, internal ID, list, struct, and node and relationship values. A node or relationship value SHALL be null as a whole, as native's pattern evaluator makes it when its internal ID is null. Internal-ID payload columns of a left join SHALL have a validity bitmap. Unused validity tail bits SHALL be zeroed.

#### Scenario: Null of every payload form
- **WHEN** a left join's build side carries one payload column of each value form, and a probe tuple matches nothing
- **THEN** every payload column of its output tuple is null, and the node value column is null as a whole rather than a struct of null fields

#### Scenario: Matched payloads unchanged
- **WHEN** the same build side is probed by matching tuples
- **THEN** every output payload value and null equals the build row it matched, as for an inner join

### Requirement: Mark join result semantics
A `MARK` hash join SHALL return every probe tuple exactly once, with its probe columns, selection and multiplicity kept, and a non-null `BOOL` mark: true when some build tuple's keys all equal the probe tuple's keys, otherwise false, as native `getMarkJoinResult` writes it. A probe tuple with a null key, and every probe tuple over an empty build side, SHALL get false. The build side SHALL add no payload column.

#### Scenario: Matched and unmatched probe tuples
- **WHEN** a mark join's probe side holds a tuple whose key appears three times on the build side and one whose key does not appear
- **THEN** the output holds each probe tuple once, the first with mark true and the second with mark false

#### Scenario: Empty build side of a mark join
- **WHEN** a mark join's build side is empty
- **THEN** every probe tuple is returned once with mark false

#### Scenario: Null probe key on a mark join
- **WHEN** a probe tuple's key is null because an optional match null-extended it
- **THEN** it is returned once with mark false, for flat and unflat probe keys

#### Scenario: Partial key match on a mark join
- **WHEN** a two-key mark join's build tuple equals a probe tuple on the first key only
- **THEN** that probe tuple's mark is false unless another build tuple matches both keys

### Requirement: Mark probe keys
A mark join with one internal-ID key over a unique build key SHALL probe an unflat key group in place, writing one mark per selected position, without compacting the selection. Every other mark join SHALL have flat probe keys and write one mark per probe tuple. Mapping a mark join whose probe keys are unflat where native requires them flat SHALL fail as a planner invariant violation.

#### Scenario: Unflat mark probe
- **WHEN** a mark join over a unique build key probes an unflat group of 2,048 keys under an indexed selection
- **THEN** the selection is unchanged, and every selected position's mark is true exactly when its key is on the build side

#### Scenario: Mark probe tiers agree
- **WHEN** the same mark join runs with flat and unflat probe keys, with 1 and 3 workers and with every join table variant
- **THEN** every mark equals the reference interpreter's

### Requirement: Count join result semantics
A `COUNT` hash join SHALL return every flat probe tuple exactly once, with its probe columns, selection and multiplicity kept, and a non-null `INT64` count: the count its one matching aggregated build tuple carries, otherwise `0`, as native `getCountJoinResult` writes it. A null probe key, and an empty build side, SHALL give `0`. Its probe keys SHALL be flat, and mapping one with unflat probe keys SHALL fail as a planner invariant violation.

#### Scenario: Counted and uncounted probe tuples
- **WHEN** a count join's build aggregate holds count 3 for one key, and a probe tuple has that key while another has a key the build side lacks
- **THEN** the output holds the first with count 3 and the second with count 0

#### Scenario: Empty build side of a count join
- **WHEN** a count join's build side is empty
- **THEN** every probe tuple is returned once with count 0

#### Scenario: Null probe key on a count join
- **WHEN** a count join's probe key is null
- **THEN** the probe tuple is returned once with count 0

### Requirement: Steady-state mark and count probe allocation
The mark and count probes SHALL allocate no Java object per probe tuple or per batch in steady state, under the steady-state allocation measurement, on the matched and unmatched paths, and for flat and unflat mark probes.

#### Scenario: Mark and count probe allocation budget
- **WHEN** a mark join and a count join each probe many steady-state batches that mix matches and misses
- **THEN** the per-thread allocated bytes stay within the probe allocation budget the inner join meets

### Requirement: String payload gather per window
The gather of a UTF-8 payload column SHALL size the window's bytes once and reserve them once, look up a stored chunk's offsets, bytes and validity once per run of refs in the same chunk, and write the end offsets of the unmatched rows between matches without a copy or a call per row. Matched rows SHALL carry their stored value or null, every other row of the window an empty valid value, and the window's offsets SHALL ascend.

#### Scenario: Sparse matches across chunks
- **WHEN** a string payload stored across several chunks, with nulls, empty strings and values longer than 12 bytes, is gathered for refs alternating between chunks at sparse positions of a wider window, with unmatched rows before the first match, between matches and after the last one
- **THEN** every matched row equals its stored value or is null, every other row is an empty valid value, and every row starts where the previous one ends

#### Scenario: Gather within the allocation budget
- **WHEN** the same gather repeats in steady state
- **THEN** it allocates at most its view shells, independent of the window's rows

### Requirement: Generated build and probe equal interpreted ones
A generated build stage SHALL store the same build tuples with the same hashes and multiplicity copies as the interpreted build, null keys skipped, and a generated probe stage SHALL produce, for every join mode, table variant and key flatness, the same matches, null-extended tuples, marks and counts as the interpreted probe, preserving factorization.

#### Scenario: Every join mode and variant
- **WHEN** inner, left, mark and count joins with one and two internal-ID keys, flat and unflat, run against the direct-address and the chained table with 1 and 4 workers, in eager and interpreted mode
- **THEN** the result multisets are equal, null-extended tuples, marks and counts included, and no copied or flattened rows are recorded for the probe

#### Scenario: Variant chosen per batch from the table
- **WHEN** one probe stage class serves an execution whose table finalizes as direct-address and another whose table finalizes as chained
- **THEN** both executions use the same class without recompiling, and both results equal the interpreted results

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
