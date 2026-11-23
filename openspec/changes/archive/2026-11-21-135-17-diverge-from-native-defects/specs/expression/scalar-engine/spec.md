## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts among the integer, 128-bit, decimal and floating types that native defines; the casts among `DATE` and the timestamp types; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`; the decimal overloads of `+`, `-`, `*`, `%` and `NEGATE`; and `^` over `DOUBLE`. Results SHALL equal native `v0.22.1` results for the same values, except where a requirement records a divergence from native (corpus intent `beyond-native`); the expression fixture records each such case with native's result and Ladybug4j's.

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

### Requirement: Aggregate inputs: key hashing
Each key type SHALL have exactly one per-value hash definition, and the aggregate input path, the vector hash kernels and the hash table (processor/hash-table, requirement "One key hash definition per key type") SHALL all use it. Keys that compare equal under the requirement "Aggregate inputs: key equality" SHALL hash alike. Native `v0.22.1` `Hash` and `CombineHash` are the default definitions, and a definition MAY depart from native only under the rules of the hash-table requirement "One key hash definition per key type"; while the defaults hold, the scenarios below pin them. The default definitions cover `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; a timestamp key as `murmurhash64` of its stored `INT64` value; and a floating key as `murmurhash64` of zero when it equals zero, of the canonical NaN's bit pattern (`0x7fc00000` for `FLOAT`, `0x7ff8000000000000` for `DOUBLE`) when it is a NaN of any sign and payload, and otherwise of its bit pattern zero-extended to 64 bits. The NaN hash is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which hashes a NaN by its raw bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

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

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128` and `DECIMAL` as equality of both 64-bit words or of the physical integer, each timestamp type as equality of its stored `INT64` value, and `DOUBLE` and `FLOAT` as the caller's chosen key equality: join equality, IEEE equality under which -0.0 equals 0.0 and a NaN equals no value, itself included, and two nulls are not equal; or grouping equality, under which additionally every NaN, of any sign and payload, equals every other NaN, and a null equals a null. The NaN rule of grouping equality is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`). The caller SHALL choose the equality explicitly. The result SHALL be one Boolean per pair, without per-pair objects.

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

### Requirement: Arithmetic error messages
An arithmetic evaluation error's native message SHALL be native's message with its exception prefix: `Overflow exception: Value <l> <op> <r> is not within <T> range.` for `+ - * / %`, `Overflow exception: Value <v> cannot be negated within <T> range.` for the negation of a signed type, `Overflow exception: Value 0 - <v> is not within <T> range.` for the negation of a non-zero unsigned value, and `Runtime exception: Divide by zero.` or `Runtime exception: Modulo by zero.` for a zero divisor. `<T>` SHALL be native's type name for the overload's type, and unsigned operands SHALL print as unsigned decimals.

#### Scenario: Messages
- **WHEN** an addition overflows on `9223372036854775807` and `1`, a division has divisor zero, and a modulo has divisor zero
- **THEN** the messages are `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`, `Runtime exception: Divide by zero.` and `Runtime exception: Modulo by zero.`

#### Scenario: Division overflow message
- **WHEN** `-9223372036854775808 / -1` is evaluated over columns
- **THEN** the message is `Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.`

#### Scenario: Narrow and unsigned messages
- **WHEN** `INT8` 127 + 1 and `UINT64` 18446744073709551615 + 1 are evaluated over columns, and a `SERIAL` addition overflows
- **THEN** the messages are `Overflow exception: Value 127 + 1 is not within INT8 range.`, `Overflow exception: Value 18446744073709551615 + 1 is not within UINT64 range.`, and native's message for the `SERIAL` overload recorded in the expression fixture

#### Scenario: Unsigned negation message
- **WHEN** the negation of the `UINT64` 18446744073709551615 is evaluated over a column
- **THEN** the message is `Overflow exception: Value 0 - 18446744073709551615 is not within UINT64 range.`

### Requirement: Floating cast evaluation
A cast into a floating type SHALL round to nearest-even and never fail, a `DOUBLE` beyond the `FLOAT` range giving an infinity, and `FLOAT` to `DOUBLE` being exact. A cast from a floating type to an integer type SHALL round half to even and SHALL fail when the rounded value is outside the target range, or the value is NaN or infinite, with `Overflow exception: Value <v> is not within <T> range`, where `<v>` is native's `%f` text and a `SERIAL` target is named `INT64`. Checking the rounded value is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which checks the unrounded value first and so rejects values that round into the range.

#### Scenario: Rounding to integers
- **WHEN** the `DOUBLE` values 2.5, 3.5, -2.5 and 127.4 are cast to `INT8`
- **THEN** the results are 2, 4, -2 and 127

