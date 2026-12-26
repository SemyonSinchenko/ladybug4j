# Proposal

Status: draft stub split from change 307 on 2026-12-26 (307 shipped only the request-count fixes a
counting byte source proves: contiguous ranges read per 16-page window, WAL inspection through the
byte source).

Depends on: 307; 308 (S3) or 309 (HDFS) as the first remote source to measure against.

## Why

Remote latency per request dominates object storage. After 307 the page cache still loads one page
per request on a miss, ART streams read page by page, and workers block on I/O with no timeout of
their own.

## What Changes

- A vectored `read(ranges, buffers)` and an advisory `prefetch(ranges)` on `ByteSource`, with local
  defaults, added together with their first in-tree consumer.
- Read-ahead into the page cache per scan morsel on a bounded I/O executor, reusing the frame
  `LOADING` state (030 design R2), with an I/O timeout separate from the memory wait timeout.
- Request coalescing and range-size hints on the byte source, used by the page cache, ART streams
  and the format readers; the 16-page window of 307 becomes a hint.
- Asynchronous reads and worker waits on remote I/O in the scheduler, with finite timeouts and
  cancellation (`decisions.md`: the executor-vs-ForkJoinPool question reopens with object stores).
- Remote read buffers leased under a named memory pool; no buffer owned by a client library.
- Remote snapshot identity beyond one object version, and refusal when it changes mid-query.
- I/O statistics per byte source in the profile.
- Measured against the local source and a HEAD-vs-HEAD noise cell; 201 D4's per-page interface call
  re-measured with a plugin source loaded.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`, `storage/page-cache`, `storage/snapshot-consistency`,
  `processor/pipeline-runtime`.

## Impact

`storage`, `processor` (scheduler waits), `common.memory`.
