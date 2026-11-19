# Spec Delta

## ADDED Requirements

### Requirement: Fork outcomes per result file
The Java and native runners SHALL keep each fork's spec, outcome and log in a directory named after the result file (`workers/<result file name without .json>/` beside the result), so that cells writing their results into the same directory never overwrite each other's fork outcomes.

#### Scenario: Two cells side by side
- **WHEN** a one-worker cell writes `native-t1.json` and then a seven-worker cell writes `native-t7.json` into the same directory
- **THEN** the one-worker cell's fork outcomes stay in `workers/native-t1/`, unchanged by the seven-worker cell

### Requirement: Cut cells keep finished queries
When a benchmark cell is cut at its step limit, the kit SHALL write a result document holding the queries whose forks finished, marked as a partial cell, so that a long cell does not lose the queries it completed.

#### Scenario: Cell cut after some queries
- **WHEN** a cell over 20 queries is cut after 11 finished
- **THEN** its result lists the 11 queries with their timings and marks the cell partial
