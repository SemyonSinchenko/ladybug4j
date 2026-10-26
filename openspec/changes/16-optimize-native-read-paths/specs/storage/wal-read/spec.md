# Spec Delta

## ADDED Requirements

### Requirement: Pending-artifact refusal at read-snapshot acquisition
Acquiring a read snapshot over an open database SHALL repeat the pending-artifact check once and refuse with the same diagnostic as normal open when any artifact is present. Storage reads inside an acquired snapshot MUST NOT repeat the check, and an artifact that appears after acquisition MUST be detected no later than the next snapshot acquisition.

#### Scenario: Artifact appearing after open blocks the next snapshot
- **WHEN** an active WAL appears beside an already open database and a new read snapshot is requested
- **THEN** snapshot acquisition fails with the pending-artifact diagnostic without mutating any artifact

#### Scenario: Reads within a snapshot do not touch the file system
- **WHEN** table opens, scans, degree helpers, and count helpers run inside an acquired snapshot
- **THEN** the pending-artifact existence check runs exactly once for that snapshot

#### Scenario: Refusal diagnostic is unchanged
- **WHEN** open or snapshot acquisition refuses for a pending artifact
- **THEN** the diagnostic names every detected artifact class and states that W0 inspection does not replay or recover
