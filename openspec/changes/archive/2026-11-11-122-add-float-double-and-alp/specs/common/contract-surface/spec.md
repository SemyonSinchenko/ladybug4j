# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of five classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `RESULT` (values produced by literals and functions are returned, but stored values are not read and no operation takes the type as input; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN`, `RESULT`, and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE` and `FLOAT` are `QUERY`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; exactly the other scalar types the column decoder pairs before this change are `SCAN`; exactly `INT128` is `RESULT`, with provenance `42.1`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

#### Scenario: Limited contract authorization for integer widths
- **WHEN** the contract hash and type table are compared with the state before change 121
- **THEN** only the support and provenance fields of the SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 rows change, to `QUERY` and `121`; only the Types.java hash entry changes, apart from change 122's edits; and `Limits`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `NativeFormat` differs only in change 122's `ALP` row

#### Scenario: Limited contract authorization for floating types
- **WHEN** the contract hash, the type table and the compression table are compared with the state before change 122
- **THEN** only the support and provenance fields of the DOUBLE and FLOAT type rows change, to `QUERY` and `122`, and only the support and provenance fields of the `ALP` compression row change, to decoded and `122`; only the Types.java and NativeFormat.java hash entries change; and `Limits`, `SupportStatus` and `HUMAN_OWNED` are byte-identical

### Requirement: Codec table
The native format file SHALL contain one compression table with exactly one row per native `CompressionType` of `v0.22.1`, stating its native code, its name, and its Ladybug4j codec support with a fixed `SupportStatus`. Every codec name rendering, supported-set check, and highest-known-code check SHALL read this table.

#### Scenario: Codec rows match native
- **WHEN** the compression table is compared with `CompressionType` of tag `v0.22.1`
- **THEN** it lists `UNCOMPRESSED` 0, `INTEGER_BITPACKING` 1, `BOOLEAN_BITPACKING` 2, `CONSTANT` 3, and `ALP` 4, and no other code

#### Scenario: Codec support is unchanged
- **WHEN** the support column is read after this change
- **THEN** codes 0 to 4 are decoded with status `IMPLEMENTED`, `ALP` with provenance `122`
- **AND** a segment declaring an unknown code fails with the same diagnostic text as before this change

### Requirement: Recursive list and array support admission
Nested query support SHALL require a complete type whose every descendant is LIST, ARRAY, STRUCT, MAP, UNION or an existing QUERY scalar leaf. A scan-only leaf SHALL stay scan-only inside any nested type. Graph, extension, decimal, RESULT-only and other unsupported descendants SHALL fail before execution. A STRUCT SHALL have at least one field, and a UNION at most 128 members. A parent support row SHALL never promote its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][], STRING[2][], STRUCT(a INT64, b STRING[]), MAP(STRING, INT64)[], or UNION(x INT64, y STRUCT(z DATE)) is projected
- **THEN** it binds with its complete child types, field names, array sizes and members, executes, and exports successfully

#### Scenario: Integer-width leaves in nested shapes
- **WHEN** a property of type UINT8[], INT16[2], STRUCT(a INT32, b UINT64) or MAP(UINT32, INT8) is projected
- **THEN** it binds with its complete child types, executes, and exports with the integer leaf Arrow formats

#### Scenario: Floating leaves in nested shapes
- **WHEN** a property of type DOUBLE[], FLOAT[3], STRUCT(a FLOAT, b DOUBLE) or MAP(STRING, DOUBLE) is projected
- **THEN** it binds with its complete child types, executes, and exports with the `g` and `f` leaf Arrow formats

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(TIMESTAMP), STRUCT(a DECIMAL(18, 2)), MAP(STRING, INTERVAL), UNION(a INT64, b NODE), or a STRUCT holding an INT128 value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

#### Scenario: Limited contract authorization
- **WHEN** the contract hash and type table are compared with the state before change 114
- **THEN** only the RECURSIVE_REL support and provenance fields change, to QUERY and `114`, apart from changes 121 and 122; only the Types.java hash entry changes, apart from change 122's edits; NODE and REL keep QUERY with provenance `113`; and `Limits`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `NativeFormat` differs only in change 122's `ALP` row
