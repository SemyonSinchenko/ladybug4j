## ADDED Requirements

### Requirement: Table comments
The decoded node table and rel group payloads SHALL keep each table's native comment text, empty when the table has none.

#### Scenario: Uncommented tables
- **WHEN** the benchmark schema catalog is decoded
- **THEN** every table's comment is empty, and `show_tables` returns an empty `comment` for each
