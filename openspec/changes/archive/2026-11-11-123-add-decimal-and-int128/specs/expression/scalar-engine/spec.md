# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts among the integer, 128-bit, decimal and floating types that native defines; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`; the decimal overloads of `+`, `-`, `*`, `%` and `NEGATE`; and `^` over `DOUBLE`. Results SHALL equal native `v0.22.1` results for the same values.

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

#### Scenario: Floating fixture equivalence
- **WHEN** each floating comparison, arithmetic overload, `^` and cast is evaluated over the native expression fixture pairs, which include NaN, -0.0, 0.0, ±inf, subnormals, the largest finite values and values halfway between integers
- **THEN** every result bit pattern, null and error equals the captured native result

#### Scenario: Exact numeric fixture equivalence
- **WHEN** each comparison, arithmetic overload and cast over `INT128`, `UINT128` and `DECIMAL` is evaluated over the native expression fixture pairs, which include each type's extremes, zero, values whose low word is all ones, decimals at `±(10^p − 1)` and values ending in 5 at the dropped digit
- **THEN** every result value, null and error equals the captured native result

#### Scenario: 128-bit ordering
- **WHEN** `INT128` -1 is compared with `INT128` 2^64, and `UINT128` 2^127 with `UINT128` 1
- **THEN** -1 is less than 2^64, and 2^127 is greater than 1, never compared as a signed value

### Requirement: Aggregate inputs: key hashing
Key hashes SHALL use the native `v0.22.1` hash functions for `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; and a floating key as `murmurhash64` of zero when it equals zero and otherwise of its bit pattern zero-extended to 64 bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each hash equals native's hash for that key, 0.0 and -0.0 hash alike, and the two NaNs hash differently

#### Scenario: Exact numeric hash values
- **WHEN** the `INT128` keys -1, 0, 2^64 and `-2^127`, the `UINT128` key 2^128 − 1, and the `DECIMAL(4, 2)` and `DECIMAL(38, 2)` keys -0.01 are hashed
- **THEN** each hash equals native's hash for that key, and the `DECIMAL(4, 2)` key hashes as the `INT16` value -1

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128` and `DECIMAL` as equality of both 64-bit words or of the physical integer, and IEEE equality for `DOUBLE` and `FLOAT`, under which -0.0 equals 0.0 and a NaN equals no value, itself included. Whether two nulls are equal SHALL be an explicit caller choice. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared with nulls-equal off and then on
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, and (1.5, 1.5) are compared
- **THEN** the results are true, false and true

#### Scenario: 128-bit key equality
- **WHEN** the `INT128` pairs (2^64, 2^64), (2^64, 0) and (1, 2^64 + 1), which share a low or high word, are compared
- **THEN** the results are true, false and false

### Requirement: New operations on every tier
`OR`, `IS NULL`, the arithmetic overloads, the floating comparisons and casts, the 128-bit and decimal comparisons, arithmetic and casts, and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Floating values SHALL agree bit for bit. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

#### Scenario: Tier differential
- **WHEN** seeded batches with nulls, overflow edges and zero divisors are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Floating tier differential
- **WHEN** seeded batches of `FLOAT` and `DOUBLE` values with nulls, NaNs, signed zeros, infinities and zero divisors are evaluated on every tier
- **THEN** result bit patterns, validity, filter selections and first errors are identical

#### Scenario: Exact numeric tier differential
- **WHEN** seeded batches of `INT128`, `UINT128` and `DECIMAL` values of every physical width, with nulls, carries between the 64-bit words, values at each type's limits, rescaling ties and zero divisors, are evaluated on every tier
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows, and an arithmetic error fails the query in every mode

## ADDED Requirements

### Requirement: 128-bit arithmetic is checked
`+`, `-`, `*`, `/`, `%` and `NEGATE` over `INT128` and `UINT128` SHALL compute exactly, with division and modulo truncating toward zero, and SHALL fail with native's messages: `INT128 is out of range: cannot add.`, `cannot subtract.`, `cannot multiply.` and `cannot negate INT128_MIN`, their `UINT128` forms for `+`, `-` and `*`, and `Divide by zero.` and `Modulo by zero.`, each with native's exception prefix. `UINT128` negation SHALL wrap modulo 2^128, as native does.

#### Scenario: Carries and overflow
- **WHEN** `2^64 − 1 + 1`, `2^127 − 1 + 1` and `2^127 − 1 * 2` are evaluated over `INT128` columns
- **THEN** the first gives 2^64, and the others fail with native's add and multiply overflow messages

#### Scenario: Unsigned limits
- **WHEN** `2^128 − 1 + 1`, `0 − 1` and `-(1)` are evaluated over `UINT128` columns
- **THEN** the first two fail with native's `UINT128` add and subtract messages, and the negation gives 2^128 − 1

#### Scenario: Division
- **WHEN** `-7 / 2`, `-7 % 2`, `x / 0` and `-2^127 / -1` are evaluated over `INT128` columns
- **THEN** the results are -3 and -1, then native's zero-divisor message, then `INT128 is out of range: cannot negate INT128_MIN`

### Requirement: INT128_MIN operands and results
`INT128` `*`, `/` and `%` with an `INT128_MIN` operand SHALL fail with `INT128 is out of range: cannot negate INT128_MIN` and native's exception prefix, whatever the other operand, because native negates negative operands first. `INT128` `-` whose exact result is `INT128_MIN` SHALL fail with `INT128 is out of range: cannot subtract.`, as native's subtraction does.

