# Proposal: Stabilize the JFR morsel-count test

Status: draft stub, from the gates of drafts 496 and 497 (2027-01-01); not implemented; unplaced.

## Why

`JfrEventsTest.consecutiveQueriesCarryTheirOwnExecutionIds` runs one prepared scan-and-extend twice
on two workers and asserts both executions emit equal counts of every event type. Under host load on
the maintainer's laptop dev container it failed twice in full gates (`OperatorMorsel` 42 against 37,
`Morsel` 9 against 8) and passed five times alone: how many morsels each worker takes depends on
scheduling, so the equality tests the scheduler, not the execution IDs.

## What Changes (candidate)

Assert the execution-ID property (every event carries one of the two IDs, both executions emit each
event type, the per-pipeline and per-task counts that the plan fixes are equal) and compare morsel
counts only where the plan fixes them, or run the test with one worker.

## Impact

`main` tests only.

## Also seen (gate of 499, 2027-01-01)

`NestedPoolReuseTest.warmedNestedBatchesStayWithinTheSchemaNodeShellAllowance` (`:common:allocationTest`)
failed once in `slowCheck` with "nested pooled batch allocated 2984 heap bytes; shell budget is 2976"
(8 bytes over) and passed 3 of 3 runs alone. 499 does not touch `common`. Candidate: find the
one-off 8-byte allocation (likely a lazily initialized JDK structure) and warm it before measuring;
never raise the budget.

## Also seen (gate of 494, 2027-01-01)

`HotLoopJitTest.restructuredLoopsCompileSmallAndNeverOnStackReplacement` (`slowCheck`) failed once
with "AggregateFunction::countStarsInArea reached C2" and passed 2 of 2 runs alone; 494 touches no
aggregate or loop code. Candidate: the test's C2 observation depends on how long the JVM runs the
loop under host load; bound what it counts, not when C2 arrives.

## Also seen (gate of 504, 2027-01-01)

Under host load (laptop load average 6-13) the test failed in `slowCheck` and then 6 times in a row
alone with the same counts (`OperatorMorsel` 42 against 37, `Morsel` 9 against 8), passed 4 of 4 on
a copy of the tree without 504 at the same time, then passed 3 of 3 on both trees interleaved. The
two trees plan the test's query identically, so the streak was scheduling, not the change.
