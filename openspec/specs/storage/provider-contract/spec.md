# provider-contract Specification

## Purpose

The provider-neutral read contracts that the native Ladybug tables and the in-memory test sources implement today: projected node scans, visibility, masks and scan predicates, relationship adjacency and degree helpers, index lookups, statistics, and access-path disclosure.

## Requirements

### Requirement: Projected morsel scans
A node table SHALL expose scans that take a column projection and emit ordered batches of at most the execution vector capacity, honouring the source's group boundaries, and synthesize the internal-ID column from the table ID and offsets as table-ID and offset struct-of-arrays buffers, without reading any page or creating an object per row. Unprojected columns MUST NOT be decoded, as decode counters show.

#### Scenario: Full projection matches native output
- **WHEN** all columns of a fixture node table are scanned
- **THEN** emitted values, including nulls, equal the native oracle's read of the same table

#### Scenario: Partial projection skips column decode
- **WHEN** a scan projects one column of a multi-column table
- **THEN** the decode counters show zero pages and zero values read for unprojected columns

#### Scenario: Internal-ID column is synthesized
- **WHEN** a scan includes the internal-ID column
- **THEN** IDs are dense `(table ID, offset)` pairs derived from group geometry without page reads, and per-batch heap allocation does not grow with the batch's row count

### Requirement: Committed visibility
Node and relationship scans SHALL apply checkpointed committed visibility (per-vector insertion and deletion version records) before column decode or publishing children, so deleted rows never surface and untracked vectors are fully visible; relationship scans SHALL also honour deletions compacted into CSR header lengths and gaps. Transaction-local rows, update overlays, and visibility requiring WAL replay SHALL fail with the stable unsupported-feature diagnostic before any read.

#### Scenario: Deleted rows never surface
- **WHEN** fixture node and relationship tables have checkpointed deletions
- **THEN** scans return exactly the surviving rows in a compacted ordered selection, and expansions and degrees omit exactly the deleted relationships, matching native output

#### Scenario: Fully invisible morsel skips column decode
- **WHEN** a morsel's rows are all invisible under committed visibility
- **THEN** the scan emits no rows for it and the counters show no column pages read

#### Scenario: Version records hide a relationship row
- **WHEN** synthesized relationship version records mark a row deleted inside a valid CSR list
- **THEN** the scan skips it and the cursor does not stall

#### Scenario: Transaction-local reads are placeholders
- **WHEN** a node or relationship scan is asked for transaction-local rows or update overlays
- **THEN** it fails with the stable unsupported-feature diagnostic before any read

### Requirement: Selection and semi-mask intersection
A node scan SHALL accept pushed column predicates and an enabled semi mask, intersect them with committed visibility, and use chunked-group merged statistics (zone maps) to skip whole chunked groups before any page read. Within a chunked group it SHALL apply visibility, then the semi mask, then segment statistics, so that segment statistics see only masked rows. A range whose mask holds no masked offset MUST be skipped without column I/O, the scan moving from it straight to the next masked offset, and predicate-driven scans MUST agree with native results. A scan opened at rank slice `j` of `n` of a range SHALL keep, of every batch window, only the rows of rank `[r·j/n, r·(j+1)/n)` among the window's `r` visible, semi-masked rows, chosen after the semi mask and before segment statistics, scan predicates and any column decode, and SHALL decode and filter only those rows; the `n` slices of a range therefore emit each row the whole range emits exactly once, whatever predicates each slice applies.

#### Scenario: Zone-map skip avoids decoding
- **WHEN** a scan carries a pushed predicate proven false by a chunked group's merged statistics
- **THEN** the group's pages are not read and the skip is reported in the counters

#### Scenario: Semi-mask restricts output
- **WHEN** a scan runs with an enabled semi mask covering a subset of offsets, and a morsel range contains no masked offset
- **THEN** only masked rows are emitted, matching native output for the same predicate set, and no column page is read for the empty range, with the skip counted

#### Scenario: A sparse mask is jumped over
- **WHEN** a scan of 9,000 rows runs with a semi mask of one to four offsets, at window edges, anywhere, and at the last row
- **THEN** it emits exactly the masked rows, each once and in offset order

#### Scenario: The semi mask drops rows before segment statistics
- **WHEN** a scan of 6,000 rows in three segments carries a pushed predicate `v > 4500` and a semi mask of four offsets, two of which satisfy it
- **THEN** it emits those two rows, counts every unmasked row as dropped by the semi mask, and counts only the two masked rows that fail the predicate as dropped by predicates

#### Scenario: Rank slices partition a range
- **WHEN** a range of two 2,048-row windows is scanned as slices 0 to `n - 1` of `n` for `n` of 2, 3 and 7, and as one slice of one
- **THEN** the slices together emit every offset of the whole range exactly once, a slice outside `[0, n)` is rejected before any page access, and a warm sliced batch allocates no native memory and stays within the node-scan batch budget

### Requirement: Scan accounting
Every node and relationship scan SHALL count its I/O and copies (pages read and skipped with reason, chunked groups and segments skipped, bytes read, decompressed, and copied with a stable copy reason, values decoded, morsels or batches emitted, rows dropped by visibility, selection, masks, or predicates) and expose the counters per scan and in inspection reports. Repeated identical scans MUST report identical counters, and no copy SHALL go uncounted.

#### Scenario: Counters are stable and complete
- **WHEN** the same scan, and the same expansion and degree read, run twice over one fixture
- **THEN** both runs report identical snapshots covering pages read and skipped with reasons, bytes read, decompressed and copied with reasons, values decoded, rows dropped by visibility and by neighbor masks, parents served, children emitted, and batches emitted

#### Scenario: Copy counters reconcile
- **WHEN** a fixture scan completes
- **THEN** the sum of copied bytes by reason equals the bytes written into output buffers from page memory, as recomputed by the test from the emitted batches

#### Scenario: Mask drops are attributed
- **WHEN** a neighbor mask removes children from a batch
- **THEN** the dropped-row count is recorded separately from visibility and predicate drops

### Requirement: One-row node lookup
A node table scan SHALL read the single row at a node offset, decoding its projected columns there only, applying committed visibility (no row when invisible), ignoring the semi mask and row filter, and leaving the opened range unchanged. An offset outside the table or a closed scan SHALL be rejected before any page access. The primary-key lookup operator SHALL read each resolved key's properties through it, so per-key cost does not grow with the window.

#### Scenario: Lookup equals the scanned row
- **WHEN** a scan looks up offsets in descending order across windows and node groups of a table with deleted rows, natively and through the in-memory source of the same fixture table
- **THEN** each visible offset yields exactly the sequential scan's row of that offset, each deleted offset yields no row, both sources agree, and an opened range still emits its rows afterwards

#### Scenario: Properties of looked-up nodes
- **WHEN** a query extends from persons over `hasInterest` and returns `t.name`, planned as a primary-key lookup on `Tag` keyed by `t._ID`
- **THEN** the plan keeps that lookup, and every key decodes only its own row of `t.name`

