# Proposal

Draft stub (2026-12-24, from the maintainer's server plan); the maintainer places it in the order table.

Depends on: 014-add-public-api-and-jpms-modules.

## Why

A server runs many client sessions against one open database. The engine already has one database-level
`MemoryManager`, per-query governors, finite waits for memory and stream cancellation. Today, though, concurrency is
whatever the embedding application does (Python, the TUI, tests). With tens or hundreds of Bolt sessions, a burst of
heavy queries would fail with memory errors, or wait on memory until timeout, instead of queueing fairly.

This belongs in the core, not in the server. The budget, the worker pool and the scheduler are engine state, and the
same rules should hold for any embedder.

## What Changes

- Admission control for query executions: a bounded number of running executions and of worker credits in use, a
  queue with a finite wait and a deterministic rejection, and per-session caps on memory and workers.
- Fairness between sessions for scheduler workers: no session starves others through many concurrent statements.
- Cancellation and cleanup when a session disappears: every stream it owns is cancelled and every lease released.
- Diagnostics: queued and running executions, per-session memory, rejections by reason.

## Non-goals

- Authentication, authorization and network concerns (206), and any protocol (204).

## Capabilities

### Modified Capabilities
- `common/memory`: per-session caps under the database budget.
- `processor/pipeline-runtime`: admission and fairness.
- `main/client-session`, `main/observability`: session lifecycle and diagnostics.

## Impact

`common`, `processor`, `main`.
