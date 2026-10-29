# Spec Delta

## REMOVED Requirements

### Requirement: Unconfirmable type frames are preserved or rejected
**Reason**: Nested type frames now decode; only user-defined and extension frames still reject.
**Migration**: Covered by the added requirement "Parameterized type frames decode".

## ADDED Requirements

### Requirement: Parameterized type frames decode
The system SHALL decode the version-47 extra type information of `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, and `UNION` type frames, recursively, into parameterized logical types. Every declared length, count, and nesting level MUST be bounded by the remaining frame bytes and by a fixed nesting depth before it is acted on. User-defined and extension type frames MUST still fail deterministically, reporting the entry name and bounded byte range.

#### Scenario: Bounded scalar extra info is decoded
- **WHEN** a property declares `DECIMAL(18, 3)`
- **THEN** its decoded type is `DECIMAL(18, 3)` with physical type `INT64`, and the property stays unsupported for scanning and binding

#### Scenario: Nested type frame is decoded
- **WHEN** a property type frame declares a list, array, struct, map, or union type, including one nested inside another
- **THEN** decoding returns the complete parameterized type with native field names and order, and the frame's physical type matches the contract's physical type for its logical type

#### Scenario: Malformed nested frame is rejected
- **WHEN** a nested type frame declares a field count or name length beyond the remaining bytes, including a `u64` value with its high bit set, nests deeper than the fixed depth, a `MAP` child that is not a two-field `KEY`/`VALUE` struct, or a `UNION` whose first field is not `tag UINT16`
- **THEN** decoding fails with a deterministic invalid-format diagnostic naming the entry and bounded byte range, and no snapshot is published

#### Scenario: User-defined type frame is rejected
- **WHEN** a property type frame uses the user-defined category
- **THEN** decoding fails with the stable extension-type diagnostic including the entry and bounded byte range

### Requirement: Parameterized type declaration fixture
A compatibility fixture written by native `v0.21.1` SHALL declare node properties of type `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, and at least one doubly nested type. Its manifest SHALL record each property's native type name as the oracle reports it.

#### Scenario: Declarations match the oracle
- **WHEN** the catalog of the parameterized-type fixture is decoded
- **THEN** every property's rendered type name equals the native name recorded in the manifest

#### Scenario: Columns stay unsupported for scanning
- **WHEN** a scan of one of the fixture's parameterized-type columns is requested
- **THEN** it fails with the existing stable unsupported diagnostic for that type, before any page of the column is read
