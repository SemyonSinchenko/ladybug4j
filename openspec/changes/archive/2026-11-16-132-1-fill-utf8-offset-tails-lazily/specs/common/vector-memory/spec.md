# Spec Delta

## ADDED Requirements

### Requirement: UTF-8 appends proportional to the rows written
Appending UTF-8 rows SHALL write the end offsets of the appended rows only, and a batch reset SHALL zero only the offset entries written since the previous reset. Any path that exposes offset entries past the last appended row SHALL first make them equal to the cursor, so every exposed window reads monotonic offsets.

#### Scenario: Single-row appends
- **WHEN** a UTF-8 vector of capacity 2,048 receives one-row appends separated by batch resets
- **THEN** each append and reset writes a number of offset entries that does not depend on the capacity

#### Scenario: Window past the last append
- **WHEN** a view whose window ends after the last appended row reads the offsets
- **THEN** every entry of the window is at least the previous one and the unappended rows read as empty
