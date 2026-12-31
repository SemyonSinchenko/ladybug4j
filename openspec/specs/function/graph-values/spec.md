# graph-values Specification

## Purpose

Defines node, relationship, recursive-relationship and path values: their complete types, assembly, label field, path functions, property lists, quantifiers, graph list operations and the uses that stay unsupported.

## Requirements

### Requirement: Node and relationship value types
A node or relationship variable used as a value SHALL bind with a complete NODE or REL type in field order `_ID`, `_LABEL`, then properties for a node, and `_SRC`, `_DST`, `_LABEL`, `_ID`, then the other properties for a relationship. Properties SHALL be every property of the bound tables, unioned by name in table order with combined types; the bound tables are those before label pruning, and a scan reads as null a property the catalog does not give a scanned table (native `INVALID_COLUMN_ID`), also when no scanned table has it. The result column SHALL be named by the variable or its alias.

#### Scenario: Single-label node value
- **WHEN** `MATCH (n:P) RETURN n` is prepared over a table `P(id INT64 PRIMARY KEY, name STRING, score INT32)`
- **THEN** the column `n` has type NODE with fields `_ID` INTERNAL_ID, `_LABEL` STRING, `id` INT64, `name` STRING and `score` INT32, in that order

#### Scenario: Multi-label node value
- **WHEN** `MATCH (n:Q:P) RETURN n` is prepared where `P` has the lower table ID and declares `(id, name, age)` and `Q` declares `(id, born, name)` with equal types for shared names
- **THEN** the fields are `_ID`, `_LABEL`, `id`, `name`, `age`, `born`, and rows of one table have nulls for the properties only the other table declares

