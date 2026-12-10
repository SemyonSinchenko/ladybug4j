# query-binding Specification

## Purpose

Turns parsed Cypher statements into fully typed, catalog-resolved bound statements with native Ladybug `v0.22.1` scoping, naming, function resolution, null/effect metadata, aggregate analysis, and error text, so logical planning never sees a parser node or an unresolved name.

## Requirements

### Requirement: Binding entry point and snapshot
The binder SHALL bind one parsed `QUERY` statement against one immutable catalog snapshot and one function registry, and SHALL return an immutable bound statement or throw. Binding MUST NOT mutate the catalog, the registry, or the parsed input, and MUST NOT perform storage access or allocate native memory.

#### Scenario: Benchmark query binds
- **WHEN** any of the 30 benchmark queries is parsed and bound against the benchmark catalog snapshot
- **THEN** binding returns a bound statement and the snapshot, registry, and parsed statement are unchanged

#### Scenario: Failure returns nothing
- **WHEN** binding fails at any point
- **THEN** an exception is thrown and no partially bound statement is observable

#### Scenario: Deterministic result
- **WHEN** the same statement is bound repeatedly or concurrently against the same snapshot
- **THEN** every result is structurally equal, including expression unique names and column names

### Requirement: No parser node after binding
A bound statement SHALL contain only bound expressions, catalog identities, logical types, and immutable constants. It MUST NOT reference parser AST nodes or unresolved names; `java.lang.String` MAY appear only as diagnostic or column names, never as an executable value.

#### Scenario: Structural audit
- **WHEN** the bound graph of every benchmark query is walked reflectively
- **THEN** no parser AST type and no string-typed executable constant is reachable

### Requirement: Node pattern binding
Node patterns SHALL resolve labels case-insensitively to node table identities, sorted by table ID. No label SHALL bind every node table; several labels SHALL bind the union of their tables. An unknown label MUST fail with the native `Table <name> does not exist.` message and a non-node table with `Cannot bind <name> as a node pattern label.`

#### Scenario: Labelled node
- **WHEN** `MATCH (p:person) RETURN p.ID` is bound against the benchmark catalog
- **THEN** `p` resolves to the `Person` node table identity

#### Scenario: Unknown label
- **WHEN** a node pattern names a label absent from the catalog
- **THEN** binding fails with the native message text and the label's source span

#### Scenario: Relationship table used as node label
- **WHEN** a node pattern names a relationship table
- **THEN** binding fails with the native node-pattern-label message

### Requirement: Shared and anonymous variables
A node variable reused across pattern parts SHALL bind to the same node expression; label rules on reuse SHALL follow native behavior. Anonymous node and relationship patterns SHALL receive fresh native unique names. Reusing a relationship variable MUST fail with the native message, and reusing a non-node variable as a node MUST fail with `Cannot bind <name> as node pattern.`

#### Scenario: Shared node across parts
- **WHEN** benchmark query 30 binds `creator` in two pattern parts
- **THEN** both occurrences reference one node expression with one unique name

#### Scenario: Anonymous nodes
- **WHEN** benchmark query 14 binds `(:Tag)` and `(:Tagclass {...})`
- **THEN** each anonymous node gets a distinct unique name of the native `_<id>_` form

#### Scenario: Reused relationship variable
- **WHEN** a relationship variable occurs in two relationship patterns
- **THEN** binding fails with the native relationship-reuse message

### Requirement: Relationship pattern binding
Relationship patterns SHALL resolve types to relationship table identities and record source/destination node expressions by arrow direction (`<-` makes the right node the source). Missing types SHALL bind every relationship table. Unknown or non-relationship types MUST fail with native messages. Undirected patterns MUST be rejected unless the native storage-direction rule permits them.

#### Scenario: Direction normalization
- **WHEN** `(p:Person)<-[:postHasCreator]-(post:Post)` is bound
- **THEN** the relationship records `post` as source and `p` as destination of `postHasCreator`

#### Scenario: Unknown relationship type
- **WHEN** a relationship pattern names a type absent from the catalog
- **THEN** binding fails with the native message and the type's source span

### Requirement: Query graph collection
Pattern parts SHALL be merged into connected query graphs inside a query graph collection following native merge order, with node and relationship expressions deduplicated by unique name. Each relationship SHALL expose its internal-ID property of type `INTERNAL_ID`; each node SHALL expose its internal-ID property as well.

#### Scenario: Connected parts merge
- **WHEN** benchmark query 1 binds two pattern parts sharing `p`
- **THEN** the collection holds one connected query graph with three nodes and two relationships

#### Scenario: Disconnected parts stay separate
- **WHEN** a query binds two pattern parts that share no variable
- **THEN** the collection holds two query graphs in native order

### Requirement: Property binding
Property access SHALL resolve case-insensitively against every table bound to the variable and produce a property expression with the catalog spelling, per-table property identities, and logical type. A property missing from all tables MUST fail with `Cannot find property <p> for <var>.`; per-table absence SHALL follow native null semantics.

#### Scenario: Catalog spelling
- **WHEN** `RETURN p.firstname` binds against `Person.firstName`
- **THEN** the property expression carries the catalog spelling `firstName` and type `STRING`

#### Scenario: Unknown property
- **WHEN** a query accesses a property no bound table defines
- **THEN** binding fails with the native message text

### Requirement: Inline property maps
Node and relationship inline property maps SHALL bind each value against the property type using native cast rules (forced for nodes, implicit for relationships) and SHALL be rewritten into `EQUALS` predicates conjoined with the `WHERE` predicate in native order.

#### Scenario: Inline map becomes predicate
- **WHEN** benchmark query 3 binds `(post:Post {ID: 962077547172})`
- **THEN** the match predicate contains `EQUALS(post.ID, 962077547172)` typed `BOOLEAN` with an `INT64` constant

#### Scenario: Inline map conjoined with WHERE
- **WHEN** benchmark query 7 binds an inline map and a `WHERE` clause
- **THEN** the bound predicate is the native-ordered `AND` of both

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

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128`, `UINT128`, `DECIMAL(p, s)`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). Timestamp values SHALL use the native physical form (a signed 64-bit count since 1970-01-01 00:00:00 UTC in the type's unit). `INTERVAL` values SHALL use the native physical form (signed 32-bit months, signed 32-bit days, signed 64-bit microseconds). A `SERIAL` property SHALL bind with type `SERIAL`, not `INT64`. A `DECIMAL` property SHALL bind with its declared precision and scale.

#### Scenario: DATE property type
- **WHEN** `p.birthday` is bound
- **THEN** its logical type is `DATE` with an `INT32` physical representation

#### Scenario: Integer-width property types
- **WHEN** properties declared `INT8`, `UINT16`, `UINT64` and `SERIAL` are returned
- **THEN** the result columns have those logical types, with physical types of the same width and `INT64` for `SERIAL`

#### Scenario: Floating property types
- **WHEN** properties declared `FLOAT` and `DOUBLE` are returned
- **THEN** the result columns have those logical types, with the `FLOAT` and `DOUBLE` physical types

#### Scenario: Exact numeric property types
- **WHEN** properties declared `DECIMAL(4, 1)`, `DECIMAL(18, 3)`, `DECIMAL(38, 10)`, `INT128` and `UINT128` are returned
- **THEN** the result columns have those logical types, with the physical types `INT16`, `INT64`, `INT128`, `INT128` and `UINT128`

#### Scenario: Timestamp property types
- **WHEN** `p.creationDate` and properties declared `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are returned
- **THEN** the result columns have the logical types `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, each with an `INT64` physical representation

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** it no longer fails as unsupported: a `TIMESTAMP` value binds the `TIMESTAMP` comparison overload with no cast, and other values bind or fail as native's common-type rules decide, as the binder corpus records

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `UINT128` literal in an expression
- **THEN** it no longer fails as unsupported: the literal binds as a `UINT128` constant, and the expression binds or fails as native's overload and common-type rules decide, as the binder corpus records

#### Scenario: Interval property type
- **WHEN** `MATCH (n:T) RETURN n.i` is bound over an `INTERVAL` property
- **THEN** the column has type `INTERVAL` and is nullable

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; timestamp constants to their count in the type's unit; `INTERVAL` constants to their months, days and microseconds; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal, floating, `DATE`, timestamp or, from a string, `INTERVAL` type SHALL fold to a typed constant of that type. Literal unique names SHALL have the native `_<id>_<value>` form, with native's value text; the `<id>` follows "Expression identity and unique names" and need not equal the number native allocates.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Integer literal beyond INT128
- **WHEN** `RETURN 170141183460469231731687303715884105728` and `RETURN 340282366920938463463374607431768211455` are bound
- **THEN** each item is a `UINT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Folded integer cast constant
- **WHEN** `RETURN CAST(200 AS UINT8) AS u` is bound
- **THEN** the item is a `UINT8` constant holding 200, with the column name `u`

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, the column names equal the binder corpus captures, and each unique name has the `_<id>_<value>` form with native's value text

#### Scenario: Folded floating cast constant
- **WHEN** `RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i` is bound
- **THEN** the items are a `FLOAT` constant holding 1.5 and an `INT8` constant holding 2, with the column names `f` and `i`

#### Scenario: Folded decimal cast constant
- **WHEN** `RETURN CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e` is bound
- **THEN** the items are a `DECIMAL(5, 2)` constant holding the scaled integer 138, rounded half away from zero, and a `DECIMAL(4, 1)` constant holding -70, with the column names `d` and `e`

#### Scenario: Folded timestamp cast constant
- **WHEN** `RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t` is bound
- **THEN** the item is a `TIMESTAMP_MS` constant holding 1577923200000, with the column name `t`

#### Scenario: Folded interval constant
- **WHEN** `RETURN interval('1 day') AS a, CAST('2 hours' AS INTERVAL) AS b` is bound
- **THEN** both columns are typed `INTERVAL` constants holding (0, 1, 0) and (0, 0, 7200000000), and no row is evaluated to produce them

### Requirement: Function registry descriptors
The function registry SHALL expose scalar, aggregate, table, and rewrite descriptor families by upper-cased native name. Each resolved scalar or aggregate overload SHALL declare parameter and return types, null rule, determinism, side effects, error behavior, a scalar implementation identity, vector capability, and a codegen ABI version. A rewrite function set SHALL declare its native overloads as parameter-type lists in native order and nothing else, because native rewrite functions have no return type and no kernel. The table functions of the requirement "In-query CALL binding" SHALL be implemented; every other table function SHALL fail with the stable unsupported-feature diagnostic `LBJ-function-table-functions` naming it. A native rewrite function without a registered rewrite set SHALL fail with `LBJ-function-unsupported-builtin` after its arguments are bound.

#### Scenario: Resolved overload metadata
- **WHEN** `CONTAINS(STRING, STRING)` is resolved
- **THEN** the overload reports return `BOOLEAN`, null-propagating, deterministic, side-effect free, and its scalar implementation identity and ABI version

#### Scenario: Table function placeholder
- **WHEN** a table function is requested
- **THEN** the registry fails with the stable unsupported-feature diagnostic

#### Scenario: Rewrite function set
- **WHEN** the rewrite set for `id` is looked up
- **THEN** the registry returns `ID` with the overloads `(NODE)`, `(REL)`, `(STRUCT)` in that order

#### Scenario: Unregistered rewrite function
- **WHEN** `MATCH (a:Person)-[r:knows]->(b:Person) RETURN label(a)` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

### Requirement: Overload resolution
Scalar overloads SHALL resolve by native cast-cost matching and tie-breaking; aggregates SHALL match exact types and the `DISTINCT` flag; comparisons SHALL combine operand types by native rules and force-cast both sides. An unknown function MUST fail with `function <NAME> does not exist.` and a mismatch with the native argument-list message.

#### Scenario: Unknown function
- **WHEN** a query calls `dummy(p.ID)`
- **THEN** binding fails with the native catalog message naming `DUMMY`

#### Scenario: Argument mismatch
- **WHEN** a query calls `CONTAINS` with an `INT64` and a `STRING`
- **THEN** binding fails with the native "did not receive correct arguments" message listing actual and expected signatures, or with the native cast result if native rules accept it

#### Scenario: Comparison type mismatch
- **WHEN** a query compares operands that native rules cannot combine, such as `DATE` and `INT64`
- **THEN** binding fails with `Type Mismatch: Cannot compare types <a> and <b>`

#### Scenario: Comparison needing a runtime cast
- **WHEN** a query compares a `DATE` property with a `STRING` property, which native binds by casting the string at runtime
- **THEN** binding fails with the stable unsupported-feature diagnostic for casts

### Requirement: Benchmark functions and operators
The registry SHALL implement `EQUALS`, `NOT_EQUALS`, `LESS_THAN`, `LESS_THAN_EQUALS`, `GREATER_THAN`, `GREATER_THAN_EQUALS` for the supported types (`INTERNAL_ID`, `BOOL`, every integer type from `INT8` to `UINT64` and `SERIAL`, `DOUBLE`, `FLOAT`, `STRING`, `DATE`), three-valued `AND`, three-valued `OR`, three-valued `NOT`, `CONTAINS`, the string functions of the requirement "String functions" in `function/byte-strings`, `IS_NULL`, `IS_NOT_NULL`, the overloads of `+`, `-`, `*`, `/`, `%` and `NEGATE` over each of those integer and floating types, `^` over `DOUBLE`, the casts between integer and floating types, `DATE` string conversion, `COUNT`, `COUNT(DISTINCT)`, and `COUNT_STAR`, each with a scalar implementation matching native semantics. Other parsed operators MUST fail as explicit unsupported features.

#### Scenario: Three-valued AND
- **WHEN** the `AND` implementation evaluates every combination of true, false, and null
- **THEN** false dominates, null results only when no operand is false, and true results only when both are true

#### Scenario: Comparison null propagation
- **WHEN** any comparison has a null operand
- **THEN** the result is null

#### Scenario: Aggregate result comparison
- **WHEN** benchmark query 21 binds `COUNT(p.ID) > 0`
- **THEN** it binds to `GREATER_THAN` over an `INT64` aggregate result and an `INT64` constant, typed `BOOLEAN`

#### Scenario: Unsupported operator
- **WHEN** a parsed query uses `XOR`
- **THEN** binding fails with the stable unsupported-feature diagnostic naming the operator

#### Scenario: STARTS WITH and ENDS WITH bind to their functions
- **WHEN** `MATCH (p:Person) WHERE p.firstName STARTS WITH "A" AND p.firstName ENDS WITH "n" RETURN p.ID` is bound
- **THEN** the predicate's conjuncts are the `STARTS_WITH` and `ENDS_WITH` functions over `STRING`, typed `BOOL`, as native lowers the operators

#### Scenario: NOT binds as native does
- **WHEN** `MATCH (p:Person) WHERE NOT p.ID > 3 RETURN p.ID` is bound
- **THEN** the predicate is a `NOT` function expression of type `BOOL` over the comparison, its unique name is native's `NOT(` child name `)`, and it is nullable because the comparison is

#### Scenario: NOT over a non-Boolean operand
- **WHEN** `NOT` is applied to an operand that is not `BOOL`
- **THEN** the operand goes through the same implicit cast to `BOOL` as an `AND` operand, with the same native error or unsupported-cast diagnostic

#### Scenario: Integer-width overloads
- **WHEN** each comparison and arithmetic operator is bound with two operands of the same integer type, for every integer type from `INT8` to `UINT64`
- **THEN** it binds that type's overload with no cast, and arithmetic returns that type; over two `SERIAL` operands the bound overload and result type equal the binder corpus capture

#### Scenario: Floating overloads
- **WHEN** each comparison and arithmetic operator is bound with two `FLOAT` operands and with two `DOUBLE` operands
- **THEN** it binds that type's overload with no cast, and arithmetic returns that type

#### Scenario: Power
- **WHEN** `RETURN 2 ^ 3, n.f ^ 2` is bound with a `FLOAT` property `f`
- **THEN** each item binds the `DOUBLE` overload of `^` over operands cast to `DOUBLE` and is typed `DOUBLE`, with native's column names

