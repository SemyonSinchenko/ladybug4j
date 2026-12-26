# Proposal

Status: draft stub from change 017 (2026-12-25).

Depends on: 017-add-storage-provider-spi.

## Why

When the memory manager denies a rebuilt index, the index store reports `SCAN` for that index for
the rest of the database's life (change 33 D6). Rebuilt indexes are the index layer of every
provider without native indexes, so a transient denial costs every later query an access path.

## What Changes

- The index store retries a denied rebuild after memory is released (on a later plan or after a
  back-off), and reports the retry honestly in access-path metadata.

## Capabilities

### Modified Capabilities
- `storage/derived-structures`.

## Impact

`storage` (`IndexStore`), planner access-path metadata.
