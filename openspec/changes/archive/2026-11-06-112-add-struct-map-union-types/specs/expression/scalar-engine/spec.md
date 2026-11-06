# Spec Delta

## ADDED Requirements

### Requirement: Struct value semantics
`STRUCT_PACK` SHALL produce a valid struct whose fields keep their argument values and nulls. `STRUCT_EXTRACT` SHALL return the field value of a valid struct and null for a null struct. Equality SHALL require equal field names and values in order, nested nulls compare equal, and ordering is field by field with a nested null ordering greater, as native `v0.22.1` does.

#### Scenario: Struct with null field
- **WHEN** `RETURN {a: 1, b: NULL}.b, {a: 1, b: 'x'}.a` executes over a STRING-typed `b`
- **THEN** it returns null and 1, and the packed struct itself is not null

#### Scenario: Nested null ordering
- **WHEN** a valid `STRUCT(a INT64)` with a null `a` is compared with `{a: 1}` using `<` and `=`
- **THEN** `{a: 1}` is less than it, the two are not equal, and two structs with null `a` are equal

### Requirement: Map value semantics
`MAP(keys, values)` SHALL pair equal-length lists in order, keeping duplicate and null keys as native does with its default key check disabled, and fail with `Unaligned key list and value list.` otherwise. `MAP_EXTRACT` SHALL return a list of every value whose key equals the argument, in entry order. `MAP_KEYS`, `MAP_VALUES` and `SIZE` SHALL return keys, values and entry count.

#### Scenario: Duplicate and absent keys
- **WHEN** `map_extract(map([1,1],[2,3]), 1)`, `element_at(map(['a'],[1]), 'b')` and `size(map([1,2],[3,4]))` execute
- **THEN** they return [2,3], [] and 2

#### Scenario: Unaligned lists
- **WHEN** `map([1],[2,3])` executes
- **THEN** it fails with `Runtime exception: Unaligned key list and value list.` and publishes no partial batch

#### Scenario: Null values keep their nulls
- **WHEN** `map_values(map([1,2],[3,NULL]))` and `map_keys(map([1,NULL],[3,4]))` execute
- **THEN** they return [3,NULL] and [1,NULL]; native `v0.22.1` returns 0 in place of these fixed-width nulls, and this recorded divergence is pinned by a test

### Requirement: A null map key never matches
`MAP_EXTRACT` SHALL never match an entry whose key is null, whatever the argument. This is a recorded divergence from native `v0.22.1`, which compares the zeroed bytes under a null key.

#### Scenario: A null key never matches
- **WHEN** `map_extract(map([NULL, 1], [5, 6]), 0)` and `map_extract(map([NULL, 'a'], [5, 6]), '')` execute
- **THEN** both return []; native `v0.22.1` returns [5] for each, and this recorded divergence is pinned by a test

### Requirement: Union value semantics
`UNION_VALUE` SHALL produce a valid one-member union, even over a null argument. `UNION_TAG` SHALL return the active member name, or null for a null union. `UNION_EXTRACT` SHALL return the member value when that member is active and null otherwise, a recorded divergence from native's stored inactive bytes. Equality and ordering SHALL compare tags first, then active values.

#### Scenario: Null member is not a null union
- **WHEN** `RETURN union_tag(union_value(a := NULL)), union_tag(u)` executes with `u` a null stored union
- **THEN** it returns `a` and null

#### Scenario: Extract inactive member
- **WHEN** `union_extract(u, 'y')` executes over stored `UNION(x INT64, y STRING)` rows of each member
- **THEN** rows with member `y` return their string and every other row, including a null union, returns null; native `v0.22.1` returns the inactive member's stored bytes (0 for an INT64 member), and this recorded divergence is pinned by a test

### Requirement: Struct, map and union execution allocation and lifetime
Struct, map and union expression execution SHALL reuse governed output capacity, allocate no object per row, field, entry or member, and allocate no heap array or native buffer per warmed stable-capacity batch. Output size arithmetic SHALL be checked before writes, and failure SHALL discard untransferred output.

#### Scenario: Capacity is warm
- **WHEN** ThreadMXBean measures warmed batches of `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`, `UNION_VALUE` and struct comparison inside reserved capacity
- **THEN** heap allocation stays within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch

### Requirement: Struct, map and union reference and tier equivalence
The row reference evaluator SHALL call the same per-value definitions as the generated struct, map and union kernels. Interpreted, eager and adaptive execution SHALL agree on values, validity, selections and first errors.

#### Scenario: Seeded nested differential test
- **WHEN** random struct, map and union values with null parents, null fields, null members, slices, flat inputs and every selection form evaluate in the row reference, interpreted, eager and adaptive modes
- **THEN** all modes return equal typed values and errors
