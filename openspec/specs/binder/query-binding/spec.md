# query-binding Specification

## Purpose

Turns parsed Cypher statements into fully typed, catalog-resolved bound statements with scoping, naming, function resolution, null and effect metadata, aggregate analysis and diagnostics, so logical planning never sees a parser node or an unresolved name. Function typing lives in the `function/*` capabilities.

## Requirements

### Requirement: Binding entry point and bound statement
The binder SHALL bind one parsed `QUERY` statement against one immutable catalog snapshot and one function registry and return an immutable bound statement or throw, never exposing a partial one. Binding MUST NOT mutate its inputs, access storage or allocate native memory; repeated or concurrent runs SHALL agree. A bound statement SHALL hold only bound expressions, catalog identities, logical types and immutable constants; a `String` MAY appear only as a diagnostic or column name.

#### Scenario: Supported query binds
- **WHEN** a supported query is parsed and bound against a catalog snapshot
- **THEN** binding returns a bound statement and the snapshot, registry and parsed statement are unchanged

#### Scenario: Failure returns nothing
- **WHEN** binding fails at any point
- **THEN** an exception is thrown and no partially bound statement is observable

#### Scenario: Deterministic result
- **WHEN** the same statement is bound repeatedly or concurrently against the same snapshot
- **THEN** every result is structurally equal, including expression unique names and column names

#### Scenario: Structural audit
- **WHEN** the bound graph of each statement of the binding goldens is walked reflectively
- **THEN** no parser AST type and no string-typed executable constant is reachable

### Requirement: Dependency versions
A bound statement SHALL record the catalog snapshot identity and the function registry version it was bound against. Checking it against a different snapshot or registry version MUST fail deterministically with a stable diagnostic before anything executes; catalog mutation and rebinding remain explicit placeholders.

#### Scenario: Same snapshot
- **WHEN** a bound statement is checked against the snapshot it was bound with
- **THEN** the check passes

#### Scenario: Changed catalog
- **WHEN** a bound statement is checked against a snapshot with a different identity
- **THEN** the check fails with a stable diagnostic and nothing executes

### Requirement: Query logical types
The binder SHALL type expressions with logical types and nullability. `DATE` SHALL be signed 32-bit days since 1970-01-01; timestamps a signed 64-bit count since 1970-01-01 00:00:00 UTC in the type's unit; `INTERVAL` signed 32-bit months, signed 32-bit days and signed 64-bit microseconds. A `SERIAL` property SHALL bind as `SERIAL` (physical `INT64`); a `DECIMAL` property with its precision and scale.

#### Scenario: Scalar property types
- **WHEN** properties declared `DATE`, `INT8`, `UINT16`, `UINT64`, `SERIAL`, `FLOAT`, `DOUBLE` and `INTERVAL` are returned
- **THEN** the result columns have those logical types, `DATE` with an `INT32` physical type, the integers and floats with physical types of the same width, `SERIAL` with `INT64`, and the interval column is nullable

#### Scenario: Exact numeric and timestamp property types
- **WHEN** properties declared `DECIMAL(4, 1)`, `DECIMAL(18, 3)`, `DECIMAL(38, 10)`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are returned
- **THEN** the result columns have those logical types, with the physical types `INT16`, `INT64`, `INT128`, `INT128` and `UINT128` for the exact numerics and `INT64` for each timestamp

#### Scenario: Timestamp comparison and wide literals
- **WHEN** a `TIMESTAMP` property is compared with a `TIMESTAMP` value, and a `UINT128` literal is used in an expression
- **THEN** the comparison binds the `TIMESTAMP` overload with no cast, and the literal binds as a `UINT128` constant, the expression binding or failing as overload and common-type rules decide

### Requirement: Immutable typed constants
String literals SHALL be encoded once into immutable UTF-8 constants with their precomputed string hash, interned by one binding-scoped pool and referenced through typed slots. Integer literals bind to `INT64`, else `INT128`, else `UINT128`; decimal and exponent literals to `DOUBLE`. A literal never takes a narrower, unsigned, `FLOAT` or `DECIMAL` type from context; a constant cast folds to a constant of the target type. Literal unique names use `_<id>_<value>` with the native value text.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal, and the same literal occurs twice
- **THEN** the bound constant holds the exact UTF-8 bytes and the native string hash, both occurrences reference one pooled constant, and no executable node holds a `String`

#### Scenario: Precomputed hash matches native
- **WHEN** constants are created for ASCII, multibyte and empty literals, each encoded repeatedly
- **THEN** each literal yields one immutable constant object with identical bytes and length, whose precomputed hash equals the native oracle hash of the same bytes

#### Scenario: Wide integer literals
- **WHEN** `RETURN 9223372036854775808`, `RETURN -170141183460469231731687303715884105728`, `RETURN 170141183460469231731687303715884105728` and `RETURN 340282366920938463463374607431768211455` are bound
- **THEN** the first two are `INT128` and the last two `UINT128` constants holding the exact values, with the column names the binder corpus records and unique names of the `_<id>_<value>` form

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, with the column names the binder corpus records

#### Scenario: Folded cast constants
- **WHEN** `RETURN CAST(200 AS UINT8) AS u, CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i, CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e, CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t` is bound
- **THEN** the items are constants `UINT8` 200, `FLOAT` 1.5, `INT8` 2, `DECIMAL(5, 2)` scaled 138 (half away from zero), `DECIMAL(4, 1)` scaled -70 and `TIMESTAMP_MS` 1577923200000, named by their aliases

#### Scenario: Folded interval constant
- **WHEN** `RETURN interval('1 day') AS a, CAST('2 hours' AS INTERVAL) AS b` is bound
- **THEN** both columns are typed `INTERVAL` constants holding (0, 1, 0) and (0, 0, 7200000000), and no row is evaluated to produce them

