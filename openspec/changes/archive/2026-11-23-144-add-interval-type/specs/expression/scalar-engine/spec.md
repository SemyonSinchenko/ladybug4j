# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts among the integer, 128-bit, decimal and floating types that native defines; the casts among `DATE` and the timestamp types; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`; the decimal overloads of `+`, `-`, `*`, `%` and `NEGATE`; `^` over `DOUBLE`; and the `INTERVAL`, `DATE` and `TIMESTAMP` operators of the interval requirements below. Results SHALL equal native `v0.22.1` results for the same values, except where a requirement records a divergence from native (corpus intent `beyond-native`); the expression fixture records each such case with native's result and Ladybug4j's.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values
- **THEN** every value and null equals the captured native result, except in the records whose kind ends in `-beyond-native`, where it equals the recorded Ladybug4j result

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Containment with edge needles
- **WHEN** `CONTAINS` evaluates an empty needle or a needle longer than the value, as a constant and as a per-row needle, in the interpreted, generated and row-reference tiers
- **THEN** the empty needle is contained in every non-null value, the longer needle in none, a null operand gives null, and every tier equals the row reference evaluator

#### Scenario: Unsigned ordering
- **WHEN** `UINT8` 200 is compared with `UINT8` 100, and `UINT64` 18446744073709551615 with `UINT64` 1
- **THEN** the larger unsigned value compares greater in both cases, never as a negative signed value

#### Scenario: Floating fixture equivalence
- **WHEN** each floating comparison, arithmetic overload, `^` and cast is evaluated over the native expression fixture pairs, which include NaN, -0.0, 0.0, ±inf, subnormals, the largest finite values and values halfway between integers
- **THEN** every result bit pattern, null and error equals the captured native result, except in the `float-compare-beyond-native` and `float-cast-error-beyond-native` records, where it equals the recorded Ladybug4j result

#### Scenario: Exact numeric fixture equivalence
- **WHEN** each comparison, arithmetic overload and cast over `INT128`, `UINT128` and `DECIMAL` is evaluated over the native expression fixture pairs, which include each type's extremes, zero, values whose low word is all ones, decimals at `±(10^p − 1)` and values ending in 5 at the dropped digit
- **THEN** every result value, null and error equals the captured native result, except in the `exact-negate-beyond-native`, `exact-arith-error-beyond-native` and `exact-cast-error-beyond-native` records, where it equals the recorded Ladybug4j result

#### Scenario: 128-bit ordering
- **WHEN** `INT128` -1 is compared with `INT128` 2^64, and `UINT128` 2^127 with `UINT128` 1
- **THEN** -1 is less than 2^64, and 2^127 is greater than 1, never compared as a signed value

#### Scenario: Timestamp fixture equivalence
- **WHEN** each comparison and cast over `DATE` and the timestamp types is evaluated over the native expression fixture pairs, which include values before the epoch with a remainder below the target unit, each unit's `INT64` limits, dates beyond the `TIMESTAMP_NS` range and a `TIMESTAMP_NS` pair that differs only below one microsecond
- **THEN** every result value, null and error equals the captured native result

#### Scenario: Interval fixture equivalence
- **WHEN** the interval records of the expression fixture are evaluated
- **THEN** every value, null and error equals the captured native result, except in the records whose kind ends in `-beyond-native`, where it equals the recorded Ladybug4j result

