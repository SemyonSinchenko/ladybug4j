## ADDED Requirements

### Requirement: Worker partitions seal, spill and restore
A worker's partitions SHALL seal on request: the directory resets, the chunks appended since the previous seal become immutable, and later entries go to new chunks and, with string state, to a new string store. A sealed chunk SHALL be writable to an Arrow record batch from its own buffers and restorable from one into new owners of its original capacity, with equal hashes, keys, payloads, states and string state. A table finalized with spilling on SHALL NOT read a chunk's buffers until its reader pins it.

#### Scenario: Seal, spill and restore round trip
- **WHEN** a worker's partitions with fixed-width, string, internal-ID and nested keys and string state are sealed, written and restored
- **THEN** every restored chunk's hashes, keys, payloads, states and strings equal the originals, and the originals' bytes returned to the governor when they were written
