# Proposal

Status: draft stub from change 200 (2026-12-25). Change 200 shipped the result-format SPI as code
shape only and left these questions open.

Depends on: 200-add-result-sink-spi; a real non-Arrow format such as Bolt's PackStream (draft 313)
is the first consumer that would justify each item.

## Why

Change 200 gives a format writer expanded row blocks (borrowed `VectorView`s plus positions per
group), reports plugin copies only through the collector's `BYTES_COPIED` profile counter, selects
the format per connection, and has no generated encoder. Each of these was a deliberate narrowing,
not a measured choice.

## What Changes

- Decide whether a writer may see the factorized result set (the groups and their selections,
  multiplicity) instead of expanded blocks, so a format can encode a cross product without
  flattening it. Exposing `DataChunkState` and selections widens `common.vector` as SPI model;
  draft 301 decides that surface.
- A copy reason per format (a `CopyReason` member, which is a contract edit) or a format-owned
  counter in the memory status.
- A format-level end-of-stream hook, so a wire format can write a trailer or an error record when
  production fails after units were handed off.
- A per-statement format choice (for example a prepared-statement setting) beside the connection
  setting.
- A generated per-schema encoder kernel behind the visible sink, built from the kernel emitter's
  typed IR, with its decision record in `docs/not-for-humans/kernel-decisions.md` and a measured win
  over the plain writer loop.

## Non-goals

- Any format implementation; the formats themselves are drafts of their own (313).

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`: result formats.
- `main/client-session`: result format selection.

## Impact

`processor` (collector driver, `processor.spi`), `common` (copy reasons), `codegen` (encoder
kernel, if any), `main` (statement settings).
