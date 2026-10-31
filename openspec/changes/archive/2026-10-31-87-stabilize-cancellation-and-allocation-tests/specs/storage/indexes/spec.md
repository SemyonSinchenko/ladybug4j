# Spec Delta

## ADDED Requirements

### Requirement: Rebuilding lookups keep their index
A lookup that loads or rebuilds an index SHALL pin it before any eviction can release it, so a concurrent eviction cannot take a freshly rebuilt index from the lookup that built it. Only a lookup that read an already-published index without the load lock MAY lose its pin; it SHALL then load the index under the lock. A lookup MUST NOT fail because of concurrent eviction alone.

#### Scenario: Lookups during continuous eviction
- **WHEN** several threads run primary lookups on a rebuilt index while another thread evicts every unpinned rebuilt index without pause
- **THEN** every lookup returns the offsets it returns without eviction, and none fails

#### Scenario: Eviction right after a rebuild
- **WHEN** an eviction is attempted between the moment a lookup finishes rebuilding an index and the moment the lookup reads from it
- **THEN** the eviction leaves that index in place, and the lookup returns its offsets from it
