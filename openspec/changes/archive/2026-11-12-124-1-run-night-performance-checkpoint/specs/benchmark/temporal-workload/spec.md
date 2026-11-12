# Spec Delta

## ADDED Requirements

### Requirement: Native runner memory facts
The native runner's result document and load result document SHALL record the peak resident set size of each worker process, and SHALL set every other memory fact of the benchmark result document to null.

#### Scenario: Native peak resident set
- **WHEN** a native run of one query completes
- **THEN** its result holds a peak resident set size greater than zero, and its heap allocation, GC, and native high-water facts are null

#### Scenario: Native load document
- **WHEN** a native load run completes
- **THEN** its document records the worker process's peak resident set size
