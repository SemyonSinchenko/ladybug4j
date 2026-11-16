# Proposal

Depends on: 132-analyze-memory-checks-and-jit-in-hot-paths (the compiled shape of the string
copy loops); 126-fuse-filters-into-scans (late materialization, which already avoids copying the
strings of rows a filter drops); 124-15-run-third-performance-checkpoint (the profiles).

## Why

String columns decode a segment's dictionary index and offset sub-chunks into native scratch and
then copy every referenced value's bytes from pinned pages into the output vector's offsets and
data buffers (`Column::scanStrings` -> `copyStrings` -> `copyRanges` -> `copyRun`), checking
validity row by row on the way. In the change 124.15 profiles of the ten worst LDBC queries this
path is about 13 % of Java CPU samples (`copyRun` 7.9 %, `Validity::isValid` from the same path
4.9 %), and 24 % of q02's. A value is copied even when a later operator only compares or hashes
it, and the same dictionary entry is copied once per row that references it.

## What Changes

An investigation with a decision, measured on the profiled queries:

- **Option A, dictionary vectors:** a string vector carries the chunk's dictionary indexes plus a
  reference to the dictionary decoded once per segment and reused across the segment's batches;
  kernels evaluate on the dictionary once and map the indexes (the evaluation strategy of change
  150).
- **Option B, view vectors:** an Arrow `Utf8View` layout, 16-byte views holding the length, a
  4-byte prefix and a reference into the dictionary data in pinned page memory, so comparisons and
  hashing read the prefix first and the bytes only when needed.
- **Option C, bulk copy:** keep the offsets-and-data layout but copy each dictionary's data once
  per segment and rewrite only offsets per row.
- For each option: the lifetime model (page pins or leases held by the batch, their effect on the
  page cache, snapshot safety), the export rule (client batches never alias mapped pages: export
  copies, and that copy is counted), what every string kernel and hash path must accept (one
  definition per operation, through the kernel emitter), and the expected win from a prototype
  measured with JMH and on the profiled queries.
- **Decision record** in design.md; the chosen option is implemented in a follow-up change the
  maintainer numbers, unless it is small enough to land here with its gate.

## Non-goals

- Java `String` materialization anywhere on the execution path; changes to the native format.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `storage/native-node-scan`: the string decode strategy is a measured decision.

## Impact

- `storage` (string columns, page pins), `common/vector` (string layouts), `expression` and
  `codegen` (string kernels), `main` (Arrow export of string vectors), JMH cases.
