# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `STRING`, and `INTERNAL_ID`; three-valued `AND` and `OR`; three-valued `NOT`; `IS NULL` and `IS NOT NULL`; `CONTAINS`; string-to-date conversion; the casts among the integer, 128-bit, decimal and floating types that native defines; the casts among `DATE` and the timestamp types; the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over every integer type, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`; the decimal overloads of `+`, `-`, `*`, `%` and `NEGATE`; and `^` over `DOUBLE`. Results SHALL equal native `v0.22.1` results for the same values.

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

#### Scenario: Timestamp fixture equivalence
- **WHEN** each comparison and cast over `DATE` and the timestamp types is evaluated over the native expression fixture pairs, which include values before the epoch with a remainder below the target unit, each unit's `INT64` limits, dates beyond the `TIMESTAMP_NS` range and a `TIMESTAMP_NS` pair that differs only below one microsecond
- **THEN** every result value, null and error equals the captured native result

### Requirement: Aggregate inputs: key hashing
Key hashes SHALL use the native `v0.22.1` hash functions for `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `STRING`, and `INTERNAL_ID`, selected by the key's logical type: an integer key SHALL hash as native's `murmurhash64` of its value converted to 64 bits, sign-extended for signed types and zero-extended for unsigned types; a 128-bit key as `murmurhash64` of its low word XOR `murmurhash64` of its high word; a decimal key as its physical integer type; a timestamp key as `murmurhash64` of its stored `INT64` value; and a floating key as `murmurhash64` of zero when it equals zero and otherwise of its bit pattern zero-extended to 64 bits. A key of any other type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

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

#### Scenario: Timestamp hash values
- **WHEN** the `TIMESTAMP` key -1, the `TIMESTAMP_SEC` key 1577836800 and the `TIMESTAMP_NS` key `Long.MIN_VALUE` are hashed
- **THEN** each hash equals native's hash for that key, which is the hash of the same `INT64` value

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash

### Requirement: Aggregate inputs: key equality
Key equality SHALL compare key values of two vectors at given position pairs with native equality for each supported type, including every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128` and `DECIMAL` as equality of both 64-bit words or of the physical integer, each timestamp type as equality of its stored `INT64` value, and IEEE equality for `DOUBLE` and `FLOAT`, under which -0.0 equals 0.0 and a NaN equals no value, itself included. Whether two nulls are equal SHALL be an explicit caller choice. The result SHALL be one Boolean per pair, without per-pair objects.

#### Scenario: Equality with nulls
- **WHEN** pairs of equal values, unequal values, a null and a value, and two nulls are compared with nulls-equal off and then on
- **THEN** the results are true, false, false, false, and then true, false, false, true

#### Scenario: Floating key equality
- **WHEN** the `DOUBLE` pairs (-0.0, 0.0), (NaN, NaN) with one bit pattern, and (1.5, 1.5) are compared
- **THEN** the results are true, false and true

#### Scenario: 128-bit key equality
- **WHEN** the `INT128` pairs (2^64, 2^64), (2^64, 0) and (1, 2^64 + 1), which share a low or high word, are compared
- **THEN** the results are true, false and false

#### Scenario: Timestamp key equality
- **WHEN** the `TIMESTAMP_NS` pairs (1500, 1500) and (1500, 1000) are compared
- **THEN** the results are true and false, although both values of the second pair have the same native text

### Requirement: New operations on every tier
`OR`, `IS NULL`, the arithmetic overloads, the floating comparisons and casts, the 128-bit and decimal comparisons, arithmetic and casts, the timestamp comparisons and casts, and `CASE` SHALL give the same values, nulls, selections and first errors in interpreted, eager and adaptive execution as the row reference evaluator, over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers. Floating values SHALL agree bit for bit. Adaptive execution runs each batch on either the scalar evaluators or the eager generated stage, so the seeded differential compares those two per-batch paths, and end-to-end queries cover the switch between them.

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

## ADDED Requirements

### Requirement: Timestamp conversions follow native rounding
A conversion between timestamp units SHALL go through microseconds as native `v0.22.1` does. A division (microseconds to milliseconds or seconds, nanoseconds to microseconds) SHALL truncate toward zero. A conversion to `DATE` SHALL floor the microsecond value by day.

#### Scenario: Values before the epoch
- **WHEN** the `TIMESTAMP` value -1 is cast to `TIMESTAMP_MS` and to `DATE`, and the `TIMESTAMP_NS` value -1 to `DATE`
- **THEN** the results are 0, 1969-12-31 and 1970-01-01, as native's

### Requirement: Timestamp multiplications fail on overflow
Every timestamp unit multiplication, including the scaling of a parsed `TIMESTAMP_NS` value, SHALL fail when its result leaves the `INT64` range, with native's checked `INT64` multiplication message `Value <a> * <b> is not within INT64 range.` and overflow prefix. Native wraps silently at `v0.22.1`, so the expression fixture records each wrapped value with the `beyond-native` intent.

#### Scenario: Overflow
- **WHEN** the `TIMESTAMP_SEC` value 10000000000000 is cast to `TIMESTAMP`
- **THEN** the cast fails with `Value 10000000000000 * 1000000 is not within INT64 range.`, beyond native, which returns the wrapped value `265698-05-04 (BC) 09:44:50.448384`

#### Scenario: DATE beyond the timestamp range
- **WHEN** a stored `DATE` of 200000000 days is cast to `TIMESTAMP`
- **THEN** the cast fails with the `INT64` range message for `200000000 * 86400000000`, beyond native, which wraps silently; the expression fixture records native's wrapped value with the `beyond-native` intent

### Requirement: Timestamp value text never fails
The value text of a `TIMESTAMP_SEC` or `TIMESTAMP_MS` value whose microsecond value leaves the `INT64` range SHALL be native's text of the two's-complement wrapped microsecond value, as native prints it.

#### Scenario: Wrapped value text
- **WHEN** the value text of the `TIMESTAMP_MS` and the `TIMESTAMP_SEC` value `Long.MAX_VALUE` is produced
- **THEN** it is `1969-12-31 23:59:59.999` and `1969-12-31 23:59:59`, equal to native's text, and nothing fails