### Requirement: Scan predicates with late materialization
A node scan, and an extend's relationship scan, SHALL evaluate their scan predicates inside the scan: per batch they decode only the predicate columns, run fixed-width comparisons and null tests before string predicates, each class by ascending estimated pass fraction, ties in application order (the planned order), and decode other projected columns only at survivors. During an execution the scan MAY evaluate its predicates in a measured order instead (requirement "Measured order of scan predicates"); `EXPLAIN` SHALL list the planned order. A null test (`IS NULL` or `IS NOT NULL` of a property itself) SHALL be a scan predicate over a property of any layout, and a node scan SHALL evaluate it from the property's null chunk alone, decoding no value, offset, dictionary entry or child. When the scan owns its predicates (requirement "Sampled and owned scan predicates"; an extend always does), a property that only those predicates read SHALL NOT be decoded at the survivors: no operator above reads it, and it leaves scope at a projection, aggregate or distinct reached only through filters, flattens, label filters, extends, semi maskers, limits, multiplicity reducers and hash joins entered from their probe side. `EXPLAIN` SHALL list such slots on the scan as `predicateOnly=[...]`; their vectors keep the batch's layout and row count but no values. Failing relationships drop with their neighbour IDs; a parent left without rows is not served, and no empty batch is published while input remains. An extend's relationship scan SHALL evaluate its predicates before it decodes neighbour IDs, and decode the neighbour IDs only at the relationships the predicates keep, when no predicate reads the neighbour ID and the batch's CSR node group drops no relationship by row version or neighbour semi mask (which need the neighbour IDs first); the kept neighbour IDs SHALL be validated against the neighbour table as the expansion validates them, and a neighbour ID of a dropped relationship is not read.

#### Scenario: Selective string predicate
- **WHEN** a scan of `Comment` carries the scan predicates `c.length > 1000` and `c.content CONTAINS 'World War II'`
- **THEN** the length test runs first, `content` is decoded only for rows whose length passes, and the result equals the result without scan predicates

#### Scenario: No row survives
- **WHEN** no row of a batch passes the scan predicates
- **THEN** no other projected column of that batch is decoded and no batch is emitted for it

#### Scenario: Selective predicate runs first
- **WHEN** a node scan carries two fixed-width scan predicates and the statistics estimate that the later-applied one keeps fewer rows
- **THEN** the scan evaluates the later-applied one first, `EXPLAIN` lists the scan predicates in that order, and the result equals the result in application order

#### Scenario: Parent whose relationships all fail
- **WHEN** every relationship of one bound node fails the scan predicates and other bound nodes have passing relationships
- **THEN** the batch's packed slices do not list that node, and the emitted rows equal an unfiltered extend followed by the same filter

#### Scenario: A null test reads only validity
- **WHEN** `MATCH (n:Person) WHERE n.firstName IS NOT NULL RETURN count(*)`, the same over a `DATE` and the primary key, and `IS NULL` of each, run over the mid-scale fixture in interpreted and eager mode at one and four workers
- **THEN** the counts equal the counts of the rows whose value is (not) null, and the scan's profile counts no dictionary value evaluated

#### Scenario: A list null test is a scan predicate
- **WHEN** `MATCH (p:Person) WHERE p.email IS NOT NULL RETURN count(*)` is mapped over a `STRING[]` property
- **THEN** no filter stays above the scan, `EXPLAIN` lists `predicates=[IS_NOT_NULL(p.email)]` on it, and the count equals the unfused plan's

#### Scenario: A property only the predicates read is not decoded
- **WHEN** `MATCH (n:Person) WHERE n.firstName STARTS WITH 'A' RETURN count(*)`, and an extend owning `k.creationDate % 7 = 0` under `RETURN count(*)`, run over the mid-scale fixture
- **THEN** `EXPLAIN` lists the property's slot as `predicateOnly`, and the counts equal those of the same queries that also return an aggregate of the property

#### Scenario: A property read above is decoded
- **WHEN** a node scan owns `a.firstName < 'M'` under `RETURN b.ID, a.firstName`, or under `WITH a` followed by another filter on `a.firstName`
- **THEN** `EXPLAIN` lists no `predicateOnly` for `a`, and the rows equal those of the same query returning one more column

#### Scenario: Neighbour IDs decode at survivors
- **WHEN** an extend owns a predicate over a relationship property that keeps none, then some, of a node's relationships, and no predicate reads the neighbour ID
- **THEN** the emitted rows and neighbour IDs equal those of the same scan with a predicate that also reads the neighbour ID, and the scan decodes fewer values, at least one per dropped relationship fewer when every relationship is dropped

### Requirement: Sampled and owned scan predicates
A node scan's predicates SHALL be sampled, the filters above still applying each, or owned: their filters are removed, `EXPLAIN` lists them on the scan, and they apply to every batch. A node scan SHALL own them exactly when every scanned source applies the row filter and either they read every property it decodes, or the statistics give every one of them a pass estimate (one over a distinct count for an equality, the share of a persisted value range for an ordered comparison with a literal) and the product of those estimates is below the owned pass fraction `0.5`. A default selectivity is no estimate for this rule. Every other filter above a scan SHALL remain. Default sampling: a worker stops applying sampled predicates once sampled batches kept over half their input, then samples one batch in sixteen.

#### Scenario: Unselective sampled predicate
- **WHEN** a node scan predicate that the filters above apply again keeps nine of every ten rows, under the default sampling policy
- **THEN** after the first batch the scan applies it to one batch in sixteen, and the query's result is unchanged

#### Scenario: Unselective owned predicates
- **WHEN** an extend's owned predicate keeps nine of every ten relationships, and a node scan owns an error-free predicate that keeps nine of every ten rows
- **THEN** both apply them to every batch, no filter above the node scan applies that conjunct, `EXPLAIN` lists it on the scan, and the results equal the unfused plans'

#### Scenario: Filter over an extend disappears
- **WHEN** `MATCH (a:F)-[e:E]->(b:G) WHERE e.weight < 100 RETURN count(*)` is mapped
- **THEN** the physical plan has no filter between the extend and the aggregate, the extend lists `predicates=[...]` with the comparison, and the count equals the count with the filter applied above the extend

#### Scenario: A scan decoding only its predicate columns owns them
- **WHEN** `MATCH (n:N) WHERE n.x > -20 AND n.k < 900 RETURN count(*)` is mapped over sources that apply the row filter
- **THEN** no filter stays above the scan, `EXPLAIN` lists `predicates=[...]` on the scan, and the count equals the unfused plan's in every code generation mode

#### Scenario: A scan decoding other columns samples unselective predicates
- **WHEN** the same conjuncts are mapped with `RETURN n.id, n.p`, with `x` uniform over `[-50, 50]` and `k` over `[0, 999]` in the statistics, their estimates multiplying to more than the owned pass fraction
- **THEN** both filters stay above the scan, `EXPLAIN` lists `scanPredicates=[...]` on the scan, and the rows equal the unfused plan's

#### Scenario: A scan decoding other columns owns selective estimated predicates
- **WHEN** `MATCH (n:N) WHERE n.k < 20 RETURN n.id, n.p`, or `n.k < 200 AND n.d < 0.5` with the same return, is mapped over sources that apply the row filter, with `k` uniform over `[0, 999]` and `d` over `[0, 1)` in the statistics
- **THEN** no filter stays above the scan, `EXPLAIN` lists `predicates=[...]` on the scan, and the rows equal the unfused plan's in every code generation mode

#### Scenario: A default selectivity keeps predicates sampled
- **WHEN** a scan that decodes other columns carries a conjunct the statistics do not estimate, such as `n.x % 7 < 3` or `n.d IS NOT NULL`, alone or with an estimated selective one
- **THEN** the scan samples all of them and their filters stay above it

