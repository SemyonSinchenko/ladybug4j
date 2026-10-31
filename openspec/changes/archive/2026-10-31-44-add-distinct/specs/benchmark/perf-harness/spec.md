# Spec Delta

## MODIFIED Requirements

### Requirement: Pipeline, worker, and morsel events
Execution SHALL emit one JFR event per pipeline task, one per worker run of that task, and one per morsel a source claims. Morsel events SHALL carry the source's output rows, the rows reaching the sink, bytes decoded, pages pinned, and copied bytes per copy reason, all from worker-local counters. Per-operator counters SHALL be emitted once per morsel and operator.

#### Scenario: Morsel events match the profile
- **WHEN** a scan–extend–result plan executes with several workers while a recording is active
- **THEN** the number of morsel events equals the profile's morsel count for the source, and the per-operator output rows summed over morsel events equal the profile's output rows of each operator

#### Scenario: Morsel events of an early stop
- **WHEN** a plan whose workers stop before their source is exhausted, a distinct capped by a limit or a streaming pipeline below a `LIMIT`, executes with one and with several workers while a recording is active
- **THEN** each worker's last claimed morsel has its morsel event and its per-operator events, and the morsel events still match the profile as in "Morsel events match the profile"

#### Scenario: Event granularity
- **WHEN** a plan executes while a recording is active
- **THEN** no Ladybug4j event is emitted per row or per batch, and the event count is bounded by queries, phases, regions, pipelines, workers, and morsels times operators

#### Scenario: Events are correlated
- **WHEN** two queries execute one after the other while a recording is active
- **THEN** every pipeline, worker, morsel, and operator event carries the execution ID of the query that produced it
