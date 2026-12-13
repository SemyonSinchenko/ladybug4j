# type-system Specification

## Purpose

The logical and physical type vocabulary of the contract tables, parameterized types with their identity and names, type support classes, and the types queries admit.

## Requirements

### Requirement: Logical type table
The contract SHALL contain one logical type table with exactly one row per native `LogicalTypeID` of Ladybug `v0.22.1`, stating the native name, `uint8` code, physical type (none for `DECIMAL`), Arrow format, support class, and provenance: the change that set the class, listed in `openspec/history/changes.md` or in progress under `openspec/changes/`; a change raising a class sets the provenance to itself. A serialized logical code no row declares MUST fail with a format error.

#### Scenario: Table matches the pinned native enumeration
- **WHEN** the logical type table is compared with the `LogicalTypeID` fixture test data and the `v0.22.1` serialized type fixtures
- **THEN** names, codes, and logical-to-physical pairings are identical, no native code is missing or extra, and a serialized type with an undeclared code fails with a format error

#### Scenario: Provenance names a recorded change
- **WHEN** the provenance column of every row is checked
- **THEN** each value names exactly one recorded change

### Requirement: Physical type table
The contract SHALL contain one physical type table with exactly one row per native `PhysicalTypeID` of `v0.22.1`, stating its native code, its fixed width in bytes, and its required value alignment. The width SHALL equal native `PhysicalTypeUtils::getFixedTypeSize`; types without a native fixed size SHALL be marked variable. Every row SHALL state alignment 1, because values are read without assuming address alignment.

#### Scenario: Widths agree with native
- **WHEN** the width and alignment columns are read
- **THEN** `BOOL`, `INT8`, and `UINT8` are 1; `INT16` and `UINT16` are 2; `INT32`, `UINT32`, and `FLOAT` are 4; `INT64`, `UINT64`, and `DOUBLE` are 8; `INT128`, `UINT128`, `INTERVAL`, and `INTERNAL_ID` are 16; `ANY`, `STRING`, `LIST`, `ARRAY`, `STRUCT`, and `POINTER` are variable; and every row states alignment 1

### Requirement: Native Arrow format column
Each logical type row SHALL record the Arrow C Data Interface format that the native oracle's `ArrowConverter::setArrowFormat` produces for it, without extension-type fallback, as a reference fact. Types the oracle cannot export, and types whose format depends on extra type information, SHALL state that instead of a format string. Ladybug4j's own export format is stated separately per row and may differ.

#### Scenario: Scalar formats match the oracle
- **WHEN** the Arrow column is read for the scalar types
- **THEN** `BOOL` is `b`, `INT64` and `SERIAL` are `l`, `INT32` is `i`, `DATE` is `tdD`, `TIMESTAMP` is `tsu:`, `TIMESTAMP_TZ` is `tsu:UTC`, `INTERVAL` is `tDu`, `INT128` is `d:38,0`, `UUID` is `w:16`, `STRING` is `u`, and `BLOB` is `z`

#### Scenario: Non-exportable and parameterized types
- **WHEN** the Arrow column is read for `ANY`, `POINTER`, `UINT128`, and `JSON`
- **THEN** each states that the oracle cannot export it
- **AND** `DECIMAL`, `LIST`, `ARRAY`, `MAP`, `STRUCT`, `UNION`, `NODE`, `REL`, `RECURSIVE_REL`, and `INTERNAL_ID` state a nested or parameterized format rather than a fixed string

### Requirement: Type support classes
Type support SHALL be one of four classes with a fixed `SupportStatus`: `QUERY` (bound, evaluated, returned; `IMPLEMENTED`), `SCAN` (decoded into vectors; `PARTIAL`), `CATALOG` (declared in metadata only; `PARTIAL`), `NONE` (vocabulary only; `PLACEHOLDER`). Every support decision SHALL read the row's class; no module keeps its own set, switch, or range of supported codes. The binder SHALL accept an operation over a type only for `QUERY`, the column decoder decode only `SCAN` or `QUERY`.

