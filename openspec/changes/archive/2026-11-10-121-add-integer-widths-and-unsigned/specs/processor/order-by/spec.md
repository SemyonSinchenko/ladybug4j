# Spec Delta

## MODIFIED Requirements

### Requirement: Key ordering
Rows SHALL be ordered by the order keys from left to right, each ascending or descending as written. `BOOL` SHALL order false before true, the signed integer types, `SERIAL` and `DATE` numerically, the unsigned integer types numerically as unsigned values, and `STRING` by unsigned byte comparison, where a proper prefix is smaller. Descending SHALL reverse each value order.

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

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, each integer type, `SERIAL` and `DATE` as a fixed width of the type's byte width with a sign flip for signed types and none for unsigned types, and `STRING` as UTF-8. The value normalization (sign flip and descending inversion) SHALL be a per-value kernel definition. The encoded bytes of `BOOL`, `INT64`, `DATE` and `STRING` keys SHALL be unchanged, and the admitted order-key types SHALL be `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `DATE` and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types is mapped
- **THEN** mapping fails with the same diagnostic as before this change

### Requirement: Nested sort payloads
Full sort and top-k SHALL store and emit nested payload columns through the shared nested value operations while preserving existing factorization and multiplicity rules. SQL order-key admission SHALL remain the scalar order-key types; nested payload support SHALL not admit nested order keys.

#### Scenario: Full sort and top-k carry children
- **WHEN** internal operator tests sort scalar keys carrying list, fixed-list, struct and dense-union payloads, including null parents and children
- **THEN** full sort and top-k emit the matching nested payload for every retained row, and their windows agree up to the existing tie contract

#### Scenario: Nested key stays unsupported
- **WHEN** a nested ORDER BY key is mapped
- **THEN** it fails through the existing unsupported-order-key diagnostic before sort state is allocated

#### Scenario: Factorized nested payload
- **WHEN** a selected unflat payload group containing nested values and multiplicity is sorted on a supported scalar key
- **THEN** the group remains factorized through sort, its nested child domains remain intact, and only the existing result collector performs counted flattening
