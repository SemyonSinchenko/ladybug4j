# Spec Delta

## ADDED Requirements

### Requirement: Cut cells keep finished queries
When a benchmark cell is cut at its step limit, the kit SHALL write a result document holding the queries whose forks finished, marked as a partial cell, so that a long cell does not lose the queries it completed.

#### Scenario: Cell cut after some queries
- **WHEN** a cell over 20 queries is cut after 11 finished
- **THEN** its result lists the 11 queries with their timings and marks the cell partial
