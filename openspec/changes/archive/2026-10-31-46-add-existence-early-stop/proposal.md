# Proposal

Depends on: 87-stabilize-cancellation-and-allocation-tests.

## Why

The optimizer already rewrites `COUNT(...) > 0` existence checks into a LIMIT under
the aggregate (stage 17). Execution should stop globally after the first qualifying
row instead of draining every source.

## What Changes

- **Global early completion:** when a bounded-input aggregate or limit is satisfied,
  the runtime signals completion. Sources stop issuing morsels and running tasks
  finish their current batch.
  - It uses the existing cancellation machinery, with bounded joins.
  - It is distinct from user cancellation in diagnostics.
- An aggregate comparison to Boolean returns the right value on empty input.
- **Tests:**
  - early stop with several workers;
  - no leaked leases or pins after early completion;
  - empty input;
  - deterministic results.

## Non-goals

New optimizer rewrites.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/pipeline-runtime`: global early completion.
- `processor/hash-aggregate`: a distinct that reaches its cap completes its pipeline for every
  worker, replacing "the other workers continue".

## Impact

`processor` scheduler and sinks.

Support-matrix delta, all entries stay `IMPLEMENTED` with a new scope text:
- `Limit`: a satisfied limit completes its pipeline's input for every worker.
- `Distinct`: "no global early stop across workers" becomes a global stop at the cap.
- `Task`: early completion is not a failure, and finalize still runs.
- `QueryProfile`: early-completion counters.