### Requirement: Node and relationship pattern binding
Labels and types SHALL resolve case-insensitively to table identities, sorted by table ID; no label binds every node table, several bind their union, and no type binds every relationship table. A relationship SHALL record source and destination by arrow direction (`<-` makes the right node the source). An unknown name or a table of the wrong kind MUST fail with a binder error naming it, with its span. Undirected patterns MUST be rejected unless the storage-direction rule permits them. A bound node SHALL publish its internal ID with one table info per table it binds, in table order: the tables its labels name, narrowed by label pruning. Its properties SHALL carry only the infos of those tables (the property set stays the one of its creation, as native's), and every property reference in the statement (predicates, projections, later clauses) SHALL carry the same infos as the node's property: a node first written without labels and labelled at a later mention is estimated and read as one labelled at its first mention, and a node that label pruning narrows is estimated, counted and read over the tables it binds, not over every table its labels name. A node pruned to no table keeps the infos of its creation. Native keeps a node's creation-time property infos and its binder-time rewrites (such as counting a primary key as the internal ID) through label pruning; Ladybug4j diverges only in these infos.

#### Scenario: Labelled node
- **WHEN** `MATCH (p:person) RETURN p.ID` is bound against a catalog with a `Person` node table
- **THEN** `p` resolves to the `Person` node table identity

#### Scenario: Unknown label or type
- **WHEN** a node pattern names a label absent from the catalog, and a relationship pattern a type absent from it
- **THEN** each fails with a binder error naming the missing table and carrying the label's or type's span

#### Scenario: Relationship table used as node label
- **WHEN** a node pattern names a relationship table
- **THEN** binding fails with a binder error naming the table as not usable as a node pattern label

#### Scenario: Direction normalization
- **WHEN** `(p:Person)<-[:postHasCreator]-(post:Post)` is bound
- **THEN** the relationship records `post` as source and `p` as destination of `postHasCreator`

#### Scenario: A later label narrows the node's ID and properties
- **WHEN** `MATCH (a), (a:Person) WHERE a.ID = 1 RETURN a.ID` and `MATCH (a), (b:Person)-[:knows]->(a:Person) WHERE a.ID = 1 RETURN a.ID` are bound
- **THEN** in each query graph `a` binds `Person`, its internal ID has one info, for `Person`, and each of its properties has only `Person`'s info; the first query's returned `a.ID` has one info

#### Scenario: Pattern order does not change the plan
- **WHEN** each benchmark query with comma-separated patterns in its first `MATCH` is optimized with those patterns reversed, with the statistics of a seeded graph
- **THEN** it returns the original's rows, and its join encoding equals the original's except for the queries a committed list names as still order-sensitive; a listed query whose encodings agree fails the test

#### Scenario: Label pruning narrows the node's ID and every read of its properties
- **WHEN** `MATCH (l:Place)<-[:personIsLocatedIn]-(p:Person)<-[:postHasCreator]-(post) WHERE post.content CONTAINS 'x' RETURN post.creationDate` is bound
- **THEN** `post` binds `Post`, its internal ID has one info, for `Post`, and the predicate's `post.content` and the returned `post.creationDate` each have only `Post`'s info

#### Scenario: A node pruned to no table keeps its infos
- **WHEN** `MATCH (a:Tag)-[:knows]->(b) RETURN b.ID` is bound
- **THEN** `a` binds no table and its internal ID keeps its one `Tag` info

### Requirement: Named path variables
A path name SHALL bind a new variable: a name already in scope, from an earlier clause, a `WITH`, or an earlier pattern of the same clause, MUST fail with the binder error `Variable <name> already exists.` with the pattern's span, as openCypher's VariableAlreadyBound; native `v0.22.1` silently keeps the earlier binding. A named path of one node SHALL be a path with no relationships, so every path function accepts it.

#### Scenario: A path name already bound
- **WHEN** `MATCH p = (a:Person)-[:knows]->(b:Person) MATCH p = (b)-[:knows]->(c:Person) RETURN p`, `WITH 123 AS p MATCH p = (a:Person) RETURN p`, `MATCH (p:Person) MATCH p = (a:Person) RETURN a` and `MATCH p = (a:Person), p = (b:Person) RETURN p` are bound
- **THEN** each fails with `Binder exception: Variable p already exists.`

#### Scenario: A path of one node
- **WHEN** `MATCH p = (a:Person) WITH p LIMIT 1 RETURN length(p), size(rels(p)), size(nodes(p)), is_trail(p), is_acyclic(p)` runs
- **THEN** it returns 0, 0, 1, true, true

### Requirement: Shared variables and query graphs
A node variable reused across pattern parts SHALL bind to the same node expression, label rules on reuse following the native binder; anonymous patterns get fresh `_<id>_` names. Reusing a relationship variable, or a non-node variable as a node, MUST fail with a binder error naming the variable. Parts SHALL merge into connected query graphs in pattern order, deduplicated by unique name, each node and relationship exposing its `INTERNAL_ID` property.

#### Scenario: Shared node across parts
- **WHEN** a variable `creator` occurs in two pattern parts of one `MATCH`
- **THEN** both occurrences reference one node expression with one unique name

#### Scenario: Anonymous nodes
- **WHEN** `(:Tag)` and `(:Tagclass {name: 'x'})` are bound in one pattern
- **THEN** each anonymous node gets a distinct unique name of the `_<id>_` form

#### Scenario: Reused relationship variable
- **WHEN** a relationship variable occurs in two relationship patterns
- **THEN** binding fails with a binder error naming the reused variable

#### Scenario: Connected and disconnected parts
- **WHEN** two pattern parts sharing `p`, each with one relationship, are bound, and then two parts that share no variable
- **THEN** the first collection holds one connected query graph with three nodes and two relationships, and the second two query graphs in pattern order

### Requirement: Property binding and inline maps
Property access on a pattern variable SHALL resolve case-insensitively against every table bound to it, giving the catalog spelling, per-table property identities and logical type. A property missing from all tables MUST fail with a binder error naming property and variable; one missing from some tables reads null there. Inline map values SHALL bind against the property type (forced cast for nodes, implicit for relationships) and become `EQUALS` predicates under "Match normalization". An inline map SHALL belong to the clause that writes it: a later clause naming the same variable without a map, after a `WITH` that carries it, MUST NOT apply it again (native fails such a query with "Cannot evaluate expression with type VARIABLE"; `upstream-defects.md`). A subquery in the writing clause's `WHERE` that names the variable MUST NOT remove the map from that clause; it applies the map too, as native does. A map the subquery writes on an outer variable belongs to the subquery and MUST NOT reach the enclosing clause.

#### Scenario: Catalog spelling
- **WHEN** `RETURN p.firstname` binds against `Person.firstName`
- **THEN** the property expression carries the catalog spelling `firstName` and type `STRING`

#### Scenario: Unknown property
- **WHEN** a query accesses a property no bound table defines
- **THEN** binding fails with a binder error naming the property and the variable

#### Scenario: Inline map becomes predicate
- **WHEN** `(post:Post {ID: 962077547172})` is bound, and then a pattern with an inline map and a `WHERE`
- **THEN** the match predicate contains `EQUALS(post.ID, 962077547172)` typed `BOOLEAN` with an `INT64` constant, and the second is the `AND` of the inline equality, as left operand, and the `WHERE`

#### Scenario: Inline map stays in its clause
- **WHEN** `UNWIND [20, 30] AS v MATCH (a:A {flag: v}) WITH a MATCH (a)-[:S]->(b) RETURN a.id, b.id` runs, `v` out of scope after the `WITH`
- **THEN** it binds, the second match carries no equality on `a.flag`, and the rows are each `S` edge from an `a` whose flag is 20 or 30

#### Scenario: Inline map survives a subquery in its clause
- **WHEN** over `A` 1..4 (flags 20, 30, 20, 40), `E` 1->2, 2->3, 3->4 and `S` 1->2, 3->4, `MATCH (a:A {id: 1})-[:E*1..2]->(c:A) WHERE NOT EXISTS { MATCH (a)-[:S]->(c) } RETURN c.id`, `MATCH (a:A {flag: 20}) WHERE COUNT { MATCH (a)-[:S]->(b) } = 0 RETURN a.id` and `MATCH (a:A) WHERE NOT EXISTS { MATCH (a {flag: 20})-[:S]->(b) } RETURN a.id` run
- **THEN** they return 3, no row, and 2 and 4; the first clause's bound predicate is the `AND` of `EQUALS(a.id, 1)`, as left operand, and the `NOT`

### Requirement: Variable scope
Variables SHALL resolve through a case-insensitive scope in insertion order. An unbound variable MUST fail with a binder error naming it, with its span. The binder SHALL save and restore scopes: a restored scope holds exactly the saved variables in order, and variables added after the save MUST NOT resolve. Scoping after `RETURN` or `WITH` follows "Projection, ordering, and limit" and "WITH scope".

#### Scenario: Unknown variable
- **WHEN** `MATCH (p:Person) RETURN q.ID` is bound
- **THEN** binding fails with a binder error naming `q` as not in scope, with the span of `q`

#### Scenario: Case-insensitive variable
- **WHEN** a variable is declared as `p` and referenced as `P`, and `MATCH (p:Person) WITH p.ID AS Id RETURN ID` is bound
- **THEN** `P` resolves to `p`, and `ID` resolves to the projected `p.ID`

#### Scenario: Restore drops later variables
- **WHEN** the scope holds `p`, is saved, `q` is added, and the saved scope is restored
- **THEN** `p` resolves to the same expression as before and `q` fails as not in scope

#### Scenario: Saved scope is independent
- **WHEN** a scope is saved and the live scope is then cleared and refilled
- **THEN** restoring the saved scope yields its original variables and order

### Requirement: Match normalization
Consecutive `MATCH` clauses SHALL merge into one only when every reading clause of the query part is a plain `MATCH`; a part with an `OPTIONAL_MATCH` or an `UNWIND` keeps every reading clause separate with its own predicate. Merging never crosses a part. The match predicate SHALL AND, in order, internal-ID equalities of rewritten self-loops, one `EQUALS` per inline property, then `WHERE`, each new predicate as the left operand. Duplicate `RETURN` column names SHALL be allowed.

#### Scenario: Merged matches
- **WHEN** `MATCH (p:Person)-[:studyAt]->(o:Organisation), (p)-[:hasInterest]->(t:Tag) WHERE o.name = "Indian_Institute_of_Science" RETURN t.name, COUNT(*) AS tag_count ORDER BY tag_count DESC LIMIT 1` is bound
- **THEN** the columns are `t.name:STRING, tag_count:INT64`

#### Scenario: Optional clause blocks merging in its part
- **WHEN** `MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the final part holds three reading clauses, neither `MATCH` merged with the other

#### Scenario: Merging in another part is unaffected
- **WHEN** `MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) WITH b OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the first part holds one merged `MATCH`, and the final part holds the one `OPTIONAL_MATCH`

### Requirement: Post-binding rewrites
After binding, label pruning by relationship connectivity (a pattern left with no tables plans to an empty result) and `ANY`-to-`STRING` resolution of projected untyped `NULL` SHALL run. Label pruning SHALL skip `OPTIONAL_MATCH` clauses. It SHALL repeat native's pass (each node keeps the tables its relationships connect to, then each relationship keeps the groups connecting its endpoints' tables) until nothing changes, where native runs it once. It SHALL narrow the endpoints of a recursive relationship whose lower bound is at least 1 to the tables its groups start or end at (both for an undirected one) and leave those of a lower bound of 0 and the recursive relationship's own groups unchanged; native skips recursive relationships. Rows are unchanged: no row binds a table that none of the remaining groups reaches. Every node and relationship reference reachable from the bound statement MUST carry the final pattern state.

#### Scenario: Final pattern state
- **WHEN** a bound regression statement is audited
- **THEN** every reference reflects variable reuse, the self-loop rewrite and label pruning

#### Scenario: Optional clause keeps its labels
- **WHEN** an `OPTIONAL MATCH` pattern names a node label set that label pruning would narrow in a `MATCH`
- **THEN** the optional clause's nodes keep every bound table

#### Scenario: Pruning repeats until nothing changes
- **WHEN** `MATCH (a:Person)-[r]->(x) RETURN count(*)` is bound over the benchmark catalog
- **THEN** `x` binds exactly `Person`, `Tag`, `Comment`, `Post`, `Organisation` and `Place`, the destinations of the relationship groups that start at `Person`

#### Scenario: A walk of at least one step prunes its endpoints
- **WHEN** `MATCH (a:Person)-[:knows*1..3]-(f) RETURN f.ID`, `MATCH (a:Person)-[:knows*0..3]-(f) RETURN f.ID` and `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows*1..3]-(f) RETURN f.ID` are bound
- **THEN** the first `f` binds `Person` only, and the others' `f` every node table

#### Scenario: A pruned node plans as the labelled one
- **WHEN** `MATCH (l:Place)<-[:personIsLocatedIn]-(p:Person)<-[:postHasCreator]-(post) WHERE l.name = 'Mumbai' AND post.content CONTAINS 'Copernicus' RETURN count(*)` and `MATCH (p:Person {ID: 933})-[:knows*1..3]-(f) WHERE f.firstName = 'John' RETURN f.lastName` are optimized with fixed statistics, and again with `post:Post` and `f:Person`
- **THEN** each plan equals the plan of its labelled form

### Requirement: Nullability rules
Nullability SHALL never change typing. Properties and null literals are nullable; pattern internal IDs, non-null literals, null tests, `COUNT`, `COUNT_STAR` and subqueries are not; comparisons, `CONTAINS`, `TO_DATE`, Boolean operators and arithmetic are nullable when an input is; a `CASE` when any THEN or the ELSE is nullable or the ELSE is missing. A node or relationship first bound by an `OPTIONAL_MATCH`, its value and its internal ID SHALL be nullable in every later clause and part.

#### Scenario: Count is non-null
- **WHEN** `MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)` is bound
- **THEN** the columns are `liked:BOOL, COUNT_STAR():INT64` and `COUNT_STAR()` is non-nullable

#### Scenario: Optional variables are nullable
- **WHEN** `MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b` is bound
- **THEN** the column types are unchanged, the internal ID and value of `a` are non-nullable, and those of `b` are nullable

#### Scenario: Subqueries are non-null
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN EXISTS { MATCH (b)-[:knows]->(c:Person) }, COUNT { MATCH (b)-[:knows]->(c:Person) }` is bound
- **THEN** both columns are non-nullable, although `b` is nullable

#### Scenario: Null tests and CASE
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL, CASE WHEN p.ID > 1 THEN 1 ELSE 0 END, CASE WHEN p.ID > 1 THEN 1 END` is bound
- **THEN** the first two columns are non-nullable and the third is nullable

### Requirement: Aggregate and grouping analysis
Projection binding SHALL identify aggregates, `DISTINCT` aggregate inputs and grouping keys: when aggregates are present every non-aggregate item is a grouping key, extended by the internal IDs of grouped nodes and relationships. A node or relationship `COUNT` argument SHALL count its internal ID, as SHALL a `COUNT` (with or without `DISTINCT`) of a single-table node's primary-key property, keeping its column name. A node that label pruning narrows to one table SHALL get the same argument after pruning (with the `COUNT` overload matched again for it), keeping the aggregate's unique name, which projections and later parts reference, and its column name; native decides before pruning and keeps the key. Nested aggregates MUST fail with a binder error.

#### Scenario: Implicit grouping key
- **WHEN** `RETURN COUNT(DISTINCT p.ID) AS num_e, o.name` is bound
- **THEN** `COUNT(DISTINCT p.ID)` is the only aggregate and `o.name` is the only grouping key

#### Scenario: COUNT star
- **WHEN** `RETURN t.name, COUNT(*) AS tag_count` is bound
- **THEN** `COUNT(*)` binds to `COUNT_STAR` returning `INT64` with `t.name` as grouping key

