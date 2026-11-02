# Design

## Context

See proposal.md, "Why". The current string path in `storage/Column`:

- `scanStrings` splits the selected positions into segment runs. `resolveSegmentRun` decodes
  validity and dictionary indexes, validates every index, and writes each non-null row's
  `[start, end)` byte range into the `DICTIONARY_RANGES` scratch. A dense span (referenced index
  span ≤ 4 × non-null rows) decodes one contiguous offset window (`resolveDenseRanges`). A sparse
  span calls `Column.valueAt` twice per row (`resolveSparseRanges`). Each call goes through
  `Segment.decodeOne` → `PagePins.pin` → `Codec.decodeOne` → `unpin`, and records one value
  decoded, and the row records 16 bytes decoded to scratch.
- `copyStrings` sums the range lengths with checked arithmetic, reserves the UTF-8 data once,
  then calls `Column.copyBytes` per non-null row. `copyBytes` resolves the data segment, pins the
  page, issues one `MemorySegment.copy`, unpins, and records bytes copied and values decoded,
  once per page touched by that value.
- `PagePins` already holds the shared buffer-manager pin for the whole scan window. A local pin
  on a held page is a hash lookup plus `recordPagePin` and `recordPageHit`. That is cheap per
  page, but this path pays it per value.
- A dictionary data sub-column has exactly one segment ("Sub-chunks serialize one segment",
  `Column.openSingle`). Its body is uncompressed (main spec "Dictionary data bodies are
  uncompressed"), so a data page is a plain byte window of `PAGE_SIZE` bytes.
- Relationship string properties reach the same code through `RelTableScanState` →
  `Column.scan(int[] …)`. No separate CSR string path exists.

## Goals / Non-Goals

**Goals:**
- No pin, page lookup, segment lookup, codec dispatch, or metrics call per string value. Each of
  these happens once per page run, segment run, or morsel.
- Per-scan counter totals stay identical, except `pagePins` and `pageHits`, which drop.
- Validation order, error texts, and exactly-once byte copy stay unchanged.
- No new heap or native allocation per batch (budget tests unchanged).

**Non-Goals:**
- No change to the dense offset window, the index decode, or the validity decode.
- No reordering of values by dictionary position. No holding of many pages pinned across a
  morsel.
- No change to `PagePins`, the buffer manager, or the frame budget.

## Decisions

### D1. Page runs follow output order

The copy walks rows in output order and keeps one current data page pinned. When the next
non-null range starts in a different page, it unpins the current page and pins the new one. A
range that runs past the page end is split at the boundary: the copy finishes the current page,
then moves to the next one, as `copyBytes` does today.

Alternatives considered:
- *Sort ranges by dictionary position, or pin every touched page for the morsel.* This would
  give the minimum pin count for any value order. But sorting needs scratch and a primitive
  sort that does not allocate (`Arrays.sort(long[])` can allocate a merge buffer), and pinning
  every page is bounded by `PagePins.DEFAULT_CAPACITY` (64). A 2 048-row morsel of long strings
  touches more pages than that and would fail. Native writes dictionary entries in
  first-appearance order, so node scans of mostly distinct strings already arrive in dictionary
  order. Repeated values point back to earlier pages, but the shared pin keeps those pages
  resident, so a switch costs one hash lookup, not I/O.
- The spec scenarios therefore fix the pin count only for values that arrive in dictionary order.

### D2. Contiguous ranges merge into one bulk copy

Inside a page run, the copy keeps a pending source run `[runStart, runEnd)`. The destination
cursor is always contiguous, because UTF-8 data is written in row order. When the next range
starts at `runEnd` in the same page, the run is extended. Otherwise the run is flushed with one
`MemorySegment.copy` and a new run starts. Distinct strings in first-appearance order are
contiguous in the dictionary, so a morsel of fresh strings copies a whole page in one call.

The open point from change 104, a plain byte loop versus `MemorySegment.copy` per run, is
settled by measurement in task 2.4. Both variants keep the spec behavior. Only the fastest one
stays, and the losing variant is deleted.

### D3. The data column offers one range-copy method

`copyBytes(from, length, dst, dstOffset)` is replaced by a method on the dictionary data
`Column` that copies the non-null ranges of rows `[from, to)` from the `DICTIONARY_RANGES`
scratch. It writes the end offsets, returns the advanced cursor, and records bytes copied and
values decoded once per page run. Validity, ranges, and the output view are passed in as
already-validated segments. Before the loop, the method checks once that each range lies in the
one data segment, so the loop indexes the page with `int` offsets. `copyStrings` keeps the
per-segment outer loop and calls this method once per segment run.

### D4. Sparse offsets gather by page run

`resolveSparseRanges` first writes the offset positions it needs into the `DICTIONARY_OFFSETS`
scratch, which the sparse path does not otherwise use. For each non-null row it writes `index`
and, unless `index + 1 == offsetRows`, `index + 1`. A new
`Column.gatherValues(positions, count, dst)` walks the positions. It groups consecutive positions
that lie in the same page of the same segment, pins that page once, and calls a new
`Codec.gather(page, positions, from, count, dst, dstOffset)` once per group. The codec checks
the group's largest in-page position once, then decodes each position:
- `IntegerBitpacking` uses the 9-byte word load (`unpack`) when the window fits in the page, and
  `unpackTail` only near the page end;
- `Uncompressed` uses one little-endian load per position;
- `Constant` fills the value.

The resolver then reads the pairs back, substitutes `dataBytes` for the last entry's end, and
validates and writes the ranges as today. Validation stays complete before any copy, and the
error texts are unchanged. `valuesDecoded` grows by the number of gathered positions, recorded
once per group, and `bytesDecodedToScratch` grows by 16 per non-null row, recorded once per run.
Both totals stay as they are today.

Alternative considered: *unpack the whole 32-value bit-packing group of each referenced index*
(the draft's plan). A span is sparse only when it covers more than four indexes per referenced
row. So most groups would serve one or two positions while unpacking 32, and the measured cost
was `unpackTail`'s byte loop, not repeated unpacking. Direct word-load decode removes that cost
with less code. `valueAt` stays for open-time checks and sparse header reads.

### D5. The dictionary data loop stays monomorphic

The copy loop touches only `MemorySegment` views from `PagePins` (native frames) and the output
data segment (native vector memory). No heap segment ever reaches it, so the copy call site sees
one implementation pair. The gather dispatch happens once per offset page group, never per
value.

### D6. Gate and acceptance

This change enforces existing hot-path rules (`AGENTS.md`: no pin, metric, or dispatch per
value), so it stays even when the speed-up is small. Measurement decides D2's variant and
records the effect:
- Local: `make jmh-smoke INCLUDE=StorageReadBenchmark.nodeScanDictionaryString` and
  `INCLUDE=LdbcExecutionBenchmark`, with the GC profiler and JFR. This is for attribution only.
  The JFR profiles of q17, q26, and q20 must no longer show `copyBytes`, `overlaps`, or
  `unpackTail` as top self frames.
- AWS: kit phase 11 (`LdbcExecutionBenchmark`, `full` preset, CPU 1), with a calibration run
  first, compared with the baseline below under the 5 % rule of change 104 design D3. Expected:
  q01, q09, q17, q26, and q20 improve. q03 and q08, which are not dominated by strings, must not
  regress beyond their own error. Heap per execution must not grow. The maintainer orders the
  instance.

## Risks / Trade-offs

- [Repeated values in random order switch pages often] → Each switch is one hash lookup on a page
  that is already held, which is still cheaper than today's lookup per value. Pin counts for this
  case are not specified.
- [A merged bulk copy hides a missed boundary split] → The page-crossing scenarios and the native
  multi-segment and mid-scale fixtures compare bytes exactly. Copy accounting still reconciles
  emitted bytes.
- [The gather path decodes a wrong position near a page end] → Tests place offset pairs on the
  last and first entries of an offset page for both the bit-packed and uncompressed offset codecs.
- [Counter totals drift and break the stable-counter tests] → D3 and D4 keep the totals. A test
  compares a string scan's counter snapshot field by field, except pins and hits, with the values
  computed from the fixture.

## Evidence (change 104, 2026-11-02)

Local JFR attribution, laptop, 1 thread, thousands of warm executions of a prepared statement per
query (`.agents-memory/104/profiles/`; proportions only, laptop timings are not facts):

| Query | String scan and copy | String compare | Top self frames |
|---|---|---|---|
| q17 | 89 % | 0 % | `copyBytes` 59 %, `copyStrings` 8 % |
| q26 | 66 % | 14 % | `overlaps` 23 %, `copyBytes` 20 % |
| q20 | 65 % | — | `unpackTail` 28 %, `copyBytes` 27 %, `contains` 24 % |
| q01 | 63 % | 18 % | `overlaps` 18 %, `copyBytes` 17 % |
| q27 | 62 % | 12 % | `copyBytes` 16 %, `overlaps` 16 % |
| q23 | 52 % | 15 % | `overlaps` 18 %, `copyBytes` 14 % |
| q07 | 51 % | 15 % | `copyBytes` 27 % |
| q09 | 40 % | 10 % | `copyBytes` 23 % |

`overlaps` is called from `MemorySegment.copy` in `Column.copyBytes`, once per value.
`unpackTail` is called from `Column.valueAt` in `resolveSparseRanges`, twice per value.

AWS baseline of `LdbcExecutionBenchmark` (2026-11-02 11:19 UTC, c7i.4xlarge, `full` preset: 3 forks ×
10 × 2 s, `-prof gc`, 1 thread, pinned to CPU 1 of the change 104 placement; raw JSON in
`.agents-memory/104/aws/2026-11-01/ldbc-execution-jmh/`). It ran right after calibration 4 of the
change 104 session. The labels apply the 5 % rule of change 104 design D3 to each score's own
error. The fork means agree within 3–6 %. The larger errors come from iteration-to-iteration
swings, consistent with young collections driven by the allocation per execution. Native warm
medians at 1 thread on the same instance (phase 3): q01 0.06 ms, q03 0.01 ms, q08 0.18 ms,
q09 0.05 ms, q17 0.86 ms, q20 0.26 ms, q26 0.13 ms.

| Query | µs per execution | Score error (99.9 %) | Label | Heap per execution | Fork means (µs) |
|---|---|---|---|---|---|
| q01 | 2,378 | 7.1% | noisy | 514 KB | 2,377, 2,453, 2,305 |
| q03 | 331 | 0.3% | fact | 336 KB | 332, 330, 332 |
| q08 | 2,638 | 5.1% | noisy | 730 KB | 2,604, 2,676, 2,634 |
| q09 | 1,878 | 12.5% | noisy | 676 KB | 1,865, 1,829, 1,941 |
| q17 | 29,650 | 6.2% | noisy | 901 KB | 30,032, 29,326, 29,590 |
| q20 | 20,582 | 3.0% | fact | 241 KB | 20,799, 20,848, 20,100 |
| q26 | 2,241 | 6.1% | noisy | 615 KB | 2,223, 2,232, 2,268 |

## Session report

### AWS gate (task 4.2, 2026-11-02)

Same instance as the baseline (c7i.4xlarge, Xeon 8488C, Ubuntu 26.04.1, Temurin 25.0.4.1+1),
rebooted since the baseline session; placement single-thread CPU 1. The kit ran phases 0, 2, and 11
only (`session.py --phases 0,2,11`); the datasets of the change 104 session were reused. Phase 11:
`LdbcExecutionBenchmark`, `full` preset (3 forks × 10 × 2 s, `-prof gc`), 1 thread. Raw JSON in
`.agents-memory/104-1/aws/session-104-1/` (scratch).

Calibration 1 of this session: JMH 4,645 ns (spread 0.7 %), native 304.5 ms (spread 0.2 %),
stable. The baseline ran right after calibration 4 of the change 104 session (4,518 ns, 295.4 ms),
so this session's machine is 2.8 % (JMH) and 3.1 % (native) slower than at baseline time.

| Query | Before (µs) | After (µs) | Error (99.9 %) | Label | Change | Fork means (µs) | Heap per execution (bytes) before → after |
|---|---|---|---|---|---|---|---|
| q01 | 2,378 | 1,776 | 10.2% | noisy | −25 % | 1,731, 1,821, 1,777 | 526,113 → 525,735 |
| q03 | 331 | 343 | 0.7% | fact | +3.5 % | 341, 345, 341 | 343,988 → 343,853 |
| q08 | 2,638 | 2,741 | 6.9% | noisy | +3.9 % | 2,785, 2,715, 2,723 | 747,753 → 748,016 |
| q09 | 1,878 | 1,871 | 13.2% | noisy | −0.4 % | 1,890, 1,862, 1,860 | 692,331 → 692,201 |
| q17 | 29,650 | 15,260 | 5.4% | noisy | −49 % | 15,136, 15,298, 15,346 | 922,426 → 920,659 |
| q20 | 20,582 | 17,451 | 3.0% | fact | −15 % | 17,510, 17,360, 17,484 | 246,501 → 246,293 |
| q26 | 2,241 | 1,625 | 9.4% | noisy | −27 % | 1,664, 1,630, 1,580 | 630,224 → 629,792 |

- The string-dominated q01, q17, q20, and q26 improve by far more than their errors and the
  machine drift. q09 does not change.
- Heap per execution is unchanged within its JMH error on every query (the largest difference is
  −0.2 % on q17).
- q08 (+3.9 %) lies within its own 6.9 % error. q03 (+3.5 %) exceeds its own 0.7 % error in raw
  terms, but is matched by the 2.8–3.1 % slower calibration; adjusted for it, q03 changes by about
  +0.5 %. q03 copies only a handful of string values (one post, its creator, and their
  organisations).

Task 4.1 (local JFR, laptop, proportions only; profiles in `.agents-memory/104-1/profiles/`):
`copyBytes` is gone and `unpackTail` drops from 28 % to 4 % of q20 (the remainder comes from the
index and fixed-width decode, not the sparse offsets). `AbstractMemorySegmentImpl.overlaps` stays
visible (q17 14 %, q26 8 %, q20 8 %): on q17 and q26 a 2,048-row morsel makes about 9–12 bulk
copies of about 3 KB, so these samples are the byte copy itself. On q20 the references are not
contiguous in the dictionary (repeated values), so about 0.9 copies per row remain, the case D1
accepts. The maintainer accepted this outcome on 2026-11-02.

### D2 variant (task 2.4, 2026-11-02)

Local smoke scope: the maintainer's laptop inside the dev container, `make jmh-smoke
INCLUDE='StorageReadBenchmark.nodeScanDictionaryString|LdbcExecutionBenchmark'` (`smoke` preset: 1
fork, 2 × 1 s warmup, 3 × 1 s measurement, `-prof gc`), no CPU pinning, `scaling_cur_freq` about
4.5 GHz. Errors are the JMH 99.9 % half-widths of 3 iterations. These numbers are attribution only,
not facts. "Before" is HEAD `Column.java` (per-value `copyBytes` and `valueAt`) over this change's
codecs.

| Benchmark | Before | `MemorySegment.copy` per merged run | Plain byte loop per merged run |
|---|---|---|---|
| `nodeScanDictionaryString` (ns/op) | 58,392 ± 12,190 | 39,529 ± 4,189 | 44,922 ± 9,061 |
| `nodeScanDictionaryString` (B/op) | 132 | 130 | 131 |
| LDBC q17 (µs/op) | 30,813 ± 15,388 | 14,362 ± 33,009 | 16,034 ± 21,115 |
| LDBC q26 (µs/op) | 2,352 ± 4,406 | 1,449 ± 6,244 | 1,825 ± 6,720 |
| LDBC q17 heap (B/op) | 928,511 | 926,745 | 926,905 |
| LDBC q26 heap (B/op) | 633,006 | 631,907 | 632,299 |

The two variants' intervals overlap on the microbenchmark, and the LDBC smoke errors exceed the
scores, so the difference is within noise. Following task 2.4, `MemorySegment.copy` per merged run
stays, being the simpler variant, and the byte loop was deleted. Heap per execution is unchanged.
