# Spec Delta

## ADDED Requirements

### Requirement: Node and relationship values in text output
The `table` and `csv` output formats SHALL write a node or relationship value in the same one-line native shell form as the TUI grid, recognized from the Arrow field metadata. `json` SHALL write it as an object keyed by field name, and `arrow` SHALL write the struct unchanged.

#### Scenario: Node value as CSV
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2` is run with `--output csv`
- **THEN** each data line holds one field whose unquoted text equals the native `v0.22.1` shell text of that node, as native's `-m csv` output prints it

#### Scenario: Node value as JSON
- **WHEN** the same query is run with `--output json`
- **THEN** each line's `n` is an object with keys `_ID`, `_LABEL` and the property names, with `null` for null properties
