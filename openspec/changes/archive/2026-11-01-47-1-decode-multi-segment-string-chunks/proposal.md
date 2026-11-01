# Proposal

Depends on: 47-add-ldbc-sf01-dataset-and-profiles.

## Why

Change 47's SF0.1 compatibility check found a storage defect. `Comment.content` and
`Post.content` fail to decode with `FormatException: <table> column content: string body
expects exactly one segment` (`storage/.../Column.java`, the `segments.size() != 1` check
for string bodies). `v0.22.1` splits a large string column chunk into several segments,
and the reader accepts only one. LDBC q02, q12, and q20 therefore fail at SF0.1. They are
listed in `benchmark/harness/datasets/datasets-manifest.json` as known failures that name
this change.

Minimal recipe, built with the released `v0.22.1` `lbug_cli`:
- `CREATE NODE TABLE T(id INT64, s STRING, PRIMARY KEY(id));`
- `COPY T FROM` a CSV of 131,072 rows (one full node group), each `s` 100 random bytes from
  `[a-j]`, with `HEADER=true`; then `CHECKPOINT;`. The database is about 21 MB.
- `MATCH (n:T) RETURN COUNT(n.s)` fails with the error above. The same shape with 2,048
  rows of 200 bytes does not reproduce it.

## What Changes

- Decode string column chunks made of several segments, each with its own dictionary
  (offsets and data), as the pinned source writes them. Validate every segment before
  any decode, as single-segment chunks are validated today.
- A committed fixture that holds a multi-segment string chunk, recorded in its manifest
  with native-captured facts, and as small as the size threshold allows. Finding the
  threshold is part of this change.
- Remove the q02, q12, and q20 known-failure entries in change 47's capture and confirm
  that `make ldbc-compatibility` passes on SF0.1.

## Non-goals

Other string codecs; write paths.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: multi-segment string chunks.

## Impact

`storage` (string column decode), a new native fixture and its manifest, the change 47
dataset script's known-failure list.
