# Proposal

Status: draft stub from change 201 (2026-12-25), which shipped the byte-source SPI as code shape
only, with local files as the one built-in source.

Depends on: 201-add-byte-source-spi-for-remote-storage, 030-decide-lance-and-remote-io (its
remote-I/O half is this draft's design input); 202 (S3) is the first consumer.

## Why

Remote latency per request dominates object storage. The 201 interface is a synchronous
positioned read per page, which is right for local files and wrong for S3 or HDFS.

## What Changes

- First, the code-shape fixes of change 030's design R1 and R3: a vectored `read(ranges, buffers)`
  and an advisory `prefetch(ranges)` on `ByteSource` with local defaults; catalog, metadata and
  index readers reading ranges (or through the page cache) instead of one page per request; WAL
  inspection through the byte source.
- Read-ahead into the page cache per scan morsel on a bounded I/O executor, reusing the frame
  `LOADING` state (030 design R2), with an I/O timeout separate from the memory wait timeout.
- Read-ahead, request coalescing and range-size hints on the byte source, used by the page cache
  and the format readers.
- Asynchronous reads and worker waits on remote I/O in the scheduler, with finite timeouts and
  cancellation.
- Remote read buffers leased under a named memory pool; no buffer owned by a client library.
- Remote snapshot identity beyond one object version (a manifest or a version set across objects),
  and refusal when it changes mid-query.
- I/O statistics per byte source in the profile.
- Measured against the local source and a HEAD-vs-HEAD noise cell; the per-page interface call of
  201 D4 is re-measured with a plugin source loaded.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`, `storage/page-cache`, `storage/snapshot-consistency`,
  `processor/pipeline-runtime`.

## Impact

`storage`, `processor` (scheduler waits), `common.memory`.