### Requirement: Aggregate inputs: key hashing
Each key type SHALL have exactly one per-value hash definition, and the aggregate input path, the vector hash kernels and the hash table (processor/hash-table, requirement "One key hash definition per key type") SHALL all use it. Keys that compare equal under the requirement "Aggregate inputs: key equality" SHALL hash alike. Native `v0.22.1` `Hash` and `CombineHash` are the default definitions, and a definition MAY depart from native only under the rules of the hash-table requirement "One key hash definition per key type"; while the defaults hold, the scenarios below pin them. The default definitions cover `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; a timestamp key as `murmurhash64` of its stored `INT64` value; an `INTERVAL` key as `murmurhash64(keyDays) XOR murmurhash64(keyMicro)` of its normalized key (a recorded divergence from native, which hashes its three fields); and a floating key as `murmurhash64` of zero when it equals zero, of the canonical NaN's bit pattern (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`) when it is a NaN of any sign and payload, and otherwise of its bit pattern zero-extended to 64 bits. The NaN hash is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which hashes a NaN by its raw bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each non-NaN hash equals native's hash for that key, 0.0 and -0.0 hash alike, and the two NaNs hash alike, as the canonical NaN; the expression fixture's `float-hash-beyond-native` records keep native's raw-bit NaN hashes

#### Scenario: Exact numeric hash values
- **WHEN** the `INT128` keys -1, 0, 2^64 and `-2^127`, the `UINT128` key 2^128 − 1, and the `DECIMAL(4, 2)` and `DECIMAL(38, 2)` keys -0.01 are hashed
- **THEN** each hash equals native's hash for that key, and the `DECIMAL(4, 2)` key hashes as the `INT16` value -1

#### Scenario: Timestamp hash values
- **WHEN** the `TIMESTAMP` key -1, the `TIMESTAMP_SEC` key 1577836800 and the `TIMESTAMP_NS` key `Long.MIN_VALUE` are hashed
- **THEN** each hash equals native's hash for that key, which is the hash of the same `INT64` value

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

#### Scenario: Interval hash values
- **WHEN** `1 month`, `30 days` and `720 hours` are hashed
- **THEN** all three hashes equal `murmurhash64(30) XOR murmurhash64(0)`, and a null hashes to the native null hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128` and `DECIMAL` as equality of both 64-bit words or of the physical integer, each timestamp type as equality of its stored `INT64` value, `INTERVAL` as equality of its normalized key `(keyDays, keyMicro)` under both join and grouping equality (a recorded divergence from native `v0.22.1`, corpus intent `beyond-native`), and `DOUBLE` and `FLOAT` as the caller's chosen key equality: join equality, IEEE equality under which -0.0 equals 0.0 and a NaN equals no value, itself included, and two nulls are not equal; or grouping equality, under which additionally every NaN, of any sign and payload, equals every other NaN, and a null equals a null. The NaN rule of grouping equality is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`). The caller SHALL choose the equality explicitly. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared under join equality and then under grouping equality
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, (NaN, -NaN) and (1.5, 1.5) are compared under join equality and under grouping equality
- **THEN** join equality gives true, false, false and true, and grouping equality gives true, true, true and true

#### Scenario: 128-bit key equality
- **WHEN** the `INT128` pairs (2^64, 2^64), (2^64, 0) and (1, 2^64 + 1), which share a low or high word, are compared
- **THEN** the results are true, false and false

#### Scenario: Timestamp key equality
- **WHEN** the `TIMESTAMP_NS` pairs (1500, 1500) and (1500, 1000) are compared
- **THEN** the results are true and false, although both values of the second pair have the same native text

#### Scenario: Interval key equality
- **WHEN** `1 month` is compared with `30 days`, `720 hours`, `29 days 24 hours` and `31 days`
- **THEN** the first three pairs are equal, the last is not, and nulls follow the caller's chosen equality

### Requirement: New operations on every tier
`OR`, `IS NULL`, the arithmetic overloads, the floating comparisons and casts, the 128-bit and decimal comparisons, arithmetic and casts, the timestamp comparisons and casts, the `INTERVAL` comparisons and operators, and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Floating values SHALL agree bit for bit. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

#### Scenario: Tier differential
- **WHEN** seeded batches with nulls, overflow edges and zero divisors are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Floating tier differential
- **WHEN** seeded batches of `FLOAT` and `DOUBLE` values with nulls, NaNs, signed zeros, infinities and zero divisors are evaluated on every tier
- **THEN** result bit patterns, validity, filter selections and first errors are identical

