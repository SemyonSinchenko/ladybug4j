# Spec Delta

## ADDED Requirements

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
- **WHEN** `id(x)` is bound for an argument that is not a node or relationship pattern but matches an overload
- **THEN** the outcome is exactly that of binding `STRUCT_EXTRACT(x, "_ID")`; while `STRUCT_EXTRACT` is unsupported this fails with `LBJ-function-unsupported-builtin`

### Requirement: The id function matches native's overloads
`id()` SHALL bind its arguments first, then match them against the overloads `(NODE)`, `(REL)` and `(STRUCT)` by native cast-cost matching. An argument list that matches no overload SHALL fail with native's "did not receive correct arguments" message. Its expected lines are the overload signatures, with no return type.

#### Scenario: Unsupported argument type
- **WHEN** `MATCH (a:Person) RETURN id(1)` is bound
- **THEN** binding fails with the captured native message `Function ID did not receive correct arguments:` that lists `(INT64)` as actual and `(NODE)`, `(REL)`, `(STRUCT)` as expected

#### Scenario: Wrong arity
- **WHEN** `MATCH (a:Person) RETURN id(a, a)` is bound
- **THEN** binding fails with the captured native argument-mismatch message for `ID`

## MODIFIED Requirements

### Requirement: Function registry descriptors
The function registry SHALL expose scalar, aggregate, table, and rewrite descriptor families by upper-cased native name. Each resolved scalar or aggregate overload SHALL declare parameter and return types, null rule, determinism, side effects, error behavior, a scalar implementation identity, vector capability, and a codegen ABI version. A rewrite function set SHALL declare its native overloads as parameter-type lists in native order and nothing else, because native rewrite functions have no return type and no kernel. Table functions SHALL be explicit placeholders until a change implements them; a placeholder table function fails with the stable unsupported-feature diagnostic. A native rewrite function without a registered rewrite set SHALL fail with `LBJ-function-unsupported-builtin` after its arguments are bound.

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

### Requirement: Registry version pinning
Comparisons and `COUNT` SHALL register every native overload, with overloads over unsupported types marked `UNIMPLEMENTED`. A committed native function-name list SHALL separate natively known functions (`LBJ-function-unsupported-builtin`) from unknown ones (native catalog message). `FunctionRegistry.VERSION` SHALL be pinned together with a fingerprint of every descriptor, every rewrite function set, and the name list, so any registry change fails the build until the version changes. Verifying the name list MUST NOT need the `ladybug/` checkout.

#### Scenario: Known but unsupported function
- **WHEN** `MATCH (p:Person) RETURN lower(p.firstName)` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

#### Scenario: Unbumped change
- **WHEN** a descriptor or a rewrite function set changes without a version bump
- **THEN** `./gradlew check` fails
