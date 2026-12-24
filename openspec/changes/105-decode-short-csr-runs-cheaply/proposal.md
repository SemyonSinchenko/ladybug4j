# Proposal

Draft stub from change 090 (2026-12-23); the maintainer places it in the order table.

Depends on: 063-cut-random-csr-reads-in-time-respecting-steps, 069-batch-bound-nodes-through-chained-flat-extends.

## Why

090 re-attributed the time-respecting steps after 069 (AWS c7i.4xlarge host C, C1E/C6 off, temporal `medium`,
interpreted, 1 worker, git tree of 2026-12-23, async-profiler CPU over 15 s warm, one profiled run per query,
indicative; c02 median 2.14 s, c05 2.34 s). The time is CPU work paid per short CSR run, not memory misses:

| Self frame (c02) | Share | Main caller |
|---|---|---|
| `Codecs$IntegerBitpacking.unpackTail` | 18.6 % | `Column$Segment.decodeValues` from `Column.decodeRun` (13.4 %) and `decodeContiguous` (5.1 %) |
| `Column.requireSegmentIndex` | 10.6 % | `Column.valueAt` from `RelTableScanState.decodeHeaders` (6.0 %), `Column.decodeRun` from `decodeSlot` (4.4 %) |
| `PagePins.remove` + `PagePins.insert` | 12.9 % | `PagePins.pin` → `giveUpUnpinned`, one pin and unpin per run |
| `AbstractMemorySegmentImpl.nativeSegment` | 4.8 % | page views per run |

c05 shows the same frames (`IntegerBitpacking.decode` 18.2 %, `PagePins.remove` 8.8 %, `requireSegmentIndex` 7.3 %).

- `unpackTail` is the bounded byte-by-byte load for a value whose 9-byte window leaves the page view. Its share means
  most runs decode from a page view only a few bytes long (small CSR chunks), not from the end of a full page; the
  cause needs a check before a fix.
- `requireSegmentIndex` falls back to a linear scan over the column's segments when a run leaves the cached segment;
  random runs over a chunk with many segments pay it every time. Segments are ordered by start position, so a binary
  search or a per-node-group segment cursor applies.
- A pin and an unpin per run of about four values (063 measured 92 % pin hits) costs more than the decode.

## What Changes

- Find why short runs take the tail path, and decode them on the fast path where the page holds the bytes.
- Segment lookup by binary search (or a cursor kept across the runs of one level).
- Pins kept across the runs of one level that touch the same page, released at the level's end.
- Gate: temporal `medium` and `large` c02-c05 at 1 and 4 workers against the tree before it, a HEAD-vs-HEAD noise
  cell, four forks; LSQB and LDBC regression sets unchanged within noise.

## Impact

`storage` (`Codecs`, `Column`, `PagePins`, `RelTableScanState`).
