# Spec Delta

## MODIFIED Requirements

### Requirement: Nested key schema admission
Nested key admission SHALL resolve complete ordered child schemas once at construction through the shared key-admission boundary. Equality SHALL require the same parameterized schema. A nested physical type ID alone SHALL not supply child semantics. Stored/probe, probe/probe and stored/stored comparisons SHALL reuse one nested traversal and the same leaf definitions.

#### Scenario: Schema mismatch
- **WHEN** keys have equal leaf bytes but different array sizes, field names, field order, union member declarations, or decimal precisions or scales
- **THEN** they cannot compare equal or be probed as interchangeable schemas

#### Scenario: Unsupported key leaf
- **WHEN** a nested key contains an unsupported hash leaf, such as UUID, an empty STRUCT, or a NODE, REL or path semantic type
- **THEN** admission fails with the stable key diagnostic before allocation and all hash/equality entry points reject the same schema

#### Scenario: Exact numeric key leaves
- **WHEN** a nested key `STRUCT(a INT128, b DECIMAL(9, 2))[]` is admitted and used for grouping
- **THEN** admission succeeds, and hashing and equality use the 128-bit and `INT32` leaf definitions