#### Scenario: Current support
- **WHEN** the table is read
- **THEN** `ANY` and `POINTER` are `CATALOG`, every other row, `BLOB`, `UUID` and `JSON` included, is `QUERY`, no row is `SCAN` or `NONE`, and `BLOB` is physical `STRING` with format `z`, `UUID` physical `INT128` with format `w:16`, and `JSON` physical `JSON` and not exportable by the oracle

#### Scenario: Binder rejects a type the table does not mark QUERY
- **WHEN** a query compares, projects, or calls a function over a `POINTER` property, whose class is `CATALOG`
- **THEN** binding fails with the stable `LBJ-binder-unsupported-types` diagnostic

#### Scenario: Column decoder agrees with the table
- **WHEN** a column layout is requested for a catalog column of each logical type
- **THEN** a layout is returned for exactly the types whose class is `SCAN` or `QUERY`, and every other type fails with the unsupported-feature diagnostic

### Requirement: Stable identifiers and native numeric encodings
Internal identifiers, enums, and type descriptors SHALL use stable explicit names or codes independent of Java enum ordinals and Arrow type ordinals. Native logical and physical type codes SHALL live in the contract type tables, and every other native numeric encoding in a dedicated compatibility package, each covered by a fixture or property test. Unknown native encodings MUST NOT be guessed.

#### Scenario: Ordinal-independent identity
- **WHEN** Java enum declaration order changes or an Arrow ordinal shifts
- **THEN** no internal identifier, serialized metadata value, diagnostic value, or native encoding changes

#### Scenario: Encoding round trip
- **WHEN** a compatibility-package or contract-table encoding is applied to and reversed from its documented native representation
- **THEN** the round trip matches the recorded `v0.22.1` fixture exactly

### Requirement: Maximum execution nesting depth
The contract limits SHALL include `MAX_NESTING_DEPTH` with value 32. Scalar leaves have depth zero and each parent-to-child edge adds one level. Execution shapes deeper than the limit SHALL fail before allocating buffers, and every nested execution consumer SHALL use this one constant.

#### Scenario: Depth boundary
- **WHEN** execution layouts with maximum root-to-leaf depths 32 and 33 are requested, and the sources are searched for an execution depth limit
- **THEN** depth 32 is accepted, depth 33 fails deterministically before reserving memory, and no copy of the limit exists outside the contract

### Requirement: Nested type admission
A nested type SHALL be query-admitted only when complete and every descendant is LIST, ARRAY, STRUCT, MAP, UNION, or a `QUERY` scalar leaf, `DECIMAL(p, s)` of any valid precision and scale included. A scan-only leaf stays scan-only inside any nested type; graph, extension, and other unsupported descendants SHALL fail before execution. A STRUCT SHALL have at least one field and a UNION at most 128 members. A parent row never promotes its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][], STRING[2][], STRUCT(a INT64, b STRING[]), MAP(STRING, INT64)[], or UNION(x INT64, y STRUCT(z DATE)) is projected
- **THEN** it binds with its complete child types, field names, array sizes and members, executes, and exports successfully

#### Scenario: Every query leaf family inside nested shapes
- **WHEN** lists, arrays, structs, maps and unions of integer-width (UINT8, INT16, INT32, UINT64, UINT32, INT8), floating (DOUBLE, FLOAT), exact (DECIMAL(9, 2), DECIMAL(38, 10), DECIMAL(4, 1), INT128), timestamp (all five units) and INTERVAL leaves are projected
- **THEN** each binds with its complete child types, executes, and exports with its leaf Arrow format: the integer formats, `g` and `f`, `decimal128` with the leaf's precision and scale, `tsu:`, `tsn:`, `tsu:UTC`, `tss:` and `tsm:`, and `tin`

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(POINTER), MAP(STRING, POINTER), UNION(a INT64, b NODE), or a STRUCT holding a POINTER value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

### Requirement: Graph value admission
A NODE (`_ID` INTERNAL_ID, `_LABEL` STRING) or REL (`_SRC`, `_DST` INTERNAL_ID, `_LABEL` STRING, `_ID` INTERNAL_ID), in that order then QUERY or SCAN scalar or admitted nested properties, SHALL be admitted at the top level, in a top-level LIST, and in an admitted path. A RECURSIVE_REL SHALL be admitted only at the top level with exactly `_NODES` LIST(NODE) then `_RELS` LIST(REL) of admitted elements. Incomplete types and graph values below another type SHALL be rejected, naming the path.