### Requirement: Scan predicate pass estimates
Scan predicate order SHALL come from one deterministic pass estimate, current default `1/NDV` or `0.01` for equalities, the `[min, max]` fraction for an ordered comparison with a folded literal (one column's comparisons estimated together over their intersection), `0.1` otherwise, from node-table statistics or a relationship table's unioned chunk statistics. Relationship column statistics SHALL feed only this order, never logical estimates or join or filter order; order never changes results.

#### Scenario: Time window before amount threshold
- **WHEN** an extend owns `t.ts >= timestamp('2024-10-01 00:00:00')`, `t.ts < timestamp('2024-10-03 00:00:00')` and `t.amount * 1.08 > 10000` over a relationship table with timestamp statistics
- **THEN** the extend's `predicates=[...]` lists the two `t.ts` comparisons first and adjacent, `amount` is decoded only at relationships inside the window, and the result equals the result in application order

#### Scenario: Two-sided window on one column
- **WHEN** a scan carries `x >= 10` and `x < 20` over a column with range `[0, 100]`, and another fixed-width predicate estimated at `0.1`
- **THEN** the two comparisons are estimated together at `0.1` as the fraction of `[min, max]` inside their intersection, run as adjacent stages in application order, and `x` is decoded once per batch

#### Scenario: Parameter bound
- **WHEN** an owned predicate compares a relationship property with a parameter
- **THEN** it is estimated at the fixed selectivity and keeps its application order among ties

#### Scenario: Logical plan unchanged
- **WHEN** a query with filters over relationship properties is optimized with relationship column statistics present
- **THEN** its logical estimates and its filter order equal those computed without them

### Requirement: Conjuncts that may raise stay behind their guards
Only conjuncts of the filters directly above a scan that read its output SHALL become scan predicates. A conjunct that may raise SHALL be taken by a node scan or an extend only together with every conjunct of its chain that precedes it in application order, evaluated after them on the rows they kept, so it never raises at a row where the filters alone would not evaluate it. Results, row counts, and errors SHALL equal the unfused plan's, the row reported as a decoded-window position.

#### Scenario: A guard and the conjunct it guards are both owned
- **WHEN** `MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2000 AND s.classYear / 0 > 1 RETURN a.ID` is mapped, and a node scan owns `a.y > 0` then `a.x / a.y > 1`
- **THEN** no filter stays, the extend lists `predicates=[GREATER_THAN(s.classYear,2000), GREATER_THAN(/(s.classYear,0),1)]` in that order, each division runs only where its guard holds, and a row with `a.y = 0` raises no error

#### Scenario: A false or null guard keeps a failing conjunct from raising
- **WHEN** an extend owns `e.x > 0.0` and then `1000 / e.w > 1`, and every relationship with `e.w = 0` has `e.x` null or negative, and a bound-side guard `e.w > a.id` precedes the division
- **THEN** the query returns the rows of the filters alone and raises no error, the bound-side guard being owned with the division in that order

#### Scenario: A failure at a kept row raises the unfused error
- **WHEN** an extend owns `e.x IS NULL` and then `e.w * 1000000000000000 > 5`, and a relationship with a null `e.x` has `e.w = 10000000`
- **THEN** the query fails with the same `LBJ-expression-evaluation-exception` error, naming the overflowing expression, that the unfused filters raise, and no batch of the extend is published

#### Scenario: A guard the scan cannot take keeps the conjunct in its filter
- **WHEN** a conjunct that may raise follows one the scan cannot take, such as `CASE WHEN id(e) <> id(a) THEN e.w ELSE 0 END > 0` over an ID layout before `1000 / e.w > 1` and the error-free `e.x > 10.0`, or a guard applied below a `WITH` projection
- **THEN** both stay in their filters, the extend owns only `e.x > 10.0`, no scan predicate evaluates the division at an unguarded row, and the query fails or succeeds exactly as with the filters alone

### Requirement: Scan predicate stages short-circuit
Inside a scan, scan predicates SHALL be evaluated as successive stages with short-circuit semantics: a later stage sees only the rows earlier stages kept. For one plan and input, the row reference evaluator, the interpreted kernels, and the fused stages SHALL fail on the same queries with the same diagnostic, the row reference evaluator defining the reported node and row. `EXPLAIN` SHALL list scan predicates on the scan in evaluation order.

#### Scenario: Backends report the same error
- **WHEN** a scan owns a conjunct that may raise and that conjunct fails at several rows of a batch it is evaluated on
- **THEN** the row reference evaluator, the interpreted kernels and the fused stages fail with `LBJ-expression-evaluation-exception` naming the same failing expression and row position, the node and row that the row reference evaluator reports

### Requirement: Extend owns its predicates
An extend SHALL own every conjunct of the filters directly above it that reads one of its relationship properties and otherwise only literals, parameters, and bound-side values (properties of another group that are flat or single-state there), `CASE` over them included, except conjuncts over a nested or ID layout value. Conjuncts reading another unflat group stay in their filter. Owned predicates run on every batch, listed by `EXPLAIN` as `predicates=[...]`.

#### Scenario: A CASE score is owned
- **WHEN** an extend sits under two timestamp comparisons and a `CASE ... END >= 2` conjunct over its relationship properties
- **THEN** the extend owns all three conjuncts, and the result equals the oracle's

#### Scenario: A relation predicate over the bound node is owned
- **WHEN** a query filters `t.ts - a.createdAt < INTERVAL('7 days')` over an extend from `a` over `t`
- **THEN** no filter stays above the extend, the extend lists the comparison in `predicates=[...]`, and the counts equal those of the filter applied above the extend

#### Scenario: Flat and sibling relationships
- **WHEN** a chain `(a)-[t1]->(b)-[t2]->(c)` flattens `t1`'s group before `t2` extends under `t2.w > t1.w`, and another plan extends `t1` and `t2` from the same bound node with a conjunct relating them
- **THEN** the extend of `t2` owns the first conjunct, the second stays in a filter, and both results equal the unfused plans'

### Requirement: Generated evaluation of owned extend predicates
In the eager and tiered code generation modes each owned predicate stage of an extend SHALL be lowered by the kernel emitter to one fused stage bound once per worker; in adaptive mode it SHALL be compiled, warmed and chosen per morsel as the requirement "Adaptive scan predicate stages" of codegen/fused-stages states; interpreted mode uses the build-time kernels. Bound-side values enter as flat inputs over one served parent's rows at a time, never copied per row. A stage the emitter cannot generate falls back to its interpreted evaluator with its reason reported. Both paths SHALL keep the same rows, validity, counters, and errors.

#### Scenario: Generated and interpreted extend predicates agree
- **WHEN** an extend owns error-free, raising, and bound-side predicate stages over a graph with hubs at, around, and above the batch capacity, null properties and bound values, bound nodes without relationships, windows shared by many low-degree parents, and failing rows behind false and null guards, in both directions
- **THEN** the interpreted, eager and adaptive modes return the unfused plan's rows and, where a kept row fails, the same error at the same node and row

#### Scenario: Eager mode binds one kernel per owned stage
- **WHEN** a query whose extend owns two predicate stages is prepared in eager mode
- **THEN** the code generation report lists both stages under the extend as generated, the extend stays a visible operator, and interpreted mode binds none

#### Scenario: No allocation per window
- **WHEN** a warm eager or interpreted execution evaluates owned predicates, bound-side stages included
- **THEN** its worker allocates at most the batch shell budget per operator per served bound node and no native buffer per batch

### Requirement: Relationship direction resolution
A relationship table SHALL resolve its inner tables through the catalog, map `FWD` to bound source and neighbour destination and `BWD` to the reverse, and materialize only stored directions; self-relationships keep both directions distinct, and every resolved node table ID MUST exist in the snapshot. A direction not stored, and foreign, scan-function, or non-native relationship storage, MUST fail with the unsupported-feature diagnostic before allocating rows or reading pages.

#### Scenario: Both directions expand correctly
- **WHEN** a relationship table stores both directions, including one connecting a node table to itself
- **THEN** `FWD` returns destination and `BWD` source neighbours for the same rows, each reads its own CSR collection, and neighbour IDs carry the correct endpoint table ID

#### Scenario: One-direction storage is honored
- **WHEN** a relationship table declares only `FWD` or only `BWD`, and a `FWD`-only table is asked to expand in `BWD`
- **THEN** only the persisted direction is materialized without reading a second direction record, and the `BWD` request fails with the unsupported-feature diagnostic reading no relationship page

#### Scenario: Unknown endpoint table is rejected
- **WHEN** an inner relationship table references a node table absent from the decoded catalog or metadata
- **THEN** opening the relationship group fails deterministically with the offending table and source location

#### Scenario: Foreign relationship storage is unsupported
- **WHEN** a relationship group declares a scan function, `ICEBUG_DISK` or `LANCE` storage, or another non-native format
- **THEN** opening it fails with the stable unsupported-feature diagnostic before allocating rows or reading pages

### Requirement: Packed one-hop expansion
A relationship scan SHALL expand one selected bound internal-ID batch over contiguous adjacency ranges, serving parents in ascending offset order per node group, duplicates preserved, at most the vector capacity of children per batch, a longer list resuming on the next call. Each batch SHALL publish ordered parent positions over the bound domain (`ALL`, ordered `INDEXED`, or flat) with monotonic prefix offsets from zero, never flattening parents. The neighbour-ID column is mandatory.

#### Scenario: High-degree list spans batches
- **WHEN** a bound parent has a list longer than one output batch
- **THEN** consecutive batches return every child exactly once in adjacency order and the parent resumes before the next parent is served

#### Scenario: Multiple parents pack into one batch
- **WHEN** several bound parents have short lists that fit in one output batch, some with no incident relationship, and one bound node appears at several selected positions
- **THEN** their children pack into one batch with one ordered slice per served parent, empty parents appear in no slice, and the repeated node is served once per occurrence

#### Scenario: Bound selection forms
- **WHEN** the bound vector carries an ordered filtered selection, or is flat with one selected position
- **THEN** the published parent positions refer to that bound domain with the children correctly associated, or the batch publishes one parent slice and its children

#### Scenario: Flattened equivalence
- **WHEN** a packed batch is explicitly flattened using its parent selection and prefix offsets
- **THEN** the flattened rows equal a row-by-row reference expansion, and stale packed slices are unobservable in a later batch

#### Scenario: Projection without neighbor ID is rejected
- **WHEN** an expansion projection omits the neighbor-ID column
- **THEN** the scan is rejected before any page read instead of publishing unidentifiable children

### Requirement: Bound capture skipping nulls and other tables
A relationship scan SHALL offer a capture mode in which null bound IDs and bound IDs of other node tables are skipped instead of rejected, so an extend can capture a whole bound batch once and serve only its own table's nodes; the strict mode SHALL keep rejecting them.

#### Scenario: Mixed batch
- **WHEN** a bound batch holds nodes of the scan's bound table, nodes of another table and a null
- **THEN** the matching capture serves only the bound table's nodes and the strict capture fails before serving any

### Requirement: Neighbor masks and projected relationship properties
A relationship scan SHALL accept an enabled semi mask over neighbour offsets, short-circuit a mask with no masked offset before any decode, and intersect it after decoding neighbour IDs and before projected properties, emitting only masked children. It SHALL decode only projected property columns for surviving children, preserving nulls, never opening unprojected columns; rows between survivors that a dense row span covers MAY be decoded with them and count as decoded values.

#### Scenario: Mask restricts packed children
- **WHEN** a neighbor mask selects a subset of neighbor offsets, and another enabled mask has no masked offset
- **THEN** only children with masked neighbors are emitted with prefix offsets describing the emitted slices, and the empty mask decodes no neighbor or property page, with the skip counted

#### Scenario: Property projection skips unprojected columns
- **WHEN** a scan projects one relationship property of a multi-property table, null for some relationships
- **THEN** the counters show zero pages and values read for unprojected columns, and null children are marked null without reading bytes for a null string

### Requirement: Degree and count helpers
Helpers SHALL return the exact visible degree of a node in a stored direction and the sum of exact degrees over a contiguous bound-node range. A helper MAY read stored list lengths only when committed visibility tracks no hidden row and no neighbour mask applies, serving them from batch-decoded headers without data pages; otherwise it MUST count visible, masked rows. A range count over a window of 2,048 header entries whose headers already passed the CSR header rule in the same open database MAY decode the window's lengths only, bounding each length and the window's sum by the group's data rows; a window that fails the rule SHALL never count as passed. A helper MUST NOT claim a predicate-filtered count unless the predicate provably keeps every visible row.

#### Scenario: Degree is exact after deletes and hidden rows
- **WHEN** a deleted relationship was checkpointed out of a list, version records hide a row inside a list, or an enabled neighbor mask applies
- **THEN** the degree equals the remaining native degree, counts only visible rows although the stored length is larger, or counts only masked visible neighbors

#### Scenario: Range count matches expanded rows
- **WHEN** a count helper is compared with the number of children produced by expanding the same node range
- **THEN** both values agree for that direction and mask state

#### Scenario: Unmasked count reads only header pages
- **WHEN** a range count runs over a group whose visibility tracks no hidden row and no mask is enabled
- **THEN** the counters show header pages read and no neighbor or property data page read

#### Scenario: A count over validated headers reads only lengths
- **WHEN** a range count covers a whole group of the CSR fixture once, and a second count of the same range runs on a cold page cache
- **THEN** both return the summed lengths, a count over a few nodes before them marks nothing as passed, and the second count reads only length pages

### Requirement: Extend predicate compaction
When a stage of an extend's predicates drops rows, the relationship scan SHALL move the values and validity of every fixed-width slot it already decoded to the surviving rows in place, with the rows, neighbour IDs, and prefix offsets it compacts, and SHALL NOT decode those slots again for the batch; variable-width slots decode again at the survivors. Moved bytes SHALL count as `COMPACT` copies, and freed validity bits SHALL be zero.

#### Scenario: Two stages over a nullable property
- **WHEN** two predicate stages over a nullable INT64 relationship property each drop rows of a batch that spans parents with long and short lists, one keeping the null rows and some valid rows
- **THEN** the emitted rows, values and nulls equal an unfiltered scan followed by the same predicates, every kept null stays null and every kept value its own, and the scan reports a positive `COMPACT` byte count

### Requirement: Read-only index contracts and key domain
Index contracts SHALL cover constraints, definition types, index and storage info, entries, state, lookups, visibility, finalize, and checkpoint hooks; insert, delete, update, finalize-for-write, and checkpoint MUST fail as unsupported before durable state or files are touched. Keys SHALL be native physical values and order-preserving bytes, no `String` or boxed value per key; null keys never match; keys outside the accepted matrix make the index unavailable before reading it.

#### Scenario: Contract inventory is complete
- **WHEN** the storage support inventory is inspected and index mutation is invoked
- **THEN** it names the read-only index contract, its vocabulary, storage info/entries, lookups, and lifecycle hooks, and the mutation fails before allocating a durable identifier or touching a file

#### Scenario: Integer, date, and string keys
- **WHEN** lookups use an `INT64` identifier, an `INT32` date key, and a `STRING` key or range bound
- **THEN** numeric keys are compared in their native width without object conversion, and string equality and ordering use the UTF-8 byte view and the pinned native key encoding

#### Scenario: Null and unsupported keys
- **WHEN** a key vector position is null, and an index declares a key type outside the accepted matrix
- **THEN** the lookup reports no match without probing index pages, and the index is marked unavailable before any content is read

### Requirement: Equality lookups
A primary-key lookup SHALL return the visible row offset for the key, a secondary lookup every visible offset in ascending node-offset order with duplicates across rows preserved; an absent key SHALL be a deterministic miss without error or fabricated offset, and a null primary key never matches. Duplicate visible primary keys and out-of-range offsets MUST fail.

#### Scenario: Existing and missing keys
- **WHEN** primary and secondary lookups run for keys that visible rows hold and for keys no visible row holds
- **THEN** the primary lookup returns the row offset, the secondary every matching offset in ascending order, and the missing keys report a miss without an error

#### Scenario: Duplicate primary key is corruption
- **WHEN** a native or rebuilt primary index contains two visible rows for one key
- **THEN** the lookup fails deterministically instead of choosing one

#### Scenario: One duplicate is deleted
- **WHEN** one row with a shared secondary key is invisible and another is visible
- **THEN** only the visible row offset is returned

### Requirement: Ordered range lookup
An ordered index SHALL scan inclusive or exclusive lower and upper bounds, where an absent bound is unbounded, a present null-valued bound or a lower bound above the upper yields no rows, and a finite cap returns a deterministic key-then-offset prefix with the truncation reported. Range support SHALL be reported per index; a range lookup on an index without range support, a placeholder, or a `SCAN` fallback MUST fail with the unsupported-feature error before reading index content.

#### Scenario: Bounds
- **WHEN** range scans use inclusive and exclusive bounds, one absent bound, a null-valued bound, and a lower bound above the upper
- **THEN** exactly the visible rows in the interval are returned, the absent side is unbounded, the null bound returns no rows without reading index content, and the inverted range returns no rows without error

#### Scenario: Finite result cap
- **WHEN** the range contains more rows than the requested cap
- **THEN** a deterministic prefix under the index's key-then-offset order is returned and the truncation is reported

#### Scenario: Hash primary index has no range
- **WHEN** a range is requested from a hash-only primary index
- **THEN** the index reports range unsupported and no hash slots are decoded

### Requirement: Index visibility and row bounds
Every index result SHALL be checked against the target table's row range and committed visibility before publication. Invisible rows MUST never surface, and a visible duplicate behind an invisible entry MUST still be returned.

#### Scenario: Deleted row is hidden
- **WHEN** the index points at a row hidden by checkpointed committed visibility, and an invisible and a visible entry share the requested key
- **THEN** the hidden offset is not returned and the hidden-entry count is recorded, while the visible entry is returned

#### Scenario: Out-of-range offset is rejected
- **WHEN** an index entry points outside the target table's decoded row range
- **THEN** the lookup fails deterministically before publishing that result

### Requirement: Planning access-path metadata
Each index SHALL expose planning metadata: target table and column, uniqueness, key type, equality and range support, declaration status, planned and effective access mode, and rebuild cost estimate; each node table SHALL report its effective primary-key mode `NATIVE`, `REBUILT`, or `SCAN` with the reason for `SCAN`. Reading metadata MUST NOT build or load an index. Opaque, unsupported, or unestablished indexes SHALL be unavailable for selection.

#### Scenario: Equality and range metadata
- **WHEN** a planner inspects a primary hash index and an ordered secondary index
- **THEN** it sees unique equality without range support for the first, and non-unique equality and range support with the declared key type for the second

#### Scenario: Opaque index is unavailable
- **WHEN** an index type or layout is not established
- **THEN** its metadata marks it unavailable and the planner cannot select it

#### Scenario: Rebuild estimate without side effects
- **WHEN** primary-key availability and index metadata are read for a table with a rebuildable index that is not yet built
- **THEN** the metadata exposes the planned `REBUILT` mode and a rebuild memory estimate, and no rebuild memory is reserved

### Requirement: Honest access-path disclosure
An index's effective mode SHALL become `NATIVE` or `REBUILT` only after its load or rebuild completes, and be `SCAN` with the reason before first use, after eviction, and after a denied rebuild (entry limit included). A lookup on an index ended in `SCAN` MUST fail with the unsupported-feature error, never a miss, with one exception: an equality lookup (primary key or secondary) on an index whose rebuild was denied SHALL be answered by scanning the key column (requirement "Denied index rebuild run-time fallback"); a range scan on such an index still fails with the unsupported-feature error. A denied rebuild's descriptor SHALL be unselectable for planning and SHALL state that its lookups scan; the reason of a budget denial SHALL start with `rebuild denied; retry after N ms`, N being the remaining retry back-off in milliseconds rounded up (0 once it passed), and name the free bytes the retry waits for and the denial; an entry-limit denial SHALL state that it is not retried. Every reported index or temporal-adjacency use SHALL name its mode, structure, and fallback reason; temporal adjacency is never `NATIVE`, which requires validated native pages.

#### Scenario: Before first use and after eviction
- **WHEN** a descriptor is read before any lookup, and after its rebuilt index was evicted and before the next lookup
- **THEN** its planned mode is `NATIVE` or `REBUILT` and its effective mode `SCAN`, the second reason stating that the index was evicted and rebuilds on next use

#### Scenario: Reported paths
- **WHEN** lookups use a validated native index, an in-process rebuilt index, and no usable index or a denied rebuild
- **THEN** the reports identify `NATIVE` with the index name, `REBUILT` with the rebuild reason, and `SCAN` with the precise fallback reason

#### Scenario: No silent path switch
- **WHEN** a native index fails or is unavailable
- **THEN** the report discloses the resulting path rather than continuing to claim `NATIVE`, and query results agree across paths

#### Scenario: Remaining back-off in the reason
- **WHEN** a rebuild is denied by the `DERIVED` share with a back-off of 1000 ms, and its descriptor is read at once and again 400 ms later on the store's clock
- **THEN** the reasons start with `rebuild denied; retry after 1000 ms` and `rebuild denied; retry after 600 ms`, the descriptor is not selectable, and it reports that its lookups scan

### Requirement: Temporal adjacency run-time fallback
An extend or time-respecting search planned to use a temporal adjacency SHALL read every edge through the plain extend when the structure cannot be used at run time (memory denied, evicted between plan and use, or a build wait that timed out), with unchanged rows, and its operator profile SHALL report `SCAN` with the reason.

#### Scenario: Memory denied or unavailable at start
- **WHEN** the derived pool denies the memory of an extend's planned temporal adjacency, or a time-respecting search finds its temporal adjacency unavailable at its start
- **THEN** it reads every edge, returns the same rows, and its profile reports `SCAN` with the reason

### Requirement: Storage statistics
A storage source SHALL report each node table's cardinality and per column an optional distinct-value estimate and an optional minimum and maximum, never guessed; a column without an estimate has an empty optimizer entry marked `HEURISTIC`. Per relationship table and stored direction it SHALL report row count, bound nodes with at least one edge, maximum degree, and whether every bound node has at most one edge, degrees counted with committed visibility. On request it SHALL report a node table's degree moments over a list of stored directions bound to it, each assigned a slot: per slot the sum of its directions' degrees, and per slot pair the sum over nodes of the product of the two slots' degrees, from one pass over the directions' CSR headers aligned by node offset, degrees counted with committed visibility, nothing allocated per node, a cancellation check per node group, and no lease, pin or buffer held after return.

#### Scenario: Cardinality and directions match the fixture
- **WHEN** statistics are read for every node and relationship table of the benchmark fixture database
- **THEN** each cardinality and row count equals the manifest's count, and the maximum degree and active-node count equal those obtained by expanding every bound node

#### Scenario: Missing estimate or range
- **WHEN** a column's statistics have no distinct-value estimate, or no minimum and maximum, as for native `STRING` columns and columns with no non-null value
- **THEN** the column reports none, its entry's source is `HEURISTIC` when the estimate is missing, and no value is guessed

#### Scenario: Unique bound keys
- **WHEN** a direction's maximum degree is at most one
- **THEN** it reports unique bound keys

#### Scenario: Header-only reads
- **WHEN** native direction statistics are computed for a direction whose visibility tracks no hidden row
- **THEN** the counters show only CSR header pages read

#### Scenario: Degree moments match the per-node degrees
- **WHEN** degree moments are read for the fixture's `knows` directions, and for a synthetic relationship whose forward direction spans two node groups with hidden rows and whose backward direction spans one
- **THEN** every sum and product equals the one computed from each bound node's visible degree, offsets past a shorter direction counting degree zero, and governor, lease and pin balances return to their baseline

#### Scenario: Cancelled degree moments
- **WHEN** degree moments are requested under a closed scope or from an interrupted thread
- **THEN** the request fails as a cancellation, returns nothing, and releases everything

### Requirement: Node scan predicate compaction
When a stage of a node scan's predicates drops rows, the scan SHALL move the values and validity of every fixed-width slot it already decoded to the surviving rows in place and SHALL NOT decode those slots again for the batch; variable-width slots decode again at the survivors. Moved bytes SHALL count as `COMPACT` copies, and freed validity bits SHALL be zero.

#### Scenario: Fixed-width predicate slot
- **WHEN** a node scan's one-stage predicate over a bit-packed INT64 column keeps every third row, beside an INT64 column and a nullable dictionary string column
- **THEN** the emitted rows equal an unfiltered scan followed by the same predicate, the scan reports `COMPACT` bytes of eight per survivor, and it decodes fewer values than the unfiltered scan

#### Scenario: Steady-state filtered node batches
- **WHEN** a node scan whose predicate reads a bit-packed INT64 slot keeps every third row of each steady-state batch, with a nullable DATE and a dictionary string projected beside it
- **THEN** the batches allocate no native memory and no heap array per batch, within the node-scan batch budget

### Requirement: Generated evaluation of node-scan predicates
In the eager and tiered code generation modes each predicate stage of a node scan SHALL be lowered by the kernel emitter to one fused stage bound once per worker, as an extend's owned stages are; in adaptive mode it SHALL be compiled, warmed and chosen per morsel as the requirement "Adaptive scan predicate stages" of codegen/fused-stages states; interpreted mode uses the build-time kernels. Owned and sampled predicates are bound alike. A stage the emitter cannot generate falls back to its interpreted evaluator. Both paths SHALL keep the same rows and errors.

#### Scenario: Generated and interpreted node-scan predicates agree
- **WHEN** a node scan over several decoded windows with null properties takes selective and unselective error-free conjuncts, and a division behind a guard that holds or does not
- **THEN** the interpreted, eager and adaptive modes return the reference rows and, where the division fails, the same error at the same row

#### Scenario: Eager mode binds one kernel per node-scan stage
- **WHEN** a query whose node scan takes predicate stages is prepared in eager mode
- **THEN** the code generation report lists the stages under the scan as generated and interpreted mode binds none

#### Scenario: No allocation per window
- **WHEN** a warm eager or interpreted execution evaluates a node scan's predicates over two tables of the same shape that differ only in size
- **THEN** its worker allocates at most the batch shell budget per operator per extra decoded window

### Requirement: Zone maps over floating and 128-bit statistics
A pushed comparison SHALL skip a segment or a chunked group only when the persisted bounds of its own value domain prove that no row satisfies it under the engine's comparison: signed 64-bit bounds for integer, `DATE`, timestamp and decimal columns of at most 18 digits (the unscaled value); IEEE double bounds for `FLOAT` and `DOUBLE` columns; signed 128-bit bounds for `INT128` and wider decimal columns. Floating bounds cover the non-null, non-NaN values only, so a floating `<>` SHALL never skip, and neither SHALL a NaN bound or a NaN constant; `-0.0` and `0.0` compare equal. `UINT128` and `INTERVAL` statistics are native placeholders and SHALL never skip.

#### Scenario: Floating bounds skip groups without dropping rows
- **WHEN** a scan of every `FLOAT` and `DOUBLE` column of the `floats-db` fixture carries one comparison against each segment bound and its neighbours, `0.0`, `-0.0`, the infinities, NaN and sampled values
- **THEN** it returns every row the IEEE comparison accepts, NaN rows included for `<>`, and some segments are skipped

#### Scenario: 128-bit and decimal bounds skip groups without dropping rows
- **WHEN** a scan of every `INT128` and `DECIMAL` column of the `exact-db` fixture carries one comparison against each extreme value, its neighbours, zero and sampled values, in the column's unscaled domain
- **THEN** it returns every row the comparison accepts, and some segments are skipped

#### Scenario: Placeholder statistics never skip
- **WHEN** a scan of a `UINT128` column carries a 128-bit comparison that its placeholder maximum would refute
- **THEN** no segment or group is skipped

### Requirement: Dictionary evaluation of string scan predicates and their value errors
A node scan SHALL evaluate a predicate stage that reads only one `STRING` property, other than a null test (requirement "Scan predicates with late materialization"), once per referenced dictionary entry of a segment, keeping each row by its entry's outcome, a null row by the stage's outcome for null. It SHALL do so only where the segment has at most half as many entries as rows, and for a window either evaluate its referenced span, when that span is at most four times the window's non-null rows with at most half of it unevaluated, or, for a window of at least 64 non-null rows, evaluate only the distinct unevaluated entries the window references, gathered in ascending entry order, when they number at most three quarters of its non-null rows; a window that meets neither rule SHALL take the row path, or, for a stage that has a byte-range form, evaluate its rows on their stored bytes (requirement "In-place evaluation of byte string scan predicates"). The choice SHALL be made per window from exact counts of its rows and entries. An entry, or the null value, whose evaluation raises a value error SHALL keep that error and fail; the scan SHALL raise it at the first row, in row order, whose value it is, as the error the row path raises at that row, and an entry no row of a batch references SHALL raise nothing for that batch. Any other error (a memory limit, a cancellation) SHALL propagate at once. Rows, errors and sampling counts SHALL equal the row path's.

#### Scenario: Low-cardinality names
- **WHEN** `MATCH (n:Person) WHERE n.firstName = '<v>' RETURN n.ID`, and the same with `<>`, `STARTS WITH`, `CONTAINS` and `<`, run over the mid-scale fixture in interpreted and eager mode at one and four workers, projecting the id or counting
- **THEN** the rows equal the values the predicate keeps when applied to the column's values, and the scan's profile counts dictionary values evaluated

#### Scenario: Null rows
- **WHEN** `n.s IS NULL`, `n.s IS NOT NULL` and `n.s < 'm'` run over a string column with null rows
- **THEN** a null row is kept exactly when the predicate keeps a null value

#### Scenario: Nearly unique values decode the rows
- **WHEN** a string predicate runs over a column of nearly unique values split into three segments
- **THEN** no dictionary value is evaluated and the rows equal the values the predicate keeps

#### Scenario: A predicate that may raise runs once per dictionary value
- **WHEN** a stage applies a function whose kernel may raise, such as `lower`, to a string property of the mid-scale fixture in interpreted and eager mode at one and four workers
- **THEN** its rows equal the values it keeps, and the scan's profile counts dictionary values evaluated

#### Scenario: An entry no kept row references never raises
- **WHEN** `NOT n.firstName ENDS WITH '7' AND CASE WHEN n.firstName ENDS WITH '7' THEN CAST(n.firstName AS DATE) > date('2000-01-01') ELSE n.firstName < 'First100' END` runs over the mid-scale fixture, the second stage's dictionary windows covering entries that end in 7, whose evaluation raises
- **THEN** no error is raised, the rows equal the values the predicate keeps, and the scan's profile counts dictionary values evaluated

#### Scenario: The first row referencing a failing entry raises the row path's error
- **WHEN** the `CASE` predicate alone runs at one worker in interpreted and eager mode, and the same predicate made to read a second property so that it takes the row path
- **THEN** both raise the same error, naming the same first failing value

#### Scenario: Medium-cardinality values evaluate only their referenced entries
- **WHEN** `n.locationIP = '<most common value>'`, `n.locationIP STARTS WITH '1'` and `lower(n.locationIP) CONTAINS '.1'` run over the `Comment` table of the mid-scale fixture, whose first windows reference about two thirds of a 2,000-entry dictionary, in interpreted and eager mode at one and four workers
- **THEN** the rows equal the values the predicate keeps, and the scan's profile counts dictionary values evaluated

#### Scenario: A gathered failing entry raises at its first row
- **WHEN** a `CASE` predicate over `n.locationIP` whose evaluation raises for values ending in 7 runs at one worker in interpreted and eager mode, alone and made to read a second property so that it takes the row path, and the same predicate behind `NOT n.locationIP ENDS WITH '7'`
- **THEN** the first two raise the same error naming the same first failing value, and the third raises nothing and keeps the values the predicate keeps

#### Scenario: No allocation per window
- **WHEN** a warm execution runs a dictionary stage over 10 and over 30 windows of rows of one table, once with windows that evaluate their span and once with windows that evaluate gathered entries
- **THEN** the worker allocates at most the batch shell budget per operator per extra window

### Requirement: Shared decoded column segments
The decoded segments of a chunked node group's flat columns and of a CSR group's data and header columns (each segment's codecs and bounds, which hold no scan state) SHALL be built by the first scan that opens the column and shared by every later scan of the database, the first published list winning a race. A scan that opens a group's column again, after reading other groups, SHALL NOT build its segments again. Per-scan column state (page pins, decode scratch, the last segment found) SHALL stay in the scan's own column object.

#### Scenario: Two scans of a CSR group share its segments
- **WHEN** a CSR group's neighbour column is expanded by one scan and then by another, and the group's offset and length header columns are opened over two scans' page pins
- **THEN** the first scan publishes the neighbour column's segments, the second reuses the same segment objects and decodes and emits the same counts, the two openings of the offset header share their segments, and the offset and length headers do not share each other's

### Requirement: In-place evaluation of byte string scan predicates
A node-scan or relationship-scan stage over one `STRING` property that is `STARTS WITH`, `ENDS WITH`, `CONTAINS` or `=~` with the property first, or `=` or `<>` in either order, against a non-null `STRING` literal SHALL have a byte-range form. When the dictionary path declines it for a batch, or the scan has no dictionary path, the scan SHALL evaluate each non-null row on its value's stored dictionary bytes through the kernel method the stage's evaluator calls, without copying it into the slot; a null row SHALL not pass. Rows and sampling counts SHALL equal the row path's, and the profile SHALL count `PREDICATE_IN_PLACE_VALUES`.

#### Scenario: Nearly unique values evaluate on their stored bytes
- **WHEN** `n.s STARTS WITH 'ab'`, `n.s ENDS WITH 'a'`, `n.s CONTAINS 'jd'`, `n.s = '<v>'`, `'<v>' = n.s`, `n.s <> '<v>'`, `n.s =~ 'ab.*'` and `n.s =~ '.*j[a-d].*'` run over a string column of nearly unique values in three segments with null rows, projecting the id or counting, in interpreted and eager mode at one and four workers
- **THEN** the rows equal the non-null values the predicate keeps, and the scan's profile counts rows evaluated in place

#### Scenario: Relationship values evaluate on their stored bytes
- **WHEN** the same operators, with `=~` patterns `'note-02.*'` and `'note-0[0-3].*5'`, filter a relationship's string property of about 6,000 distinct values over several dictionary data pages, and `STARTS WITH`, `<>` and `=~` filter a relationship property with null values, projecting a relationship property or counting, in interpreted and eager mode at one and four workers
- **THEN** the rows equal the non-null values the predicate keeps, a null never passes, the relationship scan's profile counts values evaluated in place, and a counting `CONTAINS` copies fewer than a tenth of the property's value bytes

### Requirement: Page pins and copies of in-place string evaluation
In-place evaluation SHALL validate every dictionary index and byte range before evaluating any row, pin one dictionary data page at a time only while evaluating the rows whose values lie in it, and hold no pin once the batch's evaluation returns. A value that crosses a page boundary SHALL be evaluated on a copy in decode scratch, counted as a decode copy. The slot SHALL then hold no rows; a later stage or the projection that reads it SHALL decode it at the surviving rows.

#### Scenario: Only values that cross a page are copied
- **WHEN** `MATCH (n:ms) WHERE n.s CONTAINS 'jd' RETURN count(*)` runs at one worker over that column
- **THEN** the scan copies at least one byte (a value crossing a page) and fewer than a tenth of the column's value bytes

#### Scenario: No heap per window
- **WHEN** an id guard keeps 10 or 30 windows of that column for a `CONTAINS` stage
- **THEN** the worker heap per extra window stays within the operators' batch shell budget

#### Scenario: No heap per relationship batch
- **WHEN** a guard on the source keeps one or three sources of about 2,048 relationships each for a `CONTAINS` stage over their string property
- **THEN** the worker heap per extra source stays within the operators' batch shell budget

### Requirement: Capture of bound position runs
A relationship scan MAY capture an explicit run of bound positions instead of a bound vector's selection and SHALL say whether it does; the native and in-memory scans do. Such a capture SHALL skip nulls and other tables as the matching capture does, serve nodes in ascending offset order with equal offsets in run order, and reject a position outside the bound vector before any page read.

#### Scenario: A run equals the same nodes captured from a selection
- **WHEN** a relationship scan captures a run of positions of a bound batch holding nodes of its bound table, nodes of another table and a null
- **THEN** it serves only the bound table's nodes, in offset order, with the same children as a matching capture of a selection over the same positions

### Requirement: Storage provider interface
A database SHALL open its storage only through a storage provider: a public extension interface that opens one location (a local path or `scheme://rest`) read-only into a storage handle, which supplies the catalog, the node and relationship table sources the scan, extend and lookup operators read, and reads. Every scan, degree or count helper, and index lookup SHALL receive the read token of the execution's read, which the engine releases when the read ends. A handle MAY supply index descriptors and planner statistics; without statistics the optimizer SHALL plan from empty statistics. The engine SHALL lend a provider memory only as provider memory: a handle that allocates governed native buffers under a named purpose, given to each scan, degree or count helper and index probe context, and for derived state while the provider opens; the provider SHALL NOT receive the engine's governors, scopes or memory manager. The engine SHALL own the structures it derives over any provider's tables, such as temporal adjacencies, and SHALL close the handle exactly once, after every read ended, and then the memory holders it lent the provider.

#### Scenario: Queries over a plugin provider
- **WHEN** a database opens through a test provider over in-memory tables of 200 people who each know two others, with and without the provider's statistics
- **THEN** node counts, relationship counts, a filtered one-hop and a two-hop query return the hand-checked rows, every read the queries started is released, and closing the database closes the provider's handle once

#### Scenario: A provider failing at open
- **WHEN** a provider takes derived memory from the context, allocates from it, and then fails to open
- **THEN** the open fails with the provider's failure, the allocation is released with the derived holder, and no memory holder is reported as leaked

### Requirement: Native storage is the built-in provider
The native Ladybug v49 reader SHALL be a storage provider named `native`, registered first and selected by default, opening, checking and closing its file, page cache, indexes and statistics in the same order and under the same memory holders as before it became a provider, with no change in results. A native reader SHALL refuse a read token of another provider or another file with a format error.

#### Scenario: Native is the default
- **WHEN** the storage providers of default options are listed, and another provider is added
- **THEN** the list is `native` and `native` is selected, and adding a provider keeps `native` selected

### Requirement: Byte sources
A storage provider SHALL read the bytes of its location through a byte source: a public extension interface, selected by the location's URI scheme (`scheme://rest`) or, for a plain path, the built-in `file` source over local files. A byte source SHALL report an object's version (identity, size, modification time) without opening it, test whether an object exists, and open an object read-only for positioned reads into caller memory, and MUST NOT retain the caller's memory. The native provider SHALL take its fingerprint baseline, test its pending artifacts (the location plus `.wal`, `.wal.checkpoint`, `.shadow`) and read its pages through the byte source, and SHALL close the source it opened exactly once. A contiguous page range the native provider reads outside the page cache (the catalog and storage-metadata ranges, the hash-index header pages) SHALL cost one read request per window of at most 16 pages, not one per page, and bytes a reader skips SHALL NOT be read. WAL inspection SHALL read its artifact through the byte source of its location.

#### Scenario: A native database through a plugin byte source
- **WHEN** the native benchmark fixture is served from memory by a test byte source of scheme `mem` and opened at `mem://bucket/benchmark-small`, and the same queries run over the local fixture file
- **THEN** both return the same rows, the plain path never opens the test source, and closing the database closes the one source it opened

#### Scenario: Native rules hold over a plugin byte source
- **WHEN** a `.wal` object exists beside a `mem://` location, or the object is replaced while the database opens
- **THEN** the open fails with the pending-artifact diagnostic naming the `.wal` location without opening the source, or with `LBJ-storage-database-changed` naming the location and the identity, and no memory holder leaks

#### Scenario: A contiguous range costs one request per window
- **WHEN** a 20-page range is read to its end through a range reader over a counting byte source, and a second reader skips to the last page and reads one byte
- **THEN** the first issues two read requests (16 pages, then 4) and returns the file's bytes, the second issues one, and every source opened is closed

#### Scenario: WAL inspection through a byte source
- **WHEN** a WAL artifact is inspected at a location served by a counting byte source, and a location without a WAL suffix is inspected
- **THEN** the report equals the local inspection's, the source is opened and closed once, and the second inspection fails before opening anything

### Requirement: Denied index rebuild run-time fallback
An equality lookup through an index whose rebuild was denied SHALL return exactly the offsets the index would return, read by scanning the index's key column in the index store's snapshot: keys equal under the index's key encoding, a null probe key or stored key equal to nothing, only rows the caller's visibility admits, in ascending offset order, and truncation at the result cap reported as for an index; two visible rows with one primary key SHALL fail as corrupt, as the rebuild would. The scan's memory SHALL be the caller's read-context governor (never `DERIVED`) and SHALL be released before the lookup returns, and the scan SHALL allocate no heap object per row. The read context SHALL report mode `SCAN`, the lookups it answered by scanning, and the rebuild denials its lookups met.

#### Scenario: Benchmark equality cases on a denied rebuild
- **WHEN** every benchmark index of the index fixture is looked up with its manifest's equality cases while its rebuild is denied by a one-byte governor, including a capped lookup of a key with several rows
- **THEN** each lookup returns the native-captured offsets in ascending order, the capped lookup returns the first offset and reports truncation, the read context reports `SCAN` and one scan lookup, a primary-key lookup returns its offset or a miss, a range scan on the denied index fails with `LBJ-storage-index`, and nothing stays reserved on the denied governor

#### Scenario: Null key on a denied rebuild
- **WHEN** a null key is looked up on an index whose rebuild is denied
- **THEN** no offset is returned and the read context reports `SCAN` and one rebuild denial

#### Scenario: No object per scanned row
- **WHEN** a scan lookup runs over a table of one batch and over a table of twenty batches
- **THEN** its heap allocation per lookup differs by at most the scan state's per-batch shell budget for the extra batches

### Requirement: Measured order of scan predicates
A node scan, and an extend's relationship scan, with two or more scan predicates SHALL measure, shared by the workers of one prepared statement, per predicate the rows it is given and keeps and its evaluation time, and per predicate column its decode time, timing one batch in sixteen and adding per worker and per 64 batches only the fastest timed call per predicate and per column. A column's decode time SHALL count for the first predicate in an order that reads the column. Once every predicate has been given and timed on at least 4096 rows, the scan SHALL place, position by position, the predicate with the least evaluation and outstanding decode time per row over the share of rows it drops, a predicate that drops no row last, with every predicate that may raise kept behind every predicate applied before it in application order. It SHALL switch to that order only when its expected time per input row, from the measured costs and keep shares under independence, is more than 5 % below that of the current order. A worker SHALL adopt a new order only between batches, and the order SHALL change neither rows nor errors. The profile SHALL count each adoption as `PREDICATE_ORDER_CHANGES`. Measuring, ordering and adopting SHALL allocate no heap object and no native memory per batch.

#### Scenario: A badly planned scan moves the selective predicate ahead
- **WHEN** `MATCH (p:P) WHERE p.a % 1 = 0 AND p.b % 50 = 0 RETURN count(p.id)` runs over 600,000 nodes, both conjuncts with the same default estimate, interpreted and adaptive, at one and four workers
- **THEN** `EXPLAIN` lists `p.a % 1 = 0` first, the one-worker profile counts at least one `PREDICATE_ORDER_CHANGES`, and every count equals the hand count of `b % 50 = 0`

#### Scenario: A well planned scan keeps its order
- **WHEN** the same conjuncts run in the opposite order
- **THEN** the profile counts no `PREDICATE_ORDER_CHANGES` and the count is unchanged

#### Scenario: A predicate that may raise stays behind its guards
- **WHEN** the measurements rank a predicate that may raise ahead of a predicate applied before it
- **THEN** the measured order keeps it behind that predicate

#### Scenario: A shared column's decode does not move the order
- **WHEN** two predicates read the same column, its decode costs more than either evaluation, and the order without the decode would favour the later predicate but with it gains under 5 %
- **THEN** the order does not change

#### Scenario: A small gain keeps the order
- **WHEN** the measured order would save at most 5 % of the expected time per row, or some predicate has fewer than 4096 measured rows
- **THEN** the order does not change

#### Scenario: The measured order allocates nothing per batch
- **WHEN** the badly planned scan runs warm over 600,000 and over 1,800,000 nodes at one worker, both switching the order
- **THEN** the worker heap grows by at most the allocation helper's tolerance per extra scan batch
