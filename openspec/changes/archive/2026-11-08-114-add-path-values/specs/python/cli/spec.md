# Spec Delta

## ADDED Requirements

### Requirement: Path values in text output
The `table` and `csv` output formats SHALL write a path value or graph list in the same one-line native shell form as the TUI grid, recognized from the Arrow field metadata. `json` SHALL write a path as an object with keys `_NODES` and `_RELS` holding arrays of value objects, and `arrow` SHALL write the struct unchanged.

#### Scenario: Path as CSV
- **WHEN** a query returning a path value is run with `--output csv`
- **THEN** each data line's path field has unquoted text equal to the native `v0.22.1` shell text of that path, as native's `-m csv` output prints it

#### Scenario: Path as JSON
- **WHEN** the same query is run with `--output json`
- **THEN** each line's path is an object with keys `_NODES` and `_RELS`, whose elements are objects keyed by field name with `null` for null fields
