## ADDED Requirements

### Requirement: Session time zone
A connection SHALL have a session time zone, UTC by default, that a caller can read and set. A zone SHALL be a region ID or an offset that Spark 4.0.1 accepts, and an invalid zone MUST fail without changing the current one. A statement SHALL use the zone in effect when it is executed, re-binding if the zone changed after it was prepared.

#### Scenario: Default zone
- **WHEN** a new connection runs `RETURN current_timezone()`
- **THEN** the result is `UTC`

#### Scenario: Invalid zone
- **WHEN** the session zone is set to `Nope/Zone`
- **THEN** the call fails with a clear error and the zone stays as it was

#### Scenario: Prepared statement after a zone change
- **WHEN** a statement extracting `hour` from a `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is prepared at UTC, and executed after the zone is set to `Asia/Kolkata`
- **THEN** the result is 17
