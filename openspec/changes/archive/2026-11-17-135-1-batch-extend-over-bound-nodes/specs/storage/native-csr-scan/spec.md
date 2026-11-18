# Spec Delta

## ADDED Requirements

### Requirement: Bound capture skipping nulls and other tables
A relationship scan SHALL offer a capture mode in which null bound IDs and bound IDs of other node tables are skipped instead of rejected, so an extend can capture a whole bound batch once and serve only its own table's nodes; the strict mode keeps rejecting them.

#### Scenario: Mixed batch
- **WHEN** a bound batch holds nodes of the scan's bound table, nodes of another table and a null
- **THEN** the matching capture serves only the bound table's nodes and the strict capture fails before serving any

### Requirement: Per-edge fast path
When a relationship list run has no hidden rows and no neighbour mask applies, the scan SHALL validate, publish and record each decoded neighbour in one pass, emitting exactly what the general path emits, including the same failure for an out-of-range neighbour.

#### Scenario: Same batches as the general path
- **WHEN** a seeded graph is scanned without a mask and with an enabled mask that admits every neighbour
- **THEN** both scans emit identical neighbours, relationship IDs, served parents, prefix offsets and counters
