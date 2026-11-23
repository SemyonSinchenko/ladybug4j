# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark logical type decoding
The system SHALL decode the version-49 logical-type frame (logical type ID, physical type, type category, and extra type information) for the baseline types `INT64`, `STRING`, `DATE` and `TIMESTAMP`, and for `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, and `INTERVAL`, as concrete metadata-only types. A physical type that contradicts its logical type MUST fail deterministically.

#### Scenario: Benchmark types are identified
- **WHEN** fixture entries declare `INT64`, `STRING`, `DATE`, and `TIMESTAMP` properties
- **THEN** each logical type, physical type, and category is reported, with `TIMESTAMP` as a query-supported type of physical type `INT64`

#### Scenario: Timestamp units are identified
- **WHEN** fixture entries declare `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` properties
- **THEN** each is reported with its own logical type and physical type `INT64`, and `TIMESTAMP_SEC` keeps that name even when the DDL wrote `TIMESTAMP_S`

#### Scenario: Contradictory physical type is rejected
- **WHEN** a type frame pairs a logical type with an impossible physical type
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of reinterpreting the frame

#### Scenario: INTERVAL is identified
- **WHEN** the catalog of the interval fixture declares an `INTERVAL` property
- **THEN** the property has logical type `INTERVAL` and physical type `INTERVAL`, with no extra type information
