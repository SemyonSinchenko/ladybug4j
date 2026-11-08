# Spec Delta

## ADDED Requirements

### Requirement: WITH query parts bind in native order
Each `WITH` query part SHALL bind as native `bindQueryPart` does: its reading clauses, merged as in a single-part query, then its projection body through the shared projection-body routine with the `WITH` clause kind, then its `WHERE` as the part's projection-body predicate. The final part SHALL bind its reading clauses and `RETURN` over the scope the last `WITH` leaves.

#### Scenario: Bound parts
- **WHEN** `MATCH (a:Person) WITH a, a.firstName AS name WHERE name = 'Jan' MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** the single query has two parts; the first holds one match clause, the projection `a, a.firstName AS name` and the predicate `name = 'Jan'`; the second holds one match clause and the return projection

#### Scenario: Matches merge only inside a part
- **WHEN** a query has two `MATCH` clauses before its `WITH` and one after it
- **THEN** the first part holds one merged match clause and the second part holds its own

### Requirement: WITH scope
After a `WITH`, the scope SHALL hold exactly the projected names in projection order, each resolving to the projected expression. A projected node or relationship variable SHALL remain that node or relationship, under its alias when renamed. The `WITH … WHERE` SHALL be bound after the scope is reset. An `ORDER BY` of the `WITH` SHALL follow the native `ORDER BY` scoping of the projection-body routine.

#### Scenario: Variable dropped by WITH
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a RETURN b.ID` is bound
- **THEN** binding fails with `Variable b is not in scope.` and the span of `b`

#### Scenario: WHERE sees only projected names
- **WHEN** `MATCH (a:Person) WITH a.firstName AS name WHERE a.ID = 1 RETURN name` is bound
- **THEN** binding fails with `Variable a is not in scope.` and the span of `a` in the WHERE

#### Scenario: Renamed node stays a node
- **WHEN** `MATCH (a:Person) WITH a AS k MATCH (k)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** the second part's pattern reuses the first part's node, and its internal ID is the correlation key

#### Scenario: Carried non-node in a pattern
- **WHEN** `MATCH (a:Person) WITH a.ID AS a MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** binding fails with `Cannot bind a as node pattern.`, the native message recorded in the binder corpus

#### Scenario: Order by a dropped variable without aggregation
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY a.firstName LIMIT 3 RETURN id` is bound
- **THEN** binding succeeds and the order key is `a.firstName`, as native resolves it before the scope reset

### Requirement: WITH projection checks
A `WITH` SHALL apply the native `bindWithClause` checks in native order, each with its exact `v0.22.1` message: every item has an alias, where a bare variable is its own alias; the column names are unique; then the projection-body routine's own checks; then `ORDER BY` needs `SKIP` or `LIMIT`. A star with an empty scope MUST fail with the native star message.

#### Scenario: Unaliased expression
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1` or `MATCH (a:Person) WITH a, COUNT(*) RETURN a` is bound
- **THEN** binding fails with `Binder exception: Expression in WITH must be aliased (use AS).` and the span of the first unaliased item

#### Scenario: Duplicate names
- **WHEN** `MATCH (a:Person) WITH a.ID AS x, a.firstName AS x RETURN x` or `MATCH (a:Person) WITH *, a RETURN a` is bound
- **THEN** binding fails with `Binder exception: Multiple result columns with the same name x are not supported.` (respectively `a`) and the span of the second item with that name

#### Scenario: Order by without skip or limit
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY id RETURN id` is bound
- **THEN** binding fails with `Binder exception: In WITH clause, ORDER BY must be followed by SKIP or LIMIT.` and the span of the `ORDER BY` clause

#### Scenario: Body errors come first
- **WHEN** a `WITH` both nests an aggregate and orders without `SKIP` or `LIMIT`
- **THEN** binding fails with the nested-aggregation message

#### Scenario: Star over an empty scope
- **WHEN** `WITH * RETURN 1` or `RETURN *` is bound
- **THEN** binding fails with `Binder exception: RETURN or WITH * is not allowed when there are no variables in scope.` and the span of `*`

#### Scenario: RETURN keeps duplicate names
- **WHEN** `MATCH (a:Person) RETURN a.ID AS x, a.firstName AS x` is bound
- **THEN** binding succeeds with two columns named `x`, as before this change

### Requirement: Star projection
A star item SHALL expand, at its position, to every expression in the current scope in scope insertion order, each under its scope name, as native `bindProjectionList` does. It SHALL behave the same in `RETURN` and `WITH`, and the expanded items then follow every other projection rule.

#### Scenario: Return star
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) RETURN *` is bound
- **THEN** the columns are `a` and `b`, as NODE values, in that order

#### Scenario: Star after WITH
- **WHEN** `MATCH (a:Person) WITH a.ID AS id, a.firstName AS name RETURN *` is bound
- **THEN** the columns are `id:INT64` and `name:STRING`

### Requirement: Aggregation and DISTINCT in WITH
Aggregates, implicit grouping with internal-ID extension of node and relationship keys, and `DISTINCT` in a `WITH` SHALL bind as in `RETURN`. In a later clause, an expression that is a projected aggregate SHALL resolve to that projected column. An aggregate in the `WITH … WHERE` that is not a projected aggregate MUST fail with the native message recorded in the binder corpus, or with `LBJ-binder-unsupported-expressions` where native accepts it.

