# Spec Delta

## MODIFIED Requirements

### Requirement: Type support classes
Ladybug4j type support SHALL be one of four classes, each with a fixed `SupportStatus`: `QUERY` (bound, evaluated, and returned within the Q1 subset; `IMPLEMENTED`), `SCAN` (stored values decode into vectors; `PARTIAL`), `CATALOG` (only declared in catalog metadata; `PARTIAL`), and `NONE` (vocabulary only; `PLACEHOLDER`). No other level vocabulary SHALL exist.

#### Scenario: Status follows the class
- **WHEN** the support class of any row is read
- **THEN** its status is `IMPLEMENTED` for `QUERY`, `PARTIAL` for `SCAN` and `CATALOG`, and `PLACEHOLDER` for `NONE`

#### Scenario: Support today is unchanged
- **WHEN** the table is read after this change
- **THEN** exactly `NODE`, `REL`, `RECURSIVE_REL`, `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`, `DECIMAL`, `INT128`, `UINT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` are `QUERY`; TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ have provenance `124`; DECIMAL, INT128 and UINT128 have provenance `123`; DOUBLE and FLOAT have provenance `122`; SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 have provenance `121`; RECURSIVE_REL has provenance `114`; NODE and REL have provenance `113`; LIST and ARRAY have provenance `109`; STRUCT, MAP, and UNION have provenance `112`; no row is `SCAN`; types the catalog declares but no decoder reads are `CATALOG`; and every other row is `NONE`

#### Scenario: Limited contract authorization for integer widths
- **WHEN** the contract hash and type table are compared with the state before change 121
- **THEN** only the support and provenance fields of the SERIAL, INT32, INT16, INT8, UINT64, UINT32, UINT16 and UINT8 rows change, to `QUERY` and `121`; only the Types.java hash entry changes, apart from changes 122, 123, 124 and 124.4; and `SupportStatus` and `HUMAN_OWNED` are byte-identical, `Limits` differs only in change 124.4's default per-query memory limit, and `NativeFormat` differs only in change 122's `ALP` row

#### Scenario: Limited contract authorization for floating types
- **WHEN** the contract hash, the type table and the compression table are compared with the state before change 122
- **THEN** only the support and provenance fields of the DOUBLE and FLOAT type rows change, to `QUERY` and `122`, and only the support and provenance fields of the `ALP` compression row change, to decoded and `122`; only the Types.java and NativeFormat.java hash entries change, apart from the edits of changes 123, 124 and 124.4; and `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for exact numerics
- **WHEN** the contract hash and the type table are compared with the state before change 123
- **THEN** only the support and provenance fields of the DECIMAL, INT128 and UINT128 rows change, to `QUERY` and `123`, and the `RESULT` constant is removed from the type support vocabulary; every other row, including `UUID`, is unchanged apart from change 124's timestamp rows; only the Types.java hash entry changes, apart from change 124.4's Limits.java entry; and `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for timestamps
- **WHEN** the contract hash and the type table are compared with the state before change 124
- **THEN** only the support and provenance fields of the TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ rows change, to `QUERY` and `124`; their physical types and Arrow formats are unchanged; `DATE`, `INTERVAL` and every other row are unchanged; only the Types.java hash entry changes, apart from change 124.4's Limits.java entry; and `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical, and `Limits` differs only in change 124.4's default per-query memory limit

#### Scenario: Limited contract authorization for the default per-query memory limit
- **WHEN** the contract hash and the limits file are compared with the state before change 124.4
- **THEN** only `DEFAULT_QUERY_MEMORY_BYTES` and its Javadoc change, to `Long.MAX_VALUE` (unlimited); only the Limits.java hash entry changes; and `Types`, `NativeFormat`, `SupportStatus` and `HUMAN_OWNED` are byte-identical

### Requirement: Engine limits table
The contract SHALL contain one limits file with every engine-wide default limit as a named constant: the execution vector capacity and its maximum, the maximum fixed value width of a vector layout, the default per-query memory limit, the worker credit chunk, the default query, worker stop, code generation compile, statistics lock, index load, and memory wait timeouts, the task poll interval, the default database memory budget ratio, and the default memory pool shares.

#### Scenario: Limits are pinned
- **WHEN** a unit test reads the limits constants
- **THEN** the vector capacity is 2048, equal to native `DEFAULT_VECTOR_CAPACITY`, the default per-query memory limit is `Long.MAX_VALUE` (unlimited, as native has no per-query cap; change 124.4), and every other constant moved from an existing definition site equals the value that site held before this change

#### Scenario: Durations are finite
- **WHEN** every timeout and poll constant is read
- **THEN** each is a positive number of milliseconds

#### Scenario: Memory pool shares
- **WHEN** the default memory pool shares are read
- **THEN** there is one share for each of `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`, each between 1 and 100 percent, summing to 100
- **AND** the default database budget ratio equals native `DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM` of 80 percent
