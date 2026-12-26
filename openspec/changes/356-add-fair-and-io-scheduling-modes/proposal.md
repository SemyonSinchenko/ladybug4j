# Proposal

Draft stub from change 315 (2026-12-26), which shipped the bounded admission queue and the load
command and left the other scheduling modes and their measurement here.

## Why

`TaskScheduler` is one fixed pool with one shared queue for every query. With many sessions, one
large query's morsels can delay every small one; remote reads (307) hold compute threads while they
wait; an embedding host cannot lend its own pool.

## What Changes

- A fair pool across sessions (per-session or per-query queues served round-robin by the workers),
  as a database setting, beside the fixed pool (default).
- An I/O executor for remote byte-source reads, separate from compute workers.
- A scheduler interface with the fixed pool as its built-in implementation, only if a mode or a host
  integration needs one.
- The guarantees every mode keeps: no interrupts reaching storage reads, finite joins and waits,
  bounded parallelism per pipeline, cancellation, memory waits under one budget.
- Measurement with `make server-load` on the maintainer's hosts: queries per second and p99 at 1, 4,
  16 and 64 clients, mixed small and large queries, at least four runs per cell, a HEAD-vs-HEAD
  noise cell, pinned CPU idle states; each mode is kept only where it wins.

## Impact

`processor`, `main`, the server settings.
