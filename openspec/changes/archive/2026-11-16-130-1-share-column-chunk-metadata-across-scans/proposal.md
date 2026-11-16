# Proposal

Depends on: 130-investigate-per-execution-heap-allocation (its inventory, design D5).

## Why

Change 130's allocation inventory found one site whose per-execution heap scales with the data
after semi masks moved off the heap. A node scan builds a `Column` for every projected column of
every chunked group it opens, in every execution, from the chunk metadata (`Column.open`). For
each it builds the `Column$Segment`s, their codecs (`Codecs$IntegerBitpacking`), the
`Column$Pairing`, and the lists and `byte[]`s of `Column.openSegments`.

These sites were about 1 % of the sampled execution bytes at SF0.1 and about 25 % at SF1 (one and
four workers), so per-execution heap grows with the number of chunked groups scanned. This
conflicts with the hot-path rule that the live object graph scales with plan size and worker
count, not with data. A `Segment` binds the scan's page pins and metrics, so the decoded metadata
cannot simply be shared today.

## What Changes

- **Split metadata from per-scan state:** the immutable part of an opened column becomes a
  per-table, database-lifetime structure built once per column chunk. That part is the segment
  boundaries, the codec parameters, the pairing, and the dictionary and child layout. It is built
  lazily on first use and bounded by the table's chunk count, as the catalog metadata is. A scan
  binds that structure to its own pins, scratch and metrics without allocating per chunked group.
- **A per-execution heap test across two sizes:** the same plan over a table of one and of ten
  chunked groups allocates heap per execution within a fixed bound of each other.
- **Gate (at most one hour):** JMH `LdbcExecutionBenchmark` at SF0.1 and SF1 with the GC
  profiler, and LDBC SF0.1 and SF1 timing, the 130 tree against HEAD.

## Non-goals

- Page-access or decode changes; relationship (CSR) column groups beyond what the shared
  structure covers without a CSR change.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `storage/native-node-scan`: opened column metadata is shared across scans.

## Impact

- `storage` (`Column`, `NodeGroupScanState`, `ChunkedNodeGroup`), allocation-budget tests, the
  kit's gate profile.
