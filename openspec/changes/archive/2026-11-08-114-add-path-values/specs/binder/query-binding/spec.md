# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`OR`, `XOR`, `NOT`, `IS NULL`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (implicit runtime casts, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over the benchmark schema
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `creationDate` and TIMESTAMP, because the path's node values include `Person`'s TIMESTAMP property, and never with `LBJ-binder-recursive-path`

### Requirement: Recursive comprehension predicates
The comprehension `(r, n | WHERE …)` SHALL bind with only `r` and `n` in scope. Its conjuncts SHALL be split into a relationship predicate over `r` and a node predicate over `n`. Inline properties `{k: v}` SHALL join the relationship predicate as equalities. A conjunct that uses both or neither variable MUST fail with the native message; a boolean literal conjunct is allowed.

#### Scenario: Split by variable
- **WHEN** `-[:R*1..2 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is bound
- **THEN** the relationship predicate is `r.w > 1` and the node predicate is `n.x = 2`

#### Scenario: Conjunct over both variables
- **WHEN** a comprehension `WHERE` conjunct compares `r.x` with `n.y`
- **THEN** binding fails with the native `Cannot evaluate … because it depends on both r and n.` message

#### Scenario: Outer variables are not visible
- **WHEN** a comprehension `WHERE` refers to the pattern's source variable `a`
- **THEN** binding fails with `Variable a is not in scope.`

#### Scenario: Projection lists are a path-value placeholder
- **WHEN** a comprehension has projection lists `| {r.w}, {n.x}` or `| {r.w}, {}`
- **THEN** it binds, and the relationship and intermediate node values of the recursive relationship carry only the listed properties after their base fields, as native `v0.22.1` binds them

### Requirement: Path variables bind for length
A named path SHALL bind its variable to a path over the element's nodes and relationships. `length` SHALL bind as native's rewrite: a recursive relationship gives its INT64 path length, and a path gives its fixed relationship count plus its recursive lengths.

#### Scenario: Length of a variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..3]->(b:Person) RETURN length(p), count(*)` is bound
- **THEN** `length(p)` binds to the recursive relationship's INT64 length and the column name equals the one native `v0.22.1` reports

#### Scenario: Length of a fixed path
- **WHEN** `MATCH p = (a:Person)-[:knows]->(b:Person) RETURN length(p)` is bound
- **THEN** `length(p)` binds to the INT64 literal 1

#### Scenario: Length that needs addition
- **WHEN** `length(p)` is bound for a path with one fixed and one recursive relationship
- **THEN** binding fails with `LBJ-binder-unsupported-expressions`, because integer addition is not implemented yet

#### Scenario: Length of something else
- **WHEN** `length(a.firstName)` is bound
- **THEN** binding fails with the native function-signature mismatch message captured from `v0.22.1` (`Function LENGTH did not receive correct arguments:` with actual `(STRING)` and expected `(RECURSIVE_REL)`), because native's only `LENGTH` overload takes `RECURSIVE_REL`

### Requirement: Graph values outside the declared tranche
A node or relationship value nested in another expression's value (`[n]`, `{a: n}`, a list function argument other than a graph list this tranche admits), a relationship value of an undirected pattern, and `COLLECT` SHALL fail before planning with the stable unsupported diagnostic: `LBJ-binder-unsupported-types` for the first two and `LBJ-function-unsupported-builtin` for `COLLECT`.

#### Scenario: Unsupported graph value uses
- **WHEN** `MATCH (n:P) RETURN [n]`, `MATCH (n:P) RETURN {a: n}`, `MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r` and `MATCH (n:P) RETURN collect(n)` are prepared
- **THEN** the first three fail with `LBJ-binder-unsupported-types` and the fourth with `LBJ-function-unsupported-builtin`, each before planning

## REMOVED Requirements

### Requirement: Path values are a placeholder
**Reason**: Change 114 binds path values, path functions and quantifiers. The uses that stay unsupported are listed under "Path value uses outside the declared tranche" with the stable unsupported-types diagnostic.
**Migration**: None.

