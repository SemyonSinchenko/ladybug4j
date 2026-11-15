# Spec Delta

## ADDED Requirements

### Requirement: Measured string decode strategy
The string decode strategy of node and relationship scans SHALL be chosen by a recorded measurement of the dictionary, view and bulk-copy layouts on the profiled LDBC queries. Whichever layout is kept SHALL keep every result batch independent of mapped pages and SHALL copy each dictionary entry at most once per segment and batch.

#### Scenario: Repeated dictionary entry
- **WHEN** a batch references one dictionary entry from many rows
- **THEN** the entry's bytes are copied at most once for the batch, and the exported client batch owns its bytes
