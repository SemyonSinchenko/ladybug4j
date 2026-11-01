# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned CSR read scope
The system SHALL read relationship and CSR data only from validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database files with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any CSR read of that snapshot; CSR reads MUST NOT mutate, truncate, repair, or rewrite the file.

#### Scenario: Fixture relationship expansion
- **WHEN** an expansion opens a validated fixture database's relationship table
- **THEN** it produces packed neighbor rows with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block CSR reads
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database at open or at read-snapshot acquisition
- **THEN** the open or snapshot acquisition refuses without mutation, consistent with the W0 open-refusal contract, and no CSR read of that snapshot starts

#### Scenario: Degree, count, and scan perform no per-call artifact checks
- **WHEN** expansions, degree helpers, and count helpers run inside an acquired read snapshot
- **THEN** none of them performs a file-system existence check for pending artifacts

#### Scenario: CSR reads leave the file unchanged
- **WHEN** any expansion, degree query, or failing CSR read completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: CSR fixture provenance
The fixture manifest SHALL record the released Ladybug v0.22.1 oracle asset (URL and SHA-256), platform, generator and checker commands, per-fixture expected outputs, and hashes. The manifest checker MUST verify every consumed fixture hash and provenance entry.

#### Scenario: Manifest is verified
- **WHEN** CSR compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Hash mismatch is rejected
- **WHEN** a fixture file differs from its manifest hash
- **THEN** fixture verification fails before any CSR scan test uses it
