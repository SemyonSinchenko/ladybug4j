# Page-read smoke: FileChannel versus FFM pread

Task 1.6 of change 35-1. A smoke measurement, not a benchmark conclusion. The full AWS matrix
was not run.

## Scope

- Benchmark: `storage/src/jmh/java/.../storage/PageReadBenchmark.java`.
- Command: `./gradlew jmh -Ppreset=smoke -Pinclude='PageReadBenchmark'`. That is 1 fork, 2×1 s
  warmup, 3×1 s measurement, and the `gc` profiler.
- Workload: one 4 KiB positioned read per operation, cycling over the 256 pages of a 1 MiB
  temporary file that sits in the OS page cache. One thread.
- Destinations:
  - direct: a reused direct `ByteBuffer`, as page-cache misses use through the staging page;
  - heap: a reused `byte[]`, as scan windows, ART streams, and hash-index loads use.
- `fileChannel*` reproduces the previous `PageFile` calls, including the per-read
  `ByteBuffer.wrap` for heap destinations. `pread*` goes through `PageFile.Lease.readPage` and
  `NativeFile`, so it also pays the lease range checks.
- Host: dev container, 12 vCPUs, Linux 7.2.11 x86-64, Temurin 25.0.4.1 (JMH JVM), 2026-10-29.
  Result file: `build/perf/20261029-174821-jmh/storage.json`, not committed.

## Results

| Case | Time (ns/op) | Allocation (B/op) |
| --- | --- | --- |
| `fileChannelDirect` | 307.2 ± 100.0 | 0.02 |
| `preadDirect` | 285.0 ± 6.4 | 0.02 |
| `fileChannelHeap` | 360.3 ± 225.7 | 56.0 |
| `preadHeap` (critical downcall) | 270.3 ± 29.7 | 0.02 |

## Reading

- Neither destination regresses beyond noise. Both `pread` cases are at or below their
  `FileChannel` counterparts, with smaller error bars. The critical heap downcall is not
  measurably worse, so the design's fallback (moving heap callers onto direct scratch buffers)
  is not applied.
- The `pread` paths allocate nothing per read. The segment wrappers (`MemorySegment.ofBuffer`
  and `ofArray`) are scalar-replaced. The heap `FileChannel` path allocated 56 B/op, which is
  its `ByteBuffer.wrap`. The JDK also copied through a temporary direct buffer internally.
- Not measured: cold reads from disk, concurrent readers, and safepoint latency while a critical
  downcall blocks on a cold page.
