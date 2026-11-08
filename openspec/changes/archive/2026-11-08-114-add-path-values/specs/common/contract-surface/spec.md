# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of five classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `RESULT` (values produced by literals and functions are returned, but stored values are not read and no operation takes the type as input; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN`, `RESULT`, and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, and `UNION` are `QUERY`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; exactly the other scalar types the column decoder pairs before this change are `SCAN`; exactly `INT128` is `RESULT`, with provenance `42.1`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

### Requirement: Recursive list and array support admission
Nested query support SHALL require a complete type whose every descendant is LIST, ARRAY, STRUCT, MAP, UNION or an existing QUERY scalar leaf. A scan-only leaf SHALL stay scan-only inside any nested type. Graph, extension, decimal, RESULT-only and other unsupported descendants SHALL fail before execution. A STRUCT SHALL have at least one field, and a UNION at most 128 members. A parent support row SHALL never promote its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][], STRING[2][], STRUCT(a INT64, b STRING[]), MAP(STRING, INT64)[], or UNION(x INT64, y STRUCT(z DATE)) is projected
- **THEN** it binds with its complete child types, field names, array sizes and members, executes, and exports successfully

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(TIMESTAMP), STRUCT(a INT32), MAP(STRING, DOUBLE), UNION(a INT64, b NODE), or a STRUCT holding an INT128 value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

#### Scenario: Limited contract authorization
- **WHEN** the contract hash and type table are compared with the state before change 114
- **THEN** only the RECURSIVE_REL support and provenance fields change, to QUERY and `114`; only the Types.java hash entry changes; NODE and REL keep QUERY with provenance `113`; and `Limits`, `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical

### Requirement: Top-level graph value admission
A NODE or REL type SHALL be query-admitted only as a complete type: fields `_ID` (INTERNAL_ID) and `_LABEL` (STRING) for a node, `_SRC`, `_DST` (INTERNAL_ID), `_LABEL` (STRING) and `_ID` (INTERNAL_ID) for a relationship, in that order, then property fields. Each property field SHALL be a QUERY or SCAN scalar leaf or a query-admitted nested type. A complete NODE or REL SHALL be admitted at the top level, as the element type of a top-level graph list, and inside an admitted path value. A field-less NODE or REL, and any other NODE, REL or RECURSIVE_REL below another type, SHALL stay rejected.

#### Scenario: Admitted value shapes
- **WHEN** `NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64, score INT32, tags STRING[])` and `REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID, w DOUBLE)` are checked
- **THEN** both are query-admitted

#### Scenario: Rejected value shapes
- **WHEN** a NODE with a TIMESTAMP, SERIAL or INT128 property field, a NODE without fields, a NODE whose first field is not `_ID`, `NODE[][]`, `STRUCT(a NODE)`, `MAP(STRING, REL)` or `RECURSIVE_REL[]` is checked
- **THEN** each is rejected with a detail naming the rejected path, and the reason for the nested cases is a graph value below another type

## ADDED Requirements

### Requirement: Graph list admission
A LIST whose element type is a complete, admitted NODE or REL SHALL be query-admitted at the top level and as a field of an admitted path value. A graph list below any other type, or a list of graph lists, SHALL be rejected with a detail naming the rejected path.

#### Scenario: Lists of graph values
- **WHEN** `LIST(NODE(_ID INTERNAL_ID, _LABEL STRING, id INT64))` and `LIST(REL(_SRC INTERNAL_ID, _DST INTERNAL_ID, _LABEL STRING, _ID INTERNAL_ID))` are checked
- **THEN** both are query-admitted

#### Scenario: Nested graph lists
- **WHEN** `LIST(LIST(NODE(...)))` or `STRUCT(a LIST(REL(...)))` is checked
- **THEN** it is rejected as a graph value below another type

### Requirement: Path value admission
A RECURSIVE_REL type SHALL be query-admitted only as a complete top-level type with exactly the fields `_NODES` LIST(NODE) and `_RELS` LIST(REL), in that order, whose element types are admitted complete NODE and REL types. A field-less RECURSIVE_REL, other fields or field order, and a RECURSIVE_REL below another type SHALL be rejected with a detail naming the rejected path.

#### Scenario: Admitted path shape
- **WHEN** `RECURSIVE_REL(_NODES LIST(NODE(_ID, _LABEL, id INT64)), _RELS LIST(REL(_SRC, _DST, _LABEL, _ID, w INT64)))` is checked
- **THEN** it is query-admitted

#### Scenario: Rejected path shapes
- **WHEN** a RECURSIVE_REL without fields, one with `_RELS` before `_NODES`, one whose `_NODES` element has a TIMESTAMP property, or `LIST(RECURSIVE_REL(...))` is checked
- **THEN** each is rejected with a detail naming the rejected path
