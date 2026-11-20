## MODIFIED Requirements

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; timestamp constants to their count in the type's unit; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal, floating, `DATE` or timestamp type SHALL fold to a typed constant of that type. Literal unique names SHALL have the native `_<id>_<value>` form, with native's value text; the `<id>` follows "Expression identity and unique names" and need not equal the number native allocates.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes, encoding fact, and native hash, and no executable node holds a `String`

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

### Requirement: Bind-time constant folding
Constant expressions SHALL fold at bind time through the scalar functions, giving the folded literal a fresh unique name under "Expression identity and unique names" and keeping the original rendering as its alias. Before folding, the binder SHALL simplify as native `simplifyExpression` does: `AND`, `OR` and `NOT` with non-null Boolean literal operands, `CASE` alternatives with literal WHENs, and the arithmetic identities `x+0`, `0+x`, `x-0`, `x*1`, `1*x` and `x/1` when the result type equals the survivor's. A simplified-away operand SHALL NOT be evaluated. A folding error SHALL fail binding with the native message.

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

### Requirement: Value label field binding
The `_LABEL` field SHALL bind as native's label rewrite: a STRING literal of the table name for a single-table variable, and native `LABEL(_ID, labels)` over the variable's internal ID and a STRING list literal indexed by table ID for several tables, with unique names of native's forms under "Expression identity and unique names". A relationship's label SHALL be its relationship group name. The user functions `label` and `labels` SHALL keep the unsupported-builtin diagnostic.

#### Scenario: Labels of several tables
- **WHEN** `MATCH (a:P)-[r]->(b) RETURN r` is evaluated over relationships of two groups
- **THEN** each row's `_LABEL` is the name of the group that stores it

#### Scenario: User label function
- **WHEN** `MATCH (n:P) RETURN label(n)` is prepared
- **THEN** it fails with `LBJ-function-unsupported-builtin`, as before this change

### Requirement: Subquery names
A subquery expression's unique name SHALL have native's form, built from its raw name, and its projection expression SHALL carry the same unique name. The subquery's `COUNT_STAR` aggregate and, for `EXISTS`, the literal `0` SHALL get their own unique names under "Expression identity and unique names"; their numbers need not follow native's counter order. An unaliased projected subquery SHALL be named by its raw text, as native does.

#### Scenario: Native column name
- **WHEN** `MATCH (a:Person) RETURN EXISTS { MATCH (a)-[:knows]->(b:Person) }` is bound
- **THEN** the column name and type equal the binder corpus entry captured from native `v0.22.1`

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

### Requirement: Beyond-native corpus entries
A `beyond-native` corpus entry SHALL record a query on which Ladybug4j departs from native `v0.22.1` on purpose, of one of these kinds: native fails internally (a crash, an internal error or an assertion); native rejects a query that Ladybug4j binds as a deliberate extension that its owning requirement records; or native answers with a native defect, a result that native itself accepts as a bug or that depends on batch composition or input order, which the owning requirement records as a divergence. The entry SHALL record native's outcome, which is `bound` for a native defect. The corpus test SHALL require Ladybug4j to bind the query, and unit tests SHALL pin its result.

#### Scenario: Beyond native
- **WHEN** the corpus test runs the entry for a parameter in a lambda body
- **THEN** the recorded native outcome is the internal assertion, and Ladybug4j binds the query

#### Scenario: Native defect
- **WHEN** the corpus test runs the entry `case-null-when-simple`
- **THEN** the recorded native outcome is `bound`, Ladybug4j binds the query, and the owning requirement "A null WHEN value in a simple CASE matches nothing" records the divergence

## ADDED Requirements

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

## REMOVED Requirements

### Requirement: A null WHEN value in a simple CASE is rejected
**Reason**: The null WHEN value now binds and matches nothing (change 135.15, N1).
**Migration**: Replaced by the added requirement "A null WHEN value in a simple CASE matches nothing".

### Requirement: Expression identity and metadata
**Reason**: Unique names no longer follow native counters (change 135.15, P7).
**Migration**: Replaced by the added requirement "Expression identity and unique names".

