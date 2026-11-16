# Spec Delta

## MODIFIED Requirements

### Requirement: Worker count from the exact morsel count
A pipeline whose source reports its exact work before the pipeline starts SHALL run `min(threads, ceil(work / W))` workers, at least one, with `work` the rows its morsels cover and `W` the documented rows per worker. A source that cannot report its work SHALL keep `min(threads, source parallelism)` workers.

#### Scenario: Small source
- **WHEN** a node scan of fewer than `W` rows runs with four threads
- **THEN** the pipeline runs one worker

#### Scenario: Counted sources
- **WHEN** a hash-aggregate scan or a one-chunk accumulated-table scan starts
- **THEN** its work is the rows of its partitions or of its accumulated table, and the worker count follows that work

#### Scenario: Source of many node groups
- **WHEN** a node scan of eight full node groups runs with four threads
- **THEN** the pipeline runs four workers, although the scan has only eight morsels
