# Spec Delta

## ADDED Requirements

### Requirement: Nested column chunk geometry
The system SHALL validate the storage metadata of `LIST`, `ARRAY`, and `STRUCT` column chunks, `MAP` and `UNION` included, at open, as native `v0.21.1` writes them. A nested parent chunk SHALL occupy no value pages and keep its own null chunk. Every child chunk SHALL pass the same codec, page-range, and null checks as a top-level chunk, recursively, before any page is decoded.

#### Scenario: Native nested columns open
- **WHEN** the parameterized-type fixture written by native `v0.21.1` is opened
- **THEN** every nested column, including the doubly nested `STRUCT(a INT64[])[]`, passes validation and the node table opens

#### Scenario: Nested parent with value pages
- **WHEN** a nested parent chunk declares a page range, or a child chunk's page range leaves the file
- **THEN** open fails with a deterministic invalid-format diagnostic naming the table, group, column, and child path, and no page is decoded

### Requirement: Nested child chunks match the declared type
The list size and offset chunks and every struct field chunk SHALL declare exactly the parent chunk's value count. The list data chunk SHALL carry the declared element type, and its length MAY differ from the row count. The struct field chunks SHALL match the declared fields in count, order, and type. A violation MUST fail deterministically with a diagnostic naming the child path.

#### Scenario: List data length is independent of rows
- **WHEN** a list column's data chunk declares fewer or more elements than the column has rows
- **THEN** validation accepts it, because a null or empty list stores no elements

#### Scenario: Child chunk disagrees with its type
- **WHEN** a size, offset, or struct field chunk declares a value count different from its parent, or a child chunk stores a type other than the declared one
- **THEN** open fails with a deterministic invalid-format diagnostic naming the table, group, column, and child path
