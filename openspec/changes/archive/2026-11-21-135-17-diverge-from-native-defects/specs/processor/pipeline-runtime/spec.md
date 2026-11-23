## MODIFIED Requirements

### Requirement: Recursive extend native oracle
A committed compatibility subset SHALL compare recursive queries against native `v0.22.1` on the fixture database: walk, trail and acyclic counts; bounds including 0 and an omitted upper bound; backward and undirected patterns; relationship and node predicates; two relationship tables; endpoint properties with `length`; and a limit. The acyclic entry SHALL stay native's capture; because the acyclic rule is GQL's (graph/recursive-runtime requirement "GQL path semantics at enumeration"), its count SHALL equal the count of the same walks whose `is_acyclic` is true.

#### Scenario: Oracle subset
- **WHEN** the native oracle test runs the recursive entries of the pipeline fixture manifest
- **THEN** every result except the acyclic entry equals the captured native rows as a multiset, and the acyclic count equals the count of the walks whose `is_acyclic(p)` is true, in every execution mode with 1 and 4 workers, below native's count, which equals the walk count

### Requirement: Path-property probe results
The path-property probe SHALL write, for each row, a RECURSIVE_REL value whose `_NODES` are the intermediate nodes and whose `_RELS` are the relationships, in pattern order. Element `_ID`s come from the recursive extend, `_LABEL`s from table IDs, properties from the build sides by `_ID`, and `_SRC`/`_DST` in stored direction. A missing build-side entry SHALL fail with a runtime invariant diagnostic, as native does.

#### Scenario: Backward pattern direction
- **WHEN** `MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) RETURN rels(e)` runs
- **THEN** every relationship element's `_SRC` and `_DST` are its stored source and destination, so each element equals the one `MATCH (a:P)-[e:KNOWS*2..2]->(b:P)` returns for the same walk in reverse order

#### Scenario: Several relationship tables
- **WHEN** `MATCH (a:P)-[e:LIKES|KNOWS*1..2]->(b) RETURN e` runs over a group of two relationship tables and a second group
- **THEN** each element's `_LABEL` is its group name, its properties are its own table's values, and properties of the other tables are null

#### Scenario: Values with trail and acyclic
- **WHEN** `TRAIL` and `ACYCLIC` patterns of length 1..3 return their path values over a graph with cycles
- **THEN** the returned paths equal the enumerated paths of that semantic, `is_trail` is true on every `TRAIL` row, `is_acyclic` is true on every `ACYCLIC` row, and the `ACYCLIC` rows are exactly the walks whose `is_acyclic` is true

### Requirement: Path value native oracle
A committed compatibility subset SHALL compare path-value queries against native `v0.22.1` captures on the graph-values fixture: path, recursive relationship, `nodes`, `rels`, `properties`, `is_trail` and `is_acyclic` results over one and several relationship tables, length-0 and length-1 paths, null properties, trail and acyclic, backward patterns, projection lists and quantifier filters.

#### Scenario: Path oracle subset
- **WHEN** the path-value compatibility test runs the captured queries
- **THEN** every rendered result equals the committed native capture, as a multiset where the capture's order is not total, except `path-likes-acyclic`, which returns exactly the captured rows whose `is_acyclic(p)` is true, because the acyclic rule is GQL's

## ADDED Requirements

### Requirement: Projection items sharing a unique name are computed once
A projection SHALL compute each unique name of its items once, and every item with that unique name SHALL read the one result vector, without a copy. This holds for repeated nodes, relationships, computed values, grouping keys and `DISTINCT` items.

#### Scenario: Repeated items
- **WHEN** `MATCH (a:Organisation) RETURN a AS x, a AS y`, `MATCH (p:Person) RETURN p.ID + 1 AS x, p.ID + 1 AS y`, `MATCH (p:Person) RETURN count(p.ID), count(p.ID)` and `MATCH (p:Person) RETURN p.gender AS a, p.gender AS b, count(*)` are executed in every execution mode with 1 and 4 workers
- **THEN** each returns its columns with equal values in the repeated columns, the values of the query with each item once
