# Spec Delta

## ADDED Requirements

### Requirement: Generated key hashes equal the key hash definition
A generated operator stage SHALL hash each key schema by calling, per row and left to right, the key hash definition of each key type and the combine definition, with the flat-key and null rules of the interpreted hash paths, so every hash it produces equals the hash the interpreted path produces for the same row.

#### Scenario: Hash equivalence per schema
- **WHEN** seeded batches of one-, two- and three-column keys over every scalar key type, flat and unflat, with nulls, over every selection form and sliced views, are hashed by a generated stage and by the interpreted hash path
- **THEN** every selected row receives the same hash from both

### Requirement: One table mechanics implementation for both paths
The directory walk, tag and word compare, entry append, partitioning, chunk and directory growth and resets, and the stored-key compare of a hash table SHALL have one implementation, which interpreted operators and generated operator stages both use. A generated stage SHALL supply only per-row hashes and probe key words to it.

#### Scenario: Generated stage reuses the table
- **WHEN** a grouped aggregate and a hash join run generated, and the constant pools of their stage classes are inspected
- **THEN** no stage class references a hash-table, directory or chunk type, and every entry found or stored on the generated path is found or stored by the table's own locate and append methods
