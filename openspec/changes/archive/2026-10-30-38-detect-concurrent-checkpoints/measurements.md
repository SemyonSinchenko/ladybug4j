# Measurements

Smoke measurements for decision D7 (validation cost), recorded on 2026-10-30 in the dev container
(Linux 7.2.11 x86-64, Temurin JDK 25, local SSD). These are smoke results, not benchmark
conclusions; the full AWS matrix was not run.

## Allocation budget (task 3.4)

`ResultValidationTest.oneValidationAllocatesAtMostTheDocumentedConstant` measures one
`ReadSnapshot.requireUnchanged(scratch)` on an unchanged file with the `ThreadMXBean` per-thread
allocation counter (`AllocationBudget`, warmed up):

| Measure | Value |
| --- | --- |
| Heap bytes per validation, measured | 424 B |
| Documented constant (`ResultValidationTest.VALIDATION_BYTES`) | 512 B |
| Native allocations per validation | 0 (the header page is read into the worker's reused `byte[4096]`) |

The 424 bytes are the attribute read: `Files.readAttributes` (its `BasicFileAttributes`, the
`FileTime` and the file key) and the `CheckpointFingerprint` record. The header `pread` into the
caller's scratch and the `Arrays.equals` compare allocate nothing. The streaming budget test
(`ResultStreamTest.steadyStateStreamingAllocatesOneBufferSetPerResultBatch`) asserts per published
result batch at most the existing root-sink budget plus this constant, and its native-allocation
assertion (two buffers per extra result batch) is unchanged.

## JMH smoke (task 5.1)

- Case: `main` `PipelineBenchmark.scanExtendResult` (the streaming smoke case: one whole execution
  of `MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID` on the optimizer fixture
  `benchmark-small-db`, results streamed and taken batch by batch), `threads` 1 and 4.
- Command: `timeout 600s ./gradlew jmh -Ppreset=smoke -Pinclude=PipelineBenchmark --no-daemon`.
  Smoke preset: 1 fork, 2 × 1 s warmup, 3 × 1 s measurement, `-prof gc`.
- "Without" is the same build with the per-batch `validateFingerprint` call in
  `ResultCollector.RootSink.publish` removed for the run only (acquisition and end-of-stream
  validation stay); the source was restored afterwards.

| Variant | threads | Time (µs/op, ± 99.9% CI) | Raw iterations (µs/op) | Allocation (B/op) |
| --- | --- | --- | --- | --- |
| with per-batch validation | 1 | 303.7 ± 381.6 | 327.3, 296.4, 287.4 | 194017 |
| without per-batch validation | 1 | 307.7 ± 191.2 | 318.5, 297.5, 307.2 | 193819 |
| with per-batch validation | 4 | 620.7 ± 299.3 | 638.0, 605.4, 618.6 | 615588 |
| without per-batch validation | 4 | 626.5 ± 199.4 | 633.3, 632.3, 613.9 | 615488 |

## Decision (D7)

The per-batch validation adds no measurable time on the streaming smoke case: the "with" means are
1.3% (1 thread) and 0.9% (4 threads) *lower* than "without", well inside the smoke confidence
intervals. Its allocation difference is 198 B/op and 100 B/op, within the documented per-validation
constant. The 2% threshold is not exceeded, so the per-batch header read stays; batch validation
compares identity, size, modification time, and the header page.

The smoke intervals are wide, and a query with many small result batches amortizes the 4 KiB
`pread` and compare over fewer rows than this case; the maintainer's full evaluation may revisit the
decision with the `full` preset.
