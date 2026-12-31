# nested Specification

## Purpose

Defines binding and evaluation of LIST, ARRAY, STRUCT, MAP and UNION values: complete nested types, the implemented nested functions, list lambdas, field access, and nested comparison and key admission.

## Requirements

### Requirement: Complete nested query types
Binding SHALL preserve complete LIST, ARRAY, STRUCT, MAP and UNION types (child types, array sizes, field names, key and value types, members) through properties, expressions and results, admitting projection and the implemented nested functions only when every descendant is query-admitted. Constructors SHALL infer child types, `INT64` for untyped empty or all-null lists. Candidate tables disagreeing on a type parameter SHALL fail with the incompatible-property-type diagnostic.

#### Scenario: Constructors
- **WHEN** `RETURN [], [NULL], [1,NULL], [[1],[2]], array_value(1,2), {a: 1, b: 'x'}, map(['k'], [1]), union_value(n := 2), [{a: 1}, {a: 2}]` is prepared
- **THEN** the complete types are LIST(INT64) three times, LIST(LIST(INT64)), ARRAY(INT64,2), `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, `UNION(n INT64)` and `STRUCT(a INT64)[]`, with native result names

#### Scenario: Property mismatch across tables
- **WHEN** candidate tables disagree on a list's child type, an array's fixed size or a struct field type
- **THEN** binding fails with the incompatible-property-type diagnostic rather than discarding type parameters

#### Scenario: A nested cast would be needed
- **WHEN** `RETURN [{a: 1}, {b: 2}]` or `RETURN {a: 1} = {a: 'x'}` is prepared, or a constructor needs a runtime cast outside the implemented casts (a struct literal with a null field takes the type it meets, binder "Constant struct and string-list literals take the types they meet")
- **THEN** binding fails with the stable unsupported-cast diagnostic

### Requirement: Implemented list functions
The registry SHALL implement, with native overload order, arity, child-type resolution and result types, the list families of the scenario below with their aliases; RANGE only over `INT8` to `UINT64` and `SERIAL`. LIST_CONCAT, LIST_APPEND and LIST_PREPEND over an `ARRAY` first argument SHALL return `LIST` of its child type, such an operand in a query keeping its unsupported-cast diagnostic. A missing overload SHALL fail with the argument-mismatch binder error.

#### Scenario: Implemented families
- **WHEN** the implemented list families are enumerated
- **THEN** they are LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE, LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS, LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF, LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT, LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK, LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE, LIST_TRANSFORM, LIST_FILTER, LIST_REDUCE, LIST_SORT, LIST_REVERSE_SORT, LIST_DISTINCT, LIST_UNIQUE, LIST_ANY_VALUE, LIST_HAS_ALL, LIST_HAS_ANY, LIST_MIN, LIST_MAX, LIST_SUM, LIST_PRODUCT and LIST_TO_STRING, with only native overloads over admitted types

#### Scenario: Range overloads
- **WHEN** RANGE is called with two or three `INT64` arguments, and with arguments of another integer type such as `RANGE(CAST(1 AS UINT8), CAST(5 AS UINT8))`
- **THEN** the first binds as LIST(INT64), the second with the result type and values the binder corpus records, and RANGE over `INT128` stays unsupported

#### Scenario: Element and slice result types
- **WHEN** extraction and slicing are bound over LIST(INT64) and ARRAY(STRING,2)
- **THEN** extraction returns the child type and slicing returns LIST of that child type

#### Scenario: Length-changing functions over arrays
- **WHEN** LIST_CONCAT, LIST_APPEND and LIST_PREPEND are bound by the list function binder over an `INT64[2]` first argument, and `MATCH (p:Person) RETURN list_prepend([p.ID], 'a')` is bound
- **THEN** each result type is `INT64[]`, the same calls in a query fail with the unsupported-cast diagnostic of the `ARRAY` operand, and the last fails with a binder error naming `LIST_PREPEND`, `INT64[]` and `STRING`

#### Scenario: Unsupported list functions
- **WHEN** an array numerical function is requested
- **THEN** it fails through its stable unsupported category

#### Scenario: COLLECT result type
- **WHEN** `collect(p.firstName)` and `collect(DISTINCT p.ID)` are bound, and `collect(n)` over a node
- **THEN** the first two bind as `STRING[]` and `INT64[]`, the third as a list of the node type, and none is ever null

#### Scenario: Position of an untyped null
- **WHEN** `list_position([1,2], NULL)` and `list_position(NULL, 1)` are evaluated
- **THEN** the untyped null takes the other argument's type and both values are null

### Requirement: List element functions
The functions over one list's own elements SHALL follow native `v0.22.1` (`src/function/list`), except where native has a defect, over every admitted element type including nested ones, and through one element-level comparison and hash shared with nested comparison and keys:
- LIST_SORT orders ascending and LIST_REVERSE_SORT descending, both with nulls first, unless a sort-order text (`ASC`, `DESC`) or a null-order text (`NULLS FIRST`, `NULLS LAST`), matched ignoring ASCII case, says otherwise; any other text SHALL fail at run time with `Invalid sortOrder` or `Invalid nullOrder`. Equal elements keep their order. Nested elements sort with the nested order (native fails an assertion).
- LIST_DISTINCT keeps the first occurrence of each non-null element under nested equality and drops nulls; LIST_UNIQUE counts those elements as `INT64`.
- LIST_HAS_ALL and LIST_HAS_ANY test the non-null elements of the second list against the first; both lists SHALL have equal element types, otherwise binding fails with `Cannot bind <NAME> with parameter type <T1> and <T2>.`.
- LIST_MIN and LIST_MAX return the extreme non-null element, the first of equal ones, or null for a list without one; a nested element type SHALL fail binding with `Unsupported inner data type for <NAME>: <TYPE>`.
- LIST_ANY_VALUE returns the first non-null element, or null when there is none (native returns an uninitialized value).
- LIST_SUM and LIST_PRODUCT return the element type over the integer and floating types, skipping nulls, 0 and 1 for a list without a non-null element; an integer overflow SHALL fail with the scalar operator's overflow error (native wraps). `BOOL`, `STRING` and other non-numeric elements SHALL fail binding with the unsupported-inner-type error; `INT128`, `UINT128` and `DECIMAL` elements stay unsupported through the wide-numeric unsupported category.
- LIST_TO_STRING joins the non-null `STRING` elements with the separator; any other element type, and a non-`STRING` separator, keep the unsupported-cast diagnostic until text casts exist.
- A null list argument makes every result null.

#### Scenario: Sort orders
- **WHEN** `list_sort([3,NULL,1])`, `list_sort([3,NULL,1], 'DESC')`, `list_reverse_sort([3,NULL,1], 'NULLS LAST')`, `list_sort([3,NULL,1], 'asc', 'nulls last')`, `list_sort([[2,1],[1,NULL],NULL,[1]])` and `list_sort([3,1], 'X')` are evaluated
- **THEN** they are `[NULL,1,3]`, `[NULL,3,1]`, `[3,1,NULL]`, `[1,3,NULL]`, `[NULL,[1],[1,NULL],[2,1]]` and a run-time error `Invalid sortOrder`

#### Scenario: Distinct and unique
- **WHEN** `list_distinct([1,1,NULL,2])`, `list_unique([1,1,NULL,2])`, `list_distinct([NULL,NULL])` and `list_distinct([[1],[1],[2]])` are evaluated
- **THEN** they are `[1,2]`, `2`, `[]` and `[[1],[2]]`

#### Scenario: Membership of a second list
- **WHEN** `list_has_all([1,2,NULL],[NULL])`, `list_has_any([1,NULL],[NULL])`, `list_has_all([1,2],[1,4])` and `list_has_any([1,2],[2.0])` are evaluated
- **THEN** they are true, false, false and the binder error `Cannot bind LIST_HAS_ANY with parameter type INT64[] and DOUBLE[].`

#### Scenario: Extremes and any value
- **WHEN** `list_min(['b',NULL,'a'])`, `list_min([])`, `list_any_value([NULL,3,4])`, `list_any_value([NULL,NULL])` and `list_max([[1,2],[1,3]])` are evaluated
- **THEN** they are `'a'`, null, 3, null and the binder error `Unsupported inner data type for LIST_MAX: LIST`

#### Scenario: Sums and products
- **WHEN** `list_sum([NULL,1])`, `list_product([])`, `list_sum([1.5,2.5])`, `list_sum([9223372036854775807,1])` and `list_sum(['a'])` are evaluated
- **THEN** they are 1, 1, `4.0` as `DOUBLE`, the overflow error `Value 9223372036854775807 + 1 is not within INT64 range.` and the binder error `Unsupported inner data type for LIST_SUM: STRING`

#### Scenario: Joining strings
- **WHEN** `list_to_string(',', ['a',NULL,'b'])` and `list_to_string(',', [1,2])` are evaluated
- **THEN** the first is `'a,b'` and the second fails with the unsupported-cast diagnostic

#### Scenario: Rows of very different lengths
- **WHEN** the element functions run over a list column whose rows hold thousands of elements, a few, none and null, in every execution tier with one and four workers
- **THEN** every tier returns the values of the interpreted single-worker run, and warmed batches allocate only their shells

### Requirement: List value semantics
Constructors SHALL preserve null elements. Extraction SHALL be 1-based, negative indices counting from the end, failing for zero or out-of-range indices with a runtime error naming the index. Slices SHALL use inclusive normalized endpoints. `IN` SHALL use LIST_CONTAINS semantics: true when a non-null element equals the value, null when none does and the list holds a null element, otherwise false, and null for a null list or value. This is beyond native `v0.22.1` (upstream #1816, #1217), whose unmatched null elements do not turn false into null; only top-level null elements make a membership unknown. `RANGE` with step 0 SHALL fail with a runtime error naming the step. `INTERVAL` elements compare under expression/scalar-engine "Interval equality and order".

#### Scenario: Extraction errors
- **WHEN** [10,20] is extracted at indices 1, -1, 0 and 3
- **THEN** the first two values are 10 and 20, index zero fails with a runtime error stating that positions are 1-based, and index 3 with a runtime error naming the out-of-range index 3

#### Scenario: Slice endpoints
- **WHEN** LIST_SLICE([10,20,30], 2, -1) and LIST_SLICE([10,20,30], 3, 1) execute
- **THEN** they return [20,30] and [] respectively

#### Scenario: Membership with nulls
- **WHEN** 2 IN [1,NULL], 1 IN [1,NULL], NULL IN [1,NULL], 0 IN [NULL], '' IN ['a', NULL], false IN [true, NULL], 2 IN [1,3] and 0 IN [] execute
- **THEN** the values are null, true, null, null, null, null, false and false respectively

#### Scenario: Membership over lists built per row
- **WHEN** `5 IN [a.x, 3]`, `NOT (2 IN [a.x, 3])` and `list_contains([a.x, 2], a.y)` run over rows where `a.x` and `a.y` are sometimes null, in every codegen mode with one and four workers
- **THEN** a row whose list misses the value and holds a null is null, and a filter on such a row keeps no row

#### Scenario: Range endpoints and errors
- **WHEN** RANGE(1,3), RANGE(3,1,-1), RANGE(3,1) and RANGE(1,3,0) execute
- **THEN** they return [1,2,3], [3,2,1], [] and a runtime error naming the zero step respectively

#### Scenario: Interval membership
- **WHEN** `interval('24 hours') IN [interval('1 day')]`, `list_contains([interval('1 month')], interval('30 days'))` and `list_position([interval('1 day')], interval('24 hours'))` are evaluated
- **THEN** they are true, true and 1

### Requirement: Lexical list lambda binding
LIST_TRANSFORM and LIST_FILTER SHALL bind lambda parameters to the input child type in a temporary lexical scope with arity checks; captured outer expressions and query parameters SHALL stay in the parent domain. LIST_FILTER SHALL require a BOOL body; LIST_TRANSFORM SHALL return LIST of the body's admitted type. LIST_REDUCE SHALL bind its first parameter to the accumulator and its second to the element, both of the child type, and SHALL fail binding with `LIST_REDUCE requires a lambda expression with two parameters, got <N>.` for another arity and with `LIST_REDUCE requires the result type of lambda expression be <CHILD>, got <TYPE>.` for a body of another type (native accepts both and returns undefined values). A parameter name already in scope SHALL fail with a binder error naming it. Scope SHALL restore after success or failure.

#### Scenario: Captured outer value
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > n.threshold)` is bound with INT64 list and threshold properties
- **THEN** `x` denotes the list element, `n.threshold` the current parent row, and no lambda variable escapes into later projections

