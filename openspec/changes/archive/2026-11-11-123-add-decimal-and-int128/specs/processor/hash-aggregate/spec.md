# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement `COUNT_STAR` and `COUNT` (returning `INT64`), `SUM` over `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL` and `INT128` (returning `INT128`), `SUM` over every unsigned integer type and `UINT128` (returning `UINT128`), `SUM` over `DOUBLE` and `FLOAT` (returning `DOUBLE`), `AVG` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT` (returning `DOUBLE`), and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, and `STRING` (returning the input type), together with the `DISTINCT` form of `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Each SHALL be computable grouped and ungrouped.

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

### Requirement: SUM and AVG arithmetic
`SUM` over signed integer types and `INT128` SHALL accumulate exactly in signed 128-bit arithmetic, and over unsigned integer types and `UINT128` in unsigned 128-bit arithmetic. A sum outside the result type's range SHALL fail with the stable aggregate-overflow diagnostic, whose message carries the native text `Overflow exception: INT128 is out of range: cannot add.` or its `UINT128` form. `AVG` over integer and 128-bit types SHALL reproduce native finalization bit for bit: native's `long double` conversion of the sum and of the count, then their x87 80-bit `long double` quotient, then rounding to `DOUBLE`, each step rounded to nearest-even as native does. `SUM` and `AVG` over `FLOAT` and `DOUBLE` SHALL accumulate as native does: each value widened to `DOUBLE` and added to a `DOUBLE` sum in processing order, a tuple of multiplicity `m` added `m` times, partial sums added on merge, and `AVG` as the sum divided by the count converted to `DOUBLE`; they never fail.

#### Scenario: Sum beyond INT64
- **WHEN** `SUM` adds `2^62` eight times
- **THEN** the `INT128` result is `2^65`

#### Scenario: Sum overflow
- **WHEN** a test drives a group's running sum past `2^127 − 1` through multiplicity
- **THEN** execution fails with the aggregate-overflow diagnostic and the native message, and every worker's state is released

#### Scenario: Unsigned sums
- **WHEN** `SUM` runs over `UINT64` values 2^64 − 1 repeated three times, and over `UINT128` values whose sum passes `2^128 − 1`
- **THEN** the first result is the `UINT128` 3 · (2^64 − 1), and the second fails with the aggregate-overflow diagnostic carrying native's `UINT128` add message

#### Scenario: AVG of large values
- **WHEN** `AVG` runs over `INT64` values whose sum exceeds the `INT64` range, and over `INT128` and `UINT128` values near their limits
- **THEN** each result equals the native-captured value, including sums of at least `2^64`, where native converts the sum as `high · (2^64 − 1) + low`, and cases where rounding twice differs from rounding the exact quotient once

#### Scenario: Floating sums in order
- **WHEN** one worker runs `SUM` and `AVG` over the `DOUBLE` values 1e16, 1.0, -1e16 and over `FLOAT` values in scan order
- **THEN** each result bit pattern equals native's single-threaded result for the same order, here 0.0 for the `DOUBLE` sum, and a tuple with multiplicity 3 contributes three additions

#### Scenario: Special floating sums
- **WHEN** `SUM` runs over values containing +inf and -inf, and over values containing a NaN
- **THEN** the results are NaN, and no error is raised

### Requirement: MIN and MAX ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL`, `INT128` and `DATE` numerically, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` through native's floating comparisons, and `STRING` by unsigned byte comparison, where a proper prefix is smaller. A candidate SHALL replace the current `MIN` when it compares less, and the current `MAX` when it compares greater, so a NaN input behaves as native's `<` and `>` make it behave.

#### Scenario: String ordering
- **WHEN** `MIN` and `MAX` run over `"b"`, `"ab"`, `"a"`, `"é"`, and `""`
- **THEN** `MIN` is `""` and `MAX` is `"é"`

#### Scenario: Unsigned ordering
- **WHEN** `MIN` and `MAX` run over `UINT8` values 1, 128 and 255
- **THEN** `MIN` is 1 and `MAX` is 255

#### Scenario: 128-bit ordering
- **WHEN** `MIN` and `MAX` run over the `INT128` values -1, 2^64 and `-2^127`, and over the `UINT128` values 1, 2^127 and 2^64
- **THEN** the `INT128` results are `-2^127` and 2^64, and the `UINT128` results are 1 and 2^127

#### Scenario: Floating ordering without NaN
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values 2.5, -inf, 0.0 and +inf
- **THEN** `MIN` is -inf and `MAX` is +inf

#### Scenario: NaN follows processing order
- **WHEN** one worker runs `MIN` and `MAX` over the `DOUBLE` values 1.0, NaN, 2.0 in scan order, and over NaN, 1.0
- **THEN** the results equal native's single-threaded results for the same orders: `MIN` 2.0 and `MAX` 2.0 for the first, `MIN` 1.0 and `MAX` NaN for the second