### Requirement: DATE literal conversion
`DATE(<string literal>)` SHALL be converted at bind time into a `DATE` constant by the native `v0.22.1` date-parsing rules. Strings native rejects MUST fail with the native conversion message; the folded constant keeps the native column name of the original call.

#### Scenario: Benchmark date literal
- **WHEN** benchmark query 8 binds `DATE("1990-01-01")`
- **THEN** the bound value is a `DATE` constant of 7305 days

#### Scenario: Invalid date
- **WHEN** a query binds `DATE("1990-13-01")`
- **THEN** binding fails with the native conversion message text

#### Scenario: Non-constant date argument
- **WHEN** `DATE` receives a non-literal argument
- **THEN** binding fails with the stable unsupported-feature diagnostic unless native rejects it first

### Requirement: Aggregate and grouping analysis
Projection binding SHALL identify aggregate expressions, `DISTINCT` aggregate inputs, and grouping keys by native rules: every non-aggregate projection item is a grouping key when aggregates are present. A node or relationship `COUNT` argument SHALL count its internal ID. A `COUNT` of a single-table node's primary-key property, with or without `DISTINCT`, SHALL count the node's internal ID instead, keeping the column name, as `v0.22.1` does. Nested aggregates MUST fail with the native message.

#### Scenario: Implicit grouping key
- **WHEN** benchmark query 11 binds `COUNT(DISTINCT p.ID) AS num_e, o.name`
- **THEN** `COUNT(DISTINCT p.ID)` is the only aggregate and `o.name` is the only grouping key

#### Scenario: COUNT star
- **WHEN** benchmark query 17 binds `COUNT(*) AS tag_count`
- **THEN** it binds to `COUNT_STAR` returning `INT64` with `t.name` as grouping key

#### Scenario: Nested aggregate
- **WHEN** a query binds `COUNT(COUNT(p.ID))`
- **THEN** binding fails with the native nested-aggregation message

#### Scenario: Primary-key count counts the internal ID
- **WHEN** a query binds `COUNT(p.ID)` or `COUNT(DISTINCT p.ID)` where `ID` is the primary key of the single table of `p`
- **THEN** the aggregate's argument is `p`'s internal ID, its unique name has the structural form native derives over the internal ID's unique name, the result column is still named `COUNT(p.ID)` or `COUNT(DISTINCT p.ID)`, and the plan scans no `p.ID` column for it

#### Scenario: Non-key count is unchanged
- **WHEN** a query binds `COUNT(p.firstName)`, or `COUNT(n.ID)` for an unlabeled `n` over several tables
- **THEN** the aggregate's argument is the property, as before the retarget

### Requirement: Aggregate outside projection
An aggregate in a `WHERE` predicate or inline property map MUST fail during binding, before planning, with the exact message native `v0.22.1` reports for that query. An expression that resolves to an aggregate projected by the previous part, such as its alias, is a carried column and not an aggregate here; an aggregate written again in a later clause gets a fresh unique name and still fails.

#### Scenario: Aggregate in WHERE
- **WHEN** `MATCH (p:Person) WHERE COUNT(p.ID) > 0 RETURN p.ID` is bound
- **THEN** binding fails with the native message text recorded by the oracle

#### Scenario: Carried aggregate in a later match predicate
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) WHERE c > 1 RETURN b.ID` is bound
- **THEN** it binds, and the predicate reads the first part's projected aggregate column

#### Scenario: Aggregate written again in a later match predicate
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) WHERE COUNT(*) > 1 RETURN b.ID` is bound
- **THEN** binding fails with "Cannot evaluate expression with type AGGREGATE_FUNCTION.", as native `v0.22.1` does

### Requirement: Projection, ordering, and limit
The bound projection SHALL record items, `DISTINCT`, order keys with direction, and `SKIP`/`LIMIT` as `INT64` literal values. `ORDER BY` SHALL resolve aliases and expressions under native `v0.22.1` scoping rules: after an aggregation or `DISTINCT`, an order key may name an aliased projection item by its alias or by its expression text. A `SKIP`/`LIMIT` that is neither a literal nor a parameter MUST fail with the native message; negative values MUST fail with the native message. A parameter `SKIP`/`LIMIT` SHALL bind to its supplied value under the same checks, with native's message for a value that cannot be evaluated as a row count.

#### Scenario: Order by alias
- **WHEN** benchmark query 17 binds `ORDER BY tag_count DESC LIMIT 1`
- **THEN** the order key is the `COUNT_STAR` aggregate, descending, and the limit is 1

#### Scenario: Distinct projection
- **WHEN** benchmark query 5 binds `RETURN DISTINCT p.firstName, p.lastName LIMIT 10`
- **THEN** the projection is distinct over two keys with limit 10

#### Scenario: Order by out of scope after aggregation
- **WHEN** a query returns only an aggregate and orders by a non-projected variable property
- **THEN** binding fails with the native out-of-scope message

#### Scenario: Order by the expression text of an aliased item
- **WHEN** a query binds `RETURN DISTINCT a.name AS n ORDER BY a.name`
- **THEN** binding succeeds, the order key is the projected item `n`, and the result equals the native `v0.22.1` result recorded in the binder fixture

#### Scenario: Parameter limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n` is bound with `n` = 3 as `INT64`
- **THEN** the limit is 3

#### Scenario: Invalid parameter limit
- **WHEN** the same query is bound with `n` = -1, with `n` as a `STRING`, or with an untyped null `n`
- **THEN** binding fails with the native message recorded in the binder corpus for that value

### Requirement: Native column names and result schema
The bound statement result SHALL list output columns in projection order with the alias when present, otherwise the native rendering of the bound expression (`var.Property` in catalog spelling, `NAME(args)` for functions, `COUNT_STAR()` for `COUNT(*)`), plus each column's logical type and nullability.

#### Scenario: Unaliased property column
- **WHEN** benchmark query 1 is bound
- **THEN** the columns are `p.firstName` and `p.lastName`, both `STRING`

#### Scenario: Aliased aggregate comparison column
- **WHEN** benchmark query 22 is bound
- **THEN** the single column is `has_reply_comment` of type `BOOLEAN`

#### Scenario: Unaliased count star
- **WHEN** `MATCH (p:Person) RETURN COUNT(*)` is bound
- **THEN** the column name is `COUNT_STAR()` of type `INT64`

### Requirement: Source-located binder errors
Binder failures SHALL be raised as a binder exception whose message is the exact native text including its `Binder exception: ` or `Catalog exception: ` prefix, carrying the source span of the offending parsed construct. Otherwise-valid features outside the supported subset MUST fail with `UnsupportedFeatureException` naming a stable feature.

#### Scenario: Error text matches oracle
- **WHEN** each binder-error entry of the oracle corpus is bound
- **THEN** the exception message equals the recorded native message and the span points at the offending construct

#### Scenario: Unsupported is not a binder error
- **WHEN** a natively valid query uses an unsupported operator or type operation
- **THEN** an `UnsupportedFeatureException` with a stable feature identity is thrown instead of a fabricated binder message

### Requirement: Dependency versions
A bound statement SHALL record the catalog snapshot identity and the function registry version it was bound against. Checking it against a different catalog snapshot or registry version MUST fail deterministically; catalog mutation and rebinding remain explicit placeholders.

#### Scenario: Same snapshot
- **WHEN** a bound statement is checked against the snapshot it was bound with
- **THEN** the check passes

#### Scenario: Changed catalog
- **WHEN** a bound statement is checked against a snapshot with a different identity
- **THEN** the check fails with a stable diagnostic and nothing executes

### Requirement: Binder compatibility corpus
Binding outcomes SHALL be checked against expectations captured from the released Ladybug `v0.22.1` library and committed with provenance: accept/reject agreement, exact error text, and output column names and types, covering nulls, Unicode constants, dates, aggregate aliases, and the LDBC regression queries. Binding semantics that do not depend on native text SHALL additionally be pinned by self-contained unit tests. No test run by `check` SHALL invoke the native library.

#### Scenario: Regression columns match captured native expectations
- **WHEN** each LDBC regression query is bound by Ladybug4j
- **THEN** column names and logical types equal the committed captured native expectations

#### Scenario: Oracle corpus coverage
- **WHEN** the binder corpus check runs
- **THEN** every supported function, every native binder error template in scope, and every unsupported feature identity has at least one corpus entry

### Requirement: Match normalization
Consecutive `MATCH` clauses SHALL merge into one only when every reading clause of the query part is a plain `MATCH`, as native `NormalizedQueryPartMatchRewriter` does. A part that contains an `OPTIONAL_MATCH` clause SHALL keep every reading clause separate, each with its own predicate. Merging never crosses a part. The match predicate SHALL AND, in order, internal-ID equalities of rewritten self-loops, one `EQUALS` per inline property, then `WHERE`, each new predicate as the left operand. When a projection aggregates, grouping keys SHALL be every non-aggregate item extended by pattern internal IDs. Duplicate result column names SHALL be allowed.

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
After binding, the native `BoundStatementRewriter` steps SHALL run: label pruning by relationship connectivity (a pattern left with no tables plans to an empty result) and `ANY`-to-`STRING` resolution of projected untyped `NULL`. Label pruning SHALL skip `OPTIONAL_MATCH` clauses, as native `MatchClausePatternLabelRewriter` does. Every node and relationship reference reachable from the bound statement MUST carry the final pattern state.

#### Scenario: Final pattern state
- **WHEN** a bound LDBC regression statement is audited
- **THEN** every reference reflects variable reuse, the self-loop rewrite, and label pruning

#### Scenario: Optional clause keeps its labels
- **WHEN** an `OPTIONAL MATCH` pattern names a node label set that label pruning would narrow in a `MATCH`
- **THEN** the optional clause's nodes keep every bound table

### Requirement: Nullability rules
Nullability SHALL never change native typing. Properties and null literals are nullable; pattern internal IDs, non-null literals, `IS_NULL`, `IS_NOT_NULL`, `COUNT`, `COUNT_STAR`, and `EXISTS` and `COUNT` subqueries are not; comparisons, `CONTAINS`, `TO_DATE`, `AND`, `OR`, `NOT` and arithmetic are nullable when an input is; a `CASE` is nullable when any THEN or the ELSE is nullable or the ELSE is missing. A node or relationship first bound by an `OPTIONAL_MATCH` clause, its value, and its internal ID SHALL be nullable, and SHALL stay nullable in later clauses and parts that carry it.

#### Scenario: Count is non-null
- **WHEN** `MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)` is bound
- **THEN** the columns are `liked:BOOL, COUNT_STAR():INT64` and `COUNT_STAR()` is non-nullable

#### Scenario: Optional variables are nullable
- **WHEN** `MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b` is bound
- **THEN** the column types are unchanged, the internal ID and value of `a` are non-nullable, and the internal ID and value of `b` are nullable

#### Scenario: Subqueries are non-null
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN EXISTS { MATCH (b)-[:knows]->(c:Person) }, COUNT { MATCH (b)-[:knows]->(c:Person) }` is bound
- **THEN** both columns are non-nullable, although `b` is nullable

#### Scenario: Null tests and CASE
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL, CASE WHEN p.ID > 1 THEN 1 ELSE 0 END, CASE WHEN p.ID > 1 THEN 1 END` is bound
- **THEN** the first two columns are non-nullable and the third is nullable

### Requirement: Bind-time constant folding
Constant expressions SHALL fold at bind time through the scalar functions, giving the folded literal a fresh unique name under "Expression identity and unique names" and keeping the original rendering as its alias. Before folding, the binder SHALL simplify as native `simplifyExpression` does, except where the requirements "Simplification keeps the clause's aggregates" and "A constant empty needle binds as a null-preserving test" state otherwise: `AND`, `OR` and `NOT` with non-null Boolean literal operands, `CASE` alternatives with literal WHENs, and the arithmetic identities `x+0`, `0+x`, `x-0`, `x*1`, `1*x` and `x/1` when the result type equals the survivor's. A simplified-away operand SHALL NOT be evaluated. A folding error SHALL fail binding with the native message.

#### Scenario: Folded columns
- **WHEN** `RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL` is bound
- **THEN** the columns are `found:BOOL, LESS_THAN(1,2):BOOL, :BOOL`

#### Scenario: OR and NOT simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID > 1 OR true, false OR p.ID > 1, NOT NOT p.ID > 1, NOT true` is bound
- **THEN** each column has the expression, type and name native `v0.22.1` binds for it

#### Scenario: Simplified operand is not evaluated
- **WHEN** `MATCH (p:Person) WHERE p.ID / 0 = 1 OR true RETURN p.ID` is executed
- **THEN** no division error is raised, as in native

#### Scenario: Arithmetic identity
- **WHEN** `MATCH (p:Person) RETURN p.ID + 0, p.ID * 1, p.ID * 0` is bound
- **THEN** the first two bind to the property `p.ID` with the original renderings as aliases, and the third stays a multiplication

#### Scenario: Folding error
- **WHEN** `RETURN 1 / 0` and `RETURN 9223372036854775807 + 1` are bound
- **THEN** binding fails with native's `Runtime exception: Divide by zero.` and `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`

### Requirement: Registry version pinning
Comparisons and `COUNT` SHALL register every native overload, with overloads over unsupported types marked `UNIMPLEMENTED`. A committed native function-name list SHALL separate natively known functions (`LBJ-function-unsupported-builtin`) from unknown ones (native catalog message). `FunctionRegistry.VERSION` SHALL be pinned together with a fingerprint of every descriptor, every rewrite function set, and the name list, so any registry change fails the build until the version changes. Verifying the name list MUST NOT need the `ladybug/` checkout.

#### Scenario: Known but unsupported function
- **WHEN** `MATCH (p:Person) RETURN collect(p.firstName)` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

#### Scenario: Unbumped change
- **WHEN** a descriptor or a rewrite function set changes without a version bump
- **THEN** `./gradlew check` fails

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`XOR`, `NULL` row count, quantifier predicates that do not use their variable, the subquery positions of "Subquery exclusions", a simple `CASE` with a null-literal WHEN value); `LBJ-binder-unsupported-casts` (runtime casts other than casts among the integer, 128-bit, decimal and floating types and casts among `DATE` and the timestamp types, non-constant `DATE`, non-constant STRING to a timestamp type); `LBJ-binder-unsupported-types` (node and relationship values with a property that is not readable or needs a cast, values of undirected relationship patterns, path values over undirected patterns, path values whose segments declare one field name with different types, node and relationship values inside other values except graph lists and paths, comparisons, keys and list functions over path values, graph lists and graph values that are not pattern variables outside the functions this tranche admits); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types, recursive relationships and named paths inside a subquery). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound over an in-memory schema whose `Person` has a `POINTER` property `token`
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `token` and POINTER, because the path's node values include `Person`'s POINTER property, and never with `LBJ-binder-recursive-path`

