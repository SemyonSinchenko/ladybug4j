# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement `COUNT_STAR` and `COUNT` (returning `INT64`), `SUM` over `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL` and `INT128` (returning `INT128`), `SUM` over every unsigned integer type and `UINT128` (returning `UINT128`), `SUM` over `DOUBLE` and `FLOAT` (returning `DOUBLE`), `AVG` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT` (returning `DOUBLE`), and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, and `STRING` (returning the input type), together with the `DISTINCT` form of `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Each SHALL be computable grouped and ungrouped.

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

#### Scenario: Floating group keys
- **WHEN** rows are grouped by a `DOUBLE` key holding 1.5, 1.5, -0.0, 0.0, NaN, NaN and null, with `COUNT(*)`
- **THEN** the groups are 1.5 with 2 rows, one zero group with 2 rows, one group per NaN row with 1 row each, and the null group with 1 row, as native's key equality gives; `COUNT(DISTINCT)` over the same values is 4

#### Scenario: Exact numeric group keys
- **WHEN** rows are grouped by an `INT128` key holding 2^64, 2^64, 1 and 2^64 + 1, by a `UINT128` key, and by a `DECIMAL(38, 2)` key, with `COUNT(*)` and `COUNT(DISTINCT)`
- **THEN** values that share only one 64-bit word form separate groups, and every group count and distinct count equals the hand-checked result

#### Scenario: Timestamp group keys
- **WHEN** rows are grouped by a `TIMESTAMP_NS` key holding 1500, 1500, 1000 and null, and by a `TIMESTAMP_TZ` key, with `COUNT(*)`, `MIN` and `MAX` of a `TIMESTAMP` property
- **THEN** 1500 and 1000 form separate groups although their native text is the same, the result columns keep their timestamp types, and every value equals the hand-checked result

### Requirement: MIN and MAX ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL`, `INT128`, `DATE` and the timestamp types numerically, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` through native's floating comparisons, and `STRING` by unsigned byte comparison, where a proper prefix is smaller. A candidate SHALL replace the current `MIN` when it compares less, and the current `MAX` when it compares greater, so a NaN input behaves as native's `<` and `>` make it behave.

#### Scenario: String ordering
- **WHEN** `MIN` and `MAX` run over `"b"`, `"ab"`, `"a"`, `"é"`, and `""`
- **THEN** `MIN` is `""` and `MAX` is `"é"`

#### Scenario: Unsigned ordering
- **WHEN** `MIN` and `MAX` run over `UINT8` values 1, 128 and 255
- **THEN** `MIN` is 1 and `MAX` is 255

#### Scenario: 128-bit ordering
- **WHEN** `MIN` and `MAX` run over the `INT128` values -1, 2^64 and `-2^127`, and over the `UINT128` values 1, 2^127 and 2^64
- **THEN** the `INT128` results are `-2^127` and 2^64, and the `UINT128` results are 1 and 2^127

#### Scenario: Timestamp ordering
- **WHEN** `MIN` and `MAX` run over the `TIMESTAMP` values -1, 0 and 1717200000000000
- **THEN** `MIN` is -1, printed as `1969-12-31 23:59:59.999999`, and `MAX` is 1717200000000000

#### Scenario: Floating ordering without NaN
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values 2.5, -inf, 0.0 and +inf
- **THEN** `MIN` is -inf and `MAX` is +inf

#### Scenario: NaN follows processing order
- **WHEN** one worker runs `MIN` and `MAX` over the `DOUBLE` values 1.0, NaN, 2.0 in scan order, and over NaN, 1.0
- **THEN** the results equal native's single-threaded results for the same orders: `MIN` 2.0 and `MAX` 2.0 for the first, `MIN` 1.0 and `MAX` NaN for the second

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL`, each integer type, `FLOAT` and `DOUBLE`, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `FLOAT`, `DOUBLE`, `DATE`, every timestamp type and `STRING`, including extremes, ties, NaNs, signed zeros, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by folding the values in order with the scalar comparison definitions
