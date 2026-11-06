# Spec Delta

## MODIFIED Requirements

### Requirement: Parameterized property types stay unsupported in expressions
A property whose catalog type is `DECIMAL` SHALL bind with its parameterized type when every candidate table declares the same type. Any use of it in an expression or projection MUST fail with `LBJ-binder-unsupported-types` and the same message as before this change. `STRUCT`, `MAP` and `UNION` properties follow the recursive nested admission instead.

#### Scenario: Decimal property use
- **WHEN** a query projects a property declared as `DECIMAL(18, 3)`
- **THEN** binding fails with `LBJ-binder-unsupported-types` before planning

#### Scenario: Nested property use
- **WHEN** a query projects a property declared as `STRUCT(a INT64)`
- **THEN** binding succeeds with the complete type `STRUCT(a INT64)`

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

## ADDED Requirements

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
- **THEN** they return `UNION( INT64)` (one member with an empty name), `UNION(k STRING)`, `STRING` and `STRING`; `union_value(a := 1, b := 2)` fails with native's argument-mismatch message, and `UNION_EXTRACT(u, 'tag')` fails with the stable unsupported-types diagnostic because its UINT16 result is not a query type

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
