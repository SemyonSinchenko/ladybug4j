## MODIFIED Requirements

### Requirement: Top-level graph value admission
A NODE or REL type SHALL be query-admitted only as a complete type: fields `_ID` (INTERNAL_ID) and `_LABEL` (STRING) for a node, `_SRC`, `_DST` (INTERNAL_ID), `_LABEL` (STRING) and `_ID` (INTERNAL_ID) for a relationship, in that order, then property fields. Each property field SHALL be a QUERY or SCAN scalar leaf or a query-admitted nested type. A complete NODE or REL SHALL be admitted at the top level, as the element type of a top-level graph list, and inside an admitted path value. A field-less NODE or REL, and any other NODE, REL or RECURSIVE_REL below another type, SHALL stay rejected.

#### Scenario: Admitted value shapes
- **WHEN** `NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64, score INT32, tags STRING[])` and `REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID, w DOUBLE)` are checked
- **THEN** both are query-admitted

#### Scenario: Integer-width property fields
- **WHEN** a NODE with a `SERIAL` primary key and `INT8`, `UINT16` and `UINT64` property fields is checked
- **THEN** it is query-admitted

#### Scenario: Exact numeric property fields
- **WHEN** a NODE with `DECIMAL(18, 2)`, `INT128` and `UINT128` property fields is checked
- **THEN** it is query-admitted

#### Scenario: Timestamp property fields
- **WHEN** a NODE with `TIMESTAMP` and `TIMESTAMP_TZ` property fields and a REL with a `TIMESTAMP_NS` property field are checked
- **THEN** both are query-admitted

#### Scenario: Rejected value shapes
- **WHEN** a NODE with a POINTER property field, a NODE without fields, a NODE whose first field is not `_ID`, `NODE[][]`, `STRUCT(a NODE)`, `MAP(STRING, REL)` or `RECURSIVE_REL[]` is checked
- **THEN** each is rejected with a detail naming the rejected path, and the reason for the nested cases is a graph value below another type

#### Scenario: Interval property fields
- **WHEN** a NODE or REL has an INTERVAL property field
- **THEN** the complete type is query-admitted

### Requirement: Path value admission
A RECURSIVE_REL type SHALL be query-admitted only as a complete top-level type with exactly the fields `_NODES` LIST(NODE) and `_RELS` LIST(REL), in that order, whose element types are admitted complete NODE and REL types. A field-less RECURSIVE_REL, other fields or field order, and a RECURSIVE_REL below another type SHALL be rejected with a detail naming the rejected path.

#### Scenario: Admitted path shape
- **WHEN** `RECURSIVE_REL(_NODES LIST(NODE(_ID, _LABEL, id INT64)), _RELS LIST(REL(_SRC, _DST, _LABEL, _ID, w INT64)))` is checked
- **THEN** it is query-admitted

#### Scenario: Rejected path shapes
- **WHEN** a RECURSIVE_REL without fields, one with `_RELS` before `_NODES`, one whose `_NODES` element has a POINTER property, or `LIST(RECURSIVE_REL(...))` is checked
- **THEN** each is rejected with a detail naming the rejected path

### Requirement: Recursive list and array admission
Nested query support SHALL require a complete type whose every descendant is LIST, ARRAY, STRUCT, MAP, UNION or an existing QUERY scalar leaf, `DECIMAL(p, s)` of any valid precision and scale included. A scan-only leaf SHALL stay scan-only inside any nested type. Graph, extension and other unsupported descendants SHALL fail before execution. A STRUCT SHALL have at least one field, and a UNION at most 128 members. A parent support row SHALL never promote its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][], STRING[2][], STRUCT(a INT64, b STRING[]), MAP(STRING, INT64)[], or UNION(x INT64, y STRUCT(z DATE)) is projected
- **THEN** it binds with its complete child types, field names, array sizes and members, executes, and exports successfully

#### Scenario: Integer-width leaves in nested shapes
- **WHEN** a property of type UINT8[], INT16[2], STRUCT(a INT32, b UINT64) or MAP(UINT32, INT8) is projected
- **THEN** it binds with its complete child types, executes, and exports with the integer leaf Arrow formats

#### Scenario: Floating leaves in nested shapes
- **WHEN** a property of type DOUBLE[], FLOAT[3], STRUCT(a FLOAT, b DOUBLE) or MAP(STRING, DOUBLE) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `g` and `f` leaf Arrow formats

#### Scenario: Exact numeric leaves in nested shapes
- **WHEN** a property of type DECIMAL(9, 2)[], STRUCT(a DECIMAL(38, 10), b INT128) or MAP(STRING, DECIMAL(4, 1)) is projected
- **THEN** it binds with its complete child types, executes, and exports with `decimal128` leaf Arrow formats carrying each leaf's precision and scale

#### Scenario: Timestamp leaves in nested shapes
- **WHEN** a property of type TIMESTAMP[], TIMESTAMP_NS[2], STRUCT(a TIMESTAMP_TZ, b TIMESTAMP_SEC) or MAP(STRING, TIMESTAMP_MS) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `tsu:`, `tsn:`, `tsu:UTC`, `tss:` and `tsm:` leaf Arrow formats

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(POINTER), MAP(STRING, POINTER), UNION(a INT64, b NODE), or a STRUCT holding a POINTER value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

#### Scenario: Interval leaves in nested shapes
- **WHEN** a property of type INTERVAL[], INTERVAL[2], STRUCT(a INTERVAL), MAP(STRING, INTERVAL) or UNION(x INT64, y INTERVAL) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `tin` leaf Arrow format

## ADDED Requirements

### Requirement: BLOB, UUID and JSON are query types
The contract rows of `BLOB`, `UUID` and `JSON` SHALL have support class `QUERY` and provenance change 158; their codes, physical types and native Arrow formats SHALL stay as recorded.

#### Scenario: Rows after change 158
- **WHEN** the contract table is read for `BLOB`, `UUID` and `JSON`
- **THEN** each is `QUERY` since change 158, `BLOB` is physical `STRING` with format `z`, `UUID` physical `INT128` with format `w:16`, and `JSON` physical `JSON` and not exportable by native

