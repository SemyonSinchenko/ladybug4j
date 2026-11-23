# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes and status
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DECIMAL`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, `TIMESTAMP_TZ` and `INTERVAL` are `QUERY`; INTERVAL has provenance `144`; TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ have provenance `124`; DECIMAL, INT128 and UINT128 have provenance `123`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; no row is `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

#### Scenario: Limited contract authorization for INTERVAL
- **WHEN** the contract hash and the type table are compared with the state before change 144
- **THEN** only the support and provenance fields of the INTERVAL row change, to `QUERY` and `144`; its physical type and its Arrow format `tDu`, the record of the format native `v0.22.1` produces, are unchanged; and only the Types.java hash entry changes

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
- **WHEN** a query projects LIST(UUID), MAP(STRING, UUID), UNION(a INT64, b NODE), or a STRUCT holding a UUID value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

#### Scenario: Interval leaves in nested shapes
- **WHEN** a property of type INTERVAL[], INTERVAL[2], STRUCT(a INTERVAL), MAP(STRING, INTERVAL) or UNION(x INT64, y INTERVAL) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `tin` leaf Arrow format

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
- **WHEN** a NODE with a UUID property field, a NODE without fields, a NODE whose first field is not `_ID`, `NODE[][]`, `STRUCT(a NODE)`, `MAP(STRING, REL)` or `RECURSIVE_REL[]` is checked
- **THEN** each is rejected with a detail naming the rejected path, and the reason for the nested cases is a graph value below another type

#### Scenario: Interval property fields
- **WHEN** a NODE or REL has an INTERVAL property field
- **THEN** the complete type is query-admitted