#### Scenario: Nested lambda reusing a parameter name
- **WHEN** `RETURN list_transform([[1]], x -> list_transform(x, x -> x))` is bound
- **THEN** binding fails with a binder error naming the existing variable `x`, and the binder scope is restored as before the outer lambda

#### Scenario: Unsupported body remains unsupported
- **WHEN** a lambda body needs a construct that is not implemented
- **THEN** it fails with that construct's stable diagnostic

#### Scenario: Arithmetic lambda body
- **WHEN** `RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)` is bound and executed
- **THEN** it returns `[3, 5, NULL]` typed `LIST(INT64)`

#### Scenario: Query parameters in lambda and quantifier bodies
- **WHEN** `MATCH (n:T) RETURN list_filter(n.values, x -> x > $min)` runs with `min` an `INT64`, and `RETURN all(x IN [1, 2] WHERE x > $p)` with `p` = 0
- **THEN** each parameter binds as a query parameter, not a lambda variable, the filter uses the supplied value, and the quantifier returns `true`

### Requirement: List lambda child domains
LIST_TRANSFORM, LIST_FILTER and the quantifiers SHALL traverse selected parents and their elements in order using bounded child batches, including lists larger than one batch. Parent captures SHALL broadcast from their owning row. Transform SHALL preserve child order and result nulls; filter SHALL keep only valid true predicate results. Null parents SHALL remain null and empty parents empty; input parent selections stay unchanged. LIST_REDUCE SHALL fold each selected parent's elements left to right, starting from the first element, stepping all parents of a bounded chunk one element position at a time; a parent with one element returns it without evaluating the body, and an empty parent SHALL fail with the run-time error `Cannot execute list_reduce on an empty list.` in parent order with the body's own errors.

