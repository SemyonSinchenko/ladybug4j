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
- **WHEN** rows are grouped by a `DOUBLE` key holding 1.5, 1.5, -0.0, 0.0, NaN, a NaN with another payload, -NaN and null, with `COUNT(*)`
- **THEN** the groups are 1.5 with 2 rows, one zero group with 2 rows, one NaN group with 3 rows whose key is the canonical NaN `0x7ff8000000000000`, and the null group with 1 row, and `COUNT(DISTINCT)` over the same values is 3, where native `v0.22.1` makes one group per NaN row (`beyond-native`)

#### Scenario: NaN groups are worker independent
- **WHEN** `GROUP BY`, `DISTINCT` and `COUNT(DISTINCT)` run over `DOUBLE` and `FLOAT` values holding NaNs of both signs and several payloads, with 1 and 4 workers, 1 and 16 partitions and with directory resets
- **THEN** every run returns the same rows, all NaNs form one group or one distinct value, and the emitted NaN key is the canonical NaN

#### Scenario: Exact numeric group keys
- **WHEN** rows are grouped by an `INT128` key holding 2^64, 2^64, 1 and 2^64 + 1, by a `UINT128` key, and by a `DECIMAL(38, 2)` key, with `COUNT(*)` and `COUNT(DISTINCT)`
- **THEN** values that share only one 64-bit word form separate groups, and every group count and distinct count equals the hand-checked result

#### Scenario: Timestamp group keys
- **WHEN** rows are grouped by a `TIMESTAMP_NS` key holding 1500, 1500, 1000 and null, and by a `TIMESTAMP_TZ` key, with `COUNT(*)`, `MIN` and `MAX` of a `TIMESTAMP` property
- **THEN** 1500 and 1000 form separate groups although their native text is the same, the result columns keep their timestamp types, and every value equals the hand-checked result

### Requirement: Group key equality
Group keys SHALL be compared with the grouping key equality of the shared hash table (processor/hash-table, requirement "Join and grouping key equality"): native key equality, except that every `FLOAT` or `DOUBLE` NaN equals every other NaN. All rows whose key columns are equal SHALL form one group, and a null key value SHALL equal another null key value, so null forms one group per key combination. A NaN group key SHALL be emitted as the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`). `DISTINCT` and the `DISTINCT` aggregates SHALL use the same equality. The NaN rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which makes one group per NaN row.

#### Scenario: Null group
- **WHEN** rows with keys `"a"`, null, `"a"`, null, and `"b"` are grouped with `COUNT(*)`
- **THEN** the result is `a: 2`, `null: 2`, and `b: 1`

#### Scenario: Multi-column internal-ID and string keys
- **WHEN** rows are grouped by a node's internal ID and a string property
- **THEN** each group holds exactly the rows whose ID table, ID offset, and string bytes are all equal

#### Scenario: NaN group
- **WHEN** rows with the `DOUBLE` keys NaN, -NaN and 1.0 are grouped with `COUNT(*)`
- **THEN** the result is the canonical NaN with 2 rows and 1.0 with 1 row

#### Scenario: NaN distinct values
- **WHEN** `RETURN DISTINCT` and `COUNT(DISTINCT)` run over a `FLOAT` property holding NaNs of both signs and several payloads and finite values, in every execution mode with 1 and 4 workers
- **THEN** the NaNs form one distinct value, emitted as the canonical NaN