#### Scenario: Exact numeric tier differential
- **WHEN** seeded batches of `INT128`, `UINT128` and `DECIMAL` values of every physical width, with nulls, carries between the 64-bit words, values at each type's limits, rescaling ties and zero divisors, are evaluated on every tier
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Timestamp tier differential
- **WHEN** seeded batches of `DATE` and every timestamp type, with nulls, negative values with remainders below each unit, and values whose conversion overflows, are compared and cast between every pair of types on every tier
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows, and an arithmetic error fails the query in every mode

#### Scenario: Interval tier differential
- **WHEN** seeded `INTERVAL`, `DATE` and `TIMESTAMP` operands, with extremes, nulls and equal values of different spelling, run through every interval operator in interpreted, eager and adaptive execution
- **THEN** values, spelling, nulls, selections and the first error equal the row reference evaluator

### Requirement: List value semantics
The implemented list operations SHALL match pinned native values, null rules and errors. Constructors SHALL preserve null elements; extraction SHALL be 1-based with negative indices from the end and fail for zero or out-of-range indices. Slices SHALL use native inclusive normalized endpoints. IN SHALL use native LIST_CONTAINS semantics, where unmatched null elements do not turn false into null; for `INTERVAL` elements, `IN`, `LIST_CONTAINS` and `LIST_POSITION` SHALL compare by the normalized interval rule.

#### Scenario: Extraction errors
- **WHEN** [10,20] is extracted at indices 1, -1, 0 and 3
- **THEN** the first two values are 10 and 20, index zero fails with `List extract takes 1-based position.`, and index 3 fails with `list_extract(list, index): index=3 is out of range.`

#### Scenario: Native slice endpoints
- **WHEN** LIST_SLICE([10,20,30], 2, -1) and LIST_SLICE([10,20,30], 3, 1) execute
- **THEN** they return [20,30] and [] respectively

#### Scenario: Membership with nulls
- **WHEN** 2 IN [1,NULL], 1 IN [1,NULL] and NULL IN [1,NULL] execute
- **THEN** the values are false, true and null respectively

#### Scenario: Range endpoints and errors
- **WHEN** RANGE(1,3), RANGE(3,1,-1), RANGE(3,1), and RANGE(1,3,0) execute
- **THEN** they return [1,2,3], [3,2,1], [], and the native error `Step of range cannot be 0.` respectively

#### Scenario: Interval membership
- **WHEN** `interval('24 hours') IN [interval('1 day')]`, `list_contains([interval('1 month')], interval('30 days'))` and `list_position([interval('1 day')], interval('24 hours'))` are evaluated
- **THEN** they are true, true and 1, a recorded divergence from native (`beyond-native`, kind `defect`), which answers false, false and 0

### Requirement: Map value semantics
`MAP(keys, values)` SHALL pair equal-length lists in order, keeping duplicate and null keys as native does with its default key check disabled, and fail with `Unaligned key list and value list.` otherwise. `MAP_EXTRACT` SHALL return a list of every value whose key equals the argument, in entry order, with `INTERVAL` keys compared by the normalized interval rule. `MAP_KEYS`, `MAP_VALUES` and `SIZE` SHALL return keys, values and entry count.

#### Scenario: Duplicate and absent keys
- **WHEN** `map_extract(map([1,1],[2,3]), 1)`, `element_at(map(['a'],[1]), 'b')` and `size(map([1,2],[3,4]))` execute
- **THEN** they return [2,3], [] and 2

#### Scenario: Unaligned lists
- **WHEN** `map([1],[2,3])` executes
- **THEN** it fails with `Runtime exception: Unaligned key list and value list.` and publishes no partial batch

#### Scenario: Null values keep their nulls
- **WHEN** `map_values(map([1,2],[3,NULL]))` and `map_keys(map([1,NULL],[3,4]))` execute
- **THEN** they return [3,NULL] and [1,NULL]; native `v0.22.1` returns 0 in place of these fixed-width nulls, and this recorded divergence is pinned by a test

