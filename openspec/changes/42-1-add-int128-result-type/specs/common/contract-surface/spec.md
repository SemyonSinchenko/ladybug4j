## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of five classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `RESULT` (values produced by literals and functions are returned, but stored values are not read and no operation takes the type as input; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN`, `RESULT`, and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, and `DATE` are `QUERY`; exactly the other types the column decoder pairs before this change are `SCAN`; exactly `INT128` is `RESULT`, with provenance `42.1`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`
