# Proposal: Measure the cold ramp of adaptive stages

Status: draft stub, from the gate of 411-31 and 411-32 (2026-12-30). Needs a per-stage profile in the
gate kit and AWS attribution; not implemented; unplaced.

## Why

The gate of 411-32 (AWS c7i, cpuidle C1E/C6 disabled, base 411-31) passed every warm suite, but its
cold forks (four forks per query, one cold run then 20 timed runs, 1 worker) show adaptive slower
than the best fixed mode over the first 20 runs on both trees:

| suite | head adaptive / min(interpreted, eager), 20 runs | base |
|---|---|---|
| temporal (15 queries) | 1.055 | 1.059 |
| compute (12 queries over LDBC SF1) | 1.106 | 1.089 |
| fan-out (24 queries) | 0.995 | 0.988 |

On compute b1-bool-knows the 20 runs take 18.5 s adaptive against 14.1 s eager, b3-bool-work 21.6 s
against 13.7 s; warm, adaptive matches eager on both. The generated path is reached late.

Three measurements the gates of 411-31 and 411-32 planned were not taken, because the matrix kit
records no per-stage profile:

- per key of a region (411-31): morsels and wall time from publication to warm, the warm condition
  that held last, keys never warm although their interpreted time passed ten budgets; the
  deoptimization count of 411-1 on the current tree;
- per operator stage (411-32): cold batches, their extra time (`COLD_BATCHES`, `COLD_EXTRA_NANOS`) and
  the morsel at which the generated path was first preferred;
- with 8 workers, compute head over base was 1.002, 1.017, 1.006 and 1.015 per round (boolean
  queries about 5 % each) and types about 1 % after round drift, with no 8-worker twin; a candidate
  cause is the timing of every cold batch.

## What Changes (candidate)

1. The gate kit records the query profile of chosen runs (the cold run and runs 1, 5 and 20 of a cold
   fork; one warm run per round) next to the timings, so per-stage and per-key counters reach the
   results.
2. Attribute the ramp on compute b1/b3 and temporal: which of publication, warm-up, the warm rule and
   the path choice holds the generated path back, and for how many morsels.
3. Then a change to the slowest step, with its own gate; the cold forks of temporal and compute against
   the best fixed mode are its decision cells, and an 8-worker twin bounds the noise.

## Capabilities

benchmark gate kit (profiles); codegen adaptive warm-up and path choice, decided after the attribution.
