## MODIFIED Requirements

### Requirement: Row references beyond 2^31 rows
Entry references SHALL be 64-bit, so the table's row count is not limited to `2^31` rows. A build whose partition would exceed its row-reference space SHALL fail before its directory is allocated, with the stable row-limit diagnostic naming the limit and the row count, and SHALL release all build state.

#### Scenario: References past the 32-bit range
- **WHEN** a test geometry places entries at chunk indexes whose row references exceed `2^31`
- **THEN** each reference resolves to its own entry, and lookups return those entries

#### Scenario: Reference space exceeded
- **WHEN** a test geometry with a small row-reference space receives, on one worker, more entries than the space holds, so the partition's chunk count does not depend on how build batches are spread over workers
- **THEN** finalize fails with the row-limit diagnostic, and native bytes, owners, and leases return to their baselines
