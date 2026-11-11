# Spec Delta

## ADDED Requirements

### Requirement: Timestamp values are INT64 ticks
A timestamp vector SHALL store each value as a signed 8-byte little-endian count since 1970-01-01 00:00:00 UTC, in the unit of its logical type: microseconds for `TIMESTAMP` and `TIMESTAMP_TZ`, seconds for `TIMESTAMP_SEC`, milliseconds for `TIMESTAMP_MS` and nanoseconds for `TIMESTAMP_NS`, as native does. The unit SHALL live only in the logical type. Every `INT64` value SHALL be a valid timestamp.

#### Scenario: Units by type
- **WHEN** the instant 2020-01-01 00:00:01 UTC is written to a vector of each timestamp type
- **THEN** the stored values are 1577836801000000 for `TIMESTAMP` and `TIMESTAMP_TZ`, 1577836801 for `TIMESTAMP_SEC`, 1577836801000 for `TIMESTAMP_MS` and 1577836801000000000 for `TIMESTAMP_NS`

#### Scenario: Extreme values are values
- **WHEN** `Long.MIN_VALUE`, `-1`, `0`, `Long.MAX_VALUE` and a null are written to a `TIMESTAMP_NS` vector and read back
- **THEN** each value equals the written one, and only the null position is invalid
