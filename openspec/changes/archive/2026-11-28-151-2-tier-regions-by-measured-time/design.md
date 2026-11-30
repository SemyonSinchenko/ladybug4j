# Design

## Context

The adaptive trigger requested a region's compilation after 10,000 evaluated batches. Change
135.22 measured a per-region interpreted-time budget of 200 ms as better than the batch constant
on temporal medium and typed large, and LDBC SF1 regressed under the constant (adaptive /
interpreted 1.245). Change 135.25 D5 chose the measured-time trigger. This change implements it.

## Decisions

### D1. What is measured

A region's time is its own scalar operators' evaluation time on interpreted batches:
- `AdaptiveRegionState.getNextTuple` reads the clock around the scalar chain's `getNextTuple`;
- `HandOffTap` reads it around its input pull;
- the difference is the region's own time.

The input pipeline below the region (scans, extends, probes) is not charged. Compiling the region
cannot speed that part up.

Per batch there are two clock read pairs: about 40 ns against a batch of up to 2,048 rows, and
none inside a row loop.

Generated batches are not timed: a worker on the generated path no longer contributes to the
trigger.

### D2. Accumulation

- The time is worker-local (`localNanos`). It is flushed with the batch count at each morsel
  boundary or every 1,024 batches into the region's shared `AtomicLong`, summed over the prepared
  statement's executions.
- The request fires when the shared total reaches `CodegenOptions.adaptiveTimeBudget`.
- A zero budget requests at the first flush. This replaces the former threshold 1 of the tests.
- A rejected request (`QUEUE_FULL`) resets both totals, as it reset the count.

### D3. Clock injection

`CompileService.clock()` defaults to `System::nanoTime`. `CodegenBackend.testClock` replaces it for
regions started afterwards, so the trigger scenarios run on a deterministic tick clock
(`CodegenModesTest.adaptiveTimeAccumulatesOverExecutions`). Each region state reads the clock once,
into a final field; a harness without a compile service uses the system clock.

### D4. Visibility

- The explain report shows `adaptive batches=<n> interpretedMs=<x> budgetMs=<y> state=<s>`.
- The profile has the new metric `INTERPRETED_REGION_NANOS`, printed on the region line as
  `interpretedTime=` next to `interpreted=` (the batch count).
- The benchmark engine option `codegen.adaptiveTimeBudgetMillis` replaces
  `codegen.adaptiveBatchThreshold`. The batch threshold is removed, not aliased.

The 150.0 campaign kit keeps its Q10 sweep over the old option as the record of what it measured.

### D5. Gate

`benchmark/harness/remote/gate151-2.sh` runs on one host per workload with prebuilt pinned jars:
- the base jar is `git archive HEAD`, with the batch trigger;
- the head jar has the measured-time trigger.

Rounds, all adaptive: base, head 200 ms, head 50 ms, head 500 ms. Each round uses one worker on
one CPU.

The first plan (base interpreted and adaptive, three head rounds, base again, LDBC at four forks,
every query) measured 23–45 s per fork: about 7 h on LDBC and 14 h on types medium. It was trimmed
the same night:
- interpreted against native and against base is already in change 150.0 under the same runner;
- the trimmed gate compares adaptive only;
- two forks per cell, so LDBC cells carry the two-state fork noise of about ±10 % (change 135.25
  D1) and are read as geometric means;
- types core sets keep every 4th query, temporal class A every 2nd.

| Host | Workload | Queries | Forks |
|---|---|---|---|
| A | LDBC SF1 | 30 | 2 |
| B | types medium core, then types large core | 24 + 24 (stride 4) | 2 |
| C | temporal medium class A | 15 (stride 2) | 2 |

## Gate results

AWS, 2026-11-28, three c7i.4xlarge hosts in the same hour, C1E/C6 disabled. Head / base,
geometric mean of warm fork medians; first execution is the cold process's first execution. Every
checksum is equal between base and head.

| Workload | 200 ms warm | 200 ms first | 50 ms warm | 50 ms first | 500 ms warm | 500 ms first |
|---|---|---|---|---|---|---|
| LDBC SF1 (30) | **0.855** | 1.019 | 0.940 | 1.029 | 0.836 | 1.016 |
| types medium core (24) | 1.001 | 0.957 | 0.993 | 0.980 | 1.008 | 1.001 |
| types large core (24) | 1.002 | **0.906** | 1.003 | 0.931 | 1.003 | 0.915 |
| temporal medium A (15) | 1.000 | 0.978 | 1.000 | 0.993 | 0.991 | 0.986 |

Single LDBC queries range over 0.44–1.98 between budgets (q03, q11, q12, q27), within the two-state
fork effect at two forks. The geometric means carry the reading:
- **LDBC SF1:** measured time beats the batch constant beyond the 5 % noise rule at 200 and 500 ms
  (0.84–0.86). 50 ms compiles too many short regions (0.94).
- **Types and temporal:** neutral within ±1 % warm. First executions are equal or faster, most on
  types large (0.906 at 200 ms; change 135.22 measured 1.034 against 1.102).

**Outcome:** kept, with the default budget of 200 ms.
- 500 ms is within 2 % of 200 ms on LDBC.
- Its single cells are wider: q11 1.98, ed1-extend 1.16.
- It is not better on the other sets.
- The gate rule (LDBC improves, nothing regresses beyond the noise rule) holds for 200 ms.
