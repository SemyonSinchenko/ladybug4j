# Spec Delta

## ADDED Requirements

### Requirement: Semi masks off the heap
A semi mask's words SHALL be governed off-heap memory leased from the creating execution's governor in its scope, so that no heap array is sized by the masked table. A one-worker semi masker SHALL publish its worker's mask as the merged mask instead of copying it. Every mask SHALL be closed exactly once by its creator, after its readers are done.

#### Scenario: Semi mask
- **WHEN** a semi mask is built over a node table of ten million offsets
- **THEN** the words are in a governed off-heap segment, the heap allocated by the building thread stays within a few hundred bytes, and closing the mask returns its governor bytes

### Requirement: Fingerprint checks borrow their header page
A checkpoint fingerprint check during an execution SHALL read the header page into scratch lent from the database file's bounded pool, not into a page allocated per check.

#### Scenario: Repeated checks
- **WHEN** an execution validates the checkpoint fingerprint at its start, at its end, and in its result collector
- **THEN** no check allocates a page-sized heap array once the pool holds a page