#### Scenario: Grouped count carried
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is bound
- **THEN** the first part groups by `a` and `a._ID`, its predicate compares the projected `COUNT_STAR()`, and the result columns are `a.ID:INT64, c:INT64`

#### Scenario: Projected aggregate in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` is bound
- **THEN** the predicate's operand is the projected aggregate, and no second aggregate is bound

#### Scenario: Aggregate over a dropped variable in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` is bound
- **THEN** binding fails with `Binder exception: Variable b is not in scope.` and the span of `b` in the WHERE, because the WHERE binds after the scope reset

#### Scenario: Aggregate not projected in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c WHERE COUNT(a) > 1 RETURN a.ID` is bound
- **THEN** binding fails with `Cannot evaluate expression with type AGGREGATE_FUNCTION.`, the message native raises while executing

#### Scenario: Fresh aggregate in a later projection
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(*) AS c RETURN a.ID, c, COUNT(b)` is bound
- **THEN** the final part binds a new aggregate `COUNT(b)` grouped by `a.ID` and `c`, as native gives it a fresh unique name

### Requirement: Carried graph variables are rewritten
After binding, each non-final part's projected node SHALL be replaced by its internal ID plus the node's properties used in any later part, and each projected relationship by its source and destination internal IDs, its own internal ID, and its used properties, as native `WithClauseProjectionRewriter` does. Constant items SHALL then be removed from a part without `ORDER BY` or aggregates.

#### Scenario: Carried node value
- **WHEN** `MATCH (a:Person) WITH a RETURN a` is bound
- **THEN** the first part projects `a._ID` and every property the node value of `a` reads, and the final part returns the NODE value `a`

#### Scenario: Only used properties
- **WHEN** `MATCH (a:Person) WITH a RETURN a.ID` is bound
- **THEN** the first part projects exactly `a._ID` and `a.ID`

#### Scenario: Constant item removed
- **WHEN** `MATCH (a:Person) WITH a, 1 AS one RETURN a.ID, one` is bound
- **THEN** the first part projects no item for `one`, and the final part returns the constant `1` as column `one`

### Requirement: Carried paths are excluded
A recursive relationship or named path variable projected by a non-final `WITH`, directly or through `*`, MUST fail while binding with `LBJ-binder-unsupported-expressions` naming the variable, before any plan exists. A path function result projected under an alias SHALL follow the ordinary value rules.

#### Scenario: Carried recursive relationship
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) WITH e RETURN e` is bound
- **THEN** binding fails with `LBJ-binder-unsupported-expressions` naming `e`

#### Scenario: Carried path length
- **WHEN** `MATCH p = (a:Person)-[:knows*1..2]->(b:Person) WITH length(p) AS l RETURN l` is bound
- **THEN** binding succeeds with column `l:INT64`

## MODIFIED Requirements

### Requirement: Multi-part bound statement shape
A bound regular query SHALL be an ordered list of normalized single queries. Each one SHALL be an ordered list of normalized query parts, and each part SHALL hold its reading clauses, its projection body, and an optional projection-body predicate, as native `NormalizedQueryPart` does. A query without `WITH` and `UNION` SHALL bind to one single query with one part and no projection-body predicate. A query with `k` `WITH` clauses SHALL bind to one single query with `k + 1` parts, the last closed by `RETURN`.

#### Scenario: Single-part shape is unchanged
- **WHEN** any of the 30 benchmark queries is bound
- **THEN** the bound statement has one single query with one part, no projection-body predicate, and the binding golden is unchanged

#### Scenario: Parts per WITH
- **WHEN** a query with two `WITH` clauses, the second with a `WHERE`, is bound
- **THEN** it has three parts, only the second carries a projection-body predicate, and the statement result lists the `RETURN` columns

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for it. A statement with `WITH` query parts SHALL bind.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `UNWIND`, `OPTIONAL MATCH`, `UNION`, or an `EXISTS` subquery are parsed
- **THEN** each fails in the parser with the same diagnostic and syntax code as before this change

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `UNION` syntax code, and no bound statement is observable

### Requirement: Variable scope
Variables SHALL resolve through a case-insensitive scope with native insertion rules. An unbound variable MUST fail with `Variable <name> is not in scope.`; scope contents after `RETURN` or `WITH` with aggregation or `DISTINCT` SHALL follow native `ORDER BY` scoping, and after a `WITH` the scope SHALL hold only its projected names.

#### Scenario: Unknown variable
- **WHEN** `MATCH (p:Person) RETURN q.ID` is bound
- **THEN** binding fails with `Variable q is not in scope.` and the span of `q`

#### Scenario: Case-insensitive variable
- **WHEN** a variable is declared as `p` and referenced as `P`
- **THEN** both resolve to the same expression

#### Scenario: Case-insensitive carried alias
- **WHEN** `MATCH (p:Person) WITH p.ID AS Id RETURN ID` is bound
- **THEN** `ID` resolves to the projected `p.ID`
