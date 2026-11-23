# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented aggregate functions
Execution SHALL implement `COUNT_STAR` and `COUNT` (returning `INT64`), `SUM` over `INT64`, `INT32`, `INT16`, `INT8`, `SERIAL` and `INT128` (returning `INT128`), `SUM` over every unsigned integer type and `UINT128` (returning `UINT128`), `SUM` over `DOUBLE` and `FLOAT` (returning `DOUBLE`), `AVG` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT` (returning `DOUBLE`), and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, and `STRING` (returning the input type), together with the `DISTINCT` form of `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Each SHALL be computable grouped and ungrouped.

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

#### Scenario: Interval group keys
- **WHEN** `MATCH (n:T) RETURN n.i, count(*)` runs over `1 month`, `30 days`, `720 hours`, `1 day` and a null, with 1 and 4 workers and in shuffled row orders
- **THEN** the groups are `1 month` with 3 rows, `1 day` with 1 row and the null group with 1 row

### Requirement: Group key equality
Group keys SHALL be compared with the grouping key equality of the shared hash table (processor/hash-table, requirement "Join and grouping key equality"): native key equality, except that every `FLOAT` or `DOUBLE` NaN equals every other NaN. All rows whose key columns are equal SHALL form one group, and a null key value SHALL equal another null key value, so null forms one group per key combination. A NaN group key SHALL be emitted as the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`). An `INTERVAL` group key, also inside a nested key, SHALL compare by the normalized rule and be emitted in the canonical spelling of processor/hash-table requirement "Canonical interval group keys". `DISTINCT` and the `DISTINCT` aggregates SHALL use the same equality. The NaN rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which makes one group per NaN row; the `INTERVAL` rule is likewise a recorded divergence, because native groups by the three fields.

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

#### Scenario: Interval DISTINCT
- **WHEN** `RETURN DISTINCT n.i` and `COUNT(DISTINCT n.i)` run over `30 days`, `1 month` and `720 hours`, in shuffled row orders and with 1 and 4 workers
- **THEN** there is one distinct value, printed `1 month`, and the count is 1

#### Scenario: Nested interval group key
- **WHEN** `RETURN n.l, count(*)` runs over the `LIST(INTERVAL)` values `[30 days]`, `[1 month]` and `[720 hours]`, and over the matching STRUCT values, in shuffled row orders and with 1 and 4 workers
- **THEN** there is one group of 3 rows whose key prints `[1 month]`, or the matching STRUCT

### Requirement: MIN and MAX total ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL`, `INT128`, `DATE` and the timestamp types numerically, `INTERVAL` by the normalized interval rule with the result in its canonical spelling, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` by the total order of Java's `Float.compare` and `Double.compare` (numeric order, -0.0 before 0.0, every NaN after +inf and equal to every other NaN), and `STRING` by unsigned byte comparison, where a proper prefix is smaller. `MIN` SHALL return the value that orders first and `MAX` the value that orders last; a NaN result SHALL be the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`), so the result over a `FLOAT` or `DOUBLE` input, NaNs and signed zeros included, SHALL NOT depend on the input order, the worker count or the partitioning. Over inputs without NaN and without both a 0.0 and a -0.0 the results equal native's; native's choice between the two zeros also depends on the processing order. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose floating `MIN` and `MAX` replace the current value by IEEE `<` and `>`, so that a NaN input makes its result depend on the processing order.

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

#### Scenario: NaN is ordered independently of input order
- **WHEN** one worker runs `MIN` and `MAX` over the `DOUBLE` values 1.0, NaN, 2.0 in scan order, and over NaN, 1.0
- **THEN** both inputs give `MIN` 1.0 and `MAX` the canonical NaN, where native `v0.22.1` gives `MIN` 2.0 and `MAX` 2.0 for the first input

#### Scenario: Signed zeros follow the total order
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values 0.0, -0.0 and over -0.0, 0.0
- **THEN** both inputs give `MIN` -0.0 and `MAX` 0.0

#### Scenario: Negative values and signed zeros match native
- **WHEN** `MIN` and `MAX` run over the `DOUBLE` values -1.0 and -0.0
- **THEN** `MIN` is -1.0 and `MAX` is -0.0, as in native `v0.22.1`

#### Scenario: Floating results are order independent
- **WHEN** `MIN` and `MAX` run over seeded `DOUBLE` and `FLOAT` values holding NaNs of both signs, signed zeros and infinities, in several input orders, with 1 and 4 workers and with 1 and 16 partitions
- **THEN** every run returns the same result bit patterns, each equal to the first and last value of the same values sorted ascending by `Double.compare` or `Float.compare`, a NaN result being the canonical NaN

#### Scenario: Interval MIN and MAX
- **WHEN** `MIN(n.i)` and `MAX(n.i)` run over `30 days`, `1 month`, `720 hours` and `1 day`, in shuffled row orders and with 1 and 4 workers
- **THEN** `MIN` is `1 day` and `MAX` is `1 month`, whichever spelling arrives first

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL` and each integer type, through one per-value total-order comparison definition equal to `Float.compare` and `Double.compare` for `FLOAT` and `DOUBLE`, through the normalized interval comparison definition for `INTERVAL`, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `DATE`, every timestamp type and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by folding the values in order with the scalar comparison definitions

#### Scenario: Agreement with the total-order definition
- **WHEN** `MIN` and `MAX` run over seeded random `FLOAT` and `DOUBLE` values, including extremes, ties, NaNs of both signs and with several payloads, signed zeros and infinities
- **THEN** each result equals the first or last value under `Float.compare` or `Double.compare`, a NaN result being the canonical NaN

#### Scenario: Agreement with the interval comparison
- **WHEN** seeded `INTERVAL` values are aggregated
- **THEN** `MIN` and `MAX` equal the first and last values under the scalar `<` comparison, in canonical spelling