#### Scenario: Reduce over rows
- **WHEN** `list_reduce([1,2,3], (x,y) -> x*10+y)`, `list_reduce(['a','b','c'], (x,y) -> x+y)`, `list_reduce([1,NULL,3], (x,y) -> x+y)`, `list_reduce([[1],[2]], (x,y) -> list_concat(x,y))`, `list_reduce([], (x,y) -> x+y)` and, over a table, `list_reduce(list_distinct(n.v), (a,b) -> a+b+n.t)` with rows of thousands of elements and of one are evaluated
- **THEN** they are 123, `'abc'`, null, `[1,2]`, the empty-list run-time error, and each row's fold with its own captured `n.t`

#### Scenario: Filter null predicate
- **WHEN** LIST_FILTER([1,NULL,3], x -> x > 1) executes
- **THEN** it returns [3]

#### Scenario: Long captured list
- **WHEN** selected parents carry different thresholds and lists spanning several child batches
- **THEN** each filter uses its own parent's threshold, elements occur once in order, and input parent selections remain unchanged

#### Scenario: First child error
- **WHEN** several parent lists contain failing lambda conversions
- **THEN** every tier reports the row reference evaluator's error: within the first child batch holding a failure, the first failing body node at its lowest failing element, at that element's parent row, with source and row context, and no partial batch is published