#### Scenario: Relationship value
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r` is prepared over `KNOWS(FROM P TO P, since DATE, w INT64)`
- **THEN** the column `r` has type REL with fields `_SRC`, `_DST`, `_LABEL`, `_ID`, `since`, `w`, and `_SRC`/`_DST` are the internal IDs of the stored source and destination nodes, also for `(b:P)<-[r:KNOWS]-(a:P)`

#### Scenario: Value next to its properties
- **WHEN** `MATCH (n:P) RETURN n.name, n AS m` is prepared
- **THEN** it binds two columns named `n.name` and `m`, and the plan scans every property of `P` once

#### Scenario: Value of a node narrowed by its relationship
- **WHEN** `MATCH (a:Person)-[:LIVES_IN]->(b) RETURN b` or `RETURN label(nodes(p)[2])` over `p = (a:Person)-[:LIKES]->(b)` runs where `b` binds every node table and the relationship leaves only tables that lack some of the value's properties
- **THEN** the value keeps every field of the tables bound before pruning, a property no remaining table has reads as null, the rows match native v0.22.1, and a property the catalog gives a scanned table that its table source lacks still fails with `LBJ-processor-scan-node-table` (`LBJ-processor-scan-rel-table` for a relationship)

#### Scenario: Timestamp and interval properties are readable
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over a `Person` with a `creationDate TIMESTAMP` property, and `MATCH (n:T) RETURN n` over a table with an `INTERVAL` property
- **THEN** both bind, with the `TIMESTAMP` and `INTERVAL` fields

### Requirement: Value label field
The `_LABEL` field SHALL bind as the label rewrite: a STRING literal of the table name for a single-table variable, and `LABEL(_ID, labels)` over the internal ID and a STRING list literal indexed by table ID for several tables, with unique names under binder/query-binding "Expression identity and unique names". A relationship's label SHALL be its relationship group name. A table ID outside the list SHALL fail with an invariant diagnostic and publish no row.

#### Scenario: Label by table ID
- **WHEN** LABEL is evaluated over internal IDs of tables 0 and 2 with the constant `['A', '', 'C']`
- **THEN** it returns `A` and `C`, the same in the row reference evaluator and every tier

#### Scenario: Labels of several relationship groups
- **WHEN** `MATCH (a:P)-[r]->(b) RETURN r` is evaluated over relationships of two groups
- **THEN** each row's `_LABEL` is the name of the group that stores it

#### Scenario: User label function
- **WHEN** `MATCH (n:P) RETURN label(n)` is prepared
- **THEN** it fails with `LBJ-function-unsupported-builtin`, as does `labels`

### Requirement: Graph value assembly
A node or relationship value SHALL be assembled from `_ID`, label, properties and endpoint IDs through the shared struct-pack definition, null exactly where `_ID` is null, flat and unflat children following expression/scalar-engine "Flat and unflat inputs". A path SHALL be assembled in pattern order from node values, each recursive `_NODES` between its endpoints, and relationship values or `_RELS`, fields matched by name (null if absent); without relationships it holds only its first node. `_SRC` and `_DST` SHALL be the relationship's stored endpoints whatever direction the pattern writes, as native's are: an undirected relationship's extend SHALL write a `_DIRECTION` flag that is true where it read the edge against the pattern's direction (native `DirectionInfo::needFlip`), carried with the relationship's properties through projections, joins and `WITH`, and the value SHALL swap the endpoints where it is true; each hop of an undirected recursive pattern SHALL be oriented by the relationship's stored source node, read once per relationship in a direction its tables store.

#### Scenario: Value of a node with null properties
- **WHEN** node values are assembled for rows whose `name` property is null and whose table lacks the `age` property
- **THEN** each value is valid, its `name` and `age` fields are null, and its other fields equal the scanned properties

#### Scenario: Relationship value from a flat source
- **WHEN** relationship values are assembled after an extension whose bound node ID is flat and whose neighbor IDs and properties are unflat
- **THEN** each row's `_SRC` is the broadcast bound ID and every other field is that row's value, under all, indexed and bitmask selections

#### Scenario: Null internal ID
- **WHEN** a value is assembled over an `_ID` child with a null row
- **THEN** that row's value is null

#### Scenario: Path of a variable-length segment
- **WHEN** `p = (a)-[e*1..3]->(b)` is assembled for a row whose `e` has intermediate nodes `[n1]` and relationships `[r1, r2]`, and `p = (a)-[e*0..2]->(b)` for its length-0 row
- **THEN** the first `_NODES` is `[a, n1, b]` and `_RELS` `[r1, r2]`, each element with the path's field order, and the second `_NODES` is `[a]` with empty `_RELS`

#### Scenario: Undirected relationship and path values
- **WHEN** `MATCH p = (a:Person {id: 2})-[r:KNOWS]-(b:Person)`, the same pattern written from `b`, `-[r]-` over several relationship tables, `-[r:KNOWS*1..2]-` and `-[r:KNOWS* SHORTEST 1..3]-` from both ends read `_SRC`, `_DST` and properties of `rels(p)` or `rels(r)`, `r IS NULL` under `OPTIONAL MATCH`, and `r` carried through `WITH`, in the interpreted and the eager generated backends
- **THEN** every value equals native `v0.22.1`'s: the stored source and destination of each edge, whichever endpoint is bound and whichever scan read it

#### Scenario: Missing fields
- **WHEN** a path over node tables `P` and `Q` is assembled and `name` is declared only by `P`
- **THEN** every `Q` element of `_NODES` has a null `name` field, and every other field equals the segment's value

### Requirement: Graph value comparison, keys and ordering
Comparisons and `COUNT` over node and relationship pattern variables SHALL use their internal IDs. DISTINCT and grouping over a node or relationship value SHALL key on its internal ID and return the value of each group. ORDER BY a node, relationship or path value SHALL fail with a binder error naming the expression and its type; MIN and MAX SHALL fail with the argument-mismatch binder error.

#### Scenario: Distinct and grouped values
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b` and `MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)` are evaluated
- **THEN** each distinct `b` appears once with its complete value, and the counts equal those of `RETURN id(b), count(*)`

#### Scenario: Ordering by a value
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n`, `MATCH ()-[r:KNOWS]->() RETURN r ORDER BY r` and `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p ORDER BY p` are prepared
- **THEN** they fail with binder errors naming `n` and `NODE`, `r` and `REL`, and `p` and `RECURSIVE_REL`

#### Scenario: Ordering by a property of a returned value
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n.id DESC LIMIT 3` is evaluated
- **THEN** it returns the three complete values with the largest `id`, in that order

