# arrow-export Specification

## Purpose

The Arrow C Data Interface export contract: how in-process clients receive query results and session tables as Arrow streams, which buffers cross zero-copy, which are copied and counted, and how ownership returns to Ladybug4j through release callbacks.

## Requirements

### Requirement: Stream export fills a consumer-allocated stream
Exporting SHALL fill an `ArrowArrayStream` base struct that the consumer allocated and passed by address. Every schema, array, child struct, buffer, string, and private-data block the stream hands out SHALL be allocated and owned by Ladybug4j and freed only from its release callback. Ladybug4j MUST NOT keep the stream address, or any other consumer address, after the export call returns.

#### Scenario: Consumer owns only the base struct
- **WHEN** a result is exported into a stream struct allocated by the consumer, and the consumer then reads every batch and releases every array and the stream
- **THEN** every structure the stream handed out was allocated by Ladybug4j, all of them are freed by their release callbacks, and the export's allocator reports zero bytes afterwards

#### Scenario: Zero address
- **WHEN** an export is requested with stream address zero
- **THEN** the call fails with the invalid-argument client error and nothing is allocated

### Requirement: Scalar type mapping
Each exported scalar column SHALL use one fixed Arrow type: INT64 and SERIAL int64, INT32 int32, INT16 int16, INT8 int8, UINT64 uint64, UINT32 uint32, UINT16 uint16, UINT8 uint8, INT128 decimal128(38, 0), DECIMAL(p, s) decimal128(p, s), DOUBLE float64, FLOAT float32, DATE date32, BOOL bool, STRING and JSON large_utf8, BLOB large_binary, INTERNAL_ID struct<offset: int64, table: int64> with non-nullable children. Column names SHALL be the result's, in result order.

#### Scenario: Scalar schema
- **WHEN** results with columns of types `INT64`, `INT32`, `DATE`, `BOOL`, `STRING`, `INTERNAL_ID`, and of `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT` are exported
- **THEN** the schemas have format strings `l`, `i`, `tdD`, `b`, `U`, `+s` (children `offset` and `table`, both `l`), and `s`, `c`, `L`, `I`, `S`, `C`, `g`, `f`, in result order with the result's column names

#### Scenario: Scalar values round-trip
- **WHEN** `UINT8` 255, `UINT64` 2^64 − 1, `INT8` -128, `SERIAL`, `STRING`, and `INT128` `-2^127`, `2^127 − 1` and null columns from a query are exported and imported with pyarrow
- **THEN** the imported values are 255, 18446744073709551615, -128, the stored serials, the strings as `large_utf8`, and the exact integers as `d:38,0` with the null in place, and no copied bytes are recorded for the `SERIAL` and `INT128` columns

#### Scenario: Decimals of every physical width
- **WHEN** a result with `DECIMAL(4, 2)`, `DECIMAL(9, 0)`, `DECIMAL(18, 3)` and `DECIMAL(38, 10)` columns holding negative values, zero, each precision's extremes and a null is exported and imported with pyarrow
- **THEN** the formats are `d:4,2`, `d:9,0`, `d:18,3` and `d:38,10`, every imported `Decimal` equals the exact value with the null in place, the `DECIMAL(38, 10)` column records no copied bytes, and each narrower column records its widened bytes under the decimal-widening copy reason

### Requirement: Temporal and UUID type mapping
TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS and TIMESTAMP_NS SHALL export as Arrow timestamps of unit us, s, ms and ns, TIMESTAMP_TZ as timestamp(us, UTC), INTERVAL as month_day_nano (`tin`) of the stored months, days, and microseconds times 1000, and UUID as fixed_size_binary(16) with `ARROW:extension:name` `arrow.uuid` and empty `ARROW:extension:metadata`, holding the canonical UUID's 16 bytes in big-endian order.