#### Scenario: Cast outside the integer types
- **WHEN** `RETURN CAST('1' AS INT8)`, `RETURN CAST(1 AS STRING)`, `RETURN CAST('1.5' AS DOUBLE)`, `RETURN CAST(1.5 AS STRING)`, `RETURN to_double('1.5')`, `RETURN CAST('1.5' AS DECIMAL(4, 1))` or `RETURN to_int128('7')` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`, or with native's error where native rejects the cast at binding

#### Scenario: Timestamp casts that stay unsupported
- **WHEN** `MATCH (p:Person) RETURN CAST(p.firstName AS TIMESTAMP)`, `MATCH (p:Person) RETURN timestamp(p.firstName)` or `MATCH (p:Person) RETURN CAST(p.creationDate AS STRING)` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

### Requirement: Multi-part bound statement shape
A bound regular query SHALL be an ordered list of normalized single queries. Each one SHALL be an ordered list of normalized query parts, and each part SHALL hold its reading clauses, its projection body, and an optional projection-body predicate, as native `NormalizedQueryPart` does. A query without `WITH` and `UNION` SHALL bind to one single query with one part and no projection-body predicate. A query with `k` `WITH` clauses SHALL bind to one single query with `k + 1` parts, the last closed by `RETURN`.

#### Scenario: Single-part shape is unchanged
- **WHEN** any of the 30 benchmark queries is bound
- **THEN** the bound statement has one single query with one part, no projection-body predicate, and the binding golden is unchanged

#### Scenario: Parts per WITH
- **WHEN** a query with two `WITH` clauses, the second with a `WHERE`, is bound
- **THEN** it has three parts, only the second carries a projection-body predicate, and the statement result lists the `RETURN` columns

### Requirement: Scope save and restore
The binder SHALL be able to save the current variable scope and later restore it, as native `saveScope` and `restoreScope` do. A restored scope SHALL contain exactly the saved variables in insertion order. Variables added after the save MUST NOT resolve after the restore.

#### Scenario: Restore drops later variables
- **WHEN** the scope holds `p`, is saved, `q` is added, and the saved scope is restored
- **THEN** `p` resolves to the same expression as before and `q` fails with `Variable q is not in scope.`

#### Scenario: Saved scope is independent
- **WHEN** a scope is saved and the live scope is then cleared and refilled
- **THEN** restoring the saved scope yields its original variables and order

### Requirement: Exhaustive reading-clause dispatch
The binder SHALL bind each reading clause through an exhaustive dispatch over the closed set of reading-clause kinds. An unchecked cast to a specific clause kind MUST NOT occur. Adding a reading-clause kind MUST fail compilation at every dispatch site until that site handles it.

#### Scenario: Match clause dispatch
- **WHEN** a statement with two consecutive `MATCH` clauses is bound
- **THEN** both clauses bind through the dispatch and merge into one bound match clause, as before

### Requirement: Shared projection-body binding
The projection items, `DISTINCT`, grouping and aggregate analysis, `ORDER BY`, `SKIP`, and `LIMIT` of a `RETURN` SHALL be bound by one projection-body routine. That routine takes the clause kind as input, so a later `WITH` binds through the same routine. Results for `RETURN` SHALL be unchanged.

#### Scenario: Return binding unchanged
- **WHEN** the binder compatibility corpus and the binder examples are bound
- **THEN** every result, column name, and error equals the committed expectation

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` over every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE` and `FLOAT`, `AVG` over the same types, and `MIN` and `MAX` over `BOOL`, every integer type from `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`, `DATE`, each timestamp type, `INTERVAL`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM` over signed integers and `INT128`, `UINT128` for `SUM` over unsigned integers and `UINT128`, `DOUBLE` for `SUM` over the floating types, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` SHALL also bind over `DECIMAL` arguments, which native rejects, through two overloads registered after native's, so a `COUNT` argument-mismatch message lists `DISTINCT (DECIMAL) -> INT64` and `(DECIMAL) -> INT64` after native's overloads. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING`, and `INT64`, and only `COUNT` is non-nullable

#### Scenario: Integer-width aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT8` property, and `AVG`, `MIN` and `MAX` over a `UINT64` property
- **THEN** the item types are `INT128`, `DOUBLE`, `INT8`, `INT8`, `DOUBLE`, `UINT64` and `UINT64`

#### Scenario: Floating aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over a `FLOAT` property and over a `DOUBLE` property
- **THEN** the item types are `DOUBLE`, `DOUBLE`, `FLOAT` and `FLOAT`, then `DOUBLE`, `DOUBLE`, `DOUBLE` and `DOUBLE`

#### Scenario: SUM over an unsigned type
- **WHEN** `SUM` is bound over a `UINT8`, `UINT16`, `UINT32`, `UINT64` or `UINT128` argument
- **THEN** the item type is `UINT128`

#### Scenario: 128-bit aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT128` property and over a `UINT128` property
- **THEN** the item types are `INT128`, `DOUBLE`, `INT128` and `INT128`, then `UINT128`, `DOUBLE`, `UINT128` and `UINT128`

#### Scenario: No decimal aggregate
- **WHEN** `SUM`, `AVG`, `MIN` or `MAX` is bound over a `DECIMAL(18, 2)` property, and `COUNT` over the same property
- **THEN** the first four fail with native's argument-mismatch message recorded in the binder corpus, because native defines no such overload, and `COUNT` binds with type `INT64`, beyond native, which rejects it; the binder corpus records native's error with the `beyond-native` intent

#### Scenario: Timestamp aggregate types
- **WHEN** `MIN`, `MAX` and `COUNT` are bound over a property of each timestamp type, and `SUM` and `AVG` over a `TIMESTAMP` property
- **THEN** `MIN` and `MAX` have the property's type, `COUNT` has type `INT64`, and `SUM` and `AVG` fail with native's argument-mismatch message recorded in the binder corpus

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

#### Scenario: Interval aggregate types
- **WHEN** `MIN(n.i)`, `MAX(DISTINCT n.i)`, `COUNT(n.i)`, `SUM(n.i)` and `AVG(n.i)` are bound over an `INTERVAL` property
- **THEN** `MIN` and `MAX` return a nullable `INTERVAL`, `COUNT` a non-nullable `INT64`, and `SUM` and `AVG` fail with native's `did not receive correct arguments` message

### Requirement: The id function binds as native's rewrite
After overload matching, `id(x)` SHALL bind as native `v0.22.1`'s `ID` rewrite: a node or relationship pattern becomes its internal-ID expression (`INTERNAL_ID`, never null, column named by its native rendering). Any other argument becomes `STRUCT_EXTRACT(x, "_ID")`, bound like property access on a non-pattern value.

#### Scenario: Node identities compared
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE id(a) <> id(b) RETURN count(*)` runs over the `csr-deletes-db` data, whose live out-degrees are 6, 2, 1, 1 and 2
- **THEN** it returns `34`, the same count as `WHERE a <> b`, and the same query with `id(a) = id(b)` returns `12`

#### Scenario: id binds to the pattern's internal ID
- **WHEN** `MATCH (a:Person) RETURN id(a)` is bound
- **THEN** the single projection is the node's internal-ID property, typed `INTERNAL_ID` and not nullable, and the column name and type ID equal the captured native expectation

#### Scenario: Relationship identity
- **WHEN** `MATCH (a:Person)-[r:knows]->(b:Person) RETURN id(r)` runs
- **THEN** each row holds the relationship's internal ID, and the column name and type ID equal the captured native expectation

#### Scenario: Non-pattern argument follows STRUCT_EXTRACT
- **WHEN** `id(x)` is bound for a STRUCT argument that is not a node or relationship pattern
- **THEN** the outcome is exactly that of binding `STRUCT_EXTRACT(x, "_ID")`: `RETURN id({_ID: 7})` returns `7`, and `RETURN id({a: 1})` fails with native's `Binder exception: Invalid struct field name: _ID.`

### Requirement: The id function matches native's overloads
`id()` SHALL bind its arguments first, then match them against the overloads `(NODE)`, `(REL)` and `(STRUCT)` by native cast-cost matching. An argument list that matches no overload SHALL fail with native's "did not receive correct arguments" message. Its expected lines are the overload signatures, with no return type.

#### Scenario: Unsupported argument type
- **WHEN** `MATCH (a:Person) RETURN id(1)` is bound
- **THEN** binding fails with the captured native message `Function ID did not receive correct arguments:` that lists `(INT64)` as actual and `(NODE)`, `(REL)`, `(STRUCT)` as expected

#### Scenario: Wrong arity
- **WHEN** `MATCH (a:Person) RETURN id(a, a)` is bound
- **THEN** binding fails with the captured native argument-mismatch message for `ID`

### Requirement: Complete list and array query types
Binding SHALL preserve complete LIST/ARRAY types through properties, expressions and results. It SHALL admit projection and the declared list function subset only when every descendant is query-admitted. Constructors SHALL use pinned native child-type inference, including INT64 for untyped empty or all-null lists; a required runtime cast outside the current scalar subset SHALL retain the unsupported-cast diagnostic.

#### Scenario: Empty and null constructors
- **WHEN** `RETURN [], [NULL], [1,NULL], [[1],[2]], array_value(1,2)` is prepared
- **THEN** the complete types are LIST(INT64), LIST(INT64), LIST(INT64), LIST(LIST(INT64)) and ARRAY(INT64,2), with native result names

#### Scenario: Property mismatch across tables
- **WHEN** candidate tables disagree on a list's child type or an array's fixed size
- **THEN** binding applies the existing incompatible-property-type diagnostic rather than discarding type parameters

### Requirement: Declared list function tranche
The binder SHALL implement the enumerated list function families and their native aliases with native overload order, arity, child-type resolution and result types. RANGE SHALL be limited to the integer types from `INT8` to `UINT64` and `SERIAL`. Native-valid unlisted functions or overloads SHALL retain their stable unsupported diagnostic; a missing native overload SHALL retain the native mismatch diagnostic. LIST_CONCAT, LIST_APPEND and LIST_PREPEND over an `ARRAY` first argument SHALL return `LIST` of its child type, and a LIST_PREPEND mismatch SHALL name `LIST_PREPEND`; both are recorded divergences from native `v0.22.1` (corpus intent `beyond-native`), which keeps the `ARRAY` type with a wrong length and names `LIST_APPEND`. Such an `ARRAY` operand keeps the unsupported-cast diagnostic of "Complete list and array query types".

#### Scenario: Registered function families
- **WHEN** the implemented list families are enumerated
- **THEN** they include LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE, LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS, LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF, LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT, LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK, LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE, LIST_TRANSFORM and LIST_FILTER, with only native overloads over admitted types

#### Scenario: Range overloads
- **WHEN** RANGE is called with two or three INT64 arguments
- **THEN** it binds as LIST(INT64)

#### Scenario: Range over other integer widths
- **WHEN** RANGE is called with two or three arguments of one integer type `T` other than `INT64`, as in `RANGE(CAST(1 AS UINT8), CAST(5 AS UINT8))`
- **THEN** it binds as native does, with the result type recorded in the binder corpus, and returns native's values; RANGE over `INT128` keeps its unsupported status

#### Scenario: Element and slice result types
- **WHEN** extraction and slicing are bound over LIST(INT64) and ARRAY(STRING,2)
- **THEN** extraction returns the child type and slicing returns LIST of that child type, preserving native overloads

#### Scenario: Unsupported list additions
- **WHEN** LIST_REDUCE, LIST_SORT, COLLECT or an array numerical function is requested
- **THEN** it fails through its existing unsupported category without being advertised as implemented

#### Scenario: Prepend mismatch
- **WHEN** `MATCH (p:Person) RETURN list_prepend([p.ID], 'a')` is bound
- **THEN** binding fails with `Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[] and STRING.`, where native names `LIST_APPEND` (corpus `list-append-mismatch`, `beyond-native`, `native-failure: error-message`)

#### Scenario: Length-changing functions over arrays
- **WHEN** LIST_CONCAT, LIST_APPEND and LIST_PREPEND are bound by the list function binder over an `INT64[2]` first argument
- **THEN** each result type is `INT64[]`, and binding the same calls in a query fails with the unsupported-cast diagnostic of the `ARRAY` operand

### Requirement: Lexical list lambda binding
LIST_TRANSFORM and LIST_FILTER SHALL bind their lambda parameters to the input child type in a temporary lexical scope, with native arity checks. Captured outer expressions SHALL remain in the parent domain. LIST_FILTER SHALL require a BOOL body; LIST_TRANSFORM SHALL return LIST of the body's complete admitted type. A parameter name already in scope SHALL be rejected, as native does. Scope SHALL restore after success or failure.

#### Scenario: Captured outer value
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > n.threshold)` is bound with INT64 list and threshold properties
- **THEN** x denotes the list element, n.threshold denotes the current parent row and no lambda variable escapes into subsequent projections

#### Scenario: Nested lambda reusing a parameter name
- **WHEN** a nested list-transform lambda reuses its enclosing lambda's parameter name, as in `RETURN list_transform([[1]], x -> list_transform(x, x -> x))`
- **THEN** binding fails with native's `Binder exception: Variable x already exists.` and the binder scope is restored as before the outer lambda

#### Scenario: Unsupported body remains unsupported
- **WHEN** a lambda body needs a not-yet-implemented construct
- **THEN** it fails with that construct's existing stable diagnostic instead of extending a later change's scope

#### Scenario: Arithmetic lambda body
- **WHEN** `RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)` is bound and executed
- **THEN** it returns `[3, 5, NULL]` typed `LIST(INT64)`

#### Scenario: Query parameter in a lambda body
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > $min)` is bound and executed with `min` as an `INT64`
- **THEN** `$min` binds as a query parameter, not a lambda variable, and every row is filtered by the supplied value

#### Scenario: Query parameter in a quantifier body
- **WHEN** `RETURN all(x IN [1, 2] WHERE x > $p)` is bound and executed with `p` = 0 as an `INT64`
- **THEN** it returns `true`; native `v0.22.1` fails on a parameter in any lambda or quantifier body with an internal assertion, and Ladybug4j binds it instead

### Requirement: List comparison and key admission
The six comparisons, grouping, DISTINCT and COUNT SHALL admit query-supported LIST/ARRAY shapes using existing native nested equality, hashing and lexicographic comparison. Top-level null propagation and key null policy SHALL stay unchanged. Nested ORDER BY keys and nested MIN/MAX SHALL remain unsupported, while nested sort payloads remain supported.

#### Scenario: Nested null comparison
- **WHEN** lists [1,NULL] and [1,2] are compared
- **THEN** the first sorts lexicographically greater in a comparison expression, two [1,NULL] values compare equal and a null parent produces a null comparison

#### Scenario: Grouping and distinct
- **WHEN** repeated empty, null and null-element lists are grouped, counted or returned with DISTINCT
- **THEN** equal values share one key under the existing grouping null policy, COUNT(list) skips null parents and preserves multiplicity

#### Scenario: Unsupported order key
- **WHEN** ORDER BY uses a LIST or ARRAY key
- **THEN** binding rejects it before allocating sort state; ordering by a supported scalar while returning a list remains valid

### Requirement: Variable-length bounds
The binder SHALL bind a recursive relationship's bounds as native `bindVariableLengthRelBound` does: an empty upper bound becomes the maximum depth 30, and a lower bound of 0 is allowed. A lower bound above the upper bound and an upper bound above 30 MUST fail with the native messages. Bound texts that do not convert to an unsigned 32-bit integer MUST fail with the native conversion message.

#### Scenario: Default upper bound
- **WHEN** `MATCH (a:Person)-[:knows*]->(b:Person) RETURN count(*)` and `MATCH (a:Person)-[:knows*2..]->(b:Person) RETURN count(*)` are bound
- **THEN** their bounds are 1..30 and 2..30

#### Scenario: Inverted bounds
- **WHEN** `MATCH (a:Person)-[e:knows*3..2]->(b:Person) RETURN count(*)` is bound
- **THEN** binding fails with `Lower bound of rel e is greater than upperBound.`

#### Scenario: Upper bound above the maximum
- **WHEN** `MATCH (a:Person)-[e:knows*1..31]->(b:Person) RETURN count(*)` is bound
- **THEN** binding fails with `Upper bound of rel e exceeds maximum: 30.`

#### Scenario: Native messages are captured
- **WHEN** the binder compatibility corpus runs its variable-length entries, including an anonymous relationship with inverted bounds and a bound that overflows 32 bits
- **THEN** every message equals the one captured from native `v0.22.1`

### Requirement: Recursive relationship tables
A recursive relationship SHALL bind its relationship tables as a non-recursive one does: named types resolve in catalog order, and no type binds every relationship table. Its node tables SHALL be the union of every source and destination table of those relationship tables. The storage-direction rules for bwd-only and undirected patterns SHALL apply unchanged.

#### Scenario: Two relationship tables
- **WHEN** `MATCH (c:Comment)-[:replyOfComment|replyOfPost*1..3]->(m) RETURN count(*)` is bound
- **THEN** the recursive relationship holds both tables, and its node tables are `Comment` and `Post`

#### Scenario: Undirected over a single-direction table
- **WHEN** an undirected variable-length pattern matches a table stored in one direction only
- **THEN** binding fails with the native undirected storage-direction message

### Requirement: Path semantics come from the keyword
A recursive relationship without a type keyword SHALL bind as walk; `TRAIL` and `ACYCLIC` SHALL bind as trail and acyclic. No setting changes the default, as native's unused `recursive_pattern_semantic` does not.

#### Scenario: Keyword semantics
- **WHEN** the same pattern is bound without a keyword, with `TRAIL` and with `ACYCLIC`
- **THEN** the bound semantics are walk, trail and acyclic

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
A named path SHALL bind its variable to a path over the element's nodes and relationships. `length` SHALL bind as native's rewrite: a recursive relationship gives its INT64 path length, and a path gives its fixed relationship count plus its recursive lengths, combined with the `INT64` `+` overload in native order.

#### Scenario: Length of a variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..3]->(b:Person) RETURN length(p), count(*)` is bound
- **THEN** `length(p)` binds to the recursive relationship's INT64 length and the column name equals the one native `v0.22.1` reports