## ADDED Requirements

### Requirement: Recursive relationship values
A recursive relationship variable `e` used as a value SHALL bind with a complete RECURSIVE_REL type of fields `_NODES` LIST(NODE) and `_RELS` LIST(REL). The node type SHALL be the value type of the recursive relationship's intermediate node over every node table its relationship tables connect. The relationship type SHALL be the value type of its relationship tables. `_NODES` SHALL hold the intermediate nodes only, as native does.

#### Scenario: Recursive relationship type
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e` is prepared over `KNOWS(FROM P TO P, since DATE, w INT64)`
- **THEN** the column `e` has type RECURSIVE_REL with `_NODES` LIST(NODE(`_ID`, `_LABEL`, the properties of `P`)) and `_RELS` LIST(REL(`_SRC`, `_DST`, `_LABEL`, `_ID`, `since`, `w`))

#### Scenario: Intermediate nodes only
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..1]->(b:P) RETURN nodes(e), size(rels(e))` is evaluated
- **THEN** every row has an empty `nodes(e)` and a `size(rels(e))` of 1

### Requirement: Named path values
A named path variable `p` used as a value SHALL bind with a complete RECURSIVE_REL type over every directed segment of its pattern element, fixed and recursive. Its node fields SHALL be the union by exact name, in first-seen order, of the fields of the element's node values in pattern order, and its relationship fields likewise; a segment lacking a field SHALL give null for it.

#### Scenario: Variable-length path type
- **WHEN** `MATCH p = (a:P)-[:LIKES*1..2]->(b:Q) RETURN p` is prepared where `LIKES` connects `P` to `Q` and `Q` to `P`
- **THEN** the node fields are `_ID`, `_LABEL`, the fields of `P`, then the fields of `Q` not already present, with the types native `v0.22.1` binds

#### Scenario: Fixed and multi-segment paths
- **WHEN** `MATCH p = (a:P)-[r:KNOWS]->(b:P) RETURN p` and `MATCH p = (a:P)-[:KNOWS]->(b:P)-[:LIKES*1..2]->(c) RETURN p` are prepared
- **THEN** both bind with RECURSIVE_REL types whose node and relationship fields cover every segment, and each column is named `p`

#### Scenario: Conflicting field types
- **WHEN** a path's segments declare one field name with two different types
- **THEN** binding fails with `LBJ-binder-unsupported-types` naming the path, the field and both types

### Requirement: Path functions
`nodes` and `rels` (with its alias `relationships`) SHALL bind over a RECURSIVE_REL argument with results LIST(NODE) and LIST(REL) of the path's field types. `is_trail` and `is_acyclic` SHALL bind over a RECURSIVE_REL argument with result BOOL. A non-path argument SHALL fail with the native function-signature mismatch message. Result column names SHALL equal native's.

#### Scenario: Path function types
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p), rels(p), relationships(p), is_trail(p), is_acyclic(p)` is prepared
- **THEN** the column types are LIST(NODE), LIST(REL), LIST(REL), BOOL and BOOL, with the path's node and relationship fields and native's column names

#### Scenario: Path function over a non-path
- **WHEN** `MATCH (n:P) RETURN nodes(n.tags)` is prepared
- **THEN** it fails with the native function-signature mismatch message for `NODES` naming actual `(STRING[])` and expected `(RECURSIVE_REL)`

### Requirement: Property lists of graph lists
`properties(list, key)` SHALL bind when `list` is a graph list and `key` is a STRING literal naming one of its element's fields, case-insensitively, with result LIST of that field's type. A non-literal key, an unknown field and a non-graph list SHALL fail with native's messages. The one-argument `properties(value)` SHALL fail with `LBJ-function-unsupported-builtin`.

#### Scenario: Property list
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN properties(rels(p), 'w'), properties(nodes(p), '_ID')` is prepared
- **THEN** the column types are LIST(INT64) and LIST(INTERNAL_ID)

