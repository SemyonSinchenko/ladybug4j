# Spec Delta

## MODIFIED Requirements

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

### Requirement: Aggregate outside projection
An aggregate in a `WHERE` predicate or inline property map MUST fail during binding, before planning, with the exact message native `v0.22.1` reports for that query.

#### Scenario: Aggregate in WHERE
- **WHEN** `MATCH (p:Person) WHERE COUNT(p.ID) > 0 RETURN p.ID` is bound
- **THEN** binding fails with the native message text recorded by the oracle

### Requirement: Expression identity and metadata
Every bound expression SHALL carry its native unique name, logical type, nullability, and source span; expression equality SHALL follow unique names. Function expressions SHALL expose their resolved overload's determinism and side-effect metadata to later stages.

#### Scenario: Unique names follow native counters
- **WHEN** benchmark query 30 is bound
- **THEN** node, relationship, literal, and function unique names use the native `_<id>_<name>` and `NAME(children)` forms in the allocation order of the `v0.22.1` binder source, pinned by reviewed goldens

#### Scenario: Equality by unique name
- **WHEN** two references to `c.ID` are bound in one statement
- **THEN** they compare equal and hash equally

### Requirement: Binder compatibility corpus
Binding outcomes SHALL be checked against expectations captured from the released Ladybug `v0.22.1` library and committed with provenance: accept/reject agreement, exact error text, and output column names and types, covering nulls, Unicode constants, dates, aggregate aliases, and the LDBC regression queries. Binding semantics that do not depend on native text SHALL additionally be pinned by self-contained unit tests. No test run by `check` SHALL invoke the native library.

#### Scenario: Regression columns match captured native expectations
- **WHEN** each LDBC regression query is bound by Ladybug4j
- **THEN** column names and logical types equal the committed captured native expectations

#### Scenario: Oracle corpus coverage
- **WHEN** the binder corpus check runs
- **THEN** every supported function, every native binder error template in scope, and every unsupported feature identity has at least one corpus entry

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` and `AVG` over `INT64`, and `MIN` and `MAX` over `BOOL`, `INT64`, `DATE`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.22.1` result types: `INT128` for `SUM`, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING`, and `INT64`, and only `COUNT` is non-nullable

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic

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
- **THEN** the aggregate's argument is `p`'s internal ID, its unique name is the one native `v0.22.1` derives, the result column is still named `COUNT(p.ID)` or `COUNT(DISTINCT p.ID)`, and the plan scans no `p.ID` column for it

#### Scenario: Non-key count is unchanged
- **WHEN** a query binds `COUNT(p.firstName)`, or `COUNT(n.ID)` for an unlabeled `n` over several tables
- **THEN** the aggregate's argument is the property, as before the retarget

### Requirement: Projection, ordering, and limit
The bound projection SHALL record items, `DISTINCT`, order keys with direction, and `SKIP`/`LIMIT` as `INT64` literal values. `ORDER BY` SHALL resolve aliases and expressions under native `v0.22.1` scoping rules: after an aggregation or `DISTINCT`, an order key may name an aliased projection item by its alias or by its expression text. A non-literal `SKIP`/`LIMIT` MUST fail with the native message; negative values MUST fail with the native message.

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