### Requirement: Nested comparison and key admission
Comparisons, grouping, DISTINCT, COUNT and COUNT(DISTINCT) SHALL admit query-supported nested shapes with nested equality, hashing and lexicographic order. Types differing only in top-level field or member names compare by name and value; names differing deeper, also between map key and `MAP_EXTRACT` key, fail with `LBJ-binder-unsupported-types`. Different type IDs MUST fail with a binder error naming both. Nested ORDER BY keys and MIN/MAX SHALL fail before sort state exists.

#### Scenario: Nested null comparison
- **WHEN** lists [1,NULL] and [1,2] are compared
- **THEN** the first sorts lexicographically greater, two [1,NULL] values compare equal, and a null parent produces a null comparison

#### Scenario: Grouping and distinct
- **WHEN** repeated empty, null and null-element lists, and stored struct, map and union values with null parents, fields and members, are grouped, counted or returned with DISTINCT
- **THEN** equal values share one key under the grouping null policy, a null union and a valid union with a null member are different keys, and COUNT skips null parents and preserves multiplicity

#### Scenario: Struct and union comparison
- **WHEN** `{a: 1, b: 'x'} = {a: 1, b: 'x'}`, `{a: 1} = {b: 1}`, `{a: 1, b: 2} = {b: 2, a: 1}`, `{a: 1} < {a: 2}` and `union_value(a := 1) = union_value(b := 1)` are evaluated
- **THEN** they return true, false, false, true and false

