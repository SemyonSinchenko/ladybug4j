## ADDED Requirements

### Requirement: Shortest-path results
A recursive extend of a shortest-path kind SHALL return, for each source and each destination other than the source that a path of at most the upper bound's hops reaches, the shortest such paths: by hop count for `SHORTEST` and `ALL SHORTEST`, by the sum of the relationships' weights for `WSHORTEST` and `ALL WSHORTEST`. `ALL` kinds SHALL return every such path, a weighted one every such path that visits no node twice; the other kinds exactly one per source and destination, which one is not specified. A destination no such path reaches SHALL return no row. A relationship predicate SHALL hold for every relationship and a node predicate for every intermediate node, as for every recursive relationship: a node failing the node predicate is reached as a destination but no path continues through it, where native also drops it as a destination. A weighted row SHALL carry the path's cost. A negative weight SHALL fail with native's runtime message `Found negative weight <w>. This is not a supported weight for <function>`, naming `WEIGHTED_SP_DESTINATIONS` when the path value is not used, `WEIGHTED_SP_PATHS` when it is, and `ALL_WEIGHTED_SP_PATHS` for `ALL WSHORTEST`; a null weight SHALL fail the same way with `Found null weight.`, where native reads an undefined value.

#### Scenario: Unweighted kinds
- **WHEN** `SHORTEST` and `ALL SHORTEST` patterns with upper bounds 1, 2, 3 and 5 run over a cyclic graph with parallel edges, a self-loop and an unreachable node, with 1 and 3 workers
- **THEN** `ALL SHORTEST` returns exactly the reference's fewest-hop simple paths and `SHORTEST` one of them per source and destination

#### Scenario: Weighted kinds
- **WHEN** `WSHORTEST` and `ALL WSHORTEST` patterns over a `DOUBLE` and an `INT64` weight with zero-weight edges and ties run with the same bounds
- **THEN** `ALL WSHORTEST` returns exactly the reference's lowest-cost simple paths with their costs and `WSHORTEST` one of them per source and destination

#### Scenario: Predicates
- **WHEN** a shortest pattern has a node predicate that one intermediate node fails, or a relationship predicate that drops one edge
- **THEN** the results equal the reference that tests the node predicate on intermediate nodes and the relationship predicate on every edge

#### Scenario: Out of bounds
- **WHEN** a destination's shortest path has more hops than the upper bound, or no path reaches it
- **THEN** the destination returns no row

#### Scenario: Negative weight
- **WHEN** a `WSHORTEST` pattern returning only the destination, one returning the path, and an `ALL WSHORTEST` pattern reach a relationship of weight -1
- **THEN** they fail with native's message naming `WEIGHTED_SP_DESTINATIONS`, `WEIGHTED_SP_PATHS` and `ALL_WEIGHTED_SP_PATHS`