#### Scenario: Length of a fixed path
- **WHEN** `MATCH p = (a:Person)-[:knows]->(b:Person) RETURN length(p)` is bound
- **THEN** `length(p)` binds to the INT64 literal 1

#### Scenario: Length that needs addition
- **WHEN** `length(p)` is bound for a path with one fixed and one recursive relationship, and for a path with two recursive relationships
- **THEN** each binds to `+` expressions over the fixed count and the recursive lengths, with the expression shape and column name native `v0.22.1` reports

#### Scenario: Length of something else
- **WHEN** `length(a.firstName)` is bound
- **THEN** binding fails with the native function-signature mismatch message captured from `v0.22.1` (`Function LENGTH did not receive correct arguments:` with actual `(STRING)` and expected `(RECURSIVE_REL)`), because native's only `LENGTH` overload takes `RECURSIVE_REL`

### Requirement: Complete struct, map and union query types
Binding SHALL preserve complete STRUCT, MAP and UNION types, with field names, key and value types and members, through properties, expressions and results, and admit them under the recursive nested admission. Candidate tables disagreeing on any type parameter SHALL fail with the existing incompatible-property-type diagnostic.

#### Scenario: Constructor result types
- **WHEN** `RETURN {a: 1, b: 'x'}, map(['k'], [1]), union_value(n := 2), [{a: 1}, {a: 2}]` is prepared
- **THEN** the types are `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, `UNION(n INT64)` and `STRUCT(a INT64)[]`, with native result names

#### Scenario: A cast would be needed
- **WHEN** `RETURN [{a: 1}, {b: 2}]`, `RETURN {a: NULL} = {a: 1}` or `RETURN {a: 1} = {a: 'x'}` is prepared
- **THEN** binding fails with the stable unsupported-cast diagnostic, because native resolves each through a nested runtime cast

### Requirement: Struct field access
Property access on a STRUCT expression SHALL bind as `STRUCT_EXTRACT(expr, name)`. `STRUCT_EXTRACT` and `UNION_EXTRACT` SHALL take a STRING literal key, matched case-insensitively, and return the field's or member's complete type. Errors SHALL carry native messages. Property access on MAP, UNION or another non-pattern type SHALL keep native's expected-type message.

#### Scenario: Field access forms
- **WHEN** `RETURN {a: 1}.A, struct_extract({a: [1,2], b: {c: 1}}, 'b').c` is prepared
- **THEN** both bind as `STRUCT_EXTRACT` and return INT64 values

#### Scenario: Field access errors
- **WHEN** `RETURN {a: 1}.z`, `RETURN struct_extract({a: 1}, 1)`, `RETURN union_extract(union_value(a := 1), 'z')` and `RETURN map(['a'], [1]).a` are prepared
- **THEN** they fail with native's `Invalid struct field name: z.`, `Invalid struct field name: .`, `Invalid struct field name: z.` and the `has data type MAP(STRING, INT64) but (NODE,REL,STRUCT,ANY) was expected.` messages respectively

### Requirement: Declared struct, map and union function tranche
The binder SHALL implement `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`/`ELEMENT_AT`, `MAP_KEYS`, `MAP_VALUES`, `SIZE`/`CARDINALITY` over MAP, `UNION_VALUE`, `UNION_TAG` and `UNION_EXTRACT` with native overloads, arity, result types and bind errors. Other native-valid functions or overloads SHALL keep their stable unsupported diagnostic.

#### Scenario: Struct packing names
- **WHEN** `RETURN struct_pack(a := 1, b := 2)`, `RETURN struct_pack(1)` and `RETURN {a: 1, a: 2}` are prepared
- **THEN** the first returns `STRUCT(a INT64, b INT64)`, the second fails with `Cannot infer field name for 1.` and the third with `Found duplicate field a in STRUCT.`

#### Scenario: Map function types
- **WHEN** `MAP_EXTRACT`, `MAP_KEYS`, `MAP_VALUES` and `SIZE` are bound over `MAP(STRING, INT64)`
- **THEN** they return `INT64[]`, `STRING[]`, `INT64[]` and `INT64`, and `map_extract(map([1],[2]), 'x')` fails at prepare with native's `Runtime exception: Unmatched map key type and extract key type`

#### Scenario: Union function types
- **WHEN** `UNION_VALUE(5)`, `UNION_VALUE(k := 'z')`, `UNION_TAG` and `UNION_EXTRACT(u, 'y')` are bound over `UNION(x INT64, y STRING)` values
- **THEN** they return `UNION( INT64)` (one member with an empty name), `UNION(k STRING)`, `STRING` and `STRING`; `union_value(a := 1, b := 2)` fails with native's argument-mismatch message

#### Scenario: Union tag extraction
- **WHEN** `UNION_EXTRACT(u, 'tag')` is bound and executed over `UNION(x INT64, y STRING)` values
- **THEN** it returns native's `UINT16` result with the values native returns, recorded in the binder corpus

#### Scenario: Arguments native cannot resolve
- **WHEN** an untyped `NULL` is the struct, map or union argument of one of these functions, or the key argument of `MAP_EXTRACT`
- **THEN** binding either succeeds with the native result or, where pinned native `v0.22.1` crashes or reports an internal error, fails deterministically with the stable unsupported diagnostic recorded in the binder corpus

### Requirement: Struct, map and union comparison and keys
The six comparisons, grouping, DISTINCT, COUNT and COUNT(DISTINCT) SHALL admit query-supported STRUCT, MAP and UNION shapes, including inside lists, with native nested equality, hashing and ordering. Comparing different type IDs SHALL fail with native's type-mismatch message. ORDER BY over these types SHALL fail with native's message; MIN/MAX over them SHALL fail with native's argument-mismatch message.

#### Scenario: Struct comparison semantics
- **WHEN** `{a: 1, b: 'x'} = {a: 1, b: 'x'}`, `{a: 1} = {b: 1}`, `{a: 1, b: 2} = {b: 2, a: 1}`, `{a: 1} < {a: 2}` and `union_value(a := 1) = union_value(b := 1)` are evaluated
- **THEN** they return true, false, false, true and false

#### Scenario: Type mismatch
- **WHEN** `RETURN [1,2] = map([1],[2])` is prepared
- **THEN** it fails with native's `Binder exception: Type Mismatch: Cannot compare types INT64[] and MAP(INT64, INT64)`

#### Scenario: Grouping and distinct
- **WHEN** stored struct, map and union values with repeats, null parents, null fields and null union members are grouped, counted or returned with DISTINCT
- **THEN** equal values share one key, a null union and a valid union with a null member are different keys, and COUNT skips null parents

#### Scenario: Unsupported order key
- **WHEN** `MATCH (t:T) RETURN t.u ORDER BY t.u` is prepared over a UNION property
- **THEN** binding fails with native's `Cannot order by t.u. Order by UNION(x INT64, y STRING) is not supported.` before any sort state is allocated

### Requirement: Nested names below the top level stay unsupported
Two struct or union types that differ only in their own top-level field or member names SHALL compare as native `v0.22.1` does. Types whose names differ below the top level, in a comparison or between a map's key type and a `MAP_EXTRACT` key, SHALL fail with the stable unsupported-types diagnostic, although native binds them, because native's result then depends on which nested values are null.

#### Scenario: Names differing below the top level
- **WHEN** `RETURN [{a: 1}] = [{b: 1}]` or `RETURN map_extract(map([{a: 1}], [2]), {b: 1})` is prepared
- **THEN** binding fails with the stable unsupported-types diagnostic before planning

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
The `_LABEL` field SHALL bind as native's label rewrite: a STRING literal of the table name for a single-table variable, and native `LABEL(_ID, labels)` over the variable's internal ID and a STRING list literal indexed by table ID for several tables, with unique names of native's forms under "Expression identity and unique names". A relationship's label SHALL be its relationship group name. The user functions `label` and `labels` SHALL keep the unsupported-builtin diagnostic.

#### Scenario: Labels of several tables
- **WHEN** `MATCH (a:P)-[r]->(b) RETURN r` is evaluated over relationships of two groups
- **THEN** each row's `_LABEL` is the name of the group that stores it

#### Scenario: User label function
- **WHEN** `MATCH (n:P) RETURN label(n)` is prepared
- **THEN** it fails with `LBJ-function-unsupported-builtin`

### Requirement: Value properties outside query support
A node or relationship value SHALL fail binding with `LBJ-binder-unsupported-types`, naming the variable, property and type, when any of its properties has a type outside top-level graph value admission, has the unmappable combined type `ANY`, or is declared by some bound table with a type different from the combined type, because that table's values would need a runtime cast.

#### Scenario: Unreadable property
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over an in-memory schema whose `Person` has a `token POINTER` property
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `p`, `token` and POINTER, while `MATCH (p:Person) RETURN p.firstName` still binds

#### Scenario: Timestamp property is readable
- **WHEN** `MATCH (p:Person) RETURN p` is prepared over the benchmark schema, whose `Person` has a `creationDate TIMESTAMP` property
- **THEN** it binds, and the node value's fields include `creationDate` typed `TIMESTAMP`

#### Scenario: Property needing a cast
- **WHEN** `MATCH (n:P:M) RETURN n` is prepared where `P.name` is STRING and `M.name` is INT64
- **THEN** it fails with `LBJ-binder-unsupported-types` naming `name`, because native's combined STRING type would cast `M`'s INT64 values

#### Scenario: Interval property is readable
- **WHEN** `MATCH (n:T) RETURN n` is bound over a table with an `INTERVAL` property
- **THEN** the node value binds with the `INTERVAL` field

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
A node or relationship value nested in another expression's value (`[n]`, `{a: n}`, a list function argument other than a graph list this tranche admits), a relationship value of an undirected pattern, and `COLLECT` SHALL fail before planning with the stable unsupported diagnostic: `LBJ-binder-unsupported-types` for the first two and `LBJ-function-unsupported-builtin` for `COLLECT`.

#### Scenario: Unsupported graph value uses
- **WHEN** `MATCH (n:P) RETURN [n]`, `MATCH (n:P) RETURN {a: n}`, `MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r` and `MATCH (n:P) RETURN collect(n)` are prepared
- **THEN** the first three fail with `LBJ-binder-unsupported-types` and the fourth with `LBJ-function-unsupported-builtin`, each before planning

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
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1`, `MATCH (a:Person) WITH a, COUNT(*) RETURN a` or `MATCH (a:Person) WITH a.firstName CONTAINS '' RETURN 1` is bound
- **THEN** binding fails with `Binder exception: Expression in WITH must be aliased (use AS).` and the span of the first unaliased item; a bind-time rewrite that native does not make leaves the item unaliased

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

#### Scenario: Carried aggregate in a later ORDER BY
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c RETURN a.ID ORDER BY c` is bound
- **THEN** it binds, and the order key resolves to the first part's projected aggregate column instead of failing with "Cannot evaluate expression with type AGGREGATE_FUNCTION."

#### Scenario: Expression over a carried aggregate
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c + 1 AS d RETURN a.ID ORDER BY d` is bound
- **THEN** it binds, and `d` resolves to the second part's projected column

#### Scenario: Carried aggregate in a later WHERE
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c WHERE c > 1 RETURN a.ID` is bound
- **THEN** it binds, and the predicate reads the carried column

#### Scenario: Aggregate that is not carried
- **WHEN** `MATCH (a:Person) RETURN a.ID ORDER BY COUNT(*)` is bound
- **THEN** binding fails with "Cannot evaluate expression with type AGGREGATE_FUNCTION.", as native does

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

### Requirement: Optional match clauses bind like match clauses
An `OPTIONAL_MATCH` clause SHALL bind through the same path as `MATCH`, as native `bindMatchClause` does: pattern, then WHERE, then the self-loop and inline-property rewrites ANDed into the clause's own predicate. Its new variables SHALL enter the scope, and names already in scope SHALL be reused. Native raises no binder error specific to optional matches, and Ladybug4j SHALL add none beyond its exclusions.

#### Scenario: Bound optional clause
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is bound
- **THEN** the final part holds two reading clauses in source order: the `MATCH` with no predicate, and the `OPTIONAL_MATCH` whose predicate is `b.ID > 3` and whose graph reuses `a`

#### Scenario: Inline property in an optional pattern
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person {ID: 3}) WHERE b.ID > 1 RETURN b.ID` is bound
- **THEN** the optional clause's predicate ANDs the inline `EQUALS` before the WHERE, as for `MATCH`

#### Scenario: Optional variable used later
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the third clause reuses the node `b` of the optional clause

#### Scenario: Unknown variable in an optional WHERE
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 RETURN a.ID` is bound
- **THEN** binding fails with `Variable z is not in scope.` and the span of `z`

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

### Requirement: Subquery expressions bind as native does
A subquery expression SHALL bind as native `bindSubqueryExpression` does: save the scope, bind the pattern, then the WHERE, then apply the self-loop and inline-property rewrites into the subquery's predicate, then restore the scope. Its type SHALL be `BOOL` for `EXISTS` and `INT64` for `COUNT`. It SHALL carry its query graph collection, its predicate, a `COUNT_STAR` aggregate, and a projection expression: that aggregate for `COUNT`, and that aggregate `> 0` for `EXISTS`.

#### Scenario: Exists subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID` is bound
- **THEN** the predicate is a `BOOL` subquery expression whose graph reuses `a`, whose predicate is `b.ID > 3`, and whose projection is `COUNT_STAR() > 0`

#### Scenario: Count subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is bound
- **THEN** the column `n` is a non-nullable `INT64` subquery expression whose projection is its `COUNT_STAR` aggregate

#### Scenario: Pattern expression
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->(:Person {ID: 3}) RETURN a.ID` is bound
- **THEN** it binds as the equivalent `EXISTS` subquery, with the inline `EQUALS` as the subquery's predicate

#### Scenario: Unknown variable inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 } RETURN a.ID` is bound
- **THEN** binding fails with `Variable z is not in scope.` and the span of `z`

### Requirement: Subquery scope
Variables in scope before a subquery SHALL be reused inside it, which makes them correlated. Variables a subquery introduces SHALL be visible only inside it, including in nested subqueries, and MUST NOT resolve after it. A nested subquery SHALL see the variables of every enclosing subquery.

#### Scenario: Inner variable does not leak
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN b.ID` is bound
- **THEN** binding fails with `Variable b is not in scope.`

#### Scenario: Nested subquery sees the enclosing subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) WHERE c.ID <> a.ID } } RETURN a.ID` is bound
- **THEN** the inner subquery's graph reuses `b` of the outer subquery, and its predicate reads `a` of the query

### Requirement: Subquery names
A subquery expression's unique name SHALL have native's form, built from its raw name, and its projection expression SHALL carry the same unique name. The subquery's `COUNT_STAR` aggregate and, for `EXISTS`, the literal `0` SHALL get their own unique names under "Expression identity and unique names"; their numbers need not follow native's counter order. An unaliased projected subquery SHALL be named by its raw text, as native does.

