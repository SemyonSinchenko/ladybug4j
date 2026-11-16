# Spec Delta

## MODIFIED Requirements

### Requirement: Bridge stress coverage
The pytest suite SHALL exercise, with fixed seeds and bounded timeouts: arrays released in random order relative to their stream, arrays released from foreign Python threads, arrays released only by garbage collection, interpreter exit with live arrays, cancellation during a batch read, and the start-twice error. Each SHALL end with the live-export count back at its baseline, except the exit case, which checks the child's exit.

#### Scenario: Random release order
- **WHEN** a multi-batch result is read and its arrays and stream are released in a seeded random order, many times
- **THEN** every run returns the live-export count and `CLIENT_RESULTS` current bytes to their baselines

#### Scenario: Release by garbage collection
- **WHEN** the only references to imported tables are dropped and garbage collection runs
- **THEN** the live-export count returns to its baseline without any explicit close

#### Scenario: Release from foreign threads
- **WHEN** the batches of one result are handed to several Python threads that drop them concurrently
- **THEN** the live-export count returns to its baseline and no error is logged

#### Scenario: Release tests stream several batches
- **WHEN** a release-order or mid-stream cancellation test reads a result smaller than one worker's share of rows
- **THEN** it runs on a test database with several threads and one row per worker, so its result streams in several batches, and it fails if the result arrives in one batch
