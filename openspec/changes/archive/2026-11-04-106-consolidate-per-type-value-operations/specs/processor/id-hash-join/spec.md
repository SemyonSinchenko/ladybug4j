# Spec Delta

## ADDED Requirements

### Requirement: Join payload copy covers every value form
The probe SHALL copy build-side payload columns of every value form to its output through the shared hash-table column gather: fixed width of 1, 2, 4, 8 and 16 bytes, Boolean, UTF-8 and internal ID. A 16-byte payload SHALL be copied like every other width and SHALL NOT fail.

#### Scenario: Payload of every form
- **WHEN** a build side carries one payload column of each value form, with nulls and empty strings, and is probed with unflat and with flat probe keys
- **THEN** every output payload value and null equals the build row it matched

#### Scenario: Copy within the probe budget
- **WHEN** the probe copies payloads of every value form over steady-state batches
- **THEN** the probe allocation budget holds
