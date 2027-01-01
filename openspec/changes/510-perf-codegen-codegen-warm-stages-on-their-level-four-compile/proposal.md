# Proposal: Warm stages on their level-four compile

Status: draft stub, from 411-13 (2027-01-01); not implemented; unplaced.

## Why

411-6 declares a generated stage warm after a run count (1,500 generated runs; 600 marked where C2
began on 411-1's forks), provisional constants. 411-13 (AWS c7i host C, cpuidle C1E/C6 off, 1
worker, cold forks, one fused aggregate-update stage of 524-7,511 bytecode bytes) found that the
stage's first level-4 compile ends within about 300-600 generated batches for methods up to 6.2 KB
(1.4-3.1 s into a cold process), so the count waits 2.5-5x longer than C2 needs, while for 6.8-7.5
KB methods C2 takes 2-4 s and its code arrives after about 1,500-2,400 generated batches, so the
count calls the stage warm while it still runs C1 code. The JVM reports the exact moment: a
`jdk.Compilation` event at level 4 for the stage's hot method (`jdk.jfr.consumer.RecordingStream`).

## What Changes (candidate)

1. A warm signal from the level-4 compile of the stage's hot methods (`run0`, `reduce0`, or the
   methods the stage's batches spend their time in), through one process-wide recording stream
   that maps hidden stage classes to their demand state; the run counts stay the fallback where
   `jdk.jfr` is absent (it is optional at run time).
2. Measure the stream's cost with nothing else recording (events per second, CPU, allocation) and
   the cold 20-run sums of temporal, compute and LDBC against the run counts.
3. If 411-2 caps methods near 5 KB first, re-check whether the counts alone are then close enough.

## Capabilities

`codegen/fused-stages` ("Warm-up of a published stage").
