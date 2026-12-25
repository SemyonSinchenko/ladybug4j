# Proposal

Status: draft stub from change 030 (2026-12-25), question Q4: whether a host (a Spark executor, a
server) may supply the threads that run query tasks.

Depends on: 030-decide-lance-and-remote-io.

## Why

`TaskScheduler` is a concrete fixed `ThreadPoolExecutor` created by `Database.open`. An embedding
host that already owns a pool cannot lend it, and an I/O-heavy remote workload cannot choose another
executor without code changes.

## What Changes

- A scheduler interface with the fixed pool as its built-in implementation, registered like the
  other extension points, if a scheduled host integration needs it.
- The guarantees a host pool must keep: no interrupts reaching storage reads, finite joins,
  bounded parallelism per pipeline, cancellation.
- Measured against the fixed pool with a HEAD-vs-HEAD noise cell.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`, `architecture/engine-contracts`.

## Impact

`processor`, `main`.