#### Scenario: Interval map key
- **WHEN** `map_extract(map([interval('1 day')], [1]), interval('24 hours'))` is evaluated
- **THEN** it returns `[1]`, a recorded divergence from native (`beyond-native`, kind `defect`), which returns `[]`

## ADDED Requirements

### Requirement: Normalized interval comparison
The six comparisons over `INTERVAL` SHALL order values lexicographically by `(keyDays, keyMicro)`, where `keyDays = 30*months + days + floorDiv(micros, 86400000000)` and `keyMicro = floorMod(micros, 86400000000)`, computed exactly. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose order is contradictory and misses carries.

#### Scenario: Thirty-day normalization
- **WHEN** `interval('1 month')` is compared with `interval('30 days')` and `interval('720 hours')`
- **THEN** `=`, `<=` and `>=` are true and `<>`, `<` and `>` are false, where native answers `1 month < 30 days` and `30 days < 1 month` both true

#### Scenario: Exact carry
- **WHEN** `interval('29 days 24 hours')` is compared with `interval('1 month')`
- **THEN** they are equal, where native answers `<`

#### Scenario: Sub-day carry with negative micros
- **WHEN** (0, 30, -1) and (0, 29, 86399999999) are compared
- **THEN** they are equal, where native answers `>`

#### Scenario: Exactly one order relation
- **WHEN** seeded pairs, including every combination of the field extremes, are compared
- **THEN** exactly one of `<`, `=` and `>` holds for each pair, `<>` is the negation of `=`, `<=` and `>=` agree with them, and the order is transitive

#### Scenario: Extremes do not overflow
- **WHEN** the comparison reads (-2^31, -2^31, -2^63) and (2^31-1, 2^31-1, 2^63-1)
- **THEN** it orders them correctly and raises no error

#### Scenario: Nulls propagate
- **WHEN** either operand is null
- **THEN** the comparison is null

### Requirement: Interval addition and subtraction
`INTERVAL + INTERVAL` and `INTERVAL - INTERVAL` SHALL operate field by field, with no normalization, and SHALL fail when any of the three result fields overflows its type.

#### Scenario: Field-wise result
- **WHEN** `interval('1 month') - interval('1 day')` is evaluated
- **THEN** the result is (1, -1, 0), printed `1 month -1 days`, as native

#### Scenario: Days overflow
- **WHEN** `interval('2147483647 days') + interval('1 day')` is evaluated
- **THEN** it fails with the interval overflow error, where native wraps

#### Scenario: Micros overflow
- **WHEN** `interval('9223372036854775807 us') + interval('1 us')` is evaluated
- **THEN** it fails with the interval overflow error, where native crashes

#### Scenario: Months overflow in subtraction
- **WHEN** (-2^31, 0, 0) minus (1, 0, 0) is evaluated
- **THEN** it fails with the interval overflow error

### Requirement: Interval multiplication
`INTERVAL * INT64` and `INT64 * INTERVAL` SHALL multiply each field by the factor, without normalization, and SHALL fail when any result field overflows.

#### Scenario: Each sign
- **WHEN** (1, 2, 10800000000) is multiplied by 2, by -1 and by 0, in both operand orders
- **THEN** the results are (2, 4, 21600000000), (-1, -2, -10800000000) and (0, 0, 0)

#### Scenario: Overflow of each field
- **WHEN** a value with `months`, `days` or `micros` at its maximum is multiplied by 2
- **THEN** each fails with the interval overflow error

#### Scenario: Only one field overflows
- **WHEN** (1, 0, 2^62) is multiplied by 2
- **THEN** it fails, even though the months and days of the product fit

