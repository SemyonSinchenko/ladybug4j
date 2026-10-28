# Spec Delta

## ADDED Requirements

### Requirement: Index vocabulary read from the contract
Index type names, storage-info widths, constraint and definition codes, accepted key types, and capability level names SHALL be read from the contract index tables. No storage, catalog, or planner class SHALL keep its own copy of these names or codes. Decoded declarations, availability decisions, and diagnostics SHALL be unchanged.

#### Scenario: Known index types come from the table
- **WHEN** index metadata declares the type `HASH` with an 8-byte storage info or `ART` with a 16-byte storage info
- **THEN** the reader decodes the native storage info as before this change, matching the type name and width against the contract rows

#### Scenario: Unknown native codes fail as format errors
- **WHEN** a declaration carries an index constraint or definition code that the contract tables do not list
- **THEN** decoding fails with a format error naming the code, as before this change

#### Scenario: Unknown type and width stay opaque
- **WHEN** a declaration names a type the contract does not list, or a listed type with a different storage-info width
- **THEN** the declaration remains an inspectable opaque entry that the planner cannot select, as before this change

#### Scenario: Key support follows the table
- **WHEN** an index is declared over a key type that the contract index key table does not list
- **THEN** the index is marked unavailable before index content is read, with the same diagnostic as before this change
