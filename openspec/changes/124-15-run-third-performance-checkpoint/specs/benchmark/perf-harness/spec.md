# Spec Delta

## ADDED Requirements

### Requirement: Cross-session checkpoint comparison
The checkpoint report SHALL accept a previous session's fetched results and SHALL list, for every gap, ratio and family table both sessions share, the new value, the previous value and their ratio, with native's change between the sessions beside each Ladybug4j ratio. A compared cell SHALL be labelled noisy when either session failed its stability verdict or when the sessions' shared cells differ by more than the noise rule.

#### Scenario: Comparison with the previous round
- **WHEN** the report runs with the previous round's results
- **THEN** every shared cell lists both values and their ratio, and native's ratio between the sessions is shown beside it

#### Scenario: Unstable previous session
- **WHEN** the previous session failed its stability verdict
- **THEN** every compared cell is labelled noisy

### Requirement: Fork spread in the checkpoint report
For every cell with two or more forks, the checkpoint report SHALL list per query the ratio of the slowest to the fastest fork median, SHALL flag queries above 1.3, and SHALL show the fork's recompilation storms next to them.

#### Scenario: Bimodal query
- **WHEN** one fork of a query measures 8 ms and the other 150 ms
- **THEN** the report flags the query with a spread of about 19 and lists any storm of either fork
