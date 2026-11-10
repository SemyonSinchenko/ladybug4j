# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement `COUNT_STAR` and `COUNT` (returning `INT64`), `SUM` over `INT64`, `INT32`, `INT16`, `INT8` and `SERIAL` (returning `INT128`), `AVG` over every integer type from `INT8` to `UINT64` and `SERIAL` (returning `DOUBLE`), and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DATE`, and `STRING` (returning the input type), together with the `DISTINCT` form of `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Each SHALL be computable grouped and ungrouped.

#### Scenario: Every function grouped and ungrouped
- **WHEN** each implemented function is evaluated over hand-checked rows with duplicates, once grouped by a key and once without keys
- **THEN** each group's value and the single ungrouped value equal the hand-checked results, with the native result type

#### Scenario: DISTINCT forms
- **WHEN** `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX` with `DISTINCT` run over values with repeats
- **THEN** each result equals the same function over the set of distinct values

#### Scenario: Unsigned average
- **WHEN** `AVG` runs over `UINT64` values 2^64 − 1 and 2^64 − 3
- **THEN** the result equals native's `DOUBLE` for those values, with the sum accumulated without overflow

#### Scenario: Integer-width group keys
- **WHEN** rows are grouped by an `INT8`, a `UINT16` and a `UINT64` key, with the values -1, 255 and 2^64 − 1 that share byte patterns with other keys
- **THEN** each distinct value forms its own group, and grouping and `DISTINCT` results equal the hand-checked results

### Requirement: MIN and MAX ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL` and `DATE` numerically, the unsigned integer types numerically as unsigned values, and `STRING` by unsigned byte comparison, where a proper prefix is smaller.

#### Scenario: String ordering
- **WHEN** `MIN` and `MAX` run over `"b"`, `"ab"`, `"a"`, `"é"`, and `""`
- **THEN** `MIN` is `""` and `MAX` is `"é"`

#### Scenario: Unsigned ordering
- **WHEN** `MIN` and `MAX` run over `UINT8` values 1, 128 and 255
- **THEN** `MIN` is 1 and `MAX` is 255

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL` and each integer type, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `DATE` and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by pairwise comparison with the scalar comparison definitions
