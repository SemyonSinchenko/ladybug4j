# Spec Delta

## MODIFIED Requirements

### Requirement: Key ordering
Rows SHALL be ordered by the order keys from left to right, each ascending or descending as written. `BOOL` SHALL order false before true, the signed integer types, `SERIAL` and `DATE` numerically, the unsigned integer types numerically as unsigned values, `FLOAT` and `DOUBLE` in native `v0.22.1`'s encoded-key order, and `STRING` by unsigned byte comparison, where a proper prefix is smaller. Descending SHALL reverse each value order.

#### Scenario: Mixed directions
- **WHEN** rows `(1, "b")`, `(2, "a")`, `(1, "a")`, and `(2, "b")` are ordered by the first key ascending and the second descending
- **THEN** the result is `(1, "b")`, `(1, "a")`, `(2, "b")`, `(2, "a")`

#### Scenario: String byte order
- **WHEN** `"b"`, `"ab"`, `"a"`, `"é"`, `""`, and two strings of 20 bytes that share their first 15 bytes are ordered ascending
- **THEN** `""` is first and `"é"` is last, `"a"` precedes `"ab"`, and the two long strings follow their first differing byte

#### Scenario: Every key type
- **WHEN** rows are ordered by a `BOOL`, an `INT64`, a `DATE`, and a `STRING` key, and some rows differ only in the last key
- **THEN** the order follows the first key on which two rows differ, with each key's value order

#### Scenario: Integer-width keys
- **WHEN** rows are ordered ascending by an `INT8` key holding -128, -1, 0 and 127, and by a `UINT64` key holding 0, 1, 2^63 and 2^64 − 1
- **THEN** the `INT8` order is -128, -1, 0, 127 and the `UINT64` order is 0, 1, 2^63, 2^64 − 1, and descending reverses both

#### Scenario: Floating keys
- **WHEN** rows are ordered ascending by a `DOUBLE` key and by a `FLOAT` key holding -inf, -1.5, the smallest negative subnormal, -0.0, 0.0, 1.5, +inf, a NaN with the sign bit clear, a NaN with the sign bit set, and a null
- **THEN** each order equals the order native `v0.22.1` returns for the same rows, recorded in the node-scan fixture manifest, finite non-zero values order numerically, the null is last, and descending reverses the order

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, each integer type, `SERIAL` and `DATE` as a fixed width of the type's byte width with a sign flip for signed types and none for unsigned types, `FLOAT` and `DOUBLE` as native's encoding of their bit pattern (all bits inverted when the value compares below zero, otherwise the sign bit flipped), and `STRING` as UTF-8. The value normalization (sign flip, floating transform and descending inversion) SHALL be a per-value kernel definition. The encoded bytes of `BOOL`, `INT64`, `DATE` and `STRING` keys SHALL be unchanged, and the admitted order-key types SHALL be `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DOUBLE`, `FLOAT`, `DATE` and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, the `DOUBLE` and `FLOAT` values -0.0, 0.0, ±inf and NaNs of both signs, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types is mapped
- **THEN** mapping fails with the same diagnostic as before this change
