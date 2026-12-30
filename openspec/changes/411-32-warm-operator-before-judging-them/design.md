# Design: Warm operator stages before judging them

## Audit (2026-12-29)

Scope: AWS c7i host, cpuidle C1E/C6 disabled, the 411-10 suites at their gate scales (LDBC SF1,
LSQB, temporal), one fork per query, adaptive mode, 1 worker, the tree of 411-31 with a temporary log
of every operator stage's timed batches (not committed). Per binding with at least 1,500 generated
batches and 8 timed interpreted batches: the generated time per batch in the first 100, 100–600 and
600–1,500 generated batches and after them, over the interpreted time per batch; and the generated
batch at which the path choice first preferred the generated path. Each row is the median over the
bindings of the suite.

| suite | bindings | 0–100 | 100–600 | 600–1,500 | after | slower than 1.1 at 600–1,500 | first preferred, median batch | first preferred after 10,000 batches | never |
|---|---|---|---|---|---|---|---|---|---|
| LDBC | 40 | 5.5 | 2.8 | 1.75 | 0.93 | 29 | 140 | 4 | 2 |
| LSQB | 14 | 18.9 | 2.0 | 1.9 | 0.98 | 9 | 34,816 | 12 | 1 |
| temporal | 22 | 55 | 10.6 | 5.3 | 1.29 | 22 | 68,220 | 17 | 2 |

The fan-out suite has no operator stage with 1,500 generated batches, so it adds no row.

Single bindings reach 130x in their first 100 batches (LDBC q17) and 140x at 100–600 (temporal q14).
No suite meets the closing condition of the proposal (no stage more than 10 % slower while cold), so
the change proceeds.

Not measured: the longest single cold morsel. The audit logged batches, not morsels. The gate
reports each operator stage's cold batches and extra time instead, and a cell worse than 411-31 is
the signal to look for a long morsel.

Out of scope: in the temporal suite 16 of 22 aggregate stages stay slower than interpreted after
warm-up (median 1.29). That is the stage's code, not its warm-up; once a stage is warm the path choice
keeps the interpreted path for them, which is what it should do.

## D1. Real batches under one claim

A cold morsel runs the published stage on real batches. Its price is only the difference to the
interpreted path, and no stage needs a scratch copy of its output (the aggregate update and the top-k
encoding change state in place, so a dry run would need one). One claim per binding (an
`AtomicBoolean`) keeps the overshoot to one morsel, not one per worker. The worker releases it at its
next morsel boundary, before it chooses again, and in `close`, which every sink calls on success,
error and cancellation through `Cleanup.close`. A worker that releases may claim again at once.

## D2. The share

A claim is granted while the binding's cold extra time is at most `COLD_SHARE` (0.25, the region
warm-up's share) of the interpreted time the binding measured. The extra time of a flush is its
generated time minus the same number of batches at the path choice's interpreted average, never below
zero; with no interpreted average yet, the whole time. So a stage that is not slower when cold is not
held back, and one that stays slow costs at most the share plus one morsel. Interpreted time is
reported to the binding also after publication, so the share keeps growing while the interpreted path
runs.

## D3. Cold samples stay out of the choice

Every batch of a cold morsel is timed (two clock reads per batch, for a bounded number of batches),
so the warm rule sees each batch, not one in 16. Cold times feed `StageDemand.Record.recordWarmUp`
(the warm rule of 411-31) and the extra time; they enter neither the path choice's averages nor the
totals that price untimed batches of warm morsels. The first warm morsel brings the first generated
sample, and since the preferred path starts generated, a warm stage runs generated until the averages
say otherwise.

## D4. Warm state per part key

`AdaptiveOperator` keeps one `StageDemand.Record` per part key (`demand.of(key)`), so statements that
share a class share its warm-up, and a stage is warm when every part is. A part whose class was
compiled anew (not a stage-cache hit) starts a new class in its record. Without a demand (tests) each
part has a private record. A forced generated path (`forcesGenerated`) skips the warm-up, as it skips
the choice.

## D5. Counting runs: one count per stage call, not per part call site (deviation)

The proposal asks each part to count at its own call site, since `HashAggregate` reports a generated
batch before `domain.lookUp`, which can answer without hashing, and an aggregate part may have no work
in a batch. This change counts once per `OperatorStageTap.generated` call and records the same runs
and rows into every part's record. Counting per part would thread a part index through every sink's
stage calls (five sinks) for a case that only over-counts the key part of small-domain aggregates.
An over-counted part reaches the C2 thresholds early, but the rule still waits the compile margin of
wall time after them and for settled times or 16 quanta, so the error is a warm decision some quanta
early, not a judgment on interpreter code. If the gate shows small-domain aggregates judged cold, the
per-part count is the fix.

## Tests

`OperatorStageTest`, over a fake binding with a tick clock and the claim and share rules of
`AdaptiveOperator`, with 1 and 4 workers: a stage that costs 3x until warm and 0.7x after is
preferred; a stage that stays 3x spends at most the share plus one morsel and never enters the choice;
a failure inside a cold morsel releases the claim, leaks no buffer, and a later execution continues
the warm-up. The results of every run equal the interpreted rows. The real sinks run cold and warm
morsels mixed in every adaptive differential test of `main`, since adaptive is the default.

## Gate

AWS c7i hosts, cpuidle C1E/C6 disabled, the 411-31 tree as the base in the same session, four rounds
of one fork per query and cell (maintainer decision of 2026-12-29: LDBC and LSQB are join suites where
generated code barely changes the time, so they only guard against regressions; the decision comes
from the suites where generated code can win or lose).

- Regression suites, LDBC SF1 and LSQB SF1: adaptive base, head and a head twin with 1 worker, and
  adaptive base and head with 8 workers. Pass: no geomean worse than the base beyond the twin's noise.
- Decision suites: temporal (the 15 queries without controls), fan-out, a compute suite of 12
  expression-heavy queries over LDBC SF1 (boolean, arithmetic, transcendental, date parts, regular
  expression, sparse and selective extends) and 12 expression and grouping queries of the types
  suite. Cells: adaptive base, head and twin, interpreted and eager on head with 1 worker, adaptive
  base and head with 8 workers.
  - Pass: no geomean worse than the base beyond the twin's noise, and no query worse than the base
    beyond the twin's largest per-query deviation.
  - Reported, per query, as head adaptive over min(interpreted, eager), next to the base.
- Cold forks on temporal, fan-out and compute: four forks per query, one cold run then 20 timed runs,
  for adaptive base and head and interpreted and eager on head. Reported: the cold run and the first
  timed runs, head over base.
- Per operator stage, from the profile: the cold batches, their extra time and the morsel at which the
  generated path was first preferred.

The compute queries are adapted from the maintainer's benchmark suites to the gate's LDBC schema and
are run from the gate kit, not committed; a later change can commit them as a workload.