#### Scenario: Type mismatch
- **WHEN** `RETURN [1,2] = map([1],[2])` is prepared
- **THEN** it fails with a binder error naming `INT64[]` and `MAP(INT64, INT64)`

#### Scenario: Names differing below the top level
- **WHEN** `RETURN [{a: 1}] = [{b: 1}]` or `RETURN map_extract(map([{a: 1}], [2]), {b: 1})` is prepared
- **THEN** binding fails with `LBJ-binder-unsupported-types` before planning

#### Scenario: Unsupported order key
- **WHEN** ORDER BY uses a LIST key, and `MATCH (t:T) RETURN t.u ORDER BY t.u` is prepared over a UNION property
- **THEN** both fail before allocating sort state, the second with a binder error naming `t.u` and its type `UNION(x INT64, y STRING)`, and ordering by a scalar while returning a list stays valid

### Requirement: Field access
Property access on a STRUCT expression SHALL bind as `STRUCT_EXTRACT(expr, name)`. `STRUCT_EXTRACT` and `UNION_EXTRACT` SHALL take a STRING literal key matched case-insensitively and return the field's or member's complete type; an unknown or non-literal key fails with a binder error naming the key. Property access on a MAP, UNION or other non-pattern, non-graph type SHALL fail with a binder error naming the expression, its type and the expected types.

#### Scenario: Field access forms
- **WHEN** `RETURN {a: 1}.A, struct_extract({a: [1,2], b: {c: 1}}, 'b').c` is prepared
- **THEN** both bind as `STRUCT_EXTRACT` and return INT64 values

#### Scenario: Field access errors
- **WHEN** `RETURN {a: 1}.z`, `RETURN struct_extract({a: 1}, 1)`, `RETURN union_extract(union_value(a := 1), 'z')` and `RETURN map(['a'], [1]).a` are prepared
- **THEN** each fails with a binder error, the first and third naming the invalid field `z`, the second an invalid empty field name, and the last the type `MAP(STRING, INT64)`

### Requirement: Implemented struct, map and union functions
The registry SHALL implement `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`/`ELEMENT_AT`, `MAP_KEYS`, `MAP_VALUES`, `SIZE`/`CARDINALITY` over MAP, `UNION_VALUE`, `UNION_TAG` and `UNION_EXTRACT` with native overloads, arity and result types, bind failures being binder errors naming the offending argument or field. Other functions or overloads SHALL keep their stable unsupported diagnostic; an argument native cannot resolve binds or fails as the binder corpus records.

#### Scenario: Struct packing names
- **WHEN** `RETURN struct_pack(a := 1, b := 2)`, `RETURN struct_pack(1)` and `RETURN {a: 1, a: 2}` are prepared
- **THEN** the first returns `STRUCT(a INT64, b INT64)`, the second fails with a binder error naming the argument `1` whose field name cannot be inferred, and the third with one naming the duplicate field `a`

