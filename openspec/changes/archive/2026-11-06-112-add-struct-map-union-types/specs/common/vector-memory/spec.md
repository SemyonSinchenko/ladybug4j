# Spec Delta

## MODIFIED Requirements

### Requirement: Nested execution forms
Nested execution SHALL use the existing vector hierarchy with ordered children: LIST with int32 offsets and one child, FIXED_LIST with a positive fixed size and one child, STRUCT with ordered named children, and DENSE_UNION with int8 type IDs, int32 offsets, member children and an execution-only parent validity bitmap. Metadata SHALL distinguish these execution forms from native logical physical-type codes.

#### Scenario: Every structural form
- **WHEN** list, fixed-list, struct and dense-union vectors containing scalar or nested children are constructed
- **THEN** their buffers match the corresponding Arrow physical layout, including independent child counts, plus the dense union's parent validity bitmap, and no second owning column hierarchy is created

#### Scenario: Invalid structural schema
- **WHEN** a schema declares duplicate field names, a nonpositive fixed-list size, no union members, more than 128 union members, or union IDs other than consecutive declaration-order IDs starting at zero
- **THEN** shape construction fails deterministically before any buffer allocation

#### Scenario: Native metadata is preserved
- **WHEN** MAP and UNION declarations are inspected after constructing nested execution layouts
- **THEN** MAP still declares native LIST of STRUCT(KEY, VALUE), UNION still declares native STRUCT(tag UINT16, members), and dense-union execution metadata does not change either declaration

### Requirement: Nested validity and empty children
Nullable list, fixed-list, struct and dense-union parents SHALL have validity independent of child validity. A null dense-union row SHALL reference a null value of member zero, so the union exports without a validity buffer. A valid union row MAY reference a null active value. Zero-length child domains SHALL be supported without relaxing positive top-level batch capacity. Publication SHALL clear validity tails at every published nullable node.

#### Scenario: Empty versus null
- **WHEN** rows contain an empty list, a null list, a list with a null element, a null struct and a valid struct with null fields
- **THEN** every case remains distinguishable through slicing, copying and publication, including when a list child has zero values

#### Scenario: Union null
- **WHEN** one union row is null, a second is valid with a null active member value, and a third is valid with a valid member value
- **THEN** in execution the first is null and the second and third are not, the first two both reference a null member value (member zero for the null row), and export publishes the type IDs, offsets and member children without adding a union validity buffer

## ADDED Requirements

### Requirement: Union parent validity in nested operations
Shared nested copy, hash, equality and comparison SHALL treat a null union row as null by its parent validity, never by its active value. A valid union with a null active value SHALL hash and compare as a non-null union whose active member value is null, as native `v0.22.1` does.

#### Scenario: Null union versus null member
- **WHEN** a null union row and a valid `UNION(a INT64)` row with a null `a` value are grouped, compared and copied
- **THEN** they form two different keys, a copy preserves both the parent validity and the member null, and two valid rows with null `a` values are equal
