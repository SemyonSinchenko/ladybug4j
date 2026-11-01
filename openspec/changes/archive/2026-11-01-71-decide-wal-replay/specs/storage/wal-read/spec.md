# Spec Delta

## MODIFIED Requirements

### Requirement: Pending-artifact open refusal
Normal database open SHALL refuse before query initialization when an active WAL, frozen WAL, or shadow artifact is present. The diagnostic SHALL name the path of every detected artifact, say that changes not yet checkpointed cannot be read, and tell the user to open the database once with Ladybug in read-write mode and close it, or run `CHECKPOINT`, before opening it again. It MUST NOT suggest deleting an artifact.

#### Scenario: Active WAL blocks normal open
- **WHEN** normal database open detects an active WAL beside the database
- **THEN** open fails without mutation, and the diagnostic names the WAL path and tells the user to checkpoint the database with Ladybug

#### Scenario: Frozen WAL or shadow blocks normal open
- **WHEN** normal database open detects a frozen WAL or shadow artifact
- **THEN** open fails before exposing a queryable database and leaves every artifact untouched

#### Scenario: Diagnostic is written for people
- **WHEN** open refuses for any combination of pending artifacts
- **THEN** the diagnostic contains no capability-level name, class name, or change number, and it contains no instruction to delete, move, or rename an artifact

#### Scenario: Several artifacts are named at once
- **WHEN** an active WAL, a frozen WAL, and a shadow artifact are all present
- **THEN** one diagnostic names all three paths in the order active WAL, frozen WAL, shadow

### Requirement: Pending-artifact refusal at read-snapshot acquisition
Acquiring a read snapshot over an open database SHALL repeat the pending-artifact check once and refuse with the same diagnostic as normal open when any artifact is present. Storage reads inside an acquired snapshot MUST NOT repeat the check, and an artifact that appears after acquisition MUST be detected no later than the next snapshot acquisition.

#### Scenario: Artifact appearing after open blocks the next snapshot
- **WHEN** an active WAL appears beside an already open database and a new read snapshot is requested
- **THEN** snapshot acquisition fails with the pending-artifact diagnostic without mutating any artifact

#### Scenario: Reads within a snapshot do not touch the file system
- **WHEN** table opens, scans, degree helpers, and count helpers run inside an acquired snapshot
- **THEN** the pending-artifact existence check runs exactly once for that snapshot

#### Scenario: Refusal diagnostic is unchanged
- **WHEN** open or snapshot acquisition refuses for the same set of pending artifacts
- **THEN** both diagnostics are identical: they name every detected artifact path and give the checkpoint remediation
