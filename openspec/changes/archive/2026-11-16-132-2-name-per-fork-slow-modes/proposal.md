# Proposal

Depends on: 132-analyze-memory-checks-and-jit-in-hot-paths (task 1.4 left open, finding F4).

## Why

The same build's median varies up to 3x between rounds on several LDBC queries (changes 131, 131.1,
132: q19 medians 14-21 ms with minimums 6.6-6.95 ms; q22 about 5 ms medians in both modes of one run
with minimums at 0.6-0.7 ms). Change 124.15 measured one-worker fork spreads with a median of 1.36
at SF1. The gates of changes 131 to 132 had to fall back on minimums, and a slow mode that users hit
is a performance defect in its own right. Change 132 did not name the cause (its task 1.4).

## What Changes

- **Per-fork evidence:** for the bimodal queries, the runner records per fork the compiled tier and
  inlining of the query's hot methods at the end of warm-up, GC pauses and safepoint time in the
  measured window, and the CPU it ran on.
- **Slow against fast:** compare a slow and a fast fork of the same query and build until the cause
  is named (JIT outcome, GC, scheduling, page cache, memory placement), then fix it or record why it
  stays.
- **Report the spread:** the runner result states each query's per-fork medians, so a gate can see a
  bimodal query instead of a single pooled median.

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: per-fork medians and slow-mode evidence in the runner result.

## Impact

- `benchmark` (runner result, JIT and GC facts), and whichever engine area the cause is in.
