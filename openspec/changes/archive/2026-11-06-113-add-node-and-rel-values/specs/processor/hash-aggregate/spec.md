# Spec Delta

## ADDED Requirements

### Requirement: Graph value payloads
Hash aggregation and distinct SHALL store a node or relationship value as a payload of its internal-ID key through the existing nested payload store, including SCAN-only property leaves such as INT32, DOUBLE and FLOAT. The output value of a group SHALL be the first value stored for it. Results SHALL be independent of workers, partitions and resets.

#### Scenario: Payload values per group
- **WHEN** node values with INT32, STRING and LIST properties and nulls are grouped by their internal ID with several workers and partitions
- **THEN** each group's output value equals the stored value of that node, and the result equals the single-worker result

#### Scenario: Payload cleanup
- **WHEN** a query that groups node values is cancelled or fails during the build
- **THEN** every payload buffer is released and the memory counters return to baseline
