## MODIFIED Requirements

### Requirement: Index vocabulary read from the contract
Index type names, storage-info widths, constraint and definition codes, accepted key types, and capability level names SHALL be read from the contract index tables. No storage, catalog, or planner class SHALL keep its own copy of these names or codes. Decoded declarations, availability decisions, and diagnostics SHALL follow those tables.

#### Scenario: Known index types come from the table
- **WHEN** index metadata declares the type `HASH` with an 8-byte storage info or `ART` with a 16-byte storage info
- **THEN** the reader decodes the native storage info, matching the type name and width against the contract rows

#### Scenario: Unknown native codes fail as format errors
- **WHEN** a declaration carries an index constraint or definition code that the contract tables do not list
- **THEN** decoding fails with a format error naming the code

#### Scenario: Unknown type and width stay opaque
- **WHEN** a declaration names a type the contract does not list, or a listed type with a different storage-info width
- **THEN** the declaration remains an inspectable opaque entry that the planner cannot select

#### Scenario: Key support follows the table
- **WHEN** an index is declared over a key type that the contract index key table does not list
- **THEN** the index is marked unavailable before index content is read, with a diagnostic naming the unsupported key type

### Requirement: Rebuilt index data is off-heap
A rebuilt index SHALL keep its slots, keys, row offsets, string arena, and sort permutation in off-heap buffers leased from the database's `DERIVED` pool. The number of heap objects a rebuilt index holds MUST NOT grow with its entry count, and a lookup on a built index SHALL allocate no heap object.

#### Scenario: Heap objects do not scale with entries
- **WHEN** the same primary index is rebuilt over a table with 1,000 rows and over one with 100,000 rows
- **THEN** both indexes hold the same number of heap objects, and the larger index's extra bytes appear only in `DERIVED` current bytes

#### Scenario: Warm lookups allocate nothing
- **WHEN** a worker performs many primary and secondary lookups through one read context on a built rebuilt index
- **THEN** heap allocation per extra lookup under the steady-state allocation measurement is zero beyond a documented per-context constant

#### Scenario: Results unchanged by the move off-heap
- **WHEN** the rebuilt-index equality, range, duplicate, null, string, and date fixture tests run
- **THEN** they return the visible offsets their fixtures expect
