## MODIFIED Requirements

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `STARTS WITH`, `ENDS WITH`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions of "Subquery exclusions", a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-casts` (runtime casts other than casts among the integer, 128-bit, decimal and floating types and casts among `DATE` and the timestamp types, non-constant `DATE`, non-constant STRING to a timestamp type); `LBJ-binder-unsupported-types` (node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over an in-memory schema whose `Person` has a `UUID` property `token`
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `token` and UUID, because the path's node values include `Person`'s UUID property, and never with `LBJ-binder-recursive-path`

#### Scenario: Cast outside the integer types
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST('1.5' AS DOUBLE)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')`, `RETURN CAST('1.5' AS DECIMAL(4, 1))` or `RETURN to_int128('7')` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

#### Scenario: Timestamp casts that stay unsupported
- **WHEN** `MATCH (p:Person) RETURN CAST(p.firstName AS TIMESTAMP)`, `MATCH (p:Person) RETURN timestamp(p.firstName)` or `MATCH (p:Person) RETURN CAST(p.creationDate AS STRING)` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for it. A statement with `WITH` query parts, `OPTIONAL_MATCH` clauses or subquery expressions SHALL bind.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built subquery
- **WHEN** a parsed statement whose WHERE holds a directly constructed `EXISTS` subquery expression is bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `UNWIND` or `UNION` are parsed
- **THEN** each fails in the parser with its stable unsupported-feature diagnostic and syntax code, which the parser tests pin

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `UNION` syntax code, and no bound statement is observable

### Requirement: Value label field binding
The `_LABEL` field SHALL bind as native's label rewrite: a STRING literal of the table name for a single-table variable, and native `LABEL(_ID, labels)` over the variable's internal ID and a STRING list literal indexed by table ID for several tables, with unique names of native's forms under "Expression identity and unique names". A relationship's label SHALL be its relationship group name. The user functions `label` and `labels` SHALL keep the unsupported-builtin diagnostic.

#### Scenario: Labels of several tables
- **WHEN** `MATCH (a:P)-[r]->(b) RETURN r` is evaluated over relationships of two groups
- **THEN** each row's `_LABEL` is the name of the group that stores it

#### Scenario: User label function
- **WHEN** `MATCH (n:P) RETURN label(n)` is prepared
- **THEN** it fails with `LBJ-function-unsupported-builtin`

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
- **THEN** binding succeeds with two columns named `x`

### Requirement: Recursive patterns in optional matches are excluded
A recursive relationship or a named path inside an `OPTIONAL_MATCH` clause SHALL fail while binding with `LBJ-binder-unsupported-patterns`, after the clause's children bind so that a native error inside them takes precedence. Native plans such legs correlated and returns a non-null empty path for an unmatched named path; neither is specified for Ladybug4j yet.

#### Scenario: Optional variable-length relationship
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows*1..2]->(b:Person) RETURN a.ID, b.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Optional named path
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH p = (a)-[:knows]->(b:Person) RETURN a.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive pattern in a plain match is unaffected
- **WHEN** a variable-length `MATCH` that binds on its own is followed by an `OPTIONAL MATCH` of one fixed-length relationship
- **THEN** it binds

### Requirement: Exact-type corpus entries
The binder corpus SHALL contain a schema with `DECIMAL` properties of precisions 4, 9, 18 and 38 and with `INT128` and `UINT128` properties, and natively captured entries for every exact-numeric binding behavior: literals, type names, implicit casts and common types, arithmetic result types, explicit casts and folding failures, aggregates, and typed parameters.

#### Scenario: Corpus covers the exact types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture

### Requirement: Timestamp corpus entries
The binder corpus SHALL contain a schema with properties of `DATE` and of each timestamp type, and natively captured entries for every timestamp binding behavior: type names, literal conversion with each grammar branch and offset rule, implicit casts and common types, explicit casts and folding failures, comparisons, aggregates, and typed parameters.

#### Scenario: Corpus covers the timestamp types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture
