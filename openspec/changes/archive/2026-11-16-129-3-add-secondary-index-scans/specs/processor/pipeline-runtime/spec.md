# Spec Delta

## ADDED Requirements

### Requirement: Secondary index scan operator
A secondary index scan SHALL evaluate its key once per execution, look up every visible row offset of that key through its index in ascending offset order, and emit the scan's properties for exactly those rows in batches of at most one vector. A null key SHALL yield no rows. Its results SHALL equal those of the plain scan and filter it replaces.

#### Scenario: Several rows of one key
- **WHEN** a secondary index scan's key matches several visible rows, or none
- **THEN** it emits exactly those rows, in ascending offset order, with the same values as the scan and filter it replaces

#### Scenario: LDBC native equality
- **WHEN** the LDBC regression queries whose plans gain a secondary index scan run at SF0.1
- **THEN** their results equal native's
