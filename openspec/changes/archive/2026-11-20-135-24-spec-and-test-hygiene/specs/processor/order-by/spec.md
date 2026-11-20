## MODIFIED Requirements

### Requirement: One order-key encoding per value form
Each order-key type SHALL be encoded by the owner of its value form: `BOOL` as a Boolean, each integer type, `SERIAL`, `DATE` and each timestamp type as a fixed width of the type's byte width with a sign flip for signed types and none for unsigned types, `INT128` as its big-endian high word with the sign bit flipped followed by its big-endian low word, `UINT128` as its big-endian high word followed by its big-endian low word, `DECIMAL` as its physical integer type, `FLOAT` and `DOUBLE` as native's encoding of their bit pattern (all bits inverted when the value compares below zero, otherwise the sign bit flipped), and `STRING` as UTF-8. The value normalization (sign flip, floating transform and descending inversion) SHALL be a per-value kernel definition. The encoded bytes of `BOOL`, `INT64`, `DATE` and `STRING` keys SHALL be unchanged, and the admitted order-key types SHALL be `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL`, `DOUBLE`, `FLOAT`, `DATE`, the timestamp types and `STRING`.

#### Scenario: Encoded keys are pinned
- **WHEN** a value, an extreme value, and a null of each order-key type, the `DOUBLE` and `FLOAT` values -0.0, 0.0, ±inf and NaNs of both signs, the `INT128` values -1 and 2^64, and strings shorter than, equal to and longer than the 12-byte prefix, are encoded ascending and descending
- **THEN** each encoded key equals its pinned byte pattern

#### Scenario: Timestamp keys encode as INT64
- **WHEN** the same stored value is encoded as an `INT64` key and as a key of each timestamp type, ascending and descending
- **THEN** all encoded keys are byte-identical

#### Scenario: Encoded order equals the reference order
- **WHEN** seeded random rows of every order-key type with nulls are sorted by their encoded keys and by the reference comparator, ascending and descending
- **THEN** both orders are equal up to ties

#### Scenario: Other types still rejected
- **WHEN** an `ORDER BY` key of a type other than the admitted order-key types is mapped
- **THEN** mapping fails with an unsupported-feature diagnostic before any sort state is built

### Requirement: Nested sort cleanup and allocation
Nested sort storage SHALL use the database-governed execution pool and reusable child buffers. Growth, top-k reduction, failure and cancellation SHALL release discarded descendants and preserve retained payloads without per-row objects or per-batch arrays.

#### Scenario: Top-k reduction releases children
- **WHEN** repeated top-k reductions discard rows with large nested payloads
- **THEN** only retained rows remain logically visible, discarded child stores are reclaimed or bounded by pool policy, and the steady-state allocation measurement confirms the documented steady-state shell budget

#### Scenario: Sort memory denial
- **WHEN** child-store growth exceeds the execution memory limit
- **THEN** the managed memory diagnostic is raised and parent, child and scratch bytes return to baseline after cleanup