#### Scenario: Timestamps without a copy
- **WHEN** a result with `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` columns holding values before the epoch, each unit's `INT64` extremes and a null is exported and imported with pyarrow
- **THEN** the formats are `tsu:`, `tss:`, `tsm:`, `tsn:` and `tsu:UTC`, the imported integer values equal the stored values with the null in place, and the export records no copied bytes for the columns

#### Scenario: Interval schema and values
- **WHEN** a result with an `INTERVAL` column holding `1 year 2 months 3 days 04:05:06.5`, a negative value and a null is exported and imported with pyarrow
- **THEN** the format is `tin`, the type is `month_day_nano_interval`, each imported value has the stored months and days and nanoseconds equal to its microseconds times 1000, and the null stays in place

#### Scenario: Stored UUIDs export in canonical byte order
- **WHEN** a `UUID` column whose values include `00000000-0000-0000-0000-000000000000`, `80000000-0000-0000-8fff-ffffffffffff` and a null is exported
- **THEN** the imported bytes are the canonical big-endian bytes of each value, the null stays in place, and the copied bytes are counted under `UUID_BYTES`

### Requirement: Nested type mapping
Query-admitted LIST SHALL export as list (`+l`), ARRAY as fixed_size_list (`+w:<size>`), STRUCT as struct (`+s`) with its field names, MAP as map (`+m`) of a non-nullable `entries` struct of a non-nullable `KEY` and a nullable `VALUE`, UNION as dense union (`+ud:0,...,n-1`) of its members without the tag, all with recursive complete child schemas. Nested STRING and JSON children SHALL be utf8, nested BLOB binary; a nested DECIMAL or UINT128 descendant has no mapping.

#### Scenario: Query list and array schema
- **WHEN** `RETURN [1,NULL], array_value('a','b'), [[1],[2]]` is exported
- **THEN** the schema is list<int64>, fixed_size_list<utf8,2>, list<list<int64>> and imported values equal the query values with nulls preserved

#### Scenario: Query struct, map and union schema
- **WHEN** `RETURN {a: 1, b: 'x'} AS s, map(['k'], [1]) AS m, union_value(n := 2) AS u` is exported and imported with pyarrow
- **THEN** the formats are `+s` with children `a` (`l`) and `b` (`u`), `+m` with child `entries` (`+s`) holding `KEY` (`u`) and `VALUE` (`l`), and `+ud:0` with child `n` (`l`), and the imported values are `{a: 1, b: 'x'}`, `[('k', 1)]` and `2`

#### Scenario: Internal nested stream
- **WHEN** an internally constructed batch contains LIST(INT64), ARRAY(STRING, 2), STRUCT(a BOOL, b LIST(INT64)), MAP(STRING, INT64) and UNION(i INT64, s STRING)
- **THEN** its stream schema uses list, fixed-size-list, struct, map and dense union with the declared children, and imported values equal the batch values

#### Scenario: Incomplete schema
- **WHEN** an internal export is requested with a nested type lacking child types, field names, array size, map key or value, or union member IDs, or with a field-less NODE or REL, or with only a parameterless nested type ID
- **THEN** it fails before acquiring publication retains or handing out a stream

#### Scenario: Nested decimal has no export
- **WHEN** a query returning `LIST(LIST(DECIMAL(38, 2)))`, `STRUCT(a DECIMAL(4, 1))` or `MAP(STRING, UINT128)` is prepared for export
- **THEN** preparation fails with `LBJ-main-arrow-export-type`, and nothing is executed

### Requirement: Graph value type mapping
Query-admitted NODE and REL values SHALL export as struct (`+s`) of their fields in type order, `_ID`, `_SRC`, `_DST` as the INTERNAL_ID struct and `_LABEL` as utf8, the field carrying metadata `ladybug4j.graph_value` = `node` or `rel`; graph lists as list (`+l`) of such a field; a top-level RECURSIVE_REL as struct of the graph lists `_NODES` and `_RELS` with `ladybug4j.graph_value` = `path`. Values SHALL equal the Java batch accessor values, null fields included.

