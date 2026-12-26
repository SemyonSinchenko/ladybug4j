# Proposal

Status: draft stub from change 030 (2026-12-25), question Q4, widened by the maintainer on 2026-12-26
(order step "polish multi-client performance and memory budgeting in a server mode, maybe expose
configs like a fair pool, a queue or an asynchronous I/O queue").

Depends on: 312-admit-concurrent-sessions-under-one-memory-budget, 314-add-server-distribution.

## Why

`TaskScheduler` is a concrete fixed `ThreadPoolExecutor` created by `Database.open`, with one shared
queue for every query. A server with many sessions needs fairness between them, bounded queues with
back-pressure, and a way for remote reads (307) not to hold compute threads; an embedding host that
already owns a pool cannot lend it.

## What Changes

- Scheduling modes selectable as server settings, each measured under multi-client load against the
  fixed pool: the fixed pool (default), a fair pool across sessions, a bounded admission queue, and an
  I/O executor for remote reads separate from compute workers.
- A scheduler interface with the fixed pool as its built-in implementation, if a mode or a host
  integration needs one, registered like the other extension points.
- The guarantees every mode keeps: no interrupts reaching storage reads, finite joins and waits,
  bounded parallelism per pipeline, cancellation, memory waits under the one budget of 312.
- Throughput and p99 at 1, 4, 16 and 64 clients, with a HEAD-vs-HEAD noise cell.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`, `architecture/engine-contracts`.

## Impact

`processor`, `main`, the server distribution.

## Scope narrowed (2026-12-26)

The maintainer asked for a minimal working Bolt server first (changes 314 and 315 together). This
change ships the bounded admission queue (`max_queued_queries`, with an immediate retryable
refusal), the server's admission settings and meters, and a multi-client load command with a
local smoke. The fair pool across sessions, the I/O executor for remote reads, a scheduler
interface and the measured comparison at 1, 4, 16 and 64 clients on the maintainer's hosts move to
draft 356.
