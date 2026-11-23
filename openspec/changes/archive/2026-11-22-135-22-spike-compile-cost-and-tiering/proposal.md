# Proposal

Depends on: 135-18-read-kernel-operands-outside-definitions (the emitter's current loops); 135-16 (the
extend kernel path); 107 (archived: adaptive tiering). Added by the maintainer on 2026-11-20. A spike: its
outcome is a measured decision.

## Why

The tiering rules come from one session, the change 104 spike (accepted 2026-11-02): a compiled region
repays its compile cost only after 20 000-48 000 batches (K4), so adaptive mode compiles after 10 000
batches (query-specific-simd:363); Janino stays the backend (K5: Janino 5-17 ms per compile against 0.2-0.8 ms
for the ClassFile API, re-measurement promised "once change 105's emitter exists" and never done); no Vector
API in query-specific stages (K3: first batch 24-43 ms). Since then:
- with equal measurement windows, adaptive is 0.99-1.02 of interpreted (change 134);
- the JIT tail dominates short runs: C2 takes 40-55 % of the pinned CPU for about 16 s (change 135, item 1)
  and the tail never fully ends (change 135.6.1);
- the compile-cost number is listed as missing (change 124.10);
- Vector API kernels win 2-6x in the interpreter (changes 124.9, 135.12), and nullable `add` is 8x slower
  with 10 % nulls because it does not vectorize (change 135, former 148);
- 10 000 batches is about 20M rows, small for the SF10-class data change 136 targets.

## What Changes

- **Re-measure K4 with today's emitter:** compile time (Janino) plus the C2 time of the generated class,
  attributed per region (JFR compilation events, `-XX:+PrintCompilation` on a profiled fork), against the
  per-batch gain, per region shape (depth, types, selection forms).
- **Re-measure K5:** a ClassFile API backend prototype for the same emitter output (bytecode instead of
  source), compile time and steady state against Janino on the same regions.
- **K3 narrowed:** Vector API flavors inside stages compiled after the trigger, on the nullable arithmetic
  and compare-to-bitmask shapes, with decision-record numbers.
- **Trigger policy:** from the measurements, a policy over exact runtime facts (batches processed times the
  region's measured per-batch cost, or the region's cumulative evaluation time) instead of one batch-count
  constant; never an estimate (change 104 K7 as narrowed by change 124.9).
- **Cells:** JMH smoke locally for compile and steady state; AWS typed `medium` and `large`, LDBC SF1,
  temporal `medium`, interpreted, eager and adaptive with the candidate policy, at least two forks.
- **Recommendation for change 135.25:** backend (Janino or ClassFile), trigger policy and default, Vector API in
  compiled stages; whether change 136 proceeds as drafted. The prototypes are reverted when this spike is
  archived and no default changes; the maintainer decides in
  change 135.25.

## Non-goals

Changing the default execution mode (the change 151 gate); generated hash and aggregate stages (change 136).

## Capabilities

### Modified Capabilities
None in the spike (deltas follow with the decided policy).

## Impact

`codegen` (prototype backend, tiering policy), `benchmark` (compile-cost cells).