#### Scenario: Nested aggregate
- **WHEN** a query binds `COUNT(COUNT(p.ID))`
- **THEN** binding fails with a binder error naming the nested aggregation

#### Scenario: Primary-key count counts the internal ID
- **WHEN** a query binds `COUNT(p.ID)` or `COUNT(DISTINCT p.ID)` where `ID` is the primary key of the single table of `p`
- **THEN** the argument is `p`'s internal ID, its unique name the structural form over the internal ID's unique name, the column is still named `COUNT(p.ID)` or `COUNT(DISTINCT p.ID)`, and the plan scans no `p.ID` column for it

#### Scenario: Non-key count is unchanged
- **WHEN** a query binds `COUNT(p.firstName)`, or `COUNT(n.ID)` for an unlabeled `n` over several tables that label pruning does not narrow to one
- **THEN** the aggregate's argument is the property

#### Scenario: A pruned node's primary-key count counts the internal ID
- **WHEN** `MATCH (p:Person)-[:knows]->(f) RETURN count(DISTINCT f.ID)` is bound, and `MATCH (p:Person)-[:knows]->(f) WHERE p.firstName = 'John' RETURN count(f.ID), count(DISTINCT f.ID)` is optimized with fixed statistics, and again with `f:Person`
- **THEN** the aggregate's argument is `f`'s internal ID under the `DISTINCT` `COUNT` overload for `INTERNAL_ID`, its unique name stays `COUNT(DISTINCT _2_f.ID)` and its column `COUNT(DISTINCT f.ID)`; the plan equals the labelled form's up to the aggregates' unique names and reads no `f.ID` column

### Requirement: Aggregates outside a projection
An aggregate in a `WHERE` or inline map MUST fail at binding with a binder error. An expression resolving to an aggregate an earlier part projected (its alias, or in `WITH … WHERE` an expression equal to it) is a carried column. Any other aggregate in a later clause gets a fresh unique name and fails with a binder error naming it, or with `LBJ-binder-unsupported-expressions` where native accepts it. `WITH` aggregates and `DISTINCT` bind as in `RETURN`.

#### Scenario: Aggregate in WHERE
- **WHEN** `MATCH (p:Person) WHERE COUNT(p.ID) > 0 RETURN p.ID` is bound
- **THEN** binding fails with a binder error

#### Scenario: Carried aggregate in a later clause
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) WHERE c > 1 RETURN b.ID`, `MATCH (a:Person) WITH a, COUNT(*) AS c RETURN a.ID ORDER BY c`, `... WITH a, c + 1 AS d RETURN a.ID ORDER BY d` and `... WITH a, c WHERE c > 1 RETURN a.ID` are bound
- **THEN** each binds, reading the projected aggregate column of the earlier part

#### Scenario: Aggregate written again later
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) WHERE COUNT(*) > 1 RETURN b.ID` and `MATCH (a:Person) RETURN a.ID ORDER BY COUNT(*)` are bound
- **THEN** each fails with a binder error naming the aggregate that cannot be evaluated

#### Scenario: Grouped count carried
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is bound
- **THEN** the first part groups by `a` and `a._ID`, its predicate compares the projected `COUNT_STAR()`, and the columns are `a.ID:INT64, c:INT64`

#### Scenario: Projected aggregate in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` is bound
- **THEN** the predicate's operand is the projected aggregate, and no second aggregate is bound

#### Scenario: Aggregates in WHERE that are not projected
- **WHEN** `... WITH a, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` and `... WITH a, COUNT(b) AS c WHERE COUNT(a) > 1 RETURN a.ID` are bound over `MATCH (a:Person)-[:knows]->(b:Person)`
- **THEN** the first fails with a binder error naming `b` as not in scope, with the span of `b`, and the second with a binder error naming the aggregate that cannot be evaluated

#### Scenario: Fresh aggregate in a later projection
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(*) AS c RETURN a.ID, c, COUNT(b)` is bound
- **THEN** the final part binds a new aggregate `COUNT(b)` grouped by `a.ID` and `c`

### Requirement: Projection, ordering, and limit
One projection-body routine, taking the clause kind, SHALL bind items, `DISTINCT`, grouping and aggregates, `ORDER BY` with direction, and `SKIP`/`LIMIT` for `RETURN` and `WITH`. As openCypher resolves them, an order key SHALL first match a projection item: a bare name equal to an item's alias (the last such item) or an expression whose text equals an item's text binds as that item. Any other name in an order key SHALL resolve to the projection's aliases before the variables they hide, with or without aggregation or `DISTINCT`; native `v0.22.1` resolves it in the scope before the projection, where the first binding wins. After an aggregation or `DISTINCT`, a property of a projected node or relationship SHALL bind as `STRUCT_EXTRACT` over the projected value, as native's does. `SKIP`/`LIMIT` SHALL be an `INT64` literal or a parameter read at binding; anything else, a negative value, or a parameter not evaluable as a row count MUST fail with a binder error naming the clause and value.

#### Scenario: Order by alias
- **WHEN** `RETURN t.name, COUNT(*) AS tag_count ORDER BY tag_count DESC LIMIT 1` is bound
- **THEN** the order key is the `COUNT_STAR` aggregate, descending, and the limit is 1

#### Scenario: Distinct projection
- **WHEN** `RETURN DISTINCT p.firstName, p.lastName LIMIT 10` is bound
- **THEN** the projection is distinct over two keys with limit 10

#### Scenario: Order by out of scope after aggregation
- **WHEN** a query returns only an aggregate and orders by a non-projected variable property
- **THEN** binding fails with a binder error naming the variable as not in scope

#### Scenario: Order by the expression text of an aliased item
- **WHEN** a query binds `RETURN DISTINCT a.name AS n ORDER BY a.name`
- **THEN** binding succeeds, the order key is the projected item `n`, and the result equals the one the binder fixture records

#### Scenario: An alias hides the variable it renames
- **WHEN** `UNWIND [3, 1, 2] AS x RETURN -x AS x ORDER BY x`, `UNWIND [3, 1, 2] AS x WITH -x AS x ORDER BY x LIMIT 1 RETURN x` and `UNWIND [3, 1, 2] AS x RETURN x AS y, -x AS x ORDER BY x` run
- **THEN** they return -3, -2, -1; -3; and [3, -3], [2, -2], [1, -1], where native `v0.22.1` sorts by the hidden `x`

#### Scenario: Order by a projection item's text
- **WHEN** `UNWIND [1, 1, 2] AS c RETURN c + 1 AS k, count(*) AS c ORDER BY c + 1` and `UNWIND [3, 1, 2] AS x RETURN DISTINCT -x AS x ORDER BY -x` run
- **THEN** they return [2, 2], [3, 1] and -3, -2, -1: each order key is the projection item with its text

#### Scenario: Order by a property of a grouped node or relationship
- **WHEN** `MATCH (a:Person)-[:KNOWS]->(m:Person) WITH m, count(*) AS c ORDER BY c, m.id DESC LIMIT 3 RETURN m.id, c`, the same with `WITH DISTINCT m ORDER BY m.name`, and `WITH a, e, count(*) AS c ORDER BY e.since DESC` over a relationship `e` run
- **THEN** each returns native `v0.22.1`'s rows in native's order; `ORDER BY m.nope` fails with `Invalid struct field name: nope.`, `ORDER BY m._ID` with native's `Order by INTERNAL_ID is not supported.` error, and a property of a variable that only a projected property keeps (`RETURN count(*), m.id ORDER BY m.nope`) with `Variable m is not in scope.`

#### Scenario: Parameter limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n` is bound with `n` = 3 as `INT64`, and then with `n` = -1, as a `STRING`, or as an untyped null
- **THEN** the limit is 3, and each other value fails with a binder error

### Requirement: Native column names and result schema
The bound statement result SHALL list output columns in projection order with the alias when present, otherwise the native rendering of the bound expression (`var.Property` in catalog spelling, `NAME(args)` for functions, `COUNT_STAR()` for `COUNT(*)`), plus each column's logical type and nullability. The rendering SHALL name the expression as the query wrote it: a property read through a `WITH` alias renders the alias, in the spelling the query used for the variable, and a null test of a named path or recursive relationship renders the tested variable, although it reads a part ("Path values read in parts"). Native `v0.22.1` renders the original variable and the part.

#### Scenario: Unaliased property columns
- **WHEN** `RETURN p.firstName, p.lastName` is bound
- **THEN** the columns are `p.firstName` and `p.lastName`, both `STRING`

#### Scenario: Aliased aggregate comparison column
- **WHEN** `RETURN COUNT(c) > 0 AS has_reply_comment` is bound
- **THEN** the single column is `has_reply_comment` of type `BOOLEAN`

#### Scenario: A property through an alias
- **WHEN** `MATCH (a:Person) WITH a AS m RETURN m.ID` and `MATCH (a:Person) WITH a AS m, a RETURN m.ID, a.ID` are executed
- **THEN** the columns are `m.ID`, and `m.ID, a.ID`, where native `v0.22.1` names them after `a`

#### Scenario: Null tests of a path and a recursive relationship
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH p = (a)-[r:knows*1..2]->(b:Person) RETURN p IS NULL, r IS NULL` is executed
- **THEN** the columns are `IS_NULL(p)` and `IS_NULL(r)`

#### Scenario: Unaliased count star
- **WHEN** `MATCH (p:Person) RETURN COUNT(*)` is bound
- **THEN** the column name is `COUNT_STAR()` of type `INT64`

### Requirement: Star items and aliases
A star item SHALL expand, at its position, to every expression in the current scope in insertion order, each under its scope name, identically in `RETURN` and `WITH`, then follow every other projection rule. Each projection item SHALL keep its own alias: items projecting one expression object share its unique name but not its alias, and the scope after a `WITH` resolves each alias to that object.

#### Scenario: Return star
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) RETURN *` and `MATCH (a:Person) WITH a.ID AS id, a.firstName AS name RETURN *` are bound
- **THEN** the first columns are `a` and `b`, as NODE values, in that order, and the second `id:INT64` and `name:STRING`

#### Scenario: Two aliases of one node
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j` is bound
- **THEN** the columns are `k, j` with one unique name

#### Scenario: Aliases in later clauses
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j RETURN k, j, k.name, j.name ORDER BY k.name` is executed in every execution mode with 1 and 4 workers
- **THEN** the columns are `k, j, k.name, j.name`, and each row holds one organisation in all four columns

### Requirement: Source-located binder errors
A binding failure (a binder error) SHALL raise a `BinderException` (client code `LBJ-client-binder`) with the offending construct's span and its category (binder, catalog, conversion, runtime or overflow), its message naming the facts the requirement lists, such as the offending variable, table, property, value or type, in Ladybug4j's own wording. Otherwise-valid features outside the supported subset MUST fail with `UnsupportedFeatureException` naming a stable feature, never a binder error.

