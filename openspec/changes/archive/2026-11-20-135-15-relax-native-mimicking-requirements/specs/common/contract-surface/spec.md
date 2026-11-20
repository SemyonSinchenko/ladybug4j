## ADDED Requirements

### Requirement: Type support classes and status
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DECIMAL`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are `QUERY`; TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ have provenance `124`; DECIMAL, INT128 and UINT128 have provenance `123`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; no row is `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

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
- **WHEN** a query projects LIST(UUID), MAP(STRING, INTERVAL), UNION(a INT64, b NODE), or a STRUCT holding a UUID value
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution, and the scalar support rows are unchanged

#### Scenario: Union member limit
- **WHEN** a stored column of a UNION type with 129 members is projected
- **THEN** binding fails with the stable unsupported-types diagnostic naming the member count, before any allocation, while the column's catalog declaration still opens

## REMOVED Requirements

### Requirement: Type support classes
**Reason**: Its per-change "Limited contract authorization" diff scenarios record past reviews, not standing constraints; the committed contract hash test guards contract edits.
**Migration**: None; the text and the other scenarios move to "Type support classes and status".

### Requirement: Recursive list and array support admission
**Reason**: Its per-change "Limited contract authorization" diff scenario records a past review, not a standing constraint; the committed contract hash test guards contract edits.
**Migration**: None; the text and the other scenarios move to "Recursive list and array admission".
