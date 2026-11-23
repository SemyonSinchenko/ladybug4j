## MODIFIED Requirements

### Requirement: Memory status table
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, and each current holder with its pool and bytes, and SHALL never block reservations or releases. A client result's holder SHALL report the chunk bytes of its result-stream region.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a streaming handle holds untaken batches
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with its region's chunk bytes, at least those batches' bytes