#### Scenario: Rejections agree with the oracle
- **WHEN** each binder-error entry of the oracle corpus is bound
- **THEN** binding fails with a binder error whose span points at the offending construct and whose message names the entry's offending name, value or type

#### Scenario: Unsupported is not a binder error
- **WHEN** a natively valid query uses an unsupported operator or type operation
- **THEN** an `UnsupportedFeatureException` with a stable feature identity is thrown

### Requirement: Unsupported binder categories
An unsupported construct SHALL bind its children first (their errors take precedence), then fail with a stable category: `LBJ-binder-unsupported-expressions`, `LBJ-binder-unsupported-casts` (runtime casts other than those of function/numeric, function/temporal and "BLOB, UUID and JSON binding"), `LBJ-binder-unsupported-types` (see function/nested and function/graph-values) or `LBJ-binder-unsupported-patterns`. The scenarios below and the function capabilities name the current constructs.

#### Scenario: Unsupported expressions
- **WHEN** a `NULL` row count, a subquery in an `OPTIONAL_MATCH` WHERE, a lambda or quantifier body, or an `ORDER BY` key that is not a projected column, is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions` naming the construct, while ordering by the alias of a projected subquery, `WITH length(p) AS l`, `XOR`, a quantifier whose predicate does not use its variable (evaluated per element, as any predicate; native evaluates it from its first row only), and a recursive relationship or named path projected by a non-final `WITH` (directly or through `*`) bind

#### Scenario: Unsupported casts
- **WHEN** `MATCH (p:Person) RETURN list_to_string(',', [p.ID])`, `MATCH (p:Person) RETURN array_contains(array_value(p.ID, 1), 1)` or `MATCH (p:Person) RETURN {a: NULL} = {a: p.ID}` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, while `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID`, `RETURN CAST('1' AS INT8)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')` and `RETURN CAST('1.5' AS DECIMAL(4, 1))` bind as function/numeric "Casts between STRING and the scalar types" says

#### Scenario: Unsupported patterns
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID`, a partitioned table, or an attached-database relationship type is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`, while a variable-length `MATCH` followed by an `OPTIONAL MATCH` of one fixed relationship, and a recursive relationship or named path inside a subquery or an `OPTIONAL MATCH`, bind

### Requirement: Multi-part statements and WITH parts
A bound regular query SHALL be an ordered list of single queries, each an ordered list of query parts holding reading clauses, a projection body and an optional body predicate; `k` `WITH` clauses give `k + 1` parts, the last closed by `RETURN`. Each `WITH` part SHALL bind its reading clauses (merged as in a single-part query), its body with the `WITH` kind, then its `WHERE` as the body predicate; the final part binds over the scope the last `WITH` leaves.

#### Scenario: Single-part shape
- **WHEN** a query without `WITH` and `UNION` is bound
- **THEN** the bound statement has one single query with one part and no projection-body predicate

#### Scenario: Parts per WITH
- **WHEN** a query with two `WITH` clauses, the second with a `WHERE`, is bound
- **THEN** it has three parts, only the second carries a projection-body predicate, and the statement result lists the `RETURN` columns

#### Scenario: Bound parts
- **WHEN** `MATCH (a:Person) WITH a, a.firstName AS name WHERE name = 'Jan' MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** the single query has two parts; the first holds one match clause, the projection `a, a.firstName AS name` and the predicate `name = 'Jan'`; the second holds one match clause and the return projection

#### Scenario: Matches merge only inside a part
- **WHEN** a query has two `MATCH` clauses before its `WITH` and one after it
- **THEN** the first part holds one merged match clause and the second part holds its own

### Requirement: Bind-time constant folding
Constant expressions SHALL fold at bind time through the scalar functions, the folded literal getting a fresh unique name and keeping the original rendering as alias. Before folding the binder SHALL simplify `AND`, `OR` and `NOT` with non-null Boolean literal operands, `CASE` alternatives with literal WHENs, `x+0`, `0+x`, `x-0`, `x*1`, `1*x`, `x/1` when the result type equals the survivor's, and `e IS NULL OR e IS NOT NULL` (either order) to `true` with the `OR`'s rendering as alias when `e` is a property, node, relationship or variable; a dropped operand is not evaluated. A folding error SHALL fail binding in its category; a folding error inside an operand of an `AND`, `OR` or `CASE` SHALL fail binding only when the simplification keeps that operand (beyond native `v0.22.1`, which raises it).

#### Scenario: Folded columns
- **WHEN** `RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL` is bound
- **THEN** the columns are `found:BOOL, LESS_THAN(1,2):BOOL, :BOOL`

#### Scenario: OR and NOT simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID > 1 OR true, false OR p.ID > 1, NOT NOT p.ID > 1, NOT true` is bound
- **THEN** each column has the expression, type and name the binder corpus records

#### Scenario: Arithmetic identity
- **WHEN** `MATCH (p:Person) RETURN p.ID + 0, p.ID * 1, p.ID * 0` is bound
- **THEN** the first two bind to the property `p.ID` with the original renderings as aliases, and the third stays a multiplication

#### Scenario: Folding error
- **WHEN** `RETURN 1 / 0` and `RETURN 9223372036854775807 + 1` are bound
- **THEN** binding fails with a runtime divide-by-zero error and with an overflow error naming the operands and `INT64`

#### Scenario: A dropped operand raises nothing
- **WHEN** `RETURN true OR 1 / 0 > 0, false AND 1 % 0 = 1, CASE WHEN true OR 1 / 0 > 0 THEN 1 ELSE 2 END, CASE WHEN true THEN 1 ELSE 1 / 0 END` is bound, and `RETURN false OR 1 / 0 > 0`, `RETURN NULL OR 1 / 0 > 0`, `RETURN CASE WHEN false THEN 1 ELSE 1 / 0 END` and `MATCH (p:Person) RETURN p.ID > 0 OR 1 / 0 > 0` are bound
- **THEN** the first binds to the literals `true`, `false`, `1` and `1`, and each of the others fails with the divide-by-zero error

#### Scenario: A null test or its complement is true
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL OR p.ID IS NOT NULL, p IS NOT NULL OR p IS NULL, p.ID IS NULL OR p.firstName IS NOT NULL, (p.ID + 1) IS NULL OR (p.ID + 1) IS NOT NULL` is bound
- **THEN** the first two items are the literal `true`, the first named `OR(IS_NULL(p.ID),IS_NOT_NULL(p.ID))`, and the last two stay `OR` expressions

### Requirement: Simplification keeps the clause's aggregates
A simplification SHALL NOT drop an aggregate of the clause: when the simplified form of a `CASE`, `AND` or `OR` contains no aggregate while the original does, the binder SHALL keep the original. Aggregates that reach the clause as scope expressions of an earlier clause do not count and simplify normally.

#### Scenario: Simplification keeps an aggregate
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN true THEN 0 ELSE count(*) END AS v, CASE WHEN false THEN count(*) ELSE 1 END AS w` and `MATCH (p:Person) RETURN false AND count(*) > 0 AS a, true OR count(*) > 0 AS b` are executed in every execution mode with 1 and 4 workers
- **THEN** each returns one row, `0, 1` and `false, true`, also when a filter leaves no input

#### Scenario: Grouped simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID % 2 AS g, CASE WHEN true THEN 1 ELSE count(*) END AS v` is executed
- **THEN** `g` is a grouping key and the result has one row per value of `g`

#### Scenario: Scope aggregates simplify
- **WHEN** `MATCH (p:Person) WITH count(*) AS c RETURN CASE WHEN true THEN 0 ELSE c END AS v, false AND c > 0 AS a` is bound
- **THEN** the items are the literals 0 and false

### Requirement: The id function
`id(x)` SHALL bind its arguments, match the overloads `(NODE)`, `(REL)` and `(STRUCT)` by cast-cost matching, then rewrite: a node or relationship pattern becomes its internal ID (`INTERNAL_ID`, never null, column named by its rendering); any other argument becomes `STRUCT_EXTRACT(x, "_ID")`. A mismatch SHALL fail with a binder error naming `ID`, the actual argument types and the expected overload signatures.

