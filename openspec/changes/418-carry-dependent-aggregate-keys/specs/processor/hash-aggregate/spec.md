## MODIFIED Requirements

### Requirement: Graph value payloads
Hash aggregation and distinct SHALL store a node or relationship value as a payload of its internal-ID key through the nested payload store, SCAN-only property leaves such as INT32, DOUBLE and FLOAT included, and any other value whose layout execution can hold (a dependent key, see optimizer/rules "Aggregate key dependency") the same way. A group's output value SHALL be the first value stored for it, and results SHALL be independent of workers, partitions and resets.

#### Scenario: Payload values per group
- **WHEN** node values with INT32, STRING and LIST properties and nulls are grouped by their internal ID with several workers and partitions
- **THEN** each group's output value equals the stored value of that node, and the result equals the single-worker result

#### Scenario: Payload cleanup
- **WHEN** a query that groups node values is cancelled or fails during the build
- **THEN** every payload buffer is released and the memory counters return to baseline

#### Scenario: Dependent key payloads spill
- **WHEN** `RETURN a.id, a.name, a.grp, count(*)` and an aggregate keyed by a group value carrying a collected `INT64` list run forced to spill with one and three workers
- **THEN** the plans carry the `STRING`, `INT64` and list payloads, the rows equal those without spilling, and no spill file is left
