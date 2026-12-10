## ADDED Requirements

### Requirement: BLOB, UUID and JSON columns decode
`BLOB` and `JSON` columns SHALL decode through the string chunk path and `UUID` columns through the 16-byte integer path, top level, nested in lists and structs, and as relationship properties, keeping each stored value's bytes.

#### Scenario: Native fixture values
- **WHEN** every query of `special-types-db`'s `api-captures.json` runs
- **THEN** each cell renders as the text native's `lbug_value_to_string` printed, including ordering by `UUID` and `BLOB`, casts to `STRING`, `octet_length`, and grouping by `JSON`

