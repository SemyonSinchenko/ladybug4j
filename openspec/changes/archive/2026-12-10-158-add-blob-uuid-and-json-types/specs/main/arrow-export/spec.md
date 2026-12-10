## MODIFIED Requirements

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

### Requirement: A0 is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types, with the zero-copy and copy cases of each type stated.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for `INT64`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `BOOL`, `STRING`, `BLOB`, `UUID`, `JSON`, `INT128`, `DECIMAL`, `INTERNAL_ID`, query-admitted `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` shapes, and admitted `NODE` and `REL` values, marks `SERIAL` as `int64`, marks `BOOL` as copied and `STRING` as `large_utf8`, marks INT128 as decimal128(38,0), marks DECIMAL as decimal128(p,s), zero-copy for precisions above 18 and widened with a counted copy otherwise, marks the timestamp types as Arrow timestamps of their unit, zero-copy, with `TIMESTAMP_TZ` in the `UTC` time zone, marks `INTERVAL` as `month_day_nano` with a counted conversion, also for nested leaves, lists recursive list, fixed-size-list, struct, map and dense-union child mappings and their zero-copy buffers, states that NODE and REL export as structs, and lists no other query type as exportable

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

## ADDED Requirements

### Requirement: UUID export
A `UUID` column or nested leaf SHALL export as fixed-size binary 16 carrying `ARROW:extension:name` `arrow.uuid` and empty `ARROW:extension:metadata`, each value the canonical UUID's 16 bytes in big-endian order, as native `v0.22.1` exports it. The conversion SHALL write an export-owned buffer once per batch and count its bytes under the `UUID_BYTES` copy reason; the validity bitmap SHALL stay the batch's own.

#### Scenario: Stored UUIDs export in canonical byte order
- **WHEN** a `UUID` column whose values include `00000000-0000-0000-0000-000000000000`, `80000000-0000-0000-8fff-ffffffffffff` and a null is exported
- **THEN** the imported bytes are the canonical big-endian bytes of each value, the null stays in place, and the copied bytes are counted under `UUID_BYTES`

