# Design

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

`overlaps` is called from `MemorySegment.copy` in `Column.copyBytes:1131`, once per value;
`unpackTail` from `Column.valueAt` in `resolveSparseRanges:1063-1064`, twice per value.

AWS baseline of `LdbcExecutionBenchmark` (2026-11-02 11:19 UTC, c7i.4xlarge, `full` preset: 3 forks ×
10 × 2 s, `-prof gc`, 1 thread, pinned to CPU 1 of the change 104 placement; raw JSON in
`.agents-memory/104/aws/2026-11-01/ldbc-execution-jmh/`). It ran right after calibration 4 of the
change 104 session; the labels apply the 5 % rule of change 104 design D3 to each score's own error.
The fork means agree within 3–6 %; the larger errors come from iteration-to-iteration swings,
consistent with young collections driven by the allocation per execution. Native warm medians at
1 thread on the same instance (phase 3): q01 0.06 ms, q03 0.01 ms, q08 0.18 ms, q09 0.05 ms,
q17 0.86 ms, q20 0.26 ms, q26 0.13 ms.

| Query | µs per execution | Score error (99.9 %) | Label | Heap per execution | Fork means (µs) |
|---|---|---|---|---|---|
| q01 | 2,378 | 7.1% | noisy | 514 KB | 2,377, 2,453, 2,305 |
| q03 | 331 | 0.3% | fact | 336 KB | 332, 330, 332 |
| q08 | 2,638 | 5.1% | noisy | 730 KB | 2,604, 2,676, 2,634 |
| q09 | 1,878 | 12.5% | noisy | 676 KB | 1,865, 1,829, 1,941 |
| q17 | 29,650 | 6.2% | noisy | 901 KB | 30,032, 29,326, 29,590 |
| q20 | 20,582 | 3.0% | fact | 241 KB | 20,799, 20,848, 20,100 |
| q26 | 2,241 | 6.1% | noisy | 615 KB | 2,223, 2,232, 2,268 |

## Open points for planning

- Whether the plain loop or `MemorySegment.copy` per contiguous run is faster for short strings
  (measure both on the AWS kit before choosing).
- Whether relationship string properties share the node path.
