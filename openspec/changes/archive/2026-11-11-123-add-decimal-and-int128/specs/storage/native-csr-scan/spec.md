# Spec Delta

## ADDED Requirements

### Requirement: Exact numeric relationship properties
Projected `DECIMAL`, `INT128` and `UINT128` relationship properties SHALL decode with the same decoding as node property columns. CSR offset and length header columns SHALL keep their existing codec admission.

#### Scenario: Wide relationship properties
- **WHEN** a fixture relationship table with `DECIMAL(18, 2)`, `DECIMAL(38, 4)`, `INT128` and `UINT128` properties, with nulls and a bit-packed `INT128` segment, is expanded and its properties projected
- **THEN** every projected value and null marker equals the native oracle's result
