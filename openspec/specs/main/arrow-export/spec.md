# arrow-export Specification

## Purpose

The Arrow C Data Interface export contract (compatibility level A0): how in-process clients receive query results and session tables as Arrow streams, which buffers cross zero-copy, which are copied, and how ownership returns to Ladybug4j through release callbacks.

## Requirements

### Requirement: Stream export fills a consumer-allocated stream
Exporting SHALL fill an `ArrowArrayStream` base struct that the consumer allocated and passed by address. Every schema, array, child struct, buffer, string, and private-data block the stream hands out SHALL be allocated and owned by Ladybug4j and freed only from its release callback. Ladybug4j MUST NOT keep the stream address, or any other consumer address, after the export call returns.

#### Scenario: Consumer owns only the base struct
- **WHEN** a result is exported into a stream struct allocated by the consumer, and the consumer then reads every batch and releases every array and the stream
- **THEN** every structure the stream handed out was allocated by Ladybug4j, all of them are freed by their release callbacks, and the export's allocator reports zero bytes afterwards

#### Scenario: Zero address
- **WHEN** an export is requested with stream address zero
- **THEN** the call fails with the invalid-argument client error and nothing is allocated

### Requirement: Logical type mapping
Each exported column SHALL use one fixed Arrow type per logical type: `INT64` and `SERIAL` as `int64`, `INT32` as `int32`, `INT16` as `int16`, `INT8` as `int8`, `UINT64` as `uint64`, `UINT32` as `uint32`, `UINT16` as `uint16`, `UINT8` as `uint8`, `INT128` as `decimal128(38, 0)`, `DECIMAL(p, s)` as `decimal128(p, s)` for every precision, `DOUBLE` as `float64`, `FLOAT` as `float32`, `DATE` as `date32` (days), `TIMESTAMP` as `timestamp(us)`, `TIMESTAMP_SEC` as `timestamp(s)`, `TIMESTAMP_MS` as `timestamp(ms)`, `TIMESTAMP_NS` as `timestamp(ns)`, `TIMESTAMP_TZ` as `timestamp(us, UTC)`, `INTERVAL` as `month_day_nano` (format `tin`, a divergence from native's `tDu`, which cannot hold months and days), `BOOL` as `bool`, `STRING` and `JSON` as `large_utf8` (`JSON` beyond native, which refuses it), `BLOB` as `large_binary`, `UUID` as `fixed_size_binary(16)` with the `arrow.uuid` extension metadata, and `INTERNAL_ID` as a non-nullable-children `struct<offset: int64, table: int64>`. Column names SHALL be the result's column names, in result order. Query-admitted LIST SHALL export as `list` (`+l`), ARRAY as `fixed_size_list` (`+w:<size>`), STRUCT as `struct` (`+s`) with its field names, MAP as `map` (`+m`) of a non-nullable `entries` struct with a non-nullable `KEY` and a nullable `VALUE`, and UNION as a dense union (`+ud:0,...,n-1`) of its members without the tag, all with recursive complete child schemas; nested STRING and JSON children SHALL retain the existing structural `utf8` mapping, and nested BLOB children SHALL export as `binary`. Query-admitted NODE and REL values SHALL export as `struct` (`+s`) with their fields in type order, `_ID`, `_SRC` and `_DST` as the INTERNAL_ID struct and `_LABEL` as `utf8`, and the field of each value SHALL carry the metadata entry `ladybug4j.graph_value` with value `node` or `rel`. Query-admitted graph lists SHALL export as `list` (`+l`) of such a value field. Query-admitted RECURSIVE_REL values SHALL export as `struct` (`+s`) with the children `_NODES` and `_RELS`, each a graph list, and the top-level field SHALL carry `ladybug4j.graph_value` with value `path`. A column of any other logical type, `UINT128` included as in native `v0.22.1`, SHALL fail with a stable unsupported-feature diagnostic at prepare, before anything is executed or handed out.

#### Scenario: Schema of a mixed result
- **WHEN** a result with columns of types `INT64`, `INT32`, `DATE`, `BOOL`, `STRING`, and `INTERNAL_ID` is exported
- **THEN** the stream's schema has format strings `l`, `i`, `tdD`, `b`, `U`, and `+s` with children `offset` (`l`) and `table` (`l`), in that order and with the result's column names

#### Scenario: Schema of narrow, unsigned, and floating columns
- **WHEN** a result with columns of types `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, and `FLOAT` is exported
- **THEN** the stream's schema has format strings `s`, `c`, `L`, `I`, `S`, `C`, `g`, and `f`, in that order

#### Scenario: SERIAL as int64 without a copy
- **WHEN** a result with a `SERIAL` column is exported and imported with pyarrow
- **THEN** the column's format string is `l`, as native `v0.22.1` exports it, the imported values equal the stored values, and the export records no copied bytes for the column

#### Scenario: Unsigned extremes round-trip
- **WHEN** `UINT8` 255, `UINT64` 2^64 − 1 and `INT8` -128 columns from a query are exported and imported with pyarrow
- **THEN** the imported Python values are 255, 18446744073709551615 and -128

#### Scenario: Strings diverge from native only in offset width
- **WHEN** a `STRING` column is exported and imported by an Arrow consumer
- **THEN** its type is `large_utf8`, not native `v0.22.1`'s `utf8`, and every value equals the value native would return for the same row

#### Scenario: INT128 as decimal128 without a copy
- **WHEN** a result with an `INT128` column holding `-2^127`, `2^127 − 1`, and a null is exported and imported with pyarrow
- **THEN** the column's format string is `d:38,0`, the imported values equal the exact integers with the null in place, and the export records no copied bytes for the column

#### Scenario: Decimals of every physical width
- **WHEN** a result with `DECIMAL(4, 2)`, `DECIMAL(9, 0)`, `DECIMAL(18, 3)` and `DECIMAL(38, 10)` columns holding negative values, zero, each precision's extremes and a null is exported and imported with pyarrow
- **THEN** the formats are `d:4,2`, `d:9,0`, `d:18,3` and `d:38,10`, every imported `Decimal` equals the exact value with the null in place, the `DECIMAL(38, 10)` column records no copied bytes, and each narrower column records its widened bytes under the decimal-widening copy reason

#### Scenario: Timestamps without a copy
- **WHEN** a result with `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` columns holding values before the epoch, each unit's `INT64` extremes and a null is exported and imported with pyarrow
- **THEN** the formats are `tsu:`, `tss:`, `tsm:`, `tsn:` and `tsu:UTC`, as native `v0.22.1` exports them, the imported integer values equal the stored values with the null in place, and the export records no copied bytes for the columns

#### Scenario: UINT128 is not exportable
- **WHEN** `MATCH (n:T) RETURN SUM(n.u64)` or a query returning a `UINT128` property is prepared for export
- **THEN** preparation fails with the stable Arrow-export unsupported diagnostic naming `UINT128`, and nothing is executed

#### Scenario: Unsupported column type
- **WHEN** a query whose result contains a column whose logical type has no export mapping is prepared
- **THEN** preparation fails with the stable Arrow-export unsupported diagnostic naming the type, and nothing is executed

#### Scenario: Query list and array schema
- **WHEN** `RETURN [1,NULL], array_value('a','b'), [[1],[2]]` is exported
- **THEN** the schema is list<int64>, fixed_size_list<utf8,2>, list<list<int64>> and imported values equal the query values with nulls preserved

#### Scenario: Query struct, map and union schema
- **WHEN** `RETURN {a: 1, b: 'x'} AS s, map(['k'], [1]) AS m, union_value(n := 2) AS u` is exported and imported with pyarrow
- **THEN** the formats are `+s` with children `a` (`l`) and `b` (`u`), `+m` with child `entries` (`+s`) holding `KEY` (`u`) and `VALUE` (`l`), and `+ud:0` with child `n` (`l`), and the imported values are `{a: 1, b: 'x'}`, `[('k', 1)]` and `2`

#### Scenario: Node and relationship schema
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r` is exported over `P(id INT64 PRIMARY KEY, name STRING, score INT32)` and `KNOWS(since DATE, w INT64)`
- **THEN** `a` is `+s` with children `_ID` (`+s` of `offset` and `table`), `_LABEL` (`u`), `id` (`l`), `name` (`u`) and `score` (`i`) and metadata `ladybug4j.graph_value=node`; `r` is `+s` with children `_SRC`, `_DST`, `_LABEL`, `_ID`, `since` (`tdD`) and `w` (`l`) and metadata `ladybug4j.graph_value=rel`; the child names, order and formats other than STRING width equal the schema native `v0.22.1` exports for the same query, captured through `liblbug`

#### Scenario: Path schema
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p, nodes(p) AS ns` is exported
- **THEN** `p` is `+s` with metadata `ladybug4j.graph_value=path` and children `_NODES` (`+l` of a node `+s` with metadata `node`) and `_RELS` (`+l` of a relationship `+s` with metadata `rel`); `ns` is `+l` of a node `+s` with metadata `node`; and the child names, order and formats other than STRING width equal the schema native `v0.22.1` exports for the same query, captured through `liblbug`

#### Scenario: Interval schema and values
- **WHEN** a result with an `INTERVAL` column holding `1 year 2 months 3 days 04:05:06.5`, a negative value and a null is exported and imported with pyarrow
- **THEN** the format is `tin`, the type is `month_day_nano_interval`, each imported value has the stored months and days and nanoseconds equal to its microseconds times 1000, and the null stays in place

### Requirement: Values round-trip exactly
Every exported value SHALL equal the value the Java batch accessors return for the same query, batch, row, and column, including nulls. With one worker, batches SHALL concatenate to the result's rows in order.

#### Scenario: Round trip through an Arrow importer
- **WHEN** a query is run with one worker twice, once read through the Java result and once exported and imported with an Arrow C Data importer
- **THEN** both have the same batches and row count, and every imported cell equals the Java batch accessor value, with nulls in the same positions

#### Scenario: Empty result
- **WHEN** a result with zero rows is exported
- **THEN** the stream yields its schema and then end of stream, without any batch with rows

#### Scenario: All-null column
- **WHEN** a column whose every value is null is exported
- **THEN** every imported value of that column is null and the column's null count equals the batch length

### Requirement: Zero-copy and counted copies
Fixed-width value buffers, string offsets and string bytes, internal-ID children, and validity bitmaps SHALL be exported zero-copy as views of the result batch's own buffers, and each exported buffer SHALL cover only its batch's rows. Packing one-byte `BOOL` values into Arrow bits , widening the 2-, 4- and 8-byte values of a `DECIMAL` of precision 18 or less into 16-byte `decimal128` values, converting `INTERVAL` values to `month_day_nano`, and converting `UUID` values from their stored little-endian `INT128` with the top bit flipped to the 16 big-endian bytes of `arrow.uuid` SHALL be the only copies of query-result data at export, each counted once per exported batch: the packing as an interop copy, the widening under the decimal-widening copy reason, the interval conversion under the interval copy reason, and the UUID conversion under the UUID copy reason. A `DECIMAL` of precision above 18 and an `INT128` SHALL be exported zero-copy. Only result-batch buffers and buffers the export itself allocates SHALL be exported, never mapped pages or spill files.

#### Scenario: Zero-copy buffers
- **WHEN** a result with `INT64`, `STRING`, and `INTERNAL_ID` columns is exported
- **THEN** the exported buffers address the result batches' own buffers, and neither the interop copy counter nor the memory status's export copy bytes change

#### Scenario: Per-batch string buffers
- **WHEN** a `STRING` column of several batches is exported
- **THEN** every exported batch's offsets start at zero and its data buffer's length equals its last offset, so the batches' data buffer lengths sum to the column's total string bytes

#### Scenario: Boolean copy is counted
- **WHEN** a result with one `BOOL` column of `n` rows is exported and read to its end
- **THEN** the interop copy counter grows by the packed bitmap bytes of every batch, once per batch

#### Scenario: No pages are exported
- **WHEN** any result is exported
- **THEN** every exported buffer lies inside a buffer of a result batch or of the export itself, so none lies inside a page-cache frame or a mapped file region

#### Scenario: Decimal widening is counted
- **WHEN** a result with one `DECIMAL(9, 2)` column of `n` rows is exported and read to its end
- **THEN** the decimal-widening copy counter and the memory status's export copied bytes grow by 16 bytes per row of every batch, once per batch, the export interop copy bytes are unchanged, and the column's validity bitmap is the batch's own

#### Scenario: Interval conversion is counted
- **WHEN** a result with one `INTERVAL` column of `n` rows is exported and read to its end
- **THEN** the interval copy counter and the memory status's export copied bytes grow by 16 bytes per row of every batch, once per batch, the interop and decimal-widening copy bytes are unchanged, and the column's validity bitmap is the batch's own

### Requirement: Export copies are reported
The copies of an export SHALL be added to the database memory status's export copy bytes as each batch is handed to the consumer. An export that fails before the consumer receives the stream, and a batch that is never handed out, SHALL report no copy.

#### Scenario: Boolean copy in the memory status
- **WHEN** a result with one `BOOL` column of `n` rows is exported and read to its end
- **THEN** the memory status's export interop copy bytes and export copied bytes each grow by the packed bitmap bytes of every batch

#### Scenario: An export that fails reports no copy
- **WHEN** an export fails before the consumer receives the stream
- **THEN** the memory status's export copy bytes are unchanged

### Requirement: Factorized and dictionary data
Factorized rows SHALL be flattened only by the result collector, as a counted result copy, and export SHALL add no further flattening. A dictionary-encoded string column SHALL be exported as an Arrow dictionary array only when the dictionary's lifetime is covered by the exported result's leases; otherwise its strings SHALL be materialized and the copy counted.

#### Scenario: Flattening is not repeated at export
- **WHEN** a query whose plan produces factorized tuples is run and exported
- **THEN** the result-copy counter grew during execution, and the export adds no copy to the memory status's export copy bytes

### Requirement: Validity tails are zero
Every exported validity bitmap SHALL have its bits beyond the batch length, up to the end of the bitmap's last byte, set to zero.

#### Scenario: Tail bits of a short last batch
- **WHEN** a nullable column of 70 rows is exported
- **THEN** the last batch's validity bitmap has bits 70 to the end of its last byte equal to zero

### Requirement: Exported results stay accounted until release
The bytes of every batch handed out by an exported stream SHALL stay in `CLIENT_RESULTS` under the result's holder at least until that batch's array is released; the release SHALL mark the batch's slices of the result-stream region closed, and their bytes SHALL return when their region epoch closes. Bytes allocated for the export itself, such as packed Boolean bitmaps, SHALL be slices of the same region with the same lifetime. The holder SHALL close when the stream and every array obtained from it are released, whichever is last.

#### Scenario: Bytes held while arrays are live
- **WHEN** a result is exported, the consumer imports one batch, releases the stream, and keeps the batch
- **THEN** the result's holder still holds that batch's bytes in `CLIENT_RESULTS`, and the batch stays readable

#### Scenario: Last release returns the bytes
- **WHEN** the consumer then releases the kept batch
- **THEN** the result's holder disappears from the memory status and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Release marks the slices closed
- **WHEN** an exported batch whose arrays and export buffers are slices of the result's region is released while the result's holder stays open
- **THEN** the region has no open slice left for that batch, and its bytes return to zero only once the holder's last token is released

### Requirement: Release exactly once, in any order
Each release callback SHALL release its structure exactly once and mark it released as the C Data Interface requires. The stream and its arrays SHALL be releasable in any order, and each byte of the result SHALL be returned exactly once: the bytes of an epoch retired at the retention cap when its last array is released, every other byte when the last of the stream and its arrays is released.

#### Scenario: Arrays released after the stream
- **WHEN** a consumer reads all batches, releases the stream first, and then the batches in reverse order
- **THEN** every release succeeds, the bytes are returned once after the last release, and no leak or double release is reported

#### Scenario: Released struct is marked
- **WHEN** an exported array is released
- **THEN** its `release` member is null afterwards, and the bytes it covered are returned at most once

### Requirement: Release is thread-safe and non-blocking
Release callbacks SHALL be callable from any thread, including a native thread that was never attached to the JVM, and concurrently with each other. They MUST NOT wait on a lock held across query execution or I/O, MUST NOT wait for any timeout, and MUST NOT call back into the consumer. A release that drops the last authority of a result-stream region epoch SHALL close that epoch's segment scope and return its bytes on the releasing thread.

#### Scenario: Release from an unattached native thread
- **WHEN** an exported array's release callback is invoked on a native thread created outside the JVM
- **THEN** the release completes, the bytes are returned once the export is fully released, and the thread is not left attached to the JVM

#### Scenario: Concurrent releases
- **WHEN** the batches of one export are released concurrently from several threads, many times with a fixed seed
- **THEN** every run returns the result's bytes exactly once and reports no leak

### Requirement: Exported results outlive their database
Closing the database while exports are live SHALL complete every other close step, SHALL cancel the export's query if its stream has not ended, SHALL leave every array already handed out readable, and SHALL NOT report the exported results as leaks. Releasing them after the database closed SHALL return their bytes.

#### Scenario: Release after database close
- **WHEN** a result is exported, a batch is imported, the database is closed, and the consumer then reads the imported batch and releases it and the stream
- **THEN** the database close succeeds without a leak report, the values read are correct, and the release returns the result's bytes to zero

#### Scenario: get_next after database close
- **WHEN** the database of an exported stream that has not ended is closed
- **THEN** the next `get_next` fails with an error whose `get_last_error` starts with `LBJ-processor-execution-cancelled`

### Requirement: Batch production allocates bounded memory
Producing each exported batch SHALL allocate no native memory other than the packed bitmap of each `BOOL` column, the widened values of each narrow `DECIMAL` column, the converted values of each `INTERVAL` column or nested leaf, and a bounded number of Java objects that depends on the column count and not on the batch's row count.

#### Scenario: Allocation per batch
- **WHEN** fixed-width batches of 1,024 and of 16,384 rows of the same columns are exported
- **THEN** the per-thread allocated heap bytes per batch, under the steady-state allocation measurement, are equal within a documented constant and under the documented per-column budget, and no native allocation is made

#### Scenario: Allocation with an interval column
- **WHEN** batches of 1,024 and of 16,384 rows with an `INTERVAL` column are exported
- **THEN** the heap allocated per batch stays within the same per-column budget, and the only native allocation is one conversion buffer per interval column

### Requirement: A0 is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types, with the zero-copy and copy cases of each type stated.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for `INT64`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `BOOL`, `STRING`, `BLOB`, `UUID`, `JSON`, `INT128`, `DECIMAL`, `INTERNAL_ID`, query-admitted `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` shapes, and admitted `NODE` and `REL` values, marks `SERIAL` as `int64`, marks `BOOL` as copied and `STRING` as `large_utf8`, marks INT128 as decimal128(38,0), marks DECIMAL as decimal128(p,s), zero-copy for precisions above 18 and widened with a counted copy otherwise, marks the timestamp types as Arrow timestamps of their unit, zero-copy, with `TIMESTAMP_TZ` in the `UTC` time zone, marks `INTERVAL` as `month_day_nano` with a counted conversion, also for nested leaves, lists recursive list, fixed-size-list, struct, map and dense-union child mappings and their zero-copy buffers, states that NODE and REL export as structs, and lists no other query type as exportable

### Requirement: The stream pulls from the running query
Exporting a result SHALL hand the consumer a stream over the running query: each `get_next` SHALL take the next result batch from the query's hand-off, waiting as specified for streamed results, and SHALL export exactly that batch as one Arrow array. The end of the query's stream SHALL be the end of the Arrow stream.

#### Scenario: One array per result batch
- **WHEN** a result of several result batches is exported and read to its end
- **THEN** the consumer receives one array per result batch, with the same row counts, and then end of stream

#### Scenario: Backpressure through get_next
- **WHEN** an exported query's result is many times larger than the hand-off capacity and the consumer pauses after its first `get_next`
- **THEN** the query's workers park, and the result's bytes held in `CLIENT_RESULTS` stay within the bound of the processor pipeline-runtime scenario "Slow consumer bounds memory" until the consumer calls `get_next` again

### Requirement: Stream errors through get_last_error
A failure, cancellation, or timeout of the query, or a release of the stream's handle owner that ends it, SHALL make `get_next` return a non-zero error code. `get_last_error` SHALL then return text that starts with the failure's stable diagnostic. Every later `get_next` SHALL fail the same way.

#### Scenario: Error after the first batch
- **WHEN** the exported query fails with an evaluation error after the consumer imported its first batch
- **THEN** the next `get_next` fails, `get_last_error` starts with the evaluation error's stable diagnostic, and the first batch stays readable until released

#### Scenario: Cancel during get_next
- **WHEN** a consumer thread is blocked in `get_next` waiting for a batch and another thread cancels the handle
- **THEN** `get_next` returns within the join timeout with an error whose `get_last_error` starts with `LBJ-processor-execution-cancelled`

### Requirement: Single consumer of get_next
A stream's `get_next` and `get_schema` SHALL have a single consumer at a time. A call that starts while another `get_next` of the same stream is in progress SHALL fail at once with a non-zero error code and a `get_last_error` text naming the client invalid-state code, and SHALL NOT disturb the call in progress.

#### Scenario: Concurrent get_next
- **WHEN** two threads call `get_next` on the same stream while the query has no batch ready
- **THEN** one call fails at once with the invalid-state text, and the other returns the next batch or the end of the stream

### Requirement: Export coverage at prepare
Every logical type that can reach a result column SHALL have an export mapping. A query whose result column has a type without one SHALL fail at prepare with the stable Arrow-export type diagnostic, and no export SHALL fail for a column type.

#### Scenario: Every executable result type is exportable
- **WHEN** every logical type that the binder can project into a result column is enumerated
- **THEN** each has an export mapping

#### Scenario: Unmapped type fails at prepare
- **WHEN** a query projecting a column of a type without an export mapping is prepared
- **THEN** preparation fails with `LBJ-main-arrow-export-type`, and no handle is created

### Requirement: Live exports are counted process-wide
The process SHALL count its live exported streams and arrays: a stream from its export until its release, and an array from its `get_next` until its release. The count SHALL cover exports of every session and database, including closed ones, and SHALL be readable from any thread without blocking.

#### Scenario: Count follows releases
- **WHEN** a result is exported, two batches are imported, and then the stream and the two arrays are released one by one
- **THEN** the count rises by one for the stream and one for each array, and returns to its earlier value after the last release

#### Scenario: Count after database close
- **WHEN** the database of a live export is closed
- **THEN** the count still includes the export's stream and arrays until they are released

### Requirement: Java callers export a query result
A Java caller SHALL be able to export a `QueryResult` from executing a prepared statement into a consumer-allocated Arrow stream, with the same schema, values, copies, accounting and release rules as a client-session export. The stream SHALL take the result over. A result that was closed, already exported, or that already handed out a batch SHALL fail with an invalid-state error without touching the address.

#### Scenario: Re-executed statement exported each time
- **WHEN** one prepared statement is executed three times and each result is exported into its own stream, imported and read to the end
- **THEN** all three streams yield the same rows, the statement is prepared only once, and after every stream is released no export is live and no result bytes remain accounted

#### Scenario: Same behavior as the client session
- **WHEN** a query is exported once through a client-session handle and once through the Java export of an executed prepared statement
- **THEN** both streams have the same schema and values, and both record the same copied bytes per copy reason

#### Scenario: Result already read
- **WHEN** a caller takes one batch from a result and then exports it
- **THEN** the export fails with an invalid-state error, the address is untouched, and the result can still be read and closed by the caller

#### Scenario: Exported twice
- **WHEN** a caller exports a result a second time
- **THEN** the second export fails with an invalid-state error, the address is untouched, and the first stream is unaffected

### Requirement: Structural nested export foundation
Internally constructed results SHALL support recursive Arrow list, fixed-size-list, struct, map and dense-union fields with complete child schemas. Public nested query binding and A0 claims SHALL include only admitted LIST, ARRAY, STRUCT, MAP and UNION shapes, admitted NODE and REL values, graph lists and top-level admitted RECURSIVE_REL values. A parameterless nested type ID SHALL be insufficient to construct an export schema.

#### Scenario: Internal nested stream
- **WHEN** an internally constructed batch contains LIST(INT64), ARRAY(STRING, 2), STRUCT(a BOOL, b LIST(INT64)), MAP(STRING, INT64) and UNION(i INT64, s STRING)
- **THEN** its stream schema uses list, fixed-size-list, struct, map and dense union with the declared children, and imported values equal the batch values

#### Scenario: Incomplete schema
- **WHEN** an internal export is requested with a nested type lacking child types, field names, array size, map key or value, or union member IDs, or with a field-less NODE or REL
- **THEN** it fails before acquiring publication retains or handing out a stream

#### Scenario: Public support is unchanged
- **WHEN** the support matrix is regenerated after path value queries succeed
- **THEN** it claims the admitted nested shapes, NODE and REL values, graph lists and RECURSIVE_REL values for Q1 and A0

### Requirement: Nested buffers publish without conversion
A canonical nested result batch SHALL publish its parent and child value, offset, type-ID and validity buffers by retained views, with no nested-specific copy or native allocation during batch production, except that the value buffer of an `INTERVAL` leaf SHALL be replaced by its counted `month_day_nano` conversion, and that of a `UUID` leaf by its counted `arrow.uuid` conversion. Existing scalar-leaf export rules SHALL continue to apply. Any selection gathering or slice normalization SHALL occur in result materialization, be counted, and never be repeated by export.

#### Scenario: Recursive address identity
- **WHEN** a canonical list-of-struct or dense-union result is exported
- **THEN** all parent and descendant buffers address their result-batch storage, every array length and offset range is bounded, and no nested interop copy is recorded

#### Scenario: Selected slice reaches a result
- **WHEN** selected nonzero-base nested input rows are collected into a result and exported
- **THEN** collection preserves row order and values, reports the result-copy bytes, and export adds no nested normalization copy

#### Scenario: Only interval leaves are converted
- **WHEN** a `STRUCT(a INT64, b INTERVAL, c STRING)` result is exported
- **THEN** the `a` and `c` buffers, the struct validity and the `b` validity address result-batch storage, and only the `b` value buffer is an export-owned conversion

### Requirement: Recursive nested export ownership
Publication SHALL retain every referenced descendant until the owning array is released. Parent release SHALL release its child structures exactly once; a child already released by a conforming consumer SHALL not be released twice. Failure before handoff SHALL roll back every acquired retain. All existing cross-thread, cancellation, database-close and consumer-memory ownership rules SHALL apply recursively.

#### Scenario: Database closes before nested array
- **WHEN** an imported nested array stays live after its stream, query and database close
- **THEN** every descendant remains readable, CLIENT_RESULTS still accounts its bytes, and the final array release returns the bytes exactly once

#### Scenario: Partial recursive publication fails
- **WHEN** publication fails after retaining a parent and some descendants but before handing out an array
- **THEN** no partial array escapes, every acquired retain is released, copy counters are unchanged and live-export counts return to baseline

#### Scenario: Nested release stress
- **WHEN** nested arrays are released in reverse order, from foreign threads, by consumer GC, during cancellation, or on subprocess exit with live arrays
- **THEN** the existing bridge lifetime rules hold with no leak, double release, stale memory access or JVM shutdown while exports remain live

### Requirement: Nested export allocation bound
After schema setup and warmup, nested batch export SHALL allocate only a documented constant number of metadata shells per schema node and scalar-leaf copy buffers, including one conversion buffer per `INTERVAL` leaf. Allocation SHALL not scale with parent rows or child values, and repeated child traversal SHALL allocate no heap arrays.

#### Scenario: Parent and child size scaling
- **WHEN** the same nested schema exports batches with 1024 and 16384 parents and independently varied child lengths
- **THEN** heap allocations under the steady-state allocation measurement stay within the documented schema-node allowance, and native allocation counters show no nested-specific batch allocation

#### Scenario: Interval leaf scaling
- **WHEN** the same schema with an `INTERVAL` leaf exports batches of 1024 and 16384 parents with varied child lengths
- **THEN** heap allocation stays within the schema-node allowance, and native allocation is one conversion buffer per interval leaf

### Requirement: Query list exports retain descendants
Query-produced LIST/ARRAY arrays SHALL inherit the existing recursive retain/release, copy and client-memory rules. After materialization, export SHALL borrow canonical result-owned child buffers without a list conversion copy, apart from the counted conversion of `INTERVAL` leaves. Public Python imports SHALL preserve parent and child nulls and fixed sizes after stream and database closure until consumer release.

#### Scenario: Release stress for actual list queries
- **WHEN** arrays from native-scanned and expression-produced lists are released in reverse order, on foreign threads, by GC, during cancellation or on subprocess exit
- **THEN** no child is released twice or prematurely, client bytes remain accounted until final release and all counters eventually return to baseline

### Requirement: Union and map export follow the stored values
A union SHALL export each row's own tag as its Arrow type ID, a null union as type ID 0 referencing a null member-zero value, and no validity buffer. A map with a null key SHALL fail its batch with native's `Cannot convert map with null key to Arrow: ` message followed by the map in native value format, through the stream's error path.

#### Scenario: Same-typed union members
- **WHEN** a stored `UNION(a INT64, b INT64)` row with tag 1 is exported
- **THEN** its Arrow type ID is 1; native `v0.22.1` exports type ID 0 for it, and this recorded divergence is pinned by a test

#### Scenario: Null map key
- **WHEN** a query returns `map([1, NULL], [2, 3])` through a stream
- **THEN** `get_next` fails, `get_last_error` reports `Cannot convert map with null key to Arrow: {1=2, =3}`, batches handed out before stay valid, and no retains leak

### Requirement: Query struct, map and union exports retain descendants
Query-produced STRUCT, MAP and UNION arrays SHALL inherit the recursive retain/release, copy and client-memory rules of nested exports. After materialization, export SHALL borrow canonical result-owned child buffers without a nested conversion copy, apart from the counted conversion of `INTERVAL` leaves.

#### Scenario: Release stress for actual nested queries
- **WHEN** arrays from native-scanned and expression-produced structs, maps and unions are released in reverse order, on foreign threads, by GC, during cancellation or on subprocess exit
- **THEN** no child is released twice or prematurely, client bytes remain accounted until final release, and all counters return to baseline

### Requirement: Graph value exports follow nested ownership
Exported NODE, REL, graph list and RECURSIVE_REL arrays SHALL borrow the result-owned struct and child buffers without a conversion copy, apart from the counted conversion of `INTERVAL` property fields, and SHALL follow the recursive retain/release, copy-accounting and client-memory rules of struct exports. Every exported value SHALL equal the value the Java batch accessors return, including null fields.

#### Scenario: Value round trip
- **WHEN** node values of a multi-label variable with missing and null properties and relationship values of two groups are exported and imported with pyarrow
- **THEN** each imported row equals the Java batch value, absent properties are null fields, and the export records no nested conversion copy

#### Scenario: Release stress for graph values
- **WHEN** exported node, relationship, graph list and path arrays are released in reverse order, on foreign threads, by GC, during cancellation or on subprocess exit
- **THEN** no child is released twice or prematurely, client bytes remain accounted until final release, and all counters return to baseline

#### Scenario: Path round trip
- **WHEN** path values of lengths 0 to 3 over two relationship groups, with null properties, are exported and imported with pyarrow
- **THEN** each imported row equals the Java batch value, list offsets and element structs address the result's own buffers, and the export records no nested conversion copy

#### Scenario: Interval property in a graph value
- **WHEN** `MATCH (a:T)-[r:R]->(b:T) RETURN a, r` and a path over them are exported, with `INTERVAL` properties on the node and the relationship
- **THEN** those fields are `tin`, their values equal the stored ones, the copied bytes are counted, and every other field is borrowed

### Requirement: Floating values export bit-exactly
`DOUBLE` and `FLOAT` columns produced by queries, whether decoded from storage, computed, folded from constants or supplied as parameters, SHALL export without a copy as `g` and `f`, and every exported value SHALL keep its bit pattern, NaN payloads and signed zeros included.

#### Scenario: Computed and stored special values
- **WHEN** `MATCH (n:T) RETURN n.d, n.f, n.d / 0.0, -n.d, CAST(n.d AS FLOAT)` is exported over rows holding NaN, -0.0, 0.0, ±inf and subnormals, and imported with pyarrow
- **THEN** every imported bit pattern equals the Java batch accessor's, the stored values equal the node-scan fixture's, and the export records no copied bytes for these columns

#### Scenario: Aggregate DOUBLE results
- **WHEN** `MATCH (n:T) RETURN AVG(n.i64), SUM(n.f)` is exported and imported with pyarrow
- **THEN** both columns have format `g`, and the imported values equal the Java batch accessor values bit for bit

### Requirement: Interval export range
Conversion SHALL compute nanoseconds as `micros * 1000`, checked only on values a consumer can see. A visible value that overflows SHALL fail the export of that batch with the stable error `LBJ-main-arrow-export-interval-range`, whose message names the limit of about 292 years in the time part. A null row or a slot below a null parent SHALL never fail.

#### Scenario: Overflow at the top level
- **WHEN** a result holds `interval('3000000 hours')` and is exported
- **THEN** reading its batch fails with the stable error, the message names the limit, the conversion buffer is freed, and memory counters return to baseline

#### Scenario: Overflow in a nested leaf
- **WHEN** a `LIST(INTERVAL)` holds the same value
- **THEN** the export fails with the same error, and nothing leaks

#### Scenario: Largest values that fit
- **WHEN** `micros` is `Long.MAX_VALUE / 1000` and `Long.MIN_VALUE / 1000`
- **THEN** the values export exactly

#### Scenario: Null slot bytes are ignored
- **WHEN** a null row, and a struct field below a null parent, hold bytes whose `micros` would overflow
- **THEN** the export succeeds and those positions stay null

#### Scenario: Earlier batches survive
- **WHEN** a later batch of a stream fails with the interval range error
- **THEN** the batches already handed out stay valid until released, and the failure is reported through `get_last_error`

### Requirement: Interval conversion ownership
A converted `INTERVAL` buffer SHALL be owned by its exported batch, accounted as client result memory, freed only by that batch's release or by the failure path, and never shared with the result batch. Every release path of nested exports SHALL hold for it.

#### Scenario: Release stress for interval columns
- **WHEN** arrays with top-level and nested `INTERVAL` values are released in reverse order, on foreign threads, by GC, during cancellation and on subprocess exit
- **THEN** no buffer is released twice or prematurely, client bytes stay accounted until final release, and all counters return to baseline

### Requirement: UUID export
A `UUID` column or nested leaf SHALL export as fixed-size binary 16 carrying `ARROW:extension:name` `arrow.uuid` and empty `ARROW:extension:metadata`, each value the canonical UUID's 16 bytes in big-endian order, as native `v0.22.1` exports it. The conversion SHALL write an export-owned buffer once per batch and count its bytes under the `UUID_BYTES` copy reason; the validity bitmap SHALL stay the batch's own.

#### Scenario: Stored UUIDs export in canonical byte order
- **WHEN** a `UUID` column whose values include `00000000-0000-0000-0000-000000000000`, `80000000-0000-0000-8fff-ffffffffffff` and a null is exported
- **THEN** the imported bytes are the canonical big-endian bytes of each value, the null stays in place, and the copied bytes are counted under `UUID_BYTES`
