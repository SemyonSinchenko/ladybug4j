# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DOUBLE`, `FLOAT`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts between integer and floating types; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `DOUBLE` and `FLOAT`; and `^` over `DOUBLE`. Results SHALL equal native `v0.22.1` results for the same values.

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

### Requirement: Aggregate inputs: key hashing
Key hashes SHALL use the native `v0.22.1` hash functions for `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DOUBLE`, `FLOAT`, `DATE`, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types, and a floating key as `murmurhash64` of zero when it equals zero and otherwise of its bit pattern zero-extended to 64 bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Signed and unsigned widths of one byte pattern
- **WHEN** the `INT8` value -1 and the `UINT8` value 255 are hashed
- **THEN** each hash equals native's hash for that value, and the two hashes differ

#### Scenario: Floating hash values
- **WHEN** the `DOUBLE` and `FLOAT` keys 0.0, -0.0, 1.5, -inf and two NaNs with different payloads are hashed
- **THEN** each hash equals native's hash for that key, 0.0 and -0.0 hash alike, and the two NaNs hash differently

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, and IEEE equality for `DOUBLE` and `FLOAT`, under which -0.0 equals 0.0 and a NaN equals no value, itself included. Whether two nulls are equal SHALL be an explicit caller choice. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared with nulls-equal off and then on
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, and (1.5, 1.5) are compared
- **THEN** the results are true, false and true

### Requirement: New operations on every tier
`OR`, `IS NULL`, the arithmetic overloads, the floating comparisons and casts, and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Floating values SHALL agree bit for bit. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

#### Scenario: Tier differential
- **WHEN** seeded batches with nulls, overflow edges and zero divisors are evaluated by the scalar evaluators, the eager generated filter and projection, and the row reference evaluator
- **THEN** results, validity, filter selections and first errors are identical

#### Scenario: Floating tier differential
- **WHEN** seeded batches of `FLOAT` and `DOUBLE` values with nulls, NaNs, signed zeros, infinities and zero divisors are evaluated on every tier
- **THEN** result bit patterns, validity, filter selections and first errors are identical

#### Scenario: Queries on every tier
- **WHEN** `OR`, `IS NULL`, arithmetic and `CASE` queries run in interpreted, eager and adaptive execution with 1 and 3 workers
- **THEN** every mode returns the same rows, and an arithmetic error fails the query in every mode

## ADDED Requirements

### Requirement: Floating comparisons follow native NaN rules
`FLOAT` and `DOUBLE` comparisons SHALL compute as native `v0.22.1` does: `=` is IEEE equality, `<>` its negation, `>` IEEE greater-than, `>=` greater-than or equal, `<` the negation of `>=`, and `<=` the negation of `>`. A comparison with a NaN operand is therefore false for `=`, `>` and `>=`, and true for `<>`, `<` and `<=`; -0.0 equals 0.0.

#### Scenario: NaN operands
- **WHEN** `NaN` and `1.0` are compared with each operator in both operand orders over columns
- **THEN** `=`, `>` and `>=` are false and `<>`, `<` and `<=` are true in both orders, as the expression fixture records

#### Scenario: Filter over NaN
- **WHEN** `MATCH (n:T) WHERE n.d < 0.0 RETURN n.d` runs over rows holding -1.0, 1.0 and NaN
- **THEN** the rows -1.0 and NaN are returned

#### Scenario: Signed zero
- **WHEN** -0.0 and 0.0 are compared with `=`, `<` and `>`
- **THEN** the results are true, false and false

### Requirement: Floating arithmetic follows IEEE 754 without errors
`+`, `-`, `*` and `/` over `FLOAT` and `DOUBLE` SHALL compute in the overload's type with IEEE 754 round-to-nearest-even, `%` SHALL be native's `fmod`, `NEGATE` SHALL flip the sign, also of zero and NaN, and `^` SHALL equal native's `pow` result for the expression fixture pairs. No floating operation SHALL fail: overflow gives an infinity, and a zero divisor gives an infinity or NaN, as native returns.

#### Scenario: Division and modulo by zero
- **WHEN** `1.0 / 0.0`, `-1.0 / 0.0`, `0.0 / 0.0` and `5.5 % 0.0` are evaluated over columns
- **THEN** the results are +inf, -inf, NaN and NaN, and no error is raised

#### Scenario: Overflow to infinity
- **WHEN** the largest finite `DOUBLE` is multiplied by 2, and the largest finite `FLOAT` is added to itself
- **THEN** the results are +inf in their own types, and no error is raised

#### Scenario: Single precision
- **WHEN** an `INT64` column holding 16777217 is added to a `FLOAT` column holding 0.0
- **THEN** the result is the `FLOAT` 16777216, because the integer is cast to `FLOAT` first, as native does

#### Scenario: Negating zero
- **WHEN** the negation of the `DOUBLE` 0.0 is evaluated over a column
- **THEN** the result is -0.0

### Requirement: Floating cast evaluation
A cast into a floating type SHALL round to nearest-even and never fail, a `DOUBLE` beyond the `FLOAT` range giving an infinity, and `FLOAT` to `DOUBLE` being exact. A cast from a floating type to an integer type SHALL round half to even, and SHALL fail when the value or its rounded result is outside the target range, or is NaN, with `Overflow exception: Value <v> is not within <T> range`, where `<v>` is native's `%f` text and a `SERIAL` target is named `INT64`.

#### Scenario: Rounding to integers
- **WHEN** the `DOUBLE` values 2.5, 3.5, -2.5 and 127.4 are cast to `INT8`
- **THEN** the results are 2, 4, -2 and 127

#### Scenario: Out-of-range and NaN
- **WHEN** the `DOUBLE` values 128.0, -0.5 to `UINT8`, NaN and +inf are cast to `INT8` or `UINT8` over columns
- **THEN** each fails with native's message, as `Overflow exception: Value 128.000000 is not within INT8 range`, and no result of the batch is published

#### Scenario: Rounding beyond the range check
- **WHEN** the `DOUBLE` 127.6 is cast to `INT8`, which passes native's range check but rounds to 128
- **THEN** the cast fails with `Overflow exception: Value 127.600000 is not within INT8 range`

#### Scenario: Unsigned and wide integer sources
- **WHEN** `UINT64` 18446744073709551615 and `INT64` 9007199254740993 are cast to `DOUBLE`
- **THEN** the results are 18446744073709551616.0 and 9007199254740992.0, as native returns
