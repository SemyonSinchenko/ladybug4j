# Design

## Context

Change 130 design D5 (the inventory) and D6 (what change 130 did). `Column.open` and
`Column.openSegments` in `storage`.

## Decisions

### D1. Database-lifetime metadata, scan-bound state

The metadata structure holds no pin, view, scratch or metric. A scan holds those once per scan
state, and its column readers take them as arguments. Thread safety: the structure is immutable
after construction, and the first-use build is published safely, so racing scans build at most
one structure each and keep one of them.

### D2. Gate

Accept: heap bytes per execution at SF1 within 10 % of SF0.1 on the seven JMH queries; no LDBC
cell slower beyond the noise rule (1.03); results the same.

### D3. As built

- `Column.Segment` holds no scan state. Its decode methods take the scan's `PagePins` and
  `ScanMetrics`. `ListColumn` and `StructColumn` keep the scan's pins for their row segments.
- The ALP exception check runs once per segment and is recorded in a plain flag. The read path
  allows no volatile access. The check is deterministic over immutable file pages, a failing
  check throws without setting the flag, and a scan that misses another scan's write validates
  again, so the race publishes nothing.
- `SegmentCache`, one per `ChunkedNodeGroup`, holds the shared segment lists of flat columns and
  publishes the first list built. It is reached when a scan opens a column, never per value.
  List and struct columns, CSR columns and internal-ID columns still build their parts per open.
- Not covered: the `Column` reader itself, its `Pairing`, and string dictionaries are still built
  once per chunked group per scan. That allocation is bounded per chunked group and column, not
  per segment. The proposal's two-size bound therefore became a bound on a second open.

### Gate result (2026-11-16): kept, D2's bar not met by these queries

Instance A, the 130 tree (`t130`) against HEAD, with the procedure of change 130's gate: JMH
`LdbcExecutionBenchmark` (smoke preset, GC profiler, its seven queries at 1 and 4 workers) and
LDBC timing at 4 workers.

| Scale | Heap per execution, HEAD / base | JMH time, HEAD / base | LDBC 4 workers, HEAD / base |
|---|---:|---:|---:|
| SF0.1 | 0.998 | 1.047 (one smoke fork) | 1.004 |
| SF1 | 0.992 (q20: 186 to 177 KB) | 1.003 | 1.003 |

Results were the same. The seven JMH queries open few chunked groups per execution, so removing
per-segment objects barely moves their heap. The inventory's roughly 25 % share at SF1 came from
all 30 queries. D2's "SF1 within 10 % of SF0.1" does not hold for these queries, because the
remaining difference is in plan state and in the `Column` readers per chunked group, which
design D3 leaves. The change is kept under the maintainer's "do as you recommend": it removes
the data-sized per-segment objects without a regression.
