# Spec Delta

## ADDED Requirements

### Requirement: Interval text output
The CLI and TUI SHALL print an `INTERVAL` value, at the top level and inside lists, structs, maps, unions, nodes, relationships and paths, as native `v0.22.1` value text.

#### Scenario: Top-level text
- **WHEN** `RETURN interval('1 year 2 mons 3 days 04:05:06.5') AS i` runs with `--output csv`
- **THEN** the cell is `1 year 2 months 3 days 04:05:06.5`, equal to native's `-m csv` output

#### Scenario: Interval field of a node
- **WHEN** `MATCH (n:T) RETURN n` runs with `--output csv` over a node with an `INTERVAL` field
- **THEN** the node text contains the field's native interval text
