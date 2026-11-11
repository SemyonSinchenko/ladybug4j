# Spec Delta

## MODIFIED Requirements

### Requirement: Parameterized type frames decode
The system SHALL decode the version-49 extra type information of `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, and `UNION` type frames, recursively, into parameterized logical types. Every declared length, count, and nesting level MUST be bounded by the remaining frame bytes and by a fixed nesting depth before it is acted on. User-defined and extension type frames MUST still fail deterministically, reporting the entry name and bounded byte range.

#### Scenario: Bounded scalar extra info is decoded
- **WHEN** a property declares `DECIMAL(18, 3)`
- **THEN** its decoded type is `DECIMAL(18, 3)` with physical type `INT64`, and the property scans and binds with that type

#### Scenario: Nested type frame is decoded
- **WHEN** a property type frame declares a list, array, struct, map, or union type, including one nested inside another
- **THEN** decoding returns the complete parameterized type with native field names and order, and the frame's physical type matches the contract's physical type for its logical type

#### Scenario: Malformed nested frame is rejected
- **WHEN** a nested type frame declares a field count or name length beyond the remaining bytes, including a `u64` value with its high bit set, nests deeper than the fixed depth, a `MAP` child that is not a two-field `KEY`/`VALUE` struct, or a `UNION` whose first field is not `tag UINT16`
- **THEN** decoding fails with a deterministic invalid-format diagnostic naming the entry and bounded byte range, and no snapshot is published

#### Scenario: User-defined type frame is rejected
- **WHEN** a property type frame uses the user-defined category
- **THEN** decoding fails with the stable extension-type diagnostic including the entry and bounded byte range