#### Scenario: Native column name
- **WHEN** `MATCH (a:Person) RETURN EXISTS { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** the column name and type equal the binder corpus entry captured from native `v0.22.1`

### Requirement: Subquery exclusions
A subquery SHALL fail while binding, after its children bind so that a native error inside them takes precedence: with `LBJ-binder-unsupported-patterns` when it contains a recursive relationship or a named path; with `LBJ-binder-unsupported-expressions` when it appears in the WHERE of an `OPTIONAL_MATCH` clause, inside a lambda or quantifier body, or in an `ORDER BY` key that is not a projected column.

#### Scenario: Recursive relationship inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows*1..2]->(b:Person) } RETURN a.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Subquery in an optional WHERE
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH (b)-[:knows]->(c:Person) } RETURN b.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions`

#### Scenario: Subquery in an ORDER BY key
- **WHEN** `MATCH (a:Person) RETURN a.ID ORDER BY COUNT { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** it fails with `LBJ-binder-unsupported-expressions`, while ordering by the alias of a projected subquery binds

#### Scenario: Empty alias is not a pattern variable
- **WHEN** an anonymous node or relationship binds while the scope holds an unaliased projection item under the empty name, as in the `ORDER BY` query above
- **THEN** the pattern does not resolve to that item, unlike native `v0.22.1`, which fails with `Binder exception: a.ID has data type INT64 but REL was expected.`; Ladybug4j does not port that collision

### Requirement: OR and IS NULL bind as native does
`OR` SHALL bind as native `bindBooleanExpression` does: each operand goes through the implicit cast to `BOOL`, the type is `BOOL`, and the unique name is `OR(` left `,` right `)`. `IS NULL` SHALL bind as native `bindNullOperatorExpression` does, as `IS_NULL` over its operand with an untyped null retyped to `BOOL`.

#### Scenario: OR over comparisons
- **WHEN** `MATCH (p:Person) WHERE p.ID = 1 OR p.ID = 2 RETURN p.ID` is bound
- **THEN** the predicate is an `OR` function expression of type `BOOL` over both comparisons, named as native names it

#### Scenario: OR over a non-Boolean operand
- **WHEN** `MATCH (p:Person) RETURN p.ID OR true` is bound
- **THEN** binding fails with native's `Expression p.ID has data type INT64 but expected BOOL. Implicit cast is not supported.` message

#### Scenario: IS NULL column name
- **WHEN** `MATCH (p:Person) RETURN p.ID IS NULL` is bound
- **THEN** the column is `IS_NULL(p.ID):BOOL`, as native names it

### Requirement: Arithmetic overloads resolve as native does
`+`, `-`, `*`, `/`, `%`, `^` and `NEGATE` SHALL register every native `v0.22.1` overload in native order and resolve by native cast-cost matching. The overloads that other requirements of this capability and expression/scalar-engine name are implemented, and `*` also registers `(INTERVAL, INT64)` and `(INT64, INTERVAL)` after every native overload. A resolved overload that is not implemented SHALL fail with a stable unsupported diagnostic after its arguments are bound. A failed match SHALL fail with native's message, including native's `+` message when the string overload wins for non-string inputs.

#### Scenario: INT64 arithmetic
- **WHEN** `MATCH (p:Person) RETURN p.ID + 1, p.ID % 7, -p.ID` is bound
- **THEN** the columns are `INT64`, named `+(p.ID,1)`, `%(p.ID,7)` and `NEGATE(p.ID)` as native names them

#### Scenario: Unimplemented overloads
- **WHEN** `p.firstName + "x"`, `p.birthday + 1`, `p.ID ^ 2` and `p.ID + 9223372036854775808` are bound
- **THEN** each resolves the overload native resolves, then fails with a stable unsupported diagnostic, never with a native error and never by executing

#### Scenario: Mismatch messages
- **WHEN** `true - 1` and `true + 1` are bound
- **THEN** the first fails with native's `Function - did not receive correct arguments:` message and the second with native's `Cannot match a built-in function for given function +(BOOL,INT64).` message, each listing native's signatures

#### Scenario: Date difference is implemented
- **WHEN** `p.birthday - p.birthday` is bound
- **THEN** it resolves native's `(DATE, DATE) -> INT64` overload and is executable

### Requirement: CASE binds as native does
`CASE` SHALL bind as native `bindCaseExpression` does: the result type from native data-type combination over the THENs and the ELSE, falling back to the last THEN's type; a missing ELSE as a null of the result type; each searched WHEN cast to `BOOL`; each simple WHEN value cast to the operand's type and compared with `EQUALS`, a null-literal WHEN value included under "A null WHEN value in a simple CASE matches nothing"; and unique names under "Expression identity and unique names".

#### Scenario: Result type with a null branch
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE NULL END` is bound
- **THEN** the column type is `INT64` and the column name equals native's

#### Scenario: Asymmetric result types
- **WHEN** `CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END` and `CASE WHEN p.ID > 1 THEN 1 ELSE 'a' END` are bound
- **THEN** the first is typed `STRING` as native types it, or fails with the unsupported-cast diagnostic where native's cast of the ELSE happens at runtime, and the second fails with native's `Expression a has data type STRING but expected INT64. Implicit cast is not supported.` message

#### Scenario: Simple form
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` is bound
- **THEN** each alternative's condition is `EQUALS(p.ID, <value>)`, the type is `STRING`, and the column name equals native's

#### Scenario: Unique names
- **WHEN** a statement with a `CASE` followed by a literal is bound twice
- **THEN** every unique name, including the literal's, is the same in both bindings and distinct from the unique name of every other non-equal expression of the statement, and every column name equals native's

### Requirement: Parameter binding
A parameter expression SHALL bind to a bound parameter whose type is the type of its supplied value: `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `STRING`, `BLOB`, `UUID`, a list typed as native `lbug_value_create_list` types it (change 156.3: a list's element type is the maximum of its elements' types, where `STRING` absorbs any other type at that list, `INT64` widens to `DOUBLE`, and a list whose leaf type stays unknown is a list of `STRING`), or `ANY` for an untyped null. Its unique name and its unaliased column name SHALL be native's `$<name>`. Every occurrence of one name in a statement SHALL denote the same parameter, also inside `WITH` parts and subqueries.

#### Scenario: Typed parameter in a comparison
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the comparison binds the `INT64` equality overload over the property and the parameter, with no cast

#### Scenario: Column name and type
- **WHEN** `RETURN $x, $x AS y` is bound with `x` as a `DATE`
- **THEN** the columns are `$x` and `y`, both typed `DATE`

#### Scenario: Narrow parameter widens to its context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an `INT8`
- **THEN** the parameter keeps type `INT8` and the comparison binds over `CAST($id, INT64)`, as native does

#### Scenario: Floating parameter in an integer context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $x RETURN a.ID` is bound with `x` as a `DOUBLE`
- **THEN** the comparison binds the `DOUBLE` overload over `CAST(a.ID, DOUBLE)` and the parameter, as native does

#### Scenario: Timestamp parameter in a comparison
- **WHEN** `MATCH (p:Person) WHERE p.creationDate > $t RETURN p.ID` is bound with `t` as a `TIMESTAMP_TZ`
- **THEN** the parameter keeps type `TIMESTAMP_TZ` and the comparison binds over `CAST($t, TIMESTAMP)`, as native does

#### Scenario: Untyped null takes its type from context
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is bound with `id` as an untyped null
- **THEN** the parameter takes type `INT64` from the comparison, as native's static cast of a null parameter does, and the query returns no rows

#### Scenario: Parameter inside a subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = $id } RETURN a.ID` is bound with `id` as an `INT64`
- **THEN** the subquery's comparison refers to the same parameter as any other `$id` of the statement

#### Scenario: Ill-typed parameter
- **WHEN** a parameter's supplied type has no implicit cast to the type its context needs, as a `STRING` `id` in `RETURN [1, $id]` or a `BOOL` `id` in `a.ID = $id`
- **THEN** binding fails with native's message for that context, recorded in the binder corpus

#### Scenario: Parameter that needs a runtime cast
- **WHEN** a parameter's context needs a runtime cast outside the integer and floating types, as a `STRING` `id` in `a.ID = $id`, which native binds as a comparison over `CAST($id, INT64)`
- **THEN** binding fails with the unsupported-casts diagnostic, as the same context does with a literal

#### Scenario: Interval parameter
- **WHEN** `MATCH (n:T) WHERE n.i > $p RETURN n.i` is bound with `p` an `INTERVAL` value
- **THEN** the parameter has type `INTERVAL`, and the comparison resolves to the `INTERVAL` overload without a cast

#### Scenario: List parameter
- **WHEN** `UNWIND $p AS x RETURN x` is bound with `p` as the list `[1, null, 3]`, and `RETURN $p` with `[2.5, "a", true, 7]`
- **THEN** `x` is an `INT64` column of 1, null and 3, and `$p` is a `STRING[]` of `2.500000`, `a`, `True` and `7`

### Requirement: Parameters are never constant
A bound parameter SHALL NOT be a constant for folding, simplification or any rewrite that reads a value. Only `SKIP`/`LIMIT` read a parameter's value at binding. Except for those, the bound statement SHALL depend on parameter names and types only.

#### Scenario: No folding over a parameter
- **WHEN** `RETURN $a + 1` is bound with `a` = 1 as `INT64`
- **THEN** the projection is the `+` function over the parameter and the literal, with column name `+($a,1)`, not a folded literal

#### Scenario: No simplification over a parameter
- **WHEN** `MATCH (a:Person) WHERE $flag AND a.ID > 0 RETURN a.ID` is bound with `flag` = true as `BOOL`
- **THEN** the `AND` keeps both operands

#### Scenario: Binding is value independent
- **WHEN** one statement without parameter `SKIP`/`LIMIT` is bound twice with different values of the same types
- **THEN** the two bound statements are equal

### Requirement: Missing and unused parameters
A parameter without a supplied value SHALL fail binding with native's `Parameter <name> not found.` naming the first such parameter in source order. A supplied value that no parameter of the statement uses SHALL be ignored, as native does.

#### Scenario: Missing parameter
- **WHEN** `MATCH (a:Person) WHERE a.ID = $n RETURN a.ID` is bound without a value for `n`
- **THEN** binding fails with the message recorded in the binder corpus for native's `Parameter n not found.`

#### Scenario: Several missing parameters
- **WHEN** `RETURN $b, $a` is bound without values
- **THEN** the failure names `b`

#### Scenario: Unused value
- **WHEN** `RETURN $a` is bound with values for `a` and `z`
- **THEN** binding succeeds and `z` is ignored

### Requirement: Parameter corpus entries
The binder compatibility corpus SHALL hold entries that bind with parameter values, each value with its native type. The fixture generator SHALL pass them to the released `liblbug` through the C API's typed bind functions, and the corpus test SHALL bind them with the same values.

#### Scenario: Native parameter captures
- **WHEN** the binder corpus test runs the parameter entries
- **THEN** every column name, column type and error message equals the `v0.22.1` capture

### Requirement: Beyond-native corpus entries
A `beyond-native` corpus entry SHALL record a query on which Ladybug4j departs from native `v0.22.1` on purpose, of one of these kinds: native fails internally (a crash, an internal error or an assertion); native rejects a query that Ladybug4j binds as a deliberate extension that its owning requirement records; or native answers with a native defect, a result that native itself accepts as a bug or that depends on batch composition or input order, which the owning requirement records as a divergence. Its `native-failure` field SHALL name the kind: `crash`, `internal-error`, `assertion`, `binder-error`, `defect`, `error-message`, `wraps` or `overflow-error`, as requirement "Beyond-native native-failure kinds" defines them. The entry SHALL record native's outcome, which is `bound` for a native defect. The corpus test SHALL require Ladybug4j to bind the query, except as requirement "Rejecting beyond-native entries" states, and unit tests SHALL pin its result.

#### Scenario: Beyond native
- **WHEN** the corpus test runs the entry for a parameter in a lambda body
- **THEN** the recorded native outcome is the internal assertion, and Ladybug4j binds the query

#### Scenario: Native defect
- **WHEN** the corpus test runs the entry `case-null-when-simple`
- **THEN** the recorded native outcome is `bound`, Ladybug4j binds the query, and the owning requirement "A null WHEN value in a simple CASE matches nothing" records the divergence

#### Scenario: Defective native message
- **WHEN** the corpus test runs the entry `list-append-mismatch`
- **THEN** the recorded native outcome is the `LIST_APPEND` binder error, and Ladybug4j fails with a binder error whose message differs from native's

#### Scenario: Wrapped native value
- **WHEN** the corpus test runs the entry `int-width-arith-folded`
- **THEN** the recorded native outcome is `bound`, and Ladybug4j fails with `Overflow exception: Value 0 - 5 is not within UINT8 range.`

#### Scenario: Native overflow of a representable value
- **WHEN** the corpus test runs the entry `float-cast-fold-overflow-uint32`
- **THEN** the recorded native outcome is the overflow error for `CAST(-0.5 AS UINT32)`, and Ladybug4j binds the query

### Requirement: Integer implicit casts follow the native cost table
Implicit casts between integer types SHALL follow native `v0.22.1` `getCastCost`, which only widens, and the common type of two integer types SHALL be native's `tryGetMaxLogicalType` result, including its argument-order dependence for `SERIAL` and `INT64`. Each operand whose type differs from the chosen type SHALL be wrapped in a runtime cast, rendered as native renders it.

#### Scenario: Narrow column compared with a literal
- **WHEN** `MATCH (n:T) WHERE n.i8 = 1 RETURN n.i8` is bound with an `INT8` property `i8`
- **THEN** the comparison binds the `INT64` overload over `CAST(n.i8, INT64)` and the literal, and the literal is not narrowed

#### Scenario: Mixed-sign common types
- **WHEN** an `INT8` is compared with a `UINT8`, an `INT32` with a `UINT32`, and a `UINT32` with an `INT64`
- **THEN** the comparisons bind over `INT16`, `INT64` and `INT64` operands respectively, with casts only on the operands of a different type

#### Scenario: No implicit narrowing
- **WHEN** `RANGE(n.i8, n.id)` is bound with an `INT8` `i8` and an `INT64` `id`
- **THEN** binding selects the `SERIAL` overload as native does, casting `n.i8` and `n.id` to `SERIAL` and never to a type narrower than an argument, and the result type is `LIST(SERIAL)`, as the binder corpus records

#### Scenario: Common type outside the query types
- **WHEN** a `UINT64` property is compared with an `INT64` literal, or added to one
- **THEN** the native common type is `INT128`, both operands are cast to `INT128`, and the result type of the addition is `INT128`, as the binder corpus records

### Requirement: Integer arithmetic result types follow native overload selection
Arithmetic over two different integer types SHALL bind the overload native selects by summed cast cost and registration order, so its result type equals native's, including the `SERIAL` overload that native selects when a narrower integer meets an `INT64`. Identity simplification SHALL apply only when the result type equals the operand type, as native does.

#### Scenario: Narrow plus INT64
- **WHEN** `MATCH (n:T) RETURN n.i8 + 1, n.u32 * 2, n.i16 + n.i8` is bound
- **THEN** each item's type and column name equal the native capture recorded in the binder corpus

#### Scenario: Identity over a narrow type
- **WHEN** `MATCH (n:T) RETURN n.i8 + 0` is bound
- **THEN** the expression is simplified only if native's result type for it is `INT8`, and its column name equals native's

### Requirement: Explicit integer casts
`CAST(x AS T)`, `CAST(x, 'T')` and the functions `TO_INT8`, `TO_INT16`, `TO_INT32`, `TO_INT64`, `TO_UINT8`, `TO_UINT16`, `TO_UINT32`, `TO_UINT64` and `TO_SERIAL` SHALL bind when the source and the target are integer types from `INT8` to `UINT64` or `SERIAL`, with native result types and names. A cast to the source's own type SHALL bind as native does. A constant argument SHALL fold at binding, and a value outside the target range SHALL fail with native's overflow message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.id AS INT8), to_uint16(n.i8)` is bound
- **THEN** the items are typed `INT8` and `UINT16` with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300 AS INT8)` and `RETURN CAST(-1 AS UINT32)` are bound
- **THEN** binding fails with `Overflow exception: Value 300 is not within INT8 range` and `Overflow exception: Value -1 is not within UINT32 range`, as native does