#### Scenario: Node and relationship schema
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r` is exported over `P(id INT64 PRIMARY KEY, name STRING, score INT32)` and `KNOWS(since DATE, w INT64)`
- **THEN** `a` is `+s` with children `_ID` (`+s` of `offset` and `table`), `_LABEL` (`u`), `id` (`l`), `name` (`u`) and `score` (`i`) and metadata `ladybug4j.graph_value=node`; `r` is `+s` with children `_SRC`, `_DST`, `_LABEL`, `_ID`, `since` (`tdD`) and `w` (`l`) and metadata `ladybug4j.graph_value=rel`; the child names, order and formats other than STRING width equal the native oracle's schema for the same query, captured through `liblbug`

#### Scenario: Path schema
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p, nodes(p) AS ns` is exported
- **THEN** `p` is `+s` with metadata `ladybug4j.graph_value=path` and children `_NODES` (`+l` of a node `+s` with metadata `node`) and `_RELS` (`+l` of a relationship `+s` with metadata `rel`); `ns` is `+l` of a node `+s` with metadata `node`; and the child names, order and formats other than STRING width equal the native oracle's schema for the same query, captured through `liblbug`

#### Scenario: Graph value round trip
- **WHEN** node values of a multi-label variable with missing and null properties, relationship values of two groups, and path values of lengths 0 to 3 over two relationship groups with null properties are exported and imported with pyarrow
- **THEN** each imported row equals the Java batch value, absent properties are null fields, list offsets and element structs address the result's own buffers, and the export records no nested conversion copy

#### Scenario: Interval property in a graph value
- **WHEN** `MATCH (a:T)-[r:R]->(b:T) RETURN a, r` and a path over them are exported, with `INTERVAL` properties on the node and the relationship
- **THEN** those fields are `tin`, their values equal the stored ones, the copied bytes are counted, and every other field is borrowed

### Requirement: Export mapping is checked at prepare
Every logical type the binder can project into a result column SHALL have an export mapping, so no export fails for a column type. A query with a result column of any other type, `UINT128` included, SHALL fail with the stable Arrow-export type diagnostic `LBJ-main-arrow-export-type` naming the type when it is prepared, or executed, under the `arrow` result format, before anything is executed or a handle is created; the check is the column check of the `arrow` format the database registers.

#### Scenario: Every executable result type is exportable
- **WHEN** every logical type that the binder can project into a result column is enumerated
- **THEN** each has an export mapping

#### Scenario: Unmapped type fails at prepare
- **WHEN** `MATCH (n:T) RETURN SUM(n.u64)`, a query returning a `UINT128` property, or any query projecting a column of a type without an export mapping is prepared for export
- **THEN** preparation fails with `LBJ-main-arrow-export-type` naming the type (`UINT128` for the first two), nothing is executed, and no handle is created

### Requirement: Values round-trip exactly
Every exported value SHALL equal the value the Java batch accessors return for the same query, batch, row, and column, including nulls. With one worker, batches SHALL concatenate to the result's rows in order. Every exported validity bitmap SHALL have its bits beyond the batch length, up to the end of its last byte, set to zero.

#### Scenario: Round trip through an Arrow importer
- **WHEN** a query is run with one worker twice, once read through the Java result and once exported and imported with an Arrow C Data importer
- **THEN** both have the same batches and row count, and every imported cell equals the Java batch accessor value, with nulls in the same positions

#### Scenario: Empty and all-null results
- **WHEN** a result with zero rows, and a column whose every value is null, are exported
- **THEN** the first stream yields its schema and then end of stream without any batch with rows; every imported value of the second column is null and its null count equals the batch length

#### Scenario: Tail bits of a short last batch
- **WHEN** a nullable column of 70 rows is exported
- **THEN** the last batch's validity bitmap has bits 70 to the end of its last byte equal to zero

