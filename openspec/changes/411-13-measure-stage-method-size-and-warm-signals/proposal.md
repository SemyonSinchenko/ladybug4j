# Proposal: Measure stage method size against C2 time, and compare warm signals

Status: draft stub. Codegen block, from change 411-1 (2026-12-29), which measured C2 compile time
and first-C2 latency of generated stage methods on four suites but not these two items. Measurement
only.

## Why

411-1 found the latency of a generated stage is the time to reach C2's tiered thresholds (median
0.6-2.3 s after definition on AWS c7i), while C2 itself took at most 130 ms. Two inputs of later
parts stay unmeasured:

- Whether C2 time grows sharply with method size. The laptop saw a 4,551-byte `run0` (custom/boolean
  b7 after change 420) reach C2 only 10-15 s after start in some processes; the 8,000-byte budget
  (`HugeMethodLimit`) has no measurement behind it. Part 411-2 splits stages to a measured cap.
- Which warm signal 411-6 should use. It uses run counts (600/1,500, provisional), a 150 ms margin
  and a settled time per row (1.15 of the best quantum). A JFR `jdk.Compilation` level-4 event for
  the stage method (`jdk.jfr.consumer.RecordingStream`) was never tried as a signal, nor its cost
  with a recording always on.

**Partial measurement (444's Session A, AWS c7i host C, 2026-12-30, cold forks, real stages not
the synthetic sweep):** first level-4 compile of a stage method a median 1.6 s after the first region
compile (64 fork/query cells; last 4.2 s); compute b1/b3 `run0`: C1 code 160-390 KB, C2 200-280 KB at
270-450 ms per compile; b1's tier-3 compile fails in 3 of 4 forks; b3 adaptive has no level-4 `run0`.
Items 1 and 2 below stay open; item 2 now also feeds draft 478.

## What Changes (measurements)

1. Synthetic generated stage methods of 1-8 KB and 1-16 columns: C2 compile time and the time until
   the per-row time settles, alone and beside a running interpreted workload (compile-queue
   contention). Laptop for attribution, AWS c7i for the numbers.
2. For one stage, when each signal says warm against when its per-row time reaches steady state:
   JFR level-4 event, settled time per row, the 411-6 run counts.

## Outputs

A method-size cap for 411-2 and a warm signal with its cost for 411-6's constants, each with its
measured scope.

## Capabilities

None (measurement only).
