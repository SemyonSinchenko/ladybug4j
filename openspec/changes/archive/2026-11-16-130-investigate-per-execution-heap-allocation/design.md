# Design

## Context

Change 124.15: JMH heap bytes per execution (84-376 KB), the allocation and CPU profiles in
`.agents-memory/124-15/prof` (a scratch copy; the inventory below is the committed record), and
the attribution's setup, end and handshake times.

**Arrow Java and bitmaps.** Arrow Java keeps every buffer of a vector, the validity bitmap
included, in an off-heap `ArrowBuf` from a `BufferAllocator` (direct memory, reference counted
and accounted by the allocator); a `BitVector` and a validity buffer are bytes in native memory,
not Java arrays. This engine already does the same for vectors: validity lives in the vector's
`MemorySegment`, read and written by the `Validity` word helpers. The semi mask is the exception:
a heap `long[]`, reserved against the governor but allocated by the JVM. Nothing prevents an
off-heap semi mask; the open questions are lifetime (per execution or per prepared statement),
zeroing cost, and keeping the mask's word loops as fast on a `MemorySegment` as on `long[]`.

## Decisions

### D1. Inventory first

Allocation profile of all 30 LDBC queries at SF0.1 and SF1, 1 and 4 workers; per site: bytes per
execution, objects per execution, and which of plan size, worker count, data size it scales with.
Every data-sized site is a defect; every per-execution site is a candidate for reuse.

### D2. Semi masks off the heap

A semi mask is a region-leased `MemorySegment` bitmap with the `Validity` word helpers; a mask
that every execution overwrites is not zero-filled twice. Measured against the heap mask in a
focused JMH case (mask set, merge, scan) before the change keeps it.

### D3. Budget

The execution allocation-budget test gains a per-execution heap bound measured with
`ThreadMXBean` over caller and worker threads, the same at SF0.1 and SF1 for the same plan.

### D4. Gate (at most 60 minutes)

Accept: heap bytes per execution down by at least half on the median query; no query slower
beyond the noise rule; one-worker cells with two forks.

### D5. Inventory (task 1.1, instance A, 2026-11-16)

async-profiler 4.6 in `alloc` mode ran over 400 warm executions of each of the 30 LDBC queries:
at SF0.1 with one worker, at SF1 with one worker, and at SF1 with four workers. The table
attributes the allocated bytes of execution stacks to the deepest engine frame and the allocated
class. The profiler's per-execution totals include its own JFR recording, so they are not used.
JMH's GC profiler gives the bytes per execution instead: 92-363 KB on the seven
`LdbcExecutionBenchmark` queries at SF0.1 with one worker.

| Site | SF0.1, 1 worker | SF1, 1 worker | SF1, 4 workers | Scales with |
|---|---:|---:|---:|---|
| `SemiMask.create`, a heap `long[]` | 3.1 % | 13.6 % | 12.1 % | data |
| `Column`, `Column$Segment`, `Codecs$IntegerBitpacking`, `Column.openSegments` (`byte[]`, lists), `Column$Pairing` | about 1 % | about 25 % | about 23 % | data (chunked groups scanned) |
| `OperatorProfile.<init>` and `QueryProfile.<init>` | 9.4 % | 5.1 % | 5.6 % | plan x workers |
| `HeapScratch.ensure` (`int[]`, `long[]`; scan position and row scratch) | 9.7 % | 6.7 % | 7.4 % | per execution |
| `AggregateEntries.<init>` | 4.9 % | 2.0 % | 1.8 % | plan |
| `RelTableScanState.<init>`, `PagePins.<init>` | 5.2 % | 2.4 % | 2.5 % | per execution |
| `HashJoinProbe$FlatKeyState.<init>` | 2.4 % | 1.2 % | 2.8 % | plan x workers |
| `MemoryOwner`, `BufferLease`, segment objects | 3.6 % | 2.0 % | 2.9 % | buffers |
| Page-sized `byte[]`: `PageFile.acquireReadSnapshot`, `StreamingTask.validateEndOfStream`, `ResultCollector` header scratch, `IndexReadContext` page | 5.7 % | 2 % | 2 % | per execution |
| `GeneratedKernels.kernels` | 10.0 % | 4.8 % | 4.4 % | once per JVM (static init in the first execution) |

Two sites scale with the data:
- **Semi masks.** They are removed by this change (D2).
- **Column objects.** The column objects a node scan opens per chunked group remain: `Column.open`
  builds `Segment`, codec, pairing and list objects from the chunk metadata for every chunked group
  of every execution. A `Segment` binds the scan's page pins and metrics, so caching the immutable
  metadata needs a split between metadata and per-scan state in storage. That is a follow-up
  change, so the requirement "per-execution heap independent of data size" is not claimed here.

### D6. What this change does

1. **Semi masks off the heap (D2).** `SemiMask` words are governed `ScratchBuffers` memory,
   closed by their creator. A one-worker masker adopts its worker's mask as the merged one
   instead of allocating and copying a second. The focused JMH smoke on the laptop measured a
   mask of 1 M nodes. Probing every offset took 1113 µs off-heap against 1195 µs on the heap.
   Marking 64 k scattered offsets with a recount took 65 µs against 45 µs, about 0.3 ns more per
   marked offset. The mask now allocates no heap.
2. **Pooled header pages.** `PageFile.requireUnchanged()` lends the header page from a bounded
   per-file pool, at most 16 pages. The snapshot acquisition, the end-of-stream check, the result
   collectors and the index slots use it, so an execution no longer allocates three or more 4 KB
   pages for fingerprint checks.

On the laptop, the JMH GC profiler at SF0.1 with one worker, before and after, in KB per
execution:

| q01 | q03 | q08 | q09 | q17 | q20 | q26 |
|---|---|---|---|---|---|---|
| 168 to 149 | 92 to 78 | 331 to 302 | 199 to 178 | 363 to 341 | 105 to 87 | 155 to 137 |

That is a 6-17 % cut. D4's "median down by half" needs the plan-sized sites too (profiles, scan
scratch, aggregate entries, scan states), which means reusing per-execution state across
executions of a prepared statement. That ownership change is left to change 131, whose subject
is the fixed setup and teardown of an execution.

### Gate result (2026-11-16): accepted under "do as you recommend", D4's bar missed

Instance A, 01:13-04:30 UTC, the 129.3 tree (`t1293`) against HEAD. A Gradle run inside the
detached session stopped on a terminal read for two hours before it was restarted; the
measurements are from the restarted runs.

The JMH run was `LdbcExecutionBenchmark`, smoke preset, GC profiler, CPUs 1-6, its seven queries
at 1 and 4 workers:

| Scale | Heap per execution, HEAD / base (geomean) | Range |
|---|---:|---|
| SF0.1 | 0.924 | 0.86 (q03) to 0.97 (q17) |
| SF1 | 0.929 | 0.89 (q03) to 0.97 (q17, q20) |

Execution times were 0.91-1.04 of the base. On LDBC at 4 workers, the geomean was 0.981 at SF0.1
and 0.992 at SF1, and results were the same.

D4's bar, the median query's heap halved, is missed: the cut is 5-14 %. The maintainer's
instruction for this night was "do as you recommend", and the recommendation is to keep the
change. It removes the data-sized semi-mask heap and the page buffers of fingerprint checks
without a regression, and the inventory (D5) places what is left:
- the data-sized column objects go to change 130.1, inserted for them;
- the plan-sized per-execution state goes to change 131.