### Requirement: Path value types
A recursive relationship `e` used as a value SHALL bind as RECURSIVE_REL with `_NODES` LIST(NODE) of its intermediate nodes only and `_RELS` LIST(REL) of its relationship tables' value type. A named path `p` SHALL bind as RECURSIVE_REL over every directed segment, its node and relationship fields the union by exact name, in first-seen order, of the segments' value fields; a segment lacking a field gives null. Conflicting field types SHALL fail with `LBJ-binder-unsupported-types`. A named path SHALL be null when a segment is missing: a null node or relationship, a relationship whose internal ID is null (a null-extended optional leg), or a null recursive relationship; its `length` is then null too. Native `v0.22.1` returns a partial path, and the pattern's length for a fixed one, instead (recorded in `upstream-defects.md`).

#### Scenario: Recursive relationship type
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e` is prepared over `KNOWS(FROM P TO P, since DATE, w INT64)`
- **THEN** the column `e` has type RECURSIVE_REL with `_NODES` LIST(NODE(`_ID`, `_LABEL`, the properties of `P`)) and `_RELS` LIST(REL(`_SRC`, `_DST`, `_LABEL`, `_ID`, `since`, `w`))

#### Scenario: Intermediate nodes only
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..1]->(b:P) RETURN nodes(e), size(rels(e))` is evaluated
- **THEN** every row has an empty `nodes(e)` and a `size(rels(e))` of 1

#### Scenario: Variable-length path type
- **WHEN** `MATCH p = (a:P)-[:LIKES*1..2]->(b:Q) RETURN p` is prepared where `LIKES` connects `P` to `Q` and `Q` to `P`
- **THEN** the node fields are `_ID`, `_LABEL`, the fields of `P`, then the fields of `Q` not already present

#### Scenario: Fixed and multi-segment paths
- **WHEN** `MATCH p = (a:P)-[r:KNOWS]->(b:P) RETURN p` and `MATCH p = (a:P)-[:KNOWS]->(b:P)-[:LIKES*1..2]->(c) RETURN p` are prepared
- **THEN** both bind with RECURSIVE_REL types whose fields cover every segment, and each column is named `p`

#### Scenario: Unmatched optional paths
- **WHEN** `MATCH (a:P) OPTIONAL MATCH p = (a)-[:K*1..2]->(b:P)` and the same with `-[:K]->` return `length(p)`, `p IS NULL` and `size(nodes(p))`, and `OPTIONAL MATCH p = (s)-[:K* SHORTEST 1..3]->(d) RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END` runs where no path exists, in every tier with 1 and 4 workers
- **THEN** a row whose leg matches nothing has a null path, null length and null size, and the CASE returns -1

#### Scenario: Conflicting field types
- **WHEN** a path's segments declare one field name with two different types
- **THEN** binding fails with `LBJ-binder-unsupported-types` naming the path, the field and both types

### Requirement: Path functions
`nodes` and `rels` (alias `relationships`) SHALL bind over a RECURSIVE_REL with results LIST(NODE) and LIST(REL) and return `_NODES` and `_RELS`; `is_trail` (no relationship `_ID` repeats) and `is_acyclic` (no node `_ID` repeats) SHALL return BOOL. `length` SHALL bind as a rewrite: a recursive relationship's INT64 length, or a path's fixed relationship count plus its recursive lengths via `INT64` `+`. A null path gives null; a non-path argument fails with the argument-mismatch binder error.