#### Scenario: Unknown property
- **WHEN** `properties(nodes(p), 'nope')` is prepared
- **THEN** it fails with native's `Invalid property name` message captured from `v0.22.1`

### Requirement: Quantifier binding
`ALL`, `ANY`, `NONE` and `SINGLE` SHALL bind over an admitted list and a lambda whose parameter takes the list's element type, with result BOOL. The predicate SHALL be BOOL and MAY capture outer variables. A predicate that does not use its parameter SHALL fail with `LBJ-binder-unsupported-expressions`, because native `v0.22.1` evaluates that form by row-independent shortcuts.

#### Scenario: Quantifiers over scalars and paths
- **WHEN** `RETURN all(x IN [1,2] WHERE x > 0)` and `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE any(r IN rels(p) WHERE r.w > 3) RETURN b.id` are prepared
- **THEN** both bind, the first projection with type BOOL and the second as a filter over the enumerated paths

#### Scenario: Predicate without its parameter
- **WHEN** `MATCH (n:P) RETURN all(x IN n.tags WHERE n.age > 1)` is prepared
- **THEN** it fails with `LBJ-binder-unsupported-expressions` before planning

### Requirement: Graph list operations
Over a graph list, `size`, list extraction `l[i]`, list slices, `list_reverse`, `list_transform`, `list_filter`, the quantifiers and `properties` SHALL bind with native result types; extraction yields a NODE or REL value. Every other list function, list creation and STRUCT_PACK with a graph-typed operand SHALL fail with `LBJ-binder-unsupported-types`.

#### Scenario: Element of a path
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p)[1], size(rels(p)), list_filter(rels(p), r -> r.w > 3)` is prepared
- **THEN** the column types are NODE, INT64 and LIST(REL), with the path's field types

#### Scenario: Unsupported graph list operation
- **WHEN** `list_contains(nodes(p), a)` or `list_concat(rels(p), rels(p))` is prepared
- **THEN** it fails with `LBJ-binder-unsupported-types` before planning

### Requirement: Property access on graph values
Property access `x.k` on a NODE or REL expression that is not a pattern variable, such as a lambda parameter or a list element, SHALL bind as native's `STRUCT_EXTRACT` of the field `k`, case-insensitively, including base fields such as `_ID`. An unknown field SHALL fail with native's struct-field message.

#### Scenario: Lambda parameter property
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN list_transform(rels(p), r -> r.w), (nodes(p)[1])._ID` is prepared
- **THEN** the first column is LIST(INT64) and the second INTERNAL_ID

### Requirement: Path value uses outside the declared tranche
Comparison, DISTINCT, grouping, hash keys, `MIN`/`MAX` and `COUNT` over a path value, a graph list, or a node or relationship value that is not a pattern variable SHALL fail before planning with `LBJ-binder-unsupported-types`. ORDER BY a path value SHALL fail with native's `Cannot order by <e>. Order by RECURSIVE_REL is not supported.`; a path over an undirected segment SHALL fail with `LBJ-binder-unsupported-types`; `cost` SHALL keep its native message.

#### Scenario: Keys and comparisons over paths
- **WHEN** `RETURN DISTINCT p`, `RETURN p, count(*)`, `WHERE nodes(p)[1] = nodes(p)[2]` and `WHERE all(r IN rels(p) WHERE r <> t)` are prepared over a named path `p` and a relationship pattern `t`
- **THEN** each fails with `LBJ-binder-unsupported-types` before planning

#### Scenario: Ordering by a path
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p ORDER BY p` is prepared
- **THEN** it fails with `Binder exception: Cannot order by p. Order by RECURSIVE_REL is not supported.`

#### Scenario: Undirected path
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]-(b:P) RETURN p` or `MATCH (a:P)-[e:KNOWS*1..2]-(b:P) RETURN rels(e)` is prepared
- **THEN** it fails with `LBJ-binder-unsupported-types` naming the undirected pattern, while `RETURN length(p)` over the same pattern still binds
