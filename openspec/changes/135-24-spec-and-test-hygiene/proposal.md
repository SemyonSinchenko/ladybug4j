# Proposal

Depends on: 135-15-relax-native-mimicking-requirements (its predecessor in the order; it removes part of the
contract-surface change narration, S4, and renames the permanent compatibility suite requirement). Added by the
maintainer on 2026-11-20 from a spec-health audit (1,202 requirements in 35 main specs; an enforcement sample of
84 requirements, 76 enforced, 7 partial, 1 unenforced; a mapping of the known load-flaky tests to the
requirements behind them).

## Why

- **Contradictions.**
  - C1: `processor/pipeline-runtime` scenario "Join timeout" (~:241-243) fails a cancelled execution whose
    workers miss the join timeout with the timeout diagnostic, while "Cancellation outranks later failures"
    (~:501) makes cancellation the first error from the moment it is requested. The cancel-versus-failed and
    cancel-timeout tests are flaky on exactly this race.
  - C4: AGENTS.md discourages new native captures for semantic cases, while seven `pipeline-runtime`
    requirements (~:433, :455, :485, :812, :859, :958, :1006) are native-oracle checks, allowed only by an
    unstated compatibility-suite exception.
- **Scenarios a fresh clone cannot check:** `architecture/ladybug-contracts` (~:147) and
  `common/contract-surface` (~:195) cite change 25's `data/contract-facts.tsv`, which exists only in
  git-ignored scratch.
- **Change narration in main specs:** 39 lines in 13 specs say "before/after this change" or "the state before
  change N" (densest in `common/contract-surface`, `storage/indexes`, `binder/query-binding`,
  `codegen/kernel-emitter`); 6-10 measurement logs are written as requirements (`pipeline-runtime` ~:1051,
  ~:1061 "within 8 times native (change 129 measured at most 7.6 times)", ~:1094 LDBC SF0.1 equality, which
  `check` cannot run; `optimizer/graph-aware` ~:393-398; `perf-harness` ~:379-395); `benchmark/perf-harness`
  holds session-tunable constants (idle states, instance facts, preset sizes) and was modified by 30 archived
  changes.
- **Tests flaky by their wording or setup:**
  - about 40 requirements demand absolute `ThreadMXBean` byte budgets; the shared helper
    (`AllocationBudget`, 20 000 warm-up calls, up to 50 rounds or 10 s per assertion) runs in parallel JVMs
    (`org.gradle.parallel=true`), and allocation-budget classes take about 45-50 % of summed test time;
  - wall-clock windows (`common/memory-manager` ~:122 "fails no earlier than 200 ms and within 5 s");
  - a scenario that needs the garbage collector to clear a weak reference (`codegen/query-specific-simd`
    ~:201);
  - tests that require both branches of a race to occur by chance (client-session prepare race), or inject
    a failure that can precede the event the scenario names (result stream failure after the first batch),
    against `project/baseline` "Stable concurrency and allocation tests" (~:492);
  - Gradle `Test` tasks carry no timeout (AGENTS.md "Command and async timeouts").
- **Enforcement gaps that matter:** the stage cache key's nullability and semantic settings
  (`query-specific-simd` ~:185); nothing asserts that `dependency-edges.json` keeps `processor -> codegen`,
  `tools -> main` and `planner -> storage` forbidden (`ladybug-contracts` ~:128); no test reads a string batch
  after its pages are evicted (`native-node-scan` ~:678); no test asserts the client-results governor is not in
  region mode (`vector-memory` ~:676).

## What Changes

- **C1:** a cancelled execution whose workers miss the join timeout fails with the cancellation and carries the
  join-timeout diagnostic as a suppressed cause.
- **C4:** the permanent compatibility suite names its native-oracle areas, the seven `pipeline-runtime`
  requirements included.
- **Remove** the two scenarios that cite `data/contract-facts.tsv` (the contract-table tests cover them).
- **Absolute statements:** every "this change" / "before change N" line becomes an absolute statement or is
  removed where a golden test pins the diagnostic; measurement logs leave the requirements; `pipeline-runtime`
  "Bounded per-bound-node cost of extend" (if 135.15 S1 has not removed it) and the LDBC SF0.1 equality move to
  the harness report; `perf-harness` keeps what `check` or the harness self-tests verify, and its tunable
  constants move to one committed harness configuration that one requirement references.
- **Allocation-test policy** (`project/baseline`, `common/vector-memory` "Steady-state allocation budgets", and
  the requirements that cite `ThreadMXBean`): allocation tests run in a dedicated serial Gradle task after the
  module tests; they assert the growth per extra batch, row or bound node between two sizes after a fixed
  warm-up, with the tolerance in objects; a fixed round count replaces the wall-time cap.
- **Wall clock and GC:** timeout scenarios use an injected clock; the stage cache asserts no strong reference
  structurally, and the GC-clearing check moves out of `check`.
- **Races:** scenarios state outcome sets where the specification allows several outcomes, and tests reach each
  branch through hooks or latches; the named flaky tests are rewritten accordingly.
- **Timeouts:** every Gradle `Test` task gets a bounded timeout.
- **Enforcement gaps:** tests for the four gaps above.
- **AGENTS.md:** the maintainer adds the allocation-test policy to "Evidence" (wording proposed in design).

## Non-goals

Changing what the requirements promise beyond C1 and the test forms; the items of changes 135.15 and 135.17.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`, `project/baseline`, `common/vector-memory`, `common/memory-manager`,
  `common/contract-surface`, `architecture/ladybug-contracts`, `codegen/query-specific-simd`,
  `benchmark/perf-harness`, `storage/indexes`, `binder/query-binding`, `codegen/kernel-emitter`,
  `optimizer/graph-aware`, and the specs whose `ThreadMXBean` requirements change form.

## Impact

Tests and test fixtures across modules; `build-logic` (`LadybugJvmPlugin` test tasks, a serial allocation-test
task, timeouts); the benchmark harness configuration; `Makefile` target for the allocation-test task.