#### Scenario: Unknown type name
- **WHEN** `RETURN CAST(1 AS TINYINT)` is bound
- **THEN** binding fails with native's message for an unknown type name

### Requirement: Integer-width corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with a property of every integer type and a `SERIAL` primary key: column names and types of each property, of each implicit-cast comparison, of mixed-width arithmetic, of explicit casts and `TO_*` functions, of the aggregates over each width, of RANGE over each width and of `UNION_EXTRACT(u, 'tag')`; native folding errors of out-of-range casts; and each typed parameter bind (`INT8` to `UINT64`) through the C API.

#### Scenario: Native integer captures
- **WHEN** the binder corpus test runs
- **THEN** every integer-width entry's names, types and values or errors equal the native captures, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries", and entries Ladybug4j rejects name their stable unsupported diagnostic

### Requirement: Floating implicit casts follow the native cost table
Implicit casts into `FLOAT` and `DOUBLE` SHALL follow native `v0.22.1` `getCastCost`: every integer type and `SERIAL` casts to both, `FLOAT` casts to `DOUBLE`, and no implicit cast leaves `DOUBLE` or goes from a floating type to an integer type. The common type of a floating and another numeric type SHALL be native's `tryGetMaxLogicalType` result, and each operand of a different type SHALL be wrapped in a runtime cast rendered as native renders it.

#### Scenario: Integer column compared with a double literal
- **WHEN** `MATCH (n:T) WHERE n.i64 > 1.5 RETURN n.i64` is bound with an `INT64` property `i64`
- **THEN** the comparison binds the `DOUBLE` overload over `CAST(n.i64, DOUBLE)` and the literal

#### Scenario: Integer meets FLOAT
- **WHEN** `MATCH (n:T) RETURN n.i64 + n.f, n.u64 = n.f` is bound with an `INT64` `i64`, a `UINT64` `u64` and a `FLOAT` `f`
- **THEN** both bind over `FLOAT` operands, as native's common type of an integer and `FLOAT` is `FLOAT`, and the sum is typed `FLOAT`

#### Scenario: FLOAT meets DOUBLE
- **WHEN** `MATCH (n:T) RETURN n.f * n.d, n.f < 0.5` is bound with a `FLOAT` `f` and a `DOUBLE` `d`
- **THEN** both bind over `CAST(n.f, DOUBLE)` and a `DOUBLE` operand, and the product is typed `DOUBLE`

#### Scenario: No implicit narrowing from floating types
- **WHEN** a `DOUBLE` value is passed where only an integer or `FLOAT` overload exists, as in `RANGE(1.5, 3)`
- **THEN** binding fails with native's message for that call, recorded in the binder corpus

### Requirement: Explicit floating casts
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_FLOAT`, `TO_DOUBLE` and the integer `TO_*` functions SHALL bind, with native result types and names, when one of source and target is `FLOAT` or `DOUBLE` and the other is numeric other than `DECIMAL` and the 128-bit types. A constant argument SHALL fold at binding, an `INT128` constant included, and a value outside an integer target's range SHALL fail with native's overflow message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.d AS INT32), to_float(n.i8), CAST(n.f, 'DOUBLE')` is bound
- **THEN** the items are typed `INT32`, `FLOAT` and `DOUBLE` with native's column names

#### Scenario: Floating type names
- **WHEN** `CAST(1 AS REAL)`, `CAST(1 AS FLOAT4)` and `CAST(1, 'float8')` are bound
- **THEN** they resolve to `FLOAT`, `FLOAT` and `DOUBLE`, as native's type-name parser does

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300.5 AS INT8)`, `RETURN CAST(-0.6 AS UINT32)` and `RETURN CAST(-0.5 AS UINT32)` are bound
- **THEN** the first two fail with native's overflow messages for those values and targets, recorded in the binder corpus, and the third folds to the `UINT32` 0, where native fails (corpus `float-cast-fold-overflow-uint32`, `beyond-native`)

#### Scenario: Wide integer constant to a floating type
- **WHEN** `RETURN CAST(170141183460469231731687303715884105727 AS DOUBLE)` is bound
- **THEN** the item is a `DOUBLE` constant equal to native's conversion of that value

### Requirement: Floating-type corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with `FLOAT`, `DOUBLE` and integer properties: column names, unique names and types of each floating property, of `DOUBLE` literals, of each implicit-cast comparison and of mixed arithmetic, of `^`, of explicit casts and `TO_FLOAT`/`TO_DOUBLE`, and of the aggregates over each floating type; native folding errors of out-of-range casts; and each typed `FLOAT` and `DOUBLE` parameter bind through the C API.

#### Scenario: Native floating captures
- **WHEN** the binder corpus test runs
- **THEN** every floating-type entry's names, types and values or errors equal the native captures, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries", and entries Ladybug4j rejects name their stable unsupported diagnostic

### Requirement: Decimal type names
A cast target written `DECIMAL(p, s)` or `NUMERIC(p, s)`, in `CAST(x AS T)` or in the string form `CAST(x, 'T')`, SHALL bind to `DECIMAL(p, s)`, and a bare `DECIMAL` or `NUMERIC` to `DECIMAL(18, 3)`, as native's type parser does. A precision outside 1 to 38, a scale above the precision, or one parameter only SHALL fail at binding with native's message.

#### Scenario: Parameterized and default decimals
- **WHEN** `CAST(1 AS DECIMAL(10, 2))`, `CAST(1, 'NUMERIC(4,1)')` and `CAST(1 AS DECIMAL)` are bound
- **THEN** their types are `DECIMAL(10, 2)`, `DECIMAL(4, 1)` and `DECIMAL(18, 3)`, with the column names the binder corpus records

#### Scenario: Invalid decimal types
- **WHEN** `CAST(1, 'DECIMAL(39, 0)')`, `CAST(1, 'DECIMAL(5, 6)')` and `CAST(1, 'DECIMAL(5)')` are bound
- **THEN** each fails with native's message for that error, recorded in the binder corpus

### Requirement: Exact numeric implicit casts follow the native cost table
Implicit casts SHALL follow native's cost table: every integer type up to 64 bits casts to `INT128` (cost 103), `DECIMAL` (104), `DOUBLE` (105) and `FLOAT` (110); `INT128` casts only to `DECIMAL`, `DOUBLE` and `FLOAT`, and `DECIMAL` only to `DOUBLE` and `FLOAT`. Nothing casts implicitly to `UINT128`, and `UINT128` to no numeric type.

#### Scenario: Integer argument to a decimal overload
- **WHEN** `n.d + n.i32` is bound with `d` a `DECIMAL(9, 2)` and `i32` an `INT32`
- **THEN** the integer operand is cast to the decimal type native chooses, and the selected overload and casts equal the binder corpus capture

### Requirement: Exact numeric common types
Common types SHALL be native's `tryGetMaxLogicalType`: two decimals give scale `max(s1, s2)` and precision `max(p1 − s1, p2 − s2) + scale`; a decimal and an integer give `DECIMAL(max(d + s, p), s)`, where `d` is the integer type's digit count (3, 5, 10, 19 or 20); a precision above 38, or a decimal with a floating or 128-bit operand, gives `DOUBLE`. A comparison of two exact operands whose common type is `DOUBLE` follows requirement "Exact comparisons of mismatched exact types" instead.

#### Scenario: Decimal comparisons across scales
- **WHEN** a `DECIMAL(10, 2)` property is compared with a `DECIMAL(12, 4)` property and with an `INT32` property
- **THEN** the first comparison binds over `DECIMAL(12, 4)` with a cast on the first operand, and the second over `DECIMAL(12, 2)` with casts on both operands

#### Scenario: Common types that become DOUBLE
- **WHEN** a `DECIMAL(38, 20)` is compared with an `INT64`, a `DECIMAL(18, 2)` with a `DOUBLE`, and a `DECIMAL(18, 2)` with an `INT128`
- **THEN** the first binds `EQUALS(n.g,CAST(n.i64, INT128))`, the second the `DOUBLE` overload over a `DOUBLE` cast of the decimal, and the third `EQUALS(CAST(n.s2, DECIMAL(38, 2)),n.h)`, and the binder corpus records native's `DOUBLE` bindings of the first and third as `beyond-native`

#### Scenario: 128-bit common types
- **WHEN** an `INT64` is compared with an `INT128`, and an `INT128` with a `UINT128`
- **THEN** the first binds over `INT128`, as native does, and the second compares `n.h` and `n.u` exactly without casts, where native binds over `DOUBLE`

#### Scenario: UINT128 without a common type
- **WHEN** a `UINT128` property is compared with a `UINT64` property
- **THEN** binding fails with native's message for that comparison, recorded in the binder corpus

### Requirement: Decimal arithmetic result types
`+`, `-`, `*`, `%` and `NEGATE` over decimals SHALL bind native's decimal overloads. For `+`, `-` and `*`, an integer column or expression operand SHALL take `DECIMAL(d, 0)` with `d` its type's digit count (3, 5, 10, 19 for `INT8`, `INT16`, `INT32`, `INT64` and `SERIAL`; 3, 5, 10, 20 unsigned; 38 for `INT128` and `UINT128`), and an integer constant `DECIMAL(d, 0)` with `d` its value's digit count, at least 1. `+` and `-` SHALL give `DECIMAL(min(c, i + s + 1), s)`, `i = max(p1 − s1, p2 − s2)`, `s = max(s1, s2)`, with the cap `c` 18 when both operands have precision at most 18 and 38 otherwise. The integer-operand types and the `+`/`-` types are recorded divergences from native `v0.22.1` (corpus intent `beyond-native`); requirement "Decimal remainder, negation and division types" keeps the other operators native.

#### Scenario: Result types
- **WHEN** `n.a + n.b`, `n.a - 1`, `n.a * n.b`, `n.a % n.b`, `-n.a` and `n.a / n.b` are bound with `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** `n.a + n.b` is `+(CAST(n.a, DECIMAL(13, 4)),CAST(n.b, DECIMAL(13, 4)))` of type `DECIMAL(13, 4)`, `n.a - 1` is `-(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2)))` of type `DECIMAL(11, 2)`, the other items' types, operand casts and column names equal the native capture recorded in the binder corpus, the last one typed `DOUBLE`, and the corpus records native's types of the first two as `beyond-native`

#### Scenario: Added integer digit
- **WHEN** `RETURN CAST(9.5 AS DECIMAL(2, 1)) + CAST(0.5 AS DECIMAL(2, 1))` is bound
- **THEN** it folds to 10.0 of type `DECIMAL(3, 1)`, where native fails with `Decimal Addition result is out of range`

#### Scenario: Precision-18 cap
- **WHEN** two `DECIMAL(18, 2)` properties are added, and `RETURN CAST(999999999999999999 AS DECIMAL(18, 0)) + CAST(1 AS DECIMAL(18, 0))` is bound
- **THEN** the sum's type is `DECIMAL(18, 2)`, backed by `INT64`, and the folded sum fails with `Overflow exception: Decimal Addition result is out of range` (corpus `exact-arith-fold-decimal-add-overflow-cap`)

#### Scenario: Integer operands
- **WHEN** `n.a + 1`, `n.a + n.i64`, `n.a * 100` and `RETURN CAST(1.5 AS DECIMAL(4, 2)) * 100` are bound with `a` a `DECIMAL(10, 2)` and `i64` an `INT64`
- **THEN** the types are `DECIMAL(11, 2)` backed by `INT64`, `DECIMAL(22, 2)` backed by `INT128` and `DECIMAL(14, 2)` backed by `INT64`, and the last folds to 150.00 of type `DECIMAL(8, 2)`, where native fails

### Requirement: Decimal multiplication result type
Decimal `*` SHALL give `DECIMAL(p1 + p2 + 1, s1 + s2)` over the operands' types, an integer operand as `DECIMAL(d, 0)` under requirement "Decimal arithmetic result types", without casts of a decimal operand. When `p1 + p2 + 1` exceeds 38 and twice the decimal operand's precision plus one is at most 38, a product with an integer operand SHALL be `DECIMAL(38, s1 + s2)` and SHALL fail at run time with `Decimal Multiplication Result is out of range` when its magnitude reaches `10^38`, never at binding where native binds. Otherwise a precision above 38 SHALL fail at binding with native's message.

#### Scenario: Multiplication result type
- **WHEN** a `DECIMAL(10, 2)` is multiplied by a `DECIMAL(6, 4)`
- **THEN** the result type is `DECIMAL(17, 6)`, and neither operand is cast

#### Scenario: Multiplication beyond precision 38
- **WHEN** two `DECIMAL(20, 2)` properties are multiplied
- **THEN** binding fails with `Overflow exception: Resulting precision of decimal multiplication greater than 38`

#### Scenario: Capped integer product
- **WHEN** a `DECIMAL(4, 1)` property is multiplied by an `INT128` property, a `UINT64` property by a `DECIMAL(18, 2)` property, and a `DECIMAL(20, 2)` property by an `INT64` property
- **THEN** the first two bind as `DECIMAL(38, 1)` and `DECIMAL(38, 2)`, and the third fails with `Overflow exception: Resulting precision of decimal multiplication greater than 38`, as native does

### Requirement: Explicit exact numeric casts
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_INT128` and `TO_UINT128` SHALL bind, with native result types and names, between any two of the integer, `SERIAL`, 128-bit, decimal and floating types where native defines the cast. Native defines no `TO_DECIMAL`, and `TO_*` functions take no decimal argument. A constant argument SHALL fold at binding, and a value outside the target's range SHALL fail with native's message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.i64 AS DECIMAL(20, 2)), CAST(n.d AS INT32), to_int128(n.u64), to_uint128(n.i8), CAST(n.d, 'DOUBLE')` is bound with `d` a `DECIMAL(18, 3)`
- **THEN** the items are typed `DECIMAL(20, 2)`, `INT32`, `INT128`, `UINT128` and `DOUBLE`, with native's column names

#### Scenario: Folding failures
- **WHEN** `RETURN CAST(1000 AS DECIMAL(4, 1))`, `RETURN CAST(CAST(99.99 AS DECIMAL(4, 2)) AS DECIMAL(3, 1))`, `RETURN CAST(-1 AS UINT128)` and `RETURN CAST(170141183460469231731687303715884105728 AS INT128)` are bound
- **THEN** each fails with native's message for that value and target, recorded in the binder corpus

#### Scenario: No decimal TO function
- **WHEN** `RETURN to_decimal(1)` and `MATCH (n:T) RETURN to_int64(n.d)` are bound with `d` a `DECIMAL(18, 3)`
- **THEN** the first fails with native's message, and the second binds or fails exactly as native's overload selection does, both recorded in the binder corpus

### Requirement: Exact-type corpus entries
The binder corpus SHALL contain a schema with `DECIMAL` properties of precisions 4, 9, 18 and 38 and with `INT128` and `UINT128` properties, and natively captured entries for every exact-numeric binding behavior: literals, type names, implicit casts and common types, arithmetic result types, explicit casts and folding failures, aggregates, and typed parameters.

#### Scenario: Corpus covers the exact types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries"

### Requirement: TIMESTAMP literal conversion
`TIMESTAMP(<string constant>)`, and `CAST(<string constant> AS T)` or `CAST(<string constant>, 'T')` for each timestamp type `T`, SHALL be converted at bind time into a constant of that type by native `v0.22.1`'s timestamp parser. The UTC offset in the text SHALL be applied for every timestamp type; for `TIMESTAMP` this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose `fromCStringLocal` ignores it. `TIMESTAMP` SHALL keep native's acceptance of a date followed by a lone `T` or space. Strings native rejects MUST fail with native's conversion message. The folded constant keeps native's column name of the original call.

