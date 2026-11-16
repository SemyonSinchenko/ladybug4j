# Proposal

Depends on: 124-15-run-third-performance-checkpoint (the defects it found in the kit).

## Why

The change 124.15 sessions exposed defects in the remote kit (`benchmark/harness/remote`) that
every later gate inherits:

- **A cut step leaves processes running.** When a phase hit its bound during a Ladybug4j runner
  cell (`idle-b`, instance B, 06:56 UTC), the kit stopped the runner but its fork JVM kept
  running; the load average was still about 2 when the closing calibration started, which came
  out 93 % slower than the first and failed the session's stability verdict.
- **Profiles build datasets they never use.** Profile A's `datasets` phase built temporal
  `medium` and `large` and typed `medium` and overran its 30-minute bound.
- **Cells far longer than their phase expects.** Each adaptive-mode cell on typed `medium` took
  38 minutes, so `codegen3` overran before its recorded cells; `lsqb-temporal` and `idle-b`
  overran too.
- **The adaptive cells and their baselines used different measuring windows**, so their ratio is
  biased towards adaptive.

## What Changes

- A cut, timed-out or stopped step kills its whole process tree (process group), and the kit
  checks that no benchmark process of the step remains before the next step starts.
- A profile builds only the datasets its phases read.
- Every cell's options come from one table per cell kind, so a comparison's two sides always use
  the same windows; the adaptive cells use the typed windows of their baselines.
- Expected minutes per phase recalibrated from the 124.15 phase times, and the per-cell time of
  long cells capped by their phase bound before they start.
- Offline self-tests for each item (a fake runner that forks a child, a profile's dataset list).

## Non-goals

- New measurement cells (change 136 plans the next checkpoint).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: cut steps leave no process behind; comparable windows per comparison.

## Impact

- `benchmark/harness/remote` (`session.py`, `checkpoint.py`, `checkpoint2.py`, `checkpoint3.py`),
  their offline self-tests.
