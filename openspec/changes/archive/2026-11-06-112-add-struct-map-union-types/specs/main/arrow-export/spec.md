# Spec Delta

## MODIFIED Requirements

### Requirement: Logical type mapping
Each exported column SHALL use one fixed Arrow type per logical type: `INT64` as `int64`, `INT32` as `int32`, `INT16` as `int16`, `INT8` as `int8`, `UINT64` as `uint64`, `UINT32` as `uint32`, `UINT16` as `uint16`, `UINT8` as `uint8`, `INT128` as `decimal128(38, 0)`, `DOUBLE` as `float64`, `FLOAT` as `float32`, `DATE` as `date32` (days), `BOOL` as `bool`, `STRING` as `large_utf8`, and `INTERNAL_ID` as a non-nullable-children `struct<offset: int64, table: int64>`. Column names SHALL be the result's column names, in result order. Query-admitted LIST SHALL export as `list` (`+l`), ARRAY as `fixed_size_list` (`+w:<size>`), STRUCT as `struct` (`+s`) with its field names, MAP as `map` (`+m`) of a non-nullable `entries` struct with a non-nullable `KEY` and a nullable `VALUE`, and UNION as a dense union (`+ud:0,...,n-1`) of its members without the tag, all with recursive complete child schemas; nested STRING children SHALL retain the existing structural `utf8` mapping. A column of any other unsupported logical type SHALL fail with a stable unsupported-feature diagnostic at prepare, before anything is executed or handed out.

#### Scenario: Schema of a mixed result
- **WHEN** a result with columns of types `INT64`, `INT32`, `DATE`, `BOOL`, `STRING`, and `INTERNAL_ID` is exported
- **THEN** the stream's schema has format strings `l`, `i`, `tdD`, `b`, `U`, and `+s` with children `offset` (`l`) and `table` (`l`), in that order and with the result's column names

#### Scenario: Schema of narrow, unsigned, and floating columns
- **WHEN** a result with columns of types `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, and `FLOAT` is exported
- **THEN** the stream's schema has format strings `s`, `c`, `L`, `I`, `S`, `C`, `g`, and `f`, in that order

#### Scenario: Strings diverge from native only in offset width
- **WHEN** a `STRING` column is exported and imported by an Arrow consumer
- **THEN** its type is `large_utf8`, not native `v0.22.1`'s `utf8`, and every value equals the value native would return for the same row

#### Scenario: INT128 as decimal128 without a copy
- **WHEN** a result with an `INT128` column holding `-2^127`, `2^127 − 1`, and a null is exported and imported with pyarrow
- **THEN** the column's format string is `d:38,0`, the imported values equal the exact integers with the null in place, and the export records no copied bytes for the column

#### Scenario: Unsupported column type
- **WHEN** a query whose result contains a column whose logical type has no export mapping is prepared
- **THEN** preparation fails with the stable Arrow-export unsupported diagnostic naming the type, and nothing is executed

#### Scenario: Query list and array schema
- **WHEN** `RETURN [1,NULL], array_value('a','b'), [[1],[2]]` is exported
- **THEN** the schema is list<int64>, fixed_size_list<utf8,2>, list<list<int64>> and imported values equal the query values with nulls preserved

#### Scenario: Query struct, map and union schema
- **WHEN** `RETURN {a: 1, b: 'x'} AS s, map(['k'], [1]) AS m, union_value(n := 2) AS u` is exported and imported with pyarrow
- **THEN** the formats are `+s` with children `a` (`l`) and `b` (`u`), `+m` with child `entries` (`+s`) holding `KEY` (`u`) and `VALUE` (`l`), and `+ud:0` with child `n` (`l`), and the imported values are `{a: 1, b: 'x'}`, `[('k', 1)]` and `2`

### Requirement: A0 is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types, with the zero-copy and copy cases of each type stated.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `BOOL`, `STRING`, `INT128`, `INTERNAL_ID`, and query-admitted `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` shapes, marks `BOOL` as copied and `STRING` as `large_utf8`, marks INT128 as decimal128(38,0), lists recursive list, fixed-size-list, struct, map and dense-union child mappings and their zero-copy buffers, and lists no other query type as exportable

### Requirement: Structural nested export foundation
Internally constructed results SHALL support recursive Arrow list, fixed-size-list, struct, map and dense-union fields with complete child schemas. Public nested query binding and A0 claims SHALL include only admitted LIST, ARRAY, STRUCT, MAP and UNION shapes; graph values remain outside them. A parameterless nested type ID SHALL be insufficient to construct an export schema.

#### Scenario: Internal nested stream
- **WHEN** an internally constructed batch contains LIST(INT64), ARRAY(STRING, 2), STRUCT(a BOOL, b LIST(INT64)), MAP(STRING, INT64) and UNION(i INT64, s STRING)
- **THEN** its stream schema uses list, fixed-size-list, struct, map and dense union with the declared children, and imported values equal the batch values

#### Scenario: Incomplete schema
- **WHEN** an internal export is requested with a nested type lacking child types, field names, array size, map key or value, or union member IDs
- **THEN** it fails before acquiring publication retains or handing out a stream

#### Scenario: Public support is unchanged
- **WHEN** the support matrix is regenerated after struct, map and union queries succeed
- **THEN** it claims the admitted nested shapes for Q1 and A0, while NODE, REL and RECURSIVE_REL values remain outside public query claims

## ADDED Requirements

### Requirement: Union and map export follow the stored values
A union SHALL export each row's own tag as its Arrow type ID, a null union as type ID 0 referencing a null member-zero value, and no validity buffer. A map with a null key SHALL fail its batch with native's `Cannot convert map with null key to Arrow: ` message followed by the map in native value format, through the stream's error path.

#### Scenario: Same-typed union members
- **WHEN** a stored `UNION(a INT64, b INT64)` row with tag 1 is exported
- **THEN** its Arrow type ID is 1; native `v0.22.1` exports type ID 0 for it, and this recorded divergence is pinned by a test

#### Scenario: Null map key
- **WHEN** a query returns `map([1, NULL], [2, 3])` through a stream
- **THEN** `get_next` fails, `get_last_error` reports `Cannot convert map with null key to Arrow: {1=2, =3}`, batches handed out before stay valid, and no retains leak

### Requirement: Query struct, map and union exports retain descendants
Query-produced STRUCT, MAP and UNION arrays SHALL inherit the recursive retain/release, copy and client-memory rules of nested exports. After materialization, export SHALL borrow canonical result-owned child buffers without a nested conversion copy.

#### Scenario: Release stress for actual nested queries
- **WHEN** arrays from native-scanned and expression-produced structs, maps and unions are released in reverse order, on foreign threads, by GC, during cancellation or on subprocess exit
- **THEN** no child is released twice or prematurely, client bytes remain accounted until final release, and all counters return to baseline
