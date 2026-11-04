# Spec Delta

## ADDED Requirements

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, `INT64` as an 8-byte and `DATE` as a 4-byte signed fixed width, and `STRING` as UTF-8. The value normalization (sign flip and descending inversion) SHALL be a per-value kernel definition. The encoded bytes SHALL be unchanged by this consolidation, and the admitted order-key types SHALL stay `BOOL`, `INT64`, `DATE` and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than `BOOL`, `INT64`, `DATE` or `STRING` is mapped
- **THEN** mapping fails with the same diagnostic as before this change
