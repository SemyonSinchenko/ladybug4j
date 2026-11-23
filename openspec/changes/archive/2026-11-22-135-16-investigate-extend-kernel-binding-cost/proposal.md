# Proposal

Depends on: 135-15-relax-native-mimicking-requirements (short-circuit evaluation and the placement rule for predicates that may raise, design D2); 135-2-add-extend-step-kernels (owned extend predicates; its step 3, the generated
predicate kernel, was reverted after its gate); 135-2-1-cut-relationship-column-decode-cost (the
decode share that capped step 3's possible gain); 134-analyze-generated-stage-gains (a shared
kernel compiled slower inside generated regions); 135-6-stabilize-jit-steady-states and
135-6-1-measure-steady-state-over-time (the fork rules that step 3's one-fork cells predate).
Added by the maintainer on 2026-11-20.

## Why

Change 135.2 reverted its generated extend predicate kernel because eager steps 1-3 against steps
1-2 measured temporal `medium` 1.048 (`a01` / `a02` minimums 1.09 / 1.12), fan-out 0.999 and typed
`extend` 0.958. Its design D5 attributes the loss to two causes: a generated single comparison is
no faster than the build-time kernel the interpreter runs, and "the frame binding per window costs
the rest". The second cause was inferred, not profiled: no CPU profile of the step 3 tree exists.
The rejection therefore rests on an unattributed fixed cost per decoded window, on predicates of
depth 1-2 (change 104 K1: fusion wins at depth 4 and more), at a time when predicate evaluation was
4-20 % of the extend's time against 55 % for column decode (`a01`, change 135.2 D2), and with one
fork per cell before the fork rules of changes 135.6-135.6.2.

The maintainer's code-generation case is the extend: complex edge-property predicates such as the
anti-money-laundering scores, exact `DECIMAL` arithmetic and `CASE` scores evaluated on every edge.
Until change 135.15 those could not reach an extend at all: owned predicates had to be error-free
(`PhysicalMapper.errorFree`), which excludes every function that may raise (integer and `DECIMAL`
overflow, division) and every `CASE` expression. Change 145.1 lists generated kernels as a non-goal
on the strength of change 135.2 D5. This change decides, with measured and attributed numbers,
whether that verdict holds.

## What Changes

- **Restore the kernel as an experiment.** Re-implement change 135.2's step 3 as its design D3
  describes it (owned predicate stages lowered by the change 105 emitter to one fused stage per
  extend, bound per worker, interpreted mode unchanged), behind the existing modes, with its
  differential tests.
- **Attribute the per-window cost.** Profile (async-profiler CPU over the measured window,
  `-XX:+PrintInlining` and perfasm at the `CompiledStage.run` call site) the step 3 path against
  the interpreted owned predicates on temporal `a01` / `a02`, fan-out `d0016` / `d1024-filter-10`
  and typed `ets-extend`. Split the cost into: frame binding (per-column view binding, mask
  initialization, result reset), the mask-to-positions conversion, the stage call itself (dispatch,
  inlining of shared kernels inside the stage, change 134's open question), and evaluation. Record
  the decoded window sizes the extend actually hands to the kernel per query.
- **Cut what the attribution names,** for example binding once per batch instead of once per
  window, writing kept positions directly instead of a mask, or a monomorphic call site, when the
  attribution shows it; each cut with its own measurement.
- **Predicate depth ladder.** A JMH case and an end-to-end typed cell over an extend with
  error-free predicates of depth 1, 2, 4 and 8 (comparisons, `AND`/`OR`, `DOUBLE` arithmetic) and
  window sizes from 16 to 2 048 rows, generated against interpreted, so the crossover is known
  instead of assumed.
- **Raising predicates in extends.** Under change 135.15's placement rule (design D2.3), let an
  extend own conjuncts that may raise (`DECIMAL` and integer arithmetic, `CASE` scores), evaluated
  with short-circuit over the rows earlier stages kept, in the interpreted and generated paths, with
  differential tests against the row reference (false or null earlier conjuncts with failing later
  ones, overflow at kept and dropped rows). Add `DECIMAL` and `CASE` score cells (temporal `a01_ctl`,
  `a06`) to the gate.
- **Outcome by the gate rule** below: the kernel is kept (with the cuts and predicate depths that won)
  or reverted, and `design.md` records the numbers. Whether change 145.1's generated-kernel non-goal
  stays is left open: the findings, the recommendation and that question go to change 135.25, which
  the maintainer decides after the night's spikes.

## Gate

AWS, one worker, eager and interpreted in one runner invocation per cell, at least two forks per
cell under the change 135.6.1 measured-window rules, native in the same session: temporal `medium`
(the change 135.2 cells), fan-out, typed `extend` and the depth-ladder cell, LDBC SF0.1 and SF1 as
controls. The kernel is kept only with a win beyond the noise rule on at least one predicate class
and no regression beyond it elsewhere; otherwise it is reverted again and the attribution is the
outcome.

## Non-goals

Relation predicates over bound-side values (change 145.1); generated kernels in recursive extend (change 150); Vector API kernels (they need a
decision record).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: "Extend owns its error-free predicates" becomes a requirement over
  conjuncts that may raise (placement rule of change 135.15 D2.3, short-circuit over earlier
  stages' survivors), whatever the kernel's outcome; generated evaluation is added to it only if the
  kernel is kept.

## Impact

`processor`, `codegen`, `storage`, `benchmark` (the depth-ladder cases).