#### Scenario: Node identities compared
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE id(a) <> id(b) RETURN count(*)` runs over the `csr-deletes-db` fixture
- **THEN** it returns `34`, the same as `WHERE a <> b`, and with `id(a) = id(b)` it returns `12`

#### Scenario: id binds to the pattern's internal ID
- **WHEN** `MATCH (a:Person) RETURN id(a)` and `MATCH (a:Person)-[r:knows]->(b:Person) RETURN id(r)` are bound
- **THEN** each projection is the internal ID, typed `INTERNAL_ID` and not nullable, with the column name and type ID the binder corpus records

#### Scenario: Non-pattern argument follows STRUCT_EXTRACT
- **WHEN** `RETURN id({_ID: 7})` and `RETURN id({a: 1})` are bound
- **THEN** the first returns `7`, and the second fails with a binder error naming the missing struct field `_ID`

#### Scenario: Argument mismatch
- **WHEN** `MATCH (a:Person) RETURN id(1)` and `MATCH (a:Person) RETURN id(a, a)` are bound
- **THEN** both fail with the argument-mismatch binder error, the first naming `(INT64)` as actual and `(NODE)`, `(REL)`, `(STRUCT)` as expected

### Requirement: The label functions
`label(x)` and its alias `labels(x)` SHALL be native's rewrite over `(NODE)`, `(REL)` or `(STRUCT)`, with native's argument-mismatch message otherwise. A null literal SHALL stay null; a node or relationship pattern (not recursive) SHALL bind as its `_LABEL` expression, built from the tables it bound when it was created, before label pruning, as native's is: a string literal for one table, named by the label, else `LABEL(_ID, [labels by table ID])`, named by that call; any other node, relationship or struct value SHALL bind as `STRUCT_EXTRACT(x, '_LABEL')`.

#### Scenario: Patterns of one and several tables
- **WHEN** `MATCH (p:Person) RETURN label(p), labels(p)` and `MATCH (a:Person)-[e]->(m) RETURN label(e), label(m)` run over a catalog of node tables `Person`, `City` and `Tag`
- **THEN** the first returns `Person` in columns named `Person`, and the second each relationship's and node's table name, `label(m)` in a column named `LABEL(m._ID,[Person,City,Tag])`, as native `v0.22.1` names it even where label pruning leaves `m` one table

#### Scenario: Values, null and mismatches
- **WHEN** `label(nodes(p)[2])`, `label(NULL)` and `label(1)` are bound
- **THEN** the first reads `STRUCT_EXTRACT(LIST_EXTRACT(NODES(p),2),_LABEL)`, the second is null in a column named by the empty string, and the third fails with `Function LABEL did not receive correct arguments` listing `(NODE)`, `(REL)` and `(STRUCT)`

### Requirement: Recursive relationship binding
A recursive relationship SHALL bind its tables as a non-recursive one does, its node tables being the union of their source and destination tables, under the same storage-direction rules. No keyword SHALL bind walk, `TRAIL` and `ACYCLIC` those semantics, whatever the settings. An empty upper bound means the maximum depth 30; lower bound 0 is allowed. Inverted bounds, an upper bound above 30, or a bound that is not an unsigned 32-bit integer MUST fail with a binder error naming the relationship.

#### Scenario: Two relationship tables
- **WHEN** `MATCH (c:Comment)-[:replyOfComment|replyOfPost*1..3]->(m) RETURN count(*)` is bound
- **THEN** the recursive relationship holds both tables, and its node tables are `Comment` and `Post`

#### Scenario: Undirected over a single-direction table
- **WHEN** an undirected variable-length pattern matches a table stored in one direction only
- **THEN** binding fails with a binder error naming the storage direction

#### Scenario: Keyword semantics
- **WHEN** the same pattern is bound without a keyword, with `TRAIL` and with `ACYCLIC`
- **THEN** the bound semantics are walk, trail and acyclic

#### Scenario: Default upper bound
- **WHEN** `MATCH (a:Person)-[:knows*]->(b:Person) RETURN count(*)` and `MATCH (a:Person)-[:knows*2..]->(b:Person) RETURN count(*)` are bound
- **THEN** their bounds are 1..30 and 2..30

#### Scenario: Invalid bounds
- **WHEN** `-[e:knows*3..2]->`, `-[e:knows*1..31]->`, an anonymous relationship with inverted bounds and a bound that overflows 32 bits are bound
- **THEN** each fails with a binder error, the first two naming `e` and, respectively, the lower bound above the upper and the maximum `30`

### Requirement: Recursive comprehension predicates
The comprehension `(r, n | WHERE …)` SHALL bind with only `r` and `n` in scope, splitting its conjuncts into a relationship predicate over `r` and a node predicate over `n`; inline properties `{k: v}` join the relationship predicate as equalities. A conjunct using both or neither variable MUST fail with a binder error naming the conjunct and both variables; a Boolean literal conjunct is allowed. A conjunct MAY hold a list lambda over `r` or `n`, and a null test of `r` or `n` itself SHALL test the step's internal ID, which a recursive step always binds. Projection lists restrict the values' properties.

#### Scenario: Split by variable
- **WHEN** `-[:R*1..2 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is bound
- **THEN** the relationship predicate is `r.w > 1` and the node predicate is `n.x = 2`

#### Scenario: Lambdas and null tests in the step predicate
- **WHEN** `-[e:E*1..2 (r, n | WHERE any(x IN [20] WHERE x = n.flag))]->` and `-[e:E*1..2 (r, n | WHERE r IS NOT NULL AND n IS NOT NULL)]->` run in every execution mode with 1 and 4 workers
- **THEN** the first keeps the walks whose intermediate node has flag 20, and the second every walk

#### Scenario: Conjunct over both variables
- **WHEN** a comprehension `WHERE` conjunct compares `r.x` with `n.y`
- **THEN** binding fails with a binder error naming the conjunct as depending on both `r` and `n`

#### Scenario: Outer variables are not visible
- **WHEN** a comprehension `WHERE` refers to the pattern's source variable `a`
- **THEN** binding fails with a binder error naming `a` as not in scope

#### Scenario: Projection lists
- **WHEN** a comprehension has projection lists `| {r.w}, {n.x}` or `| {r.w}, {}`
- **THEN** it binds, and the relationship and intermediate node values carry only the listed properties after their base fields

### Requirement: Shortest-path kinds bind
A shortest-path relationship SHALL bind as an acyclic recursive relationship of its search kind with the usual defaults and rules and lower bound 1; another lower bound MUST fail with a binder error naming the shortest or weighted-shortest kind. A weighted kind binds its weight property (integer, `FLOAT` or `DOUBLE`, else a binder error naming the weight type) and a virtual `DOUBLE` cost for `cost(e)`; `cost` over an unweighted relationship fails with a binder error naming the variable.

#### Scenario: Lower bound
- **WHEN** `-[e* SHORTEST 2..3]->`, `-[e* ALL SHORTEST 0..3]->` and `-[e* WSHORTEST(w) 2..3]->` are bound
- **THEN** the first two fail with the shortest lower-bound binder error and the third with the weighted one

#### Scenario: Weight type
- **WHEN** `-[e* WSHORTEST(name) 1..3]->` is bound over a `STRING` property `name`
- **THEN** it fails with a binder error naming the `STRING` weight type

#### Scenario: Cost
- **WHEN** `RETURN cost(e)` is bound for `-[e* WSHORTEST(w)]->` and for `-[e* SHORTEST 1..3]->`
- **THEN** the first returns the `DOUBLE` cost of the weighted path and the second fails with a binder error naming `cost` and `e`

### Requirement: WITH scope
After a `WITH`, the scope SHALL hold exactly the projected names in projection order, each resolving to the projected expression; a projected node or relationship stays that node or relationship under its alias. The `WITH … WHERE` SHALL bind after the scope reset. A `WITH` `ORDER BY` without aggregation SHALL resolve before the reset, its projection's aliases hiding the variables they rename ("Projection, ordering, and limit").

#### Scenario: Variable dropped by WITH
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a RETURN b.ID` and `MATCH (a:Person) WITH a.firstName AS name WHERE a.ID = 1 RETURN name` are bound
- **THEN** they fail with binder errors naming `b` and `a` as not in scope, each with the variable's span

#### Scenario: Renamed node stays a node
- **WHEN** `MATCH (a:Person) WITH a AS k MATCH (k)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** the second part's pattern reuses the first part's node, and its internal ID is the correlation key

#### Scenario: Carried non-node in a pattern
- **WHEN** `MATCH (a:Person) WITH a.ID AS a MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is bound
- **THEN** binding fails with a binder error naming `a` as not bindable as a node pattern

#### Scenario: Order by a dropped variable without aggregation
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY a.firstName LIMIT 3 RETURN id` is bound
- **THEN** binding succeeds and the order key is `a.firstName`

### Requirement: WITH projection checks
A `WITH` SHALL check, in order: every item has an alias (a bare variable is its own); column names are unique; the projection-body checks; `ORDER BY` has `SKIP` or `LIMIT`. A star in `RETURN` or `WITH` needs a non-empty scope. Each failure is a binder error carrying the span the scenarios name; `RETURN` keeps duplicate names.

#### Scenario: Unaliased expression
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1`, `MATCH (a:Person) WITH a, COUNT(*) RETURN a` or `MATCH (a:Person) WITH a.firstName CONTAINS '' RETURN 1` is bound
- **THEN** binding fails with a binder error stating that the `WITH` expression must be aliased, with the span of the first unaliased item, a bind-time rewrite leaving the item unaliased

#### Scenario: Duplicate names
- **WHEN** `MATCH (a:Person) WITH a.ID AS x, a.firstName AS x RETURN x` or `MATCH (a:Person) WITH *, a RETURN a` is bound
- **THEN** binding fails with a binder error naming the duplicate column `x` (respectively `a`) and the span of the second item with that name

#### Scenario: Order by without skip or limit
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY id RETURN id` is bound
- **THEN** binding fails with a binder error stating that `ORDER BY` in `WITH` needs `SKIP` or `LIMIT`, with the span of the `ORDER BY` clause

#### Scenario: Body errors come first
- **WHEN** a `WITH` both nests an aggregate and orders without `SKIP` or `LIMIT`
- **THEN** binding fails with the nested-aggregation binder error

#### Scenario: Star over an empty scope
- **WHEN** `WITH * RETURN 1` or `RETURN *` is bound
- **THEN** binding fails with a binder error stating that no variables are in scope, with the span of `*`

#### Scenario: RETURN keeps duplicate names
- **WHEN** `MATCH (a:Person) RETURN a.ID AS x, a.firstName AS x` is bound
- **THEN** binding succeeds with two columns named `x`

### Requirement: Carried graph variables are rewritten
After binding, each non-final part's projected node SHALL be replaced by its internal ID plus the properties a later part uses, and each projected relationship by its source, destination and own internal IDs plus its used properties. Constant items SHALL then be removed from a part without `ORDER BY` or aggregates, unless the part is `DISTINCT` and they are all its items, which it keeps as its keys.

#### Scenario: Carried node value
- **WHEN** `MATCH (a:Person) WITH a RETURN a` is bound
- **THEN** the first part projects `a._ID` and every property the node value of `a` reads, and the final part returns the NODE value `a`

#### Scenario: Only used properties
- **WHEN** `MATCH (a:Person) WITH a RETURN a.ID` is bound
- **THEN** the first part projects exactly `a._ID` and `a.ID`

#### Scenario: Constant item removed
- **WHEN** `MATCH (a:Person) WITH a, 1 AS one RETURN a.ID, one` is bound
- **THEN** the first part projects no item for `one`, and the final part returns the constant `1` as column `one`

#### Scenario: A distinct part of constants keeps them
- **WHEN** `MATCH (a:Person) WITH DISTINCT 1 AS one RETURN count(one)` and `MATCH (a:Person) WITH DISTINCT a.ID AS id, 1 AS one RETURN id, one` are bound
- **THEN** the first part of the first projects exactly the literal `1`, and the first part of the second projects no literal

### Requirement: Optional match clauses bind like match clauses
An `OPTIONAL_MATCH` clause SHALL bind like `MATCH`: pattern, then WHERE, then the self-loop and inline-property rewrites ANDed into the clause's own predicate. Its new variables SHALL enter the scope and names already in scope SHALL be reused. No binder error specific to optional matches SHALL exist beyond "Unsupported binder categories".

#### Scenario: Bound optional clause
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is bound
- **THEN** the final part holds two reading clauses in source order: the `MATCH` with no predicate, and the `OPTIONAL_MATCH` whose predicate is `b.ID > 3` and whose graph reuses `a`

#### Scenario: Inline property in an optional pattern
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person {ID: 3}) WHERE b.ID > 1 RETURN b.ID` is bound
- **THEN** the optional clause's predicate ANDs the inline `EQUALS` before the WHERE

#### Scenario: Optional variable used later
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the third clause reuses the node `b` of the optional clause

#### Scenario: Unknown variable in an optional WHERE
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 RETURN a.ID` is bound
- **THEN** binding fails with a binder error naming `z` as not in scope, with the span of `z`

### Requirement: Subquery expressions
A subquery expression SHALL save the scope, bind its pattern, WHERE and the self-loop and inline-property rewrites into its predicate, then restore the scope; outer variables are reused (correlated), inner ones visible only inside and to nested subqueries. It SHALL be `BOOL` for `EXISTS`, `INT64` for `COUNT`, carrying its graphs, predicate, a `COUNT_STAR` aggregate and a projection (that aggregate, or it `> 0`) named by the subquery's unique name, built from its raw name.

#### Scenario: Exists subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID` is bound
- **THEN** the predicate is a `BOOL` subquery expression whose graph reuses `a`, whose predicate is `b.ID > 3`, and whose projection is `COUNT_STAR() > 0`

