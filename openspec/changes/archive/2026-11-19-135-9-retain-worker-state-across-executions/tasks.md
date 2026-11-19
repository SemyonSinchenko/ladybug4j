# Tasks

## 1. Attribution

- [x] 1.1 List the state built per execution by operator (from change 135.5's profile and an owner probe); mark retained, per-execution, or data-sized; record in design.md. (Option V chosen by the maintainer on 2026-11-19; option S deferred as change 206.)

## 2. Memory

- [x] 2.1 Statement cache with a `DERIVED` child governor and scope; one database-level evictor of idle chunks; release on statement, connection and database close; tests (pressure eviction before waits, close order, leak check, a share that does not fit skips retention).

## 3. Retention

- [x] 3.1 `WorkerContext.retainedChunk`; result-set chunks and `PrimaryKeyScanNodeTable`, `ScanRelTable`, `QueryPrimaryKeyLookup` adopt it; return at a normal end, close on failure, cancellation, replan, binding or worker-count change; growth through the execution's governor, and a grown chunk is not retained.
- [x] 3.2 Differential tests: repeated executions with different parameters and string sizes equal fresh statements; owners per execution of a retained plan fall.

## 4. Gate

- [x] 4.1 Run D4 on AWS; record the results in design.md.
- [x] 4.2 Run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