#### Scenario: Path function types
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p), rels(p), relationships(p), is_trail(p), is_acyclic(p)` is prepared
- **THEN** the column types are LIST(NODE), LIST(REL), LIST(REL), BOOL and BOOL, with the path's fields and native's column names

#### Scenario: Trail and acyclic checks
- **WHEN** `is_trail` and `is_acyclic` are evaluated over walks `0 → 1 → 0` and `0 → 1 → 2`
- **THEN** the first walk gives true and false, the second true and true

#### Scenario: Null path
- **WHEN** `nodes`, `rels`, `is_trail` and `is_acyclic` are evaluated over a null path row
- **THEN** each result row is null

#### Scenario: Path length
- **WHEN** `length(p)` is bound for `MATCH p = (a:Person)-[:knows*1..3]->(b:Person)`, for a single fixed relationship, and for paths with one fixed and one recursive, and with two recursive relationships
- **THEN** the first binds to the recursive relationship's INT64 length, the second to the INT64 literal 1, and the others to `+` expressions over the fixed count and the recursive lengths, with the column names the binder corpus records

#### Scenario: Path function over a non-path
- **WHEN** `MATCH (n:P) RETURN nodes(n.tags)` and `length(a.firstName)` are prepared
- **THEN** they fail with the argument-mismatch binder error naming actual `(STRING[])` and `(STRING)` and expected `(RECURSIVE_REL)`

### Requirement: Property lists of graph lists
`properties(list, key)` SHALL bind when `list` is a graph list and `key` a STRING literal naming one of its element's fields, case-insensitively, with result LIST of that field's type, returning per list the named field of every element in order, null where the field is null. A null list gives null, an empty list an empty list. A non-literal key, unknown field or non-graph list SHALL fail. The one-argument `properties(value)` follows binder/query-binding "One-argument properties".

#### Scenario: Property list types
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN properties(rels(p), 'w'), properties(nodes(p), '_ID')` is prepared
- **THEN** the column types are LIST(INT64) and LIST(INTERNAL_ID)

#### Scenario: Weights of a path
- **WHEN** `properties(rels(p), 'w')` is evaluated over a path whose relationships have `w` values 5, null and 7
- **THEN** the result is `[5, NULL, 7]`

#### Scenario: Unknown property
- **WHEN** `properties(nodes(p), 'nope')` is prepared
- **THEN** it fails with a binder error naming the invalid property `nope`

### Requirement: Quantifiers
`ALL`, `ANY`, `NONE` and `SINGLE` SHALL bind over an admitted list and a BOOL lambda over its element type, which MAY capture outer variables, with a BOOL result. They SHALL be three-valued over the predicates' values, beyond native `v0.22.1` (upstream #1769), which counts a null predicate as false: `ALL` is false when a predicate is false, else null when one is null, else true; `ANY` is true when a predicate is true, else null when one is null, else false; `NONE` is false when a predicate is true, else null when one is null, else true; `SINGLE` is false when two predicates are true, else null when one is null, else true exactly when one is true. A null list gives null. A predicate not using its parameter SHALL fail with `LBJ-binder-unsupported-expressions`.

#### Scenario: Quantifiers over scalars and paths
- **WHEN** `RETURN all(x IN [1,2] WHERE x > 0)` and `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE any(r IN rels(p) WHERE r.w > 3) RETURN b.id` are prepared
- **THEN** both bind, the first projection with type BOOL and the second as a filter over the enumerated paths

#### Scenario: Null elements and predicates
- **WHEN** `all(x IN [1, NULL] WHERE x > 0)`, `any(x IN [NULL] WHERE x > 0)`, `none(x IN [NULL] WHERE x > 0)` and `single(x IN [1, 2, NULL] WHERE x > 1)` are evaluated
- **THEN** the results are all null

#### Scenario: Predicates that decide despite a null
- **WHEN** `none(x IN [NULL, 0] WHERE x = 1)`, `all(x IN [0, NULL] WHERE x > 0)`, `any(x IN [NULL, 1] WHERE x > 0)`, `single(x IN [2, 3, NULL] WHERE x > 1)` and `any(x IN [NULL, 0] WHERE x = 1)` are evaluated
- **THEN** the results are null, false, true, false and null

#### Scenario: Empty and null lists
- **WHEN** each quantifier is evaluated over `[]` and over a null list
- **THEN** `ALL` and `NONE` give true, `ANY` and `SINGLE` false over `[]`, and each gives null over the null list

#### Scenario: Quantifier over long lists
- **WHEN** selected parents carry lists spanning several child batches and captured thresholds
- **THEN** each parent's result uses its own elements and threshold, and every tier agrees with the row reference evaluator