### Requirement: Floating values export bit-exactly
`DOUBLE` and `FLOAT` columns produced by queries, whether decoded from storage, computed, folded from constants or supplied as parameters, SHALL export without a copy as `g` and `f`, and every exported value SHALL keep its bit pattern, NaN payloads and signed zeros included.

#### Scenario: Computed, stored and aggregate special values
- **WHEN** `MATCH (n:T) RETURN n.d, n.f, n.d / 0.0, -n.d, CAST(n.d AS FLOAT)` over rows holding NaN, -0.0, 0.0, ±inf and subnormals, and `MATCH (n:T) RETURN AVG(n.i64), SUM(n.f)`, are exported and imported with pyarrow
- **THEN** every imported bit pattern equals the Java batch accessor's, the stored values equal the node-scan fixture's, the aggregate columns have format `g`, and the export records no copied bytes for these columns

### Requirement: Zero-copy buffers
Fixed-width value buffers, string offsets and bytes, internal-ID children, validity bitmaps, and, recursively, the parent and child value, offset, type-ID and validity buffers of nested values SHALL be exported as retained views of the result batch's own buffers, each covering only its batch's rows. `DECIMAL` above precision 18 and `INT128` SHALL be zero-copy. Only result-batch and export-allocated buffers SHALL be exported, never mapped pages or spill files.

#### Scenario: Zero-copy buffers
- **WHEN** a result with `INT64`, `STRING`, `INTERNAL_ID`, list-of-struct and dense-union columns is exported
- **THEN** all parent and descendant buffers address the result batches' own buffers with bounded lengths and offset ranges, none lies inside a page-cache frame or mapped file region, and neither the interop copy counter nor the memory status's export copy bytes change

#### Scenario: Per-batch string buffers
- **WHEN** a `STRING` column of several batches is exported
- **THEN** every exported batch's offsets start at zero and its data buffer's length equals its last offset, so the batches' data buffer lengths sum to the column's total string bytes

#### Scenario: Selected slice reaches a result
- **WHEN** selected nonzero-base nested input rows are collected into a result and exported
- **THEN** collection preserves row order and values, reports the result-copy bytes, and export adds no nested normalization copy

### Requirement: Counted export copies
The only copies of query-result data at export SHALL be, each counted once per exported batch: packing one-byte BOOL values into bits (interop copy); widening DECIMAL values of precision 18 or less to 16-byte decimal128 (decimal-widening reason); converting INTERVAL values and leaves to month_day_nano (interval reason); converting UUID values from stored little-endian INT128 with the top bit flipped to big-endian `arrow.uuid` bytes (`UUID_BYTES`). Validity bitmaps SHALL stay the batch's own.

#### Scenario: Copies are counted per reason
- **WHEN** results with one `BOOL`, one `DECIMAL(9, 2)`, and one `INTERVAL` column of `n` rows are exported and read to their end
- **THEN** the interop copy counter grows by the packed bitmap bytes of every batch, the decimal-widening and interval counters each by 16 bytes per row of every batch, once per batch and each only for its column, and each column's validity bitmap is the batch's own

#### Scenario: Only interval leaves are converted
- **WHEN** a `STRUCT(a INT64, b INTERVAL, c STRING)` result is exported
- **THEN** the `a` and `c` buffers, the struct validity and the `b` validity address result-batch storage, and only the `b` value buffer is an export-owned conversion

### Requirement: Export copies are reported
The copies of an export SHALL be added to the database memory status's export copy bytes as each batch is handed to the consumer. An export that fails before the consumer receives the stream, and a batch that is never handed out, SHALL report no copy.

#### Scenario: Copies in the memory status
- **WHEN** a result with one `BOOL` column is exported and read to its end, and another export fails before the consumer receives the stream
- **THEN** the memory status's export interop copy bytes and export copied bytes each grow by the packed bitmap bytes of every batch of the first, and are unchanged by the second

