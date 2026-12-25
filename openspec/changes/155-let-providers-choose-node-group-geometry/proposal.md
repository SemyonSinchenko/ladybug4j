# Proposal

Status: draft stub from change 017 (2026-12-25).

Depends on: 017-add-storage-provider-spi.

## Why

Morsel geometry follows the global `NODE_GROUP_SIZE`, and a morsel never crosses a chunked group
(change 07). Change 017's `StorageHandle` documents that every provider uses this fixed geometry. A
columnar format with row groups of another size (Parquet, GraphAr) would rather choose its own.

## What Changes

- The handle reports its node-group size (or per-table group boundaries); morsel splitting,
  semi-masks, zone maps and the extend group cursors take it from there instead of the constant.
- Decide whether one database may mix geometries across tables.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`, `processor/pipeline-runtime`.

## Impact

`storage`, `processor` (morsel dispatch, semi-masks), `graph` (extend cursors).