#### Scenario: Predicate without its parameter
- **WHEN** `MATCH (n:P) RETURN all(x IN n.tags WHERE n.age > 1)` is prepared
- **THEN** it fails with `LBJ-binder-unsupported-expressions` before planning

### Requirement: Graph list operations
Over a graph list, `size`, extraction `l[i]` (yielding a NODE or REL value), slices, `list_reverse`, `list_transform`, `list_filter`, the quantifiers and `properties` SHALL bind with native result types and copy whole element values through the shared nested definitions. Property access `x.k` on a NODE or REL that is not a pattern variable SHALL bind as `STRUCT_EXTRACT` of field `k`, case-insensitively, base fields included; an unknown field fails with a binder error naming it.

#### Scenario: Element of a path
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p)[1], size(rels(p)), list_filter(rels(p), r -> r.w > 3)` is prepared
- **THEN** the column types are NODE, INT64 and LIST(REL), with the path's field types

#### Scenario: Lambda parameter property
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN list_transform(rels(p), r -> r.w), (nodes(p)[1])._ID` is prepared and evaluated
- **THEN** the first column is LIST(INT64), each value that element's `w` field or null, and the second is INTERNAL_ID

### Requirement: Graph value uses outside query support
These SHALL fail before planning with `LBJ-binder-unsupported-types`: a graph value with a property outside graph value admission, typed `ANY`, or needing a per-table cast; a graph value nested in another value (`[n]`, `{a: n}`, a non-graph-list argument); list functions over graph lists other than membership (`x IN list`, `list_contains`) of a node or relationship of the list's element type; comparison, DISTINCT, keys, `MIN`/`MAX`, `COUNT` over a path, graph list or non-pattern graph value. `COLLECT` over a node or relationship SHALL bind as a list of that graph type, and membership of a node or relationship in such a list SHALL bind as `LIST_CONTAINS(PROPERTIES(list, '_ID'), ID(x))`, keeping the column name `LIST_CONTAINS(list,x)` of the written call.

#### Scenario: Unreadable property
- **WHEN** `MATCH (p:Person) RETURN p` and `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` are prepared over an in-memory schema whose `Person` has a `token POINTER` property
- **THEN** both fail with `LBJ-binder-unsupported-types` naming `token` and POINTER (the first also `p`), never with `LBJ-binder-recursive-path`, while `MATCH (p:Person) RETURN p.firstName` still binds

#### Scenario: Property needing a cast
- **WHEN** `MATCH (n:P:M) RETURN n` is prepared where `P.name` is STRING and `M.name` is INT64
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `name`

#### Scenario: Nested graph values
- **WHEN** `MATCH (n:P) RETURN [n]` and `MATCH (n:P) RETURN {a: n}` are prepared, and `MATCH (n:P) RETURN collect(n)`
- **THEN** the first two fail with `LBJ-binder-unsupported-types` before planning, and the third binds as a list of the node type

#### Scenario: Unsupported graph list operation
- **WHEN** `list_concat(rels(p), rels(p))` is prepared, and `list_contains(nodes(p), a)` and `MATCH (m:P) WITH collect(m) AS ns MATCH (x:P) WHERE x IN ns RETURN x.id`
- **THEN** the first fails with `LBJ-binder-unsupported-types` before planning, the others bind as `BOOL` and the last returns every `x` whose internal ID is in `ns`

#### Scenario: Keys and comparisons over paths
- **WHEN** `RETURN DISTINCT p`, `RETURN p, count(*)`, `WHERE nodes(p)[1] = nodes(p)[2]` and `WHERE all(r IN rels(p) WHERE r <> t)` are prepared over a named path `p` and a relationship pattern `t`
- **THEN** each fails with `LBJ-binder-unsupported-types` before planning

#### Scenario: Undirected path
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]-(b:P) RETURN p`, `MATCH (a:P)-[e:KNOWS*1..2]-(b:P) RETURN rels(e)` and `MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r` are prepared
- **THEN** they bind as `RECURSIVE_REL`, a list and `REL`, `RETURN length(p)` over the same pattern binds, and `cost` over it keeps its binder error