#### Scenario: Out-of-range and NaN
- **WHEN** the `DOUBLE` values 128.0, -0.6 to `UINT8`, NaN and +inf are cast to `INT8` or `UINT8` over columns
- **THEN** each fails with native's message, as `Overflow exception: Value 128.000000 is not within INT8 range`, and no result of the batch is published

#### Scenario: Rounding beyond the range check
- **WHEN** the `DOUBLE` 127.6 is cast to `INT8`, which passes native's range check but rounds to 128
- **THEN** the cast fails with `Overflow exception: Value 127.600000 is not within INT8 range`

#### Scenario: Rounding into the range
- **WHEN** the `DOUBLE` values -128.4, -128.5 and -128.6 are cast to `INT8`, and -0.4 and -0.5 to `UINT8`, over columns in interpreted, eager and adaptive execution
- **THEN** the results are -128, -128, a failure with `Overflow exception: Value -128.600000 is not within INT8 range`, 0 and 0, where native fails all five, and the expression fixture records the answers as `float-cast-error-beyond-native`

#### Scenario: Unsigned and wide integer sources
- **WHEN** `UINT64` 18446744073709551615 and `INT64` 9007199254740993 are cast to `DOUBLE`
- **THEN** the results are 18446744073709551616.0 and 9007199254740992.0, as native returns

### Requirement: 128-bit arithmetic is checked
`+`, `-`, `*`, `/`, `%` and `NEGATE` over `INT128` and `UINT128` SHALL compute exactly, with division and modulo truncating toward zero, and SHALL fail with native's messages: `INT128 is out of range: cannot add.`, `cannot subtract.`, `cannot multiply.` and `cannot negate INT128_MIN`, their `UINT128` forms for `+`, `-` and `*`, and `Divide by zero.` and `Modulo by zero.`, each with native's exception prefix. `UINT128` negation of a non-zero value SHALL fail with `UINT128 is out of range: cannot subtract.`, and negation of 0 SHALL give 0; this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which wraps modulo 2^128.

#### Scenario: Carries and overflow
- **WHEN** `2^64 − 1 + 1`, `2^127 − 1 + 1` and `2^127 − 1 * 2` are evaluated over `INT128` columns
- **THEN** the first gives 2^64, and the others fail with native's add and multiply overflow messages

#### Scenario: Unsigned limits
- **WHEN** `2^128 − 1 + 1`, `0 − 1`, `-(1)` and `-(0)` are evaluated over `UINT128` columns
- **THEN** the first three fail with native's `UINT128` add and subtract messages, where native's negation gives 2^128 − 1, and the last gives 0

#### Scenario: Division
- **WHEN** `-7 / 2`, `-7 % 2`, `x / 0` and `-2^127 / -1` are evaluated over `INT128` columns
- **THEN** the results are -3 and -1, then native's zero-divisor message, then `INT128 is out of range: cannot negate INT128_MIN`

### Requirement: INT128_MIN operands and results
`INT128` `-`, `*`, `/` and `%` with an `INT128_MIN` operand or result SHALL return the exact result when it is representable. A result outside the `INT128` range SHALL fail with native's exception prefix and `INT128 is out of range: cannot negate INT128_MIN` for `*` and `/` with an `INT128_MIN` operand, or `INT128 is out of range: cannot subtract.` for `-`. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which negates negative operands of `*`, `/` and `%` first and rejects every difference equal to `INT128_MIN`.

#### Scenario: Subtraction reaching INT128_MIN
- **WHEN** `-2^127 - 0` and `-1 - (2^127 − 1)` are evaluated over `INT128` columns
- **THEN** both give `-2^127`, where native fails with `INT128 is out of range: cannot subtract.`, and the expression fixture records them as `exact-arith-error-beyond-native`

#### Scenario: INT128_MIN operands
- **WHEN** `-2^127 * 1`, `-2^127 * 0`, `-2^127 / 1`, `-2^127 % 3`, `-2^127 % -1`, `-2^127 * -1`, `-2^127 / -1` and `-2^127 - 1` are evaluated over `INT128` columns
- **THEN** the first five give `-2^127`, 0, `-2^127`, -2 and 0, where native fails each with `cannot negate INT128_MIN`; the next two fail with `INT128 is out of range: cannot negate INT128_MIN`, and the last with `INT128 is out of range: cannot subtract.`

