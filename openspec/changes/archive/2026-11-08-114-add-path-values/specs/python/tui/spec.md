# Spec Delta

## ADDED Requirements

### Requirement: Path and graph list cells
A grid cell of a path value SHALL be one line in native `v0.22.1`'s shell form `{_NODES: [<node>,<node>], _RELS: [<rel>]}`, and a graph list cell `[<value>,<value>]`, with list items separated by `,` without a space and each element in the node or relationship cell form. The TUI SHALL recognize such columns from the result's Arrow field metadata only, through the public Python API.

#### Scenario: Path cell
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..1]->(b:P) RETURN p LIMIT 1` is shown in the grid
- **THEN** the `p` cell reads `{_NODES: [{_ID: ...},{_ID: ...}], _RELS: [(<src>)-{_LABEL: KNOWS, _ID: ...}->(<dst>)]}`, equal to the native shell text of the same row

#### Scenario: Empty path lists
- **WHEN** a recursive relationship value of a length-1 path is shown
- **THEN** its `_NODES` part reads `_NODES: []`, as native prints it