### Requirement: Factorized and dictionary data
Factorized rows and selected or sliced nested rows SHALL be flattened or gathered only by the result collector, as a counted result copy, and export SHALL add no further flattening or normalization. A dictionary-encoded string column SHALL be exported as an Arrow dictionary array only when the dictionary's lifetime is covered by the exported result's leases; otherwise its strings SHALL be materialized and the copy counted.

#### Scenario: Flattening is not repeated at export
- **WHEN** a query whose plan produces factorized tuples is run and exported
- **THEN** the result-copy counter grew during execution, and the export adds no copy to the memory status's export copy bytes

### Requirement: Exported results stay accounted until release
Every handed-out batch's bytes SHALL stay in `CLIENT_RESULTS` under the result's holder at least until its array is released; the release SHALL mark the batch's result-stream region slices closed, their bytes returning when the epoch closes. Export-allocated buffers SHALL be slices of the same region, owned by their batch, never shared with the result batch, and freed only by its release or the failure path. The holder SHALL close when the stream and all its arrays are released.

#### Scenario: Bytes held while arrays are live
- **WHEN** a result is exported, the consumer imports one batch, releases the stream, keeps the batch, and later releases it
- **THEN** until that release the result's holder still holds the batch's bytes in `CLIENT_RESULTS` and the batch stays readable; afterwards the holder disappears and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Release marks the slices closed
- **WHEN** an exported batch whose arrays and export buffers are slices of the result's region is released while the result's holder stays open
- **THEN** the region has no open slice left for that batch, and its bytes return to zero only once the holder's last token is released

### Requirement: Release exactly once, in any order
Each release callback SHALL release its structure exactly once and mark it released as the C Data Interface requires. The stream and its arrays SHALL be releasable in any order, and each byte of the result SHALL be returned exactly once: the bytes of an epoch retired at the retention cap when its last array is released, every other byte when the last of the stream and its arrays is released.

#### Scenario: Arrays released after the stream
- **WHEN** a consumer reads all batches, releases the stream first, and then the batches in reverse order
- **THEN** every release succeeds, each released struct's `release` member is null afterwards, the bytes are returned once after the last release, and no leak or double release is reported

#### Scenario: Last release while production is finishing
- **WHEN** a consumer reads the end of a stream and releases every array and the stream while the thread ending production has not yet reported production done
- **THEN** the result's holder is closed and `CLIENT_RESULTS` holds none of its bytes when that last release returns

### Requirement: Release is thread-safe and non-blocking
Release callbacks SHALL be callable from any thread, including a native thread that was never attached to the JVM, and concurrently with each other. They MUST NOT wait on a lock held across query execution or I/O, MUST NOT wait for any timeout, and MUST NOT call back into the consumer. A release that drops the last authority of a result-stream region epoch SHALL close that epoch's segment scope and return its bytes on the releasing thread.

#### Scenario: Release from an unattached native thread
- **WHEN** an exported array's release callback is invoked on a native thread created outside the JVM
- **THEN** the release completes, the bytes are returned once the export is fully released, and the thread is not left attached to the JVM

#### Scenario: Concurrent releases
- **WHEN** the batches of one export are released concurrently from several threads, many times with a fixed seed
- **THEN** every run returns the result's bytes exactly once and reports no leak

### Requirement: Recursive nested export ownership
Publication SHALL retain every descendant of a nested, graph, or path array until the owning array is released. Parent release SHALL release its child structures exactly once and SHALL NOT release a child a conforming consumer already released. Failure before handoff SHALL roll back every acquired retain. Every cross-thread, cancellation, database-close and client-memory rule here SHALL apply recursively; imported values keep parent and child nulls and fixed sizes until release.

#### Scenario: Database closes before nested array
- **WHEN** an imported nested array stays live after its stream, query and database close
- **THEN** every descendant remains readable, CLIENT_RESULTS still accounts its bytes, and the final array release returns the bytes exactly once

#### Scenario: Partial recursive publication fails
- **WHEN** publication fails after retaining a parent and some descendants but before handing out an array
- **THEN** no partial array escapes, every acquired retain is released, copy counters are unchanged and live-export counts return to baseline

