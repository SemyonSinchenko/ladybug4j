## ADDED Requirements

### Requirement: Connection time zone
The Python `Connection` SHALL expose the session time zone for reading and setting, and SHALL raise the package's error type for an invalid zone.

#### Scenario: Setting the zone
- **WHEN** a Python connection sets its time zone to `America/New_York` and runs `RETURN current_timezone()`
- **THEN** the result is `America/New_York`

#### Scenario: Invalid zone from Python
- **WHEN** a Python connection sets its time zone to `Nope/Zone`
- **THEN** the package's error type is raised and the zone is unchanged
