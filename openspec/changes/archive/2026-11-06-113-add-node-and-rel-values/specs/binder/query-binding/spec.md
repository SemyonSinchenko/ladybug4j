# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`OR`, `XOR`, `NOT`, `IS NULL`, `STARTS WITH`, `ENDS WITH`, `NULL` row count); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (implicit runtime casts, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, node and relationship values inside other values); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types); `LBJ-binder-recursive-path` (path values: path and recursive relationship variables outside `length`, and comprehension projection lists). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound
- **THEN** it fails with `LBJ-binder-recursive-path`

## ADDED Requirements

### Requirement: Node and relationship value types
A node or relationship variable used as a value SHALL bind with a complete NODE or REL type in native `v0.22.1` field order: `_ID`, `_LABEL`, then properties for a node; `_SRC`, `_DST`, `_LABEL`, `_ID`, then the other properties for a relationship. Properties SHALL be every property of the bound tables, unioned by name in table order with native combined types. The result column SHALL be named by the variable or its alias.

#### Scenario: Single-label node value
- **WHEN** `MATCH (n:P) RETURN n` is prepared over a table `P(id INT64 PRIMARY KEY, name STRING, score INT32)`
- **THEN** the column `n` has type NODE with fields `_ID` INTERNAL_ID, `_LABEL` STRING, `id` INT64, `name` STRING and `score` INT32, in that order

#### Scenario: Multi-label node value
- **WHEN** `MATCH (n:Q:P) RETURN n` is prepared where `P` has the lower table ID and declares `(id, name, age)` and `Q` declares `(id, born, name)` with equal types for shared names
- **THEN** the fields are `_ID`, `_LABEL`, `id`, `name`, `age`, `born`, and rows of one table have nulls for the properties only the other table declares

#### Scenario: Relationship value
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r` is prepared over `KNOWS(FROM P TO P, since DATE, w INT64)`
- **THEN** the column `r` has type REL with fields `_SRC`, `_DST`, `_LABEL`, `_ID`, `since`, `w`, and `_SRC`/`_DST` are the internal IDs of the pattern's stored source and destination nodes, also for `(b:P)<-[r:KNOWS]-(a:P)`

#### Scenario: Value next to its properties
- **WHEN** `MATCH (n:P) RETURN n.name, n AS m` is prepared
- **THEN** it binds two columns named `n.name` and `m`, and the plan scans every property of `P` once

### Requirement: Value label field binding
The `_LABEL` field SHALL bind as native's label rewrite: a STRING literal of the table name for a single-table variable, and native `LABEL(_ID, labels)` over the variable's internal ID and a STRING list literal indexed by table ID for several tables, with the expression IDs and unique names native allocates. A relationship's label SHALL be its relationship group name. The user functions `label` and `labels` SHALL keep the unsupported-builtin diagnostic.

#### Scenario: Labels of several tables
- **WHEN** `MATCH (a:P)-[r]->(b) RETURN r` is evaluated over relationships of two groups
- **THEN** each row's `_LABEL` is the name of the group that stores it

#### Scenario: User label function
- **WHEN** `MATCH (n:P) RETURN label(n)` is prepared
- **THEN** it fails with `LBJ-function-unsupported-builtin`, as before this change

### Requirement: Value properties outside query support
A node or relationship value SHALL fail binding with `LBJ-binder-unsupported-types`, naming the variable, property and type, when any of its properties has a type outside top-level graph value admission, has the unmappable combined type `ANY`, or is declared by some bound table with a type different from the combined type, because that table's values would need a runtime cast.

#### Scenario: Unreadable property
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over the benchmark schema, whose `Person` has a `creationDate TIMESTAMP` property
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `p`, `creationDate` and TIMESTAMP, while `MATCH (p:Person) RETURN p.firstName` still binds

#### Scenario: Property needing a cast
- **WHEN** `MATCH (n:P:M) RETURN n` is prepared where `P.name` is STRING and `M.name` is INT64
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `name`, because native's combined STRING type would cast `M`'s INT64 values

### Requirement: Graph value comparison, keys and ordering
Comparisons and `COUNT` over node and relationship variables SHALL keep native's internal-ID rewrite. DISTINCT and grouping over a node or relationship value SHALL key on its internal ID, as native does, and return the value of each group. ORDER BY a value SHALL fail with native's `Cannot order by <e>. Order by NODE is not supported.` or `... REL ...`; MIN and MAX SHALL fail with native's argument mismatch.

#### Scenario: Distinct and grouped values
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b` and `MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)` are evaluated
- **THEN** each distinct `b` appears once with its complete value, and the counts equal those of `RETURN id(b), count(*)`

#### Scenario: Ordering by a value
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n` and `MATCH ()-[r:KNOWS]->() RETURN r ORDER BY r` are prepared
- **THEN** they fail with `Binder exception: Cannot order by n. Order by NODE is not supported.` and `Binder exception: Cannot order by r. Order by REL is not supported.`

#### Scenario: Ordering by a property of a returned value
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n.id DESC LIMIT 3` is evaluated
- **THEN** it returns the three complete values with the largest `id`, in that order

### Requirement: Graph values outside the declared tranche
A node or relationship value nested in another expression's value (`[n]`, `{a: n}`, a list function argument), a relationship value of an undirected pattern, and `COLLECT` SHALL fail before planning with the stable unsupported diagnostic: `LBJ-binder-unsupported-types` for the first two and `LBJ-function-unsupported-builtin` for `COLLECT`.

#### Scenario: Unsupported graph value uses
- **WHEN** `MATCH (n:P) RETURN [n]`, `MATCH (n:P) RETURN {a: n}`, `MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r` and `MATCH (n:P) RETURN collect(n)` are prepared
- **THEN** the first three fail with `LBJ-binder-unsupported-types` and the fourth with `LBJ-function-unsupported-builtin`, each before planning