#### Scenario: Nested release stress
- **WHEN** arrays from internally built, native-scanned and expression-produced lists, arrays, structs, maps, unions, node, relationship, graph-list and path values, and top-level and nested `INTERVAL` values, are released in reverse order, from foreign threads, by consumer GC, during cancellation, or on subprocess exit with live arrays
- **THEN** no child or conversion buffer is released twice or prematurely, client bytes remain accounted until final release, all counters return to baseline, and the JVM does not shut down while exports remain live

### Requirement: Exported results outlive their database
Closing the database while exports are live SHALL complete every other close step, SHALL cancel the export's query if its stream has not ended, SHALL leave every array already handed out readable, and SHALL NOT report the exported results as leaks. Releasing them after the database closed SHALL return their bytes.

#### Scenario: Release after database close
- **WHEN** a result is exported, a batch is imported, the database is closed, and the consumer then reads the imported batch and releases it and the stream
- **THEN** the database close succeeds without a leak report, the values read are correct, and the release returns the result's bytes to zero

#### Scenario: get_next after database close
- **WHEN** the database of an exported stream that has not ended is closed
- **THEN** the next `get_next` fails with an error whose `get_last_error` starts with `LBJ-processor-execution-cancelled`

### Requirement: Export allocation bound
After schema setup and warm-up, producing an exported batch SHALL allocate no native memory other than one copy buffer per `BOOL` column, narrow `DECIMAL` column, and `INTERVAL` or `UUID` column or nested leaf, and a documented constant number of Java objects per column and per schema node, independent of the batch's row count, parent rows, and child lengths; repeated child traversal SHALL allocate no heap arrays.

#### Scenario: Allocation per batch
- **WHEN** fixed-width batches, batches with an `INTERVAL` column, and nested batches with and without an `INTERVAL` leaf, of 1,024 and of 16,384 rows or parents with independently varied child lengths, are exported
- **THEN** the per-thread allocated heap bytes per batch, under `architecture/code-rules` "Steady-state allocation budget", stay within the documented per-column and schema-node allowances, and the only native allocation is one conversion buffer per interval column or leaf

### Requirement: Export support is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types and query-admitted nested, graph and path shapes, stating each type's Arrow type and its zero-copy or counted-copy case.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for every scalar type of "Scalar type mapping" and "Temporal and UUID type mapping", the query-admitted `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` shapes, `NODE` and `REL` values, graph lists and `RECURSIVE_REL` values; marks `BOOL` as copied, narrow `DECIMAL` as widened, `INTERVAL` as a counted conversion also for nested leaves, and the other types zero-copy; and lists no other query type as exportable

### Requirement: The stream pulls from the running query
An exported stream SHALL pull from the running query: each `get_next` takes the next result batch from the query's hand-off, waiting as for streamed results, and exports exactly that batch as one Arrow array; the query's end ends the stream. A failure, cancellation, or timeout that ends the query, or a release of the handle owner, SHALL make this and every later `get_next` fail with a `get_last_error` text starting with the failure's stable diagnostic.

#### Scenario: One array per result batch
- **WHEN** a result of several result batches is exported and read to its end
- **THEN** the consumer receives one array per result batch, with the same row counts, and then end of stream

#### Scenario: Backpressure through get_next
- **WHEN** an exported query's result is many times larger than the hand-off capacity and the consumer pauses after its first `get_next`
- **THEN** the query's workers park, and the result's bytes held in `CLIENT_RESULTS` stay within the bound of processor/pipeline-runtime "Root results stream in batches" until the consumer calls `get_next` again

#### Scenario: Error after the first batch
- **WHEN** the exported query fails with an evaluation error after the consumer imported its first batch
- **THEN** the next `get_next` fails, `get_last_error` starts with the evaluation error's stable diagnostic, and the first batch stays readable until released

