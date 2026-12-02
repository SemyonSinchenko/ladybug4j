# Spec Delta

## MODIFIED Requirements

### Requirement: Ordered steps
Ordered steps SHALL be off unless the opt-in optimizer rule `TimeRespectingOrderedSteps` marks the extend. When it is marked, a rewritten condition has an order or a gap, and the temporal adjacency for the relationship property is available, a step from level 1 on SHALL read from each bound node only the edges whose value can pass the pairwise test against at least one of that node's entries, and SHALL still test every read edge against every entry. Level 0 SHALL read every edge.

#### Scenario: Fewer edges read
- **WHEN** c02 runs with ordered steps on and off over a graph whose nodes have many edges before their entries' last values
- **THEN** both results are equal, and the run with ordered steps reports fewer relationship edges scanned

#### Scenario: Off by default
- **WHEN** c02 runs over a database whose temporal adjacency is enabled and whose rules leave the opt-in rule off
- **THEN** the search reads every edge and the profile reports no adjacency access path

#### Scenario: Adjacency unavailable
- **WHEN** the temporal adjacency option is `OFF`
- **THEN** the search reads every edge and the `RECURSIVE_EXTEND` line shows no ordered steps