#### Scenario: Window literal
- **WHEN** `RETURN timestamp('2024-06-01 00:00:00.000001')` is bound
- **THEN** the item is a `TIMESTAMP` constant holding 1717200000000001

#### Scenario: Offsets
- **WHEN** `RETURN timestamp('1970-01-01 00:00:00-10'), CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ)` is bound
- **THEN** both items hold 36000000000, and the binder corpus records native's 0 for the first item as `beyond-native` with `native-failure: defect`

#### Scenario: Native grammar
- **WHEN** `RETURN timestamp('2020/01/02T03:04:05.1234567Z'), CAST('2020-01-02' AS TIMESTAMP_SEC), CAST('1970-01-01 00:00:00.0046' AS TIMESTAMP_MS)` is bound
- **THEN** the items hold the values native's parser gives, extra fraction digits dropped and the MS value truncated toward zero, as the binder corpus records

#### Scenario: Invalid timestamp
- **WHEN** `RETURN timestamp('2020-01-01 24:00:00')` or `RETURN CAST('x' AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with native's message `Error occurred during parsing TIMESTAMP. Given: "2020-01-01 24:00:00". Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])`, or its `TIMESTAMP_NS` form, with native's exception prefix

#### Scenario: Offset overflow
- **WHEN** `RETURN timestamp('294247-01-10 04:00:54.775807-01')` is bound
- **THEN** binding fails with native's `TIMESTAMP` conversion message for that text, where native binds the value without the offset

### Requirement: String constants compared with timestamps
A STRING constant that a comparison casts to a timestamp type SHALL be converted at bind time by the same parser and offset rule, keeping native's name `CAST(<text>, <type>)`. Native keeps that cast at run time, so invalid text fails earlier than in native.

#### Scenario: String constant compared with a timestamp
- **WHEN** `MATCH (p:Person) WHERE p.creationDate >= '2012-01-01' RETURN p.ID` is bound
- **THEN** the string constant folds to a `TIMESTAMP` constant by the same parser, and the comparison binds the `TIMESTAMP` overload with no remaining cast

#### Scenario: Invalid string constant compared with a timestamp
- **WHEN** `MATCH (p:Person) WHERE p.creationDate > 'x' RETURN p.ID` is bound
- **THEN** binding fails with native's `TIMESTAMP` conversion message for `x`, earlier than native, which keeps the comparison's cast of the constant at run time and fails only on the first evaluated row; a binder unit test pins the failure

### Requirement: Timestamp implicit casts and common types
Implicit casts SHALL follow native's cost table: `DATE` and each of `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` cast to `TIMESTAMP` at cost 120, and `TIMESTAMP` casts implicitly to no temporal type. The common type of two temporal types SHALL be native's: the target of a defined implicit cast, otherwise the later of `DATE`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP`, `TIMESTAMP_TZ`, `TIMESTAMP_NS`.

