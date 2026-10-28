# Spec Delta

## ADDED Requirements

### Requirement: Format scope read from the contract
The accepted storage version, header format version, header magic, page size, node-group geometry, platform, and byte order SHALL be read from the contract native format table. No format reader SHALL keep its own copy of these values. The accepted set and the rejection diagnostics SHALL be unchanged.

#### Scenario: Version check reads the table
- **WHEN** the inspector opens fixtures declaring storage versions 47 and 48
- **THEN** it accepts version 47 and rejects version 48 with the same diagnostic text as before this change, and both checks compare against the contract storage version

#### Scenario: Corrupt magic still fails
- **WHEN** the inspector opens a header fixture whose first four bytes differ from the contract magic `LBUG`
- **THEN** it fails with the same invalid-format diagnostic as before this change

#### Scenario: Geometry text matches the table
- **WHEN** the supported scope of the database header contract is generated
- **THEN** it contains `v0.21.1 release geometry: 4096-byte pages, 2048-slot vectors, 131072-row node groups`, built from the contract constants