#### Scenario: A denied result reservation fails get_next
- **WHEN** the consumer keeps every array it took while the memory budget leaves the result's pool no room for the next batch
- **THEN** `get_next` returns within the memory manager's wait timeout plus the join timeout with a non-zero code, `get_last_error` names the managed memory error of the denied reservation, and after the consumer releases everything no result bytes remain accounted

### Requirement: Exported stream cancellation and close
Cancelling an exported stream whose end the consumer has not taken SHALL cancel its query without waiting for the consumer, also when production already ended; a waiting `get_next` SHALL return within the join timeout, and it and every later `get_next` SHALL fail with `LBJ-processor-execution-cancelled`. Releasing the stream before its end SHALL cancel production without waiting and release every untaken batch. Cancelling a stream read to its end SHALL do nothing. Arrays already handed out SHALL stay readable until released.

#### Scenario: Cancel during get_next
- **WHEN** a consumer thread is blocked in `get_next` waiting for a batch and another thread cancels the handle
- **THEN** `get_next` returns within the join timeout with an error whose `get_last_error` starts with `LBJ-processor-execution-cancelled`

#### Scenario: Cancel between batches or release early
- **WHEN** a consumer has read one batch of a multi-batch export and the handle is cancelled from another thread, or the consumer releases the stream before its end
- **THEN** the next `get_next` of the cancelled stream fails naming the cancellation diagnostic; for the released stream production is cancelled and the untaken batches are released; in both cases the read batch stays readable and releasing it returns the result's bytes

#### Scenario: Cancel after the end
- **WHEN** an exported stream that was read to its end is cancelled
- **THEN** nothing changes and the arrays already handed out stay readable

### Requirement: Single consumer of get_next
A stream's `get_next` and `get_schema` SHALL have a single consumer at a time. A call that starts while another `get_next` of the same stream is in progress SHALL fail at once with a non-zero error code and a `get_last_error` text naming the client invalid-state code, and SHALL NOT disturb the call in progress.

#### Scenario: Concurrent get_next
- **WHEN** two threads call `get_next` on the same stream while the query has no batch ready
- **THEN** one call fails at once with the invalid-state text, and the other returns the next batch or the end of the stream

### Requirement: Live exports are counted process-wide
The process SHALL count its live exported streams and arrays: a stream from its export until its release, and an array from its `get_next` until its release. The count SHALL cover exports of every session and database, closed ones included, and SHALL be exposed as a static session-facade call that needs no session, never blocks, and never fails, so a launcher can refuse JVM shutdown while it is non-zero.

#### Scenario: Count follows releases
- **WHEN** a result is exported, two batches are imported, and then the stream and the two arrays are released one by one
- **THEN** the count rises by one for the stream and one for each array, and returns to its earlier value after the last release

#### Scenario: Count after every session closed
- **WHEN** a result is exported and its session and database are closed while the stream is still held
- **THEN** the static count still includes the export's stream and arrays, and returns to zero once they are released

### Requirement: Java callers export a query result
A Java caller SHALL be able to export a `QueryResult` from executing a prepared statement into a consumer-allocated Arrow stream, with the same schema, values, copies, accounting and release rules as a client-session export. The stream SHALL take the result over. A result that was closed, already exported, or that already handed out a batch SHALL fail with an invalid-state error without touching the address.

#### Scenario: Re-executed statement exported each time
- **WHEN** one prepared statement is executed three times and each result is exported into its own stream, imported and read to the end
- **THEN** all three streams yield the same rows, the statement is prepared only once, and after every stream is released no export is live and no result bytes remain accounted

#### Scenario: Same behavior as the client session
- **WHEN** a query is exported once through a client-session handle and once through the Java export of an executed prepared statement
- **THEN** both streams have the same schema and values, and both record the same copied bytes per copy reason

#### Scenario: Result already read or exported
- **WHEN** a caller takes one batch from a result and then exports it, or exports a result a second time
- **THEN** the export fails with an invalid-state error and the address is untouched; the read result can still be read and closed, and the first stream is unaffected

