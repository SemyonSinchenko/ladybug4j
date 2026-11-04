# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of five classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `RESULT` (values produced by literals and functions are returned, but stored values are not read and no operation takes the type as input; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN`, `RESULT`, and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, and `ARRAY` are `QUERY`; LIST and ARRAY have provenance `109`; exactly the other scalar types the column decoder pairs before this change are `SCAN`; exactly `INT128` is `RESULT`, with provenance `42.1`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

## ADDED Requirements

### Requirement: Recursive list and array support admission
LIST and ARRAY query support SHALL require complete types whose descendants are LIST, ARRAY or an existing QUERY scalar leaf. A scan-only leaf SHALL remain scan-only inside a list or array. STRUCT, MAP, UNION, graph, extension and otherwise unsupported descendants SHALL fail before execution; a parent support row SHALL never promote its children.

#### Scenario: Supported nested shape
- **WHEN** a property of type INT64[][] or STRING[2][] is projected
- **THEN** it binds with its complete child types and array sizes, executes and exports successfully

#### Scenario: Child support remains independent
- **WHEN** a query projects LIST(TIMESTAMP), LIST(STRUCT(a INT64)), or LIST(INT32)
- **THEN** binding rejects it with the stable unsupported-types diagnostic before execution and the scalar support rows are unchanged

#### Scenario: Limited contract authorization
- **WHEN** the contract hash and type table are compared with the previous state
- **THEN** only LIST and ARRAY support/provenance fields change to QUERY and 109 and only the Types.java hash entry changes
