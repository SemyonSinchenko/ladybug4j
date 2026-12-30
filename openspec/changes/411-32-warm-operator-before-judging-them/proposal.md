# Proposal: Warm operator stages before judging them

Status: implemented 2026-12-29 (audit in design.md; runs counted per stage call, not per part call site, design D5); AWS gate pending. Codegen block, from a review of changes 411-6 and 411-7 (2026-12-29).

Depends on: 411-30 (the shared choice), 411-31 (the warm rule).

## Why

411-6 warms region classes only. An operator stage (join key hashing, aggregate update, top-k
encoding) is published cold, and `OperatorStageTap.choose()` runs it at once because it has no
generated average. Its first samples are bytecode-interpreter and C1 code. If they lose to the
interpreted path by more than the margin, the stage is left with every 32nd morsel, which is also the
only way it can reach C2.

A model of the rule (one worker, 10 batches per morsel, the class cold for its first 1,500 batches and
then 0.7 of the interpreted time) shows the trap:

| cold time / interpreted | generated preferred, today | with a 1-in-4 quota |
|---|---|---|
| 0.9 | batch 1,540 | batch 6,010 |
| 1.5 | batch 49,990 | batch 6,010 |
| 3 | batch 53,190 | batch 6,010 |

50,000 batches of 2,048 rows are about 100 million rows, so a stage in this state is effectively
never used. The first row is the price: a stage that is not slower when cold gets there later with a
fixed quota, hence the time-based quota below. The real cold ratios are not measured, nor
whether any benchmark stage is caught.

## What Changes

**Warm on real batches, not on dry ones.** A cold operator stage computes correct results, so its
batches can be real work, and the price is only the difference to the interpreted path. A dry run
costs its full time. It also needs a scratch copy of whatever the stage writes: easy for key hashes,
not for `AggregateStage.update`, which changes aggregate states in place, or for `TopKStage`, which
compacts positions and writes records.

- While a stage is cold, a worker runs a morsel on it only if the *extra* time so far (generated time
  minus the same batches at the interpreted average, not below zero) is within a quarter of the
  binding's interpreted time. A stage that is not slower when cold is therefore not held back.
- At most one worker of a binding runs a cold morsel at a time, so the overshoot is one morsel and not
  one per worker. The claim is released at the next morsel boundary and on close, error and
  cancellation.
- Cold samples feed the quota and the profile, not the generated average. The first warm morsel starts
  the average. Exploration starts when the stage is warm.
- Warm state is kept per stage key in the existing `StageDemand.Record`, so statements that share a
  class share its warm-up. An operator stage may have several parts (keys, update), each with its own
  key; it is warm when every part is. A newly defined class starts cold, as for regions.
- **Only calls into the generated class count as runs.** `HashAggregate` reports a generated batch
  before `domain.lookUp`, which can answer without hashing, and an aggregate part may have no work in a
  batch. Each part counts at its own call site.
- The profile reports cold batches and their extra time per operator stage.

Not included: dry runs for key hashing. If the audit shows that one-morsel overshoot hurts, a dry
quantum for `KeyHashStage` alone is the fallback, since it writes only a scratch hash vector.

## Audit first

Over the 411-10 suites, per operator stage: time per batch in the first 100, 600 and 1,500 generated
batches and after C2, against interpreted; and the batch at which the choice first prefers generated.
Read it once with the generated path forced and once adaptive. Close this draft with the numbers if no
stage is more than 10 % slower than interpreted while cold.

Then the overshoot: the longest single morsel on a cold stage, above all for stages with Vector API
kernels, which box before C2. If one cold morsel costs more than a compile budget (200 ms), such
stages wait for 411-15.

## Requirement deltas

codegen/fused-stages, added requirement "Warm-up of a published operator stage": a cold operator
stage SHALL run morsels only within a bounded share of extra time and on at most one worker at a
time; time measured on a cold stage SHALL NOT enter the averages the path choice compares.

- **Scenario: A slow start is forgiven.** WHEN a stage is slower than interpreted until warm and
  faster after, THEN it becomes the preferred path within a bounded number of morsels after it is
  warm.
- **Scenario: Warm-up is bounded.** WHEN a stage stays much slower than interpreted, THEN the extra
  time of its cold morsels is at most the share plus one morsel.
- **Scenario: Results do not depend on warm-up.** WHEN an aggregate, a hash join and a top-k run with
  cold and warm morsels mixed over 4 workers, THEN each result equals the interpreted result.
- **Scenario: Cleanup.** WHEN an execution fails or is cancelled during a cold morsel, THEN the claim
  is released, a later execution can continue the warm-up, and no buffer leaks.

"Warm-up of a published stage" (modified): its title and text name region stages. "Morsel-boundary
switch" (modified): the measured choice of an operator stage begins when the stage is warm.

## Tests

- A fake binding under a test clock whose stage costs 3x for its first N batches and 0.7x after: the
  choice prefers it within the bound. On the current code it needs tens of thousands of batches.
- The same with a stage that stays at 3x: extra time within the bound.
- The four scenarios above over the real hash join, aggregate and top-k sinks.

## Gate

AWS, the 411-10 cells, four forks, plus cold forks, since warm-up is paid there: no cell worse than
411-30 and 411-31 beyond noise. Report per operator stage the time from publication to first
preferred.

## Capabilities

codegen/fused-stages (added: "Warm-up of a published operator stage"; modified: "Warm-up of a
published stage", "Morsel-boundary switch").