### Requirement: Union and map export follow the stored values
A union SHALL export each row's own tag as its Arrow type ID, a null union as type ID 0 referencing a null member-zero value, and no validity buffer. A map with a null key SHALL fail its batch through the stream's error path with `LBJ-client-arrow-conversion`, its message naming the null key and showing the map value; batches handed out before stay valid and no retain leaks.

#### Scenario: Same-typed union members
- **WHEN** a stored `UNION(a INT64, b INT64)` row with tag 1 is exported
- **THEN** its Arrow type ID is 1

#### Scenario: Null map key
- **WHEN** a query returns `map([1, NULL], [2, 3])` through a stream
- **THEN** `get_next` fails, `get_last_error` starts with `LBJ-client-arrow-conversion` and shows the map `{1=2, =3}`, batches handed out before stay valid, and no retains leak

### Requirement: Interval export range
The INTERVAL conversion SHALL compute nanoseconds as `micros * 1000`, checked only on values a consumer can see. A visible overflowing value SHALL fail its batch with `LBJ-main-arrow-export-interval-range`, whose message names the limit of about 292 years in the time part, and free the conversion buffer. A null row or a slot below a null parent SHALL never fail. Export keeps the stored fields; equality is expression/scalar-engine "Interval equality and order".

#### Scenario: Overflow at the top level and in a nested leaf
- **WHEN** a result holding `interval('3000000 hours')`, and a `LIST(INTERVAL)` holding it, is exported
- **THEN** reading the batch fails with `LBJ-main-arrow-export-interval-range` naming the limit, the conversion buffer is freed, and memory counters return to baseline

#### Scenario: Largest values that fit
- **WHEN** `micros` is `Long.MAX_VALUE / 1000` and `Long.MIN_VALUE / 1000`
- **THEN** the values export exactly

#### Scenario: Null slot bytes are ignored
- **WHEN** a null row, and a struct field below a null parent, hold bytes whose `micros` would overflow
- **THEN** the export succeeds and those positions stay null

#### Scenario: Earlier batches survive
- **WHEN** a later batch of a stream fails with the interval range error
- **THEN** the batches already handed out stay valid until released, and the failure is reported through `get_last_error`

### Requirement: The producer is written through FFM
The engine SHALL write `ArrowSchema`, `ArrowArray` and `ArrowArrayStream` structs straight into native memory through FFM with the layouts of the C Data Interface, without Arrow Java or a JNI library. Each consumer struct SHALL be zero-filled before it is written. The callbacks SHALL be six process-wide upcall stubs (the schema, array and stream `release`, `get_schema`, `get_next` and `get_last_error`), created once in the global arena and never freed, so no exported struct outlives its callback. `private_data` SHALL hold a handle id that a process-wide table maps to the Java export state; no Java object is reached from a raw address and no consumer address is stored in Java. Each exported tree (struct, children, pointer arrays, strings, metadata) SHALL be one engine allocation freed when its last live struct is released, a child moved out of its parent by the consumer being released from its new location. Every callback body SHALL catch every throwable: `get_schema` and `get_next` return an errno (`EIO`, `ENOMEM` for an out-of-memory error, `EINVAL` for a bad argument) and keep the message for `get_last_error`; `release` records the failure and returns.

#### Scenario: Release after the database closed
- **WHEN** an imported array of a closed database is released, also from a native thread the JVM never attached
- **THEN** the release frees the array's structures and its result bytes, and the thread is left detached

#### Scenario: A moved child is released from its new location
- **WHEN** a consumer moves a child array out of its parent, releases the parent, and later releases the child from another thread
- **THEN** the parent's release skips the moved child, the child's release frees the tree, and no structure is freed twice

#### Scenario: A failing callback does not crash the JVM
- **WHEN** a batch's buffers cannot be exported because their retain closed
- **THEN** `get_next` returns a non-zero code with the message in `get_last_error`, the batch's release action runs exactly once, and the JVM keeps running