#### Scenario: Map function types
- **WHEN** `MAP_EXTRACT`, `MAP_KEYS`, `MAP_VALUES` and `SIZE` are bound over `MAP(STRING, INT64)`
- **THEN** they return `INT64[]`, `STRING[]`, `INT64[]` and `INT64`, and `map_extract(map([1],[2]), 'x')` fails at prepare with an error stating that the map key and extract key types do not match

#### Scenario: Union function types
- **WHEN** `UNION_VALUE(5)`, `UNION_VALUE(k := 'z')`, `UNION_TAG` and `UNION_EXTRACT(u, 'y')` are bound over `UNION(x INT64, y STRING)` values, and `UNION_EXTRACT(u, 'tag')` is executed
- **THEN** they return `UNION( INT64)` (one member with an empty name), `UNION(k STRING)`, `STRING` and `STRING`, the tag extraction returns the `UINT16` result the binder corpus records, and `union_value(a := 1, b := 2)` fails with the argument-mismatch binder error

#### Scenario: Arguments native cannot resolve
- **WHEN** an untyped `NULL` is the struct, map or union argument of one of these functions, or the key argument of `MAP_EXTRACT`
- **THEN** binding either succeeds with the recorded result or fails deterministically with the stable unsupported diagnostic recorded in the binder corpus

### Requirement: Struct and union value semantics
`STRUCT_PACK` SHALL produce a valid struct keeping its argument values and nulls; `STRUCT_EXTRACT` returns the field, null for a null struct. Struct equality SHALL need equal field names and values in order, nested nulls equal; order is field by field, a nested null greater. `UNION_VALUE` SHALL produce a valid one-member union, even over null; `UNION_TAG` returns the active member's name, `UNION_EXTRACT` the member's value when active; else null. Unions compare tags first, then values.

#### Scenario: Struct with null field
- **WHEN** `RETURN {a: 1, b: NULL}.b, {a: 1, b: 'x'}.a` executes over a STRING-typed `b`
- **THEN** it returns null and 1, and the packed struct itself is not null

#### Scenario: Nested null ordering
- **WHEN** a valid `STRUCT(a INT64)` with a null `a` is compared with `{a: 1}` using `<` and `=`
- **THEN** `{a: 1}` is less than it, the two are not equal, and two structs with null `a` are equal

#### Scenario: Null member is not a null union
- **WHEN** `RETURN union_tag(union_value(a := NULL)), union_tag(u)` executes with `u` a null stored union
- **THEN** it returns `a` and null

#### Scenario: Extract inactive member
- **WHEN** `union_extract(u, 'y')` executes over stored `UNION(x INT64, y STRING)` rows of each member
- **THEN** rows with member `y` return their string, and every other row, including a null union, returns null

### Requirement: Map value semantics
`MAP(keys, values)` SHALL pair equal-length lists in order, keeping duplicate and null keys, and fail with a runtime error for unaligned lists. `MAP_EXTRACT` SHALL return a list of every value whose key equals the argument, in entry order, never matching a null key. `MAP_KEYS`, `MAP_VALUES` and `SIZE` SHALL return keys, values (nulls kept) and entry count.

#### Scenario: Duplicate and absent keys
- **WHEN** `map_extract(map([1,1],[2,3]), 1)`, `element_at(map(['a'],[1]), 'b')` and `size(map([1,2],[3,4]))` execute
- **THEN** they return [2,3], [] and 2

#### Scenario: Unaligned lists
- **WHEN** `map([1],[2,3])` executes
- **THEN** it fails with a runtime error stating that the key and value lists are unaligned, and publishes no partial batch

#### Scenario: Nulls in maps
- **WHEN** `map_values(map([1,2],[3,NULL]))`, `map_keys(map([1,NULL],[3,4]))`, `map_extract(map([NULL, 1], [5, 6]), 0)` and `map_extract(map([NULL, 'a'], [5, 6]), '')` execute
- **THEN** they return [3,NULL], [1,NULL], [] and []

#### Scenario: Interval map key
- **WHEN** `map_extract(map([interval('1 day')], [1]), interval('24 hours'))` is evaluated
- **THEN** it returns `[1]`
