# Proposal: Report exhaustion once the end is read

Status: draft stub, found during change 323 (2026-12-27); scope to be designed.

## Why

`DatabaseApiTest.aStartedResultReportsItsEndOnlyWhenKnown` failed once in a full `check` on the
maintainer's laptop and passed three times alone. After `nextUnit()` returned `null`,
`QueryResult.isExhausted()` was still `false`. `StreamingTask.endProduction` publishes the end to
the consumer through `handOff.endProduction(failure)` and only afterwards, after the
`beforeProductionDone` hook, calls `handOff.markProductionDone()`. `ResultStream.exhausted()` reads
`handOff.productionDone()`, so a consumer that has just read the end can see `false` for a short
window. The public contract says exhaustion means that every unit was handed out and the query ended
successfully, which is already known once the end is published.

## What Changes

- `exhausted()` is true as soon as a successful end has been handed out (for example, by reading
  `task.ended() && task.succeeded()` with the happens-before edge of the hand-off lock), while
  `productionDone()` keeps its meaning of "resources released".
- A deterministic test uses the `beforeProductionDone` hook to hold the window open.

## Impact

`processor` (`ResultStream`, `StreamingTask`), `main` tests.
