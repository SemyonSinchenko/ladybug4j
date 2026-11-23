# Spec Delta

## ADDED Requirements

### Requirement: Interval relationship properties
A projected `INTERVAL` relationship property SHALL decode under the node-scan requirements "Interval columns are uncompressed" and "Interval statistics are never read", in both stored directions, preserving nulls and every stored spelling.

#### Scenario: Both directions
- **WHEN** the interval fixture's relationship property is scanned forward and backward
- **THEN** each relationship has the months, days and micros captured from native, and null properties stay null