### Requirement: Decimal arithmetic evaluation
Decimal `+`, `-` and `*` SHALL add, subtract or multiply the operands' scaled integers in the result's physical type, and fail with native's `Decimal Addition result is out of range`, `Decimal Subtraction result is out of range` or `Decimal Multiplication Result is out of range` when the result's magnitude reaches `10^p` of the result precision. `%` SHALL be the truncating remainder, failing with `Modulo by zero.` for a zero divisor, and `NEGATE` SHALL negate.

#### Scenario: Exact decimal results
- **WHEN** `a + b`, `a * b` and `a % b` are evaluated over `DECIMAL(4, 2)` columns with `a` = -1.10 and `b` = 2.25
- **THEN** the results are 1.15 as `DECIMAL(5, 2)`, -2.4750 as `DECIMAL(9, 4)` and -1.10 as `DECIMAL(4, 2)`, because `+` and `-` add an integer digit (binder/query-binding requirement "Decimal arithmetic result types"), where native gives 1.150 as `DECIMAL(5, 3)`

#### Scenario: Precision overflow
- **WHEN** `99.9 + 0.1` is evaluated over two `DECIMAL(4, 1)` columns, `99.99 + 0.01` over two `DECIMAL(4, 2)` columns, `(10^18 − 1) + 1` over two `DECIMAL(18, 0)` columns, and `(10^38 − 1) + (10^38 − 1)` over two `DECIMAL(38, 0)` columns
- **THEN** the first gives 100.0 as `DECIMAL(5, 1)` and the second 100.00 as `DECIMAL(5, 2)`, where native fails, and the last two fail with `Decimal Addition result is out of range` at the precision caps 18 and 38

#### Scenario: Capped product
- **WHEN** a `DECIMAL(4, 2)` column is multiplied by an `INT128` column, a product typed `DECIMAL(38, 2)` at the precision cap, over the rows 1.50 × 10^35, 0.01 × (10^38 − 1) and a row whose scaled product reaches 10^38, in interpreted, eager and adaptive execution
- **THEN** the first two products are exact, and the third fails with `Decimal Multiplication Result is out of range`

### Requirement: 128-bit cast evaluation
Casts between `INT128`, `UINT128`, the narrower integer types and the floating types SHALL be exact where the value fits, round to nearest-even into a floating type, and round half to even from a floating type, checking the rounded value against the target's range. A value outside the target's range, a negative value cast to `UINT128`, and a NaN SHALL fail with native's message for that cast.

#### Scenario: Narrowing and sign
- **WHEN** the `INT128` values 2^63 and -1 are cast to `INT64` and to `UINT128`, and the `UINT128` 2^127 to `INT128`
- **THEN** 2^63 to `INT64` fails with `Value 9223372036854775808 is not within INT64 range`, -1 to `INT64` gives -1, -1 to `UINT128` fails with `Cannot cast negative INT128 value -1 to UINT128`, and 2^127 to `INT128` fails with `Value 170141183460469231731687303715884105728 is not within INT128 range.`, each with native's exception prefix

#### Scenario: Floating sources beyond the range
- **WHEN** the `DOUBLE` values 1e39, -1e39, NaN and 2.5 are cast to `INT128` over a column
- **THEN** the first three fail with the narrowing message, 2.5 gives 2, and the expression fixture records native's own result for each input

## REMOVED Requirements

### Requirement: Floating comparisons follow native NaN rules
**Reason**: Native `v0.22.1` computes `<` and `<=` as negations, so a NaN operand makes them true; Ladybug4j now uses IEEE comparisons.
**Migration**: Replaced by "Floating comparisons are IEEE".

### Requirement: Checked INT64 arithmetic
**Reason**: Its scenario "Unsigned negation wraps" pinned native's wrapping unsigned negation, which is now a checked error.
**Migration**: Replaced by "Checked integer arithmetic", which keeps every other rule and scenario, and "Checked unsigned negation".

### Requirement: Decimal casts to UINT128
**Reason**: It pinned native's failure of every decimal with precision above 18 cast to `UINT128`; such casts now round.
**Migration**: Replaced by "Decimal casts to UINT128 round".

## ADDED Requirements

### Requirement: Floating comparisons are IEEE
`FLOAT` and `DOUBLE` comparisons SHALL be IEEE 754 comparisons: with a NaN operand, `=`, `<`, `<=`, `>` and `>=` SHALL be false and `<>` true, and -0.0 SHALL equal 0.0. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which computes `<` as `!(>=)` and `<=` as `!(>)`, true for a NaN operand. Nested `LIST`, `ARRAY` and `STRUCT` comparisons SHALL keep native's composition of their leaf comparisons.

#### Scenario: NaN operands
- **WHEN** `NaN` and `1.0` are compared with each operator in both operand orders over columns, in the interpreted, generated and row-reference tiers
- **THEN** `<>` is true and the other five are false in both orders, and the expression fixture records the `<` and `<=` cases as `float-compare-beyond-native` with native's true result

