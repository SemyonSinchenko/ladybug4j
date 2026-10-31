# Spec Delta

## ADDED Requirements

### Requirement: Early completion of a pipeline
When a limit has passed its last row, or a capped distinct has reached its cap, the pipeline SHALL complete for every worker. Each worker SHALL stop pulling input below that operator at its next batch or morsel, finish the batch in progress, and end normally. Operators above it SHALL still drain the rows they already received. This is a Ladybug4j divergence: native stops only the worker that sees the limit.

#### Scenario: Other workers stop early
- **WHEN** `LIMIT 1` sits over a filter that rejects every row but the first one of a scan over many morsels, with 4 workers
- **THEN** the result has 1 row, the scan claims fewer morsels than the table has, and every worker ends without error

#### Scenario: Operators above the limit drain
- **WHEN** a limit's last batch feeds an operator above it that turns one input batch into several output batches
- **THEN** every output row of that last batch reaches the sink, and the total equals the result without early completion

#### Scenario: Lower limit leaves the upper one running
- **WHEN** a pipeline holds two limits and only the lower one is satisfied
- **THEN** operators between the two limits keep draining, and operators below the lower limit stop

#### Scenario: Limit larger than the input
- **WHEN** a limit exceeds the number of input rows
- **THEN** no early completion happens, and the result holds every input row

### Requirement: Early completion is not cancellation
Early completion MUST NOT record an error, raise the cancellation flag, or end the waits of the query governor. A completed non-root pipeline SHALL combine every worker and finalize its shared states once, and dependent pipelines SHALL start. A completed root pipeline SHALL publish end-of-stream after its last validated batch. A cancellation, failure, or timeout recorded before production ends SHALL still be the execution's error.

#### Scenario: Existence aggregate finalizes
- **WHEN** an existence check reads `LIMIT 1` below an ungrouped aggregate, and a match exists, with 1 and 4 workers
- **THEN** the aggregate finalizes once, the query returns `true`, and it fails with no diagnostic

#### Scenario: Streamed limit ends its stream
- **WHEN** a root pipeline with `LIMIT 10` streams with 4 workers over many morsels
- **THEN** the stream delivers exactly 10 rows and then ends normally

#### Scenario: Cancellation after completion
- **WHEN** an execution is cancelled after a limit completed its pipeline but before production ended
- **THEN** it fails with `LBJ-processor-execution-cancelled`

### Requirement: Early completion releases resources
After early completion, every page pin, lease, owner, and worker scope of the stopped operators SHALL be released exactly once, and the query scope SHALL report no leak. A morsel left open by a stopped source SHALL be closed. Waits for stopped workers SHALL stay bounded by the query deadline.

#### Scenario: Balances after early completion
- **WHEN** a limit completes its pipeline with 4 workers while other workers hold open storage ranges
- **THEN** native bytes, page pins, owners, and leases return to their baselines, except taken result batches, and the query scope reports no leak

### Requirement: Early completion results
Early completion MUST NOT change a result beyond what the plan already allows. A limit SHALL return exactly `min(limit, input rows)` rows. An existence check SHALL return the same Boolean with any number of workers. With one worker, the rows and their order SHALL equal those of the same plan without early completion.

#### Scenario: Existence with and without a match
- **WHEN** `COUNT(*) > 0` over a filtered scan runs with and without a matching row, with 1 and 4 workers, repeated several times
- **THEN** each run returns `true` when a row matches and `false` when none does

#### Scenario: Empty input
- **WHEN** an existence check reads `LIMIT 1` of an empty input
- **THEN** it returns one row `false`, no early completion is counted, and no error is reported

#### Scenario: Single-worker determinism
- **WHEN** a limited plan runs twice with one worker
- **THEN** both results list identical rows in identical order, and they are the first rows of the unlimited plan

### Requirement: Early completion allocation
Observing early completion SHALL cost at most one shared read per batch and per morsel. It SHALL allocate no Java object and no native memory per batch or per row, and it SHALL NOT take a lock or write a shared variable except once, when the pipeline completes.

#### Scenario: Steady-state limit allocation
- **WHEN** a skip and limit plan streams many batches with one worker before its limit is reached
- **THEN** per-thread heap bytes per batch stay within the existing skip and limit budget, and native allocations are unchanged

### Requirement: Early completion profile
The execution profile SHALL report, per operator, the number of times it completed its pipeline early, at most one per execution, and the number of worker stops caused by observing early completion, under the operator that observed it. These counters SHALL be separate from cancellation checks and from any cancellation diagnostic.

#### Scenario: Counters match the stop
- **WHEN** `LIMIT 1` over a scan of many morsels runs with 4 workers
- **THEN** the limit reports 1 early completion, the early-completion stops summed over the pipeline's operators are at most 4, one per worker, and the execution reports no error

#### Scenario: No completion without a limit hit
- **WHEN** a plan without a limit, or with a limit larger than its input, runs
- **THEN** every early-completion counter is 0