#### Scenario: Count subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is bound
- **THEN** the column `n` is a non-nullable `INT64` subquery expression whose projection is its `COUNT_STAR` aggregate

#### Scenario: Column name
- **WHEN** `MATCH (a:Person) RETURN EXISTS { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** the column name and type equal the binder corpus entry, and the `COUNT_STAR` aggregate and the literal `0` have their own unique names

#### Scenario: Pattern expression
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->(:Person {ID: 3}) RETURN a.ID` is bound
- **THEN** it binds as the equivalent `EXISTS` subquery, with the inline `EQUALS` as the subquery's predicate

#### Scenario: Subquery scope
- **WHEN** `... WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 } ...`, `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN b.ID`, and a nested `EXISTS` reading `b` of the outer subquery and `a` of the query are bound
- **THEN** the first two fail with binder errors naming `z` and `b` as not in scope, and the nested subquery reuses `b` and reads `a`

#### Scenario: Empty alias is not a pattern variable
- **WHEN** an anonymous node or relationship binds while the scope holds an unaliased projection item under the empty name
- **THEN** the pattern does not resolve to that item

### Requirement: OR and IS NULL binding
`OR` SHALL implicitly cast each operand to `BOOL` and bind as `OR(` left `,` right `)` of type `BOOL`; an operand without an implicit cast fails with a binder error naming the operand, its type and `BOOL`. `IS NULL` SHALL bind as `IS_NULL` over its operand, an untyped null retyped to `BOOL`.

#### Scenario: OR over comparisons
- **WHEN** `MATCH (p:Person) WHERE p.ID = 1 OR p.ID = 2 RETURN p.ID` is bound
- **THEN** the predicate is an `OR` function expression of type `BOOL` over both comparisons

#### Scenario: OR over a non-Boolean operand
- **WHEN** `MATCH (p:Person) RETURN p.ID OR true` is bound
- **THEN** binding fails with a binder error naming `p.ID`, `INT64` and `BOOL`

#### Scenario: IS NULL column name
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL` is bound
- **THEN** the column is `IS_NULL(p.ID):BOOL`

### Requirement: CASE binding
`CASE` SHALL take the result type from data-type combination over the THENs and the ELSE, falling back to the last THEN's type; a missing ELSE is a null of that type; each searched WHEN is cast to `BOOL`; each simple WHEN value is cast to the operand's type and compared with `EQUALS`. A null-literal simple WHEN value SHALL bind as `EQUALS(operand, NULL)` with the null retyped, so it never matches; the column name renders that condition.

#### Scenario: Result type with a null branch
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE NULL END` is bound
- **THEN** the column type is `INT64` and the column name equals the recorded native name

#### Scenario: Asymmetric result types
- **WHEN** `CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END` and `CASE WHEN p.ID > 1 THEN 1 ELSE 'a' END` are bound
- **THEN** the first is typed `STRING` with its ELSE cast at run time, and the second fails with a binder error naming `a`, `STRING` and `INT64`

#### Scenario: Simple form
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` is bound
- **THEN** each alternative's condition is `EQUALS(p.ID, <value>)`, the type is `STRING`, and the column name equals the recorded native name

#### Scenario: Null WHEN value
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN NULL THEN 'n' ELSE 'e' END` and `... CASE p.ID WHEN NULL THEN 'n' WHEN 1 THEN 'one' END` are executed
- **THEN** the first is typed `STRING`, named `CASE WHEN EQUALS(p.ID,) THEN n ELSE e`, and returns `'e'` on every row; the second returns `'one'` where `p.ID = 1` and null elsewhere

#### Scenario: Searched null WHEN
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN NULL THEN 'n' ELSE 'e' END` is bound
- **THEN** it binds, and simplification drops the null alternative without evaluating its THEN

#### Scenario: Unique names
- **WHEN** a statement with a `CASE` followed by a literal is bound twice
- **THEN** every unique name is the same in both bindings and distinct from that of every other non-equal expression, and every column name equals the recorded native name

### Requirement: Constant struct and string-list literals take the types they meet
A struct literal (`STRUCT_PACK` over literals, constant lists and struct literals) SHALL take a struct type it meets, in a list, a CASE, a comparison or a function argument, when it has the same field names in any order and each field is of the field's type or is a null or other literal that may change its type; its fields then take the target's order and types, and a coerced literal is named `CAST(<literal>, <type>)` as native names its run-time cast. Two struct types with the same field names in another order SHALL combine by field name, in the order of the first type that is not a literal whose type may change. A constant list of STRING and null literals SHALL meet a list of another element type by casting each element, when STRING casts to that type. Struct values that are not such literals keep the unsupported-cast diagnostic; a field name that differs fails as "Complete nested query types" says.

#### Scenario: A null struct field
- **WHEN** `RETURN {a: NULL} = {a: 1}`, `RETURN [{count: 5}, {count: NULL}]`, `RETURN [{count: NULL}, {count: 5}]` and `RETURN CASE WHEN true THEN {a: NULL} ELSE {a: ['x']} END` are bound
- **THEN** the first is named `EQUALS(CAST(STRUCT_PACK(), STRUCT(a INT64)),STRUCT_PACK(1))` as natively and returns false, the lists are `STRUCT(count INT64)[]` and the CASE `STRUCT(a STRING[])`, where native `v0.22.1` rejects the list and CASE forms

#### Scenario: Struct fields in another order
- **WHEN** `RETURN list_transform([{a: 1, b: 'x'}, {b: 'y', a: 2}], s -> s.b)` and `RETURN (CASE WHEN false THEN {a: 1, b: 'x'} ELSE {b: 'y', a: 2} END).a` run
- **THEN** they return [x, y] and 2

#### Scenario: A string list meets UUIDs
- **WHEN** `MATCH (p:Person) RETURN UUID(p.firstName) IN ['a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', NULL]` is bound
- **THEN** it binds as `BOOL`, each STRING element cast to `UUID`

### Requirement: COALESCE, IFNULL and NULLIF bind as CASE
`COALESCE` (one or more arguments) and `IFNULL` (exactly two) SHALL cast every argument to the arguments' common type by data-type combination (`STRING` when every argument is an untyped null) and bind as `CASE WHEN v1 IS NOT NULL THEN v1 ... ELSE vn END` over the cast arguments (one argument binds as itself), named as native names the function, `COALESCE(v1,...,vn)` or `IFNULL(v1,v2)` over the renderings of the cast arguments. `NULLIF(a, b)` SHALL bind as native's rewrite `CASE WHEN EQUALS(a, b) THEN NULL ELSE a END` of the type of `a`, named by that CASE's rendering; an untyped-null `a` takes the type of `b` (native fails at run time). The arity and type errors SHALL be native's binder errors. Evaluation follows expression/scalar-engine "Short-circuit row needs": an argument is evaluated only on rows where the ones before it are null.

#### Scenario: Values, types and names
- **WHEN** `RETURN coalesce(NULL, 3), coalesce(1, 2.5), ifnull(NULL, 'x'), nullif(1, 2), nullif(2, 2)` runs
- **THEN** it returns `3`, `1.0`, `'x'`, `1` and null, typed `INT64`, `DOUBLE`, `STRING`, `INT64` and `INT64`, in columns named `COALESCE(,3)`, `COALESCE(CAST(1, DOUBLE),2.500000)`, `IFNULL(,x)`, `CASE WHEN EQUALS(1,2) THEN  ELSE 1` and `CASE WHEN EQUALS(2,2) THEN  ELSE 2`, as native `v0.22.1` does

#### Scenario: A later argument is not evaluated where an earlier one is set
- **WHEN** `coalesce(p.n, 10 / p.d)` runs over rows where `p.d` is zero exactly where `p.n` is not null, interpreted and with generated code
- **THEN** it returns `p.n` there and `10 / p.d` elsewhere, and raises no division error

#### Scenario: Binder errors
- **WHEN** `RETURN coalesce()`, `RETURN ifnull(1, 2, 3)` and `RETURN coalesce(1, 'a')` are bound
- **THEN** they fail with native's messages: `COALESCE requires at least one argument`, `Function IFNULL did not receive correct arguments`, and `Expression a has data type STRING but expected INT64`

### Requirement: Parameter binding
A parameter SHALL bind with its value's type: `BOOL`, `INT8` to `UINT64`, `DOUBLE`, `FLOAT`, `DATE`, a timestamp type, `INTERVAL`, `STRING`, `BLOB`, `UUID`, a list, or `ANY` for an untyped null, typed from context. A list's element type is its elements' maximum (`STRING` absorbs any type, `INT64` widens to `DOUBLE`, unknown or empty is `STRING`). Its unique and column name SHALL be `$<name>`, one parameter per name in every part and subquery. Implicit casts apply.

#### Scenario: Typed parameter in a comparison
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT64`, an `INT8`, a `DOUBLE`, and an untyped null
- **THEN** the comparisons bind the `INT64` overload with no cast, over `CAST($id, INT64)`, the `DOUBLE` overload over `CAST(a.ID, DOUBLE)`, and with the parameter typed `INT64` returning no rows

#### Scenario: Column name and type
- **WHEN** `RETURN $x, $x AS y` is bound with `x` as a `DATE`
- **THEN** the columns are `$x` and `y`, both typed `DATE`

#### Scenario: Temporal parameters
- **WHEN** `MATCH (p:Person) WHERE p.creationDate > $t RETURN p.ID` is bound with `t` a `TIMESTAMP_TZ`, and `MATCH (n:T) WHERE n.i > $p RETURN n.i` with `p` an `INTERVAL`
- **THEN** the first binds over `CAST($t, TIMESTAMP)` and the second resolves the `INTERVAL` overload without a cast

#### Scenario: List parameter
- **WHEN** `UNWIND $p AS x RETURN x` is bound with `p` the list `[1, null, 3]`, and `RETURN $p` with `[2.5, "a", true, 7]`
- **THEN** `x` is an `INT64` column of 1, null and 3, and `$p` is a `STRING[]` of `2.500000`, `a`, `True` and `7`

#### Scenario: Parameter inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = $id } RETURN a.ID` is bound
- **THEN** the subquery's comparison refers to the same parameter as any other `$id` of the statement

#### Scenario: Ill-typed parameter
- **WHEN** a `STRING` `id` is bound in `RETURN [1, $id]` and a `BOOL` `id` in `a.ID = $id`
- **THEN** both fail with binder errors naming the parameter's type

#### Scenario: STRING parameter compared with a number
- **WHEN** a `STRING` `id` is bound in `a.ID = $id` and executed with ` 10 ` and with `x`
- **THEN** it binds, the parameter is cast to `INT64` on each row, the first matches the row with `ID` 10, and the second fails with `Cast failed. Could not convert "x" to INT64.`

