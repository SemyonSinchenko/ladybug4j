# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts between integer types; and the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type and `SERIAL`. Results SHALL equal native `v0.22.1` results for the same values.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values
- **THEN** every value and null equals the captured native result

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Containment with edge needles
- **WHEN** `CONTAINS` evaluates an empty needle or a needle longer than the value
- **THEN** the results follow the stage-08 byte-string semantics

#### Scenario: Unsigned ordering
- **WHEN** `UINT8` 200 is compared with `UINT8` 100, and `UINT64` 18446744073709551615 with `UINT64` 1
- **THEN** the larger unsigned value compares greater in both cases, never as a negative signed value

### Requirement: Aggregate inputs: key hashing
Key hashes SHALL use the native `v0.22.1` hash functions for `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DATE`, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64` and `SERIAL`. Whether two nulls are equal SHALL be an explicit caller choice. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared with nulls-equal off and then on
- **THEN** the results are true, false, false, false, and then true, false, false, true

### Requirement: Checked INT64 arithmetic
Integer `+`, `-` and `*` SHALL fail on overflow of the overload's type instead of wrapping, for every integer type and `SERIAL`. `/` SHALL truncate toward zero and `%` SHALL take the sign of the dividend. A zero divisor SHALL fail for `/` and `%`. For signed types, the type's minimum divided by or modulo `-1` and the negation of the type's minimum SHALL fail as overflow. Negation of an unsigned value SHALL wrap modulo the type's range, as native does.

#### Scenario: Native values
- **WHEN** each arithmetic overload is evaluated over the native expression fixture pairs, including `INT64` minimum and maximum, zero, one and minus one
- **THEN** every value and null equals the captured native result

#### Scenario: Native values per width
- **WHEN** each arithmetic overload of every integer type is evaluated over the native expression fixture pairs of that type, including its minimum and maximum, zero, one and, for signed types, minus one
- **THEN** every value, null and error equals the captured native result

#### Scenario: Truncation and sign
- **WHEN** `-7 / 2`, `7 / -2`, `-7 % 2` and `7 % -2` are evaluated over columns
- **THEN** the results are `-3`, `-3`, `-1` and `1`

#### Scenario: Overflow
- **WHEN** `9223372036854775807 + 1`, `-9223372036854775808 - 1`, `4611686018427387904 * 2`, `-9223372036854775808 / -1`, `-9223372036854775808 % -1` and the negation of `-9223372036854775808` are evaluated over columns
- **THEN** each fails, and no result of the batch is published

#### Scenario: Narrow and unsigned overflow
- **WHEN** `INT8` 127 + 1, `INT16` -32768 / -1, `UINT8` 1 - 2, `UINT32` 65536 * 65536 and `UINT64` 18446744073709551615 + 1 are evaluated over columns
- **THEN** each fails as overflow of its own type, and no result of the batch is published

#### Scenario: Unsigned negation wraps
- **WHEN** the negation of `UINT8` 24 is evaluated over a column
- **THEN** the result is `UINT8` 232, as native returns

### Requirement: Arithmetic error messages
An arithmetic evaluation error's native message SHALL be native's message with its exception prefix: `Overflow exception: Value <l> <op> <r> is not within <T> range.` for `+ - * / %`, `Overflow exception: Value <v> cannot be negated within <T> range.` for negation, and `Runtime exception: Divide by zero.` or `Runtime exception: Modulo by zero.` for a zero divisor. `<T>` SHALL be native's type name for the overload's type, and unsigned operands SHALL print as unsigned decimals.

#### Scenario: Messages
- **WHEN** an addition overflows on `9223372036854775807` and `1`, a division has divisor zero, and a modulo has divisor zero
- **THEN** the messages are `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`, `Runtime exception: Divide by zero.` and `Runtime exception: Modulo by zero.`

#### Scenario: Division overflow message
- **WHEN** `-9223372036854775808 / -1` is evaluated over columns
- **THEN** the message is `Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.`

#### Scenario: Narrow and unsigned messages
- **WHEN** `INT8` 127 + 1 and `UINT64` 18446744073709551615 + 1 are evaluated over columns, and a `SERIAL` addition overflows
- **THEN** the messages are `Overflow exception: Value 127 + 1 is not within INT8 range.`, `Overflow exception: Value 18446744073709551615 + 1 is not within UINT64 range.`, and native's message for the `SERIAL` overload recorded in the expression fixture

## ADDED Requirements

### Requirement: Integer cast evaluation
A runtime cast between integer types SHALL produce the source value in the target type. A widening cast SHALL never fail. A cast whose value is outside the target range SHALL fail with `Overflow exception: Value <v> is not within <T> range`, with no trailing period, where a `SERIAL` target names `INT64`, as native does. A null SHALL cast to a null.

#### Scenario: Widening and narrowing values
- **WHEN** `INT8` -1 is cast to `INT64` and to `INT16`, `UINT8` 255 to `INT16`, and `INT64` 100 to `UINT8`
- **THEN** the results are -1, -1, 255 and 100

#### Scenario: Out-of-range casts
- **WHEN** `INT64` 300 is cast to `INT8`, `INT8` -1 to `UINT64`, and `UINT64` 18446744073709551615 to `INT64` over columns
- **THEN** each fails with native's overflow message for that value and target, and no result of the batch is published

#### Scenario: Cast error order
- **WHEN** a cast over a batch fails at rows 4 and 9
- **THEN** the reported error is row 4's, as for every other fallible scalar function