### Requirement: Interval division
`INTERVAL / INT64` SHALL divide each field truncating toward zero, carrying the month remainder times 30 into days and the day remainder times 86400000000 into micros, with exact intermediates. It SHALL equal native for positive operands where native does not wrap, and SHALL apply the same rule to every sign combination.

#### Scenario: Positive operands as native
- **WHEN** `1 month 1 day / 2` and `5 months / 2` are evaluated
- **THEN** the results are `15 days 12:00:00` and `2 months 15 days`, equal to native

#### Scenario: Negative dividend
- **WHEN** (-1, 0, 0) / 3 and (0, 0, -3600000000) / 2 are evaluated
- **THEN** the results are (0, -10, 0) and (0, 0, -1800000000), where native returns wrapped values

#### Scenario: Negative divisor
- **WHEN** (0, 3, 0) / -1 and (1, 0, 0) / -2 are evaluated
- **THEN** the results are (0, -3, 0) and (0, -15, 0), where native returns `00:00:00` for the first

#### Scenario: Both negative
- **WHEN** (-1, 0, 0) / -2 is evaluated
- **THEN** the result is (0, 15, 0)

#### Scenario: Mixed-sign fields
- **WHEN** (1, -1, 0) / 2 is evaluated
- **THEN** the result is (0, 14, 43200000000)

#### Scenario: Intermediate wider than INT64
- **WHEN** (0, 200000000, 0) / 300000000 is evaluated
- **THEN** the result is (0, 0, 57600000000), the exact truncated quotient

#### Scenario: Division by zero
- **WHEN** any interval is divided by 0
- **THEN** it fails with `Runtime exception: Divide by zero.`, where native crashes

#### Scenario: Quotient overflow
- **WHEN** a value with `months`, `days` or `micros` at its minimum is divided by -1
- **THEN** it fails with the interval overflow error

### Requirement: DATE plus or minus INTERVAL
`DATE + INTERVAL`, `INTERVAL + DATE` and `DATE - INTERVAL` SHALL apply months first, clamping the day to the month end, then days, then the micros truncated toward zero to whole days, as native `v0.22.1`. Subtraction SHALL be the exact negation of the interval, also for a field at its minimum.

#### Scenario: Month-end clamp
- **WHEN** `date('2020-01-31') + interval('1 month')`, `interval('1 month') + date('2020-01-31')` and `date('2020-03-31') - interval('1 month')` are evaluated
- **THEN** all three are `2020-02-29`

#### Scenario: Micros truncate to days
- **WHEN** `date('2020-01-15') + interval('25 hours')` and `date('2020-01-15') - interval('25 hours')` are evaluated
- **THEN** the results are `2020-01-16` and `2020-01-14`

#### Scenario: Negating a minimum field
- **WHEN** a `DATE` minus an interval whose `days` is -2^31 has a result inside the DATE range
- **THEN** the result is that exact date, with no error

### Requirement: TIMESTAMP plus or minus INTERVAL
`TIMESTAMP + INTERVAL`, `INTERVAL + TIMESTAMP` and `TIMESTAMP - INTERVAL` SHALL apply the date rule to the timestamp's floored day, then add the remaining signed micros to the time of day with one carry, as native `v0.22.1`. Subtraction SHALL be the exact negation of the interval, also for a field at its minimum.

#### Scenario: Month and time
- **WHEN** `timestamp('2020-01-31 23:00:00') + interval('1 month 2 hours')` is evaluated
- **THEN** the result is `2020-03-01 01:00:00`

#### Scenario: Borrow across a day
- **WHEN** `timestamp('2020-01-01 00:00:00') - interval('1 us')` is evaluated
- **THEN** the result is `2019-12-31 23:59:59.999999`

#### Scenario: Before the epoch
- **WHEN** `timestamp('1969-12-31 23:59:59') + interval('2 seconds')` and `timestamp('1960-03-31 12:00:00') - interval('1 month')` are evaluated
- **THEN** the results are `1970-01-01 00:00:01` and `1960-02-29 12:00:00`

