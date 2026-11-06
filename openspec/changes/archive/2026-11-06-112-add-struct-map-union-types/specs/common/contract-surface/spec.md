# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of five classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `RESULT` (values produced by literals and functions are returned, but stored values are not read and no operation takes the type as input; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN`, `RESULT`, and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, and `UNION` are `QUERY`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; exactly the other scalar types the column decoder pairs before this change are `SCAN`; exactly `INT128` is `RESULT`, with provenance `42.1`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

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
- **WHEN** the contract hash and type table are compared with the state before change 112
- **THEN** only the STRUCT, MAP and UNION support and provenance fields change, to QUERY and `112`; only the Types.java hash entry changes; and `Limits`, `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical
