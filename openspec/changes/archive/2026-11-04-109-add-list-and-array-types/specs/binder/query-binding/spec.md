# Spec Delta

## MODIFIED Requirements

### Requirement: Parameterized property types stay unsupported in expressions
A property whose catalog type is `DECIMAL`, `STRUCT`, `MAP`, or `UNION` SHALL bind with its parameterized type when every candidate table declares the same type. Any use of it in an expression or projection MUST fail with `LBJ-binder-unsupported-types` and the same message as before this change.

#### Scenario: Nested property use
- **WHEN** a query projects a property declared as `STRUCT(a INT64)`
- **THEN** binding fails with `LBJ-binder-unsupported-types` before planning

## ADDED Requirements

### Requirement: Complete list and array query types
Binding SHALL preserve complete LIST/ARRAY types through properties, expressions and results. It SHALL admit projection and the declared list function subset only when every descendant is query-admitted. Constructors SHALL use pinned native child-type inference, including INT64 for untyped empty or all-null lists; a required runtime cast outside the current scalar subset SHALL retain the unsupported-cast diagnostic.

#### Scenario: Empty and null constructors
- **WHEN** `RETURN [], [NULL], [1,NULL], [[1],[2]], array_value(1,2)` is prepared
- **THEN** the complete types are LIST(INT64), LIST(INT64), LIST(INT64), LIST(LIST(INT64)) and ARRAY(INT64,2), with native result names

#### Scenario: Property mismatch across tables
- **WHEN** candidate tables disagree on a list's child type or an array's fixed size
- **THEN** binding applies the existing incompatible-property-type diagnostic rather than discarding type parameters

### Requirement: Declared list function tranche
The binder SHALL implement the enumerated list function families and their native aliases with native overload order, arity, child-type resolution and result types. RANGE SHALL be limited to INT64. Native-valid unlisted functions or overloads SHALL retain their stable unsupported diagnostic; a missing native overload SHALL retain the native mismatch diagnostic.

#### Scenario: Registered function families
- **WHEN** the implemented list families are enumerated
- **THEN** they include LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE, LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS, LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF, LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT, LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK, LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE, LIST_TRANSFORM and LIST_FILTER, with only native overloads over admitted types

#### Scenario: Range overloads
- **WHEN** RANGE is called with two or three INT64 arguments
- **THEN** it binds as LIST(INT64); other integer widths retain their current unsupported type status

#### Scenario: Element and slice result types
- **WHEN** extraction and slicing are bound over LIST(INT64) and ARRAY(STRING,2)
- **THEN** extraction returns the child type and slicing returns LIST of that child type, preserving native overloads

#### Scenario: Unsupported list additions
- **WHEN** LIST_REDUCE, LIST_SORT, COLLECT or an array numerical function is requested
- **THEN** it fails through its existing unsupported category without being advertised as implemented

### Requirement: Lexical list lambda binding
LIST_TRANSFORM and LIST_FILTER SHALL bind their lambda parameters to the input child type in a temporary lexical scope, with native arity checks. Captured outer expressions SHALL remain in the parent domain. LIST_FILTER SHALL require a BOOL body; LIST_TRANSFORM SHALL return LIST of the body's complete admitted type. A parameter name already in scope SHALL be rejected, as native does. Scope SHALL restore after success or failure.

#### Scenario: Captured outer value
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > n.threshold)` is bound with INT64 list and threshold properties
- **THEN** x denotes the list element, n.threshold denotes the current parent row and no lambda variable escapes into subsequent projections

#### Scenario: Nested lambda reusing a parameter name
- **WHEN** a nested list-transform lambda reuses its enclosing lambda's parameter name, as in `RETURN list_transform([[1]], x -> list_transform(x, x -> x))`
- **THEN** binding fails with native's `Binder exception: Variable x already exists.` and the binder scope is restored as before the outer lambda

#### Scenario: Unsupported body remains unsupported
- **WHEN** a lambda body needs arithmetic, parameters or another not-yet-implemented construct
- **THEN** it fails with that construct's existing stable diagnostic instead of extending a later change's scope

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
