## MODIFIED Requirements

### Requirement: Results independent of workers, partitions, and resets
For the same input, an aggregate's result multiset SHALL be equal with one worker and with several workers, with one partition and with the default partition count, and with or without worker-directory resets. One exception follows native: `SUM` and `AVG` over `FLOAT` and `DOUBLE` depend on the order of additions; for these, only single-worker results in scan order are pinned. `MIN` and `MAX` over `FLOAT` and `DOUBLE`, NaNs included, are not an exception (requirement "MIN and MAX total ordering").

#### Scenario: Worker and partition sweep
- **WHEN** a grouped aggregate with `COUNT(DISTINCT)` and `MIN` over strings runs with 1 and 4 workers and with 1 and 16 partitions
- **THEN** all four results are equal as multisets

#### Scenario: Forced directory resets
- **WHEN** the worker-directory capacity is set so small that every worker resets its directory many times
- **THEN** the result equals the run without resets, and the profile reports the resets

#### Scenario: Exact floating sums are worker independent
- **WHEN** `SUM` over `DOUBLE` values that are small integers, so every partial sum is exact, runs with 1 and 4 workers
- **THEN** both results are equal

#### Scenario: Floating MIN and MAX with NaN are worker independent
- **WHEN** a grouped `MIN` and `MAX` over `DOUBLE` values holding NaNs runs with 1 and 4 workers and with 1 and 16 partitions
- **THEN** all four results are equal as multisets

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL` and each integer type, through one per-value total-order comparison definition equal to `Float.compare` and `Double.compare` for `FLOAT` and `DOUBLE`, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, every integer type, `SERIAL`, `DATE`, every timestamp type and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by folding the values in order with the scalar comparison definitions

#### Scenario: Agreement with the total-order definition
- **WHEN** `MIN` and `MAX` run over seeded random `FLOAT` and `DOUBLE` values, including extremes, ties, NaNs of both signs and with several payloads, signed zeros and infinities
- **THEN** each result equals the first or last value under `Float.compare` or `Double.compare`, a NaN result being the canonical NaN

## ADDED Requirements

### Requirement: MIN and MAX total ordering
`MIN` and `MAX` SHALL order `BOOL` with false before true, the signed integer types, `SERIAL`, `INT128`, `DATE` and the timestamp types numerically, the unsigned integer types and `UINT128` numerically as unsigned values, `FLOAT` and `DOUBLE` by the total order of Java's `Float.compare` and `Double.compare` (numeric order, -0.0 before 0.0, every NaN after +inf and equal to every other NaN), and `STRING` by unsigned byte comparison, where a proper prefix is smaller. `MIN` SHALL return the value that orders first and `MAX` the value that orders last; a NaN result SHALL be the canonical NaN (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`), so the result over a `FLOAT` or `DOUBLE` input, NaNs and signed zeros included, SHALL NOT depend on the input order, the worker count or the partitioning. Over inputs without NaN and without both a 0.0 and a -0.0 the results equal native's; native's choice between the two zeros also depends on the processing order. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose floating `MIN` and `MAX` replace the current value by IEEE `<` and `>`, so that a NaN input makes its result depend on the processing order.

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

## REMOVED Requirements

### Requirement: MIN and MAX ordering
**Reason**: Floating MIN and MAX no longer follow native's processing-order NaN rule (change 135.15, N2).
**Migration**: Replaced by the added requirement "MIN and MAX total ordering".

