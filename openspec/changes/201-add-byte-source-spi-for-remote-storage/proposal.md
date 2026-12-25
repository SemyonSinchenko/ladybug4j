# Proposal

Draft stub (2026-12-24, maintainer request: S3 and HDFS are blob storages, not formats, and live as plugins outside
the core); the maintainer places it in the order table.

Depends on: 017-add-storage-provider-spi (formats; this change is the layer beneath them), 030-decide-lance-and-remote-io
(its remote half: asynchronous reads, read-ahead, scheduler under I/O waits).

## Why

Storage providers (017) answer *what the bytes mean*: native v49, Parquet, GraphAr, icebug-disk. Where the bytes
live is a separate axis. A GraphAr or Parquet dataset, and possibly a native database, may sit on a local disk, S3
or HDFS. Today every read goes through local file channels and the page cache. Building S3 and HDFS clients into
the core would break the small-dependency rule, and building them into each format would duplicate them per format.

030 already plans to design an asynchronous read path for object storage. Overlap to resolve: once this draft is
placed, 030's remote-I/O half either becomes this change's design input or moves here, and 030 narrows to Lance.
That is the maintainer's choice.

## What Changes

- A public byte-source SPI below the storage providers: open by URI scheme; list; size; ranged reads into leased
  buffers; an identity for snapshot checks (etag or version, instead of inode and mtime); cancellation; finite
  timeouts; I/O statistics.
- The local filesystem becomes the built-in byte source on the same path. Results and the page cache's behaviour
  are unchanged.
- The page cache and the format readers read through the byte source. Read-ahead, request coalescing and range sizes
  become byte-source hints, because remote latency per request dominates.
- Memory: remote read buffers are leased under a named pool of the memory manager. No buffer is owned by a client
  library.
- Snapshot consistency over a remote source: what counts as one snapshot (object versions, a manifest), and refusal
  when it changes mid-query.

## Non-goals

- Any remote client in this change (202 and 203 are the plugins).
- Writes and credential management beyond passing opaque configuration to the plugin.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`: providers read through byte sources.
- `storage/page-cache`: remote pages and read-ahead.
- `storage/snapshot-consistency`: snapshot identity from the byte source.
- `processor/pipeline-runtime`: worker waits on remote I/O.

## Impact

`storage`, `processor` (scheduler waits), `common/memory`.
