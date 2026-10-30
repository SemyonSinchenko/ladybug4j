# Measurements

Scope: a **smoke run**, not a benchmark conclusion. One focused JMH case,
`main` `HashJoinBenchmark.query9` (LDBC query 9 neighbour-property join over
`benchmark-small-db`), with the change-27 `smoke` preset: 1 fork, 2 warmup and 3
measurement iterations of 1 s, 1 thread, average time, GC profiler on. The error
bars are 99.9 % confidence intervals over three iterations and are wider than every
difference reported here.

Command: `timeout 900s ./gradlew jmh -Ppreset=smoke -Pinclude='HashJoinBenchmark' --no-daemon`

Machine: 13th Gen Intel Core i5-1335U (12 logical CPUs, laptop, frequency scaling on),
x86-64 Linux dev container. JMH 1.37, JDK 25.0.4.1 (Temurin, OpenJDK 64-Bit Server VM).

## Before (unmodified tree, commit `2b41aeb`)

Results: `build/perf/20261029-233049-jmh/main.json` (not committed).

| sip   | variant | time/op (us)        | B/op                  |
|-------|---------|---------------------|-----------------------|
| true  | direct  | 781.292 ± 2054.184  | 546149.597 ± 9970.593 |
| true  | chained | 837.116 ± 2219.932  | 546729.075 ± 18298.478 |
| false | direct  | 788.535 ± 2801.357  | 544977.669 ± 11138.602 |
| false | chained | 587.683 ± 1602.663  | 544804.953 ± 8898.013 |

## After (this change, same machine, command, and preset)

Results: `build/perf/20261030-000042-jmh/main.json` (not committed).

| sip   | variant | time/op (us)       | B/op                   |
|-------|---------|--------------------|------------------------|
| true  | direct  | 707.502 ± 757.196  | 603795.006 ± 8877.229  |
| true  | chained | 631.509 ± 922.166  | 604182.074 ± 9289.993  |
| false | direct  | 678.646 ± 2389.669 | 602261.224 ± 10263.392 |
| false | chained | 668.409 ± 1989.042 | 602592.500 ± 8545.287  |

## Comparison

| sip   | variant | time/op before → after (us) | B/op before → after          |
|-------|---------|-----------------------------|------------------------------|
| true  | direct  | 781.3 → 707.5               | 546 150 → 603 795 (+57 645)  |
| true  | chained | 837.1 → 631.5               | 546 729 → 604 182 (+57 453)  |
| false | direct  | 788.5 → 678.6               | 544 978 → 602 261 (+57 283)  |
| false | chained | 587.7 → 668.4               | 544 805 → 602 593 (+57 788)  |

**Time.** No regression: every difference is far inside the error bars, three of
four cells are faster, and the one slower cell (sip off, chained) moves by less than
a tenth of its interval. A smoke run cannot resolve differences of this size.

**B/op.** A real, constant increase of about 57 KB per query execution in every
cell, above the ±9–10 KB noise. It is per-execution setup, not per row or per batch:
the build-sink and probe allocation-budget tests (`HashTableMemoryTest`,
`HashJoinTest.eachProbeShapeStaysWithinTheShellBudgetPerBatch`) show no per-batch
growth. Its sources, derived from the code (not separately profiled):

- `HashTable.WorkerPartitions` scratch sized to the 2048-row batch capacity, new
  relative to the old partition: `kept` and `ordered` (`int[2048]` each, the counting
  sort by partition) and one `int[2048]` of key positions per key, about 24.6 KB;
- per non-empty partition, the heap shells of a worker partition and its first chunk
  (chunk, entry-region slices, owners and leases, two `RowBuffer`s with their column
  and buffer objects). Query 9's build spreads over all 16 partitions where the old
  table had one chunk, so these shells occur up to 16 times, about 30 KB.

Both terms scale with partitions × workers × plan columns, never with entries, as the
hash-table memory requirement allows. They are not investigated further here; if a
later measurement shows them mattering, the counting-sort scratch can be skipped
for single-partition batches and the first-chunk shells shared.

## Decision: `int` direct flavor

Not added. The design added it only if direct entries widening from 4 to 8 bytes
caused a measurable time regression. The direct cells show none (781 → 708 us and
789 → 679 us, both inside noise), and query 9's direct array is small.
