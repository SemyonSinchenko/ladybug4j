# Spec Delta

## ADDED Requirements

### Requirement: Measured string decode strategy
The string decode strategy of node and relationship scans SHALL be the offsets-and-data layout, chosen by the recorded measurement of change 133 against the dictionary, view and bulk-copy alternatives. Every result batch SHALL own its string bytes and stay independent of mapped pages.

#### Scenario: Batch outlives the pages
- **WHEN** a string column is scanned into a batch and the pages it was decoded from are evicted
- **THEN** every value of the batch still reads its original bytes, and the exported client batch owns its bytes