#### Scenario: Mixed comparisons
- **WHEN** a `DATE` property is compared with a `TIMESTAMP` property, a `TIMESTAMP_NS` property with a `TIMESTAMP` property, a `TIMESTAMP_SEC` property with a `TIMESTAMP_MS` property, and a `DATE` property with a `TIMESTAMP_TZ` property
- **THEN** they bind over the common types `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, with casts on the operands of the other type, as the binder corpus records

#### Scenario: Timestamp against a number
- **WHEN** a `TIMESTAMP` property is compared with an `INT64` property
- **THEN** binding fails with `Type Mismatch: Cannot compare types TIMESTAMP and INT64`

### Requirement: Explicit timestamp casts
`CAST(x AS T)` and `CAST(x, 'T')` SHALL bind between any two of `DATE` and the five timestamp types, with native's result types and names. The type names `TIMESTAMP_S` and `TIMESTAMP_SEC` SHALL denote the same type. A cast between a temporal type and a numeric type SHALL fail with native's `Unsupported casting function from <a> to <b>.` message. A cast between `TIMESTAMP_TZ` and `DATE` or a wall-clock timestamp type SHALL convert through the session zone, and a constant argument of such a cast SHALL fold with the statement's zone. A constant argument SHALL fold at binding, and an overflow SHALL fail with native's message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS DATE), CAST(n.ns AS TIMESTAMP_MS), CAST(n.d, 'TIMESTAMP_S')` is bound
- **THEN** the items are typed `DATE`, `TIMESTAMP_MS` and `TIMESTAMP_SEC`, with native's column names

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(CAST('2262-04-12' AS TIMESTAMP) AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with the overflow message `Value 9223372800000000 * 1000 is not within INT64 range.` and the overflow exception prefix, beyond native, which binds the wrapped value `1677-09-21 00:25:26.290449`; a binder unit test pins the failure, and the expression fixture records native's wrapped value with the `beyond-native` intent

#### Scenario: No numeric cast
- **WHEN** `MATCH (n:T) RETURN CAST(n.ts AS INT64)` is bound
- **THEN** binding fails with `Unsupported casting function from TIMESTAMP to INT64.`

#### Scenario: Cast through the session zone
- **WHEN** the zone is `Asia/Kolkata` and the `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is cast to `TIMESTAMP`
- **THEN** the result is `2024-07-01 17:30:00`

### Requirement: Timestamp corpus entries
The binder corpus SHALL contain a schema with properties of `DATE` and of each timestamp type, and natively captured entries for every timestamp binding behavior: type names, literal conversion with each grammar branch and offset rule, implicit casts and common types, explicit casts and folding failures, comparisons, aggregates, and typed parameters.

#### Scenario: Corpus covers the timestamp types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries"

### Requirement: A null WHEN value in a simple CASE matches nothing
A simple `CASE` whose WHEN value is a null literal SHALL bind that alternative's condition as `EQUALS(operand, NULL)`, with the null retyped to the operand's type. The condition is null on every row, so the alternative is never selected: each row takes a later alternative whose condition is `TRUE`, or the ELSE, or the null result when no ELSE is given. Simplification MAY drop that alternative, as it drops a searched alternative whose WHEN is a null literal; a dropped alternative's THEN SHALL NOT be evaluated. Type and the binding of the other alternatives SHALL be those of "CASE binds as native does", and the column name SHALL be native's rendering of the bound CASE, so it shows the `EQUALS` condition where native's shows its `IS_NULL()` rewrite. This is a recorded divergence from native `v0.22.1`, which rewrites that WHEN as `IS_NULL(NULL)` and so selects it for every row, a native defect that upstream fixed after the tag (LadybugDB/ladybug PR #1554). The binder corpus entry `case-null-when-simple` SHALL carry the intent `beyond-native` under "Beyond-native corpus entries".

#### Scenario: Null WHEN value
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN NULL THEN 'n' ELSE 'e' END` is bound and executed
- **THEN** it binds with the type `STRING` and the column name `CASE WHEN EQUALS(p.ID,) THEN n ELSE e`, where native names it `CASE WHEN IS_NULL() THEN n ELSE e`, and every row's value is `'e'`, where native `v0.22.1` returns `'n'` for every row

#### Scenario: Later alternative and missing ELSE
- **WHEN** `MATCH (p:Person) RETURN CASE p.ID WHEN NULL THEN 'n' WHEN 1 THEN 'one' END` is executed
- **THEN** the row with `p.ID = 1` returns `'one'` and every other row returns null

#### Scenario: Searched null WHEN is not rejected
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN NULL THEN 'n' ELSE 'e' END` is bound
- **THEN** it binds, and native simplification drops the null alternative

#### Scenario: Corpus intent
- **WHEN** the binder corpus test runs the entry `case-null-when-simple`
- **THEN** the entry's intent is `beyond-native`, its recorded native outcome is `bound`, Ladybug4j binds the query, and a unit test pins the result above

### Requirement: Expression identity and unique names
Every bound expression SHALL carry its unique name, logical type, nullability, and source span; expression equality SHALL follow unique names. Unique names SHALL be deterministic per statement: binding the same statement text against the same catalog snapshot with the same parameter types SHALL give the same unique name to every expression. Two expressions that are not equal SHALL have different unique names within one statement. Node, relationship, literal, parameter and other leaf expressions SHALL keep native's name forms, such as `_<id>_<name>`, `_<id>_<value>` and `$<name>`; function, operator and aggregate expressions SHALL keep native's structural `NAME(children)` form built from their children's unique names, because expression equality, aggregate resolution and carried-column matching depend on it. The numeric `<id>` SHALL be unique within the statement and need not follow the allocation order of the `v0.22.1` binder source. Column names are user-visible and stay native's under "Native column names and result schema". Function expressions SHALL expose their resolved overload's determinism and side-effect metadata to later stages.

#### Scenario: Unique names are deterministic and structural
- **WHEN** benchmark query 30 is bound twice, once alone and once while other statements bind concurrently
- **THEN** both bindings give every expression the same unique name; node, relationship and literal unique names use the `_<id>_<name>` and `_<id>_<value>` forms with distinct `<id>` numbers, function unique names use the `NAME(children)` form over their children's unique names, pinned by reviewed goldens, and the column names equal native's

#### Scenario: Equality by unique name
- **WHEN** two references to `c.ID` are bound in one statement
- **THEN** they compare equal and hash equally

### Requirement: Simplification keeps the clause's aggregates
A simplification SHALL NOT drop an aggregate of the clause: when the simplified form of a `CASE`, `AND` or `OR` contains no aggregate while the original does, the binder SHALL keep the original. Aggregates that reach the clause as scope expressions of an earlier clause SHALL NOT count, so their simplification stays native. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose simplification drops the aggregate and returns one row per input.

#### Scenario: Simplification keeps an aggregate
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN true THEN 0 ELSE count(*) END AS v, CASE WHEN false THEN count(*) ELSE 1 END AS w` and `MATCH (p:Person) RETURN false AND count(*) > 0 AS a, true OR count(*) > 0 AS b` are executed in every execution mode with 1 and 4 workers
- **THEN** each returns one row, `0, 1` and `false, true`, also when a filter leaves no input, where native returns one row per input (corpus `simplify-keeps-aggregate-*`, `beyond-native`)

#### Scenario: Grouped simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID % 2 AS g, CASE WHEN true THEN 1 ELSE count(*) END AS v` is executed
- **THEN** `g` is a grouping key and the result has one row per value of `g`

#### Scenario: Scope aggregates simplify
- **WHEN** `MATCH (p:Person) WITH count(*) AS c RETURN CASE WHEN true THEN 0 ELSE c END AS v, false AND c > 0 AS a` is bound
- **THEN** the items are the literals 0 and false, as native binds them (corpus `simplify-drops-scope-aggregate`)

### Requirement: A constant empty needle binds as a null-preserving test
A `CONTAINS` whose needle is the empty string literal and whose haystack is not constant SHALL bind as `IS_NOT_NULL(haystack) OR NULL`, keeping the call's unique name, nullability and rendering and adding no alias. A parameter needle SHALL NOT be read at binding; the kernel decides it per row. The true result over a non-null haystack is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose empty needle is never contained.

#### Scenario: Constant empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS ''` is bound and executed
- **THEN** the column is `CONTAINS(p.firstName,):BOOL`, the item is `OR(IS_NOT_NULL(p.firstName), NULL)`, and the values are true for non-null names and null for null names

#### Scenario: Folded empty needle
- **WHEN** `RETURN "abc" CONTAINS "" AS a, "" CONTAINS "" AS b` is bound
- **THEN** both fold to true, where native folds both to false (corpus `fold-contains-empty`, `beyond-native`)

#### Scenario: Parameter empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS $needle` is executed with `needle` the empty string, in every execution mode with 1 and 4 workers
- **THEN** the values are true for non-null names and null for null names

### Requirement: Projection items keep their own alias
Each projection item of a `RETURN` or `WITH` SHALL keep its own alias. Items that project one expression object SHALL share its unique name but not its alias, and the scope after a `WITH` SHALL resolve each alias to that object. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which sets every alias on the one shared object, so the last alias names every such column.

#### Scenario: Two aliases of one node
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j` is bound
- **THEN** the columns are `k, j` with one unique name, where native names both `j` (corpus `with-renamed-node-twice`, `beyond-native`)

#### Scenario: Aliases in later clauses
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j RETURN k, j, k.name, j.name ORDER BY k.name` is executed in every execution mode with 1 and 4 workers
- **THEN** the columns are `k, j, a.name, a.name`, and each row holds one organisation in all four columns

### Requirement: Exact comparisons of mismatched exact types
A comparison of two exact operands (integer, `SERIAL`, 128-bit or decimal) whose common type under "Exact numeric common types" is `DOUBLE` SHALL instead cast an integer of at most 64 bits to `INT128` and a decimal of precision at most 18 to `DECIMAL(38, s)`, and SHALL bind the exact comparison overload over those operands, typed `BOOL`, without an alias. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which compares over `DOUBLE`.

#### Scenario: Exact comparison values
- **WHEN** `RETURN CAST(9007199254740993 AS UINT128) = 9007199254740992, CAST(-1 AS INT128) < CAST(0 AS UINT128), CAST(0.1 AS DECIMAL(38, 38)) < CAST(1 AS DECIMAL(38, 0))` is bound
- **THEN** the items fold to false, true and true, where native folds the first to true

#### Scenario: Exact comparisons in every tier
- **WHEN** each mismatched exact pair is compared with each operator over columns holding the 128-bit limits, values one unit around 2^53, 2^63 and 2^64, negative against unsigned values, decimals at different scales and nulls, as a filter and as a projection, in interpreted, eager and adaptive execution
- **THEN** every result equals the exact comparison of the values, and a null operand gives null

#### Scenario: Unaliased exact comparison in WITH
- **WHEN** `MATCH (n:T) WITH n.h = n.u RETURN 1` is bound with `h` an `INT128` and `u` a `UINT128`
- **THEN** binding fails with `Binder exception: Expression in WITH must be aliased (use AS).`

### Requirement: Beyond-native native-failure kinds
The `native-failure` field of a `beyond-native` corpus entry SHALL be one of `crash`, `internal-error` or `assertion` (native fails internally), `binder-error` (native rejects a recorded extension), `defect` (native binds a defective result), `error-message` (both reject the query, native with a defective message), `wraps` (native folds a wrapped value) or `overflow-error` (native overflows on a representable result). The fixture generator SHALL reject any other value.

#### Scenario: Unknown kind rejected
- **WHEN** the binder fixture generator reads a `beyond-native` entry whose `native-failure` is not one of the listed kinds
- **THEN** it fails and names the allowed kinds

### Requirement: Rejecting beyond-native entries
For a `beyond-native` entry of kind `error-message` the corpus test SHALL require a binder error whose message differs from native's, and for kind `wraps` an overflow error; unit tests SHALL pin the corrected message or error. For every other kind it SHALL require Ladybug4j to bind the query.

#### Scenario: Corrected message and checked fold
- **WHEN** the corpus test runs `list-append-mismatch` and `int-width-arith-folded`
- **THEN** the first fails with a binder error other than native's `LIST_APPEND` message, and the second with `Overflow exception: Value 0 - 5 is not within UINT8 range.`

### Requirement: Decimal remainder, negation and division types
Decimal `%` SHALL give `DECIMAL(min(38, min(p1 − s1, p2 − s2) + max(s1, s2)), max(s1, s2))` over operands cast to the result type, an integer operand taking the decimal operand's type, as native `v0.22.1` does. `NEGATE` SHALL keep its operand's type, and `/` SHALL bind native's `DOUBLE` overload.

#### Scenario: Remainder with an integer operand
- **WHEN** `n.d4 % n.i64`, `-n.a` and `n.a / n.b` are bound with `d4` a `DECIMAL(4, 1)`, `i64` an `INT64`, `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** the first is `%(n.d4,CAST(n.i64, DECIMAL(4, 1)))` of type `DECIMAL(4, 1)`, the second `NEGATE(n.a)` of type `DECIMAL(10, 2)`, and the third `/(CAST(n.a, DOUBLE),CAST(n.b, DOUBLE))` of type `DOUBLE`

### Requirement: INTERVAL literal conversion
`interval(s)` and `duration(s)` over a STRING constant SHALL fold at bind time with native `v0.22.1` `Interval::fromCString`, keeping native's column name `TO_INTERVAL(<text>)`. A null constant SHALL fold to a typed null. Malformed, negative or out-of-range text SHALL fail with native's message.

#### Scenario: Accepted spellings
- **WHEN** `interval('1 year 2 mons 3 days 04:05:06.5')` and `duration('1 day 2 hours')` are bound
- **THEN** they fold to (14, 3, 14706500000) and (0, 1, 7200000000), and print as `1 year 2 months 3 days 04:05:06.5` and `1 day 02:00:00`

#### Scenario: Negative text is rejected
- **WHEN** `interval('-1 day')` and `interval('1 day ago')` are bound
- **THEN** each fails with `Conversion exception: Error occurred during parsing interval. Given: "<text>".`, as native does

#### Scenario: Null argument
- **WHEN** `interval(NULL)` is bound
- **THEN** it is a null constant of type `INTERVAL`

### Requirement: String constants compared with intervals
A comparison of an `INTERVAL` with a STRING constant SHALL fold the constant to `INTERVAL` at bind time and compare under the normalized rule of expression/scalar-engine. Text the parser rejects SHALL fail with native's message.

#### Scenario: Normalized comparison with text
- **WHEN** `interval('1 day') = '24 hours'` is evaluated
- **THEN** it is true, a recorded divergence from native `v0.22.1`, which answers false (corpus intent `beyond-native`, kind `defect`)

#### Scenario: Invalid text
- **WHEN** `interval('1 day') = 'x'` is bound
- **THEN** it fails with `Conversion exception: Error occurred during parsing interval. Given: "x".`

### Requirement: Interval multiplication overloads
`*` SHALL bind `(INTERVAL, INT64)` and `(INT64, INTERVAL)` to `INTERVAL`, registered after the native overloads, so overload ties keep their native outcome. These overloads are a recorded extension beyond native (corpus intent `beyond-native`, kind `binder-error`).

#### Scenario: Both operand orders
- **WHEN** `interval('1 day') * 2` and `2 * interval('1 day')` are bound
- **THEN** both return `INTERVAL`

#### Scenario: Null stays INT64
- **WHEN** `NULL * 2` is bound
- **THEN** it resolves the `INT64` overload, as native does

#### Scenario: No fractional factor
- **WHEN** `interval('1 day') * 1.5` is bound
- **THEN** it fails with a binder error

### Requirement: Interval corpus entries
The binder corpus SHALL hold captured entries for INTERVAL literals, casts, overloads, aggregates and parameters. A query native answers differently under the normalized rule SHALL use intent `beyond-native` with `native-failure: defect`, and a query native rejects but Ladybug4j binds SHALL use `native-failure: binder-error`.

#### Scenario: Corpus records the divergences
- **WHEN** the binder fixtures are regenerated
- **THEN** `interval('1 month') = interval('30 days')` is recorded as `beyond-native` of kind `defect` with native's outcome `bound`, `interval('1 day') * 2` as `beyond-native` of kind `binder-error`, and every other interval entry equals its native capture

### Requirement: Temporal function binding
The binder SHALL resolve the temporal functions of expression/scalar-engine with the argument and result types stated there. It SHALL reject a non-constant `date_part` unit, resolve constant units, patterns and zones once at binding, and fail there on an invalid constant one. Constant arguments of zone-dependent functions SHALL fold with the statement's session zone. `current_date()` and `current_timestamp()` SHALL not fold into a cached plan.

#### Scenario: Non-constant unit
- **WHEN** `MATCH (n:T) RETURN date_part(n.s, n.ts)` is bound
- **THEN** binding fails with a clear error

#### Scenario: Invalid constant pattern
- **WHEN** `MATCH (n:T) RETURN date_format(n.ts, 'w')` is bound
- **THEN** binding fails before execution

#### Scenario: Result types
- **WHEN** `date_part('year', d)`, `date_part('second', t)`, `current_timestamp()`, `epoch_ms(1)` and `to_date('2024-01-01')` are bound
- **THEN** the results are `INT32`, `DECIMAL(8,6)`, `TIMESTAMP_TZ`, `TIMESTAMP_TZ` and `DATE`

### Requirement: Temporal operator overloads
`+` and `-` SHALL resolve native's overloads over `DATE`, `TIMESTAMP` and `INTERVAL`, `TIMESTAMP_TZ` SHALL have its own overloads returning `TIMESTAMP_TZ`, and the other timestamp units and `DATE` SHALL reach them through native's implicit casts. `DATE - DATE` SHALL return `INT64`, `TIMESTAMP - TIMESTAMP` SHALL return `INTERVAL`, and `/` SHALL accept `(INTERVAL, INT64)` only. Each SHALL select its own implementation, never integer subtraction.

#### Scenario: Result types
- **WHEN** `d + i`, `i + d`, `d - i`, `t + i`, `i + t`, `t - i`, `i + i`, `i - i`, `t - t`, `d - d` and `i / 2` are bound
- **THEN** the results are `DATE`, `DATE`, `DATE`, `TIMESTAMP`, `TIMESTAMP`, `TIMESTAMP`, `INTERVAL`, `INTERVAL`, `INTERVAL`, `INT64` and `INTERVAL`

#### Scenario: Other units cast to TIMESTAMP
- **WHEN** a `TIMESTAMP_NS`, `TIMESTAMP_MS` or `TIMESTAMP_SEC` value is added to an interval or subtracted from a value of another timestamp type or from `DATE`
- **THEN** the operand is cast to `TIMESTAMP` as native does, so `TIMESTAMP_NS` loses its sub-microsecond digits, and the result type is that of the `TIMESTAMP` overload

#### Scenario: Native rejections stay
- **WHEN** `interval('1 day') - date('2020-01-01')`, `date('2020-01-01') + date('2020-01-01')`, `interval('1 day') / 1.5`, `interval('1 day') % 2`, `-interval('1 day')` are bound
- **THEN** each fails with native's binder message

#### Scenario: DATE and INT64
- **WHEN** `date('2020-01-01') + 1`, `1 + date('2020-01-01')` and `date('2020-01-01') - 1` are bound
- **THEN** each resolves native's overload and returns `DATE`

#### Scenario: Instants keep their type
- **WHEN** a `TIMESTAMP_TZ` value is added to or has subtracted an `INTERVAL`
- **THEN** the result is `TIMESTAMP_TZ`, with no cast to `TIMESTAMP`

### Requirement: INTERVAL casts at bind and run time
`CAST(<string constant> AS INTERVAL)` and `CAST(<constant interval> AS STRING)` SHALL fold at bind time with native's parser and formatter. A cast between `INTERVAL` and any type other than STRING SHALL fail with native's `Unsupported casting function` message. A non-constant cast between STRING and `INTERVAL` SHALL evaluate at run time with the same parser and formatter.

#### Scenario: Constant casts fold
- **WHEN** `CAST('1 day' AS INTERVAL)` and `CAST(interval('1 day') AS STRING)` are bound
- **THEN** they fold to an `INTERVAL` constant and to the STRING constant `1 day`

#### Scenario: Casts native does not define
- **WHEN** `CAST(1 AS INTERVAL)`, `CAST(date('2020-01-01') AS INTERVAL)` and `CAST(interval('1 day') AS INT64)` are bound
- **THEN** each fails with `Conversion exception: Unsupported casting function from <source> to <target>.`

#### Scenario: Run-time string casts
- **WHEN** `CAST(n.s AS INTERVAL)` and `CAST(n.i AS STRING)` are bound over non-constant values
- **THEN** they bind to run-time casts, and malformed text fails on its row with native's message

### Requirement: Shortest-path kinds bind
A shortest-path relationship SHALL bind as a recursive relationship of its search kind, with the acyclic semantic native maps every shortest kind to, and native's bound defaults, maximum depth and relationship-table, comprehension and predicate rules. Its lower bound SHALL be 1: otherwise `SHORTEST` and `ALL SHORTEST` fail with native's `Binder exception: Lower bound of shortest/all_shortest path must be 1.`, and the weighted kinds, whose lower bound native ignores, fail with `Binder exception: Lower bound of weighted shortest path must be 1.` A weighted kind SHALL bind its weight as a property of the intermediate relationship, which SHALL have an integer, `FLOAT` or `DOUBLE` type, as native `checkWeightedShortestPathSupportedType`; any other type fails with `Binder exception: <type> weight type is not supported for weighted shortest path.` A weighted kind SHALL also bind a virtual `DOUBLE` cost, which `cost(e)` returns; `cost` over any other recursive relationship keeps failing with `Binder exception: Cost function is not defined for <e>`.

#### Scenario: Lower bound
- **WHEN** `-[e* SHORTEST 2..3]->`, `-[e* ALL SHORTEST 0..3]->` and `-[e* WSHORTEST(w) 2..3]->` are bound
- **THEN** the first two fail with native's shortest lower-bound message and the third with the weighted one

#### Scenario: Weight type
- **WHEN** `-[e* WSHORTEST(name) 1..3]->` is bound over a `STRING` property `name`
- **THEN** it fails with `Binder exception: STRING weight type is not supported for weighted shortest path.`

#### Scenario: Cost
- **WHEN** `RETURN cost(e)` is bound for `-[e* WSHORTEST(w)]->` and for `-[e* SHORTEST 1..3]->`
- **THEN** the first returns the `DOUBLE` cost of the weighted path and the second fails with `Binder exception: Cost function is not defined for e`

### Requirement: UNWIND binds
An unwind clause SHALL bind as native `bindUnwindClause`: an `ARRAY` expression is cast to its list, a null literal unwinds as a `STRING` list, and any other expression that is not a list fails with `Binder exception: <expr> has data type <type> but LIST was expected.` A list whose element type holds `ANY` SHALL be cast as native's `purgeAny(type, STRING)`. The alias SHALL be a new variable of the element type, and an alias already in scope fails with `Binder exception: Variable <alias> already exists.` A query part with an unwind SHALL keep its match clauses unmerged, as native's match rewriter does. An untyped null parameter, which native unwinds as `ANY`, and a list of nodes or relationships, which native binds as query nodes, SHALL fail with the unsupported-types diagnostic. A list parameter value (change 156.3) unwinds like any list; an empty one is a list of `STRING` and gives no rows.

#### Scenario: Not a list
- **WHEN** `UNWIND 1 AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: 1 has data type INT64 but LIST was expected.`

#### Scenario: Alias in scope
- **WHEN** `MATCH (a:N) UNWIND [1, 2] AS a RETURN a` is bound
- **THEN** it fails with `Binder exception: Variable a already exists.`

### Requirement: Hand-built statements bind like their text
A statement built directly rather than parsed, with `WITH` query parts, `OPTIONAL_MATCH` clauses, subquery expressions or several single queries, SHALL bind exactly as the parsed text of the same query does. The binder MUST NOT throw an untyped argument error for it.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built subquery
- **WHEN** a parsed statement whose WHERE holds a directly constructed `EXISTS` subquery expression is bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** it binds two single queries joined by `UNION`, with the first one's columns

### Requirement: UNION binds
The single queries of a `UNION` SHALL bind each with a cleared scope, as native `bindQuery` does, and SHALL then have the same number of columns, failing otherwise with `Binder exception: The number of columns to union/union all must be the same.`, and each column of the first single query's type, failing otherwise with `Binder exception: <column> has data type <type> but <expected> was expected.` A query SHALL join every single query by `UNION` or every one by `UNION ALL`, failing otherwise with `Binder exception: Union and union all can not be used together.` The statement's columns SHALL be the first single query's, each nullable when it is nullable in any single query.

#### Scenario: Native union errors
- **WHEN** unions with a different column count, a column of another type, and mixed `UNION` and `UNION ALL` are bound
- **THEN** each fails with native's message

### Requirement: In-query CALL binding
An in-query `CALL` SHALL bind native `v0.22.1`'s `show_tables`, `table_info`, `show_connection`, `show_sequences`, `show_macros`, `show_indexes`, `db_version`, `storage_version`, `show_official_extensions`, `show_attached_databases`, `show_warnings`, `show_loaded_extensions` and `show_projected_graphs` with native's column names and types, computing their rows at binding from the catalog snapshot and constant arguments, in catalog ID order. The binding SHALL follow native's rules and messages:
- an unknown name fails with `Catalog exception: function <name> does not exist.`; a scalar or aggregate name with `Binder exception: <name> is not a table or algorithm function.`; a standalone or unimplemented table function with `LBJ-function-table-functions`;
- a wrong argument count fails with native's `Function <name> did not receive correct arguments:` message; an argument that is not a constant after folding fails with `Binder exception: <expression> has type <type> but LITERAL,PARAMETER,PATTERN was expected.`, and a parameter argument is unsupported;
- a missing table fails with `Catalog exception: <name> does not exist in catalog.`, table names matching case-insensitively; `show_connection` over a node table fails with `Binder exception: Show connection can only be called on a rel table!`;
- `YIELD` names every output column exactly once, optionally renamed, or binding fails with `Binder exception: Output variables must all appear in the yield clause.`; each output becomes a new variable, and a name already in scope fails;
- the clause's `WHERE` filters its rows.

#### Scenario: Native rows of the benchmark schema
- **WHEN** `CALL table_info('Person') RETURN *` runs over the decoded benchmark catalog
- **THEN** it returns native's rows: property IDs 0 to 7 with their names, type renderings, `NULL` default expressions, and `primary key` true only for `ID`

#### Scenario: Rel table information
- **WHEN** `CALL table_info('knows') RETURN *` and `CALL show_connection('knows') RETURN *` run
- **THEN** they return `[1, creationDate, TIMESTAMP, NULL, both]` and `[Person, Person, ID, ID]`

#### Scenario: Yield and where
- **WHEN** `CALL show_tables() WHERE type = 'NODE' RETURN name` runs, and `CALL show_tables() YIELD name RETURN name` is bound
- **THEN** the first returns the eight node table names, and the second fails with native's yield message

#### Scenario: Unimplemented table function
- **WHEN** `CALL current_setting('threads') RETURN *` is bound
- **THEN** it fails with `LBJ-function-table-functions` naming `CURRENT_SETTING`

### Requirement: BLOB, UUID and JSON binding
`BLOB`, `UUID` and `JSON` SHALL be query types. Their constructors and functions SHALL bind with native `v0.22.1`'s names and messages: `TO_BLOB` (alias `BLOB`) and `TO_UUID` (alias `UUID`) over `STRING`, `OCTET_LENGTH(BLOB)`, `ENCODE(STRING)` to `BLOB`, and `DECODE(BLOB)` to `STRING`. `CAST` SHALL convert between `STRING` and each of the three types with native's parsers and text forms; a `UUID` SHALL cast implicitly to `STRING`. Constant calls SHALL fold to literals of the result type, and a `BLOB` or `UUID` parameter SHALL bind from a Java `byte[]` or `java.util.UUID` and a Python `bytes` or `uuid.UUID`. `GEN_RANDOM_UUID` and the JSON extension's functions SHALL keep failing as unsupported.

#### Scenario: Native names and folded values
- **WHEN** `RETURN BLOB('\\xAA\\xBB'), TO_UUID('{A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11}')` is bound
- **THEN** the columns are `TO_BLOB(\xAA\xBB)` of type `BLOB` and `TO_UUID({A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11})` of type `UUID`, folded to `\xAA\xBB` and `a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11`

#### Scenario: Conversion errors
- **WHEN** `RETURN BLOB('\\xgg')`, `RETURN BLOB('é')` and `RETURN UUID('0')` are bound
- **THEN** they fail with native's `Conversion exception: Invalid hex escape code encountered in string -> blob conversion: \xgg`, its non-ASCII byte message, and `Conversion exception: Invalid UUID: 0`

#### Scenario: Parameters
- **WHEN** `MATCH (n:N) WHERE n.u = $u AND n.b = $b RETURN n.id` runs over `special-types-db` with a `java.util.UUID` and a `byte[]` of row 10
- **THEN** it returns row 10
