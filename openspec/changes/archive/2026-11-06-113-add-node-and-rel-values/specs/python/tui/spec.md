# Spec Delta

## ADDED Requirements

### Requirement: Node and relationship cells
A grid cell of a node or relationship value SHALL be one line in native `v0.22.1`'s shell form: `{_ID: 0:1, _LABEL: A, id: 2, x: 20}` for a node and `(0:0)-{_LABEL: R, _ID: 2:0, w: 5}->(1:0)` for a relationship, with null properties left out. The TUI SHALL recognize such columns from the result's Arrow field metadata only, through the public Python API.

#### Scenario: Node and relationship cells
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r LIMIT 1` is shown in the grid
- **THEN** the `a` cell reads `{_ID: <table>:<offset>, _LABEL: P, ...}` without its null properties and the `r` cell reads `(<src>)-{_LABEL: KNOWS, _ID: <table>:<offset>, ...}->(<dst>)`, each equal to the native shell text of the same row

#### Scenario: Plain structs keep their form
- **WHEN** a STRUCT value with fields `_ID` and `_LABEL` but without the graph value metadata is shown
- **THEN** its cell keeps the existing struct text
