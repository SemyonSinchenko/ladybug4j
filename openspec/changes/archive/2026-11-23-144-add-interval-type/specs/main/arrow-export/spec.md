# Spec Delta

## MODIFIED Requirements

### Requirement: Zero-copy and counted copies
Fixed-width value buffers, string offsets and string bytes, internal-ID children, and validity bitmaps SHALL be exported zero-copy as views of the result batch's own buffers, and each exported buffer SHALL cover only its batch's rows. Packing one-byte `BOOL` values into Arrow bits , widening the 2-, 4- and 8-byte values of a `DECIMAL` of precision 18 or less into 16-byte `decimal128` values, and converting `INTERVAL` values to `month_day_nano` SHALL be the only copies of query-result data at export, each counted once per exported batch: the packing as an interop copy, the widening under the decimal-widening copy reason, and the conversion under the interval copy reason. A `DECIMAL` of precision above 18 and an `INT128` SHALL be exported zero-copy. Only result-batch buffers and buffers the export itself allocates SHALL be exported, never mapped pages or spill files.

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

### Requirement: Nested buffers publish without conversion
A canonical nested result batch SHALL publish its parent and child value, offset, type-ID and validity buffers by retained views, with no nested-specific copy or native allocation during batch production, except that the value buffer of an `INTERVAL` leaf SHALL be replaced by its counted `month_day_nano` conversion. Existing scalar-leaf export rules SHALL continue to apply. Any selection gathering or slice normalization SHALL occur in result materialization, be counted, and never be repeated by export.

#### Scenario: Recursive address identity
- **WHEN** a canonical list-of-struct or dense-union result is exported
- **THEN** all parent and descendant buffers address their result-batch storage, every array length and offset range is bounded, and no nested interop copy is recorded

#### Scenario: Selected slice reaches a result
- **WHEN** selected nonzero-base nested input rows are collected into a result and exported
- **THEN** collection preserves row order and values, reports the result-copy bytes, and export adds no nested normalization copy

#### Scenario: Only interval leaves are converted
- **WHEN** a `STRUCT(a INT64, b INTERVAL, c STRING)` result is exported
- **THEN** the `a` and `c` buffers, the struct validity and the `b` validity address result-batch storage, and only the `b` value buffer is an export-owned conversion

### Requirement: Logical type mapping
Each exported column SHALL use one fixed Arrow type per logical type: `INT64` and `SERIAL` as `int64`, `INT32` as `int32`, `INT16` as `int16`, `INT8` as `int8`, `UINT64` as `uint64`, `UINT32` as `uint32`, `UINT16` as `uint16`, `UINT8` as `uint8`, `INT128` as `decimal128(38, 0)`, `DECIMAL(p, s)` as `decimal128(p, s)` for every precision, `DOUBLE` as `float64`, `FLOAT` as `float32`, `DATE` as `date32` (days), `TIMESTAMP` as `timestamp(us)`, `TIMESTAMP_SEC` as `timestamp(s)`, `TIMESTAMP_MS` as `timestamp(ms)`, `TIMESTAMP_NS` as `timestamp(ns)`, `TIMESTAMP_TZ` as `timestamp(us, UTC)`, `INTERVAL` as `month_day_nano` (format `tin`, a divergence from native's `tDu`, which cannot hold months and days), `BOOL` as `bool`, `STRING` as `large_utf8`, and `INTERNAL_ID` as a non-nullable-children `struct<offset: int64, table: int64>`. Column names SHALL be the result's column names, in result order. Query-admitted LIST SHALL export as `list` (`+l`), ARRAY as `fixed_size_list` (`+w:<size>`), STRUCT as `struct` (`+s`) with its field names, MAP as `map` (`+m`) of a non-nullable `entries` struct with a non-nullable `KEY` and a nullable `VALUE`, and UNION as a dense union (`+ud:0,...,n-1`) of its members without the tag, all with recursive complete child schemas; nested STRING children SHALL retain the existing structural `utf8` mapping. Query-admitted NODE and REL values SHALL export as `struct` (`+s`) with their fields in type order, `_ID`, `_SRC` and `_DST` as the INTERNAL_ID struct and `_LABEL` as `utf8`, and the field of each value SHALL carry the metadata entry `ladybug4j.graph_value` with value `node` or `rel`. Query-admitted graph lists SHALL export as `list` (`+l`) of such a value field. Query-admitted RECURSIVE_REL values SHALL export as `struct` (`+s`) with the children `_NODES` and `_RELS`, each a graph list, and the top-level field SHALL carry `ladybug4j.graph_value` with value `path`. A column of any other logical type, `UINT128` included as in native `v0.22.1`, SHALL fail with a stable unsupported-feature diagnostic at prepare, before anything is executed or handed out.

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

### Requirement: A0 is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types, with the zero-copy and copy cases of each type stated.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for `INT64`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `BOOL`, `STRING`, `INT128`, `DECIMAL`, `INTERNAL_ID`, query-admitted `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` shapes, and admitted `NODE` and `REL` values, marks `SERIAL` as `int64`, marks `BOOL` as copied and `STRING` as `large_utf8`, marks INT128 as decimal128(38,0), marks DECIMAL as decimal128(p,s), zero-copy for precisions above 18 and widened with a counted copy otherwise, marks the timestamp types as Arrow timestamps of their unit, zero-copy, with `TIMESTAMP_TZ` in the `UTC` time zone, marks `INTERVAL` as `month_day_nano` with a counted conversion, also for nested leaves, lists recursive list, fixed-size-list, struct, map and dense-union child mappings and their zero-copy buffers, states that NODE and REL export as structs, and lists no other query type as exportable

### Requirement: Batch production allocates bounded memory
Producing each exported batch SHALL allocate no native memory other than the packed bitmap of each `BOOL` column, the widened values of each narrow `DECIMAL` column, the converted values of each `INTERVAL` column or nested leaf, and a bounded number of Java objects that depends on the column count and not on the batch's row count.

#### Scenario: Allocation per batch
- **WHEN** fixed-width batches of 1,024 and of 16,384 rows of the same columns are exported
- **THEN** the per-thread allocated heap bytes per batch, under the steady-state allocation measurement, are equal within a documented constant and under the documented per-column budget, and no native allocation is made

#### Scenario: Allocation with an interval column
- **WHEN** batches of 1,024 and of 16,384 rows with an `INTERVAL` column are exported
- **THEN** the heap allocated per batch stays within the same per-column budget, and the only native allocation is one conversion buffer per interval column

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

## ADDED Requirements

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