#### Scenario: Filter over NaN
- **WHEN** `MATCH (n:T) WHERE n.d < 0.0 RETURN n.d` runs over rows holding -1.0, 1.0 and NaN
- **THEN** only the row -1.0 is returned

#### Scenario: NaN constant
- **WHEN** a column holding NaN, nulls and finite values is compared with a NaN constant on either side with each operator, as a filter and as a projection
- **THEN** every non-null row is false except under `<>`, where it is true, null rows are null, and every tier equals the row reference evaluator

#### Scenario: Signed zero
- **WHEN** -0.0 and 0.0 are compared with `=`, `<` and `>`
- **THEN** the results are true, false and false

### Requirement: Checked integer arithmetic
Integer `+`, `-` and `*` SHALL fail on overflow of the overload's type instead of wrapping, for every integer type and `SERIAL`. `/` SHALL truncate toward zero and `%` SHALL take the sign of the dividend. A zero divisor SHALL fail for `/` and `%`. For signed types, the type's minimum divided by or modulo `-1` and the negation of the type's minimum SHALL fail as overflow.

#### Scenario: Native values
- **WHEN** each arithmetic overload is evaluated over the native expression fixture pairs, including `INT64` minimum and maximum, zero, one and minus one
- **THEN** every value and null equals the captured native result

#### Scenario: Native values per width
- **WHEN** each arithmetic overload of every integer type is evaluated over the native expression fixture pairs of that type, including its minimum and maximum, zero, one and, for signed types, minus one
- **THEN** every value, null and error equals the captured native result, except in the `int-negate-beyond-native` records, where it equals the recorded error of requirement "Checked unsigned negation"

#### Scenario: Truncation and sign
- **WHEN** `-7 / 2`, `7 / -2`, `-7 % 2` and `7 % -2` are evaluated over columns
- **THEN** the results are `-3`, `-3`, `-1` and `1`

#### Scenario: Overflow
- **WHEN** `9223372036854775807 + 1`, `-9223372036854775808 - 1`, `4611686018427387904 * 2`, `-9223372036854775808 / -1`, `-9223372036854775808 % -1` and the negation of `-9223372036854775808` are evaluated over columns
- **THEN** each fails, and no result of the batch is published

#### Scenario: Narrow and unsigned overflow
- **WHEN** `INT8` 127 + 1, `INT16` -32768 / -1, `UINT8` 1 - 2, `UINT32` 65536 * 65536 and `UINT64` 18446744073709551615 + 1 are evaluated over columns
- **THEN** each fails as overflow of its own type, and no result of the batch is published

### Requirement: Checked unsigned negation
Negation of a non-zero value of an unsigned integer type from `UINT8` to `UINT64` SHALL fail with the overflow error that `0 - x` gives for its type, and negation of 0 SHALL give 0. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which wraps modulo the type's range.

#### Scenario: Unsigned negation is checked
- **WHEN** the negations of `UINT8` 24 and of `UINT8` 0 are evaluated over a column in interpreted, eager and adaptive execution
- **THEN** the first fails with `Overflow exception: Value 0 - 24 is not within UINT8 range.`, where native returns 232, and the second gives 0

#### Scenario: Negation error order
- **WHEN** `-n.u8 + n.u8 / (n.u8 - n.u8)` and `n.u8 / (n.u8 - n.u8) + -n.u8` are evaluated over rows with a non-zero `u8`
- **THEN** the first fails with the negation's error and the second with `Runtime exception: Divide by zero.` in every tier

### Requirement: Decimal casts to UINT128 round
A cast of a decimal to `UINT128` SHALL fail with `Cannot cast negative value to UINT128.` and native's exception prefix for a negative value, checked before rounding, and otherwise SHALL round half away from zero, as the other decimal-to-integer casts do. For a decimal with precision above 18 this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which fails every such cast with `Value 340282366920938463463374607431768211455 is not within INT128 range.`

#### Scenario: UINT128 casts of decimals
- **WHEN** the `DECIMAL(38, 10)` values 0, 1.5 and 2.5 and the `DECIMAL(4, 2)` values -0.01 and 1.25 are cast to `UINT128` over columns
- **THEN** the results are 0, 2 and 3, where native fails with the `INT128` range message, then the negative-value failure, and 1

#### Scenario: Negative wide decimal
- **WHEN** the `DECIMAL(38, 10)` value -0.5 is cast to `UINT128`
- **THEN** the cast fails with `Overflow exception: Cannot cast negative value to UINT128.`, although the value would round to zero