#### Scenario: Admitted value shapes
- **WHEN** `NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64, score INT32, tags STRING[])`, `REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID, w DOUBLE)`, lists of each, NODE and REL types with `SERIAL`, `INT8`, `UINT16`, `UINT64`, `DECIMAL(18, 2)`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_TZ`, `TIMESTAMP_NS`, and `INTERVAL` property fields, and `RECURSIVE_REL(_NODES LIST(NODE(_ID, _LABEL, id INT64)), _RELS LIST(REL(_SRC, _DST, _LABEL, _ID, w INT64)))` are checked
- **THEN** each is query-admitted

#### Scenario: Rejected value shapes
- **WHEN** a NODE with a POINTER property, a NODE without fields, a NODE whose first field is not `_ID`, `NODE[][]`, `LIST(LIST(NODE(...)))`, `STRUCT(a NODE)`, `STRUCT(a LIST(REL(...)))`, `MAP(STRING, REL)`, `RECURSIVE_REL[]`, a RECURSIVE_REL without fields, with `_RELS` before `_NODES`, or whose `_NODES` element has a POINTER property is checked
- **THEN** each is rejected with a detail naming the rejected path, and the reason for the nested cases is a graph value below another type

### Requirement: Parameterized logical types
A logical type SHALL carry the native extra information of its type ID: precision and scale for `DECIMAL`, the child for `LIST`, child and element count for `ARRAY`, ordered named fields for `STRUCT`, `NODE`, `REL`, and `UNION`, key and value for `MAP`, and MUST NOT be constructible without it. `MAP(K, V)` SHALL have physical type `LIST` of `STRUCT(KEY K, VALUE V)`, and `UNION` physical type `STRUCT` with first field `tag UINT16` then its members in order.

#### Scenario: Every extra-info shape is constructible
- **WHEN** `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)` are built
- **THEN** each reports its type ID and its extra information, and a nested child such as `STRUCT(a INT64[])[]` reports its children recursively

#### Scenario: Missing extra information is rejected
- **WHEN** a `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, or `UNION` type is requested from its type ID alone
- **THEN** construction fails deterministically and no type is produced

#### Scenario: MAP and UNION layouts
- **WHEN** `MAP(STRING, INT64)` and `UNION(x INT64, y STRING)` are built
- **THEN** the map is physical `LIST` with child `STRUCT(KEY STRING, VALUE INT64)`, and the union is physical `STRUCT` with fields `tag UINT16`, `x INT64`, `y STRING`

### Requirement: Type identity and names
Logical-type equality and hashing SHALL be structural over the type ID and the complete extra information, field names and order included, with the hash computed once per type. A type SHALL render its name in the native `LogicalType::toString` form: `DECIMAL(p, s)`, `child[]`, `child[n]`, `STRUCT(name type, ...)`, `MAP(K, V)`, `UNION(name type, ...)` without the tag field, and the bare name otherwise.

#### Scenario: Structural equality
- **WHEN** two separately built `STRUCT(a INT64, b STRING[])` types are compared
- **THEN** they are equal and have equal hash codes, while `STRUCT(b STRING[], a INT64)` and `STRUCT(a INT64, b STRING[2])` are each unequal to them

#### Scenario: Rendered names
- **WHEN** the types of the extra-info shape scenario are rendered
- **THEN** they read `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)`

### Requirement: Physical types and support come from the contract
A parameterized type's physical type and support class SHALL come from the contract type table, except `DECIMAL`, whose physical type follows its precision: `INT16` up to 4, `INT32` up to 9, `INT64` up to 18, `INT128` up to 38. A precision above 38, or a scale above the precision, MUST be rejected.

#### Scenario: Decimal physical type by precision
- **WHEN** `DECIMAL(4, 0)`, `DECIMAL(9, 2)`, `DECIMAL(18, 3)`, and `DECIMAL(38, 10)` are built, and `DECIMAL(39, 0)` and `DECIMAL(5, 6)` are requested
- **THEN** the first four are physical `INT16`, `INT32`, `INT64`, and `INT128`, and the last two fail deterministically