#### Scenario: Negating the minimum micros
- **WHEN** a timestamp minus an interval whose `micros` is -2^63 has a result inside the `INT64` range
- **THEN** the result is that exact timestamp, with no error

### Requirement: Date and timestamp differences
`DATE - DATE` SHALL return the `INT64` difference in days. `TIMESTAMP - TIMESTAMP` SHALL return an `INTERVAL` with zero months and with days and micros of one sign, computed exactly from the two `INT64` values, and SHALL never fail.

#### Scenario: Date difference
- **WHEN** `date('2020-03-01') - date('2020-01-01')` is evaluated
- **THEN** the result is the `INT64` 60

#### Scenario: Both signs
- **WHEN** `timestamp('2020-03-01 00:00:00') - timestamp('2020-01-01 12:00:00')` and its reverse are evaluated
- **THEN** the results are `59 days 12:00:00` and `-59 days -12:00:00`

#### Scenario: Extreme timestamps
- **WHEN** `Long.MAX_VALUE` minus `Long.MIN_VALUE` and its reverse are evaluated as `TIMESTAMP` values
- **THEN** the results are (0, 213503982, 28909551615) and (0, -213503982, -28909551615), with no error

### Requirement: Temporal results stay in range
A `DATE` result SHALL fail when its day count leaves the signed 32-bit range or when a month step leaves native's year range, with native's `Date out of range` message for the month step. A `TIMESTAMP` result SHALL fail when it leaves the `INT64` range. No result SHALL wrap.

#### Scenario: Month step out of range
- **WHEN** `date('294247-12-31') + interval('1 month')` is evaluated
- **THEN** it fails with `Conversion exception: Date out of range: 294248-1-31.`, as native

#### Scenario: Day count overflow
- **WHEN** `date('2020-01-01') + interval('2147483647 days')` is evaluated
- **THEN** it fails with the DATE range error, where native returns a wrapped date

#### Scenario: Day step past the last native year
- **WHEN** `date('294247-12-31') + interval('1 day')` is evaluated
- **THEN** the result is `294248-01-01`, as native

#### Scenario: Timestamp overflow
- **WHEN** `timestamp('294247-01-10 04:00:54.775807') + interval('1 us')` is evaluated
- **THEN** it fails with the TIMESTAMP range error, where native returns a wrapped timestamp

### Requirement: Interval arithmetic error messages
An interval field overflow SHALL fail with `Overflow exception: Value <l> <op> <r> is not within INTERVAL range.`, and a `DATE` or `TIMESTAMP` range failure other than the month step with the same form naming `DATE` or `TIMESTAMP`. Operands SHALL print in written order as native value text. The message SHALL be built only on the failure path.

#### Scenario: Deterministic messages
- **WHEN** `interval('2147483647 days') + interval('1 day')` fails on every tier
- **THEN** the message is `Overflow exception: Value 2147483647 days + 1 day is not within INTERVAL range.` on each tier

#### Scenario: First error in row order
- **WHEN** a batch holds an overflow in row 3 and a zero divisor in row 5
- **THEN** every tier reports the error of row 3

### Requirement: Interval value text
`INTERVAL` text SHALL equal native `v0.22.1` `IntervalToStringCast` for every value native formats without undefined behavior, and SHALL be defined for `micros` of `Long.MIN_VALUE`.

#### Scenario: Native text
- **WHEN** the interval fixture values are formatted
- **THEN** each text equals the native capture

#### Scenario: Minimum micros
- **WHEN** (0, 0, -2^63) is formatted
- **THEN** the text is the exact negative duration, and no error is raised

### Requirement: Independent interval oracle
The row reference evaluator SHALL compute every `INTERVAL` comparison and operator with exact integers and calendar dates, sharing no code with the kernels it checks.

#### Scenario: Independence check
- **WHEN** the row reference evaluator independence test runs
- **THEN** it finds no dependency of the evaluator on the interval kernels or their math helper