#### Scenario: Subtraction reaching INT128_MIN
- **WHEN** `-2^127 - 0` and `-1 - (2^127 − 1)` are evaluated over `INT128` columns
- **THEN** each fails with `INT128 is out of range: cannot subtract.`, as the expression fixture records

#### Scenario: INT128_MIN operands
- **WHEN** `-2^127 * -1`, `-2^127 * 1`, `-2^127 * 0`, `-2^127 / 1` and `-2^127 % 3` are evaluated over `INT128` columns
- **THEN** each fails with `INT128 is out of range: cannot negate INT128_MIN`, as the expression fixture records

### Requirement: Decimal arithmetic evaluation
Decimal `+`, `-` and `*` SHALL add, subtract or multiply the operands' scaled integers in the result's physical type, and fail with native's `Decimal Addition result is out of range`, `Decimal Subtraction result is out of range` or `Decimal Multiplication Result is out of range` when the result's magnitude reaches `10^p` of the result precision. `%` SHALL be the truncating remainder, failing with `Modulo by zero.` for a zero divisor, and `NEGATE` SHALL negate.

#### Scenario: Exact decimal results
- **WHEN** `a + b`, `a * b` and `a % b` are evaluated over `DECIMAL(4, 2)` columns with `a` = -1.10 and `b` = 2.25
- **THEN** the results are 1.150 as `DECIMAL(5, 3)`, -2.4750 as `DECIMAL(9, 4)` and -1.10 as `DECIMAL(4, 2)`, because native's `+` and `-` give scale `max(s1, s2) + 1` below precision 38

#### Scenario: Precision overflow
- **WHEN** `99.9 + 0.1` is evaluated over two `DECIMAL(4, 1)` columns, and `99.99 + 0.01` over two `DECIMAL(4, 2)` columns
- **THEN** the first gives 100.00 as `DECIMAL(5, 2)`, and the second fails with `Decimal Addition result is out of range`, because native's sum type keeps the operands' integer digits; and when two `DECIMAL(38, 0)` columns holding `10^38 − 1` are added, the addition fails with `Decimal Addition result is out of range`

### Requirement: Decimal cast evaluation
A cast to a decimal SHALL produce `value · 10^s`, a cast between decimals SHALL rescale by a power of ten, and a cast from a decimal to an integer SHALL divide by `10^s`, each rounding half away from zero; a cast to a floating type SHALL divide by `10^s` in that type. A result outside the target's range SHALL fail with native's message for the cast kind, with native's value text and type name.

#### Scenario: Rounding half away from zero
- **WHEN** `DECIMAL(6, 3)` values 123.125, -123.125 and 0.005 are cast to `DECIMAL(5, 2)`, and the `DECIMAL(3, 1)` values 2.5 and -2.5 to `INT8`
- **THEN** the results are 123.13, -123.13 and 0.01, then 3 and -3

#### Scenario: Range failures
- **WHEN** the `INT64` 1000 is cast to `DECIMAL(4, 1)`, the `DECIMAL(5, 1)` 1000.0 to `DECIMAL(4, 1)`, and the `DECIMAL(4, 1)` 200.0 to `INT8` over columns
- **THEN** they fail with `To Decimal Cast Failed: 1000 is not in DECIMAL(4, 1) range`, `Decimal Cast Failed: input 1000.0 is not in range of DECIMAL(4, 1)` and `Cast Failed: 200.0 is not in INT8 range`, with native's exception prefix, and no result of the batch is published

#### Scenario: Narrow targets fail instead of wrapping
- **WHEN** an `INT64` value whose scaled form does not fit the target's physical integer, such as 65541 cast to `DECIMAL(4, 0)`, which leaves 5 in 16 bits, is cast over a column
- **THEN** the cast fails with native's range message, and the expression fixture records native's own result for the same input

### Requirement: Decimal casts to UINT128
A cast of a decimal with precision above 18 to `UINT128` SHALL fail with `Value 340282366920938463463374607431768211455 is not within INT128 range.`, whatever its value, and a cast of a negative decimal to `UINT128` SHALL fail with `Cannot cast negative value to UINT128.` before rounding, each with native's exception prefix, as native does.

#### Scenario: Native UINT128 cast failures
- **WHEN** the `DECIMAL(38, 10)` values 0 and 1.5 and the `DECIMAL(4, 2)` value -0.01 are cast to `UINT128` over columns
- **THEN** the first two fail with the `INT128` range message, the third with the negative-value message, and the `DECIMAL(4, 2)` value 1.25 gives 1

### Requirement: 128-bit cast evaluation
Casts between `INT128`, `UINT128`, the narrower integer types and the floating types SHALL be exact where the value fits, round to nearest-even into a floating type, and round half to even from a floating type. A value outside the target's range, a negative value cast to `UINT128`, and a NaN SHALL fail with native's message for that cast.

#### Scenario: Narrowing and sign
- **WHEN** the `INT128` values 2^63 and -1 are cast to `INT64` and to `UINT128`, and the `UINT128` 2^127 to `INT128`
- **THEN** 2^63 to `INT64` fails with `Value 9223372036854775808 is not within INT64 range`, -1 to `INT64` gives -1, -1 to `UINT128` fails with `Cannot cast negative INT128 value -1 to UINT128`, and 2^127 to `INT128` fails with `Value 170141183460469231731687303715884105728 is not within INT128 range.`, each with native's exception prefix

#### Scenario: Floating sources beyond the range
- **WHEN** the `DOUBLE` values 1e39, -1e39, NaN and 2.5 are cast to `INT128` over a column
- **THEN** the first three fail with the narrowing message, 2.5 gives 2, and the expression fixture records native's own result for each input
