# Spec Delta

## ADDED Requirements

### Requirement: Generated regions undo selection refinement before the next pull
A generated region that publishes a refined selection SHALL restore each refined group's selection to the one its input published before it pulls the input again, exactly as the scalar filter does. Over a re-emitted unflat batch, every generated mode SHALL return the scalar result.

#### Scenario: Flattened sibling group in every mode
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a.id < b.id RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture in interpreted, eager, and tiered modes
- **THEN** every mode returns `17`

#### Scenario: Region over a re-emitted batch
- **WHEN** a generated filter region receives the same unflat batch under several flat tuples
- **THEN** each published selection equals the scalar filter's for that tuple, and the input selection is intact before each pull
