# Spec Delta

## MODIFIED Requirements

### Requirement: Logical type mapping
Each exported column SHALL use one fixed Arrow type per logical type: `INT64` as `int64`, `INT32` as `int32`, `INT16` as `int16`, `INT8` as `int8`, `UINT64` as `uint64`, `UINT32` as `uint32`, `UINT16` as `uint16`, `UINT8` as `uint8`, `INT128` as `decimal128(38, 0)`, `DOUBLE` as `float64`, `FLOAT` as `float32`, `DATE` as `date32` (days), `BOOL` as `bool`, `STRING` as `large_utf8`, and `INTERNAL_ID` as a non-nullable-children `struct<offset: int64, table: int64>`. Column names SHALL be the result's column names, in result order. A column of any other logical type SHALL fail with a stable unsupported-feature diagnostic at prepare, before anything is executed or handed out.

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
