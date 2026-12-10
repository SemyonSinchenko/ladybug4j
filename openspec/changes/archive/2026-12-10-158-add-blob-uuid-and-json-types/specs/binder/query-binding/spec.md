## MODIFIED Requirements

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

## ADDED Requirements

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