#### Scenario: Missing and unused parameters
- **WHEN** `RETURN $b, $a` is bound without values, and `RETURN $a` with values for `a` and `z`
- **THEN** the first fails with a binder error naming the missing parameter `b`, and the second binds, ignoring `z`

### Requirement: Parameters are never constant
A bound parameter SHALL NOT be a constant for folding, simplification or any rewrite that reads a value; only `SKIP`/`LIMIT` read a parameter's value at binding. Otherwise the bound statement SHALL depend on parameter names and types only.

#### Scenario: No folding over a parameter
- **WHEN** `RETURN $a + 1` is bound with `a` = 1 as `INT64`
- **THEN** the projection is the `+` function over the parameter and the literal, with column name `+($a,1)`

#### Scenario: No simplification over a parameter
- **WHEN** `MATCH (a:Person) WHERE $flag AND a.ID > 0 RETURN a.ID` is bound with `flag` = true as `BOOL`
- **THEN** the `AND` keeps both operands

#### Scenario: Binding is value independent
- **WHEN** one statement without parameter `SKIP`/`LIMIT` is bound twice with different values of the same types
- **THEN** the two bound statements are equal

### Requirement: Expression identity and unique names
Every bound expression SHALL carry its unique name, logical type, nullability and source span; equality follows unique names. Unique names SHALL be deterministic per statement text, snapshot and parameter types, and distinct for unequal expressions. Leaves use `_<id>_<name>`, `_<id>_<value>`, `$<name>`; functions, operators and aggregates `NAME(children)` over child unique names; `<id>` is unique per statement. Function expressions expose determinism and side effects.

#### Scenario: Unique names are deterministic and structural
- **WHEN** a multi-part statement is bound twice, once alone and once while other statements bind concurrently
- **THEN** both bindings give every expression the same unique name, leaf names use their forms with distinct `<id>` numbers, function names use `NAME(children)`, pinned by reviewed goldens, and the column names equal the recorded native names

#### Scenario: Equality by unique name
- **WHEN** two references to `c.ID` are bound in one statement
- **THEN** they compare equal and hash equally

### Requirement: UNWIND and UNION binding
`UNWIND` SHALL cast an `ARRAY` to its list, unwind a null literal as a `STRING` list, purge `ANY` element types to `STRING`, and bind its alias as a new variable of the element type; another non-list, or an alias in scope, MUST fail with a binder error naming it. A list of nodes that a `WITH` alias of `collect(n)` holds SHALL bind its `UNWIND` alias as a replacement node over the label entries of `n` (native memorizes them the same way), so the alias reads properties, groups and appears in later patterns like a pattern node; a later pattern ignores labels written on it, as native does. A list of recursive relationships MUST fail with `LBJ-binder-unsupported-types`. Each `UNION` arm SHALL bind with a cleared scope; arms MUST match the first arm's column count and types and MUST NOT mix `UNION` and `UNION ALL`. Columns are the first arm's, nullable if nullable in any. Arms SHALL line up by column position: two columns of one arm that hold the same expression stay two columns, each lined up with its own position in the other arms (native lines them up by expression and repeats the first column; `upstream-defects.md`).

#### Scenario: Not a list
- **WHEN** `UNWIND 1 AS a RETURN a` is bound
- **THEN** it fails with a binder error naming `1`, `INT64` and the expected list type

#### Scenario: Alias in scope
- **WHEN** `MATCH (a:N) UNWIND [1, 2] AS a RETURN a` is bound
- **THEN** it fails with a binder error naming the existing variable `a`

#### Scenario: Unsupported unwind inputs
- **WHEN** an untyped null parameter is unwound, and `MATCH (n:P) WITH collect(n) AS ns UNWIND ns AS m RETURN m.id`
- **THEN** the first fails with `LBJ-binder-unsupported-types`, and the second binds `m` as a replacement node of `P`'s entries

#### Scenario: Empty list parameter
- **WHEN** `UNWIND $p AS x RETURN x` runs with `p` an empty list
- **THEN** it binds as a list of `STRING` and returns no rows

#### Scenario: Repeated expression in a union arm
- **WHEN** `MATCH (n:Team)-[:R1]->(m:Node) RETURN m.score AS c0, m.score AS c1 UNION ALL RETURN 0 AS c0, 50 AS c1` runs over an empty `R1`
- **THEN** the one row is `(0, 50)`

#### Scenario: Union errors
- **WHEN** unions with a different column count, a column of another type, and mixed `UNION` and `UNION ALL` are bound
- **THEN** each fails with a binder error, naming respectively the column counts, the column with its actual and expected types, and the mixed union kinds

### Requirement: Hand-built statements bind like their text
A statement built directly rather than parsed, with `WITH` query parts, `OPTIONAL_MATCH` clauses, subquery expressions or several single queries, SHALL bind exactly as the parsed text of the same query does. The binder MUST NOT throw an untyped argument error for it.

#### Scenario: Hand-built forms
- **WHEN** a statement with one `WITH` part, one with an `OPTIONAL_MATCH`, one whose WHERE holds a directly constructed `EXISTS`, and one with two single queries are constructed directly and bound
- **THEN** each binds exactly as the parsed text of the same query does, the last as two single queries joined by `UNION` with the first one's columns

### Requirement: In-query CALL binding
An in-query `CALL` SHALL resolve its function in the database's table-function registry: the built-in catalog functions `show_tables`, `table_info`, `show_connection`, `show_sequences`, `show_macros`, `show_indexes`, `db_version`, `storage_version`, `show_official_extensions`, `show_attached_databases`, `show_warnings`, `show_loaded_extensions` and `show_projected_graphs`, which implement the public table-function interface with their native columns and rows computed at binding from the snapshot in catalog ID order, then plugin table functions, whose names are not native function names. A table function's whole table SHALL be computed at binding from its constant arguments; a plugin that rejects its arguments with an argument error SHALL fail binding with a binder error naming the function. `YIELD` names each output once; `WHERE` filters rows. Other native table functions fail with `LBJ-function-table-functions`.

#### Scenario: Table information rows
- **WHEN** `CALL table_info('Person') RETURN *` runs over the decoded benchmark catalog
- **THEN** it returns property IDs 0 to 7 with their names, type renderings, `NULL` default expressions, and `primary key` true only for `ID`

#### Scenario: Rel table information
- **WHEN** `CALL table_info('knows') RETURN *` and `CALL show_connection('knows') RETURN *` run
- **THEN** they return `[1, creationDate, TIMESTAMP, NULL, both]` and `[Person, Person, ID, ID]`

#### Scenario: Where filters rows
- **WHEN** `CALL show_tables() WHERE type = 'NODE' RETURN name` runs
- **THEN** it returns the eight node table names

#### Scenario: Unimplemented table function
- **WHEN** `CALL current_setting('threads') RETURN *` is bound
- **THEN** it fails with `LBJ-function-table-functions` naming `CURRENT_SETTING`

#### Scenario: Misused calls
- **WHEN** a call names an unknown function, a scalar or aggregate function, or an unknown table, passes a non-constant argument or mismatched arguments, yields only some outputs (`CALL show_tables() YIELD name RETURN name`), yields a name already in scope, or calls `show_connection('Person')` on a node table
- **THEN** each fails with a binder error naming the function, table, argument or output, and a parameter argument fails as unsupported

#### Scenario: Plugin table functions
- **WHEN** a database registers the test table function `series` and runs `CALL series(1, 3) RETURN value, size(label)`, `CALL SERIES(2, 4) YIELD value AS v, label AS l WITH v WHERE v > 2 RETURN v`, `CALL storage_version() RETURN version` and `CALL series(1) RETURN *`
- **THEN** they return `1|1`, `2|1`, `3|1`; `3`, `4`; `49`; and a binder error containing `series: takes two integer constants`

### Requirement: BLOB, UUID and JSON binding
`BLOB`, `UUID` and `JSON` SHALL be query types. `TO_BLOB`/`BLOB` and `TO_UUID`/`UUID` over `STRING`, `OCTET_LENGTH(BLOB)`, `ENCODE(STRING)` to `BLOB` and `DECODE(BLOB)` to `STRING` SHALL bind with native column names; `CAST` converts between `STRING` and each type, and `UUID` casts implicitly to `STRING`. Constant calls fold. `BLOB`/`UUID` parameters bind from Java `byte[]`/`java.util.UUID` and Python `bytes`/`uuid.UUID`. `GEN_RANDOM_UUID` and JSON functions stay unsupported.

#### Scenario: Names and folded values
- **WHEN** `RETURN BLOB('\\xAA\\xBB'), TO_UUID('{A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11}')` is bound
- **THEN** the columns are `TO_BLOB(\xAA\xBB)` of type `BLOB` and `TO_UUID({A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11})` of type `UUID`, folded to `\xAA\xBB` and `a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11`

#### Scenario: Conversion errors
- **WHEN** `RETURN BLOB('\\xgg')`, `RETURN BLOB('é')` and `RETURN UUID('0')` are bound
- **THEN** each fails with a conversion error naming the offending input: the invalid hex escape `\xgg`, the non-ASCII byte, and the invalid UUID `0`

#### Scenario: Parameters
- **WHEN** `MATCH (n:N) WHERE n.u = $u AND n.b = $b RETURN n.id` runs over `special-types-db` with a `java.util.UUID` and a `byte[]` of row 10
- **THEN** it returns row 10

### Requirement: Path values read in parts
Before binding, the binder SHALL find, by variable name across the whole statement, how each named path and recursive relationship is used. A use that reads only parts is `length(v)`, `v IS NULL`, `v IS NOT NULL`, `is_trail(v)`, `is_acyclic(v)`, `size(nodes(v))`, `size(rels(v))`, `properties(nodes(v), 'x')` and `properties(rels(v), 'x')` with a literal key, `id`, `label` or a property of `nodes(v)[k]` or `rels(v)[k]`, and a bare `v` carried by a `WITH` that neither deduplicates nor aggregates. Every other use is a whole use, and so is every name when a `RETURN *` or a deduplicating or aggregating `WITH *` appears. When neither a recursive relationship nor its path has a whole use, and its comprehension has no projection lists, the relationship and intermediate node values SHALL carry only the properties the part reads name (matched case-insensitively), as if projection lists named them. The path's end nodes and fixed-length relationships SHALL carry only those properties inside the path value, while the variables themselves keep every property. A null test of a recursive relationship SHALL test its `_LENGTH`, and a null test of a named path SHALL test its first recursive relationship's `_LENGTH`, else its first relationship's internal ID, else its first node's internal ID, so the test reads no value. Results and errors SHALL equal those of the whole value, except that an unsupported property type that is not read no longer fails the value.

#### Scenario: Only read properties are carried
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH p, properties(rels(p), 'w') AS ws RETURN ws, length(p), properties(nodes(p), 'name')` is planned
- **THEN** the node build side scans only `name`, the relationship build side only `w` and `_ID`, no scan reads `id`, and the rows equal those of reading the whole value

#### Scenario: A whole use keeps every property
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p), nodes(p)` is planned
- **THEN** the node build side scans every property of `P`

