# Proposal

Depends on: 019-add-parquet-reader, 021-add-graphar-provider.

Status: draft stub from the 2026-12-11 reset; scope to be designed. A spike: it ends with a
recommendation and a batched maintainer decision, not an implementation.

## Why

Two provider questions cannot be settled by local files:

- Lance. Native catalogs already carry `LANCE = 2` as a table storage format, refused today. The
  maintained Lance Java SDK binds the Rust library through JNI, which conflicts with "no native
  code" (maintainer decision 1). A pure-Java reader of the Lance file format is unexplored.
- Remote and object storage. GraphAr, icebug-disk and Lance data often lives in S3-like stores. The
  maintainer said "one day we will want to read from S3" when ForkJoinPool was considered
  (2026-11-14); change 124.14 kept `ThreadPoolExecutor` (ForkJoinPool lost at shallow idle and won
  0.908 under default idle states, one fork per cell, SF0.1) and sketched virtual-thread I/O without
  a design. Prefetch, async I/O and a compressed-page cache were non-goals of change 32; mmap windows
  were rejected on laptop evidence (change 16: 7 % faster, below a 15 % rule, hot cache, 48 MB, 1
  thread). No virtual threads are used today.

## What Changes

- Spike a pure-Java Lance file reader on a small fixture against the JNI SDK: coverage of the
  format, decode speed, jar size, effort; recommend one, or no Lance support.
- Design an asynchronous read path for the Parquet providers on object storage: range requests,
  read-ahead, concurrency limits, memory accounting under the manager, cancellation, and how
  workers wait without blocking scheduler threads (finite timeouts).
- Re-check the scheduler choice for I/O-bound work behind the `TaskScheduler` seam, and whether
  a host pool (Spark executor) can be used.
- Record the decisions and their measured scope in the design for the maintainer.

## Non-goals

- Shipping a Lance provider or an S3 client in this change; writes; credentials management.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`: remote providers and asynchronous reads (design only).
- `storage/page-cache`: read-ahead and remote pages (design only).
- `processor/pipeline-runtime`: scheduler behaviour under I/O waits (design only).

## Impact

`storage`, `processor` (scheduler), `fixtures` (a small Lance file), `benchmark` (I/O smoke).