#### Scenario: Null tests read the length
- **WHEN** `OPTIONAL MATCH p = (a:P {id: 1})-[:KNOWS* SHORTEST 1..3]->(b:P {id: 2}) RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END` or `MATCH (a:P) OPTIONAL MATCH (a)-[e:KNOWS*1..2]->(b:P) RETURN e IS NOT NULL` is planned
- **THEN** the plan has no path-property probe and no recursive extend tracks paths

### Requirement: Short constant lists bind as comparisons
The binder SHALL bind `x IN [c1, ..., cn]` as `x = c1 OR ... OR x = cn`, left-deep and in list order, when `x` is a property or a cast of one, the list is a literal of 1 to 8 non-null constants of `x`'s type after the implicit casts, and that type is `BOOL`, an integer type, `SERIAL`, `DATE` or `STRING`. The bound expression SHALL keep the `LIST_CONTAINS` call's unique name and rendering, so column names, explain output and plan identity are those of the call. Any other `IN` SHALL stay a `LIST_CONTAINS` call. Both forms have function/nested `IN` semantics: null exactly when `x` is null, true exactly when a constant equals `x`.

#### Scenario: A short list binds as comparisons
- **WHEN** `MATCH (p:Person) WHERE p.ID IN [1, 2, 3] RETURN p.ID` is bound
- **THEN** the predicate is an `OR` of `OR` and `EQUALS` calls whose unique name starts with `LIST_CONTAINS(LIST_CREATION(`

#### Scenario: Null elements and long lists stay list calls
- **WHEN** `p.ID IN [1, NULL]` or `p.ID IN [1, 2, 3, 4, 5, 6, 7, 8, 9]` is bound
- **THEN** it is a `LIST_CONTAINS` call, and `p.n IN [1, NULL]` is null where `p.n` is not 1, as `p.n = 1 OR p.n = NULL` would be

#### Scenario: The column keeps its name
- **WHEN** `MATCH (p:Person) RETURN p.small IN [1, 2]` runs over an `INT32` property
- **THEN** the column is named `LIST_CONTAINS(LIST_CREATION(1,2),CAST(p.small, INT64))`

### Requirement: String emptiness comparisons bind as empty-string comparisons
The binder SHALL bind `size(s) = 0` and `0 = size(s)` over a `STRING` operand `s` as `s = ''`, and `size(s) <> 0`, `size(s) > 0` and `0 < size(s)` as `s <> ''`, under the original comparison's unique name and rendering; the empty literal SHALL take the replaced zero literal's unique name. Every other comparison of a `size` call SHALL bind unchanged. Both forms are null exactly when `s` is null, and a string has no characters exactly when it has no bytes.

#### Scenario: Emptiness forms keep size's values
- **WHEN** `RETURN size(p.s) = 0, count(*)`, its mirrored form, and the `<>`, `>` and mirrored `<` forms run over strings that are null, empty, ASCII and multi-byte, interpreted and with eager code generation
- **THEN** each value equals the value of `size` compared with zero, the null rows stay null, and the column is named `EQUALS(SIZE(p.s),0)`

#### Scenario: Other size comparisons stay calls
- **WHEN** `MATCH (p:Person) WHERE size(p.firstName) = 1 RETURN p.ID` is bound
- **THEN** the predicate compares the `size` call with the literal

### Requirement: Property star expansion
A property star `x.*` SHALL expand only as an item of a `RETURN` or `WITH` projection list, at its position, as native `bindProjectionList` does. A node or relationship pattern variable SHALL expand to its property expressions in the variable's property order (the union of its tables' properties, as `MATCH (a)` binds them) without `_ID`, each named by its rendering (`a.name`). Any other `NODE`, `REL` or `STRUCT` value SHALL expand to `STRUCT_EXTRACT(x, field)` for every field of its type, named `STRUCT_EXTRACT(x,field)`. Expanded items SHALL have no alias: an `AS` on the star is ignored, and a `WITH` star fails the alias check. Aggregation, `DISTINCT` and `ORDER BY` treat the expanded items as written items. A star over another kind of expression SHALL fail with a binder error naming the expression and its expression type; a star anywhere else SHALL fail with a binder error that it cannot bind as a single property expression. A star over a recursive relationship SHALL fail with `LBJ-binder-unsupported-expressions`.

#### Scenario: Pattern star
- **WHEN** `MATCH (a:Person) RETURN a.*` and `MATCH (a) RETURN a.*` run over `Person(name STRING, age INT64)` and `City(id INT64, label STRING)`
- **THEN** the columns are `a.name, a.age`, and `a.name, a.age, a.id, a.label` with null where a row's table lacks the property

#### Scenario: Star in place
- **WHEN** `MATCH (a:Person) RETURN count(*), a.*` and `MATCH (a:Person) RETURN a.* AS x` run
- **THEN** the columns are `COUNT_STAR(), a.name, a.age` with one row per person, and `a.name, a.age`

#### Scenario: Struct star
- **WHEN** `WITH {x: 1, y: 'b'} AS s RETURN s.*` runs
- **THEN** the columns are `STRUCT_EXTRACT(s,x)` and `STRUCT_EXTRACT(s,y)` with the row `1, b`

#### Scenario: Star errors
- **WHEN** `MATCH (a:Person) WITH a.* RETURN 1`, `WITH 1 AS one RETURN one.*`, `MATCH (a:Person) RETURN a.name.*` and `MATCH (a:Person) WHERE a.* IS NULL RETURN a` are bound
- **THEN** each fails with a binder error: the `WITH` alias check, `one` with type `LITERAL`, `a.name` with type `PROPERTY`, and `a.*` as a single property expression

### Requirement: One-argument properties
`properties(x)` with one argument SHALL match the overloads `(NODE)`, `(REL)` and `(STRUCT)`, keeping native's argument-mismatch error, and SHALL bind as the internal `PROPERTIES_PACK` call named `PROPERTIES(<x>)`: a `STRUCT` of the value's fields without the internal ones (`_ID`, `_LABEL`, `_SRC`, `_DST`, `_DIRECTION`, `_LENGTH`, `_NODES`, `_RELS`, `PLACE_HOLDER`), null where `x` is null. For a pattern variable the fields are the properties of its star, read from their columns, and nullness follows its internal ID; for another value they are its `STRUCT_EXTRACT` fields and nullness follows the value. An untyped `NULL` argument, which crashes native, SHALL fail with `LBJ-function-unsupported-builtin`.

#### Scenario: Properties of a node, a relationship and a struct
- **WHEN** `MATCH (a:Person) RETURN properties(a)`, `MATCH ()-[r]->() RETURN properties(r)` and `RETURN properties({x: 1, y: 'b'})` run
- **THEN** the columns are `PROPERTIES(a)` typed `STRUCT(name STRING, age INT64)`, `PROPERTIES(r)` typed `STRUCT(since INT64)`, and `PROPERTIES(STRUCT_PACK(1,b))` with the value `{x: 1, y: b}`

#### Scenario: Properties of a missing optional node
- **WHEN** `OPTIONAL MATCH (a:Person {name: 'Zed'}) RETURN properties(a)` runs and no person matches
- **THEN** the one row holds null

#### Scenario: Properties argument errors
- **WHEN** `RETURN properties()` and `MATCH p = (a)-[r]->(b) RETURN properties(p)` are bound
- **THEN** each fails with the argument-mismatch binder error naming `PROPERTIES`

### Requirement: Offset and row ID
`offset(id)` SHALL bind over an `INTERNAL_ID` argument as the `OFFSET` kernel, `INT64`, null where the ID is null; another argument type SHALL fail with the argument-mismatch binder error. `rowid(x)` SHALL match `(NODE)` and `(REL)` and rewrite to `OFFSET` of a pattern's internal ID, or of `STRUCT_EXTRACT(x, '_ID')` for another value, named `OFFSET(<id>)`. The property `x.rowid` of a pattern variable, in any letter case, SHALL bind as the same `OFFSET` call under the alias `x.rowid`, before any property lookup.

#### Scenario: Offsets
- **WHEN** `MATCH (a:Person) RETURN offset(id(a)), a.rowid, rowid(a)` runs over two persons
- **THEN** the columns are `OFFSET(a._ID)`, `a.rowid` and `OFFSET(a._ID)`, and each row holds the person's offset, `0` and `1`, three times

#### Scenario: Offset errors
- **WHEN** `RETURN offset(1)` is bound
- **THEN** it fails with the argument-mismatch binder error naming `OFFSET`

### Requirement: Pattern comprehension diagnostic
A list literal that fails to bind with a binder error, and has an element that is a top-level `|` whose left operand's source text has the shape `(…)-…-(…)`, SHALL fail with `LBJ-binder-unsupported-expressions` naming pattern comprehension instead. Native has no pattern comprehension and parses `[(a)-->(b) | b.name]` as a list literal over `|` and arithmetic; a list literal of that shape that binds SHALL keep its value.

#### Scenario: Pattern comprehension
- **WHEN** `MATCH (a:Person) RETURN [(a)-->(b) | b.name]` is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions` naming pattern comprehension

#### Scenario: Arithmetic of the same shape
- **WHEN** `RETURN [(1)--(2) | 4]` runs
- **THEN** it returns `[7]`

### Requirement: Comparisons distribute over string CASE results
The binder SHALL bind a comparison (`=`, `<>`, `<`, `<=`, `>`, `>=`) of a `STRING` `CASE` of at most 8 alternatives whose results are all `STRING` (a bound `COALESCE`, `IFNULL` or `NULLIF` included) with a literal or a parameter as the `CASE` of the comparisons of its results with that operand, in the original operand order, of type `BOOL`, under the original comparison's unique name and rendering: `coalesce(a, b) <> 'x'` as `CASE WHEN a IS NOT NULL THEN a <> 'x' ELSE b <> 'x' END`. Every other comparison SHALL bind unchanged. Both forms have the same values, nulls and errors: a comparison never fails and is null exactly when an operand is, and each row compares only the result its alternative chose.

#### Scenario: A compared string COALESCE keeps its values
- **WHEN** `coalesce(p.a, p.b) <> 'v2'`, `$v = coalesce(p.a, p.b)`, a three-way `CASE` without `ELSE` compared with `<`, and `nullif(p.a, 'v3') > 'v2'` are returned with `count(*)` over strings with nulls, in every code generation mode
- **THEN** each group equals the definition, null rows stay null, and the first column is named `NOT_EQUALS(COALESCE(p.a,p.b),v2)`

#### Scenario: A filter over a compared string COALESCE compiles
- **WHEN** `MATCH (p:Person) WHERE coalesce(p.a, p.b) <> 'v2' AND p.id > 3 RETURN count(*)` is prepared with eager code generation
- **THEN** the filter's region is generated, with no `CASE result is not fixed-width` fallback
